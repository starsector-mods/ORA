package data.scripts.campaign.missions;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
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

    public static final String STAGE_LUMEN = "LUMEN";
    public static final String STAGE_THREE_BODIES = "THREE_BODIES";
    public static final String STAGE_DELIVER = "DELIVER";
    public static final String STAGE_DONE = "DONE";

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
    private static final String ASSEMBLY_BOUNTY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";

    private String stage = STAGE_LUMEN;
    private String sponsor = SPONSOR_KESTREL;
    private String outcome = null;
    private boolean ambushDefeatedAtCompletion = false;

    private String stage1MarketId;
    private String stage2MarketId;

    public ORA_HarmonicEchoIntel(String sponsor) {
        this.sponsor = sponsor != null ? sponsor : SPONSOR_KESTREL;
        this.stage = STAGE_LUMEN;
        SectorAPI sector = Global.getSector();
        MarketAPI m1 = ORA_People.resolveStage1Market(sector);
        this.stage1MarketId = m1 != null ? m1.getId() : ORA_People.MARKET_LUMEN;
        MarketAPI m2 = ORA_People.resolveStage2Market(sector, this.stage1MarketId);
        this.stage2MarketId = m2 != null ? m2.getId() : ORA_People.MARKET_THREE_BODIES;
        syncMemoryFlags();
        setImportant(true);
    }

    public static ORA_HarmonicEchoIntel getActive() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getIntelManager() == null) {
            return null;
        }
        return (ORA_HarmonicEchoIntel) sector.getIntelManager().getFirstIntel(ORA_HarmonicEchoIntel.class);
    }

    public static boolean canStartQuest() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return false;
        }
        String current = sector.getPlayerMemoryWithoutUpdate().getString(QUEST_STAGE_KEY);
        if (current != null && !current.isEmpty()) {
            return false;
        }
        if (getActive() != null) {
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
        mem.set("$ora_quest_stage1_name", m1 != null ? m1.getName() : "Lum'en Factory");
        mem.set("$ora_quest_stage1_sys", m1 != null ? ORA_People.getSystemName(m1) : "Valis");
        mem.set("$ora_quest_stage2_name", m2 != null ? m2.getName() : "3 Bodies");
        mem.set("$ora_quest_stage2_sys", m2 != null ? ORA_People.getSystemName(m2) : "Godunov");
    }

    public static ORA_HarmonicEchoIntel startQuest(String sponsor, TextPanelAPI text) {
        if (!canStartQuest()) {
            return getActive();
        }
        ORA_HarmonicEchoIntel intel = new ORA_HarmonicEchoIntel(sponsor);
        Global.getSector().getIntelManager().addIntel(intel, false, text);
        syncTargetTokens();
        return intel;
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
        if (m == null) {
            m = ORA_People.resolveStage1Market(sector);
            if (m != null) {
                stage1MarketId = m.getId();
            }
        }
        return m;
    }

    public MarketAPI getStage2Market() {
        SectorAPI sector = Global.getSector();
        MarketAPI m = ORA_People.getLiveMarket(sector, getStage2MarketId());
        if (m == null) {
            m = ORA_People.resolveStage2Market(sector, getStage1MarketId());
            if (m != null) {
                stage2MarketId = m.getId();
            }
        }
        return m;
    }

    public void advanceToThreeBodies(TextPanelAPI text) {
        if (!STAGE_LUMEN.equals(stage)) {
            return;
        }
        stage = STAGE_THREE_BODIES;
        syncMemoryFlags();
        syncTargetTokens();
        sendUpdateIfPlayerHasIntel(STAGE_THREE_BODIES, text);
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
        // BorealFrost unlocks upon defeating High Monitor Veren Kael's ambush detachment, not merely ending the quest.
        spawnRogueAssemblyMonitorFleet();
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

        sendUpdateIfPlayerHasIntel(STAGE_DONE, text);
        endAfterDelay();
    }

    private void syncMemoryFlags() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return;
        }
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();
        playerMem.set(QUEST_STAGE_KEY, stage);
        playerMem.set(QUEST_SPONSOR_KEY, sponsor);
        if (outcome != null) {
            playerMem.set(QUEST_OUTCOME_KEY, outcome);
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
        StarSystemAPI system = stage2Market.getStarSystem();
        if (system == null) {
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
        m.createQualityFleet(difficulty, ORA_People.ORA_FACTION_ID, system.getLocation());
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
        fleet.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE, true);
        fleet.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_EVERYONE_JOINS_BATTLE_AGAINST, true);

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
        system.addEntity(fleet);
        fleet.setLocation(sx, sy);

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
        if (STAGE_THREE_BODIES.equals(stage)) {
            MarketAPI m2 = getStage2Market();
            return m2 != null ? m2.getPrimaryEntity() : null;
        }
        if (STAGE_DELIVER.equals(stage)) {
            String personId = SPONSOR_VALE.equals(sponsor)
                    ? ORA_People.STEWARD_VALE
                    : ORA_People.DIRECTOR_KESTREL;
            PersonAPI p = ORA_People.getPerson(personId);
            MarketAPI m = p != null ? p.getMarket() : null;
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
        String m1Name = m1 != null ? m1.getName() : "Lum'en Factory";
        String m1Sys = m1 != null ? ORA_People.getSystemName(m1) : "Valis";
        String m2Name = m2 != null ? m2.getName() : "3 Bodies";
        String m2Sys = m2 != null ? ORA_People.getSystemName(m2) : "Godunov";

        bullet(info);
        if (STAGE_LUMEN.equals(stage)) {
            info.addPara("Audit sanitized neural-calibrator logs at %s (%s).", 3f, tc, hl, m1Name, m1Sys);
        } else if (STAGE_THREE_BODIES.equals(stage)) {
            info.addPara("Trace the harmonic carrier pulse to %s (%s).", 3f, tc, hl, m2Name, m2Sys);
        } else if (STAGE_DELIVER.equals(stage)) {
            info.addPara("Deliver the unredacted %s to Kestrel, Vale, or Sera Marlow.",
                    3f, tc, hl, "Diana Maal Harmonic Archive");
        } else if (STAGE_DONE.equals(stage)) {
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
        String m1Name = m1 != null ? m1.getName() : "Lum'en Factory";
        String m1Sys = m1 != null ? ORA_People.getSystemName(m1) : "Valis";
        String m2Name = m2 != null ? m2.getName() : "3 Bodies";
        String m2Sys = m2 != null ? ORA_People.getSystemName(m2) : "Godunov";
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
        } else if (STAGE_DONE.equals(stage)) {
            info.addPara(getCompletionSummary(), opad);
        }
    }

    private String getCompletionSummary() {
        boolean defeatedNow = Global.getSector() != null
                && Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(AMBUSH_DEFEATED_KEY);
        String bonusNote = (ambushDefeatedAtCompletion || defeatedNow)
                ? " Neutralizing High Monitor Veren Kael's Monitor Detachment secured their splinter command ciphers and unlocked the Boreal Frost livery."
                : "";
        if (OUTCOME_KESTREL.equals(outcome)) {
            return "You turned the unredacted Harmonic Archive over to Director Elaine Kestrel. The Directorate "
                    + "quarantined the splinter's amplification firmware while preserving Master Maal's gentle "
                    + "baseline damper in quiet secrecy." + bonusNote;
        }
        if (OUTCOME_VALE.equals(outcome)) {
            return "You entrusted the unredacted Harmonic Archive to Steward Soren Vale. "
                    + "The Third Assembly's reformists sealed the amplification routines and preserved Diana Maal's "
                    + "true writings outside Directorate censorship." + bonusNote;
        }
        if (OUTCOME_MARLOW.equals(outcome)) {
            return "You sold the unredacted Harmonic Archive to the Marlow Twins. The Casaba Syndicate "
                    + "paid handsomely for quiet leverage over the Alliance Council, severely damaging your "
                    + "standing with the Outer Rim Alliance." + bonusNote;
        }
        if (OUTCOME_EXPOSE.equals(outcome)) {
            return "You overloaded the 3 Bodies Domain amplifier and broadcast Diana Maal's unredacted neural "
                    + "telemetry across public Sector relays, shattering both the splinter project and the "
                    + "Directorate's polite silence." + bonusNote;
        }
        return "Investigation concluded.";
    }

    /**
     * Serializable fleet listener marking player victory over the rogue Monitor Detachment.
     */
    public static class AmbushFleetListener implements FleetEventListener {
        private final String flagshipCommanderId;

        public AmbushFleetListener() {
            this(null);
        }

        public AmbushFleetListener(String flagshipCommanderId) {
            this.flagshipCommanderId = flagshipCommanderId;
        }

        @Override
        public void reportFleetDespawnedToListener(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
            if (reason == FleetDespawnReason.DESTROYED_BY_BATTLE
                    || reason == FleetDespawnReason.NO_MEMBERS) {
                markDefeated();
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI fleet, CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null || !battle.isPlayerInvolved()) {
                return;
            }
            if (fleet != null && battle.isOnPlayerSide(fleet)) {
                return;
            }
            boolean flagshipLost = false;
            if (flagshipCommanderId != null && fleet != null) {
                if (fleet.getFlagship() == null
                        || fleet.getFlagship().getCaptain() == null
                        || !flagshipCommanderId.equals(fleet.getFlagship().getCaptain().getId())) {
                    flagshipLost = true;
                }
            }
            boolean playerWonBattle = primaryWinner != null && battle.isOnPlayerSide(primaryWinner);
            boolean fleetEliminated = fleet == null || !fleet.isAlive() || fleet.getFleetPoints() <= 0;
            if (fleetEliminated || playerWonBattle || flagshipLost) {
                markDefeated();
            }
        }

        private void markDefeated() {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            MemoryAPI mem = sector.getPlayerMemoryWithoutUpdate();
            if (mem.getBoolean(AMBUSH_DEFEATED_KEY)) {
                return;
            }
            mem.set(AMBUSH_DEFEATED_KEY, true);
            boolean unlockedBoreal = ORA_PaintjobUtil.unlockOraPaintjobFamily(ORA_PaintjobUtil.FAMILY_BOREAL_FROST);

            String currentOutcome = mem.getString(QUEST_OUTCOME_KEY);
            if (OUTCOME_EXPOSE.equals(currentOutcome)) {
                if (sector.getPlayerFleet() != null && sector.getPlayerFleet().getCargo() != null) {
                    sector.getPlayerFleet().getCargo().getCredits().add(BONUS_AMBUSH_EXPOSE);
                }
                Misc.adjustRep(0.03f, RepLevel.COOPERATIVE, Factions.INDEPENDENT,
                        0f, RepLevel.NEUTRAL, null, null);
                if (sector.getCampaignUI() != null) {
                    MessageIntel msg = new MessageIntel(
                            "High Monitor Veren Kael's detachment neutralized — salvaged command ciphers netted "
                                    + Misc.getDGSCredits(BONUS_AMBUSH_EXPOSE) + ".",
                            Misc.getTextColor());
                    if (unlockedBoreal) {
                        msg.addLine("  Unlocked O.R.A. fleet livery: Boreal Frost (recovered glacial survey coatings).",
                                Misc.getPositiveHighlightColor());
                    }
                    FactionAPI ora = sector.getFaction(ORA_People.ORA_FACTION_ID);
                    if (ora != null) {
                        msg.setIcon(ora.getCrest());
                    }
                    msg.setSound(Sounds.REP_GAIN);
                    sector.getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
                }
                return;
            }

            if (sector.getCampaignUI() != null) {
                MessageIntel msg = new MessageIntel(
                        "High Monitor Veren Kael's detachment neutralized — splinter command ciphers recovered for a turn-in bonus.",
                        Misc.getTextColor());
                if (unlockedBoreal) {
                    msg.addLine("  Unlocked O.R.A. fleet livery: Boreal Frost (recovered glacial survey coatings).",
                            Misc.getPositiveHighlightColor());
                }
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
