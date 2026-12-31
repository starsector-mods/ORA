package data.shipsystems.scripts;

import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;

/**
 * Solid State Capacitors — Supercooled Hyper-Cycle.
 *
 * Overclocks energy weapon capacitors for 4.0s: +100% energy fire rate (2.0x RoF,
 * halving chargeup, burst delay, and cooldown), -50% energy weapon flux cost
 * (keeping net flux/sec neutral), and +50% energy projectile velocity across
 * 2 regenerating charges.
 */
public class ORA_solid extends BaseShipSystemScript {

    public static final float ROF_BONUS_PCT = 100f;
    public static final float FLUX_COST_MULT = 0.50f;
    public static final float PROJ_SPEED_BONUS_PCT = 50f;

    private final String DESC_SPD = txt("sstm_solid2");
    private final String DESC_ROF = txt("sstm_solid3");
    private final String DESC_FLUX = txt("sstm_solid4");

    private static void clearStatMods(MutableShipStatsAPI stats, String id) {
        stats.getEnergyRoFMult().unmodify(id);
        stats.getEnergyWeaponFluxCostMod().unmodify(id);
        stats.getEnergyProjectileSpeedMult().unmodify(id);
    }

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        float clamped = Math.max(0f, Math.min(1f, effectLevel));
        if (clamped <= 0f) {
            clearStatMods(stats, id);
            return;
        }
        stats.getEnergyRoFMult().modifyPercent(id, ROF_BONUS_PCT * clamped);
        stats.getEnergyWeaponFluxCostMod().modifyMult(id, 1f - (1f - FLUX_COST_MULT) * clamped);
        stats.getEnergyProjectileSpeedMult().modifyPercent(id, PROJ_SPEED_BONUS_PCT * clamped);
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        clearStatMods(stats, id);
    }

    @Override
    public boolean isUsable(ShipSystemAPI system, ShipAPI ship) {
        if (system != null && system.isActive()) {
            return true;
        }
        return ship != null && ship.isAlive();
    }

    @Override
    public String getInfoText(ShipSystemAPI system, ShipAPI ship) {
        if (system == null || ship == null || !ship.isAlive() || system.isOutOfAmmo() || system.isCoolingDown()) {
            return null;
        }
        SystemState sysState = system.getState();
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE || sysState == SystemState.OUT) {
            return "OVERCLOCK";
        }
        return null;
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index < 0 || index > 2 || effectLevel <= 0f) {
            return null;
        }
        float clamped = Math.max(0f, Math.min(1f, effectLevel));
        int rofPct = Math.round(ROF_BONUS_PCT * clamped);
        int fluxRedPct = Math.round((1f - FLUX_COST_MULT) * 100f * clamped);
        int spdPct = Math.round(PROJ_SPEED_BONUS_PCT * clamped);

        int slot = 0;
        if (rofPct > 0) {
            if (index == slot) {
                return new StatusData("+" + rofPct + DESC_ROF, false);
            }
            slot++;
        }
        if (fluxRedPct > 0) {
            if (index == slot) {
                return new StatusData("-" + fluxRedPct + DESC_FLUX, false);
            }
            slot++;
        }
        if (spdPct > 0 && index == slot) {
            return new StatusData("+" + spdPct + DESC_SPD, false);
        }
        return null;
    }
}
