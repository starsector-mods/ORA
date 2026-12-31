package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FighterWingAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.loading.FighterWingSpecAPI;
import com.fs.starfarer.api.loading.WingRole;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_combatAIUtil;
import data.shipsystems.scripts.ORA_coordinationStats;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Coordinated Engagement (ora_coordination on ora_discernment,
 * ora_felicity, and ora_communion).
 * Staggers across sibling carriers of equal or higher tier using both State.IN
 * charge-up checks and same-frame activation reservations, tracks lower-tier
 * charging/reserved sibling carriers as pending tier so higher-tier carriers apply
 * upgradeMult instead of double-firing, weights fighters by role, and avoids wasting
 * the 43s cooldown before allies are actively engaged.
 */
public class ORA_coordinationAI implements ShipSystemAIScript {

    private static final String RESERVATIONS_KEY = "ORA_coordination_ai_reservations";
    private static final float RESERVE_DURATION = 1.5f;
    private static final float COMBAT_PROXIMITY = 2600f;
    private static final float ALLY_ENGAGE_RANGE = 1350f;
    private static final float FIGHTER_ENGAGE_RANGE = 1100f;
    private static final float WING_BOMBER_WEIGHT = 1.10f;
    private static final float WING_FIGHTER_WEIGHT = 0.95f;
    private static final float WING_INTERCEPTOR_WEIGHT = 0.75f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.40f, 0.70f);
    private final ArrayList<ShipAPI> visibleEnemies = new ArrayList<>(32);
    private final ArrayList<ShipAPI> pendingLowerCarriers = new ArrayList<>(4);

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (engine == null || engine.isPaused() || ship == null || system == null) return;
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isRetreating() || system.isActive()) return;

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;
        if (!ORA_combatAIUtil.canActivateSystem(ship, system, false)) return;
        if (ORA_combatAIUtil.isOverloadedOrVenting(ship)) return;
        if (ship.getHullLevel() < 0.20f && flags != null
                && (flags.hasFlag(AIFlags.RUN_QUICKLY) || flags.hasFlag(AIFlags.BACKING_OFF))) return;

        Vector2f shipLoc = ship.getLocation();
        if (shipLoc == null) return;

        float now = engine.getTotalElapsedTime(false);
        int myTier = ORA_coordinationStats.getTierForShip(ship);
        float auraRange = Math.max(400f, ORA_coordinationStats.getRangeForShip(ship) - 50f);
        float benefitThreshold = ship.isCapital() ? 4.0f : (ship.isCruiser() ? 3.0f : 2.0f);

        List<ShipAPI> ships = engine.getShips();
        int shipOwner = ship.getOwner();
        Map<String, Float> reservations = getReservationsMap(engine, false);

        // Pass 1: gather visible enemies, detect sibling carrier charge-up/reservations, and check carrier combat proximity
        visibleEnemies.clear();
        pendingLowerCarriers.clear();
        boolean carrierInCombat = isEngagedEnemyTarget(target, shipOwner)
                || isEngagedEnemyTarget(ship.getShipTarget(), shipOwner);

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s == ship || !s.isAlive() || s.isHulk() || s.isShuttlePod() || s.getLocation() == null) {
                continue;
            }
            if (s.getOwner() == shipOwner) {
                if (!s.isFighter() && !s.isDrone() && isSiblingCoordinating(s, reservations, now)) {
                    int otherTier = ORA_coordinationStats.getTierForShip(s);
                    if (otherTier >= myTier) {
                        if (ORA_combatAIUtil.isWithinRange(ship, s, auraRange + ORA_coordinationStats.getRangeForShip(s) * 0.5f)) {
                            return;
                        }
                    } else {
                        pendingLowerCarriers.add(s);
                    }
                }
                continue;
            }
            if (s.getOwner() == 100 || !ORA_combatAIUtil.isVisibleToSide(engine, s, shipOwner)) continue;
            visibleEnemies.add(s);
            if (!carrierInCombat && !s.isFighter() && ORA_combatAIUtil.isWithinRange(ship, s, COMBAT_PROXIMITY)) {
                carrierInCombat = true;
            }
        }

        // Pass 2: score engaged allies + role-weighted fighters inside aura range
        float totalBenefitScore = 0f;
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s == ship || s.getOwner() != shipOwner
                    || !s.isAlive() || s.isHulk() || s.isShuttlePod() || s.isDrone()
                    || s.getLocation() == null) {
                continue;
            }
            int activeTier = ORA_coordinationStats.getActiveTier(engine, s);
            if (activeTier >= myTier || !ORA_combatAIUtil.isWithinRange(ship, s, auraRange)) continue;

            int effectiveTier = resolveEffectiveTier(s, activeTier);
            float upgradeMult = (effectiveTier > 0) ? 0.65f : 1.0f;

            if (s.isFighter()) {
                boolean fighterEngaged = hasAliveTarget(s, FIGHTER_ENGAGE_RANGE)
                        || hasEnemyNear(s, FIGHTER_ENGAGE_RANGE)
                        || s.getSinceLastDamageTaken() < 2.5f;
                if (fighterEngaged) totalBenefitScore += fighterWeight(s) * upgradeMult;
                continue;
            }

            float allyFlux = ORA_combatAIUtil.fluxLevel(s);
            boolean allyInCombat = hasAliveTarget(s, ALLY_ENGAGE_RANGE)
                    || hasEnemyNear(s, ALLY_ENGAGE_RANGE)
                    || allyFlux > 0.08f
                    || s.getSinceLastDamageTaken() < 3.0f;
            boolean activelyDecayingCR = s.losesCRDuringCombat() && s.getPeakTimeRemaining() <= 0f;
            boolean lowCR = s.getCurrentCR() < 0.70f;
            boolean allyEngaged = allyInCombat
                    || (activelyDecayingCR && (carrierInCombat || hasEnemyNear(s, COMBAT_PROXIMITY)));
            if (!allyEngaged) continue;

            float urgencyMult = (activelyDecayingCR || (allyInCombat && lowCR)) ? 1.50f
                    : (allyFlux > 0.35f ? 1.20f : 1.0f);
            totalBenefitScore += allyWeight(s) * urgencyMult * upgradeMult;
        }

        if (totalBenefitScore >= benefitThreshold) {
            getReservationsMap(engine, true).put(ship.getId(), now + RESERVE_DURATION);
            ship.useSystem();
        }
    }

    private boolean isEngagedEnemyTarget(ShipAPI t, int shipOwner) {
        return ORA_combatAIUtil.isLiveShip(t) && t.getOwner() != shipOwner && t.getOwner() != 100
                && ORA_combatAIUtil.isWithinRange(ship, t, COMBAT_PROXIMITY);
    }

    private static boolean isSiblingCoordinating(ShipAPI s, Map<String, Float> reservations, float now) {
        ShipSystemAPI otherSys = s.getSystem();
        if (otherSys == null || !"ora_coordination".equals(otherSys.getId())) return false;
        if (otherSys.isChargeup()) return true;
        if (reservations != null) {
            Float reservedUntil = reservations.get(s.getId());
            return reservedUntil != null && now <= reservedUntil;
        }
        return false;
    }

    private int resolveEffectiveTier(ShipAPI ally, int activeTier) {
        int effectiveTier = activeTier;
        if (effectiveTier == 0 && !pendingLowerCarriers.isEmpty()) {
            for (int j = 0, pSize = pendingLowerCarriers.size(); j < pSize; j++) {
                ShipAPI lc = pendingLowerCarriers.get(j);
                if (lc != ally && ORA_combatAIUtil.isWithinRange(lc, ally, ORA_coordinationStats.getRangeForShip(lc))) {
                    effectiveTier = Math.max(effectiveTier, ORA_coordinationStats.getTierForShip(lc));
                }
            }
        }
        return effectiveTier;
    }

    private boolean hasAliveTarget(ShipAPI ally, float maxRange) {
        ShipAPI t = ally.getShipTarget();
        return ORA_combatAIUtil.isLiveShip(t) && t.getOwner() != ally.getOwner() && t.getOwner() != 100
                && ORA_combatAIUtil.isWithinRange(ally, t, maxRange);
    }

    private static float fighterWeight(ShipAPI fighter) {
        FighterWingAPI wing = fighter.getWing();
        FighterWingSpecAPI spec = (wing != null) ? wing.getSpec() : null;
        int wingSize = (spec != null) ? Math.max(1, spec.getNumFighters()) : 3;
        if (spec != null) {
            float wingWeight = spec.isBomber() ? WING_BOMBER_WEIGHT
                    : (spec.isInterceptor() ? WING_INTERCEPTOR_WEIGHT : WING_FIGHTER_WEIGHT);
            return wingWeight / wingSize;
        }
        WingRole role = (wing != null) ? wing.getRole() : null;
        float wingWeight = (role == WingRole.BOMBER) ? WING_BOMBER_WEIGHT
                : (role == WingRole.INTERCEPTOR ? WING_INTERCEPTOR_WEIGHT : WING_FIGHTER_WEIGHT);
        return wingWeight / wingSize;
    }

    private boolean hasEnemyNear(ShipAPI ally, float range) {
        for (int i = 0, size = visibleEnemies.size(); i < size; i++) {
            if (ORA_combatAIUtil.isWithinRange(ally, visibleEnemies.get(i), range)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Float> getReservationsMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(RESERVATIONS_KEY);
        if (existing instanceof Map) return (Map<String, Float>) existing;
        if (!create) return null;
        Map<String, Float> created = new HashMap<>();
        engine.getCustomData().put(RESERVATIONS_KEY, created);
        return created;
    }

    private static float allyWeight(ShipAPI s) {
        if (s.isCapital()) return 6.0f;
        if (s.isCruiser()) return 3.5f;
        if (s.isDestroyer()) return 2.0f;
        return 1.0f;
    }
}
