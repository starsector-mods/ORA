package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;

public class ORA_solid extends BaseShipSystemScript {

    public static final float MIN_ACTIVATION_FLUX = 0.50f;
    public static final float BASE_DAMAGE_BONUS_PCT = 25f;
    public static final float SCALING_DAMAGE_BONUS_PCT = 50f;
    public static final float ENERGY_FLUX_REDUCTION = 0.20f;
    public static final float PROJECTILE_SPEED_BONUS = 25f;

    private final String DESC_DMG = txt("sstm_solid1");
    private final String DESC_SPD = txt("sstm_solid2");
    private final String DESC_FLUX = txt("sstm_solid3");

    private static float computeFluxLevel(ShipAPI ship) {
        if (ship == null) {
            return 0f;
        }
        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.getMaxFlux() <= 0f) {
            return 0f;
        }
        return Math.min(1f, Math.max(0f, flux.getFluxLevel()));
    }

    public static float computeLiveDamagePct(float fluxLevel, float effectLevel) {
        return (BASE_DAMAGE_BONUS_PCT + SCALING_DAMAGE_BONUS_PCT * fluxLevel) * effectLevel;
    }

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        float fluxLevel = (stats.getEntity() instanceof ShipAPI)
                ? computeFluxLevel((ShipAPI) stats.getEntity()) : 0f;

        // Live scaling: base +25% plus +50% * fluxLevel (+50% at 50% flux, up to +75% at 100% flux)
        float damagePct = computeLiveDamagePct(fluxLevel, effectLevel);

        if (damagePct > 0f) {
            stats.getEnergyWeaponDamageMult().modifyPercent(id, damagePct);
        } else {
            stats.getEnergyWeaponDamageMult().unmodify(id);
        }
        stats.getEnergyWeaponFluxCostMod().modifyMult(id, 1f - ENERGY_FLUX_REDUCTION * effectLevel);
        stats.getEnergyProjectileSpeedMult().modifyPercent(id, PROJECTILE_SPEED_BONUS * effectLevel);
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        stats.getEnergyWeaponDamageMult().unmodify(id);
        stats.getEnergyWeaponFluxCostMod().unmodify(id);
        stats.getEnergyProjectileSpeedMult().unmodify(id);
    }

    @Override
    public boolean isUsable(ShipSystemAPI system, ShipAPI ship) {
        if (system != null && system.isActive()) {
            return true;
        }
        if (ship == null || ship.getFluxTracker() == null || ship.getFluxTracker().getMaxFlux() <= 0f) {
            return false;
        }
        return ship.getFluxTracker().getFluxLevel() > MIN_ACTIVATION_FLUX;
    }

    @Override
    public String getInfoText(ShipSystemAPI system, ShipAPI ship) {
        if (system == null || ship == null || ship.getFluxTracker() == null
                || ship.getFluxTracker().getMaxFlux() <= 0f) {
            return null;
        }
        if (system.isCoolingDown() || system.isOutOfAmmo()) {
            return null;
        }
        float fluxLevel = computeFluxLevel(ship);
        SystemState sysState = system.getState();
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE || sysState == SystemState.OUT) {
            int livePct = Math.round(computeLiveDamagePct(fluxLevel, system.getEffectLevel()));
            return "+" + livePct + "% DMG";
        }
        if (fluxLevel > MIN_ACTIVATION_FLUX) {
            int readyPct = Math.round(computeLiveDamagePct(fluxLevel, 1f));
            return "READY (+" + readyPct + "%)";
        }
        return "NEED >50%";
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index < 0 || index > 2 || effectLevel <= 0f) {
            return null;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        ShipAPI player = (engine != null) ? engine.getPlayerShip() : null;
        float fluxLevel = (player != null && player.getSystem() != null
                && "ora_solid".equals(player.getSystem().getId()))
                ? computeFluxLevel(player) : 0f;

        int dmgPct = Math.round(computeLiveDamagePct(fluxLevel, effectLevel));
        int fluxPct = Math.round(ENERGY_FLUX_REDUCTION * 100f * effectLevel);
        int spdPct = Math.round(PROJECTILE_SPEED_BONUS * effectLevel);

        int slot = 0;
        if (dmgPct > 0) {
            if (index == slot) {
                return new StatusData("+" + dmgPct + DESC_DMG, false);
            }
            slot++;
        }
        if (fluxPct > 0) {
            if (index == slot) {
                return new StatusData("-" + fluxPct + DESC_FLUX, false);
            }
            slot++;
        }
        if (spdPct > 0) {
            if (index == slot) {
                return new StatusData("+" + spdPct + DESC_SPD, false);
            }
        }
        return null;
    }
}
