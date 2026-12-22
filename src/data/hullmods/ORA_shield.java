package data.hullmods;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import data.scripts.ai.ORA_broadsideShipAI;
import java.util.HashMap;
import java.util.Map;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;

public class ORA_shield extends BaseHullMod {

    private static final String BASE_ARC_KEY = "ORA_shield_base_arc";

    private final Map<ShipAPI.HullSize, Float> DEVIATION = new HashMap<>();
    {
        DEVIATION.put(HullSize.DEFAULT, 20f);
        DEVIATION.put(HullSize.FIGHTER, 12f);
        DEVIATION.put(HullSize.FRIGATE, 26f);
        DEVIATION.put(HullSize.DESTROYER, 32f);
        DEVIATION.put(HullSize.CRUISER, 42f);
        DEVIATION.put(HullSize.CAPITAL_SHIP, 72f);
    }

    @Override
    public void advanceInCombat(ShipAPI ship, float amount) {
        if (ship == null || !ship.isAlive()
                || Global.getCombatEngine() == null || Global.getCombatEngine().isPaused()) {
            return;
        }

        // Coach native BasicShipAI via Priority Behavior Tree without wrapping it
        ORA_broadsideShipAI.advanceForShip(ship, amount);

        // skip shield deformation when shield is absent, off, or fixed FRONT
        if (ship.getShield() == null || ship.getShield().isOff() || ship.getShield().getType() == ShieldType.FRONT) {
            return;
        }

        // compute effective base shield arc without mutating ShieldArcBonus
        float specArc = ship.getHullSpec().getShieldSpec() != null ? ship.getHullSpec().getShieldSpec().getArc() : 0f;
        float baseArc;
        if (specArc > 0f) {
            baseArc = ship.getMutableStats().getShieldArcBonus().computeEffective(specArc);
        } else {
            Float cached = (Float) ship.getCustomData().get(BASE_ARC_KEY);
            if (cached == null) {
                cached = ship.getShield().getArc();
                ship.setCustomData(BASE_ARC_KEY, cached);
            }
            baseArc = cached;
        }

        // calculate the amount of deformation to add:
        // reach full broadside expansion (+60 deg) by 65 deg off bow/stern and plateau across 65..115 deg
        float rawOffset = MathUtils.getShortestRotation(ship.getShield().getFacing(), ship.getFacing());
        float side = Math.copySign(1f, rawOffset);
        float absDeg = Math.abs(rawOffset);
        float distFromBroadside = Math.abs(90f - absDeg); // 0 at 90 deg, 90 at 0/180 deg
        float mappedDeg;
        if (distFromBroadside <= 25f) {
            mappedDeg = 90f; // full plateau across 65..115 deg
        } else {
            mappedDeg = Math.max(0f, (90f - distFromBroadside) * (90f / 65f));
        }
        float rad = MathUtils.FPI * mappedDeg / 90f;
        float radius = (1f - (float) FastTrig.cos(rad)) / 4f;
        float centerShiftFactor = (float) FastTrig.sin(rad / 2f);

        Float devObj = DEVIATION.get(ship.getHullSize());
        float deviation = devObj != null ? devObj : 20f;
        float centerX = ship.getHullSpec().getShieldSpec() != null ? ship.getHullSpec().getShieldSpec().getCenterX() : 0f;

        // apply deformation
        ship.getShield().setCenter(centerX, centerShiftFactor * side * deviation);
        ship.getShield().setRadius(ship.getCollisionRadius() + radius * deviation);
        ship.getShield().setArc(Math.min(360f, baseArc + radius * 120f));
    }
}
