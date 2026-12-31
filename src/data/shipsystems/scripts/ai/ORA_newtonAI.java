package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import data.scripts.ai.ORA_combatAIUtil;
import data.scripts.weapons.ORA_ascensionSystem;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Newtonian Sling (ora_newton on ora_ascension).
 * Matches ORA_ascensionSystem's effective leech radius (including SystemRangeBonus),
 * phased/fighter/drone exclusions, station-module deduplication, and hull-size
 * weighting (30/15/7/3) so Ascension activates when meaningful non-fighter enemy
 * mass is inside leech range.
 */
public class ORA_newtonAI implements ShipSystemAIScript {

    private static final float CLOSE_DUEL_RANGE = 700f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.20f, 0.35f);
    private final Set<ShipAPI> countedRoots = new HashSet<>();

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (engine == null || engine.isPaused() || ship == null || system == null || flags == null) return;
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isRetreating()) return;

        FluxTrackerAPI fluxTracker = ship.getFluxTracker();
        float maxFlux = (fluxTracker != null) ? fluxTracker.getMaxFlux() : 0f;
        float fluxLevel = (fluxTracker != null && maxFlux > 0f) ? fluxTracker.getFluxLevel() : 0f;
        SystemState sysState = system.getState();

        // Prevent wasting a 40s charge by venting mid-timeflow unless escaping critical danger
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE) {
            boolean criticalDanger = flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                    || (flags.hasFlag(AIFlags.RUN_QUICKLY) && fluxLevel >= 0.75f);
            if (fluxTracker != null && !fluxTracker.isOverloadedOrVenting()
                    && fluxLevel < 0.85f && !criticalDanger) {
                ORA_combatAIUtil.setFlagFresh(flags, AIFlags.DO_NOT_VENT, 0.35f);
            }
            return;
        }
        if (system.isActive()) return;

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;
        if (!ORA_combatAIUtil.canActivateSystem(ship, system, true)) return;
        if (fluxTracker != null && fluxTracker.isOverloadedOrVenting()) return;

        boolean escaping = flags.hasFlag(AIFlags.BACK_OFF)
                || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY)
                || ORA_broadsideShipAI.isInCrossfire(engine, ship)
                || ORA_broadsideShipAI.isUnderHeavyThreat(engine, ship);

        boolean hasSO = ship.getVariant() != null && ship.getVariant().hasHullMod("safetyoverrides");
        float useFlux = (maxFlux > 0f) ? (system.getFluxPerUse() / maxFlux) : 0f;
        float postFlux = fluxLevel + useFlux;
        float normalCap = hasSO ? 0.75f : 0.82f;
        if ((!escaping && postFlux >= normalCap) || (escaping && postFlux >= 0.90f)) return;

        Vector2f shipLoc = ship.getLocation();
        if (shipLoc == null) return;
        List<ShipAPI> ships = engine.getShips();
        int shipOwner = ship.getOwner();
        float gunRange = ORA_broadsideShipAI.getBroadsideGunRange(engine, ship);
        float leechRange = ORA_ascensionSystem.getEffectiveRange(ship) * 0.95f;
        float closeNonFighterRange = Math.min(leechRange, Math.max(CLOSE_DUEL_RANGE, gunRange));
        float closeDuelRange = Math.max(600f, gunRange + 150f);
        float engageRange = Math.max(700f, gunRange + 150f);

        countedRoots.clear();
        float leechWeight = 0f;
        boolean hasCloseNonFighter = false;
        boolean hasCloseDuelEnemy = false;
        boolean hasAnyNonFighter = false;

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI e = ships.get(i);
            if (!ORA_combatAIUtil.isValidCombatEnemy(ship, e, true)) continue;
            if (!ORA_combatAIUtil.isWithinRange(ship, e, leechRange)
                    || !ORA_combatAIUtil.isVisibleToSide(engine, e, shipOwner)) continue;

            float actualDist = MathUtils.getDistance(ship, e);
            if (!hasCloseNonFighter && actualDist <= closeNonFighterRange) hasCloseNonFighter = true;
            if (!hasCloseDuelEnemy && actualDist <= closeDuelRange) hasCloseDuelEnemy = true;

            ShipAPI root = ORA_combatAIUtil.resolveRootStation(e);
            if (!countedRoots.add(root)) continue;

            float weight = leechWeightForHull(root);
            if (weight > 0f) {
                leechWeight += weight;
                hasAnyNonFighter = true;
            }
        }

        // Never pop Newtonian Sling solely for fighters/drones
        if (!hasAnyNonFighter) return;

        ShipAPI effTarget = ORA_combatAIUtil.resolveCombatTarget(engine, ship, target, false);
        float targetDist = (effTarget != null) ? MathUtils.getDistance(ship, effTarget) : Float.MAX_VALUE;
        boolean incoming = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);
        boolean activeCloseDuel = hasCloseNonFighter && hasCloseDuelEnemy
                && effTarget != null && targetDist <= closeDuelRange;

        // Reserve final charge (ammo == 1) strictly for escaping, missile danger, or active close duel
        if (system.getAmmo() <= 1 && !escaping && missileDangerDir == null && !activeCloseDuel) return;

        boolean engagedInCombat = escaping || incoming || missileDangerDir != null
                || (effTarget != null && targetDist <= engageRange);
        if (leechWeight >= 6f && engagedInCombat) {
            ship.useSystem();
            return;
        }
        if (hasCloseNonFighter && (escaping || missileDangerDir != null || activeCloseDuel)) {
            ship.useSystem();
        }
    }

    private static float leechWeightForHull(ShipAPI root) {
        if (root.isCapital()) return 30f;
        if (root.isCruiser()) return 15f;
        if (root.isDestroyer()) return 7f;
        if (root.isFrigate()) return 3f;
        return 0f;
    }
}
