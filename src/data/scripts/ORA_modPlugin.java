package data.scripts;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.PluginPick;
import com.fs.starfarer.api.campaign.CampaignPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import data.scripts.ai.ORA_callingAI;
import data.scripts.ai.ORA_echoesAI;
import data.scripts.ai.ORA_invocationAI;
import data.scripts.ai.ORA_missileAutofireAI;
import data.scripts.ai.ORA_missileDiscipline;
import data.scripts.ai.ORA_prayerAI;
import data.scripts.util.ORA_PaintjobUtil;
import data.scripts.world.ORA_gen;

public class ORA_modPlugin extends BaseModPlugin {

    public static final String ECHOES_ID = "ora_echoesS";
    public static final String INVOCATION_ID = "ora_invocationS";
    public static final String CALLING_ID = "ora_callingS";
    public static final String PRAYER_ID = "ora_prayerS";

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
        ORA_PaintjobUtil.invalidateCache();
        if (!newGame && Global.getSector() != null && Global.getSector().getPlayerFleet() != null) {
            ORA_PaintjobUtil.cleanupDeletedPaintjobsInFleet(Global.getSector().getPlayerFleet());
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
    }
}
