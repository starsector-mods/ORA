package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Attitude Thrusters (ora_attitude — 0 flux, 3 charges, 20s regen).
 * Banks charges for encirclement breakaways, broadside flank flips, and urgent yaw
 * acquisitions; uses full-rack surplus (3/3 charges) for proactive repositioning.
 */
public class ORA_attitudeAI implements ShipSystemAIScript {

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);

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

        if (system.isActive() || system.isCoolingDown() || system.isOutOfAmmo() || !AIUtils.canUseSystemThisFrame(ship)) {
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

        // Priority 1 (may use last charge): encirclement breakaway, flank flip, emergency escape, collision dodge
        Object flipUntilObj = ship.getCustomData().get(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (flipUntilObj instanceof Float && engine.getTotalElapsedTime(false) <= (Float) flipUntilObj) {
            ship.useSystem();
            return;
        }

        if (flags.hasFlag(AIFlags.RUN_QUICKLY)
                || (backingOff && (fluxLevel > 0.65f || ship.getHullLevel() < 0.45f))
                || (collisionDangerDir != null && (backingOff || shieldsOff || fluxLevel > 0.55f))) {
            ship.useSystem();
            return;
        }

        ShipAPI effectiveTarget = (target != null && target.isAlive()) ? target : ship.getShipTarget();
        if (effectiveTarget == null || !effectiveTarget.isAlive()) {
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
            ship.useSystem();
            return;
        }

        // Priority 2 (keep 1 emergency charge in reserve): strong realignment or pressured back-off
        if (ammo >= 2) {
            if ((dist < 1400f && yawError > 52f) || (backingOff && fluxLevel > 0.50f)) {
                ship.useSystem();
                return;
            }
        }

        // Priority 3 (full rack — 3/3 charges): moderate broadside snap or offensive closing without wasting regen
        if (ammo >= 3) {
            if (dist < 1500f && yawError > 38f) {
                ship.useSystem();
                return;
            }
            if ((flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN))
                    && dist > 1050f && fluxLevel < 0.45f) {
                ship.useSystem();
            }
        }
    }
}
