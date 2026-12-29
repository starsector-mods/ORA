package data.scripts.campaign.rulecmd;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.util.Misc.Token;
import data.scripts.campaign.ORA_People;
import data.scripts.campaign.crisis.ORA_HostileActivityCause;
import data.scripts.campaign.crisis.ORA_HostileActivityFactor;
import data.scripts.campaign.crisis.ORA_PeacekeepingExpedition;
import data.scripts.campaign.missions.ORA_HarmonicEchoIntel;
import data.scripts.util.ORA_PaintjobUtil;
import java.util.List;
import java.util.Map;

/**
 * Custom Starsector rule command handler for Outer Rim Alliance campaign content:
 * - "The Harmonic Echo" 3-stage Diana Maal / Third Assembly investigation quest (Corvus & Random Sector)
 * - Named VIP contact unlocks (Kestrel, Vale, Marlow)
 * - Peaceful Outer Rim Reconstruction Accord negotiation for the ORA Colony Crisis
 */
public class ORA_CampaignCMD extends BaseCommandPlugin {

    public static final int LUMEN_BROKER_FEE = 6000;
    public static final int ACCORD_PLEDGE_CREDITS = 250000;

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Token> params,
                           Map<String, MemoryAPI> memoryMap) {
        if (params == null || params.isEmpty()) {
            return false;
        }
        String action = params.get(0).getString(memoryMap);
        if (action == null) {
            return false;
        }

        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return false;
        }
        TextPanelAPI text = dialog != null ? dialog.getTextPanel() : null;

        switch (action) {
            case "canStartHarmonicQuest": {
                boolean can = ORA_HarmonicEchoIntel.canStartQuest();
                if (can) {
                    ORA_HarmonicEchoIntel.syncTargetTokens();
                }
                return can;
            }

            case "canStartValeQuest": {
                if (!ORA_HarmonicEchoIntel.canStartQuest()) {
                    return false;
                }
                ORA_HarmonicEchoIntel.syncTargetTokens();
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora == null || ora.isAtWorst(Factions.PLAYER, RepLevel.NEUTRAL);
            }

            case "canOfferKestrelQuest": {
                if (!ORA_HarmonicEchoIntel.canStartQuest()) {
                    return false;
                }
                ORA_HarmonicEchoIntel.syncTargetTokens();
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                boolean welcoming = ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.WELCOMING);
                boolean heardRumors = sector.getPlayerMemoryWithoutUpdate().getBoolean("$ora_heard_maal_rumors");
                boolean bountyVouched = sector.getPlayerMemoryWithoutUpdate()
                        .getBoolean(ORA_People.KESTREL_BOUNTY_VOUCHED_KEY);
                return welcoming || heardRumors || bountyVouched || ORA_HostileActivityFactor.isOraCommissioned();
            }

            case "isAssemblyBountyDone":
                return sector.getMemoryWithoutUpdate().getBoolean("$ora_bounty_assembly_done_succeeded");

            case "isFriendlyOrCommissioned":
                return ORA_HarmonicEchoIntel.isOraFriendlyOrCommissioned(sector);

            case "isStage1Market": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                MarketAPI market = getDialogMarket(dialog);
                if (intel == null || market == null || !ORA_HarmonicEchoIntel.STAGE_LUMEN.equals(intel.getStage())) {
                    return false;
                }
                ORA_HarmonicEchoIntel.syncTargetTokens();
                return market.getId().equals(intel.getStage1MarketId());
            }

            case "isStage2Market": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                MarketAPI market = getDialogMarket(dialog);
                if (intel == null || market == null
                        || !ORA_HarmonicEchoIntel.STAGE_THREE_BODIES.equals(intel.getStage())) {
                    return false;
                }
                ORA_HarmonicEchoIntel.syncTargetTokens();
                return market.getId().equals(intel.getStage2MarketId());
            }

            case "startHarmonicQuest": {
                String sponsor = params.size() > 1
                        ? params.get(1).getString(memoryMap)
                        : ORA_HarmonicEchoIntel.SPONSOR_KESTREL;
                ORA_HarmonicEchoIntel.startQuest(sponsor, text);
                return true;
            }

            case "advanceLumen": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    intel.advanceToThreeBodies(text);
                    return true;
                }
                return false;
            }

            case "advanceLumenSpoofPenalty": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    sector.getPlayerMemoryWithoutUpdate().set("$ora_lumen_spoof_detected", true);
                    Misc.adjustRep(-0.05f, RepLevel.VENGEFUL, ORA_People.ORA_FACTION_ID,
                            0f, RepLevel.NEUTRAL, null, text);
                    intel.advanceToThreeBodies(text);
                    return true;
                }
                return false;
            }

            case "advanceLumenPaid": {
                CargoAPI cargo = getPlayerCargo(sector);
                if (cargo == null || cargo.getCredits().get() < LUMEN_BROKER_FEE) {
                    return false;
                }
                cargo.getCredits().subtract(LUMEN_BROKER_FEE);
                if (text != null) {
                    AddRemoveCommodity.addCreditsLossText(LUMEN_BROKER_FEE, text);
                }
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    intel.advanceToThreeBodies(text);
                }
                return true;
            }

            case "advanceThreeBodies": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    intel.advanceToDeliverAndSpawnAmbush(text);
                    return true;
                }
                return false;
            }

            case "exposeHarmonicRelay": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    intel.exposeAndDestroyRelay(text);
                    return true;
                }
                return false;
            }

            case "completeHarmonicQuest": {
                String outcome = params.size() > 1
                        ? params.get(1).getString(memoryMap)
                        : ORA_HarmonicEchoIntel.OUTCOME_KESTREL;
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel != null) {
                    intel.completeQuest(outcome, text);
                    return true;
                }
                return false;
            }

            case "unlockContact": {
                if (params.size() < 2) {
                    return false;
                }
                String personId = params.get(1).getString(memoryMap);
                ORA_People.ensureContactUnlocked(personId, getDialogMarket(dialog), text);
                return true;
            }

            case "hasCredits": {
                if (params.size() < 2) {
                    return false;
                }
                float required = params.get(1).getFloat(memoryMap);
                CargoAPI cargo = getPlayerCargo(sector);
                return cargo != null && cargo.getCredits().get() >= required;
            }

            case "hasOrganExports":
                return playerExportsOrgans();

            case "canNegotiateAccord": {
                if (ORA_HostileActivityFactor.isCrisisResolved()) {
                    return false;
                }
                if (Misc.getPlayerMarkets(false).isEmpty()) {
                    return false;
                }
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.NEUTRAL);
            }

            case "hasActiveCrisisPressure": {
                if (ORA_HostileActivityFactor.isCrisisResolved()) {
                    return false;
                }
                if (ORA_PeacekeepingExpedition.get() != null) {
                    return true;
                }
                for (MarketAPI m : Misc.getPlayerMarkets(false)) {
                    if (ORA_HostileActivityCause.computeMarketScore(m) > 0) {
                        return true;
                    }
                }
                return false;
            }

            case "canSignAccordFree": {
                if (ORA_HostileActivityFactor.isOraCommissioned()) {
                    return true;
                }
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.COOPERATIVE);
            }

            case "signAccordFree": {
                if (playerExportsOrgans()) {
                    return false;
                }
                ORA_HostileActivityFactor.signReconstructionAccord();
                PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
                Misc.adjustRep(0.03f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                        0.08f, RepLevel.COOPERATIVE, kestrel, text);
                MarketAPI fallback = ORA_People.getLiveMarket(sector, ORA_People.MARKET_POINCARE);
                if (fallback == null) {
                    fallback = ORA_People.findLargestLiveOraMarket(sector);
                }
                ORA_People.ensureContactUnlocked(ORA_People.DIRECTOR_KESTREL, fallback, text);
                ORA_PaintjobUtil.unlockFamilyWithDialogText(ORA_PaintjobUtil.FAMILY_VERNAL_BLOOM, "Vernal Bloom", text);
                return true;
            }

            case "signAccordPaid": {
                if (playerExportsOrgans()) {
                    return false;
                }
                CargoAPI cargo = getPlayerCargo(sector);
                if (cargo == null || cargo.getCredits().get() < ACCORD_PLEDGE_CREDITS) {
                    return false;
                }
                cargo.getCredits().subtract(ACCORD_PLEDGE_CREDITS);
                if (text != null) {
                    AddRemoveCommodity.addCreditsLossText(ACCORD_PLEDGE_CREDITS, text);
                }
                ORA_HostileActivityFactor.signReconstructionAccord();
                PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
                Misc.adjustRep(0.05f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                        0.10f, RepLevel.COOPERATIVE, kestrel, text);
                MarketAPI fallback = ORA_People.getLiveMarket(sector, ORA_People.MARKET_POINCARE);
                if (fallback == null) {
                    fallback = ORA_People.findLargestLiveOraMarket(sector);
                }
                ORA_People.ensureContactUnlocked(ORA_People.DIRECTOR_KESTREL, fallback, text);
                ORA_PaintjobUtil.unlockFamilyWithDialogText(ORA_PaintjobUtil.FAMILY_VERNAL_BLOOM, "Vernal Bloom", text);
                return true;
            }

            default:
                return false;
        }
    }

    private static boolean playerExportsOrgans() {
        for (MarketAPI m : Misc.getPlayerMarkets(false)) {
            if (m != null && m.getCommodityData(Commodities.ORGANS).getMaxSupply() > 0) {
                return true;
            }
        }
        return false;
    }

    private static MarketAPI getDialogMarket(InteractionDialogAPI dialog) {
        if (dialog == null || dialog.getInteractionTarget() == null) {
            return null;
        }
        return dialog.getInteractionTarget().getMarket();
    }

    private static CargoAPI getPlayerCargo(SectorAPI sector) {
        CampaignFleetAPI fleet = sector != null ? sector.getPlayerFleet() : null;
        return fleet != null ? fleet.getCargo() : null;
    }
}
