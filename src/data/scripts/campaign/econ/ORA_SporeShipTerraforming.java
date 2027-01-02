package data.scripts.campaign.econ;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketConditionAPI;
import com.fs.starfarer.api.impl.campaign.econ.BaseMarketConditionPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Custom lore market condition for Marble (Malachite):
 * Under Outer Rim Alliance control, the orbital Spore-ship actively scrubs Marble's
 * acid-moss pollution, boosts stability, and feeds orbital logistics into the starport.
 * If another faction holds Marble, only passive residual bio-scrubbing remains active.
 */
public class ORA_SporeShipTerraforming extends BaseMarketConditionPlugin {

    public static final String CONDITION_ID = "ora_sporeship_terraforming";
    private static final String ORA_FACTION_ID = "ORA";
    private static final float STABILITY_BONUS = 1f;
    private static final float ACCESSIBILITY_BONUS = 0.10f;
    private static final float DORMANT_HAZARD_REDUCTION = -0.10f;
    private boolean suppressedByUs = false;

    @Override
    public void apply(String id) {
        if (market == null) {
            return;
        }
        boolean alliance = isAllianceControlled(market);
        boolean wasSuppressed = market.isConditionSuppressed(Conditions.POLLUTION);
        market.getStability().unmodifyFlat(id);
        market.getAccessibilityMod().unmodifyFlat(id);
        market.getHazard().unmodifyFlat(id);

        if (alliance) {
            if (!wasSuppressed) {
                market.suppressCondition(Conditions.POLLUTION);
                suppressedByUs = true;
                reapplyPollutionIfPresent(market);
            }
            market.getStability().modifyFlat(id, STABILITY_BONUS, "Spore-ship reconstruction support");
            market.getAccessibilityMod().modifyFlat(id, ACCESSIBILITY_BONUS, "Spore-ship orbital logistics");
        } else {
            if (suppressedByUs && wasSuppressed) {
                market.unsuppressCondition(Conditions.POLLUTION);
                reapplyPollutionIfPresent(market);
            }
            suppressedByUs = false;
            market.getHazard().modifyFlat(id, DORMANT_HAZARD_REDUCTION, "Residual Spore-ship bio-scrubbers");
        }
    }

    @Override
    public void unapply(String id) {
        if (market == null) {
            return;
        }
        if (suppressedByUs && market.isConditionSuppressed(Conditions.POLLUTION)) {
            market.unsuppressCondition(Conditions.POLLUTION);
            reapplyPollutionIfPresent(market);
        }
        suppressedByUs = false;
        market.getStability().unmodifyFlat(id);
        market.getAccessibilityMod().unmodifyFlat(id);
        market.getHazard().unmodifyFlat(id);
    }

    private static void reapplyPollutionIfPresent(MarketAPI market) {
        MarketConditionAPI pol = market.getFirstCondition(Conditions.POLLUTION);
        if (pol != null) {
            market.reapplyCondition(pol.getIdForPluginModifications());
        }
    }

    @Override
    protected void createTooltipAfterDescription(TooltipMakerAPI tooltip, boolean expanded) {
        float opad = 10f;
        if (Global.CODEX_TOOLTIP_MODE || (market != null && isAllianceControlled(market))) {
            tooltip.addPara("Under active Outer Rim Alliance oversight, the Spore-ship counters the effects of %s, "
                    + "increases stability by %s, and improves colony accessibility by %s.",
                    opad, Misc.getHighlightColor(),
                    "Pollution",
                    "+" + (int) STABILITY_BONUS,
                    "+" + Math.round(ACCESSIBILITY_BONUS * 100f) + "%");
        } else {
            tooltip.addPara("Without Outer Rim Alliance Directorate authorization, the Spore-ship's primary "
                    + "atmospheric scrubbers remain locked. Passive bio-filters still reduce hazard rating by %s.",
                    opad, Misc.getHighlightColor(),
                    Math.round(Math.abs(DORMANT_HAZARD_REDUCTION) * 100f) + "%");
        }
    }

    private static boolean isAllianceControlled(MarketAPI market) {
        return market != null && ORA_FACTION_ID.equals(market.getFactionId());
    }
}
