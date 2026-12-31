package data.hullmods;

import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.loading.WeaponSlotAPI;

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
        } else {
            stats.getEnergyWeaponFluxCostMod().unmodify(id);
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
        if (ship == null || ship.getHullSpec() == null) {
            return false;
        }
        ShieldAPI shield = ship.getShield();
        if (shield != null && shield.getType() != null
                && shield.getType() != ShieldType.NONE && shield.getType() != ShieldType.PHASE) {
            return true;
        }
        for (WeaponSlotAPI slot : ship.getHullSpec().getAllWeaponSlotsCopy()) {
            if (slot == null || !slot.isWeaponSlot() || slot.isDecorative() || slot.isSystemSlot()) {
                continue;
            }
            WeaponType wt = slot.getWeaponType();
            if (wt == WeaponType.ENERGY || wt == WeaponType.HYBRID
                    || wt == WeaponType.SYNERGY || wt == WeaponType.UNIVERSAL) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String getUnapplicableReason(ShipAPI ship) {
        return "Ship has no shield or energy-capable weapon mounts";
    }
}
