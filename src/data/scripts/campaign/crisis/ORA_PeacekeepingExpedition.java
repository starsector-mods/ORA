package data.scripts.campaign.crisis;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.ai.ModularFleetAIAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.intel.group.GenericRaidFGI;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import java.util.ArrayList;
import java.util.List;

/**
 * Outer Rim Alliance Peacekeeping Enforcement Expedition.
 * Non-bombardment orbital interdiction & facility-disruption task force matching
 * ORA's canBombard=false reconstruction-oversight doctrine.
 */
public class ORA_PeacekeepingExpedition extends GenericRaidFGI {

    public static final String ORA_PE_FLEET_FLAG = "$ORA_PE_fleet";
    public static final String KEY = "$ORA_PE_ref";

    protected IntervalUtil interval = new IntervalUtil(0.1f, 0.3f);
    protected boolean suppressAbortReward = false;
    protected List<CampaignFleetAPI> trackedFleets = new ArrayList<CampaignFleetAPI>();

    public boolean isSuppressAbortReward() {
        return suppressAbortReward;
    }

    public void abortWithoutReward() {
        if (!isEnding() && !isEnded() && !isAborted()) {
            suppressAbortReward = true;
            finish(false);
        }
    }

    public static ORA_PeacekeepingExpedition get() {
        return (ORA_PeacekeepingExpedition) Global.getSector().getMemoryWithoutUpdate().get(KEY);
    }

    public ORA_PeacekeepingExpedition(GenericRaidParams params) {
        super(params);
        Global.getSector().getMemoryWithoutUpdate().set(KEY, this);
    }

    @Override
    protected void notifyEnding() {
        clearFleetHostilityAndFlags();
        super.notifyEnding();
        Global.getSector().getMemoryWithoutUpdate().unset(KEY);
    }

    @Override
    public String getNoun() {
        return "peacekeeping expedition";
    }

    @Override
    public String getForcesNoun() {
        return "Alliance enforcement forces";
    }

    @Override
    public String getBaseName() {
        return "Outer Rim Alliance Peacekeeping Expedition";
    }

    @Override
    protected void preConfigureFleet(int size, FleetCreatorMission m) {
        m.setFleetTypeMedium(FleetTypes.TASK_FORCE);
    }

    @Override
    protected void configureFleet(int size, FleetCreatorMission m) {
        m.triggerSetFleetFlag(ORA_PE_FLEET_FLAG);
        if (size >= 8) {
            m.triggerSetFleetDoctrineOther(4, 0);
        }
    }

    @Override
    public void finish(boolean isAbort) {
        clearFleetHostilityAndFlags();
        super.finish(isAbort);
    }

    private void trackActiveFleets() {
        if (trackedFleets == null) {
            trackedFleets = new ArrayList<CampaignFleetAPI>();
        }
        for (CampaignFleetAPI curr : getFleets()) {
            if (curr != null && !trackedFleets.contains(curr)) {
                trackedFleets.add(curr);
            }
        }
    }

    private void clearFleetHostilityAndFlags() {
        String reason = "ORAPeacekeeping";
        trackActiveFleets();
        for (CampaignFleetAPI curr : trackedFleets) {
            if (curr == null) {
                continue;
            }
            curr.getMemoryWithoutUpdate().unset(ORA_PE_FLEET_FLAG);
            Misc.setFlagWithReason(curr.getMemoryWithoutUpdate(),
                    MemFlags.MEMORY_KEY_MAKE_HOSTILE, reason, false, 0f);
            if (curr.getAI() instanceof ModularFleetAIAPI) {
                ModularFleetAIAPI mAI = (ModularFleetAIAPI) curr.getAI();
                if (mAI.getTacticalModule() != null) {
                    mAI.getTacticalModule().forceTargetReEval();
                }
            }
        }
    }

    private boolean targetSystemHasLivePlayerMarket() {
        StarSystemAPI targetSys = params != null && params.raidParams != null ? params.raidParams.where : null;
        if (targetSys == null) {
            return true;
        }
        for (MarketAPI curr : Misc.getMarketsInLocation(targetSys, Factions.PLAYER)) {
            if (curr != null && curr.isInEconomy() && !curr.isHidden()
                    && !curr.hasCondition(Conditions.DECIVILIZED)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void advance(float amount) {
        if (!isEnding() && !isEnded() && !isAborted()) {
            MarketAPI srcMarket = getSource() != null ? getSource().getMarket() : null;
            if (ORA_HostileActivityFactor.isCrisisResolved()
                    || !targetSystemHasLivePlayerMarket()
                    || srcMarket == null || !srcMarket.isInEconomy()
                    || srcMarket.hasCondition(Conditions.DECIVILIZED)
                    || !ORA_People.ORA_FACTION_ID.equals(srcMarket.getFactionId())) {
                abortWithoutReward();
                return;
            }
        }

        super.advance(amount);
        trackActiveFleets();

        if (isEnding() || isEnded() || isAborted()) {
            return;
        }

        float days = Misc.getDays(amount);
        interval.advance(days);

        if (interval.intervalElapsed()) {
            if (isCurrent(PAYLOAD_ACTION)) {
                String reason = "ORAPeacekeeping";
                for (CampaignFleetAPI curr : getFleets()) {
                    Misc.setFlagWithReason(curr.getMemoryWithoutUpdate(),
                            MemFlags.MEMORY_KEY_MAKE_HOSTILE, reason, true, 1f);
                }
            }
        }
    }
}
