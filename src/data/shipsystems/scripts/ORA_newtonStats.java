package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import data.scripts.weapons.ORA_ascensionSystem;

public class ORA_newtonStats extends BaseShipSystemScript {

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        if (stats == null || !(stats.getEntity() instanceof ShipAPI)) {
            return;
        }
        ShipAPI ship = (ShipAPI) stats.getEntity();
        if (ship.isRetreating() || !ship.isAlive() || ship.isHulk()) {
            unapply(stats, id);
        }
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        if (stats == null || !(stats.getEntity() instanceof ShipAPI)) {
            return;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null) {
            return;
        }
        ORA_ascensionSystem.forceCleanupForShip(engine, (ShipAPI) stats.getEntity());
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        return null;
    }
}
