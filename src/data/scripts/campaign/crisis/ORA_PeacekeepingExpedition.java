package data.scripts.campaign.crisis;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.impl.campaign.ids.FleetTypes;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.intel.group.GenericRaidFGI;
import com.fs.starfarer.api.impl.campaign.missions.FleetCreatorMission;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;

/**
 * Outer Rim Alliance Peacekeeping Enforcement Expedition.
 * Non-bombardment orbital interdiction & facility-disruption task force matching
 * ORA's canBombard=false reconstruction-oversight doctrine.
 */
public class ORA_PeacekeepingExpedition extends GenericRaidFGI {

    public static final String ORA_PE_FLEET_FLAG = "$ORA_PE_fleet";
    public static final String KEY = "$ORA_PE_ref";

    protected IntervalUtil interval = new IntervalUtil(0.1f, 0.3f);

    public static ORA_PeacekeepingExpedition get() {
        return (ORA_PeacekeepingExpedition) Global.getSector().getMemoryWithoutUpdate().get(KEY);
    }

    public ORA_PeacekeepingExpedition(GenericRaidParams params) {
        super(params);
        Global.getSector().getMemoryWithoutUpdate().set(KEY, this);
    }

    @Override
    protected void notifyEnding() {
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
    public void abort() {
        if (!isAborted()) {
            for (CampaignFleetAPI curr : getFleets()) {
                curr.getMemoryWithoutUpdate().unset(ORA_PE_FLEET_FLAG);
            }
        }
        super.abort();
    }

    @Override
    public void advance(float amount) {
        super.advance(amount);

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
