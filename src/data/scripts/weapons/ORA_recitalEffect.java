//By Tartiflette
package data.scripts.weapons;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;

public class ORA_recitalEffect implements EveryFrameWeaponEffectPlugin {

    private static final float BASE_REFIRE = 0.25f;
    private static final float MIN_REFIRE = 0.15f;
    private static final float RESET_DELAY = 0.35f;
    private static final int MAX_RAMP_SHOTS = 10;

    private int shotsFired = 0;
    private float resetTimer = 0f;
    private boolean firedThisShot = false;

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || engine.isPaused()) {
            return;
        }

        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || weapon.isDisabled()) {
            shotsFired = 0;
            resetTimer = 0f;
            firedThisShot = false;
            return;
        }

        if (weapon.isFiring()) {
            resetTimer = RESET_DELAY;

            if (weapon.getChargeLevel() >= 1f) {
                if (!firedThisShot) {
                    firedThisShot = true;
                    shotsFired = Math.min(MAX_RAMP_SHOTS, shotsFired + 1);

                    // Linearly ramp across shots 1 -> 10:
                    // Shot 1 (t=0): cd=0.25s (120 DPS), extraFlux=+100% (48/shot = 192 FPS, 1.60 f/d)
                    // Shot 5 (t=4/9): cd=0.206s (146 DPS), extraFlux=+55.6% (37.3/shot = 181.6 FPS)
                    // Shot 10 (t=1): cd=0.15s (200 DPS), extraFlux=+0% (24/shot = 160 FPS, 0.80 f/d)
                    float t = Math.max(0f, Math.min(1f, (shotsFired - 1) / (float) (MAX_RAMP_SHOTS - 1)));

                    float rofMod = ship.getMutableStats() != null
                            ? ship.getMutableStats().getEnergyRoFMult().getModifiedValue()
                            : 1f;
                    float rof = rofMod > 0f ? (1f / rofMod) : 1f;

                    float cd = (BASE_REFIRE - (BASE_REFIRE - MIN_REFIRE) * t) * rof;
                    weapon.setRemainingCooldownTo(cd);

                    float extraFluxMult = 1.0f - t;
                    float liveFluxCost = weapon.getFluxCostToFire();
                    if (liveFluxCost > 0f && extraFluxMult > 0f && ship.getFluxTracker() != null) {
                        ship.getFluxTracker().increaseFlux(liveFluxCost * extraFluxMult, false);
                    }
                }
            } else {
                firedThisShot = false;
            }
        } else {
            firedThisShot = false;
            // Only count down reset timer once refire cooldown has completed so slow-RoF debuffs or
            // high framerates never wipe the ramp while the trigger is held continuously.
            if (weapon.getCooldownRemaining() <= 0f && resetTimer > 0f) {
                resetTimer -= amount;
                if (resetTimer <= 0f) {
                    shotsFired = 0;
                    resetTimer = 0f;
                }
            }
        }
    }
}