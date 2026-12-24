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
 * Uses strict charge reservations and inter-use spacing so ships always hold emergency
 * charges for flank flips, breakaways, and lethal threats while still using lateral thrust:
 * - Priority 1 (ammo >= 1, may spend last charge, bypasses spacing cooldown):
 *   deliberate/survival flank flips, encirclement breakaways (RUN_QUICKLY), critical
 *   back-off, lethal missile dodge (shields off / high flux / low hull), extreme close yaw (>80°).
 * - Priority 2 (ammo >= 2, keeps 1 emergency charge in reserve, >=3.5s spacing):
 *   mine/border hazards, threatened collision avoidance, heavy lateral strafe evasion under fire,
 *   true lateral inertia reversals (drifting opposite the commanded strafe direction),
 *   broadside yaw realignment (>58°), pressured back-off.
 * - Priority 3 (ammo >= 3, full rack only, >=3.5s spacing):
 *   proactive lateral strafe burst under fire, yaw snaps (>42°), distant pursuit, out-of-duel transit.
 */
public class ORA_attitudeAI implements ShipSystemAIScript {

    private static final Logger LOG = Global.getLogger(ORA_attitudeAI.class);
    private static final float NON_EMERG_COOLDOWN = 1.0f;

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);
    private float nextLogAllowedTime = 0f;
    private float nextNonEmergAllowedTime = 0f;
    private boolean wasActiveOrDown = false;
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

        // Stamp non-emergency cooldown when the system finishes its active/down/cooldown cycle and returns to IDLE
        SystemState sysState = system.getState();
        float nowFrame = engine.getTotalElapsedTime(false);
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE
                || sysState == SystemState.OUT || sysState == SystemState.COOLDOWN) {
            wasActiveOrDown = true;
        } else if (sysState == SystemState.IDLE && wasActiveOrDown) {
            wasActiveOrDown = false;
            nextNonEmergAllowedTime = nowFrame + NON_EMERG_COOLDOWN;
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

        float now = engine.getTotalElapsedTime(false);
        boolean nonEmergReady = now >= nextNonEmergAllowedTime;

        // Priority 1 (may spend last charge, bypasses spacing cooldown): true emergencies only
        Object flipUntilObj = ship.getCustomData().get(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (!ship.isRetreating() && flipUntilObj instanceof Float
                && now <= (Float) flipUntilObj) {
            activate("FLANK_FLIP", ammo, fluxLevel, 0f, true);
            return;
        }

        if (flags.hasFlag(AIFlags.RUN_QUICKLY)) {
            activate("RUN_QUICKLY", ammo, fluxLevel, 0f, true);
            return;
        }
        if (backingOff && (fluxLevel > 0.72f || ship.getHullLevel() < 0.40f)) {
            activate("EMERG_BACKOFF", ammo, fluxLevel, 0f, true);
            return;
        }
        if (missileDangerDir != null
                && ((shieldsOff && (fluxLevel >= 0.25f || ship.getHullLevel() < 0.80f))
                || fluxLevel > 0.65f || ship.getHullLevel() < 0.50f)) {
            activate("MISSILE_DODGE", ammo, fluxLevel, 0f, true);
            return;
        }

        ShipAPI effectiveTarget = (target != null && target.isAlive() && !target.isHulk()) ? target : ship.getShipTarget();
        if (effectiveTarget == null || !effectiveTarget.isAlive() || effectiveTarget.isHulk()) {
            // Out-of-duel waypoint transit: willing to spend down to 2 charges (or last charge if safe)
            if (nonEmergReady && ammo >= 2
                    && flags.hasFlag(AIFlags.MOVEMENT_DEST) && fluxLevel < 0.45f) {
                activate("TRANSIT", ammo, fluxLevel, 0f, false);
            }
            return;
        }

        float dist = MathUtils.getDistance(ship, effectiveTarget);
        float gunRange = ORA_broadsideShipAI.getBroadsideGunRange(engine, ship);
        float angleToTarget = VectorUtils.getAngle(ship.getLocation(), effectiveTarget.getLocation());
        float relBearing = MathUtils.getShortestRotation(ship.getFacing(), angleToTarget);

        // Determine desired broadside angle (+90 for port, -90 for starboard)
        float desiredBroadsideOffset;
        if (flags.hasFlag(AIFlags.PREFER_LEFT_BROADSIDE)) {
            desiredBroadsideOffset = 90f;
        } else if (flags.hasFlag(AIFlags.PREFER_RIGHT_BROADSIDE)) {
            desiredBroadsideOffset = -90f;
        } else {
            desiredBroadsideOffset = relBearing >= 0f ? 90f : -90f;
        }
        float yawError = Math.abs(MathUtils.getShortestRotation(desiredBroadsideOffset, relBearing));

        // Priority 1 (extreme close-range yaw emergency): broadside nearly inverted at close quarters
        if (dist < 1100f && yawError > 80f) {
            activate("URGENT_YAW", ammo, fluxLevel, yawError, true);
            return;
        }

        if (!nonEmergReady) {
            return;
        }

        // Priority 2 (ammo >= 2, keeps 1 emergency charge in reserve):
        // prioritize closing gaps & real hazards so slow broadsiders sprint -> maneuver -> fire
        if (ammo >= 2) {
            if (!backingOff && ship.getHullLevel() > 0.55f && gunRange > 0f
                    && ((dist > gunRange * 0.85f && fluxLevel < 0.50f)
                    || (dist > gunRange * 1.15f && fluxLevel < 0.60f))) {
                activate("CLOSE_GAP", ammo, fluxLevel, yawError, false);
                return;
            }
            if ((flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                    && (incomingDamage || fluxLevel > 0.35f || ship.getHullLevel() < 0.75f))
                    || (flags.hasFlag(AIFlags.AVOIDING_BORDER) && (incomingDamage || fluxLevel > 0.50f))) {
                activate("HAZARD_DODGE", ammo, fluxLevel, yawError, false);
                return;
            }
            if (collisionDangerDir != null && (backingOff || shieldsOff || fluxLevel > 0.55f)) {
                activate("COLLISION", ammo, fluxLevel, yawError, false);
                return;
            }
            if (missileDangerDir != null && (fluxLevel > 0.42f || isReversing || backingOff)) {
                activate("MISSILE_EVADE", ammo, fluxLevel, yawError, false);
                return;
            }
            if (isStrafing && incomingDamage
                    && (fluxLevel > 0.45f
                    || (shieldsOff && (fluxLevel >= 0.15f || ship.getHullLevel() <= 0.85f))
                    || (dist < 850f && fluxLevel > 0.25f))) {
                activate("STRAFE_EVADE", ammo, fluxLevel, yawError, false);
                return;
            }
            // True lateral reversal: actually drifting opposite the commanded strafe direction
            if (isStrafing && dist < 1500f && alignedLatVel < -maxSpeed * 0.15f) {
                activate("STRAFE_REVERSAL", ammo, fluxLevel, yawError, false);
                return;
            }
            if (dist < 1300f && yawError > 58f) {
                activate("REALIGN_YAW", ammo, fluxLevel, yawError, false);
                return;
            }
            if (backingOff && fluxLevel > 0.58f) {
                activate("PRESSURED_BACKOFF", ammo, fluxLevel, yawError, false);
                return;
            }
        }

        // Far-out closing sprint: allow spending even the last charge when stranded safely outside fight
        if (ammo == 1 && !backingOff && !incomingDamage && fluxLevel < 0.30f && ship.getHullLevel() > 0.70f
                && dist > Math.max(1800f, gunRange * 1.25f)) {
            activate("LONG_GAP_SPRINT", ammo, fluxLevel, yawError, false);
            return;
        }

        // Priority 3 (full rack — 3/3 charges): proactive lateral strafe under fire, yaw snap, or closing
        if (ammo >= 3) {
            if (isStrafing && incomingDamage && dist < 1600f && fluxLevel < 0.60f) {
                activate("STRAFE_BURST", ammo, fluxLevel, yawError, false);
                return;
            }
            if (dist < 1400f && yawError > 42f) {
                activate("SNAP_YAW", ammo, fluxLevel, yawError, false);
                return;
            }
            if ((flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN))
                    && dist > 1100f && fluxLevel < 0.45f) {
                activate("PURSUIT", ammo, fluxLevel, yawError, false);
            }
        }
    }

    private void activate(String reason, int ammo, float fluxLevel, float yawError, boolean emergency) {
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
