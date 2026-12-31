package data.scripts.campaign.econ;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MutableCommodityQuantity;
import com.fs.starfarer.api.impl.campaign.econ.BaseMarketConditionPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Custom lore market condition for Camillia (Groom):
 * Reflects the Alliance's ongoing phased evacuation of Camillia's population and
 * dismantled industrial base toward ORA core worlds.
 */
public class ORA_ReconstructionEvacuation extends BaseMarketConditionPlugin {

    public static final String CONDITION_ID = "ora_reconstruction_evacuation";
    private static final String ORA_FACTION_ID = "ORA";
    private static final int CREW_SUPPLY_BONUS = 2;
    private static final float ACCESSIBILITY_PENALTY = -0.10f;
    private static final float INCOME_MULT = 0.85f;
    private static final float UPKEEP_MULT = 0.85f;

    @Override
    public void apply(String id) {
        if (market == null) {
            return;
        }
        unapply(id);
        if (!isAllianceControlled(market)) {
            return;
        }
        market.getAccessibilityMod().modifyFlat(id, ACCESSIBILITY_PENALTY, "Phased astroport decommissioning");
        market.getIncomeMult().modifyMult(id, INCOME_MULT, "Evacuated industrial base");
        market.getUpkeepMult().modifyMult(id, UPKEEP_MULT, "Reduced evacuation footprint");

        Industry pop = market.getIndustry(Industries.POPULATION);
        if (pop != null) {
            MutableCommodityQuantity crewSupply = pop.getSupply(Commodities.CREW);
            if (crewSupply != null) {
                crewSupply.getQuantity().modifyFlat(id, CREW_SUPPLY_BONUS, "Displaced Camillian evacuees");
            }
        }
    }

    @Override
    public void unapply(String id) {
        if (market == null) {
            return;
        }
        market.getAccessibilityMod().unmodifyFlat(id);
        market.getIncomeMult().unmodifyMult(id);
        market.getUpkeepMult().unmodifyMult(id);

        Industry pop = market.getIndustry(Industries.POPULATION);
        if (pop != null) {
            MutableCommodityQuantity crewSupply = pop.getSupply(Commodities.CREW);
            if (crewSupply != null) {
                crewSupply.getQuantity().unmodifyFlat(id);
            }
        }
    }

    @Override
    protected void createTooltipAfterDescription(TooltipMakerAPI tooltip, boolean expanded) {
        float opad = 10f;
        if (Global.CODEX_TOOLTIP_MODE || (market != null && isAllianceControlled(market))) {
            tooltip.addPara("Increases local crew availability by %s units as displaced residents seek off-world "
                    + "berths, while reducing accessibility by %s and both colony income and upkeep by %s as "
                    + "remaining facilities are dismantled.",
                    opad, Misc.getHighlightColor(),
                    "+" + CREW_SUPPLY_BONUS,
                    Math.round(Math.abs(ACCESSIBILITY_PENALTY) * 100f) + "%",
                    Math.round((1f - INCOME_MULT) * 100f) + "%");
        } else {
            tooltip.addPara("Outer Rim Alliance evacuation transports are currently suspended while %s remains "
                    + "outside Alliance administration.",
                    opad, Misc.getHighlightColor(),
                    market != null ? market.getName() : "this colony");
        }
    }

    private static boolean isAllianceControlled(MarketAPI market) {
        return market != null && ORA_FACTION_ID.equals(market.getFactionId());
    }
}
