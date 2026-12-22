package data.shipsystems.scripts;

import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;

public class ORA_solid extends BaseShipSystemScript {

    private static final float SHIELD_DAMAGE_REDUCTION = 0.5f;
    private boolean converted = false;

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        stats.getShieldDamageTakenMult().modifyMult(id, 1f - SHIELD_DAMAGE_REDUCTION * effectLevel);
        stats.getShieldUpkeepMult().modifyMult(id, 1f - SHIELD_DAMAGE_REDUCTION * effectLevel);

        // Convert accumulated soft flux to hard flux (3:1) once on activation instead of deleting weapon flux every frame
        if (!converted && stats.getEntity() instanceof ShipAPI) {
            converted = true;
            ShipAPI ship = (ShipAPI) stats.getEntity();
            if (ship.getFluxTracker() != null) {
                float hardFlux = ship.getFluxTracker().getHardFlux();
                float softFlux = Math.max(0f, ship.getFluxTracker().getCurrFlux() - hardFlux);
                if (softFlux > 0f) {
                    float newFlux = hardFlux + softFlux / 3f;
                    ship.getFluxTracker().setHardFlux(newFlux);
                    ship.getFluxTracker().setCurrFlux(newFlux);
                }
            }
        }
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        converted = false;
        stats.getShieldDamageTakenMult().unmodify(id);
        stats.getShieldUpkeepMult().unmodify(id);
    }

    private final String DESC0 = txt("sstm_solid0");
    private final String DESC1 = txt("sstm_solid1");
    
    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index == 0) {
                return new StatusData(DESC0, false);
        }
        else if (index == 1) {
                return new StatusData(DESC1, false);
        }
        return null;
    }
}
