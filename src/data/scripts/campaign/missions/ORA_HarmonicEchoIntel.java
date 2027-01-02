package data.scripts.campaign.missions;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.ai.ModularFleetAIAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.listeners.FleetEventListener;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.FullName.Gender;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Voices;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import data.scripts.campaign.crisis.ORA_HostileActivityFactor;
import data.scripts.util.ORA_PaintjobUtil;
import java.awt.Color;
import java.util.Random;
import java.util.Set;
import org.lwjgl.util.vector.Vector2f;

/**
 * 3-stage ORA lore investigation quest ("The Harmonic Echo"):
 * Works dynamically in both Corvus mode (Lum'en Factory -> 3 Bodies) and
 * Nexerelin Random Sector mode (resolved ORA outpost -> Independent ruins world),
 * with bonus ambush-victory payoffs and 3-way delivery choices.
 */
public class ORA_HarmonicEchoIntel extends BaseIntelPlugin {

    public static final String QUEST_STAGE_KEY = "$ora_quest_stage";
    public static final String QUEST_SPONSOR_KEY = "$ora_quest_sponsor";
    public static final String QUEST_OUTCOME_KEY = "$ora_quest_outcome";
    public static final String AMBUSH_FLEET_FLAG = "$ora_harmonic_ambush";
    public static final String AMBUSH_DEFEATED_KEY = "$ora_harmonic_ambush_defeated";
    public static final String COURIER_FLEET_FLAG = "$ora_harmonic_courier";
    public static final String COURIER_MODE_KEY = "$ora_harmonic_courier_mode";
    public static final String COURIER_RESOLVED_KEY = "$ora_harmonic_courier_resolved";
    public static final String KESTREL_BP_GRANTED_KEY = "$ora_quest_kestrel_bp_granted";
    public static final String ASSEMBLY_BOUNTY_ID = "ora_bounty_assembly";

    public static final String STAGE_LUMEN = "LUMEN";
    public static final String STAGE_RELAY = "RELAY";
    public static final String STAGE_THREE_BODIES = "THREE_BODIES";
    public static final String STAGE_DELIVER = "DELIVER";
    public static final String STAGE_DONE = "DONE";
    public static final String STAGE_FAILED = "FAILED";

    public static final String COURIER_MODE_CLEAN = "CLEAN";
    public static final String COURIER_MODE_PAID = "PAID";
    public static final String COURIER_MODE_BURNED = "BURNED";

    public static final int COURIER_BRIBE_CREDITS = 8000;
    public static final int COURIER_SALVAGE_BONUS = 15000;

    public static final String SPONSOR_KESTREL = "KESTREL";
    public static final String SPONSOR_VALE = "VALE";

    public static final String OUTCOME_KESTREL = "KESTREL";
    public static final String OUTCOME_VALE = "VALE";
    public static final String OUTCOME_MARLOW = "MARLOW";
    public static final String OUTCOME_EXPOSE = "EXPOSE";

    public static final int REWARD_CREDITS_KESTREL = 65000;
    public static final int REWARD_CREDITS_VALE = 50000;
    public static final int REWARD_CREDITS_MARLOW = 110000;
    public static final int REWARD_CREDITS_EXPOSE = 55000;

    public static final int BONUS_AMBUSH_KESTREL = 45000;
    public static final int BONUS_AMBUSH_VALE = 35000;
    public static final int BONUS_AMBUSH_MARLOW = 50000;
    public static final int BONUS_AMBUSH_EXPOSE = 35000;

    public static final String MONITOR_COMMANDER_ID = "ora_monitor_veren_kael";
    public static final String COURIER_COMMANDER_ID = "ora_courier_daren_sol";
    private static final String ASSEMBLY_BOUNTY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";

    private String stage = STAGE_LUMEN;
    private String sponsor = SPONSOR_KESTREL;
    private String outcome = null;
    private String stage1Method = COURIER_MODE_CLEAN;
    private boolean ambushDefeatedAtCompletion = false;

    private String stage1MarketId;
    private String stage2MarketId;
    private String stage1CachedName;
    private String stage1CachedSys;
    private String stage2CachedName;
    private String stage2CachedSys;
    private CampaignFleetAPI courierFleet;
    private CampaignFleetAPI ambushFleet;
    private float checkDays = 0f;

    public ORA_HarmonicEchoIntel(String sponsor) {
        this.sponsor = sponsor != null ? sponsor : SPONSOR_KESTREL;
        this.stage = STAGE_LUMEN;
        SectorAPI sector = Global.getSector();
        MarketAPI m1 = ORA_People.resolveStage1Market(sector);
        this.stage1MarketId = m1 != null ? m1.getId() : ORA_People.MARKET_LUMEN;
        cacheStage1Labels(m1);
        MarketAPI m2 = ORA_People.resolveStage2Market(sector, this.stage1MarketId);
        this.stage2MarketId = m2 != null ? m2.getId() : ORA_People.MARKET_THREE_BODIES;
        cacheStage2Labels(m2);
        syncMemoryFlags();
        setImportant(true);
    }

    private void cacheStage1Labels(MarketAPI m1) {
        if (m1 != null) {
            if (m1.getName() != null && !m1.getName().isEmpty()) {
                stage1CachedName = m1.getName();
            }
            stage1CachedSys = ORA_People.getSystemName(m1);
        }
    }

    private void cacheStage2Labels(MarketAPI m2) {
        if (m2 != null) {
            if (m2.getName() != null && !m2.getName().isEmpty()) {
                stage2CachedName = m2.getName();
            }
            stage2CachedSys = ORA_People.getSystemName(m2);
        }
    }

    private String resolveStage1Name(MarketAPI m1) {
        cacheStage1Labels(m1);
        return stage1CachedName != null ? stage1CachedName : "the Alliance clinic station";
    }

    private String resolveStage1Sys(MarketAPI m1) {
        cacheStage1Labels(m1);
        return stage1CachedSys != null ? stage1CachedSys : "Outer Rim";
    }

    private String resolveStage2Name(MarketAPI m2) {
        cacheStage2Labels(m2);
        return stage2CachedName != null ? stage2CachedName : "the Domain relay world";
    }

    private String resolveStage2Sys(MarketAPI m2) {
        cacheStage2Labels(m2);
        return stage2CachedSys != null ? stage2CachedSys : "Outer Rim";
    }

    public static ORA_HarmonicEchoIntel getActive() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getIntelManager() == null) {
            return null;
        }
        return (ORA_HarmonicEchoIntel) sector.getIntelManager().getFirstIntel(ORA_HarmonicEchoIntel.class);
    }

    public static boolean canStartQuest() {
        if (!ORA_People.isStoryModeAvailable()) {
            return false;
        }
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return false;
        }
        String current = sector.getPlayerMemoryWithoutUpdate().getString(QUEST_STAGE_KEY);
        if (STAGE_DONE.equals(current)) {
            return false;
        }
        if (current != null && !current.isEmpty() && !STAGE_FAILED.equals(current)) {
            return false;
        }
        if (getActive() != null && !getActive().isEnded() && !STAGE_FAILED.equals(getActive().getStage())) {
            return false;
        }
        MarketAPI m1 = ORA_People.resolveStage1Market(sector);
        if (m1 == null) {
            return false;
        }
        MarketAPI m2 = ORA_People.resolveStage2Market(sector, m1.getId());
        return m2 != null;
    }

    /**
     * Populates rule-dialogue tokens for Stage 1 / Stage 2 targets and VIP home markets
     * (works before quest start as well as during active quests in both Corvus and Random Sector).
     */
    public static void syncTargetTokens() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return;
        }
        ORA_People.syncVipMarketTokens(sector);
        ORA_HarmonicEchoIntel active = getActive();
        MarketAPI m1 = active != null
                ? active.getStage1Market()
                : ORA_People.resolveStage1Market(sector);
        MarketAPI m2 = active != null
                ? active.getStage2Market()
                : ORA_People.resolveStage2Market(sector, m1 != null ? m1.getId() : null);

        MemoryAPI mem = sector.getPlayerMemoryWithoutUpdate();
        String s1Name = active != null ? active.resolveStage1Name(m1) : (m1 != null ? m1.getName() : "the Alliance clinic station");
        String s1Sys = active != null ? active.resolveStage1Sys(m1) : (m1 != null ? ORA_People.getSystemName(m1) : "Outer Rim");
        String s2Name = active != null ? active.resolveStage2Name(m2) : (m2 != null ? m2.getName() : "the Domain relay world");
        String s2Sys = active != null ? active.resolveStage2Sys(m2) : (m2 != null ? ORA_People.getSystemName(m2) : "Outer Rim");
        mem.set("$ora_quest_stage1_name", s1Name);
        mem.set("$ora_quest_stage1_sys", s1Sys);
        mem.set("$ora_quest_stage2_name", s2Name);
        mem.set("$ora_quest_stage2_sys", s2Sys);
    }

    public static ORA_HarmonicEchoIntel startQuest(String sponsor, TextPanelAPI text) {
        if (!canStartQuest()) {
            return getActive();
        }
        ORA_HarmonicEchoIntel intel = new ORA_HarmonicEchoIntel(sponsor);
        Global.getSector().getIntelManager().addIntel(intel, false, text);
        if (!Global.getSector().getScripts().contains(intel)) {
            Global.getSector().addScript(intel);
        }
        syncTargetTokens();
        return intel;
    }

    @Override
    protected void notifyEnded() {
        super.notifyEnded();
        if (Global.getSector() != null) {
            Global.getSector().removeScript(this);
        }
    }

    @Override
    public void reportRemovedIntel() {
        super.reportRemovedIntel();
        if (Global.getSector() != null) {
            Global.getSector().removeScript(this);
        }
    }

    @Override
    protected void advanceImpl(float amount) {
        if (STAGE_DONE.equals(stage) || STAGE_FAILED.equals(stage) || isEnding() || isEnded()) {
            return;
        }
        if (!ORA_People.isStoryModeAvailable()) {
            failQuest();
            return;
        }
        checkDays += Misc.getDays(amount);
        if (checkDays < 0.5f) {
            return;
        }
        checkDays = 0f;

        ORA_People.ensurePeopleCreated();
        syncTargetTokens();

        if (STAGE_LUMEN.equals(stage) && getStage1Market() == null) {
            failQuest();
        } else if (STAGE_RELAY.equals(stage)) {
            if (courierFleet == null || !courierFleet.isAlive() || courierFleet.isDespawning()) {
                if (getStage1Market() != null) {
                    spawnRelayCourierFleet();
                } else {
                    advanceToThreeBodiesFromCourier(false, null);
                }
            } else if (courierFleet.getCurrentAssignment() == null) {
                MarketAPI m1 = getStage1Market();
                SectorEntityToken anchor = (m1 != null) ? findCourierAnchor(m1) : courierFleet;
                if (COURIER_MODE_BURNED.equals(stage1Method)) {
                    courierFleet.addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, anchor, 120f,
                            "holding near the jump point awaiting extraction");
                } else {
                    courierFleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, anchor, 180f,
                            "holding position at a dead-drop relay buoy");
                }
            }
        } else if (STAGE_THREE_BODIES.equals(stage) && getStage2Market() == null) {
            failQuest();
        } else if (STAGE_DELIVER.equals(stage) && !hasAnyValidDeliveryContact()) {
            failQuest();
        }
    }

    private static boolean hasAnyValidDeliveryContact() {
        SectorAPI sector = Global.getSector();
        PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
        if (kestrel != null && ORA_People.isValidVipMarket(kestrel.getMarket(), ORA_People.ORA_FACTION_ID)) {
            return true;
        }
        PersonAPI vale = ORA_People.getPerson(ORA_People.STEWARD_VALE);
        if (vale != null && ORA_People.isValidVipMarket(vale.getMarket(), ORA_People.ORA_FACTION_ID)) {
            return true;
        }
        PersonAPI marlow = ORA_People.getPerson(ORA_People.MARLOW_TWINS);
        return marlow != null && ORA_People.isValidVipMarket(marlow.getMarket(), Factions.INDEPENDENT);
    }

    private void failQuest() {
        if (STAGE_DONE.equals(stage) || STAGE_FAILED.equals(stage)) {
            return;
        }
        stage = STAGE_FAILED;
        syncMemoryFlags();
        disengageCourierFleet(courierFleet);
        disengageAmbushFleet(ambushFleet);
        setImportant(false);
        sendUpdateIfPlayerHasIntel(STAGE_FAILED, false);
        endAfterDelay();
    }

    public String getStage() {
        return stage;
    }

    public String getSponsor() {
        return sponsor;
    }

    public String getStage1MarketId() {
        if (stage1MarketId == null) {
            stage1MarketId = ORA_People.MARKET_LUMEN;
        }
        return stage1MarketId;
    }

    public String getStage2MarketId() {
        if (stage2MarketId == null) {
            stage2MarketId = ORA_People.MARKET_THREE_BODIES;
        }
        return stage2MarketId;
    }

    public MarketAPI getStage1Market() {
        SectorAPI sector = Global.getSector();
        MarketAPI m = ORA_People.getLiveMarket(sector, getStage1MarketId());
        // Freeze Stage 1 market once the courier has already spawned in that system
        if (!STAGE_RELAY.equals(stage)
                && (m == null || !ORA_People.ORA_FACTION_ID.equals(m.getFactionId()))) {
            m = ORA_People.resolveStage1Market(sector);
            if (m != null) {
                stage1MarketId = m.getId();
            }
        }
        cacheStage1Labels(m);
        return m;
    }

    public MarketAPI getStage2Market() {
        SectorAPI sector = Global.getSector();
        MarketAPI m = ORA_People.getLiveMarket(sector, getStage2MarketId());
        if (m == null || m.isInvalidMissionTarget() || Factions.NEUTRAL.equals(m.getFactionId())) {
            m = ORA_People.resolveStage2Market(sector, getStage1MarketId());
            if (m != null) {
                stage2MarketId = m.getId();
            }
        }
        cacheStage2Labels(m);
        return m;
    }

    public String getStage1Method() {
        return stage1Method != null ? stage1Method : COURIER_MODE_CLEAN;
    }

    public CampaignFleetAPI getCourierFleet() {
        return courierFleet;
    }

    public void advanceToRelay(String method, TextPanelAPI text) {
        if (!STAGE_LUMEN.equals(stage)) {
            return;
        }
        this.stage1Method = (method != null && !method.isEmpty()) ? method : COURIER_MODE_CLEAN;
        this.stage = STAGE_RELAY;
        syncMemoryFlags();
        syncTargetTokens();
        spawnRelayCourierFleet();
        if (STAGE_RELAY.equals(stage)) {
            sendUpdateIfPlayerHasIntel(STAGE_RELAY, text);
        }
    }

    public void advanceToThreeBodies(TextPanelAPI text) {
        if (!STAGE_LUMEN.equals(stage) && !STAGE_RELAY.equals(stage)) {
            return;
        }
        this.stage = STAGE_THREE_BODIES;
        syncMemoryFlags();
        syncTargetTokens();
        sendUpdateIfPlayerHasIntel(STAGE_THREE_BODIES, text);
    }

    public void advanceToThreeBodiesFromCourier(boolean recoveredFromWreck, TextPanelAPI text) {
        if (!STAGE_RELAY.equals(stage)) {
            return;
        }
        SectorAPI sector = Global.getSector();
        if (sector != null) {
            MemoryAPI mem = sector.getPlayerMemoryWithoutUpdate();
            if (!mem.getBoolean(COURIER_RESOLVED_KEY)) {
                mem.set(COURIER_RESOLVED_KEY, true);
                if (recoveredFromWreck) {
                    CargoAPI cargo = sector.getPlayerFleet() != null ? sector.getPlayerFleet().getCargo() : null;
                    if (cargo != null) {
                        cargo.getCredits().add(COURIER_SALVAGE_BONUS);
                        cargo.addWeapons("ora_eschewal", 1);
                        if (text != null) {
                            AddRemoveCommodity.addCreditsGainText(COURIER_SALVAGE_BONUS, text);
                            AddRemoveCommodity.addWeaponGainText("ora_eschewal", 1, text);
                        }
                    }
                    if (text == null && sector.getCampaignUI() != null) {
                        MessageIntel msg = new MessageIntel(
                                "Recovered encrypted Domain relay shard from the Assembly courier wreck (+"
                                        + Misc.getDGSCredits(COURIER_SALVAGE_BONUS) + ", 1x Eschewal Projector).",
                                Misc.getTextColor());
                        FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                        if (ora != null) {
                            msg.setIcon(ora.getCrest());
                        }
                        msg.setSound(Sounds.REP_GAIN);
                        sector.getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
                    }
                }
            }
        }
        disengageCourierFleet(courierFleet);
        this.stage = STAGE_THREE_BODIES;
        syncMemoryFlags();
        syncTargetTokens();
        sendUpdateIfPlayerHasIntel(STAGE_THREE_BODIES, text);
    }

    public void turnCourierHostile() {
        CampaignFleetAPI fleet = this.courierFleet;
        if (fleet == null || !fleet.isAlive()) {
            return;
        }
        MemoryAPI fmem = fleet.getMemoryWithoutUpdate();
        fmem.unset(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE);
        fmem.set(MemFlags.MEMORY_KEY_MAKE_HOSTILE, true);
        fmem.set(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE, true);
        fmem.set(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST, true);
        fmem.set(MemFlags.MEMORY_KEY_NO_REP_IMPACT, true);
        fmem.set(MemFlags.FLEET_DO_NOT_IGNORE_PLAYER, true);
        fmem.set(COURIER_MODE_KEY, COURIER_MODE_BURNED);
        this.stage1Method = COURIER_MODE_BURNED;
        if (fleet.getAI() instanceof ModularFleetAIAPI) {
            ModularFleetAIAPI mAI = (ModularFleetAIAPI) fleet.getAI();
            if (mAI.getTacticalModule() != null) {
                mAI.getTacticalModule().forceTargetReEval();
            }
        }
        SectorAPI sector = Global.getSector();
        if (sector != null && sector.getPlayerFleet() != null) {
            fleet.clearAssignments();
            fleet.addAssignment(FleetAssignment.INTERCEPT, sector.getPlayerFleet(), 20f,
                    "intercepting your fleet to silence the telemetry leak");
            SectorEntityToken holdAnchor = getStage1Market() != null ? getStage1Market().getPrimaryEntity() : fleet;
            fleet.addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, holdAnchor, 60f,
                    "running silent near the relay dead-drop");
        }
    }

    public void advanceToDeliverAndSpawnAmbush(TextPanelAPI text) {
        if (!STAGE_THREE_BODIES.equals(stage)) {
            return;
        }
        stage = STAGE_DELIVER;
        syncMemoryFlags();
        syncTargetTokens();
        spawnRogueAssemblyMonitorFleet();
        sendUpdateIfPlayerHasIntel(STAGE_DELIVER, text);
    }

    public void exposeAndDestroyRelay(TextPanelAPI text) {
        if (!STAGE_THREE_BODIES.equals(stage)) {
            return;
        }
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI playerFleet = sector != null ? sector.getPlayerFleet() : null;
        CargoAPI cargo = playerFleet != null ? playerFleet.getCargo() : null;

        this.outcome = OUTCOME_EXPOSE;
        this.ambushDefeatedAtCompletion = false;
        this.stage = STAGE_DONE;
        if (sector != null) {
            sector.getMemoryWithoutUpdate().set(ORA_People.HARMONIC_ECHO_COMPLETED_KEY, true);
        }
        syncMemoryFlags();
        syncTargetTokens();

        if (cargo != null) {
            cargo.getCredits().add(REWARD_CREDITS_EXPOSE);
            cargo.addWeapons("ora_eschewal", 2);
            cargo.addWeapons("ora_invocation", 1);
            if (text != null) {
                AddRemoveCommodity.addCreditsGainText(REWARD_CREDITS_EXPOSE, text);
                AddRemoveCommodity.addWeaponGainText("ora_eschewal", 2, text);
                AddRemoveCommodity.addWeaponGainText("ora_invocation", 1, text);
            }
        }

        PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
        Misc.adjustRep(-0.18f, RepLevel.VENGEFUL, ORA_People.ORA_FACTION_ID,
                -0.15f, RepLevel.VENGEFUL, kestrel, text);
        Misc.adjustRep(0.08f, RepLevel.COOPERATIVE, Factions.INDEPENDENT,
                0f, RepLevel.NEUTRAL, null, text);
        ORA_PaintjobUtil.ensureCombatPaintjobListenerAttached(sector);
        spawnRogueAssemblyMonitorFleet();
        setImportant(false);
        sendUpdateIfPlayerHasIntel(STAGE_DONE, text);
        endAfterDelay();
    }

    public static boolean isOraFriendlyOrCommissioned(SectorAPI sector) {
        if (ORA_HostileActivityFactor.isOraCommissioned()) {
            return true;
        }
        if (sector == null) {
            return false;
        }
        FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
        return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY);
    }

    public void completeQuest(String chosenOutcome, TextPanelAPI text) {
        if (!STAGE_DELIVER.equals(stage)) {
            return;
        }
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI playerFleet = sector != null ? sector.getPlayerFleet() : null;
        CargoAPI cargo = playerFleet != null ? playerFleet.getCargo() : null;
        boolean defeatedAmbush = sector != null
                && sector.getPlayerMemoryWithoutUpdate().getBoolean(AMBUSH_DEFEATED_KEY);

        this.outcome = chosenOutcome;
        this.ambushDefeatedAtCompletion = defeatedAmbush;
        this.stage = STAGE_DONE;
        if (sector != null) {
            sector.getMemoryWithoutUpdate().set(ORA_People.HARMONIC_ECHO_COMPLETED_KEY, true);
        }
        syncMemoryFlags();

        if (OUTCOME_KESTREL.equals(chosenOutcome)) {
            int totalCredits = REWARD_CREDITS_KESTREL + (defeatedAmbush ? BONUS_AMBUSH_KESTREL : 0);
            float oraRep = defeatedAmbush ? 0.18f : 0.12f;
            boolean grantWeaponPackage = defeatedAmbush || isOraFriendlyOrCommissioned(sector);
            if (cargo != null) {
                cargo.getCredits().add(totalCredits);
                cargo.addWeapons("ora_invocation", 2);
                if (grantWeaponPackage) {
                    cargo.addSpecial(new SpecialItemData("ora_weapon_package", null), 1);
                    if (sector != null) {
                        sector.getPlayerMemoryWithoutUpdate().set(KESTREL_BP_GRANTED_KEY, true);
                    }
                }
                if (text != null) {
                    AddRemoveCommodity.addCreditsGainText(totalCredits, text);
                    AddRemoveCommodity.addWeaponGainText("ora_invocation", 2, text);
                    if (grantWeaponPackage) {
                        text.addPara("Received %s.", Misc.getHighlightColor(), "O.R.A. Weapons Blueprint Package");
                    }
                }
            }
            PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
            Misc.adjustRep(oraRep, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                    0.15f, RepLevel.COOPERATIVE, kestrel, text);
            MarketAPI fallback = ORA_People.getLiveMarket(sector, ORA_People.MARKET_POINCARE);
            if (fallback == null) {
                fallback = ORA_People.findLargestLiveOraMarket(sector);
            }
            ORA_People.ensureContactUnlocked(ORA_People.DIRECTOR_KESTREL, fallback, text);
        } else if (OUTCOME_VALE.equals(chosenOutcome)) {
            int totalCredits = REWARD_CREDITS_VALE + (defeatedAmbush ? BONUS_AMBUSH_VALE : 0);
            if (cargo != null) {
                cargo.getCredits().add(totalCredits);
                cargo.addWeapons("ora_incantation", 2);
                cargo.addWeapons("ora_sempiternal", 2);
                if (defeatedAmbush) {
                    cargo.addWeapons("ora_invocation", 2);
                    cargo.addWeapons("ora_animus", 1);
                }
                if (text != null) {
                    AddRemoveCommodity.addCreditsGainText(totalCredits, text);
                    AddRemoveCommodity.addWeaponGainText("ora_incantation", 2, text);
                    AddRemoveCommodity.addWeaponGainText("ora_sempiternal", 2, text);
                    if (defeatedAmbush) {
                        AddRemoveCommodity.addWeaponGainText("ora_invocation", 2, text);
                        AddRemoveCommodity.addWeaponGainText("ora_animus", 1, text);
                    }
                }
            }
            PersonAPI vale = ORA_People.getPerson(ORA_People.STEWARD_VALE);
            Misc.adjustRep(0.08f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                    0.20f, RepLevel.COOPERATIVE, vale, text);
            MarketAPI fallback = ORA_People.getLiveMarket(sector, ORA_People.MARKET_MARBLE);
            if (fallback == null) {
                fallback = ORA_People.findLargestLiveOraMarket(sector);
            }
            ORA_People.ensureContactUnlocked(ORA_People.STEWARD_VALE, fallback, text);
        } else if (OUTCOME_MARLOW.equals(chosenOutcome)) {
            int totalCredits = REWARD_CREDITS_MARLOW + (defeatedAmbush ? BONUS_AMBUSH_MARLOW : 0);
            if (cargo != null) {
                cargo.getCredits().add(totalCredits);
                if (text != null) {
                    AddRemoveCommodity.addCreditsGainText(totalCredits, text);
                }
            }
            PersonAPI marlow = ORA_People.getPerson(ORA_People.MARLOW_TWINS);
            PersonAPI sponsorPerson = SPONSOR_VALE.equals(sponsor)
                    ? ORA_People.getPerson(ORA_People.STEWARD_VALE)
                    : ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
            float sponsorDelta = SPONSOR_KESTREL.equals(sponsor) ? -0.30f : -0.25f;
            Misc.adjustRep(0.08f, RepLevel.COOPERATIVE, Factions.INDEPENDENT,
                    0.20f, RepLevel.COOPERATIVE, marlow, text);
            Misc.adjustRep(-0.25f, RepLevel.VENGEFUL, ORA_People.ORA_FACTION_ID,
                    sponsorDelta, RepLevel.VENGEFUL, sponsorPerson, text);
            MarketAPI fallback = ORA_People.getLiveMarket(sector, ORA_People.MARKET_SATIATE);
            if (fallback == null) {
                fallback = ORA_People.findLargestLiveIndependentMarket(sector);
            }
            ORA_People.ensureContactUnlocked(ORA_People.MARLOW_TWINS, fallback, text);
        }

        // Diplomatic delivery (Kestrel, Vale, or Sera Marlow) unlocks the Boreal Frost livery
        ORA_PaintjobUtil.unlockFamilyWithDialogText(ORA_PaintjobUtil.FAMILY_BOREAL_FROST, "Boreal Frost", text);
        disengageCourierFleet(courierFleet);
        disengageAmbushFleet(ambushFleet);
        setImportant(false);
        sendUpdateIfPlayerHasIntel(STAGE_DONE, text);
        endAfterDelay();
    }

    public static void disengageCourierFleet(CampaignFleetAPI fleet) {
        if (fleet == null || !fleet.isAlive()) {
            return;
        }
        MemoryAPI fmem = fleet.getMemoryWithoutUpdate();
        fmem.unset(COURIER_FLEET_FLAG);
        fmem.unset(MemFlags.MEMORY_KEY_MAKE_HOSTILE);
        fmem.unset(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE);
        fmem.unset(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST);
        fmem.unset(MemFlags.FLEET_IGNORES_OTHER_FLEETS);
        fmem.unset(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS);
        fmem.unset(MemFlags.FLEET_DO_NOT_IGNORE_PLAYER);
        fmem.set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
        Misc.makeUnimportant(fleet, "ora_harmonic_courier");
        if (fleet.getAI() instanceof ModularFleetAIAPI) {
            ModularFleetAIAPI mAI = (ModularFleetAIAPI) fleet.getAI();
            if (mAI.getTacticalModule() != null) {
                mAI.getTacticalModule().forceTargetReEval();
            }
        }
        fleet.clearAssignments();
        Misc.giveStandardReturnToSourceAssignments(fleet, true);
    }

    public static void disengageAmbushFleet(CampaignFleetAPI fleet) {
        if (fleet == null || !fleet.isAlive()) {
            return;
        }
        MemoryAPI fmem = fleet.getMemoryWithoutUpdate();
        fmem.unset(AMBUSH_FLEET_FLAG);
        fmem.unset(MemFlags.MEMORY_KEY_MAKE_HOSTILE);
        fmem.unset(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE);
        fmem.unset(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST);
        fmem.unset(MemFlags.FLEET_IGNORES_OTHER_FLEETS);
        fmem.unset(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS);
        fmem.unset(MemFlags.FLEET_DO_NOT_IGNORE_PLAYER);
        fmem.set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
        Misc.makeUnimportant(fleet, "ora_harmonic_ambush");
        if (fleet.getAI() instanceof ModularFleetAIAPI) {
            ModularFleetAIAPI mAI = (ModularFleetAIAPI) fleet.getAI();
            if (mAI.getTacticalModule() != null) {
                mAI.getTacticalModule().forceTargetReEval();
            }
        }
        fleet.clearAssignments();
        Misc.giveStandardReturnToSourceAssignments(fleet, true);
    }

    private static SectorEntityToken findCourierAnchor(MarketAPI stage1Market) {
        SectorEntityToken stage1Entity = stage1Market.getPrimaryEntity();
        SectorEntityToken anchor = stage1Entity;
        if (stage1Market.getStarSystem() != null) {
            for (SectorEntityToken jp : stage1Market.getStarSystem().getJumpPoints()) {
                if (jp != null && Misc.getDistance(jp.getLocation(), stage1Entity.getLocation()) > 900f) {
                    anchor = jp;
                    break;
                }
            }
        }
        return anchor;
    }

    private void syncMemoryFlags() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return;
        }
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();
        playerMem.set(QUEST_STAGE_KEY, stage);
        playerMem.set(QUEST_SPONSOR_KEY, sponsor);
        playerMem.set(COURIER_MODE_KEY, getStage1Method());
        if (outcome != null) {
            playerMem.set(QUEST_OUTCOME_KEY, outcome);
        }
    }

    private void spawnRelayCourierFleet() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) {
            return;
        }
        MarketAPI stage1Market = getStage1Market();
        if (stage1Market == null || stage1Market.getPrimaryEntity() == null) {
            advanceToThreeBodiesFromCourier(false, null);
            return;
        }
        SectorEntityToken stage1Entity = stage1Market.getPrimaryEntity();
        LocationAPI loc = stage1Entity.getContainingLocation();
        if (loc == null) {
            advanceToThreeBodiesFromCourier(false, null);
            return;
        }

        int playerFp = sector.getPlayerFleet().getFleetPoints();
        int difficulty = 3;
        if (playerFp >= 130) {
            difficulty = 5;
        } else if (playerFp >= 75) {
            difficulty = 4;
        }
        if (COURIER_MODE_PAID.equals(stage1Method)) {
            difficulty = Math.min(6, difficulty + 1);
        }

        Random random = new Random();
        FleetCreatorMission m = new FleetCreatorMission(random);
        m.beginFleet();
        m.createQualityFleet(difficulty, ORA_People.ORA_FACTION_ID, stage1Entity.getLocationInHyperspace());
        m.triggerSetFleetType(FleetTypes.PATROL_MEDIUM);
        m.triggerMakeNoRepImpact();
        m.triggerSetFleetFlag(COURIER_FLEET_FLAG);
        boolean burned = COURIER_MODE_BURNED.equals(stage1Method);
        if (burned) {
            m.triggerMakeHostile();
            m.triggerFleetAllowLongPursuit();
        } else {
            m.triggerMakeNonHostile();
        }

        CampaignFleetAPI fleet = m.createFleet();
        if (fleet == null) {
            advanceToThreeBodiesFromCourier(false, null);
            return;
        }

        fleet.setName("Unlisted Relay Courier");
        fleet.setNoFactionInName(true);
        MemoryAPI fmem = fleet.getMemoryWithoutUpdate();
        fmem.set(COURIER_MODE_KEY, stage1Method);
        fmem.set(MemFlags.MEMORY_KEY_NO_REP_IMPACT, true);
        fmem.set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true);
        fmem.set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
        Misc.makeImportant(fleet, "ora_harmonic_courier");
        if (burned) {
            fmem.set(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE, true);
            fmem.set(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST, true);
            fmem.set(MemFlags.FLEET_DO_NOT_IGNORE_PLAYER, true);
        } else {
            fmem.set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
        }

        PersonAPI commander = Global.getFactory().createPerson();
        commander.setId(COURIER_COMMANDER_ID);
        commander.setFaction(ORA_People.ORA_FACTION_ID);
        commander.setGender(Gender.MALE);
        commander.setRankId(Ranks.SPACE_LIEUTENANT);
        commander.setPostId(Ranks.POST_FLEET_COMMANDER);
        commander.getName().setFirst("Daren");
        commander.getName().setLast("Sol");
        commander.setVoice(Voices.SPACER);
        commander.setPortraitSprite("graphics/ORA/portraits/ora_male4.png");
        commander.getStats().setLevel(4);
        commander.getStats().setSkillLevel(Skills.HELMSMANSHIP, 1);
        commander.getStats().setSkillLevel(Skills.ELECTRONIC_WARFARE, 1);
        fleet.setCommander(commander);

        boolean hasNamedFlagship = false;
        if (fleet.getFlagship() != null) {
            fleet.getFlagship().setCaptain(commander);
            fleet.getFlagship().setShipName("Quiet Interval");
            hasNamedFlagship = true;
        }

        SectorEntityToken anchor = findCourierAnchor(stage1Market);
        Vector2f baseLoc = anchor.getLocation();
        float angleRad = (float) (random.nextDouble() * Math.PI * 2.0);
        float spawnDist = 380f;
        float sx = baseLoc.x + (float) Math.cos(angleRad) * spawnDist;
        float sy = baseLoc.y + (float) Math.sin(angleRad) * spawnDist;
        loc.addEntity(fleet);
        fleet.setLocation(sx, sy);

        this.courierFleet = fleet;
        fleet.addEventListener(new CourierFleetListener(this, hasNamedFlagship ? COURIER_COMMANDER_ID : null));
        if (burned) {
            fleet.addAssignment(FleetAssignment.INTERCEPT, sector.getPlayerFleet(), 18f,
                    "running silent with the burned telemetry shard");
            fleet.addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, anchor, 120f,
                    "holding near the jump point awaiting extraction");
        } else {
            fleet.addAssignment(FleetAssignment.ORBIT_PASSIVE, anchor, 180f,
                    "holding position at a dead-drop relay buoy");
        }
    }

    private void spawnRogueAssemblyMonitorFleet() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) {
            return;
        }
        MarketAPI stage2Market = getStage2Market();
        if (stage2Market == null || stage2Market.getPrimaryEntity() == null) {
            return;
        }
        SectorEntityToken stage2Entity = stage2Market.getPrimaryEntity();
        LocationAPI loc = stage2Entity.getContainingLocation();
        if (loc == null) {
            return;
        }

        int playerFp = sector.getPlayerFleet().getFleetPoints();
        int difficulty = 4;
        if (playerFp >= 160) {
            difficulty = 7;
        } else if (playerFp >= 110) {
            difficulty = 6;
        } else if (playerFp >= 70) {
            difficulty = 5;
        }

        Random random = new Random();
        FleetCreatorMission m = new FleetCreatorMission(random);
        m.beginFleet();
        m.createQualityFleet(difficulty, ORA_People.ORA_FACTION_ID, stage2Entity.getLocationInHyperspace());
        m.triggerSetFleetType(FleetTypes.TASK_FORCE);
        m.triggerSetWarFleet();
        m.triggerMakeHostile();
        m.triggerMakeNoRepImpact();
        m.triggerFleetAllowLongPursuit();
        m.triggerSetFleetFlag(AMBUSH_FLEET_FLAG);

        CampaignFleetAPI fleet = m.createFleet();
        if (fleet == null) {
            return;
        }

        fleet.setName("Third Assembly Monitor Detachment");
        fleet.setNoFactionInName(true);
        MemoryAPI ambushMem = fleet.getMemoryWithoutUpdate();
        ambushMem.set(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE, true);
        ambushMem.set(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST, true);
        ambushMem.set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true);
        ambushMem.set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
        ambushMem.set(MemFlags.FLEET_DO_NOT_IGNORE_PLAYER, true);
        Misc.makeImportant(fleet, "ora_harmonic_ambush");

        PersonAPI commander = Global.getFactory().createPerson();
        commander.setId(MONITOR_COMMANDER_ID);
        commander.setFaction(ORA_People.ORA_FACTION_ID);
        commander.setGender(Gender.MALE);
        commander.setRankId(Ranks.SPACE_COMMANDER);
        commander.setPostId(Ranks.POST_FLEET_COMMANDER);
        commander.getName().setFirst("Veren");
        commander.getName().setLast("Kael");
        commander.setVoice(Voices.ARISTO);
        commander.setPortraitSprite("graphics/ORA/portraits/ora_male2.png");
        commander.getStats().setLevel(5);
        commander.getStats().setSkillLevel(Skills.HELMSMANSHIP, 1);
        commander.getStats().setSkillLevel(Skills.FIELD_MODULATION, 1);
        commander.getStats().setSkillLevel(Skills.TARGET_ANALYSIS, 1);
        fleet.setCommander(commander);

        boolean hasNamedFlagship = false;
        if (fleet.getFlagship() != null) {
            fleet.getFlagship().setCaptain(commander);
            fleet.getFlagship().setShipName("Chorus of Toban");
            hasNamedFlagship = true;
        }

        Vector2f baseLoc = stage2Entity.getLocation();
        float angleRad = (float) (random.nextDouble() * Math.PI * 2.0);
        float spawnDist = 520f;
        float sx = baseLoc.x + (float) Math.cos(angleRad) * spawnDist;
        float sy = baseLoc.y + (float) Math.sin(angleRad) * spawnDist;
        loc.addEntity(fleet);
        fleet.setLocation(sx, sy);

        this.ambushFleet = fleet;
        fleet.addEventListener(new AmbushFleetListener(hasNamedFlagship ? MONITOR_COMMANDER_ID : null));
        fleet.addAssignment(FleetAssignment.INTERCEPT, sector.getPlayerFleet(), 25f,
                "intercepting your fleet to recover the Harmonic Archive");
        fleet.addAssignment(FleetAssignment.GO_TO_LOCATION_AND_DESPAWN, stage2Entity, 20f,
                "breaking off pursuit");
    }

    @Override
    protected String getName() {
        if (STAGE_DONE.equals(stage)) {
            return "The Harmonic Echo - Completed";
        }
        if (STAGE_FAILED.equals(stage)) {
            return "The Harmonic Echo - Ended";
        }
        return "The Harmonic Echo";
    }

    @Override
    public String getIcon() {
        String icon = Global.getSettings().getSpriteName("intel", "ora_internal");
        if (icon != null && !icon.isEmpty()) {
            return icon;
        }
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        return ora != null ? ora.getCrest() : super.getIcon();
    }

    @Override
    public FactionAPI getFactionForUIColors() {
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        return ora != null ? ora : super.getFactionForUIColors();
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_MISSIONS);
        tags.add(ORA_People.ORA_FACTION_ID);
        return tags;
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        if (STAGE_LUMEN.equals(stage)) {
            MarketAPI m1 = getStage1Market();
            return m1 != null ? m1.getPrimaryEntity() : null;
        }
        if (STAGE_RELAY.equals(stage)) {
            if (courierFleet != null && courierFleet.isAlive() && !courierFleet.isDespawning()) {
                return courierFleet;
            }
            MarketAPI m1 = getStage1Market();
            return m1 != null ? m1.getPrimaryEntity() : null;
        }
        if (STAGE_THREE_BODIES.equals(stage)) {
            MarketAPI m2 = getStage2Market();
            return m2 != null ? m2.getPrimaryEntity() : null;
        }
        if (STAGE_DELIVER.equals(stage)) {
            ORA_People.ensurePeopleCreated();
            String personId = SPONSOR_VALE.equals(sponsor)
                    ? ORA_People.STEWARD_VALE
                    : ORA_People.DIRECTOR_KESTREL;
            PersonAPI p = ORA_People.getPerson(personId);
            MarketAPI m = p != null ? p.getMarket() : null;
            if (!ORA_People.isValidVipMarket(m, ORA_People.ORA_FACTION_ID)) {
                PersonAPI alt = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL.equals(personId)
                        ? ORA_People.STEWARD_VALE
                        : ORA_People.DIRECTOR_KESTREL);
                m = alt != null ? alt.getMarket() : null;
            }
            if (!ORA_People.isValidVipMarket(m, ORA_People.ORA_FACTION_ID)) {
                PersonAPI marlow = ORA_People.getPerson(ORA_People.MARLOW_TWINS);
                m = marlow != null ? marlow.getMarket() : null;
            }
            return m != null ? m.getPrimaryEntity() : null;
        }
        return null;
    }

    @Override
    public void createIntelInfo(TooltipMakerAPI info, ListInfoMode mode) {
        Color c = getTitleColor(mode);
        info.addTitle(getName(), c);
        Color tc = getBulletColorForMode(mode);
        Color hl = Misc.getHighlightColor();
        MarketAPI m1 = getStage1Market();
        MarketAPI m2 = getStage2Market();
        String m1Name = resolveStage1Name(m1);
        String m1Sys = resolveStage1Sys(m1);
        String m2Name = resolveStage2Name(m2);
        String m2Sys = resolveStage2Sys(m2);

        bullet(info);
        if (STAGE_LUMEN.equals(stage)) {
            info.addPara("Audit sanitized neural-calibrator logs at %s (%s).", 3f, tc, hl, m1Name, m1Sys);
        } else if (STAGE_RELAY.equals(stage)) {
            String verb = COURIER_MODE_BURNED.equals(stage1Method)
                    ? "Intercept and disable the alerted courier %s in %s."
                    : "Hail or intercept the relay courier %s in %s.";
            info.addPara(verb, 3f, tc, hl, "Quiet Interval", m1Sys);
        } else if (STAGE_THREE_BODIES.equals(stage)) {
            info.addPara("Trace the harmonic carrier pulse to %s (%s).", 3f, tc, hl, m2Name, m2Sys);
        } else if (STAGE_DELIVER.equals(stage)) {
            info.addPara("Deliver the unredacted %s to Kestrel, Vale, or Sera Marlow.",
                    3f, tc, hl, "Diana Maal Harmonic Archive");
        } else if (STAGE_DONE.equals(stage) || STAGE_FAILED.equals(stage)) {
            info.addPara(getCompletionSummary(), 3f, tc);
        }
        unindent(info);
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        float opad = 10f;
        Color hl = Misc.getHighlightColor();
        MarketAPI m1 = getStage1Market();
        MarketAPI m2 = getStage2Market();
        String m1Name = resolveStage1Name(m1);
        String m1Sys = resolveStage1Sys(m1);
        String m2Name = resolveStage2Name(m2);
        String m2Sys = resolveStage2Sys(m2);
        String kestrelLoc = ORA_People.getKestrelMarketDisplayName();
        String valeLoc = ORA_People.getValeMarketDisplayName();
        String marlowLoc = ORA_People.getMarlowMarketDisplayName();

        if (SPONSOR_VALE.equals(sponsor)) {
            info.addPara("Third Assembly Archivist %s on %s asked you to quietly verify why Alliance "
                    + "outreach clinics are logging identical harmonic carrier echoes during routine neural-implant "
                    + "firmware resets—echoes matching Master Diana Maal's sealed Haven Fleet bridge telemetry.",
                    opad, hl, "Soren Vale", valeLoc);
        } else {
            info.addPara("Director of Reconstruction %s on %s contracted you to trace "
                    + "unauthorized firmware anomalies reported across Alliance neural outreach clinics, "
                    + "suspecting a rogue Third Assembly splinter of tampering with Haven Fleet stabilization hardware.",
                    opad, hl, "Elaine Kestrel", kestrelLoc);
        }

        if (STAGE_LUMEN.equals(stage)) {
            info.addPara("First lead: dock at %s in the %s system and pull the sanitized telemetry "
                    + "manifests from its restricted medical bays.", opad, hl, m1Name, m1Sys);
        } else if (STAGE_RELAY.equals(stage)) {
            if (COURIER_MODE_BURNED.equals(stage1Method)) {
                info.addPara("The calibration logs on %s point to an unlisted courier—the %s—operating "
                        + "out of the %s system with the final relay decryption shard. Your dirty spoof "
                        + "burned the trail; the courier is alerted and hostile. Intercept and disable it "
                        + "to recover the shard.", opad, hl, m1Name, "Quiet Interval", m1Sys);
            } else if (COURIER_MODE_PAID.equals(stage1Method)) {
                info.addPara("The clerk on %s gave you the routing ping for an unlisted courier—the %s—waiting "
                        + "near a jump point in %s with the relay decryption shard. Word of the leak may already "
                        + "be out: hail it to negotiate, bluff with a Story Point, or seize the shard by force.",
                        opad, hl, m1Name, "Quiet Interval", m1Sys);
            } else {
                info.addPara("Routing logs from %s point to an unlisted courier—the %s—holding position "
                        + "at a dead-drop in the %s system with the final relay decryption shard. Because your "
                        + "audit triggered no alarms, you can hail it peacefully with your clearance cipher, "
                        + "bribe the captain, or take the shard by force.", opad, hl, m1Name, "Quiet Interval", m1Sys);
            }
        } else if (STAGE_THREE_BODIES.equals(stage)) {
            info.addPara("Telemetry extracted from %s confirms that the harmonic pulse is not "
                    + "originating inside Alliance clinics—it is being relayed off pre-Collapse Domain survey "
                    + "beacons buried beneath %s in the %s system.", opad, hl, m1Name, m2Name, m2Sys);
            info.addPara("Travel to %s and recover the source archive.", opad, hl, m2Name);
        } else if (STAGE_DELIVER.equals(stage)) {
            info.addPara("You recovered the unredacted %s from the buried survey vaults of %s. "
                    + "Master Diana Maal's stasis array aboard the original Enlightenment was never fully silent: "
                    + "its low-power damper still sends a calming stabilization cadence through Alliance interface "
                    + "implants—and a radical Third Assembly splinter has been attempting to amplify that cadence "
                    + "into involuntary compliance.", opad, hl, "Haven Fleet Harmonic Archive", m2Name);

            boolean defeatedAmbush = Global.getSector() != null
                    && Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(AMBUSH_DEFEATED_KEY);
            if (defeatedAmbush) {
                info.addPara("You neutralized the rogue Third Assembly Monitor Detachment and recovered its "
                        + "splinter command ciphers—every recipient will pay a %s upon delivery.",
                        opad, Misc.getPositiveHighlightColor(), "substantial hazard bonus");
            } else {
                info.addPara("A rogue Third Assembly Monitor Detachment moved to intercept your fleet in %s. "
                        + "Destroying it yields splinter command ciphers worth a %s upon turn-in.",
                        opad, hl, m2Sys, "bonus reward");
            }

            info.addPara("Decide who receives the unredacted archive:", opad);
            bullet(info);
            info.addPara("%s on %s — Directorate containment, %s, blueprint vault (with combat/standing), and %s.",
                    3f, Misc.getTextColor(), hl,
                    "Director Elaine Kestrel", kestrelLoc, "high Alliance standing", Misc.getDGSCredits(REWARD_CREDITS_KESTREL));
            info.addPara("%s on %s — Internal Third Assembly reform, conserved ORA ordnance, and %s.",
                    3f, Misc.getTextColor(), hl,
                    "Steward Soren Vale", valeLoc, Misc.getDGSCredits(REWARD_CREDITS_VALE));
            info.addPara("%s on %s — Casaba Syndicate leverage auction for %s (heavy Alliance penalty).",
                    3f, Misc.getTextColor(), hl,
                    "Sera Marlow", marlowLoc, Misc.getDGSCredits(REWARD_CREDITS_MARLOW));
            unindent(info);
        } else if (STAGE_DONE.equals(stage) || STAGE_FAILED.equals(stage)) {
            info.addPara(getCompletionSummary(), opad);
            if (STAGE_DONE.equals(stage)
                    && Global.getSector() != null
                    && !Global.getSector().getMemoryWithoutUpdate().getBoolean(ASSEMBLY_BOUNTY_SUCCEEDED_KEY)) {
                org.magiclib.bounty.MagicBountyCoordinator coord = org.magiclib.bounty.MagicBountyCoordinator.getInstance();
                boolean permanentlyClosed = coord != null && coord.getCompletedBounties() != null
                        && coord.getCompletedBounties().contains(ASSEMBLY_BOUNTY_ID);
                if (!permanentlyClosed) {
                    info.addPara("Follow-up lead: speak with %s, %s, or %s to take the priority contract against "
                            + "High Knight %s (Vigil of Diana Maal).",
                            opad, hl, "Director Kestrel", "Steward Vale", "Sera Marlow", "Cassian Vance");
                }
            }
        }
    }

    private String getCompletionSummary() {
        if (STAGE_FAILED.equals(stage)) {
            return "The investigation had to be abandoned after war and upheaval across the sector destroyed "
                    + "the target facilities and contacts tied to the Harmonic Archive.";
        }
        boolean defeatedNow = Global.getSector() != null
                && Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(AMBUSH_DEFEATED_KEY);
        String bonusNote = (ambushDefeatedAtCompletion || defeatedNow)
                ? " Neutralizing High Monitor Veren Kael's Monitor Detachment also secured their splinter command ciphers."
                : "";
        if (OUTCOME_KESTREL.equals(outcome)) {
            return "You turned the unredacted Harmonic Archive over to Director Elaine Kestrel. The Directorate "
                    + "quarantined the splinter's amplification firmware while preserving Master Maal's gentle "
                    + "baseline damper in quiet secrecy. Pre-Collapse Haven Fleet glacial survey schematics "
                    + "released during the handover unlocked the Boreal Frost livery." + bonusNote;
        }
        if (OUTCOME_VALE.equals(outcome)) {
            return "You entrusted the unredacted Harmonic Archive to Steward Soren Vale. "
                    + "The Third Assembly's reformists sealed the amplification routines and preserved Diana Maal's "
                    + "true writings outside Directorate censorship. Pre-Collapse Haven Fleet glacial survey schematics "
                    + "released during the handover unlocked the Boreal Frost livery." + bonusNote;
        }
        if (OUTCOME_MARLOW.equals(outcome)) {
            return "You sold the unredacted Harmonic Archive to the Marlow Twins. The Casaba Syndicate "
                    + "paid handsomely for quiet leverage over the Alliance Council, severely damaging your "
                    + "standing with the Outer Rim Alliance. Pre-Collapse Haven Fleet glacial survey schematics "
                    + "recovered from the deal unlocked the Boreal Frost livery." + bonusNote;
        }
        if (OUTCOME_EXPOSE.equals(outcome)) {
            String s2Name = resolveStage2Name(getStage2Market());
            return "You overloaded the " + s2Name + " Domain amplifier and broadcast Diana Maal's unredacted neural "
                    + "telemetry across public Sector relays, shattering both the splinter project and the "
                    + "Directorate's polite silence." + bonusNote;
        }
        return "Investigation concluded.";
    }

    /**
     * Serializable fleet listener advancing from STAGE_RELAY to STAGE_THREE_BODIES if the player
     * disables or destroys the unlisted relay courier instead of bargaining peacefully.
     */
    public static class CourierFleetListener implements FleetEventListener {
        private final ORA_HarmonicEchoIntel intel;
        private final String flagshipCommanderId;
        private boolean playerInvolvedBattle = false;

        public CourierFleetListener() {
            this(null, null);
        }

        public CourierFleetListener(ORA_HarmonicEchoIntel intel, String flagshipCommanderId) {
            this.intel = intel;
            this.flagshipCommanderId = flagshipCommanderId;
        }

        @Override
        public void reportFleetDespawnedToListener(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
            if (reason != FleetDespawnReason.DESTROYED_BY_BATTLE
                    && reason != FleetDespawnReason.NO_MEMBERS) {
                return;
            }
            if (param instanceof BattleAPI) {
                BattleAPI battle = (BattleAPI) param;
                if (!battle.isPlayerInvolved()) {
                    return;
                }
                if (fleet != null && (battle.isOnPlayerSide(fleet)
                        || (!battle.isInvolved(fleet) && !battle.getNonPlayerSideSnapshot().contains(fleet)))) {
                    return;
                }
                resolve();
                return;
            }
            if (playerInvolvedBattle) {
                resolve();
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI fleet, CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null || !battle.isPlayerInvolved()) {
                return;
            }
            if (fleet != null && (!battle.isInvolved(fleet) || battle.isOnPlayerSide(fleet))) {
                return;
            }
            boolean playerWonBattle = primaryWinner != null && battle.isOnPlayerSide(primaryWinner);
            if (playerWonBattle) {
                playerInvolvedBattle = true;
            }
            boolean flagshipLost = false;
            if (flagshipCommanderId != null && fleet != null) {
                if (fleet.getFlagship() == null
                        || fleet.getFlagship().getCaptain() == null
                        || !flagshipCommanderId.equals(fleet.getFlagship().getCaptain().getId())) {
                    flagshipLost = true;
                }
            }
            if (flagshipLost) {
                playerInvolvedBattle = true;
            }
            boolean fleetEliminated = fleet == null || !fleet.isAlive() || fleet.getFleetPoints() <= 0;
            if (fleetEliminated || (playerWonBattle && flagshipLost)) {
                resolve();
            }
        }

        private void resolve() {
            ORA_HarmonicEchoIntel active = (intel != null) ? intel : ORA_HarmonicEchoIntel.getActive();
            if (active != null && STAGE_RELAY.equals(active.getStage())) {
                active.advanceToThreeBodiesFromCourier(true, null);
            }
        }
    }

    /**
     * Serializable fleet listener marking player victory over the rogue Monitor Detachment.
     */
    public static class AmbushFleetListener implements FleetEventListener {
        private final String flagshipCommanderId;
        private boolean playerInvolvedBattle = false;

        public AmbushFleetListener() {
            this(null);
        }

        public AmbushFleetListener(String flagshipCommanderId) {
            this.flagshipCommanderId = flagshipCommanderId;
        }

        @Override
        public void reportFleetDespawnedToListener(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
            if (reason != FleetDespawnReason.DESTROYED_BY_BATTLE
                    && reason != FleetDespawnReason.NO_MEMBERS) {
                return;
            }
            if (param instanceof BattleAPI) {
                BattleAPI battle = (BattleAPI) param;
                if (!battle.isPlayerInvolved()) {
                    return;
                }
                if (fleet != null && (battle.isOnPlayerSide(fleet)
                        || (!battle.isInvolved(fleet) && !battle.getNonPlayerSideSnapshot().contains(fleet)))) {
                    return;
                }
                markDefeated(fleet);
                return;
            }
            if (playerInvolvedBattle) {
                markDefeated(fleet);
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI fleet, CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null || !battle.isPlayerInvolved()) {
                return;
            }
            if (fleet != null && (!battle.isInvolved(fleet) || battle.isOnPlayerSide(fleet))) {
                return;
            }
            boolean playerWonBattle = primaryWinner != null && battle.isOnPlayerSide(primaryWinner);
            if (playerWonBattle) {
                playerInvolvedBattle = true;
            }
            boolean flagshipLost = false;
            if (flagshipCommanderId != null && fleet != null) {
                if (fleet.getFlagship() == null
                        || fleet.getFlagship().getCaptain() == null
                        || !flagshipCommanderId.equals(fleet.getFlagship().getCaptain().getId())) {
                    flagshipLost = true;
                }
            }
            if (flagshipLost) {
                playerInvolvedBattle = true;
            }
            boolean fleetEliminated = fleet == null || !fleet.isAlive() || fleet.getFleetPoints() <= 0;
            if (fleetEliminated || (playerWonBattle && flagshipLost)) {
                markDefeated(fleet);
            }
        }

        private void markDefeated(CampaignFleetAPI fleet) {
            disengageAmbushFleet(fleet);
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            MemoryAPI mem = sector.getPlayerMemoryWithoutUpdate();
            if (mem.getBoolean(AMBUSH_DEFEATED_KEY)) {
                return;
            }
            mem.set(AMBUSH_DEFEATED_KEY, true);

            String currentOutcome = mem.getString(QUEST_OUTCOME_KEY);
            String currentStage = mem.getString(QUEST_STAGE_KEY);
            CargoAPI cargo = (sector.getPlayerFleet() != null) ? sector.getPlayerFleet().getCargo() : null;

            if (OUTCOME_EXPOSE.equals(currentOutcome)) {
                if (cargo != null) {
                    cargo.getCredits().add(BONUS_AMBUSH_EXPOSE);
                }
                Misc.adjustRep(0.03f, RepLevel.COOPERATIVE, Factions.INDEPENDENT,
                        0f, RepLevel.NEUTRAL, null, null);
                postSalvageMessage(sector,
                        "High Monitor Veren Kael's detachment neutralized — salvaged command ciphers netted "
                                + Misc.getDGSCredits(BONUS_AMBUSH_EXPOSE) + ".");
                return;
            }

            if (STAGE_DONE.equals(currentStage) && currentOutcome != null) {
                if (OUTCOME_KESTREL.equals(currentOutcome)) {
                    if (cargo != null) {
                        cargo.getCredits().add(BONUS_AMBUSH_KESTREL);
                        if (!mem.getBoolean(KESTREL_BP_GRANTED_KEY)) {
                            cargo.addSpecial(new SpecialItemData("ora_weapon_package", null), 1);
                            mem.set(KESTREL_BP_GRANTED_KEY, true);
                        }
                    }
                    Misc.adjustRep(0.06f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                            0f, RepLevel.NEUTRAL, null, null);
                    postSalvageMessage(sector,
                            "High Monitor Veren Kael's detachment neutralized — Director Kestrel wired "
                                    + Misc.getDGSCredits(BONUS_AMBUSH_KESTREL) + " for the recovered ciphers.");
                    return;
                }
                if (OUTCOME_VALE.equals(currentOutcome)) {
                    if (cargo != null) {
                        cargo.getCredits().add(BONUS_AMBUSH_VALE);
                        cargo.addWeapons("ora_invocation", 2);
                        cargo.addWeapons("ora_animus", 1);
                    }
                    postSalvageMessage(sector,
                            "High Monitor Veren Kael's detachment neutralized — Steward Vale released "
                                    + Misc.getDGSCredits(BONUS_AMBUSH_VALE) + " and conserved Assembly arms.");
                    return;
                }
                if (OUTCOME_MARLOW.equals(currentOutcome)) {
                    if (cargo != null) {
                        cargo.getCredits().add(BONUS_AMBUSH_MARLOW);
                    }
                    postSalvageMessage(sector,
                            "High Monitor Veren Kael's detachment neutralized — Casaba brokers wired "
                                    + Misc.getDGSCredits(BONUS_AMBUSH_MARLOW) + " for the captured ciphers.");
                    return;
                }
            }

            postSalvageMessage(sector,
                    "High Monitor Veren Kael's detachment neutralized — splinter command ciphers recovered for a turn-in bonus.");
        }

        private static void postSalvageMessage(SectorAPI sector, String text) {
            if (sector.getCampaignUI() != null) {
                MessageIntel msg = new MessageIntel(text, Misc.getTextColor());
                FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                if (ora != null) {
                    msg.setIcon(ora.getCrest());
                }
                msg.setSound(Sounds.REP_GAIN);
                sector.getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
            }
        }
    }
}
