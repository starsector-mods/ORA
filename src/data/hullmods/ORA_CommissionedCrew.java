package data.hullmods;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.util.Misc;
import static data.scripts.util.ORA_txt.txt;

/**
 * Native Outer Rim Alliance commission perk hullmod ("Alliance Conservation Methods"):
 * Automatically applied as a non-S-mod intrinsic hullmod across the player's fleet while
 * holding an active ORA commission, and cleanly stripped if the commission ends.
 * Reduces monthly supply maintenance by 15% (up to 4 supplies/month) and ship crew salary by 15%.
 */
public class ORA_CommissionedCrew extends BaseHullMod {

    public static final String HULLMOD_ID = "ora_CommissionedCrew";
    public static final String ORA_FACTION_ID = "ORA";

    private static final float MAX_SUPPLY_BONUS = 4f;
    private static final float SUPPLY_REDUCTION_FRACT = 0.15f;
    private static final float CREW_SALARY_REDUCTION_PCT = 15f;

    @Override
    public String getDescriptionParam(int index, HullSize hullSize) {
        if (index == 0) {
            return (int) Math.round(SUPPLY_REDUCTION_FRACT * 100f) + txt("%");
        }
        if (index == 1) {
            return "" + (int) Math.round(MAX_SUPPLY_BONUS);
        }
        if (index == 2) {
            return (int) Math.round(CREW_SALARY_REDUCTION_PCT) + txt("%");
        }
        return null;
    }

    @Override
    public void applyEffectsBeforeShipCreation(HullSize hullSize, MutableShipStatsAPI stats, String id) {
        if (!Global.CODEX_TOOLTIP_MODE && !Global.LOADING_SAVE) {
            SectorAPI sector = Global.getSector();
            if (sector != null && sector.getPlayerMemoryWithoutUpdate() != null
                    && !ORA_FACTION_ID.equals(Misc.getCommissionFactionId())) {
                stats.getSuppliesPerMonth().unmodify(id);
                stats.getDynamic().getStat(Stats.SHIP_CREW_SALARY_MULT).unmodify(id);
                return;
            }
        }

        // Cheaper maintenance: 15% of base maintenance, strictly capped at 4 supplies/month
        float base = stats.getSuppliesPerMonth().getBaseValue();
        float reduction = Math.min(MAX_SUPPLY_BONUS, Math.max(0f, base * SUPPLY_REDUCTION_FRACT));
        if (reduction > 0f) {
            stats.getSuppliesPerMonth().modifyFlat(id, -reduction);
        } else {
            stats.getSuppliesPerMonth().unmodify(id);
        }

        // -15% monthly ship crew salary (0.98.5a crew payroll integration)
        stats.getDynamic().getStat(Stats.SHIP_CREW_SALARY_MULT)
                .modifyMult(id, 1f - CREW_SALARY_REDUCTION_PCT / 100f);
    }

    /**
     * Idempotently applies or removes {@code ora_CommissionedCrew} on player fleet ships
     * based on active ORA commission status. Clones stock variants to REFIT before mutation
     * and invokes {@code member.updateStats()} only when a member actually changes.
     */
    public static void syncPlayerFleet() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) {
            return;
        }
        if (sector.getCampaignUI() != null
                && CoreUITabId.REFIT.equals(sector.getCampaignUI().getCurrentCoreTab())) {
            return;
        }
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet.getFleetData() == null) {
            return;
        }
        boolean commissioned = ORA_FACTION_ID.equals(Misc.getCommissionFactionId());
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
            boolean hasMod = variant.hasHullMod(HULLMOD_ID);
            boolean needAdd = commissioned && !hasMod;
            boolean needRemove = !commissioned
                    && (variant.getPermaMods().contains(HULLMOD_ID)
                        || variant.getNonBuiltInHullmods().contains(HULLMOD_ID));
            if (!hasLegacyShield && !needAdd && !needRemove) {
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
            if (needAdd) {
                variant.addPermaMod(HULLMOD_ID, false);
            } else if (needRemove) {
                variant.removePermaMod(HULLMOD_ID);
                variant.removeMod(HULLMOD_ID);
            }
            member.updateStats();
        }
    }
}
