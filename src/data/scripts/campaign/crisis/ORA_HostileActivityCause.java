package data.scripts.campaign.crisis;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseFactorTooltip;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseHostileActivityCause2;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipCreator;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import java.awt.Color;

/**
 * Colony Crisis cause for the Outer Rim Alliance:
 * Triggers when uncommissioned / unchartered player colonies encroach on ORA-claimed star systems,
 * export contraband (Harvested Organs), or run large unregulated Free Ports
 * near ORA territory without signing the Outer Rim Reconstruction Accord.
 */
public class ORA_HostileActivityCause extends BaseHostileActivityCause2 {

    public static final float MAX_MAG = 0.28f;
    public static final float NEAR_ORA_FREEPORT_LY = 22f;
    public static final int MAX_PROGRESS = 35;

    public ORA_HostileActivityCause(HostileActivityEventIntel intel) {
        super(intel);
    }

    @Override
    public TooltipCreator getTooltip() {
        return new BaseFactorTooltip() {
            @Override
            public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                float opad = 10f;
                FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
                Color oraColor = ora != null ? ora.getBaseUIColor() : Misc.getHighlightColor();
                tooltip.addPara("The Outer Rim Alliance Reconstruction Directorate monitors independent colonies "
                        + "that settle inside %s, export %s, or run large unregulated %s near Alliance space.",
                        0f, Misc.getHighlightColor(),
                        "Alliance-claimed star systems", "Harvested Organs", "Free Ports");

                if (ORA_People.isStoryModeAvailable()) {
                    String kestrelMarket = ORA_People.getKestrelMarketDisplayName().replace("%", "%%");
                    tooltip.addPara("Holding an %s or negotiating the %s with Director Elaine Kestrel on "
                            + kestrelMarket + " resolves this oversight pressure peacefully.",
                            opad, oraColor,
                            "Outer Rim Alliance Commission", "Reconstruction Accord");
                } else {
                    tooltip.addPara("Holding an %s or defeating the Alliance's peacekeeping expedition "
                            + "resolves this oversight pressure.",
                            opad, oraColor,
                            "Outer Rim Alliance Commission");
                }
            }
        };
    }

    @Override
    public int getProgress() {
        if (ORA_HostileActivityFactor.isCrisisResolved()) {
            return 0;
        }
        if (!BaseHostileActivityFactor.checkFactionExists(ORA_People.ORA_FACTION_ID, true)) {
            return 0;
        }

        int score = 0;
        for (MarketAPI market : Misc.getPlayerMarkets(false)) {
            score += computeMarketScore(market);
        }
        return Math.min(score, MAX_PROGRESS);
    }

    @Override
    public String getDesc() {
        return "Unsanctioned Outer Rim activity & contraband";
    }

    @Override
    public float getMagnitudeContribution(StarSystemAPI system) {
        if (getProgress() <= 0 || system == null) {
            return 0f;
        }

        int systemScore = 0;
        for (MarketAPI market : Misc.getMarketsInLocation(system, com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER)) {
            systemScore += computeMarketScore(market);
        }
        if (systemScore <= 0) {
            return 0f;
        }
        float f = Math.min(1f, systemScore / 18f);
        return f * MAX_MAG;
    }

    public static int computeMarketScore(MarketAPI market) {
        if (market == null || market.isHidden() || market.hasCondition(Conditions.DECIVILIZED)) {
            return 0;
        }
        int score = 0;
        int size = market.getSize();
        StarSystemAPI system = market.getStarSystem();

        // 1. Territorial encroachment inside an ORA-held star system
        if (system != null && systemHasOraMarket(system)) {
            score += 8 + size * 2;
        }

        // 2. Trafficking / exploitation exports (Harvested Organs)
        boolean exportsOrgans = isExportingOrgans(market);
        if (exportsOrgans) {
            score += 4 + size * 2;
        }

        // 3. Large unregulated Free Port within proximity of ORA territory (if not already scored above)
        if (market.isFreePort() && size >= 4 && !exportsOrgans
                && isNearOraSpace(market, NEAR_ORA_FREEPORT_LY)) {
            score += size;
        }

        return score;
    }

    public static boolean isExportingOrgans(MarketAPI market) {
        if (market == null || market.isHidden() || market.hasCondition(Conditions.DECIVILIZED)) {
            return false;
        }
        CommodityOnMarketAPI organs = market.getCommodityData(Commodities.ORGANS);
        return organs != null && !organs.isNonEcon()
                && organs.getMaxSupply() > 0
                && organs.getMaxSupply() > organs.getMaxDemand()
                && organs.getExportIncome() > 0;
    }

    public static boolean systemHasOraMarket(StarSystemAPI system) {
        if (system == null) {
            return false;
        }
        for (MarketAPI curr : Misc.getMarketsInLocation(system)) {
            if (curr != null && !curr.isHidden() && !curr.hasCondition(Conditions.DECIVILIZED)
                    && ORA_People.ORA_FACTION_ID.equals(curr.getFactionId())) {
                return true;
            }
        }
        return false;
    }

    public static boolean isNearOraSpace(MarketAPI market, float maxLy) {
        if (market == null || market.getLocationInHyperspace() == null) {
            return false;
        }
        for (MarketAPI curr : Global.getSector().getEconomy().getMarketsCopy()) {
            if (curr == null || curr.isHidden() || curr.hasCondition(Conditions.DECIVILIZED)
                    || !ORA_People.ORA_FACTION_ID.equals(curr.getFactionId())) {
                continue;
            }
            if (curr.getLocationInHyperspace() == null) {
                continue;
            }
            float distLy = Misc.getDistanceLY(market.getLocationInHyperspace(), curr.getLocationInHyperspace());
            if (distLy <= maxLy) {
                return true;
            }
        }
        return false;
    }
}
