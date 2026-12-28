package data.scripts;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.PluginPick;
import com.fs.starfarer.api.campaign.CampaignPlugin;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.BarEventManager;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import com.fs.starfarer.api.util.Misc;
import data.scripts.ai.ORA_callingAI;
import data.scripts.ai.ORA_echoesAI;
import data.scripts.ai.ORA_invocationAI;
import data.scripts.ai.ORA_missileAutofireAI;
import data.scripts.ai.ORA_missileDiscipline;
import data.scripts.ai.ORA_prayerAI;
import data.scripts.campaign.ORA_People;
import data.scripts.campaign.bar.ORA_ArchivistBarEvent;
import data.scripts.campaign.bar.ORA_ClinicBarEvent;
import data.scripts.campaign.crisis.ORA_CrisisSetupListener;
import data.scripts.util.ORA_PaintjobUtil;
import data.scripts.world.ORA_gen;
import java.util.Set;
import org.magiclib.paintjobs.MagicPaintjobManager;
import org.magiclib.paintjobs.MagicPaintjobSpec;

public class ORA_modPlugin extends BaseModPlugin {

    public static final String ECHOES_ID = "ora_echoesS";
    public static final String INVOCATION_ID = "ora_invocationS";
    public static final String CALLING_ID = "ora_callingS";
    public static final String PRAYER_ID = "ora_prayerS";

    private static final String ORA_FACTION_ID = "ORA";
    private static final String PAINTJOB_FAMILY_IMPERIAL = "Imperial";
    private static final String PAINTJOB_FAMILY_CRIMSON_OBSIDIAN = "CrimsonObsidian";
    private static final String ASSEMBLY_BOUNTY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";

    @Override
    public PluginPick<MissileAIPlugin> pickMissileAI(MissileAPI missile, ShipAPI launchingShip) {
        switch (missile.getProjectileSpecId()) {
            case ECHOES_ID:
                return new PluginPick<MissileAIPlugin>(new ORA_echoesAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case INVOCATION_ID:
                return new PluginPick<MissileAIPlugin>(new ORA_invocationAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case CALLING_ID:
                return new PluginPick<MissileAIPlugin>(new ORA_callingAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            case PRAYER_ID:
                return new PluginPick<MissileAIPlugin>(new ORA_prayerAI(missile, launchingShip), CampaignPlugin.PickPriority.MOD_SPECIFIC);
            default:
        }
        return null;
    }

    @Override
    public PluginPick<AutofireAIPlugin> pickWeaponAutofireAI(WeaponAPI weapon) {
        if (weapon == null || weapon.getShip() == null || weapon.getShip().isFighter()) {
            return null;
        }
        ShipAPI ship = weapon.getShip();
        if (ship.getHullSpec() == null || ship.getHullSpec().getHullId() == null
                || !ship.getHullSpec().getHullId().startsWith("ora_")) {
            return null;
        }
        if (ORA_missileDiscipline.isExemptLauncher(weapon)) {
            return null;
        }
        return new PluginPick<AutofireAIPlugin>(
                new ORA_missileAutofireAI(weapon),
                CampaignPlugin.PickPriority.MOD_SPECIFIC
        );
    }

    @Override
    public void onApplicationLoad() throws Exception {
        if (Global.getSettings().getModManager().isModEnabled("shaderLib")) {
            ORA_ShaderIntegration.init();
        }
    }

    @Override
    public void onGameLoad(boolean newGame) {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return;
        }

        if (!newGame && sector.getPlayerFleet() != null) {
            ORA_PaintjobUtil.cleanupDeletedPaintjobsInFleet(sector.getPlayerFleet());
        }

        // Register ORA atmospheric bar event creators (guarded against duplicate registration)
        BarEventManager barManager = BarEventManager.getInstance();
        if (barManager != null) {
            if (!barManager.hasEventCreator(ORA_ClinicBarEvent.Creator.class)) {
                barManager.addEventCreator(new ORA_ClinicBarEvent.Creator());
            }
            if (!barManager.hasEventCreator(ORA_ArchivistBarEvent.Creator.class)) {
                barManager.addEventCreator(new ORA_ArchivistBarEvent.Creator());
            }
        }

        // Idempotently register named ORA VIP contacts and backfill custom lore market conditions
        ORA_People.ensurePeopleCreated();
        ORA_People.ensureMarketConditionsAttached();

        // Register transient Colony Crisis setup listener and attach to existing intel if already active
        if (sector.getListenerManager() != null
                && !sector.getListenerManager().hasListenerOfClass(ORA_CrisisSetupListener.class)) {
            sector.getListenerManager().addListener(new ORA_CrisisSetupListener(), true);
        }
        ORA_CrisisSetupListener.attachToExistingIntelIfNeeded();

        // Immediate check + transient daily script for progression paintjobs & bounty-to-contact handshakes
        boolean allPaintjobsUnlocked = checkAndUnlockProgressionPaintjobs();
        boolean bountyHandshakeDone = ORA_People.checkBountyContactHandshakes();
        if ((!allPaintjobsUnlocked || !bountyHandshakeDone)
                && !sector.hasTransientScript(ORA_PaintjobUnlockScript.class)) {
            sector.addTransientScript(new ORA_PaintjobUnlockScript());
        }
    }

    @Override
    public void onNewGame() {
        boolean haveNexerelin = Global.getSettings().getModManager().isModEnabled("nexerelin");
        if (!haveNexerelin || ORA_NexIntegration.isCorvusMode()) {
            new ORA_gen().generate(Global.getSector());
        }
        SharedData.getData().getPersonBountyEventData().addParticipatingFaction("ORA");
    }

    @Override
    public void onNewGameAfterEconomyLoad() {
        boolean hasIndEvo = Global.getSettings().getModManager().isModEnabled("IndEvo");

        // special admins
        MarketAPI market = Global.getSector().getEconomy().getMarket("joy_satiate");
        if (market != null && market.getAdmin() != null) {
            PersonAPI person = market.getAdmin();
            if (hasIndEvo) {
                person.getStats().setSkillLevel("indevo_fleet_logistics", 1);
                person.getStats().setSkillLevel("indevo_planetary_operations", 1);
            } else {
                person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
            }
        }

        market = Global.getSector().getEconomy().getMarket("ora_poincare");
        if (market != null && market.getAdmin() != null) {
            PersonAPI person = market.getAdmin();
            if (hasIndEvo) {
                person.getStats().setSkillLevel("indevo_fleet_logistics", 1);
                person.getStats().setSkillLevel("indevo_planetary_operations", 1);
            } else {
                person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
            }
        }

        market = Global.getSector().getEconomy().getMarket("ora_pendulum");
        if (market != null && market.getAdmin() != null) {
            PersonAPI person = market.getAdmin();
            if (hasIndEvo) {
                person.getStats().setSkillLevel("indevo_planetary_operations", 1);
            } else {
                person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
            }
        }

        ORA_People.ensurePeopleCreated();
        ORA_People.ensureMarketConditionsAttached();
    }

    /**
     * Checks ORA progression conditions and unlocks Imperial / CrimsonObsidian paintjob families.
     * Returns true once both progression families have been unlocked.
     */
    static boolean checkAndUnlockProgressionPaintjobs() {
        SectorAPI sector = Global.getSector();
        if (sector == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }

        FactionAPI ora = sector.getFaction(ORA_FACTION_ID);
        boolean earnedImperial = (ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY))
                || ORA_FACTION_ID.equals(Misc.getCommissionFactionId());
        boolean earnedCrimson = sector.getMemoryWithoutUpdate().getBoolean(ASSEMBLY_BOUNTY_SUCCEEDED_KEY);

        if (earnedImperial) {
            unlockOraPaintjobFamily(PAINTJOB_FAMILY_IMPERIAL);
        }
        if (earnedCrimson) {
            unlockOraPaintjobFamily(PAINTJOB_FAMILY_CRIMSON_OBSIDIAN);
        }
        return earnedImperial && earnedCrimson;
    }

    private static void unlockOraPaintjobFamily(String family) {
        Set<MagicPaintjobSpec> allSpecs = MagicPaintjobManager.getPaintjobs();
        if (allSpecs == null || allSpecs.isEmpty()) {
            return;
        }
        Set<String> alreadyUnlocked = MagicPaintjobManager.getUnlockedPaintjobIds();
        for (MagicPaintjobSpec spec : allSpecs) {
            if (spec == null || spec.getId() == null) {
                continue;
            }
            if (!spec.getId().startsWith("ORA_") || !family.equals(spec.getPaintjobFamily())) {
                continue;
            }
            if (alreadyUnlocked == null || !alreadyUnlocked.contains(spec.getId())) {
                MagicPaintjobManager.unlockPaintjob(spec.getId());
            }
        }
    }

    /**
     * Lightweight transient campaign script checking ORA paintjob progression once per game day.
     * Uses clock.convertToDays(amount) because EveryFrameScript.advance() passes seconds.
     */
    private static final class ORA_PaintjobUnlockScript implements EveryFrameScript {
        private float daysElapsed = 0f;
        private boolean done = false;

        @Override
        public boolean isDone() {
            return done;
        }

        @Override
        public boolean runWhilePaused() {
            return false;
        }

        @Override
        public void advance(float amount) {
            if (done || amount <= 0f) {
                return;
            }
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getClock() == null) {
                return;
            }
            daysElapsed += sector.getClock().convertToDays(amount);
            if (daysElapsed < 1.0f) {
                return;
            }
            daysElapsed -= 1.0f;
            boolean allPaintjobsUnlocked = checkAndUnlockProgressionPaintjobs();
            boolean bountyHandshakeDone = ORA_People.checkBountyContactHandshakes();
            if (allPaintjobsUnlocked && bountyHandshakeDone) {
                done = true;
            }
        }
    }
}
