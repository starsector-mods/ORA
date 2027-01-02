//By Tartiflette
package data.scripts.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;

public class ORA_sempiternalEffect implements EveryFrameWeaponEffectPlugin {

    private static final float FLUX_DECAY_RATE = 0.5f;
    private static final float MAX_EXTRA_FLUX_MULT = 1f;
    private boolean IN = true, OUT = false;
    private float prevChargeLevel = 0f;
    private float flux = 0f;
    private final IntervalUtil time = new IntervalUtil(0.0333f, 0.1f);

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || engine.isPaused()) {
            return;
        }

        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || weapon.isDisabled()) {
            flux = 0f;
            IN = true;
            OUT = false;
            prevChargeLevel = 0f;
            return;
        }

        float chargeLevel = weapon.getChargeLevel();
        boolean rising = chargeLevel > prevChargeLevel + 0.0001f;
        boolean falling = chargeLevel < prevChargeLevel - 0.0001f;
        prevChargeLevel = chargeLevel;

        // Smoothly decay accumulated extra flux when not at full charge (prevents tap-fire reset exploit)
        if (chargeLevel < 1f && flux > 0f) {
            flux = Math.max(0f, flux - amount * FLUX_DECAY_RATE);
        }

        // Only check firing weapons
        if (chargeLevel > 0f) {
            if (IN && rising) {
                // chargeup sound
                IN = false;
                Global.getSoundPlayer().playSound("ora_sempiternal_in", 1, 1, weapon.getLocation(), ship.getVelocity());
                // chargeup flash
                if (MagicRender.screenCheck(0.1f, weapon.getLocation())) {
                    engine.addHitParticle(
                            weapon.getLocation(),
                            ship.getVelocity(),
                            50,
                            1,
                            0.25f,
                            new Color(255, 175, 255, 255)
                    );
                }
            } else if (chargeLevel == 1f) {
                // fire loop
                OUT = true;
                IN = false;
                Global.getSoundPlayer().playLoop("ora_sempiternal_loop", weapon, 1, 1, weapon.getLocation(), ship.getVelocity());
            } else if (falling) {
                // Re-arm IN on any falling edge so re-triggering after an aborted chargeup replays spool sound
                if (OUT) {
                    OUT = false;
                    Global.getSoundPlayer().playSound("ora_sempiternal_out", 1, 1, weapon.getLocation(), ship.getVelocity());
                }
                IN = true;
            }

            // random delay
            time.advance(amount);
            if (time.intervalElapsed()) {
                boolean visible = MagicRender.screenCheck(0.1f, weapon.getLocation());
                // charge unstable particles
                if (visible) {
                    engine.addHitParticle(
                            MathUtils.getRandomPointInCircle(weapon.getLocation(), weapon.getChargeLevel() * 15f),
                            ship.getVelocity(),
                            5f + (float) Math.random() * weapon.getChargeLevel() * 15f,
                            1,
                            0.1f + 0.25f * (float) Math.random() * weapon.getChargeLevel(),
                            new Color(200, 100, 255, 255)
                    );
                }

                // weapon is actually firing
                if (weapon.getChargeLevel() == 1f) {
                    // EXTRA FLUX (scaled by live ship flux-cost and RoF modifiers; respects no_weapon_flux)
                    // Caps at +100% extra (2.0x total flux generation)
                    float rofMult = (ship.getMutableStats() != null)
                            ? Math.max(0.25f, ship.getMutableStats().getEnergyRoFMult().getModifiedValue()) : 1f;
                    flux = Math.min(flux + (time.getElapsed() * rofMult) / 2f, MAX_EXTRA_FLUX_MULT);
                    if (weapon.getFluxCostToFire() > 0f && ship.getFluxTracker() != null) {
                        float liveFps = weapon.getDerivedStats().getFluxPerSecond();
                        if (ship.getMutableStats() != null) {
                            liveFps = ship.getMutableStats().getEnergyWeaponFluxCostMod().computeEffective(liveFps)
                                    * Math.max(0f, rofMult);
                        }
                        ship.getFluxTracker().increaseFlux(time.getElapsed() * liveFps * flux, false);
                    }

                    if (visible) {
                        // CENTRAL GLOW
                        engine.addHitParticle(
                                weapon.getLocation(),
                                ship.getVelocity(),
                                20f + (float) Math.random() * 20f,
                                1,
                                0.2f + 0.2f * (float) Math.random(),
                                new Color(200, 100, 255, 255)
                        );

                        // FLARE
                        Vector2f loc = new Vector2f(weapon.getLocation());
                        Vector2f.sub(loc, ship.getLocation(), loc);
                        VectorUtils.rotate(loc, -ship.getFacing(), loc);

                        MagicRender.objectspace(
                                Global.getSettings().getSprite("misc", "ora_flare1"),
                                ship,
                                loc,
                                new Vector2f(),
                                (Vector2f) (new Vector2f(200, 10)).scale(0.75f + 0.25f * (float) Math.random()),
                                new Vector2f(),
                                90f - ship.getFacing(),
                                -ship.getAngularVelocity(),
                                true,
                                new Color(255, 200, 200, 128),
                                true,
                                0.05f,
                                time.getMaxInterval() / 2f,
                                0.05f,
                                false
                        );

                        MagicRender.objectspace(
                                Global.getSettings().getSprite("misc", "ora_flare2"),
                                ship,
                                loc,
                                new Vector2f(),
                                (Vector2f) (new Vector2f(300, 30)).scale(0.5f + (float) Math.random()),
                                new Vector2f(),
                                90f - ship.getFacing(),
                                -ship.getAngularVelocity(),
                                true,
                                new Color(255, 100, 200, 255),
                                true,
                                0.05f,
                                time.getMaxInterval(),
                                0.05f,
                                false
                        );
                    }
                }
            }
        } else {
            // weapon isn't firing
            IN = true;
            OUT = false;
            prevChargeLevel = 0f;
        }
    }
}