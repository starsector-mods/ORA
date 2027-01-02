package data.scripts.campaign.crisis;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin.ListInfoMode;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseEventIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseEventIntel.EventStageData;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseFactorTooltip;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel.HAERandomEventData;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel.Stage;
import com.fs.starfarer.api.impl.campaign.intel.group.FGRaidAction.FGRaidType;
import com.fs.starfarer.api.impl.campaign.intel.group.FleetGroupIntel;
import com.fs.starfarer.api.impl.campaign.intel.group.FleetGroupIntel.FGIEventListener;
import com.fs.starfarer.api.impl.campaign.intel.group.GenericRaidFGI.GenericRaidParams;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission.FleetStyle;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipCreator;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import java.awt.Color;
import java.util.Random;
import org.lwjgl.util.vector.Vector2f;

/**
 * Starsector 0.98a/0.98.5a Colony Crisis factor for the Outer Rim Alliance.
 * Dispatches non-bombardment Reconstruction Oversight / Peacekeeping patrols and expeditions
 * against encroaching or contraband-exporting colonies, resolvable either peacefully
 * via the Reconstruction Accord (or an ORA Commission) or by defeating the expedition.
 */
public class ORA_HostileActivityFactor extends BaseHostileActivityFactor implements FGIEventListener {

    public static final String DEFEATED_EXPEDITION_KEY = "$ora_defeatedExpedition";
    public static final String SIGNED_ACCORD_KEY = "$ora_signedAccord";
    public static final String BROKE_ACCORD_KEY = "$ora_brokeAccord";
    public static final String ACCORD_VIOLATION_DAYS_KEY = "$ora_accord_violation_days";
    public static final float ACCORD_VIOLATION_GRACE_DAYS = 7f;
    public static final String INSPECTOR_FLEET_FLAG = "$ora_crisisInspector";
    public static final String EXPORT_BONUS_MOD_ID = "ora_crisis_trade_autonomy";
    public static final float EXPORT_BONUS_MULT = 0.15f;

    private IntervalUtil checkInterval = new IntervalUtil(0.25f, 0.5f);

    public ORA_HostileActivityFactor(HostileActivityEventIntel intel) {
        super(intel);
        addCause(new ORA_HostileActivityCause(intel));
    }

    public static boolean isDefeatedExpedition() {
        return Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(DEFEATED_EXPEDITION_KEY);
    }

    public static void setDefeatedExpedition() {
        Global.getSector().getPlayerMemoryWithoutUpdate().set(DEFEATED_EXPEDITION_KEY, true);
    }

    public static boolean isSignedAccord() {
        // Keep returning true during the 7-day breach grace period so crisis pressure stays paused
        // until checkAndEnforceAccordBreach() actually revokes SIGNED_ACCORD_KEY.
        return Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(SIGNED_ACCORD_KEY);
    }

    public static boolean isBrokeAccord() {
        return Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(BROKE_ACCORD_KEY);
    }

    private static boolean hasAccordViolation() {
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        if (ora != null && ora.isHostileTo(Factions.PLAYER)) {
            return true;
        }
        for (MarketAPI m : Misc.getPlayerMarkets(false)) {
            if (ORA_HostileActivityCause.isExportingOrgans(m)) {
                return true;
            }
        }
        return false;
    }

    public static void checkAndEnforceAccordBreach() {
        checkAndEnforceAccordBreach(ACCORD_VIOLATION_GRACE_DAYS);
    }

    public static void checkAndEnforceAccordBreach(float elapsedDays) {
        com.fs.starfarer.api.campaign.rules.MemoryAPI playerMem = Global.getSector().getPlayerMemoryWithoutUpdate();
        if (!playerMem.getBoolean(SIGNED_ACCORD_KEY)) {
            playerMem.unset(ACCORD_VIOLATION_DAYS_KEY);
            return;
        }
        if (!hasAccordViolation()) {
            playerMem.unset(ACCORD_VIOLATION_DAYS_KEY);
            return;
        }

        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        boolean wasHostile = ora != null && ora.isHostileTo(Factions.PLAYER);
        float prevDays = playerMem.getFloat(ACCORD_VIOLATION_DAYS_KEY);
        float nextDays = prevDays + Math.max(0f, elapsedDays);

        // Give a 7-day grace period for newly captured Free Ports or brief third-party commission wars
        if (nextDays < ACCORD_VIOLATION_GRACE_DAYS) {
            playerMem.set(ACCORD_VIOLATION_DAYS_KEY, nextDays);
            if (prevDays <= 0f && Global.getSector().getCampaignUI() != null) {
                MessageIntel warn = new MessageIntel();
                warn.addLine("Reconstruction Accord breach warning", Misc.getNegativeHighlightColor());
                String reason = wasHostile
                        ? "End hostilities with the Outer Rim Alliance within 7 days or your charter will be revoked."
                        : "Cease Harvested Organ exports within 7 days (e.g., on newly captured Free Ports) or your charter will be revoked.";
                warn.addLine(BaseIntelPlugin.BULLET + reason, Misc.getTextColor());
                if (ora != null) {
                    warn.setIcon(ora.getCrest());
                }
                warn.setSound(Sounds.REP_LOSS);
                Global.getSector().getCampaignUI().addMessage(warn, MessageClickAction.COLONY_INFO);
            }
            return;
        }

        playerMem.unset(ACCORD_VIOLATION_DAYS_KEY);
        playerMem.unset(SIGNED_ACCORD_KEY);
        playerMem.set(BROKE_ACCORD_KEY, true);

        if (!wasHostile) {
            Misc.adjustRep(-0.05f, RepLevel.VENGEFUL, ORA_People.ORA_FACTION_ID,
                    0f, RepLevel.NEUTRAL, null, null);
        }
        if (Global.getSector().getCampaignUI() != null) {
            MessageIntel msg = new MessageIntel();
            msg.addLine("Outer Rim Reconstruction Accord revoked", Misc.getNegativeHighlightColor());
            String reason = wasHostile
                    ? "Hostilities with the Outer Rim Alliance have voided your colony charter."
                    : "Active Harvested Organ exports have voided your humanitarian transit charter.";
            msg.addLine(BaseIntelPlugin.BULLET + reason, Misc.getTextColor());
            if (ora != null) {
                msg.setIcon(ora.getCrest());
            }
            msg.setSound(Sounds.REP_LOSS);
            Global.getSector().getCampaignUI().addMessage(msg, MessageClickAction.COLONY_INFO);
        }
    }

    public static boolean isOraCommissioned() {
        return ORA_People.ORA_FACTION_ID.equals(Misc.getCommissionFactionId());
    }

    public static boolean isCrisisResolved() {
        return isDefeatedExpedition() || isSignedAccord() || isOraCommissioned();
    }

    /**
     * Signs the Outer Rim Reconstruction Accord, peacefully ending ORA crisis pressure
     * and aborting any pending stage or en-route Peacekeeping Expedition.
     */
    public static void signReconstructionAccord() {
        com.fs.starfarer.api.campaign.rules.MemoryAPI playerMem = Global.getSector().getPlayerMemoryWithoutUpdate();
        playerMem.set(SIGNED_ACCORD_KEY, true);
        playerMem.unset(ACCORD_VIOLATION_DAYS_KEY);

        HostileActivityEventIntel ha = HostileActivityEventIntel.get();
        if (ha != null) {
            ORA_HostileActivityFactor factor = (ORA_HostileActivityFactor)
                    ha.getFactorOfClass(ORA_HostileActivityFactor.class);
            if (factor != null) {
                ha.resetHA_EVENTIfFromFactor(factor);
            }
        }

        ORA_PeacekeepingExpedition active = ORA_PeacekeepingExpedition.get();
        if (active != null && !active.isEnding() && !active.isEnded() && !active.isAborted()) {
            active.abortWithoutReward();
        }
        clearInspectorHostility();
    }

    public static void clearInspectorHostility() {
        String reason = "ORACrisisResolved";
        for (MarketAPI m : Misc.getPlayerMarkets(false)) {
            if (m == null || m.getContainingLocation() == null) {
                continue;
            }
            for (CampaignFleetAPI fleet : m.getContainingLocation().getFleets()) {
                if (fleet == null || !fleet.isAlive()) {
                    continue;
                }
                if (fleet.getMemoryWithoutUpdate().getBoolean(INSPECTOR_FLEET_FLAG)) {
                    fleet.getMemoryWithoutUpdate().unset(INSPECTOR_FLEET_FLAG);
                    Misc.setFlagWithReason(fleet.getMemoryWithoutUpdate(),
                            com.fs.starfarer.api.impl.campaign.ids.MemFlags.MEMORY_KEY_MAKE_HOSTILE,
                            reason, false, 0f);
                    fleet.getMemoryWithoutUpdate().unset(
                            com.fs.starfarer.api.impl.campaign.ids.MemFlags.MEMORY_KEY_MAKE_HOSTILE);
                    fleet.getMemoryWithoutUpdate().set(
                            com.fs.starfarer.api.impl.campaign.ids.MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
                    if (fleet.getAI() instanceof com.fs.starfarer.api.campaign.ai.ModularFleetAIAPI) {
                        com.fs.starfarer.api.campaign.ai.ModularFleetAIAPI mAI =
                                (com.fs.starfarer.api.campaign.ai.ModularFleetAIAPI) fleet.getAI();
                        if (mAI.getTacticalModule() != null) {
                            mAI.getTacticalModule().forceTargetReEval();
                        }
                    }
                    fleet.clearAssignments();
                    Misc.giveStandardReturnToSourceAssignments(fleet, true);
                }
            }
        }
    }

    @Override
    public String getProgressStr(BaseEventIntel intel) {
        return "";
    }

    @Override
    public String getDesc(BaseEventIntel intel) {
        return "Outer Rim Alliance";
    }

    @Override
    public String getNameForThreatList(boolean first) {
        return "Outer Rim Alliance";
    }

    @Override
    public Color getDescColor(BaseEventIntel intel) {
        if (getProgress(intel) <= 0) {
            return Misc.getGrayColor();
        }
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        return ora != null ? ora.getBaseUIColor() : Misc.getTextColor();
    }

    @Override
    public TooltipCreator getMainRowTooltip(BaseEventIntel intel) {
        return new BaseFactorTooltip() {
            @Override
            public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                float opad = 10f;
                tooltip.addPara("Your colonies have drawn scrutiny from the Outer Rim Alliance Reconstruction Directorate.", 0f);
                tooltip.addPara("Alliance peacekeeping patrols have been observed shadowing trade corridors "
                        + "around your worlds, intercepting vessels suspected of trafficking or unauthorized expansion.", opad);
            }
        };
    }

    @Override
    public boolean shouldShow(BaseEventIntel intel) {
        return getProgress(intel) > 0;
    }

    @Override
    public int getProgress(BaseEventIntel intel) {
        if (isCrisisResolved() || !checkFactionExists(ORA_People.ORA_FACTION_ID, true)) {
            return 0;
        }
        return super.getProgress(intel);
    }

    @Override
    public int getMaxNumFleets(StarSystemAPI system) {
        return 3;
    }

    @Override
    public CampaignFleetAPI createFleet(StarSystemAPI system, Random random) {
        float f = intel.getMarketPresenceFactor(system);
        int difficulty = 4 + (int) Math.round(f * 3f);

        FleetCreatorMission m = new FleetCreatorMission(random);
        m.beginFleet();

        Vector2f loc = system.getLocation();
        m.createQualityFleet(difficulty, ORA_People.ORA_FACTION_ID, loc);
        m.triggerSetFleetType(FleetTypes.PATROL_MEDIUM);
        m.triggerSetWarFleet();
        m.triggerMakeHostile();
        m.triggerMakeNonHostileToFaction(ORA_People.ORA_FACTION_ID);
        m.triggerMakeLowRepImpact();
        m.triggerFleetAllowLongPursuit();
        m.triggerSetFleetFlag(INSPECTOR_FLEET_FLAG);
        m.triggerFleetMakeFaster(true, 0, true);

        CampaignFleetAPI fleet = m.createFleet();
        if (fleet != null) {
            fleet.setName("Alliance Oversight Patrol");
            fleet.setNoFactionInName(true);
        }
        return fleet;
    }

    @Override
    public void addBulletPointForEvent(HostileActivityEventIntel intel, EventStageData stage, TooltipMakerAPI info,
                                       ListInfoMode mode, boolean isUpdate, Color tc, float initPad) {
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        Color c = ora != null ? ora.getBaseUIColor() : Misc.getHighlightColor();
        info.addPara("Impending Outer Rim Alliance peacekeeping expedition", initPad, tc, c, "Outer Rim Alliance");
    }

    @Override
    public void addBulletPointForEventReset(HostileActivityEventIntel intel, EventStageData stage, TooltipMakerAPI info,
                                            ListInfoMode mode, boolean isUpdate, Color tc, float initPad) {
        info.addPara("Outer Rim Alliance peacekeeping expedition averted", tc, initPad);
    }

    @Override
    public void addStageDescriptionForEvent(HostileActivityEventIntel intel, EventStageData stage, TooltipMakerAPI info) {
        float small = 8f;
        float opad = 10f;
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        Color c = ora != null ? ora.getBaseUIColor() : Misc.getHighlightColor();

        info.addPara("Intelligence reports confirm that the Outer Rim Alliance is assembling a peacekeeping "
                + "enforcement expedition to %s and enforce Directorate oversight over your offending colonies.",
                small, Misc.getNegativeHighlightColor(), "disrupt port infrastructure");

        LabelAPI label = info.addPara("If the expedition is defeated, the Alliance will cease further enforcement "
                + "campaigns against your colonies, and independent Rim merchants will reward your autonomy with "
                + "improved domestic goods and food exports.", opad);
        label.setHighlight("Alliance", "domestic goods and food exports");
        label.setHighlightColors(c, Misc.getPositiveHighlightColor());

        stage.beginResetReqList(info, true, "crisis", opad);
        if (ORA_People.isStoryModeAvailable()) {
            String kestrelMarket = ORA_People.getKestrelMarketDisplayName().replace("%", "%%");
            info.addPara("Sign the Reconstruction Accord with %s on " + kestrelMarket,
                    0f, c, "Director Elaine Kestrel");
        }
        info.addPara("Accept an %s", 0f, c, "Outer Rim Alliance Commission");
        info.addPara("Cease contraband exports and resolve territorial overlap with Alliance worlds", 0f);
        stage.endResetReqList(info, false, "crisis", -1, -1);

        addBorder(info, c);
    }

    @Override
    public String getEventStageIcon(HostileActivityEventIntel intel, EventStageData stage) {
        FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
        return ora != null ? ora.getCrest() : null;
    }

    @Override
    public TooltipCreator getStageTooltipImpl(final HostileActivityEventIntel intel, final EventStageData stage) {
        if (stage.id == Stage.HA_EVENT) {
            return getDefaultEventTooltip("Outer Rim Alliance peacekeeping expedition", intel, stage);
        }
        return null;
    }

    @Override
    public float getEventFrequency(HostileActivityEventIntel intel, EventStageData stage) {
        if (stage.id == Stage.HA_EVENT) {
            if (isCrisisResolved()) {
                return 0f;
            }
            ORA_PeacekeepingExpedition active = ORA_PeacekeepingExpedition.get();
            if (active != null && !active.isEnded() && !active.isEnding() && !active.isAborted()) {
                return 0f;
            }
            MarketAPI source = findSourceMarket();
            MarketAPI target = findExpeditionTarget();
            if (source != null && target != null) {
                return 10f;
            }
        }
        return 0f;
    }

    @Override
    public void rollEvent(HostileActivityEventIntel intel, EventStageData stage) {
        HAERandomEventData data = new HAERandomEventData(this, stage);
        stage.rollData = data;
        intel.sendUpdateIfPlayerHasIntel(data, false);
    }

    @Override
    public boolean fireEvent(HostileActivityEventIntel intel, EventStageData stage) {
        MarketAPI source = findSourceMarket();
        MarketAPI target = findExpeditionTarget();
        if (source == null || target == null || target.getStarSystem() == null) {
            return false;
        }
        stage.rollData = null;
        return startExpedition(source, target, target.getStarSystem(), getRandomizedStageRandom(3));
    }

    @Override
    public void advance(float amount) {
        super.advance(amount);

        if (checkInterval == null) {
            checkInterval = new IntervalUtil(0.25f, 0.5f);
        }
        boolean tickCheck = false;
        float dt = Misc.getDays(amount);
        // IntervalUtil resets elapsed on the *next* advance() call after firing, so avoid double-counting
        float elapsedForTick = checkInterval.intervalElapsed() ? dt : (checkInterval.getElapsed() + dt);
        checkInterval.advance(dt);
        if (checkInterval.intervalElapsed()) {
            tickCheck = true;
            checkAndEnforceAccordBreach(elapsedForTick);
        }

        EventStageData stage = intel.getDataFor(Stage.HA_EVENT);
        boolean isPendingRoll = stage != null && stage.rollData instanceof HAERandomEventData
                && ((HAERandomEventData) stage.rollData).factor == this;
        ORA_PeacekeepingExpedition active = ORA_PeacekeepingExpedition.get();
        boolean hasActiveExpedition = active != null
                && !active.isEnding() && !active.isEnded() && !active.isAborted();
        if (!isPendingRoll && !hasActiveExpedition) {
            return;
        }
        // Always cancel immediately if peacefully resolved
        if (isCrisisResolved()) {
            if (isPendingRoll) {
                intel.resetHA_EVENT();
            }
            if (hasActiveExpedition) {
                active.abortWithoutReward();
            }
            clearInspectorHostility();
            return;
        }
        if (!tickCheck) {
            return;
        }
        // Note: Do NOT cancel an already-launched expedition when findExpeditionTarget() drops to null,
        // because disrupting a colony's Spaceport during the raid itself zeroes export income temporarily.
        if (isPendingRoll && (findExpeditionTarget() == null || findSourceMarket() == null)) {
            intel.resetHA_EVENT();
        }
        if (hasActiveExpedition && !hasAnyLiveOraMarket()) {
            active.abortWithoutReward();
        }
    }

    @Override
    public void reportFGIAborted(FleetGroupIntel fgi) {
        if (fgi instanceof ORA_PeacekeepingExpedition
                && ((ORA_PeacekeepingExpedition) fgi).isSuppressAbortReward()) {
            return;
        }
        if (fgi != null && fgi.isFailedButNotDefeated()) {
            return;
        }
        // Do not grant combat-defeat reward if expedition was ended peacefully via Accord/Commission,
        // or if ORA no longer has any live market.
        if (isSignedAccord() || isOraCommissioned() || isDefeatedExpedition()) {
            return;
        }
        if (!hasAnyLiveOraMarket()) {
            return;
        }
        setDefeatedExpedition();
        grantTradeAutonomyBonus();
    }

    private static boolean hasAnyLiveOraMarket() {
        return ORA_People.findLargestLiveOraMarket(Global.getSector()) != null;
    }

    public static void grantTradeAutonomyBonus() {
        Global.getSector().getPlayerStats().getDynamic().getStat(
                Stats.getCommodityExportCreditsMultId(Commodities.DOMESTIC_GOODS))
                .modifyMult(EXPORT_BONUS_MOD_ID, 1f + EXPORT_BONUS_MULT,
                        "Outer Rim trade autonomy (ORA crisis outcome)");
        Global.getSector().getPlayerStats().getDynamic().getStat(
                Stats.getCommodityExportCreditsMultId(Commodities.FOOD))
                .modifyMult(EXPORT_BONUS_MOD_ID, 1f + EXPORT_BONUS_MULT,
                        "Outer Rim trade autonomy (ORA crisis outcome)");

        if (Global.getSector().getCampaignUI() != null) {
            MessageIntel msg = new MessageIntel();
            msg.addLine("Outer Rim trade autonomy established", Misc.getBasePlayerColor());
            msg.addLine(BaseIntelPlugin.BULLET + "%s income from Domestic Goods and Food exports",
                    Misc.getTextColor(),
                    new String[]{"+" + Math.round(EXPORT_BONUS_MULT * 100f) + "%"},
                    Misc.getHighlightColor());
            FactionAPI ora = Global.getSector().getFaction(ORA_People.ORA_FACTION_ID);
            if (ora != null) {
                msg.setIcon(ora.getCrest());
            }
            msg.setSound(Sounds.REP_GAIN);
            Global.getSector().getCampaignUI().addMessage(msg, MessageClickAction.COLONY_INFO);
        }
    }

    public static MarketAPI findSourceMarket() {
        // Prefer Poincaré / Devaney if healthy and military-capable, else largest ORA military market
        MarketAPI poincare = ORA_People.getLiveMarket(Global.getSector(), ORA_People.MARKET_POINCARE);
        if (isValidMilitarySource(poincare)) {
            return poincare;
        }
        MarketAPI best = null;
        int bestSize = 0;
        for (MarketAPI curr : Global.getSector().getEconomy().getMarketsCopy()) {
            if (isValidMilitarySource(curr) && curr.getSize() > bestSize) {
                best = curr;
                bestSize = curr.getSize();
            }
        }
        return best;
    }

    private static boolean isValidMilitarySource(MarketAPI market) {
        if (market == null || market.isHidden() || !market.isInEconomy()
                || market.hasCondition(Conditions.DECIVILIZED)
                || !ORA_People.ORA_FACTION_ID.equals(market.getFactionId())) {
            return false;
        }
        Industry mil = market.getIndustry(Industries.HIGHCOMMAND);
        if (mil == null) {
            mil = market.getIndustry(Industries.MILITARYBASE);
        }
        return mil != null && mil.isFunctional() && !mil.isDisrupted();
    }

    public static MarketAPI findExpeditionTarget() {
        MarketAPI best = null;
        int bestScore = 0;
        for (MarketAPI market : Misc.getPlayerMarkets(false)) {
            if (market == null || market.getStarSystem() == null) {
                continue;
            }
            int score = ORA_HostileActivityCause.computeMarketScore(market);
            if (score > bestScore) {
                bestScore = score;
                best = market;
            }
        }
        return best;
    }

    private boolean startExpedition(MarketAPI source, MarketAPI target, StarSystemAPI system, Random random) {
        GenericRaidParams params = new GenericRaidParams(new Random(random.nextLong()), true);
        params.makeFleetsHostile = false;
        params.factionId = ORA_People.ORA_FACTION_ID;
        params.source = source;
        params.prepDays = 14f + random.nextFloat() * 12f;
        params.payloadDays = 25f + random.nextFloat() * 8f;

        params.raidParams.where = system;
        params.raidParams.type = FGRaidType.SEQUENTIAL;
        params.raidParams.tryToCaptureObjectives = false;
        params.raidParams.allowedTargets.add(target);
        params.raidParams.allowNonHostileTargets = true;
        params.raidParams.bombardment = null; // ORA strictly never bombards colonies
        params.raidParams.disrupt.add(Industries.SPACEPORT);
        params.raidParams.disrupt.add(Industries.MEGAPORT);
        params.raidParams.disrupt.add(Industries.LIGHTINDUSTRY);
        params.style = FleetStyle.STANDARD;

        float fleetSizeMult = source.getStats().getDynamic()
                .getMod(Stats.COMBAT_FLEET_SIZE_MULT).computeEffective(0f);
        float f = intel.getMarketPresenceFactor(system);
        float totalDifficulty = fleetSizeMult * 13f * (0.6f + 0.4f * f);
        if (totalDifficulty < 14f) {
            totalDifficulty = 14f;
        }
        if (totalDifficulty > 80f) {
            totalDifficulty = 80f;
        }

        totalDifficulty -= 9f;
        params.fleetSizes.add(9);
        while (totalDifficulty > 0f) {
            int diff = 5 + random.nextInt(5); // 5..9
            params.fleetSizes.add(diff);
            totalDifficulty -= diff;
        }

        ORA_PeacekeepingExpedition expedition = new ORA_PeacekeepingExpedition(params);
        expedition.setListener(this);
        Global.getSector().getIntelManager().addIntel(expedition);
        return true;
    }
}
