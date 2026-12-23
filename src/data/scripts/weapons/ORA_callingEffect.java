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
    private MissileAPI secondaryTarget = null;

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || engine.isPaused()) {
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
                || ship.getFluxTracker().isOverloaded()
                || ship.getFluxTracker().isVenting()
                || weapon.isDisabled()) {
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
                                        weapon.getLocation(),
                                        secondaryTarget.getLocation()
                                )
                        )
                ) > 50f
                || !MathUtils.isWithinRange(secondaryTarget, weapon.getLocation(), pdRange)) {

            secondaryTarget = (MissileAPI) MagicTargeting.randomMissile(
                    ship,
                    MagicTargeting.missilePriority.DAMAGE_PRIORITY,
                    weapon.getLocation(),
                    weapon.getCurrAngle(),
                    90,
                    (int) pdRange
            );
        }

        if (secondaryTarget != null) {
            // Spawned projectile inherits ship.getVelocity(), so solve intercept in ship-relative frame
            Vector2f relVel = Vector2f.sub(secondaryTarget.getVelocity(), ship.getVelocity(), new Vector2f());
            Vector2f lead = AIUtils.getBestInterceptPoint(
                    weapon.getLocation(),
                    Math.max(100f, projSpeed),
                    secondaryTarget.getLocation(),
                    relVel
            );

            if (lead == null) {
                lead = secondaryTarget.getLocation();
            }

            engine.spawnProjectile(
                    ship,
                    weapon,
                    "ora_choir",
                    weapon.getLocation(),
                    VectorUtils.getAngle(
                            weapon.getLocation(),
                            lead
                    ),
                    ship.getVelocity()
            );

            Global.getSoundPlayer().playSound(
                    "ora_choir",
                    1,
                    1,
                    weapon.getLocation(),
                    ship.getVelocity()
            );

            if (MagicRender.screenCheck(0.1f, weapon.getLocation())) {
                engine.addHitParticle(
                        weapon.getLocation(),
                        ship.getVelocity(),
                        10 + 12 * (float) Math.random(),
                        1,
                        0.12f,
                        new Color(100, 255, 200, 255)
                );
            }
        }
    }
}