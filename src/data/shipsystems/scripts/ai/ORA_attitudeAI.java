package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.*;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * AI for ORA Attitude Thrusters (ora_attitude — 0 flux, 3 charges).
 * Keeps ammo == 1 strictly for FLANK_FLIP, RUN_QUICKLY, EMERG_BACKOFF, MISSILE_DODGE, HAZARD_DODGE
 * and enforces a 2.5s..3.5s non-emergency cooldown to prevent gap-close charge burn.
 */
public class ORA_attitudeAI implements ShipSystemAIScript {

    private static final Logger LOG = Global.getLogger(ORA_attitudeAI.class);
    private static final float NON_EMERG_COOLDOWN = 3.5f;
    private static final float MIN_NON_EMERG_COOLDOWN = 2.5f;

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);
    private float nextLogAllowedTime, nextNonEmergAllowedTime;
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
        if (!ship.isAlive() || ship.isHulk()) return;

        SystemState sysState = system.getState();
        float now = engine.getTotalElapsedTime(false);
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE
                || sysState == SystemState.OUT || sysState == SystemState.COOLDOWN) {
            wasActiveOrDown = true;
        } else if (sysState == SystemState.IDLE && wasActiveOrDown) {
            wasActiveOrDown = false;
            float regenMult = (ship.getMutableStats() != null && ship.getMutableStats().getSystemRegenBonus() != null)
                    ? Math.max(1f, ship.getMutableStats().getSystemRegenBonus().getBonusMult()) : 1f;
            nextNonEmergAllowedTime = now + Math.max(MIN_NON_EMERG_COOLDOWN, NON_EMERG_COOLDOWN / regenMult);
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;
        if (sysState != SystemState.IDLE || system.isOutOfAmmo() || system.getAmmo() <= 0
                || !system.canBeActivated() || ship.isShipSystemDisabled() || ship.controlsLocked()
                || (ship.getTravelDrive() != null && ship.getTravelDrive().isActive())
                || !AIUtils.canUseSystemThisFrame(ship)) return;

        ShipEngineControllerAPI engines = ship.getEngineController();
        if (engines != null && (engines.isFlamedOut() || engines.isDisabled())) return;
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) return;

        int ammo = system.getAmmo();
        int maxAmmo = Math.max(1, system.getMaxAmmo());
        int reserveMin = Math.max(2, maxAmmo - 1);
        float flux = (ship.getFluxTracker() != null) ? ship.getFluxTracker().getFluxLevel() : 0f;
        boolean shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        boolean backingOff = flags.hasFlag(AIFlags.BACKING_OFF) || flags.hasFlag(AIFlags.BACK_OFF);
        boolean incoming = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);

        // Priority 1 (ammo >= 1, bypasses non-emergency cooldown): survival/emergency only
        Object flipUntil = ship.getCustomData().get(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (!ship.isRetreating() && flipUntil instanceof Float && now <= (Float) flipUntil) {
            activate("FLANK_FLIP", ammo, flux, 0f, now); return;
        }
        if (flags.hasFlag(AIFlags.RUN_QUICKLY)) { activate("RUN_QUICKLY", ammo, flux, 0f, now); return; }
        if (backingOff && (flux > 0.72f || ship.getHullLevel() < 0.40f)) {
            activate("EMERG_BACKOFF", ammo, flux, 0f, now); return;
        }
        if (missileDangerDir != null && ((shieldsOff && (flux >= 0.25f || ship.getHullLevel() < 0.80f))
                || flux > 0.65f || ship.getHullLevel() < 0.50f)) {
            activate("MISSILE_DODGE", ammo, flux, 0f, now); return;
        }
        if ((flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                && (incoming || flux > 0.35f || ship.getHullLevel() < 0.75f))
                || (flags.hasFlag(AIFlags.AVOIDING_BORDER) && (incoming || flux > 0.50f))) {
            activate("HAZARD_DODGE", ammo, flux, 0f, now); return;
        }

        float moveDestDist = Float.NaN;
        float moveDestAngle = Float.NaN;
        if (flags.hasFlag(AIFlags.MOVEMENT_DEST)) {
            Object dest = flags.getCustom(AIFlags.MOVEMENT_DEST);
            if (dest instanceof Vector2f && ship.getLocation() != null) {
                Vector2f destVec = (Vector2f) dest;
                moveDestDist = MathUtils.getDistance(ship.getLocation(), destVec);
                if (moveDestDist > 10f) moveDestAngle = VectorUtils.getAngle(ship.getLocation(), destVec);
            }
        }
        boolean hasTransit = !Float.isNaN(moveDestDist) && moveDestDist > ORA_broadsideShipAI.WAYPOINT_TRANSIT_MIN_DIST;
        boolean hasDest = !Float.isNaN(moveDestDist) && moveDestDist > ORA_broadsideShipAI.WAYPOINT_HOLD_RADIUS;
        boolean isBroadsider = ship.getVariant() != null && ship.getVariant().hasHullMod("ora_shield");
        float crossingAngle = isBroadsider ? ORA_broadsideShipAI.getCrossingAngle(engine, ship)
                : (hasTransit ? moveDestAngle : Float.NaN);
        boolean isCrossing = !Float.isNaN(crossingAngle);

        ShipAPI effTarget = (target != null && target.isAlive() && !target.isHulk()) ? target : ship.getShipTarget();
        if (!isCrossing && incoming && !backingOff && effTarget != null && effTarget.isAlive() && !effTarget.isHulk()
                && (flux > 0.45f || ship.getHullLevel() < 0.78f
                || (shieldsOff && (flux >= 0.15f || ship.getHullLevel() < 0.88f) && MathUtils.getDistance(ship, effTarget) < 850f))) {
            float rb = MathUtils.getShortestRotation(ship.getFacing(),
                    VectorUtils.getAngle(ship.getLocation(), effTarget.getLocation()));
            float pref = flags.hasFlag(AIFlags.PREFER_LEFT_BROADSIDE) ? 90f
                    : (flags.hasFlag(AIFlags.PREFER_RIGHT_BROADSIDE) ? -90f : (rb >= 0f ? 90f : -90f));
            float emergYaw = Math.abs(MathUtils.getShortestRotation(pref, rb));
            if (emergYaw > 100f) { activate("URGENT_YAW", ammo, flux, emergYaw, now); return; }
        }

        // Everything below preserves ammo == 1 reserve and enforces non-emergency cooldown
        if (ammo < reserveMin || now < nextNonEmergAllowedTime) return;

        boolean pursuing = flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN);
        boolean anchored = !Float.isNaN(moveDestDist) && moveDestDist <= ORA_broadsideShipAI.WAYPOINT_HOLD_RADIUS && !pursuing;
        boolean heavyThreat = ORA_broadsideShipAI.isUnderHeavyThreat(engine, ship)
                || ORA_broadsideShipAI.isInCrossfire(engine, ship);

        float sprintAngle = !Float.isNaN(crossingAngle) ? crossingAngle : moveDestAngle;
        if (Float.isNaN(sprintAngle) && effTarget != null && effTarget.isAlive() && !effTarget.isHulk() && ship.getLocation() != null) {
            sprintAngle = VectorUtils.getAngle(ship.getLocation(), effTarget.getLocation());
        }
        float noseErr = !Float.isNaN(sprintAngle)
                ? Math.abs(MathUtils.getShortestRotation(ship.getFacing(), sprintAngle)) : 0f;
        boolean noseAligned = !Float.isNaN(sprintAngle) && noseErr <= 45f;

        if (hasTransit && !heavyThreat && !backingOff && flux < 0.45f && ship.getHullLevel() > 0.50f && noseAligned
                && (ammo >= maxAmmo || (moveDestDist > 1400f && flux < 0.35f))) {
            activate("TRANSIT", ammo, flux, noseErr, now); return;
        }

        if (effTarget == null || !effTarget.isAlive() || effTarget.isHulk()) return;

        float dist = MathUtils.getDistance(ship, effTarget);
        float gunRange = ORA_broadsideShipAI.getBroadsideGunRange(engine, ship);
        float relBearing = MathUtils.getShortestRotation(ship.getFacing(),
                VectorUtils.getAngle(ship.getLocation(), effTarget.getLocation()));
        float desiredOffset = flags.hasFlag(AIFlags.PREFER_LEFT_BROADSIDE) ? 90f
                : (flags.hasFlag(AIFlags.PREFER_RIGHT_BROADSIDE) ? -90f : (relBearing >= 0f ? 90f : -90f));
        float yawErr = Math.abs(MathUtils.getShortestRotation(desiredOffset, relBearing));

        boolean capVsFrig = ship.isCapital() && effTarget.isFrigate() && !hasTransit;
        boolean cautiousHold = ORA_broadsideShipAI.getCaptainAggression(ship) < -0.2f && !pursuing && !hasDest;
        boolean allowGap = !heavyThreat && !capVsFrig && !cautiousHold
                && !backingOff && !anchored && ship.getHullLevel() > 0.55f && gunRange > 0f && flux < 0.50f;

        // Gap-closing sprints only fire once aligned bow-first along crossing course; never while broadside-locked
        if (allowGap && (!isBroadsider || isCrossing) && noseAligned) {
            if (ammo >= maxAmmo && dist > gunRange * 1.28f) {
                activate("CLOSE_GAP", ammo, flux, noseErr, now); return;
            }
            if (pursuing && dist > gunRange * 1.48f) {
                activate("LONG_GAP_SPRINT", ammo, flux, noseErr, now); return;
            }
        }

        boolean strafeL = engines != null && engines.isStrafingLeft();
        boolean strafeR = engines != null && engines.isStrafingRight();
        boolean isStrafing = strafeL ^ strafeR;
        float alignedLatVel = 0f;
        if (isStrafing && ship.getVelocity() != null) {
            double rad = Math.toRadians(ship.getFacing());
            float lat = ship.getVelocity().x * (-(float) FastTrig.sin(rad)) + ship.getVelocity().y * (float) FastTrig.cos(rad);
            alignedLatVel = strafeL ? lat : -lat;
        }
        boolean allowBroadsideYaw = !isCrossing && !hasTransit && dist <= Math.max(900f, gunRange * 1.15f);

        if (collisionDangerDir != null && (backingOff || shieldsOff || flux > 0.55f)) {
            activate("COLLISION", ammo, flux, yawErr, now);
        } else if (missileDangerDir != null && (flux > 0.42f || backingOff || (engines != null && engines.isAcceleratingBackwards()))) {
            activate("MISSILE_EVADE", ammo, flux, yawErr, now);
        } else if (isStrafing && incoming && (flux > 0.45f
                || (shieldsOff && (flux >= 0.15f || ship.getHullLevel() <= 0.85f)) || (dist < 850f && flux > 0.25f))) {
            activate("STRAFE_EVADE", ammo, flux, yawErr, now);
        } else if (!isCrossing && isStrafing && dist < 1500f && alignedLatVel < -Math.max(1f, ship.getMaxSpeed()) * 0.15f) {
            activate("STRAFE_REVERSAL", ammo, flux, yawErr, now);
        } else if (allowBroadsideYaw && dist < 1200f && yawErr > 60f) {
            activate("REALIGN_YAW", ammo, flux, yawErr, now);
        } else if (backingOff && flux > 0.58f) {
            activate("PRESSURED_BACKOFF", ammo, flux, yawErr, now);
        } else if (!isCrossing && ammo >= maxAmmo && isStrafing && incoming && dist < 1600f && flux < 0.60f) {
            activate("STRAFE_BURST", ammo, flux, yawErr, now);
        } else if (allowBroadsideYaw && ammo >= maxAmmo && dist < 1300f && yawErr > 45f) {
            activate("SNAP_YAW", ammo, flux, yawErr, now);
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
