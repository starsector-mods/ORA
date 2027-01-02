package data.scripts.campaign.rulecmd;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CoreInteractionListener;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.impl.campaign.rulecmd.FireAll;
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
import org.magiclib.bounty.ActiveBounty;
import org.magiclib.bounty.MagicBountyCoordinator;
import org.magiclib.bounty.MagicBountyLoader;
import org.magiclib.bounty.MagicBountySpec;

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
            case "canStartValeQuest": {
                if (!ORA_People.isStoryModeAvailable() || !ORA_HarmonicEchoIntel.canStartQuest()) {
                    return false;
                }
                ORA_HarmonicEchoIntel.syncTargetTokens();
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora == null || ora.isAtWorst(Factions.PLAYER, RepLevel.NEUTRAL);
            }

            case "canOfferKestrelQuest": {
                if (!ORA_People.isStoryModeAvailable() || !ORA_HarmonicEchoIntel.canStartQuest()) {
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
                    intel.advanceToRelay(ORA_HarmonicEchoIntel.COURIER_MODE_CLEAN, text);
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
                    intel.advanceToRelay(ORA_HarmonicEchoIntel.COURIER_MODE_BURNED, text);
                    return true;
                }
                return false;
            }

            case "advanceLumenPaid": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel == null) {
                    return false;
                }
                CargoAPI cargo = getPlayerCargo(sector);
                if (cargo == null || cargo.getCredits().get() < LUMEN_BROKER_FEE) {
                    return false;
                }
                cargo.getCredits().subtract(LUMEN_BROKER_FEE);
                if (text != null) {
                    AddRemoveCommodity.addCreditsLossText(LUMEN_BROKER_FEE, text);
                }
                intel.advanceToRelay(ORA_HarmonicEchoIntel.COURIER_MODE_PAID, text);
                return true;
            }

            case "isCourierMode": {
                if (params.size() < 2) {
                    return false;
                }
                String expected = params.get(1).getString(memoryMap);
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                return intel != null && expected != null
                        && expected.equals(intel.getStage1Method());
            }

            case "resolveHarmonicCourier": {
                ORA_HarmonicEchoIntel intel = ORA_HarmonicEchoIntel.getActive();
                if (intel == null || !ORA_HarmonicEchoIntel.STAGE_RELAY.equals(intel.getStage())) {
                    return false;
                }
                String mode = params.size() > 1 ? params.get(1).getString(memoryMap) : "BLUFF";
                if ("BRIBE".equals(mode)) {
                    CargoAPI cargo = getPlayerCargo(sector);
                    if (cargo == null || cargo.getCredits().get() < ORA_HarmonicEchoIntel.COURIER_BRIBE_CREDITS) {
                        return false;
                    }
                    cargo.getCredits().subtract(ORA_HarmonicEchoIntel.COURIER_BRIBE_CREDITS);
                    if (text != null) {
                        AddRemoveCommodity.addCreditsLossText(ORA_HarmonicEchoIntel.COURIER_BRIBE_CREDITS, text);
                    }
                    intel.advanceToThreeBodiesFromCourier(false, text);
                    return true;
                }
                if ("ATTACK".equals(mode)) {
                    intel.turnCourierHostile();
                    return true;
                }
                intel.advanceToThreeBodiesFromCourier(false, text);
                return true;
            }

            case "canLaunchAssemblyBounty": {
                if (!ORA_People.isStoryModeAvailable()) {
                    return false;
                }
                if (!"DONE".equals(sector.getPlayerMemoryWithoutUpdate().getString(ORA_HarmonicEchoIntel.QUEST_STAGE_KEY))) {
                    return false;
                }
                if (sector.getMemoryWithoutUpdate().getBoolean("$ora_bounty_assembly_done_succeeded")) {
                    return false;
                }
                MagicBountyCoordinator coord = MagicBountyCoordinator.getInstance();
                if (coord == null) {
                    return false;
                }
                if (coord.getCompletedBounties() != null
                        && coord.getCompletedBounties().contains(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID)) {
                    return false;
                }
                ActiveBounty existing = coord.getActiveBounty(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID);
                if (existing != null && existing.getStage() != ActiveBounty.Stage.NotAccepted) {
                    return false;
                }
                return MagicBountyLoader.getBountyData(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID) != null;
            }

            case "launchAssemblyBounty": {
                if (!ORA_People.isStoryModeAvailable()) {
                    return false;
                }
                if (sector.getMemoryWithoutUpdate().getBoolean("$ora_bounty_assembly_done_succeeded")) {
                    return false;
                }
                MagicBountyCoordinator coord = MagicBountyCoordinator.getInstance();
                if (coord == null) {
                    return false;
                }
                if (coord.getCompletedBounties() != null
                        && coord.getCompletedBounties().contains(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID)) {
                    return false;
                }
                MagicBountySpec spec = MagicBountyLoader.getBountyData(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID);
                if (spec == null) {
                    return false;
                }
                ActiveBounty active = coord.getActiveBounty(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID);
                if (active != null) {
                    if (active.getStage() != ActiveBounty.Stage.NotAccepted) {
                        return false;
                    }
                } else {
                    active = coord.createActiveBounty(ORA_HarmonicEchoIntel.ASSEMBLY_BOUNTY_ID, spec);
                    if (active == null) {
                        return false;
                    }
                }
                active.acceptBounty(
                        sector.getPlayerFleet(),
                        spec.job_reputation_reward,
                        spec.job_forFaction
                );
                if (text != null) {
                    text.addPara("Priority bounty accepted: %s (%s). Tracking intel uploaded to your console.",
                            Misc.getHighlightColor(), spec.job_name, "Vigil of Diana Maal");
                }
                return true;
            }

            case "isOraNotHostile": {
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora != null && !ora.isHostileTo(Factions.PLAYER);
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
                if (!ORA_People.isStoryModeAvailable()) {
                    return false;
                }
                if (ORA_HostileActivityFactor.isDefeatedExpedition()
                        || ORA_HostileActivityFactor.isSignedAccord()) {
                    return false;
                }
                if (Misc.getPlayerMarkets(false).isEmpty()) {
                    return false;
                }
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.NEUTRAL);
            }

            case "hasActiveCrisisPressure": {
                if (ORA_HostileActivityFactor.isDefeatedExpedition()
                        || ORA_HostileActivityFactor.isSignedAccord()) {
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
                if (ORA_HostileActivityFactor.isBrokeAccord()) {
                    return false;
                }
                if (ORA_HostileActivityFactor.isOraCommissioned()) {
                    return true;
                }
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.COOPERATIVE);
            }

            case "onBountyConclusion": {
                ORA_PaintjobUtil.handleBountyConclusionsAndNotify();
                ORA_People.checkBountyContactHandshakes();
                return true;
            }

            case "hasStationCacheLoot": {
                MarketAPI m = getDialogMarket(dialog);
                SubmarketAPI storage = m != null ? m.getSubmarket(Submarkets.SUBMARKET_STORAGE) : null;
                if (storage == null || storage.getCargo() == null) {
                    return false;
                }
                boolean hasShips = storage.getCargo().getMothballedShips() != null
                        && !storage.getCargo().getMothballedShips().getMembersListCopy().isEmpty();
                return !storage.getCargo().isEmpty() || hasShips;
            }

            case "lootStationCache": {
                if (dialog == null) {
                    return false;
                }
                MarketAPI m = getDialogMarket(dialog);
                SubmarketAPI storage = m != null ? m.getSubmarket(Submarkets.SUBMARKET_STORAGE) : null;
                if (storage == null || storage.getCargo() == null) {
                    return false;
                }
                final CargoAPI backingCargo = storage.getCargo();
                boolean hasShips = backingCargo.getMothballedShips() != null
                        && !backingCargo.getMothballedShips().getMembersListCopy().isEmpty();
                if (backingCargo.isEmpty() && !hasShips) {
                    return false;
                }
                // VisualPanelAPI.showLoot() does not display or transfer CargoData.getMothballedShips();
                // transfer any stored mothballed hulls directly into the player fleet to avoid an un-lootable loop.
                if (hasShips && sector.getPlayerFleet() != null && sector.getPlayerFleet().getFleetData() != null) {
                    for (FleetMemberAPI fm : backingCargo.getMothballedShips().getMembersListCopy()) {
                        sector.getPlayerFleet().getFleetData().addFleetMember(fm);
                        if (text != null) {
                            String shipLabel = (fm.getShipName() != null && !fm.getShipName().isEmpty())
                                    ? fm.getShipName() : fm.getHullSpec().getHullName();
                            text.addPara("Recovered mothballed vessel %s.",
                                    Misc.getPositiveHighlightColor(), shipLabel);
                        }
                    }
                    backingCargo.getMothballedShips().clear();
                }
                if (backingCargo.isEmpty()) {
                    dialog.dismiss();
                    dialog.hideTextPanel();
                    dialog.hideVisualPanel();
                    return true;
                }
                final CargoAPI salvage = Global.getFactory().createCargo(true);
                salvage.addAll(backingCargo);
                backingCargo.clear();
                final InteractionDialogAPI activeDialog = dialog;
                dialog.getVisualPanel().showLoot("Salvaged", salvage, false, true, true, new CoreInteractionListener() {
                    @Override
                    public void coreUIDismissed() {
                        // Return any uncollected cargo back into station storage instead of deleting it
                        if (!salvage.isEmpty()) {
                            backingCargo.addAll(salvage);
                        }
                        activeDialog.dismiss();
                        activeDialog.hideTextPanel();
                        activeDialog.hideVisualPanel();
                    }
                });
                return true;
            }

            case "lootAilmentCache": {
                if (dialog == null) {
                    return false;
                }
                float extLootMult = Misc.isExtended()
                        ? Global.getSettings().getFloat("ext_commoditySalvageDropFraction")
                        : 1f;
                if (!Misc.isExtended() && sector.getPlayerFleet() != null
                        && sector.getPlayerFleet().getFleetData() != null) {
                    FleetMemberAPI member = sector.getPlayerFleet().getFleetData().addFleetMember("tarsus_d_Standard");
                    if (member != null) {
                        member.setShipName("ISS Cold Comfort");
                        member.getRepairTracker().setMothballed(true);
                        if (text != null) {
                            text.addPara("Recovered the trapped Tarsus-class freighter %s.",
                                    Misc.getPositiveHighlightColor(), "ISS Cold Comfort");
                        }
                    }
                }
                CargoAPI salvage = Global.getFactory().createCargo(true);
                if (Misc.isExtended() && Misc.usePartsBasedDModRepairs()) {
                    salvage.addCommodity(Commodities.PARTS, 1);
                }
                salvage.addCommodity(Commodities.VOLATILES, Math.max(1, Math.round(45 * extLootMult)));
                salvage.addCommodity(Commodities.SUPPLIES, Math.max(1, Math.round(12 * extLootMult)));
                salvage.addCommodity(Commodities.FUEL, Math.max(1, Math.round(15 * extLootMult)));

                final InteractionDialogAPI activeDialog = dialog;
                final Map<String, MemoryAPI> activeMem = memoryMap;
                dialog.getVisualPanel().showLoot("Salvaged", salvage, false, true, true, new CoreInteractionListener() {
                    @Override
                    public void coreUIDismissed() {
                        activeDialog.getOptionPanel().clearOptions();
                        FireAll.fire(null, activeDialog, activeMem, "PopulateOptions");
                    }
                });
                return true;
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
            if (ORA_HostileActivityCause.isExportingOrgans(m)) {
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
