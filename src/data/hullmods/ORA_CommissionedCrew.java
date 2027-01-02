package data.hullmods;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.util.Misc;

/**
 * Legacy tombstone stub for the removed "Alliance Conservation Methods" hullmod.
 * Kept hidden (matching {@code ora_shield}) so older saves deserialize safely without crashing.
 */
public class ORA_CommissionedCrew extends BaseHullMod {

    public static final String HULLMOD_ID = "ora_CommissionedCrew";

    @Override
    public void applyEffectsBeforeShipCreation(HullSize hullSize, MutableShipStatsAPI stats, String id) {
        // Removed from the game — intentionally no-op.
    }

    /**
     * Strips removed legacy hullmods ({@code ora_CommissionedCrew} and {@code ora_shield})
     * from ships in the player fleet when loading an existing save.
     */
    public static void stripLegacyHullmods() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) {
            return;
        }
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet.getFleetData() == null) {
            return;
        }
        for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
            if (member == null || member.isFighterWing()) {
                continue;
            }
            ShipVariantAPI variant = member.getVariant();
            if (variant == null) {
                continue;
            }
            boolean hasLegacyShield = variant.getPermaMods().contains("ora_shield")
                    || variant.getNonBuiltInHullmods().contains("ora_shield");
            boolean hasLegacyCrew = variant.getPermaMods().contains(HULLMOD_ID)
                    || variant.getNonBuiltInHullmods().contains(HULLMOD_ID);
            if (!hasLegacyShield && !hasLegacyCrew) {
                continue;
            }
            if (variant.isStockVariant() || variant.getSource() != VariantSource.REFIT) {
                variant = variant.clone();
                variant.setOriginalVariant(null);
                variant.setHullVariantId(Misc.genUID());
                variant.setSource(VariantSource.REFIT);
                member.setVariant(variant, false, false);
            }
            if (hasLegacyShield) {
                variant.removePermaMod("ora_shield");
                variant.removeMod("ora_shield");
            }
            if (hasLegacyCrew) {
                variant.removePermaMod(HULLMOD_ID);
                variant.removeMod(HULLMOD_ID);
            }
            member.updateStats();
        }
    }
}
