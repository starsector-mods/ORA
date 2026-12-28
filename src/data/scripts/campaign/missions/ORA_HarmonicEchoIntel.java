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
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import java.awt.Color;
import java.util.Random;
import java.util.Set;
import org.lwjgl.util.vector.Vector2f;

/**
 * 3-stage ORA lore investigation quest ("The Harmonic Echo"):
 * Pays off existing ORA lore hooks linking the Reconstruction neural clinics,
 * Lum'en Factory's sanitized telemetry, 3 Bodies' Domain survey ruins,
 * Master Diana Maal's stasis array, and the Third Assembly of Toban.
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

    public static final int REWARD_CREDITS_KESTREL = 140000;
    public static final int REWARD_CREDITS_VALE = 95000;
    public static final int REWARD_CREDITS_MARLOW = 220000;

    private String stage = STAGE_LUMEN;
    private String sponsor = SPONSOR_KESTREL;
    private String outcome = null;

    public ORA_HarmonicEchoIntel(String sponsor) {
        this.sponsor = sponsor != null ? sponsor : SPONSOR_KESTREL;
        this.stage = STAGE_LUMEN;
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
        // Guard for Nexerelin random-sector games where ORA's Corvus systems do not exist
        return ORA_People.getLiveMarket(sector, ORA_People.MARKET_LUMEN) != null
                && ORA_People.getLiveMarket(sector, ORA_People.MARKET_THREE_BODIES) != null;
    }

    public static ORA_HarmonicEchoIntel startQuest(String sponsor, TextPanelAPI text) {
        if (!canStartQuest()) {
            return getActive();
        }
        ORA_HarmonicEchoIntel intel = new ORA_HarmonicEchoIntel(sponsor);
        Global.getSector().getIntelManager().addIntel(intel, false, text);
        return intel;
    }

    public String getStage() {
        return stage;
    }

    public String getSponsor() {
        return sponsor;
    }

    public void advanceToThreeBodies(TextPanelAPI text) {
        if (!STAGE_LUMEN.equals(stage)) {
            return;
        }
        stage = STAGE_THREE_BODIES;
        syncMemoryFlags();
        sendUpdateIfPlayerHasIntel(STAGE_THREE_BODIES, text);
    }

    public void advanceToDeliverAndSpawnAmbush(TextPanelAPI text) {
        if (!STAGE_THREE_BODIES.equals(stage)) {
            return;
        }
        stage = STAGE_DELIVER;
        syncMemoryFlags();
        spawnRogueAssemblyMonitorFleet();
        sendUpdateIfPlayerHasIntel(STAGE_DELIVER, text);
    }

    public void completeQuest(String chosenOutcome, TextPanelAPI text) {
        if (!STAGE_DELIVER.equals(stage)) {
            return;
        }
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI playerFleet = sector != null ? sector.getPlayerFleet() : null;
        CargoAPI cargo = playerFleet != null ? playerFleet.getCargo() : null;

        this.outcome = chosenOutcome;
        this.stage = STAGE_DONE;
        syncMemoryFlags();

        if (OUTCOME_KESTREL.equals(chosenOutcome)) {
            if (cargo != null) {
                cargo.getCredits().add(REWARD_CREDITS_KESTREL);
                AddRemoveCommodity.addCreditsGainText(REWARD_CREDITS_KESTREL, text);
                cargo.addSpecial(new SpecialItemData("ora_weapon_package", null), 1);
                cargo.addWeapons("ora_invocation", 2);
                AddRemoveCommodity.addWeaponGainText("ora_invocation", 2, text);
                if (text != null) {
                    text.addPara("Received %s.", Misc.getHighlightColor(), "O.R.A. Weapons Blueprint Package");
                }
            }
            PersonAPI kestrel = ORA_People.getPerson(ORA_People.DIRECTOR_KESTREL);
            Misc.adjustRep(0.15f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                    0.20f, RepLevel.COOPERATIVE, kestrel, text);
            ORA_People.ensureContactUnlocked(ORA_People.DIRECTOR_KESTREL,
                    ORA_People.getLiveMarket(sector, ORA_People.MARKET_POINCARE), text);
        } else if (OUTCOME_VALE.equals(chosenOutcome)) {
            if (cargo != null) {
                cargo.getCredits().add(REWARD_CREDITS_VALE);
                AddRemoveCommodity.addCreditsGainText(REWARD_CREDITS_VALE, text);
                cargo.addWeapons("ora_invocation", 2);
                AddRemoveCommodity.addWeaponGainText("ora_invocation", 2, text);
                cargo.addWeapons("ora_incantation", 2);
                AddRemoveCommodity.addWeaponGainText("ora_incantation", 2, text);
                cargo.addWeapons("ora_sempiternal", 2);
                AddRemoveCommodity.addWeaponGainText("ora_sempiternal", 2, text);
            }
            PersonAPI vale = ORA_People.getPerson(ORA_People.STEWARD_VALE);
            Misc.adjustRep(0.10f, RepLevel.COOPERATIVE, ORA_People.ORA_FACTION_ID,
                    0.25f, RepLevel.COOPERATIVE, vale, text);
            ORA_People.ensureContactUnlocked(ORA_People.STEWARD_VALE,
                    ORA_People.getLiveMarket(sector, ORA_People.MARKET_MARBLE), text);
        } else if (OUTCOME_MARLOW.equals(chosenOutcome)) {
            if (cargo != null) {
                cargo.getCredits().add(REWARD_CREDITS_MARLOW);
                AddRemoveCommodity.addCreditsGainText(REWARD_CREDITS_MARLOW, text);
            }
            PersonAPI marlow = ORA_People.getPerson(ORA_People.MARLOW_TWINS);
            Misc.adjustRep(0.05f, RepLevel.COOPERATIVE, Factions.INDEPENDENT,
                    0.20f, RepLevel.COOPERATIVE, marlow, text);
            Misc.adjustRep(-0.08f, RepLevel.VENGEFUL, ORA_People.ORA_FACTION_ID,
                    0f, RepLevel.NEUTRAL, null, text);
            ORA_People.ensureContactUnlocked(ORA_People.MARLOW_TWINS,
                    ORA_People.getLiveMarket(sector, ORA_People.MARKET_SATIATE), text);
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
        MarketAPI threeBodiesMarket = ORA_People.getLiveMarket(sector, ORA_People.MARKET_THREE_BODIES);
        if (threeBodiesMarket == null || threeBodiesMarket.getPrimaryEntity() == null) {
            return;
        }
        SectorEntityToken threeBodies = threeBodiesMarket.getPrimaryEntity();
        StarSystemAPI system = threeBodiesMarket.getStarSystem();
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

        Vector2f baseLoc = threeBodies.getLocation();
        float angleRad = (float) (random.nextDouble() * Math.PI * 2.0);
        float spawnDist = 520f;
        float sx = baseLoc.x + (float) Math.cos(angleRad) * spawnDist;
        float sy = baseLoc.y + (float) Math.sin(angleRad) * spawnDist;
        system.addEntity(fleet);
        fleet.setLocation(sx, sy);

        fleet.addEventListener(new AmbushFleetListener());
        fleet.addAssignment(FleetAssignment.INTERCEPT, sector.getPlayerFleet(), 25f,
                "intercepting your fleet to recover the Harmonic Archive");
        fleet.addAssignment(FleetAssignment.GO_TO_LOCATION_AND_DESPAWN, threeBodies, 20f,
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
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return null;
        }
        if (STAGE_LUMEN.equals(stage)) {
            MarketAPI lumen = ORA_People.getLiveMarket(sector, ORA_People.MARKET_LUMEN);
            return lumen != null ? lumen.getPrimaryEntity() : null;
        }
        if (STAGE_THREE_BODIES.equals(stage)) {
            MarketAPI threeBodies = ORA_People.getLiveMarket(sector, ORA_People.MARKET_THREE_BODIES);
            return threeBodies != null ? threeBodies.getPrimaryEntity() : null;
        }
        if (STAGE_DELIVER.equals(stage)) {
            String targetMarketId = SPONSOR_VALE.equals(sponsor)
                    ? ORA_People.MARKET_MARBLE
                    : ORA_People.MARKET_POINCARE;
            MarketAPI m = ORA_People.getLiveMarket(sector, targetMarketId);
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
        bullet(info);
        if (STAGE_LUMEN.equals(stage)) {
            info.addPara("Audit sanitized neural-calibrator logs at %s (Valis).", 3f, tc, hl, "Lum'en Factory");
        } else if (STAGE_THREE_BODIES.equals(stage)) {
            info.addPara("Trace the harmonic carrier pulse to %s (Godunov).", 3f, tc, hl, "3 Bodies");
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

        if (SPONSOR_VALE.equals(sponsor)) {
            info.addPara("Third Assembly Archivist %s on Marble asked you to quietly verify why Alliance "
                    + "outreach clinics are logging identical harmonic carrier echoes during routine neural-implant "
                    + "firmware resets—echoes matching Master Diana Maal's sealed Haven Fleet bridge telemetry.",
                    opad, hl, "Soren Vale");
        } else {
            info.addPara("Director of Reconstruction %s on Poincaré/Devaney contracted you to trace "
                    + "unauthorized firmware anomalies reported across Alliance neural outreach clinics, "
                    + "suspecting a rogue Third Assembly splinter of tampering with Haven Fleet stabilization hardware.",
                    opad, hl, "Elaine Kestrel");
        }

        if (STAGE_LUMEN.equals(stage)) {
            info.addPara("First lead: dock at %s in the Valis system and pull the sanitized telemetry "
                    + "manifests from its restricted medical bays.", opad, hl, "Lum'en Factory");
        } else if (STAGE_THREE_BODIES.equals(stage)) {
            info.addPara("Telemetry extracted from Lum'en Factory confirms that the harmonic pulse is not "
                    + "originating inside Alliance clinics—it is being relayed off pre-Collapse Domain survey "
                    + "beacons buried beneath %s in the Godunov system.", opad, hl, "3 Bodies");
            info.addPara("Travel to %s and recover the source archive.", opad, hl, "3 Bodies");
        } else if (STAGE_DELIVER.equals(stage)) {
            info.addPara("You recovered the unredacted %s from the frozen survey vaults of 3 Bodies. "
                    + "Master Diana Maal's stasis array aboard the original Enlightenment was never fully silent: "
                    + "its low-power damper still sends a calming stabilization cadence through Alliance interface "
                    + "implants—and a radical Third Assembly splinter has been attempting to amplify that cadence "
                    + "into involuntary compliance.", opad, hl, "Haven Fleet Harmonic Archive");
            info.addPara("A rogue Third Assembly Monitor Detachment moved to silence your fleet in Godunov. "
                    + "Decide who receives the unredacted archive:", opad);
            bullet(info);
            info.addPara("%s on Poincaré / Devaney Trade Hub — Directorate containment, high Alliance standing, "
                    + "blueprint package, and %s.", 3f, Misc.getTextColor(), hl,
                    "Director Elaine Kestrel", Misc.getDGSCredits(REWARD_CREDITS_KESTREL));
            info.addPara("%s on Marble / Spore-ship — Internal Third Assembly reform, rare ORA ordnance, "
                    + "and %s.", 3f, Misc.getTextColor(), hl,
                    "Steward Soren Vale", Misc.getDGSCredits(REWARD_CREDITS_VALE));
            info.addPara("%s on Satiate / Famine Orbital — Casaba Syndicate leverage auction for %s "
                    + "(risks Alliance standing).", 3f, Misc.getTextColor(), hl,
                    "Sera Marlow", Misc.getDGSCredits(REWARD_CREDITS_MARLOW));
            unindent(info);
        } else if (STAGE_DONE.equals(stage)) {
            info.addPara(getCompletionSummary(), opad);
        }
    }

    private String getCompletionSummary() {
        if (OUTCOME_KESTREL.equals(outcome)) {
            return "You turned the unredacted Harmonic Archive over to Director Elaine Kestrel. The Directorate "
                    + "quarantined the splinter's amplification firmware while preserving Master Maal's gentle "
                    + "baseline damper in quiet secrecy.";
        }
        if (OUTCOME_VALE.equals(outcome)) {
            return "You entrusted the unredacted Harmonic Archive to Steward Soren Vale aboard the Spore-ship. "
                    + "The Third Assembly's reformists sealed the amplification routines and preserved Diana Maal's "
                    + "true writings outside Directorate censorship.";
        }
        if (OUTCOME_MARLOW.equals(outcome)) {
            return "You sold the unredacted Harmonic Archive to the Marlow Twins on Satiate. The Casaba Syndicate "
                    + "paid handsomely for quiet leverage over the Alliance Council, though Directorate auditors "
                    + "traced the leak back to your transponder.";
        }
        return "Investigation concluded.";
    }

    /**
     * Serializable fleet listener marking player victory over the rogue Monitor Detachment.
     */
    public static class AmbushFleetListener implements FleetEventListener {
        @Override
        public void reportFleetDespawnedToListener(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
            if (reason == FleetDespawnReason.DESTROYED_BY_BATTLE) {
                markDefeated();
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI fleet, CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null || !battle.isPlayerInvolved()) {
                return;
            }
            if (fleet == null || !fleet.isAlive() || fleet.getFleetPoints() <= 0) {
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
            if (sector.getCampaignUI() != null) {
                MessageIntel msg = new MessageIntel(
                        "Rogue Third Assembly Monitor Detachment neutralized — your path to deliver the Harmonic Archive is clear.",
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
