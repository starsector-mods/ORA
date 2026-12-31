package data.scripts.weapons;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.OnHitEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import java.awt.Color;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;

public class ORA_invoked_effect implements OnHitEffectPlugin {

    private static final float BLASTER_SLOW = 0.25f;
    private static final float INVOKED_SLOW = 0.12f;
    private static final float MIN_HIT_SCALE = 0.55f;
    private static final float MIN_SPEED_FRAC = 0.25f;
    private static final float SHIELD_MIN_SPEED_FRAC = 0.60f;

    @Override
    public void onHit(DamagingProjectileAPI projectile, CombatEntityAPI target, Vector2f point, boolean shieldHit, ApplyDamageResultAPI damageResult, CombatEngineAPI engine) {
        if (projectile == null || target == null || target.getVelocity() == null || point == null || engine == null) {
            return;
        }
        if (target.getOwner() == projectile.getOwner()) {
            return;
        }

        float baseSlow = "ora_invokedS".equals(projectile.getProjectileSpecId()) ? INVOKED_SLOW : BLASTER_SLOW;
        float mult = shieldHit ? 0.5f : 1f;

        // Effect scales with energy weapon damage modifiers
        if (projectile.getSource() != null
                && projectile.getSource().getMutableStats() != null
                && projectile.getSource().getMutableStats().getEnergyWeaponDamageMult() != null) {
            mult *= projectile.getSource().getMutableStats().getEnergyWeaponDamageMult().getModifiedValue();
        }

        // Scale velocity dampening by target hull size so slow capitals aren't crippled harder than frigates
        float sizeMult = 1.0f;
        if (target instanceof ShipAPI) {
            HullSize size = ((ShipAPI) target).getHullSize();
            if (size == HullSize.DESTROYER) {
                sizeMult = 0.90f;
            } else if (size == HullSize.CRUISER) {
                sizeMult = 0.72f;
            } else if (size == HullSize.CAPITAL_SHIP) {
                sizeMult = 0.50f;
            }
        }

        float scaleFactor = Math.max(MIN_HIT_SCALE, 1f - (baseSlow * mult * sizeMult));
        Vector2f vel = target.getVelocity();
        float currSpeed = vel.length();
        if (currSpeed > 0.01f) {
            float newSpeed = currSpeed * scaleFactor;
            if (target instanceof ShipAPI) {
                float minFrac = shieldHit ? SHIELD_MIN_SPEED_FRAC : MIN_SPEED_FRAC;
                float minSpeed = ((ShipAPI) target).getMaxSpeed() * minFrac;
                if (currSpeed <= minSpeed) {
                    scaleFactor = 1f;
                } else if (newSpeed < minSpeed) {
                    scaleFactor = minSpeed / currSpeed;
                }
            }
            vel.scale(scaleFactor);
        }

        if (MagicRender.screenCheck(0.1f, point)) {
            engine.addSmoothParticle(
                    point,
                    MathUtils.getPoint(
                            new Vector2f(),
                            150,
                            VectorUtils.getAngle(target.getLocation(), point)
                    ),
                    100,
                    0.75f,
                    0.5f,
                    new Color(255, 25, 200)
            );
        }
    }
}
