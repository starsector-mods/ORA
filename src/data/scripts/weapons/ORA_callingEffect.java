//By Tartiflette
package data.scripts.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;
import org.magiclib.util.MagicTargeting;

public class ORA_callingEffect implements EveryFrameWeaponEffectPlugin {

    private static final float BASE_PD_RANGE = 500f;
    private static final float BASE_PROJ_SPEED = 1000f;

    private final IntervalUtil timer = new IntervalUtil(0.2f, 0.2f);
    private final Vector2f scratchRelVel = new Vector2f();
    private MissileAPI secondaryTarget = null;

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || engine.isPaused() || weapon == null) {
            return;
        }

        ShipAPI ship = weapon.getShip();
        // Only act as makeshift PD when idle (never during chargeup, firing, or cooldown)
        if (ship == null || !ship.isAlive()
                || weapon.getCooldownRemaining() != 0f
                || weapon.isFiring()
                || weapon.getChargeLevel() > 0f) {
            return;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }

        if (ship.isPhased()
                || ship.isHoldFire()
                || ship.isHoldFireOneFrame()
                || ship.controlsLocked()
                || ship.getFluxTracker() == null
                || ship.getFluxTracker().isOverloaded()
                || ship.getFluxTracker().isVenting()
                || weapon.isDisabled()
                || weapon.isForceDisabled()) {
            return;
        }

        Vector2f weaponLoc = weapon.getLocation();
        if (weaponLoc == null) {
            return;
        }

        float pdRange = BASE_PD_RANGE;
        float projSpeed = BASE_PROJ_SPEED;
        if (ship.getMutableStats() != null) {
            pdRange = ship.getMutableStats().getEnergyWeaponRangeBonus().computeEffective(BASE_PD_RANGE);
            projSpeed = BASE_PROJ_SPEED
                    * ship.getMutableStats().getEnergyProjectileSpeedMult().getModifiedValue()
                    * ship.getMutableStats().getProjectileSpeedMult().getModifiedValue();
        }

        if (secondaryTarget == null
                || !engine.isEntityInPlay(secondaryTarget)
                || secondaryTarget.isFading()
                || secondaryTarget.isFizzling()
                || Math.abs(
                        MathUtils.getShortestRotation(
                                weapon.getCurrAngle(),
                                VectorUtils.getAngle(
                                        weaponLoc,
                                        secondaryTarget.getLocation()
                                )
                        )
                ) > 50f
                || !MathUtils.isWithinRange(secondaryTarget, weaponLoc, pdRange)) {

            secondaryTarget = (MissileAPI) MagicTargeting.randomMissile(
                    ship,
                    MagicTargeting.missilePriority.DAMAGE_PRIORITY,
                    weaponLoc,
                    weapon.getCurrAngle(),
                    90,
                    (int) pdRange
            );
        }

        if (secondaryTarget != null && secondaryTarget.getLocation() != null) {
            Vector2f shipVel = ship.getVelocity();
            Vector2f tgtVel = secondaryTarget.getVelocity();
            if (shipVel != null && tgtVel != null) {
                Vector2f.sub(tgtVel, shipVel, scratchRelVel);
            } else if (tgtVel != null) {
                scratchRelVel.set(tgtVel);
            } else {
                scratchRelVel.set(0f, 0f);
            }

            // Spawned projectile inherits ship.getVelocity(), so solve intercept in ship-relative frame
            Vector2f lead = AIUtils.getBestInterceptPoint(
                    weaponLoc,
                    Math.max(100f, projSpeed),
                    secondaryTarget.getLocation(),
                    scratchRelVel
            );

            if (lead == null) {
                lead = secondaryTarget.getLocation();
            }

            if (isFriendlyShipBlockingLineOfFire(engine, ship, weaponLoc, lead)) {
                return;
            }

            engine.spawnProjectile(
                    ship,
                    weapon,
                    "ora_choir",
                    weaponLoc,
                    VectorUtils.getAngle(weaponLoc, lead),
                    shipVel
            );

            Global.getSoundPlayer().playSound(
                    "ora_choir",
                    1,
                    1,
                    weaponLoc,
                    shipVel
            );

            if (MagicRender.screenCheck(0.1f, weaponLoc)) {
                engine.addHitParticle(
                        weaponLoc,
                        shipVel,
                        10 + 12 * (float) Math.random(),
                        1,
                        0.12f,
                        new Color(100, 255, 200, 255)
                );
            }
        }
    }

    /**
     * Lightweight zero-allocation friendly-fire LOS check: returns true if a friendly
     * non-fighter ship's collision circle sits directly between turret muzzle and aim point.
     */
    private static boolean isFriendlyShipBlockingLineOfFire(CombatEngineAPI engine, ShipAPI self,
            Vector2f muzzle, Vector2f aimPoint) {
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty()) {
            return false;
        }
        float ax = muzzle.x;
        float ay = muzzle.y;
        float dx = aimPoint.x - ax;
        float dy = aimPoint.y - ay;
        float segLenSq = dx * dx + dy * dy;
        if (segLenSq < 1f) {
            return false;
        }

        int owner = self.getOwner();
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI other = ships.get(i);
            if (other == null || other == self || other.getOwner() != owner
                    || other.isFighter() || !other.isAlive() || other.isHulk() || other.isPhased()) {
                continue;
            }
            Vector2f loc = other.getLocation();
            if (loc == null) {
                continue;
            }
            float t = ((loc.x - ax) * dx + (loc.y - ay) * dy) / segLenSq;
            if (t <= 0f || t >= 1f) {
                continue;
            }
            float closestX = ax + t * dx;
            float closestY = ay + t * dy;
            float px = loc.x - closestX;
            float py = loc.y - closestY;
            float r = other.getCollisionRadius();
            if (px * px + py * py <= r * r) {
                return true;
            }
        }
        return false;
    }
}
