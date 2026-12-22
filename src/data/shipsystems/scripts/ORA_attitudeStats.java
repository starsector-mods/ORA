package data.shipsystems.scripts;

import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;

public class ORA_attitudeStats extends BaseShipSystemScript {

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        if (state == State.IN || state == State.ACTIVE) {
            // Ramp speed bonus smoothly during spool-up and sustain through ACTIVE; glide out on OUT
            stats.getMaxSpeed().modifyFlat(id, 100f * effectLevel);
        } else if (state == State.OUT) {
            stats.getMaxSpeed().unmodify(id);
        }

        stats.getAcceleration().modifyPercent(id, 100f * effectLevel);
        stats.getDeceleration().modifyPercent(id, 100f * effectLevel);
        stats.getTurnAcceleration().modifyFlat(id, 30f * effectLevel);
        stats.getTurnAcceleration().modifyPercent(id, 200f * effectLevel);
        stats.getMaxTurnRate().modifyFlat(id, 15f * effectLevel);
        stats.getMaxTurnRate().modifyPercent(id, 100f * effectLevel);
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        stats.getMaxSpeed().unmodify(id);
        stats.getMaxTurnRate().unmodify(id);
        stats.getTurnAcceleration().unmodify(id);
        stats.getAcceleration().unmodify(id);
        stats.getDeceleration().unmodify(id);
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        int speed = (state == State.IN || state == State.ACTIVE) ? Math.round(100f * effectLevel) : 0;

        if (index == 0) {
            return new StatusData(txt("sstem_aj0"), false);
        } else if (index == 1 && speed > 0) {
            return new StatusData(txt("+") + speed + txt("sstem_aj1"), false);
        }
        return null;
    }
}
