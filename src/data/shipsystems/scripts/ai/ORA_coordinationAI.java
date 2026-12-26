package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.shipsystems.scripts.ORA_coordinationStats;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Coordinated Engagement (ora_coordination on ora_discernment,
 * ora_felicity, and ora_communion).
 * ORA_coordinationStats projects a hull-size-scaled fleet aura (900/1200/1500su,
 * tiers 1/2/3 granting weapon damage, damage reduction, speed, flux dissipation,
 * and halting CR decay/malfunctions).
 * Staggers across sibling carriers of equal or higher tier using both State.IN
 * charge-up checks and same-frame activation reservations, allows higher-tier
 * carriers to upgrade lower-tier auras, scores friendly fighters for solo carriers,
 * and avoids wasting the 43s cooldown before allies are actively engaged.
 */
public class ORA_coordinationAI implements ShipSystemAIScript {

    private static final String RESERVATIONS_KEY = "ORA_coordination_ai_reservations";
    private static final float RESERVE_DURATION = 1.5f;
    private static final float COMBAT_PROXIMITY = 2600f;
    private static final float ALLY_ENGAGE_RANGE = 2000f;
    private static final float FIGHTER_ENGAGE_RANGE = 1600f;
    private static final float FIGHTER_WEIGHT = 0.25f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private final IntervalUtil timer = new IntervalUtil(0.40f, 0.70f);
    private final ArrayList<ShipAPI> visibleEnemies = new ArrayList<>(32);

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (engine == null || engine.isPaused() || ship == null || system == null) {
            return;
        }
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating() || system.isActive()) {
            return;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }
        if (system.getState() != SystemState.IDLE
                || system.isOutOfAmmo() || system.getAmmo() <= 0 || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()
                || (ship.getTravelDrive() != null && ship.getTravelDrive().isActive())
                || !AIUtils.canUseSystemThisFrame(ship)) {
            return;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return;
        }

        float now = engine.getTotalElapsedTime(false);
        int myTier = ORA_coordinationStats.getTierForShip(ship);
        float auraRange = Math.max(400f, ORA_coordinationStats.getRangeForShip(ship) - 50f);
        float benefitThreshold = ship.isCapital() ? 4.0f : (ship.isCruiser() ? 3.0f : 2.0f);

        List<ShipAPI> ships = engine.getShips();
        int shipOwner = ship.getOwner();
        Vector2f shipLoc = ship.getLocation();
        float shipRadius = ship.getCollisionRadius();

        // Pass 1: gather visible enemies and check whether the carrier itself is in combat proximity
        visibleEnemies.clear();
        boolean carrierInCombat = (target != null && target.isAlive() && !target.isHulk()
                && target.getOwner() != shipOwner && isWithinRange(ship, target, COMBAT_PROXIMITY))
                || (ship.getShipTarget() != null && ship.getShipTarget().isAlive() && !ship.getShipTarget().isHulk()
                && ship.getShipTarget().getOwner() != shipOwner
                && isWithinRange(ship, ship.getShipTarget(), COMBAT_PROXIMITY));

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s.getOwner() == shipOwner || !s.isAlive() || s.isHulk() || s.isShuttlePod()) {
                continue;
            }
            if (!isVisibleToSide(engine, s, shipOwner)) {
                continue;
            }
            visibleEnemies.add(s);
            if (!carrierInCombat && !s.isFighter()) {
                float maxDist = COMBAT_PROXIMITY + shipRadius + s.getCollisionRadius();
                Vector2f sLoc = s.getLocation();
                float dx = sLoc.x - shipLoc.x;
                if (dx <= maxDist && dx >= -maxDist) {
                    float dy = sLoc.y - shipLoc.y;
                    if (dy <= maxDist && dy >= -maxDist && dx * dx + dy * dy <= maxDist * maxDist) {
                        carrierInCombat = true;
                    }
                }
            }
        }

        Map<String, Float> reservations = getReservationsMap(engine, false);
        float totalBenefitScore = 0f;

        // Pass 2: check equal/higher-tier sibling carrier overlap & score engaged allies + fighters
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s == ship || s.getOwner() != shipOwner
                    || !s.isAlive() || s.isHulk() || s.isShuttlePod() || s.isDrone()) {
                continue;
            }

            // Prevent same-frame and State.IN double-fire race across overlapping equal/higher-tier sibling carriers
            if (!s.isFighter()) {
                ShipSystemAPI otherSys = s.getSystem();
                if (otherSys != null && "ora_coordination".equals(otherSys.getId())
                        && ORA_coordinationStats.getTierForShip(s) >= myTier) {
                    boolean otherCharging = otherSys.isChargeup();
                    boolean otherReserved = false;
                    if (!otherCharging && reservations != null) {
                        Float reservedUntil = reservations.get(s.getId());
                        if (reservedUntil != null && now <= reservedUntil) {
                            otherReserved = true;
                        }
                    }
                    if (otherCharging || otherReserved) {
                        float overlapDist = auraRange + ORA_coordinationStats.getRangeForShip(s) * 0.5f
                                + shipRadius + s.getCollisionRadius();
                        Vector2f sLoc = s.getLocation();
                        float dx = sLoc.x - shipLoc.x;
                        float dy = sLoc.y - shipLoc.y;
                        if (dx * dx + dy * dy <= overlapDist * overlapDist) {
                            return;
                        }
                    }
                }
            }

            // Only skip allies already covered by an equal or higher tier aura (allows tier upgrades)
            int activeTier = ORA_coordinationStats.getActiveTier(engine, s);
            if (activeTier >= myTier) {
                continue;
            }

            float maxDist = auraRange + shipRadius + s.getCollisionRadius();
            Vector2f sLoc = s.getLocation();
            float dx = sLoc.x - shipLoc.x;
            if (dx > maxDist || dx < -maxDist) continue;
            float dy = sLoc.y - shipLoc.y;
            if (dy > maxDist || dy < -maxDist) continue;
            if (dx * dx + dy * dy > maxDist * maxDist) {
                continue;
            }

            float upgradeMult = (activeTier > 0) ? 0.65f : 1.0f;

            if (s.isFighter()) {
                boolean fighterEngaged = carrierInCombat
                        || hasAliveTarget(s, FIGHTER_ENGAGE_RANGE)
                        || hasEnemyNear(s, FIGHTER_ENGAGE_RANGE);
                if (fighterEngaged) {
                    totalBenefitScore += FIGHTER_WEIGHT * upgradeMult;
                }
                continue;
            }

            boolean allyInCombat = hasAliveTarget(s, ALLY_ENGAGE_RANGE)
                    || hasEnemyNear(s, ALLY_ENGAGE_RANGE);
            boolean activelyDecayingCR = s.losesCRDuringCombat() && s.getPeakTimeRemaining() <= 0f;
            boolean decayingCR = activelyDecayingCR || s.getCurrentCR() < 0.70f;
            boolean allyEngaged = allyInCombat
                    || (carrierInCombat && decayingCR)
                    || (activelyDecayingCR && hasEnemyNear(s, COMBAT_PROXIMITY));
            if (!allyEngaged) {
                continue;
            }

            float sizeWeight = allyWeight(s);
            float urgencyMult = 1.0f;
            if (decayingCR) {
                urgencyMult = 1.50f;
            } else if (s.getFluxTracker() != null && s.getFluxTracker().getFluxLevel() > 0.35f) {
                urgencyMult = 1.20f;
            }
            totalBenefitScore += sizeWeight * urgencyMult * upgradeMult;
        }

        if (totalBenefitScore >= benefitThreshold) {
            getReservationsMap(engine, true).put(ship.getId(), now + RESERVE_DURATION);
            ship.useSystem();
        }
    }

    private boolean hasAliveTarget(ShipAPI ally, float maxRange) {
        ShipAPI t = ally.getShipTarget();
        return t != null && t.isAlive() && !t.isHulk() && t.getOwner() != ally.getOwner()
                && isWithinRange(ally, t, maxRange);
    }

    private static boolean isWithinRange(ShipAPI a, ShipAPI b, float range) {
        if (a == null || b == null || a.getLocation() == null || b.getLocation() == null) {
            return false;
        }
        float maxDist = range + a.getCollisionRadius() + b.getCollisionRadius();
        Vector2f aLoc = a.getLocation();
        Vector2f bLoc = b.getLocation();
        float dx = bLoc.x - aLoc.x;
        if (dx > maxDist || dx < -maxDist) return false;
        float dy = bLoc.y - aLoc.y;
        if (dy > maxDist || dy < -maxDist) return false;
        return dx * dx + dy * dy <= maxDist * maxDist;
    }

    private boolean hasEnemyNear(ShipAPI ally, float range) {
        if (visibleEnemies.isEmpty()) {
            return false;
        }
        Vector2f aLoc = ally.getLocation();
        float aRad = ally.getCollisionRadius();
        for (int i = 0, size = visibleEnemies.size(); i < size; i++) {
            ShipAPI e = visibleEnemies.get(i);
            float maxDist = range + aRad + e.getCollisionRadius();
            Vector2f eLoc = e.getLocation();
            float dx = eLoc.x - aLoc.x;
            if (dx > maxDist || dx < -maxDist) continue;
            float dy = eLoc.y - aLoc.y;
            if (dy > maxDist || dy < -maxDist) continue;
            if (dx * dx + dy * dy <= maxDist * maxDist) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Float> getReservationsMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(RESERVATIONS_KEY);
        if (existing instanceof Map) {
            return (Map<String, Float>) existing;
        }
        if (!create) {
            return null;
        }
        Map<String, Float> created = new HashMap<>();
        engine.getCustomData().put(RESERVATIONS_KEY, created);
        return created;
    }

    private static boolean isVisibleToSide(CombatEngineAPI engine, ShipAPI ship, int owner) {
        if (owner + ship.getOwner() != 1) {
            return true;
        }
        FogOfWarAPI fog = engine.getFogOfWar(owner);
        return fog == null || fog.isVisible(ship.getLocation());
    }

    private static float allyWeight(ShipAPI s) {
        if (s.isCapital()) return 6.0f;
        if (s.isCruiser()) return 3.5f;
        if (s.isDestroyer()) return 2.0f;
        return 1.0f;
    }
}
