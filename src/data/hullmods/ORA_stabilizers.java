package data.hullmods;

import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;

public class ORA_stabilizers extends BaseHullMod {

    public static final float WEAPON_TURN_BONUS = 25f;
    public static final float SHIELD_TURN_BONUS = 15f;
    public static final float ENERGY_PROJ_SPEED_BONUS = 15f;
    public static final float SMOD_ENERGY_FLUX_REDUCTION = 10f;

    @Override
    public void applyEffectsBeforeShipCreation(HullSize hullSize, MutableShipStatsAPI stats, String id) {
        stats.getWeaponTurnRateBonus().modifyPercent(id, WEAPON_TURN_BONUS);
        stats.getShieldTurnRateMult().modifyPercent(id, SHIELD_TURN_BONUS);
        stats.getEnergyProjectileSpeedMult().modifyPercent(id, ENERGY_PROJ_SPEED_BONUS);
        if (isSMod(stats)) {
            stats.getEnergyWeaponFluxCostMod().modifyMult(id, 1f - SMOD_ENERGY_FLUX_REDUCTION / 100f);
        }
    }

    @Override
    public String getDescriptionParam(int index, HullSize hullSize) {
        if (index == 0) {
            return (int) Math.round(WEAPON_TURN_BONUS) + "%";
        }
        if (index == 1) {
            return (int) Math.round(SHIELD_TURN_BONUS) + "%";
        }
        if (index == 2) {
            return (int) Math.round(ENERGY_PROJ_SPEED_BONUS) + "%";
        }
        return null;
    }

    @Override
    public String getSModDescriptionParam(int index, HullSize hullSize) {
        if (index == 0) {
            return (int) Math.round(SMOD_ENERGY_FLUX_REDUCTION) + "%";
        }
        return null;
    }

    @Override
    public boolean isApplicableToShip(ShipAPI ship) {
        return true;
    }
}
