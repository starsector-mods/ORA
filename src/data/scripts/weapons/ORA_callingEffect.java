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
            if (weapon.getRange() > 0f) {
                pdRange = Math.min(pdRange, weapon.getRange());
            }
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

            float aimAngle = VectorUtils.getAngle(weaponLoc, lead);
            if (isFriendlyShipBlockingLineOfFire(engine, ship, weaponLoc, aimAngle, Math.max(pdRange, 750f))) {
                return;
            }

            engine.spawnProjectile(
                    ship,
                    weapon,
                    "ora_choir",
                    weaponLoc,
                    aimAngle,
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
     * non-fighter ship's collision circle sits along the spawned PD bolt's flight path
     * (including allies behind close-in missiles).
     */
    private static boolean isFriendlyShipBlockingLineOfFire(CombatEngineAPI engine, ShipAPI self,
            Vector2f muzzle, float aimAngle, float maxRayRange) {
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty() || maxRayRange <= 1f) {
            return false;
        }
        double rad = Math.toRadians(aimAngle);
        float dirX = (float) Math.cos(rad);
        float dirY = (float) Math.sin(rad);
        float ax = muzzle.x;
        float ay = muzzle.y;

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
            float dx = loc.x - ax;
            float dy = loc.y - ay;
            float along = dx * dirX + dy * dirY;
            float r = other.getCollisionRadius();
            if (along <= 0f || along > maxRayRange + r) {
                continue;
            }
            float clamped = Math.max(0f, Math.min(maxRayRange, along));
            float px = loc.x - (ax + clamped * dirX);
            float py = loc.y - (ay + clamped * dirY);
            float clearR = r + 12f;
            if (px * px + py * py <= clearR * clearR) {
                return true;
            }
        }
        return false;
    }
}
