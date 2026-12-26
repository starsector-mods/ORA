package data.hullmods;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseHullMod;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import data.scripts.ai.ORA_broadsideShipAI;
import java.util.HashMap;
import java.util.Map;
import static data.scripts.util.ORA_txt.txt;
import java.awt.Color;
import org.lazywizard.lazylib.MathUtils;

public class ORA_design extends BaseHullMod {
    
    @Override
    public int getDisplaySortOrder() {
        return 0;
    }

    @Override
    public int getDisplayCategoryIndex() {
        return 0;
    }
    
    private static final float SHIELD_ROTATION = 50f;
    
    private static final Map<WeaponAPI.WeaponSize, Float> DEBUFF = new HashMap<>();
    static {
        DEBUFF.put(WeaponAPI.WeaponSize.LARGE, 0.2f);
        DEBUFF.put(WeaponAPI.WeaponSize.MEDIUM, 0.1f);
        DEBUFF.put(WeaponAPI.WeaponSize.SMALL, 0.05f);
    }
    
    // Tiered beam OP cost penalty + flat PD OP refund
    private static final int SMALL_BEAM_MOD = 1;
    private static final int MEDIUM_BEAM_MOD = 2;
    private static final int LARGE_BEAM_MOD = 3;
    private static final int PD_MOD = -2;
    
    @Override
    public void applyEffectsBeforeShipCreation(HullSize hullSize, MutableShipStatsAPI stats, String id) {
        stats.getDynamic().getMod(Stats.LARGE_BEAM_MOD).modifyFlat(id, LARGE_BEAM_MOD);
        stats.getDynamic().getMod(Stats.MEDIUM_BEAM_MOD).modifyFlat(id, MEDIUM_BEAM_MOD);
        stats.getDynamic().getMod(Stats.SMALL_BEAM_MOD).modifyFlat(id, SMALL_BEAM_MOD);
        
        stats.getDynamic().getMod(Stats.LARGE_PD_MOD).modifyFlat(id, PD_MOD);
        stats.getDynamic().getMod(Stats.MEDIUM_PD_MOD).modifyFlat(id, PD_MOD);
        stats.getDynamic().getMod(Stats.SMALL_PD_MOD).modifyFlat(id, PD_MOD);
                
        stats.getShieldTurnRateMult().modifyPercent(id, SHIELD_ROTATION);
    }
    
    @Override
    public boolean affectsOPCosts() {
        return true;
    }
    
    private static final int MAX_ASYMETRY = 50;
    
    @Override
    public void applyEffectsAfterShipCreation(ShipAPI ship, String id) {
        if (ship == null) return;
        float asymetry = computeAsymetry(ship);
        if (asymetry > 0f) {
            ship.getMutableStats().getMaxSpeed().modifyMult(id, 1f - asymetry);
            ship.getMutableStats().getAcceleration().modifyMult(id, 1f - asymetry);
            ship.getMutableStats().getTurnAcceleration().modifyMult(id, 1f - asymetry);
            ship.getMutableStats().getMaxTurnRate().modifyMult(id, 1f - asymetry);
        } else {
            ship.getMutableStats().getMaxSpeed().unmodify(id);
            ship.getMutableStats().getAcceleration().unmodify(id);
            ship.getMutableStats().getTurnAcceleration().unmodify(id);
            ship.getMutableStats().getMaxTurnRate().unmodify(id);
        }
    }
    
    private float computeAsymetry(ShipAPI ship) {
        if (ship == null || ship.getHullSpec() == null || ship.getVariant() == null) {
            return 0f;
        }
        float leftLargeSlots = 0f, rightLargeSlots = 0f;
        float leftMediumSlots = 0f, rightMediumSlots = 0f;
        float leftSmallSlots = 0f, rightSmallSlots = 0f;

        for (WeaponSlotAPI slot : ship.getHullSpec().getAllWeaponSlotsCopy()) {
            if (slot == null || !slot.isWeaponSlot()
                    || slot.isDecorative() || slot.isSystemSlot() || slot.isHidden() || slot.isBuiltIn()
                    || !(slot.isTurret() || slot.isHardpoint())) {
                continue;
            }
            int rot = Math.round(MathUtils.getShortestRotation(0f, slot.getAngle()));
            int side = 0;
            if (rot > 1 && rot < 179) {
                side = 1;
            } else if (rot < -1 && rot > -179) {
                side = -1;
            } else if (slot.getLocation() != null) {
                if (slot.getLocation().y > 1.5f) {
                    side = 1;
                } else if (slot.getLocation().y < -1.5f) {
                    side = -1;
                }
            }
            if (side == 0) {
                continue;
            }

            WeaponSpecAPI fitted = ship.getVariant().getWeaponSpec(slot.getId());
            if (fitted == null) {
                continue;
            }
            Float weightObj = DEBUFF.get(fitted.getSize());
            if (weightObj == null) {
                continue;
            }
            float w = weightObj;
            WeaponAPI.WeaponSize slotSize = slot.getSlotSize();
            if (slotSize == WeaponAPI.WeaponSize.LARGE) {
                if (side > 0) leftLargeSlots += w; else rightLargeSlots += w;
            } else if (slotSize == WeaponAPI.WeaponSize.MEDIUM) {
                if (side > 0) leftMediumSlots += w; else rightMediumSlots += w;
            } else if (slotSize == WeaponAPI.WeaponSize.SMALL) {
                if (side > 0) leftSmallSlots += w; else rightSmallSlots += w;
            }
        }

        float raw = Math.abs(leftLargeSlots - rightLargeSlots)
                + Math.abs(leftMediumSlots - rightMediumSlots)
                + Math.abs(leftSmallSlots - rightSmallSlots);
        if (raw < 0.001f) {
            return 0f;
        }
        return Math.min(MAX_ASYMETRY / 100f, raw);
    }
    
    private final String DECS0 = txt("%");
    private final String DECS1 = txt("op");
    
    @Override
    public String getDescriptionParam(int index, HullSize hullSize) {        
        if (index == 0) {
            return MAX_ASYMETRY + DECS0;
        }
        if (index == 1) {
            return SMALL_BEAM_MOD + "/" + MEDIUM_BEAM_MOD + "/" + LARGE_BEAM_MOD + " " + DECS1;
        }
        if (index == 2) {
            return Math.abs(PD_MOD) + " " + DECS1;
        }
        if (index == 3) {
            return "+" + Math.round(SHIELD_ROTATION) + DECS0;
        }
        return null;
    }

    private final Color HL = Global.getSettings().getColor("hColor");
    
    @Override
    public void addPostDescriptionSection(TooltipMakerAPI tooltip, ShipAPI.HullSize hullSize, ShipAPI ship, float width, boolean isForModSpec) {
        if (ship == null || isForModSpec) return;
        
        int asymetry = Math.round(100f * computeAsymetry(ship));
        
        if (asymetry == 0) {
            //title
            tooltip.addSectionHeading(txt("hm_slow0"), Alignment.MID, 15);
        } else {
            //title
            tooltip.addSectionHeading(txt("hm_slow1"), Alignment.MID, 15);
            tooltip.addPara(
                    txt("hm_slow2")
                    + asymetry
                    + txt("hm_slow3")
                    , 10
                    , HL
                    , asymetry + txt("hm_slow3")
            );
        }
    }
    
    
    @Override
    public void advanceInCombat(ShipAPI ship, float amount) {
        if (ship == null || Global.getCombatEngine() == null || Global.getCombatEngine().isPaused()) {
            return;
        }
        ORA_broadsideShipAI.advanceForShip(ship, amount);
    }

    @Override
    public boolean isApplicableToShip(ShipAPI ship) {
        if (ship == null || ship.getHullSpec() == null) return false;
        // Allows any ship with an ORA hull id
        return ship.getHullSpec().getHullId().startsWith("ora_");
    }
}
