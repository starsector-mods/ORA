package data.shipsystems.scripts;

import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;

public class ORA_solid extends BaseShipSystemScript {

    public static final float MIN_ACTIVATION_FLUX = 0.50f;
    public static final float MAX_DAMAGE_BONUS = 0.50f;
    public static final float PROJECTILE_SPEED_BONUS = 25f;

    private final String DESC0 = txt("sstm_solid0");
    private final String DESC1 = txt("sstm_solid1");
    private final String DESC2 = txt("sstm_solid2");
    private transient float displayDamagePct = 0f;

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        float fluxLevel = 0f;
        if (stats.getEntity() instanceof ShipAPI) {
            FluxTrackerAPI flux = ((ShipAPI) stats.getEntity()).getFluxTracker();
            if (flux != null && flux.getMaxFlux() > 0f) {
                fluxLevel = Math.min(1f, Math.max(0f, flux.getFluxLevel()));
            }
        }

        // Live scaling: higher current flux yields higher energy weapon damage, up to +50% at 100% flux
        float damagePct = fluxLevel * MAX_DAMAGE_BONUS * 100f * effectLevel;
        displayDamagePct = damagePct;

        if (damagePct > 0f) {
            stats.getEnergyWeaponDamageMult().modifyPercent(id, damagePct);
        } else {
            stats.getEnergyWeaponDamageMult().unmodify(id);
        }
        stats.getEnergyProjectileSpeedMult().modifyPercent(id, PROJECTILE_SPEED_BONUS * effectLevel);
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        displayDamagePct = 0f;
        stats.getEnergyWeaponDamageMult().unmodify(id);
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
        float fluxLevel = Math.min(1f, Math.max(0f, ship.getFluxTracker().getFluxLevel()));
        int pct = Math.round(fluxLevel * MAX_DAMAGE_BONUS * 100f);
        if (system.isActive() || fluxLevel > MIN_ACTIVATION_FLUX) {
            return "+" + pct + "% DMG";
        }
        return "NEED >50%";
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index == 0) {
            return new StatusData(DESC0, false);
        } else if (index == 1) {
            int pct = Math.round(displayDamagePct);
            if (pct > 0) {
                return new StatusData("+" + pct + DESC1, false);
            }
        } else if (index == 2) {
            int spd = Math.round(PROJECTILE_SPEED_BONUS * effectLevel);
            if (spd > 0) {
                return new StatusData("+" + spd + DESC2, false);
            }
        }
        return null;
    }
}
