package data.scripts.weapons;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.OnHitEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.listeners.ApplyDamageResultAPI;
import org.lwjgl.util.vector.Vector2f;

public class ORA_pdEMP_effect implements OnHitEffectPlugin {

    @Override
    public void onHit(DamagingProjectileAPI projectile, CombatEntityAPI target, Vector2f point, boolean shieldHit, ApplyDamageResultAPI damageResult, CombatEngineAPI engine) {
        if (projectile == null || engine == null) {
            return;
        }

        if (target instanceof MissileAPI) {
            MissileAPI missile = (MissileAPI) target;
            if (missile.isFlare()
                    || (missile.getEngineController() != null && missile.getEngineController().isFlamedOut())) {
                return;
            }
            ShipAPI s = missile.getSource();
            boolean hasEccm = s != null
                    && s.getVariant() != null
                    && s.getVariant().getHullMods() != null
                    && s.getVariant().getHullMods().contains("eccm");
            float hpScale = 1f / Math.max(1f, missile.getMaxHitpoints() / 150f);
            if (hasEccm) {
                zap(engine, missile, projectile, 0.10f * hpScale, 0.20f * hpScale, 0.40f * Math.max(0.25f, hpScale));
            } else {
                zap(engine, missile, projectile, 0.15f * hpScale, 0.35f * hpScale, 0.60f * Math.max(0.25f, hpScale));
            }
        }
    }

    private void zap(CombatEngineAPI engine, MissileAPI missile, DamagingProjectileAPI projectile, float majorEffect, float normalEffect, float minorEffect) {
        float rand = (float) Math.random();

        if (missile.isFizzling() && !missile.isArmedWhileFizzling()) {
            rand = 1f;
        }

        // Effects are cumulative
        if (rand < minorEffect) {
            missile.flameOut();
        } else {
            return;
        }
        if (rand < normalEffect) {
            missile.setArmedWhileFizzling(false);
            missile.setArmingTime(60);
        } else {
            return;
        }
        if (rand < majorEffect) {
            engine.applyDamage(
                    missile,
                    missile.getLocation(),
                    100f,
                    DamageType.FRAGMENTATION,
                    0,
                    true,
                    true,
                    projectile.getSource()
            );
        }
    }
}
