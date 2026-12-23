package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipEngineControllerAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Attitude Thrusters (ora_attitude — 0 flux, 3 charges, 20s regen,
 * +100 flat MaxSpeed, +100% accel/decel, +15/+100% turn rate, +30/+200% turn accel).
 *
 * Uses charges for BOTH rotational broadside alignment AND lateral strafe maneuvering:
 * - Priority 1 (may spend last charge): encirclement breakaways, flank flips, emergency
 *   back-offs, torpedo/missile lateral evasion, collision/mine/border dodge, urgent yaw.
 * - Priority 2 (ammo >= 2, keeps 1 emergency charge): lateral strafe evasion under fire,
 *   fighting lateral inertia / strafe reversals on slow hulls, broadside yaw realignment,
 *   pressured back-off.
 * - Priority 3 (ammo >= 3, full rack): proactive lateral strafe orbiting / range control,
 *   moderate yaw snaps, pursuit / waypoint repositioning so 20s charge regen stays active.
 */
public class ORA_attitudeAI implements ShipSystemAIScript {

    private static final Logger LOG = Global.getLogger(ORA_attitudeAI.class);

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);
    private float nextLogAllowedTime = 0f;
    private boolean pendingConfirm = false;
    private int ammoBeforeUse = -1;
    private float confirmAtTime = 0f;
    private String lastReason = "";

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (ship == null || system == null || flags == null || engine == null || engine.isPaused()) {
            return;
        }
        if (!ship.isAlive() || ship.isHulk()) {
            return;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }

        if (pendingConfirm) {
            float now = engine.getTotalElapsedTime(false);
            if (now >= confirmAtTime) {
                pendingConfirm = false;
                if (ORA_broadsideShipAI.TELEMETRY_ENABLED
                        && system.getState() == SystemState.IDLE
                        && system.getAmmo() >= ammoBeforeUse) {
                    String hullId = (ship.getHullSpec() != null) ? ship.getHullSpec().getHullId() : "unknown";
                    String name = (ship.getName() != null && !ship.getName().isEmpty()) ? ship.getName() : ship.getId();
                    float t = Math.round(now * 10f) / 10f;
                    boolean flamedOut = ship.getEngineController() != null
                            && (ship.getEngineController().isFlamedOut() || ship.getEngineController().isDisabled());
                    boolean ov = ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting();
                    boolean td = ship.getTravelDrive() != null && ship.getTravelDrive().isActive();
                    LOG.info("[ORA_AI] t=" + t + "s [ATTITUDE_JETS_REJECTED] " + name + " (" + hullId + ") reason=" + lastReason
                            + " ammo=" + system.getAmmo() + " state=" + system.getState()
                            + " sysDis=" + ship.isShipSystemDisabled() + " ctrlLock=" + ship.controlsLocked()
                            + " flamedOut=" + flamedOut + " ov=" + ov + " td=" + td
                            + " canAct=" + system.canBeActivated());
                }
            }
        }

        if (system.getState() != SystemState.IDLE
                || system.isOutOfAmmo() || system.getAmmo() <= 0 || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()
                || (ship.getTravelDrive() != null && ship.getTravelDrive().isActive())
                || !AIUtils.canUseSystemThisFrame(ship)) {
            return;
        }
        // Starsector does not block ENGINE_MOD activation during flameout (only travelDrive is blocked);
        // skip voluntarily like vanilla maneuvering jets AI so charges are not wasted on dead engines.
        ShipEngineControllerAPI engines = ship.getEngineController();
        if (engines != null && (engines.isFlamedOut() || engines.isDisabled())) {
            return;
        }
        // ora_attitude costs 0 flux: never block at high flux, only while overloaded or venting
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return;
        }

        int ammo = system.getAmmo();
        float fluxLevel = ship.getFluxTracker() != null ? ship.getFluxTracker().getFluxLevel() : 0f;
        boolean shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        boolean backingOff = flags.hasFlag(AIFlags.BACKING_OFF) || flags.hasFlag(AIFlags.BACK_OFF);
        boolean incomingDamage = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);

        boolean strafingLeft = engines != null && engines.isStrafingLeft();
        boolean strafingRight = engines != null && engines.isStrafingRight();
        boolean isStrafing = strafingLeft ^ strafingRight;
        boolean isAccelerating = engines != null && engines.isAccelerating();
        boolean isReversing = engines != null && engines.isAcceleratingBackwards();

        // Signed lateral velocity along the ship's current strafe direction (negative = reversing lateral drift)
        float alignedLatVel = 0f;
        if (isStrafing && ship.getVelocity() != null) {
            double rad = Math.toRadians(ship.getFacing());
            float leftX = -(float) FastTrig.sin(rad);
            float leftY = (float) FastTrig.cos(rad);
            float latVel = ship.getVelocity().x * leftX + ship.getVelocity().y * leftY;
            alignedLatVel = strafingLeft ? latVel : -latVel;
        }
        float maxSpeed = Math.max(1f, ship.getMaxSpeed());

        // Priority 1 (may use last charge): breakaway, flank flip, emergency escape, lateral missile/mine/collision dodge
        Object flipUntilObj = ship.getCustomData().get(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (!ship.isRetreating() && flipUntilObj instanceof Float
                && engine.getTotalElapsedTime(false) <= (Float) flipUntilObj) {
            activate("FLANK_FLIP", ammo, fluxLevel, 0f);
            return;
        }

        if (flags.hasFlag(AIFlags.RUN_QUICKLY)) {
            activate("RUN_QUICKLY", ammo, fluxLevel, 0f);
            return;
        }
        if (backingOff && (fluxLevel > 0.65f || ship.getHullLevel() < 0.45f)) {
            activate("EMERG_BACKOFF", ammo, fluxLevel, 0f);
            return;
        }
        if (missileDangerDir != null
                && (shieldsOff || fluxLevel > 0.45f || ship.getHullLevel() < 0.65f
                || isStrafing || backingOff || isReversing)) {
            activate("MISSILE_DODGE", ammo, fluxLevel, 0f);
            return;
        }
        if (collisionDangerDir != null && (backingOff || shieldsOff || fluxLevel > 0.50f || isStrafing)) {
            activate("COLLISION", ammo, fluxLevel, 0f);
            return;
        }
        if (flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                || (flags.hasFlag(AIFlags.AVOIDING_BORDER) && (incomingDamage || fluxLevel > 0.45f))) {
            activate("HAZARD_DODGE", ammo, fluxLevel, 0f);
            return;
        }

        ShipAPI effectiveTarget = (target != null && target.isAlive() && !target.isHulk()) ? target : ship.getShipTarget();
        if (effectiveTarget == null || !effectiveTarget.isAlive() || effectiveTarget.isHulk()) {
            // Out-of-duel waypoint/lateral transit on full rack so 20s regen isn't wasted sitting at 3/3
            if (ammo >= 3 && (isStrafing || isAccelerating)
                    && flags.hasFlag(AIFlags.MOVEMENT_DEST) && fluxLevel < 0.35f) {
                activate("TRANSIT_LATERAL", ammo, fluxLevel, 0f);
            }
            return;
        }

        float dist = MathUtils.getDistance(ship, effectiveTarget);
        float angleToTarget = VectorUtils.getAngle(ship.getLocation(), effectiveTarget.getLocation());
        float relBearing = MathUtils.getShortestRotation(ship.getFacing(), angleToTarget);

        // Determine desired broadside angle (+85 for port, -85 for starboard)
        float desiredBroadsideOffset;
        if (flags.hasFlag(AIFlags.PREFER_LEFT_BROADSIDE)) {
            desiredBroadsideOffset = 85f;
        } else if (flags.hasFlag(AIFlags.PREFER_RIGHT_BROADSIDE)) {
            desiredBroadsideOffset = -85f;
        } else {
            desiredBroadsideOffset = relBearing >= 0f ? 85f : -85f;
        }
        float yawError = Math.abs(MathUtils.getShortestRotation(desiredBroadsideOffset, relBearing));

        // Priority 1 (combat emergency turn): large yaw deficit or explicit TURN_QUICKLY
        if (dist < 1500f && (flags.hasFlag(AIFlags.TURN_QUICKLY) || yawError > 65f)) {
            activate("URGENT_YAW", ammo, fluxLevel, yawError);
            return;
        }

        // Priority 2 (keep 1 emergency charge in reserve): lateral strafe evasion/reversals, realignment, pressured back-off
        if (ammo >= 2) {
            if (isStrafing && incomingDamage && (fluxLevel > 0.35f || shieldsOff || dist < 950f)) {
                activate("STRAFE_EVADE", ammo, fluxLevel, yawError);
                return;
            }
            if (isStrafing && dist < 1600f
                    && (alignedLatVel < maxSpeed * 0.45f || (backingOff && dist < 850f))) {
                activate("STRAFE_REVERSAL", ammo, fluxLevel, yawError);
                return;
            }
            if (dist < 1400f && yawError > 52f) {
                activate("REALIGN_YAW", ammo, fluxLevel, yawError);
                return;
            }
            if (backingOff && fluxLevel > 0.50f) {
                activate("PRESSURED_BACKOFF", ammo, fluxLevel, yawError);
                return;
            }
        }

        // Priority 3 (full rack — 3/3 charges): proactive lateral strafing, broadside yaw snap, or closing
        if (ammo >= 3) {
            if (isStrafing && dist < 2000f && fluxLevel < 0.65f) {
                activate("STRAFE_BURST", ammo, fluxLevel, yawError);
                return;
            }
            if (dist < 1500f && yawError > 38f) {
                activate("SNAP_YAW", ammo, fluxLevel, yawError);
                return;
            }
            if ((flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN)
                    || isAccelerating || isStrafing)
                    && dist > 950f && fluxLevel < 0.50f) {
                activate("PURSUIT", ammo, fluxLevel, yawError);
            }
        }
    }

    private void activate(String reason, int ammo, float fluxLevel, float yawError) {
        ship.useSystem();
        float now = engine.getTotalElapsedTime(false);
        pendingConfirm = true;
        ammoBeforeUse = ammo;
        confirmAtTime = now + 0.12f;
        lastReason = reason;
        if (ORA_broadsideShipAI.TELEMETRY_ENABLED && now >= nextLogAllowedTime) {
            nextLogAllowedTime = now + 1.0f;
            String hullId = (ship.getHullSpec() != null) ? ship.getHullSpec().getHullId() : "unknown";
            String name = (ship.getName() != null && !ship.getName().isEmpty()) ? ship.getName() : ship.getId();
            float t = Math.round(now * 10f) / 10f;
            LOG.info("[ORA_AI] t=" + t + "s [ATTITUDE_JETS] " + name + " (" + hullId + ") reason=" + reason
                    + " ammo=" + ammo + " flux=" + Math.round(fluxLevel * 100f) + "% yawErr=" + Math.round(yawError) + "deg");
        }
    }
}
