package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import data.scripts.ai.ORA_combatAIUtil;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.*;
import org.lwjgl.util.vector.Vector2f;

/**
 * AI for ORA Attitude Thrusters (ora_attitude — 0 flux, 3 charges).
 * Keeps ammo == 1 strictly for FLANK_FLIP, RUN_QUICKLY, EMERG_BACKOFF, MISSILE_DODGE, HAZARD_DODGE
 * and enforces a 4.5s..6.0s non-emergency cooldown for calm, deliberate thruster bursts.
 */
public class ORA_attitudeAI implements ShipSystemAIScript {

    private static final Logger LOG = Global.getLogger(ORA_attitudeAI.class);
    private static final float NON_EMERG_COOLDOWN = 6.0f;
    private static final float MIN_NON_EMERG_COOLDOWN = 3.5f;
    private static final float CAPITAL_SPARE_COOLDOWN = 4.0f;
    private static final float EMERG_RUN_COOLDOWN = 2.0f;

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);
    private float nextLogAllowedTime, nextNonEmergAllowedTime, nextEmergRunAllowedTime;
    private boolean wasActiveOrDown;

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (ship == null || system == null || flags == null || engine == null || engine.isPaused()) return;
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.getLocation() == null) return;

        SystemState sysState = system.getState();
        float now = engine.getTotalElapsedTime(false);
        updateCooldownTracker(sysState, now);

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;
        if (!ORA_combatAIUtil.canActivateSystem(ship, system, true)) return;

        ShipEngineControllerAPI engines = ship.getEngineController();
        if (engines != null && (engines.isFlamedOut() || engines.isDisabled())) return;
        if (ORA_combatAIUtil.isOverloadedOrVenting(ship)) return;

        int ammo = system.getAmmo();
        int maxAmmo = Math.max(1, system.getMaxAmmo());
        int reserveMin = Math.min(2, maxAmmo);
        float flux = ORA_combatAIUtil.fluxLevel(ship);
        boolean shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        boolean backingOff = flags.hasFlag(AIFlags.BACKING_OFF) || flags.hasFlag(AIFlags.BACK_OFF);
        boolean incoming = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);
        boolean turning = engines != null && (engines.isTurningLeft() || engines.isTurningRight());

        ShipAPI effTarget = ORA_combatAIUtil.resolveCombatTarget(engine, ship, target, true);
        float dist = Float.MAX_VALUE;
        float targetAngle = Float.NaN;
        float yawErr = 0f;
        float gunRange = 0f;
        if (effTarget != null) {
            dist = MathUtils.getDistance(ship, effTarget);
            targetAngle = VectorUtils.getAngle(ship.getLocation(), effTarget.getLocation());
            float relBearing = MathUtils.getShortestRotation(ship.getFacing(), targetAngle);
            float desiredOffset = flags.hasFlag(AIFlags.PREFER_LEFT_BROADSIDE) ? 90f
                    : (flags.hasFlag(AIFlags.PREFER_RIGHT_BROADSIDE) ? -90f : (relBearing >= 0f ? 90f : -90f));
            yawErr = Math.abs(MathUtils.getShortestRotation(desiredOffset, relBearing));
            gunRange = ORA_broadsideShipAI.getBroadsideGunRange(engine, ship);
        }

        if (tryEmergencyActivation(ammo, flux, shieldsOff, backingOff, incoming,
                missileDangerDir, effTarget, yawErr, now)) {
            return;
        }

        float moveDestDist = Float.NaN;
        float moveDestAngle = Float.NaN;
        if (flags.hasFlag(AIFlags.MOVEMENT_DEST)) {
            Object dest = flags.getCustom(AIFlags.MOVEMENT_DEST);
            if (dest instanceof Vector2f) {
                Vector2f destVec = (Vector2f) dest;
                moveDestDist = MathUtils.getDistance(ship.getLocation(), destVec);
                if (moveDestDist > 10f) moveDestAngle = VectorUtils.getAngle(ship.getLocation(), destVec);
            }
        }
        boolean hasTransit = !Float.isNaN(moveDestDist) && moveDestDist > ORA_broadsideShipAI.WAYPOINT_TRANSIT_MIN_DIST;
        boolean hasDest = !Float.isNaN(moveDestDist) && moveDestDist > ORA_broadsideShipAI.WAYPOINT_HOLD_RADIUS;
        boolean isBroadsider = ORA_broadsideShipAI.isBroadsideHull(ship);
        float crossingAngle = isBroadsider ? ORA_broadsideShipAI.getCrossingAngle(engine, ship)
                : (hasTransit ? moveDestAngle : Float.NaN);
        boolean isCrossing = !Float.isNaN(crossingAngle);
        boolean crossingViaWaypoint = ORA_broadsideShipAI.isCrossingViaWaypoint(engine, ship);

        if (!isCrossing && incoming && !backingOff && effTarget != null
                && dist <= Math.max(950f, gunRange * 1.10f)
                && (ammo >= reserveMin || flux > 0.55f || ship.getHullLevel() < 0.65f)
                && (flux > 0.45f || ship.getHullLevel() < 0.78f
                || (shieldsOff && (flux >= 0.15f || ship.getHullLevel() < 0.88f) && dist < 850f))) {
            if (yawErr > 105f && (turning || yawErr > 125f)) {
                activate("URGENT_YAW", ammo, flux, yawErr, now);
                return;
            }
        }

        // Everything below preserves ammo == 1 reserve and enforces non-emergency cooldown
        if (ammo < reserveMin || now < nextNonEmergAllowedTime) return;

        boolean highAmmo = ammo >= Math.min(maxAmmo, 3);
        tryTacticalActivation(engines, ammo, highAmmo, flux, shieldsOff, backingOff, incoming, turning,
                missileDangerDir, collisionDangerDir, effTarget, dist, targetAngle, yawErr, gunRange,
                moveDestDist, moveDestAngle, hasTransit, hasDest, isBroadsider, isCrossing, crossingViaWaypoint, now);
    }

    private void updateCooldownTracker(SystemState sysState, float now) {
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE
                || sysState == SystemState.OUT || sysState == SystemState.COOLDOWN) {
            wasActiveOrDown = true;
        } else if (sysState == SystemState.IDLE && wasActiveOrDown) {
            wasActiveOrDown = false;
            float regenMult = (ship.getMutableStats() != null && ship.getMutableStats().getSystemRegenBonus() != null)
                    ? Math.max(1f, ship.getMutableStats().getSystemRegenBonus().getBonusMult()) : 1f;
            float baseCd = (ship.isCapital() && system.getAmmo() >= 2) ? CAPITAL_SPARE_COOLDOWN : NON_EMERG_COOLDOWN;
            float minCd = (ship.isCapital() && system.getAmmo() >= 2) ? MIN_NON_EMERG_COOLDOWN : 4.5f;
            nextNonEmergAllowedTime = now + Math.max(minCd, baseCd / regenMult);
            nextEmergRunAllowedTime = now + EMERG_RUN_COOLDOWN;
        }
    }

    // Priority 1 (ammo >= 1, bypasses non-emergency cooldown): survival/emergency only
    private boolean tryEmergencyActivation(int ammo, float flux, boolean shieldsOff, boolean backingOff,
            boolean incoming, Vector2f missileDangerDir, ShipAPI effTarget, float yawErr, float now) {
        Object flipUntil = ship.getCustomData().get(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (!ship.isRetreating() && flipUntil instanceof Float && now <= (Float) flipUntil) {
            if (effTarget != null) {
                if (yawErr > 45f) {
                    activate("FLANK_FLIP", ammo, flux, yawErr, now);
                    return true;
                }
                ship.removeCustomData(ORA_broadsideShipAI.FLANK_FLIP_KEY);
            } else {
                activate("FLANK_FLIP", ammo, flux, 0f, now);
                return true;
            }
        }
        if (flags.hasFlag(AIFlags.RUN_QUICKLY) && now >= nextEmergRunAllowedTime
                && (ammo > 1 || flux > 0.65f || ship.getHullLevel() < 0.55f || incoming)) {
            activate("RUN_QUICKLY", ammo, flux, 0f, now);
            return true;
        }
        if (backingOff && (flux > 0.72f || ship.getHullLevel() < 0.40f)) {
            activate("EMERG_BACKOFF", ammo, flux, 0f, now);
            return true;
        }
        if (missileDangerDir != null && ((shieldsOff && (flux >= 0.25f || ship.getHullLevel() < 0.80f))
                || flux > 0.65f || ship.getHullLevel() < 0.50f)) {
            activate("MISSILE_DODGE", ammo, flux, 0f, now);
            return true;
        }
        if ((flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                && (incoming || flux > 0.35f || ship.getHullLevel() < 0.75f))
                || (flags.hasFlag(AIFlags.AVOIDING_BORDER) && (incoming || flux > 0.50f))) {
            activate("HAZARD_DODGE", ammo, flux, 0f, now);
            return true;
        }
        return false;
    }

    private void tryTacticalActivation(ShipEngineControllerAPI engines, int ammo, boolean highAmmo, float flux,
            boolean shieldsOff, boolean backingOff, boolean incoming, boolean turning,
            Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI effTarget, float dist,
            float targetAngle, float yawErr, float gunRange, float moveDestDist, float moveDestAngle,
            boolean hasTransit, boolean hasDest, boolean isBroadsider, boolean isCrossing,
            boolean crossingViaWaypoint, float now) {
        boolean pursuing = flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN);
        boolean anchored = !Float.isNaN(moveDestDist) && moveDestDist <= ORA_broadsideShipAI.WAYPOINT_HOLD_RADIUS && !pursuing;
        boolean heavyThreat = ORA_broadsideShipAI.isUnderHeavyThreat(engine, ship)
                || ORA_broadsideShipAI.isInCrossfire(engine, ship);

        boolean capitalSpare = ship.isCapital() && highAmmo && flux < 0.35f;
        float steadyRateFrac = capitalSpare ? 0.55f : 0.45f;
        float maxSteadyTurn = Math.min(12f, Math.max(4.5f, ship.getMaxTurnRate() * steadyRateFrac));
        boolean steadyHeading = Math.abs(ship.getAngularVelocity()) <= maxSteadyTurn;

        // Waypoint TRANSIT: aligned along moveDestAngle; broadsiders require crossingViaWaypoint
        float maxTransitErr = capitalSpare ? 50f : (ship.isCapital() ? 45f : 35f);
        float transitNoseErr = !Float.isNaN(moveDestAngle)
                ? Math.abs(MathUtils.getShortestRotation(ship.getFacing(), moveDestAngle)) : Float.MAX_VALUE;
        boolean transitAligned = !Float.isNaN(moveDestAngle) && transitNoseErr <= maxTransitErr && steadyHeading;
        if (hasTransit && (crossingViaWaypoint || !isBroadsider) && !heavyThreat && !backingOff
                && flux < 0.45f && ship.getHullLevel() > 0.50f && transitAligned
                && (highAmmo || (moveDestDist > 1500f && flux < 0.35f))) {
            activate("TRANSIT", ammo, flux, transitNoseErr, now);
            return;
        }

        if (effTarget == null) return;

        boolean capVsFrig = ship.isCapital() && effTarget.isFrigate() && !hasTransit;
        boolean cautiousHold = ORA_broadsideShipAI.getCaptainAggression(ship) < -0.2f && !pursuing && !hasDest;
        boolean allowGap = !heavyThreat && !capVsFrig && !cautiousHold
                && !backingOff && !anchored && !crossingViaWaypoint
                && ship.getHullLevel() > 0.55f && gunRange > 0f && flux < 0.50f;

        // Enemy-approach sprints: slightly wider nose gate for sluggish capitals with spare charges
        float maxApproachErr = capitalSpare ? 55f : (ship.isCapital() ? 50f : 42f);
        float approachNoseErr = Math.abs(MathUtils.getShortestRotation(ship.getFacing(), targetAngle));
        boolean approachAligned = approachNoseErr <= maxApproachErr && steadyHeading;
        boolean closingApproach = ORA_broadsideShipAI.isClosingApproach(engine, ship);
        float burstDist = (ship.getMaxSpeedWithoutBoost() + 100f) * 2.2f;
        if (allowGap && (!isBroadsider || isCrossing || closingApproach) && approachAligned) {
            if (highAmmo && dist > Math.max(Math.max(gunRange * 1.45f, 650f), gunRange + burstDist * 0.75f)) {
                activate("CLOSE_GAP", ammo, flux, approachNoseErr, now);
                return;
            }
            if ((pursuing || isCrossing || closingApproach)
                    && dist > Math.max(Math.max(gunRange * 1.70f, 800f), gunRange + burstDist)) {
                activate("LONG_GAP_SPRINT", ammo, flux, approachNoseErr, now);
                return;
            }
        }

        boolean strafeL = engines != null && engines.isStrafingLeft();
        boolean strafeR = engines != null && engines.isStrafingRight();
        boolean isStrafing = strafeL ^ strafeR;
        boolean allowBroadsideYaw = !isCrossing && !hasTransit && dist <= Math.max(650f, gunRange * 1.08f);

        if (collisionDangerDir != null && (backingOff || shieldsOff || flux > 0.55f)) {
            activate("COLLISION", ammo, flux, yawErr, now);
        } else if (missileDangerDir != null && (flux > 0.42f || backingOff || (engines != null && engines.isAcceleratingBackwards()))) {
            activate("MISSILE_EVADE", ammo, flux, yawErr, now);
        } else if (isStrafing && incoming && (flux > 0.50f
                || (shieldsOff && (flux >= 0.20f || ship.getHullLevel() <= 0.80f)))) {
            activate("STRAFE_EVADE", ammo, flux, yawErr, now);
        } else if (allowBroadsideYaw && yawErr > 75f && (turning || yawErr >= 88f)) {
            activate("REALIGN_YAW", ammo, flux, yawErr, now);
        } else if (backingOff && flux > 0.60f) {
            activate("PRESSURED_BACKOFF", ammo, flux, yawErr, now);
        }
    }

    private void activate(String reason, int ammo, float flux, float yawErr, float now) {
        ship.useSystem();
        if (ORA_broadsideShipAI.TELEMETRY_ENABLED && now >= nextLogAllowedTime) {
            nextLogAllowedTime = now + 1.0f;
            String hull = (ship.getHullSpec() != null) ? ship.getHullSpec().getHullId() : "unknown";
            String name = (ship.getName() != null && !ship.getName().isEmpty()) ? ship.getName() : ship.getId();
            LOG.info("[ORA_AI] t=" + (Math.round(now * 10f) / 10f) + "s [ATTITUDE_JETS] " + name + " (" + hull
                    + ") reason=" + reason + " ammo=" + ammo + " flux=" + Math.round(flux * 100f)
                    + "% yawErr=" + Math.round(yawErr) + "deg");
        }
    }
}
