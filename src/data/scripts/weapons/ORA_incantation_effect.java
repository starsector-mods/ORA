package data.scripts.weapons;

import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.OnHitEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import com.fs.starfarer.api.loading.DamagingExplosionSpec;
import java.awt.Color;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;

public class ORA_incantation_effect implements OnHitEffectPlugin {

    @Override
    public void onHit(DamagingProjectileAPI projectile, CombatEntityAPI target, Vector2f point, boolean shieldHit, ApplyDamageResultAPI damageResult, CombatEngineAPI engine) {
        if (projectile == null || point == null || engine == null) {
            return;
        }

        float damage = projectile.getDamageAmount();
        float maxSplash = 0.5f * damage;
        float minSplash = 0.25f * damage;
        float radius = Math.min(200f, damage * 0.25f);

        DamagingExplosionSpec boom = new DamagingExplosionSpec(
                0.05f,
                radius,
                0f,
                maxSplash,
                minSplash,
                CollisionClass.PROJECTILE_NO_FF,
                CollisionClass.PROJECTILE_NO_FF,
                2,
                5,
                0.5f,
                50,
                new Color(225, 100, 0, 64),
                new Color(200, 100, 25, 64)
        );
        boom.setDamageType(DamageType.FRAGMENTATION);
        boom.setShowGraphic(false);

        ShipAPI source = projectile.getSource();
        if (target instanceof ShipAPI) {
            engine.spawnDamagingExplosion(boom, source, point, false);
        } else {
            engine.spawnDamagingExplosion(boom, source, point);
        }

        if (MagicRender.screenCheck(1, point)) {
            engine.addSmoothParticle(
                    point,
                    new Vector2f(),
                    200,
                    1,
                    0.05f,
                    Color.WHITE
            );
            engine.addSmoothParticle(
                    point,
                    new Vector2f(),
                    200,
                    1,
                    0.1f,
                    Color.WHITE
            );
            engine.spawnExplosion(point, new Vector2f(), new Color(0, 50, 50, 255), 300, 0.15f);
        }
    }
}
