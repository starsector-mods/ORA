package data.hullmods;

import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import static data.scripts.util.ORA_txt.txt;

public class ORA_CommissionedCrew extends BaseHullMod {
    
    private static final float MAX_BONUS = 4f;
    private static final float MIN_BONUS = 0.15f;
    private final String DESC = txt("%");
    
    @Override
    public String getDescriptionParam(int index, HullSize hullSize) {
        if (index == 0) {
            return (int) Math.round(MIN_BONUS * 100f) + DESC;
        }
        if (index == 1) {
            return "" + (int) Math.round(MAX_BONUS);
        }
        return null;
    }
    
    @Override
    public void applyEffectsBeforeShipCreation(HullSize hullSize, MutableShipStatsAPI stats, String id) {
        // Cheaper maintenance: 15% of base maintenance, strictly capped at 4 supplies/month
        // even when flat maintenance penalties are present
        float base = stats.getSuppliesPerMonth().getBaseValue();
        float reduction = Math.min(MAX_BONUS, Math.max(0f, base * MIN_BONUS));
        if (reduction > 0f) {
            stats.getSuppliesPerMonth().modifyFlat(id, -reduction);
        }
    }
}