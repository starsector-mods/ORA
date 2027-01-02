package data.shipsystems.scripts;

import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShieldSpecAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;

/**
 * Bulwark Shield (ora_bulwark) — lighter, weapon-enabled Fortress Shield for the Grace.
 *
 * Expands the ship's shield arc smoothly to 360 degrees and reduces shield damage taken by up to
 * 35% (versus vanilla Fortress Shield's 90%) while keeping weapons fully operational, at the cost
 * of steady hard flux generation (0.015x max flux/sec).
 */
public class ORA_bulwarkStats extends BaseShipSystemScript {

    public static final float SHIELD_DAMAGE_REDUCTION_PCT = 35f;
    public static final float MIN_SHIELD_DAMAGE_MULT = 1f - (SHIELD_DAMAGE_REDUCTION_PCT / 100f);
    public static final float ACTIVE_SHIELD_ARC = 360f;

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        if (stats == null) {
            return;
        }
        float clamped = Math.max(0f, Math.min(1f, effectLevel));
        float mult = 1f - (SHIELD_DAMAGE_REDUCTION_PCT * 0.01f * clamped);
        stats.getShieldDamageTakenMult().modifyMult(id, Math.max(MIN_SHIELD_DAMAGE_MULT, mult));

        if (stats.getEntity() instanceof ShipAPI) {
            ShipAPI ship = (ShipAPI) stats.getEntity();
            ShieldAPI shield = ship.getShield();
            if (shield != null && shield.getType() != ShieldType.NONE && shield.getType() != ShieldType.PHASE) {
                float baseArc = getEffectiveBaseArc(ship, stats);
                if (baseArc > 0f) {
                    float targetArc = baseArc + (ACTIVE_SHIELD_ARC - baseArc) * clamped;
                    shield.setArc(Math.min(ACTIVE_SHIELD_ARC, targetArc));
                }
            }
        }
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        if (stats == null) {
            return;
        }
        stats.getShieldDamageTakenMult().unmodify(id);
        if (stats.getEntity() instanceof ShipAPI) {
            ShipAPI ship = (ShipAPI) stats.getEntity();
            ShieldAPI shield = ship.getShield();
            if (shield != null && shield.getType() != ShieldType.NONE && shield.getType() != ShieldType.PHASE) {
                float baseArc = getEffectiveBaseArc(ship, stats);
                if (baseArc > 0f) {
                    shield.setArc(Math.min(ACTIVE_SHIELD_ARC, baseArc));
                }
            }
        }
    }

    private static float getEffectiveBaseArc(ShipAPI ship, MutableShipStatsAPI stats) {
        if (ship == null || ship.getHullSpec() == null) {
            return 0f;
        }
        ShieldSpecAPI spec = ship.getHullSpec().getShieldSpec();
        float specArc = (spec != null) ? spec.getArc() : 0f;
        if (specArc <= 0f) {
            return 0f;
        }
        return stats.getShieldArcBonus().computeEffective(specArc);
    }

    @Override
    public boolean isUsable(ShipSystemAPI system, ShipAPI ship) {
        if (system != null && system.isOn()) {
            return true;
        }
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isPhased()) {
            return false;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return false;
        }
        ShieldAPI shield = ship.getShield();
        // Do NOT require shield.isOn(): Starsector's native SHIELD_MOD auto-raises a lowered
        // shield on the same key press, and requiring isOn() here cancels that activation.
        return shield != null && shield.getType() != ShieldType.NONE
                && shield.getType() != ShieldType.PHASE;
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (state == State.IDLE || effectLevel <= 0f) {
            return null;
        }
        float clamped = Math.max(0f, Math.min(1f, effectLevel));
        if (index == 0) {
            int pct = Math.round(SHIELD_DAMAGE_REDUCTION_PCT * clamped);
            if (clamped >= 0.99f) {
                return new StatusData("Shield: 360° coverage, -" + pct + "% damage taken", false);
            }
            return new StatusData("Shield: expanding to 360°, -" + pct + "% damage taken", false);
        }
        if (index == 1) {
            return new StatusData("Weapons remain active; generating hard flux", true);
        }
        return null;
    }
}
