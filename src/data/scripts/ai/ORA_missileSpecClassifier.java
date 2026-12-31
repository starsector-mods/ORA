package data.scripts.ai;

import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.loading.MissileSpecAPI;
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import data.scripts.ai.ORA_missileDiscipline.GuidanceClass;
import data.scripts.ai.ORA_missileDiscipline.MissileRole;
import data.scripts.ai.ORA_missileDiscipline.WeaponProfile;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Stateless spec-driven missile/launcher classification, kinematic range caps,
 * commit-flux math, firing-arc/barrel alignment geometry, and target vulnerability predicates.
 */
final class ORA_missileSpecClassifier {

    private ORA_missileSpecClassifier() {}

    static boolean isExemptLauncher(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.getSpec() == null || w.getSlot() == null || w.getId() == null) return true;
        if (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY) || w.hasAIHint(AIHints.PD_ALSO) || w.hasAIHint(AIHints.ANTI_FTR)
                || w.hasAIHint(AIHints.SYSTEM) || w.hasAIHint(AIHints.NO_MANUAL_FIRE) || w.hasAIHint(AIHints.BOMB)) return true;
        MissileSpecAPI ms = getMissileSpec(w);
        String mt = (ms != null) ? ms.getTypeString() : null;
        if ("FLARE".equals(mt) || "FLARE_SEEKER".equals(mt) || "FLARE_JAMMER".equals(mt) || "PHASE_MINE".equals(mt)
                || "PHASE_CHARGE".equals(mt) || "BOMB".equals(mt) || "BOMB_WITH_SLOW".equals(mt)) return true;
        if (w.getType() == WeaponType.MISSILE) return false;
        if (ms == null) return true;
        if ("ora_calling".equals(w.getId())) return false;
        float dmg = (w.getDerivedStats() != null)
                ? w.getDerivedStats().getDamagePerShot()
                : (w.getDamage() != null ? w.getDamage().getDamage() : 0f);
        return !(w.usesAmmo() || dmg >= 500f || w.hasAIHint(AIHints.STRIKE) || w.hasAIHint(AIHints.CONSERVE_ALL)
                || w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR) || w.hasAIHint(AIHints.USE_LESS_VS_SHIELDS)
                || w.hasAIHint(AIHints.GUIDED_POOR) || w.hasAIHint(AIHints.HEATSEEKER) || w.hasAIHint(AIHints.CONSERVE_1)
                || w.hasAIHint(AIHints.CONSERVE_2) || w.hasAIHint(AIHints.CONSERVE_3)
                || w.hasAIHint(AIHints.CONSERVE_4) || w.hasAIHint(AIHints.CONSERVE_5));
    }

    static WeaponProfile buildProfile(WeaponAPI w) {
        if (isExemptLauncher(w)) return null;
        WeaponSpecAPI spec = w.getSpec();
        MissileSpecAPI ms = getMissileSpec(w);
        int burst = Math.max(1, spec.getBurstSize()), mirv = 1, barrels = 1;
        boolean scarce = isScarce(w, burst), harass = classifyHarass(w);
        MissileRole role = resolveRole(w, resolveDamageType(w, ms), scarce);
        if (role == MissileRole.NONE) return null;

        GuidanceClass g = classifyGuidance(w);
        float raw = Math.max(300f, w.getRange());
        JSONObject beh = (ms != null) ? ms.getBehaviorJSON() : null;
        float demTrig = extractDemTriggerDist(beh);
        float msSpeed = effectiveMissileMaxSpeed(w, ms);
        float msTime = (ms != null) ? ms.getMaxFlightTime() : 0f;
        float msReach = (msSpeed > 0f && msTime > 0f) ? (msSpeed * msTime * 0.85f) : 0f;

        float kinematicCap = Float.MAX_VALUE;
        if (demTrig >= 0f) {
            kinematicCap = (msReach > 0f) ? Math.min(msReach + demTrig, 3750f) : 3750f;
        } else if (w.getType() == WeaponType.ENERGY && msReach > 0f) {
            float extraRadius = "ora_invocation".equals(w.getId()) ? 300f : 0f;
            kinematicCap = msReach + extraRadius;
        }

        float eff = resolveBaseEffectiveRange(role, g, scarce, harass, raw, demTrig, kinematicCap);
        if (kinematicCap < Float.MAX_VALUE) eff = Math.min(eff, kinematicCap);
        if (beh != null && "MIRV".equals(beh.optString("behavior", ""))) mirv = Math.max(1, beh.optInt("numShots", 1));
        barrels = countLinkedBarrels(w);
        boolean guidedNoAim = w.hasAIHint(AIHints.DO_NOT_AIM) && (g == GuidanceClass.GUIDED || maxTurnRate(w, ms) >= 110f);
        boolean omniArc = w.hasAIHint(AIHints.DO_NOT_AIM) || w.getSlot().getArc() >= 359f;
        int salvo = Math.max(1, Math.min(36, burst * barrels * mirv));
        return new WeaponProfile(w, role, g, scarce, harass, guidedNoAim, omniArc, salvo,
                raw, Math.max(300f, eff), demTrig, kinematicCap);
    }

    private static float resolveBaseEffectiveRange(MissileRole role, GuidanceClass g,
            boolean scarce, boolean harass, float raw, float demTrig, float kinematicCap) {
        if (demTrig >= 0f) return Math.min(raw * 0.95f, kinematicCap);
        if (g == GuidanceClass.UNGUIDED) return Math.min(raw * 0.92f, role == MissileRole.PRESSURE ? 1380f : 1150f);
        if (g == GuidanceClass.POORLY_GUIDED) {
            if (role == MissileRole.SHIELD_BREAKER && (!scarce || raw >= 1500f)) return Math.min(raw * 0.95f, 2250f);
            return Math.min(raw * 0.95f, role == MissileRole.PRESSURE ? 1350f : 1180f);
        }
        if (harass && role == MissileRole.PRESSURE) return Math.min(raw * 0.95f, 3750f);
        if ((role == MissileRole.SHIELD_BREAKER || role == MissileRole.STRIKE_FINISHER) && raw > 2500f) {
            return Math.min(raw * 0.95f, 2400f);
        }
        return raw * 0.95f;
    }

    static float extractDemTriggerDist(JSONObject beh) {
        if (beh == null) return -1f;
        String payloadId = beh.optString("payloadWeaponId", "");
        if (payloadId == null || payloadId.isEmpty()) return -1f;
        JSONArray arr = beh.optJSONArray("triggerDistance");
        if (arr == null || arr.length() == 0) return Math.max(0f, (float) beh.optDouble("triggerDistance", 0.0));
        float maxTrig = 0f;
        for (int i = 0; i < arr.length(); i++) maxTrig = Math.max(maxTrig, (float) arr.optDouble(i, 0.0));
        return maxTrig;
    }

    static boolean classifyHarass(WeaponAPI w) {
        if (w == null || w.getType() != WeaponType.MISSILE || isExemptLauncher(w)) return false;
        float baseR = (w.getSpec() != null && w.getSpec().getMaxRange() > 0f) ? w.getSpec().getMaxRange() : w.getRange();
        return w.hasAIHint(AIHints.HEATSEEKER) || (w.hasAIHint(AIHints.DO_NOT_AIM) && baseR >= 1800f) || baseR >= 2200f;
    }

    static boolean isScarce(WeaponAPI w, int burst) {
        WeaponSpecAPI s = w.getSpec();
        if (!w.usesAmmo() || w.hasAIHint(AIHints.DO_NOT_CONSERVE) || w.getAmmoPerSecond() >= 0.15f) return false;
        int specMax = (s != null && s.getMaxAmmo() > 0) ? s.getMaxAmmo() : w.getMaxAmmo();
        return specMax < 30 && (specMax / (float) Math.max(1, burst)) < 8.0f;
    }

    static MissileRole resolveRole(WeaponAPI w, DamageType dt, boolean scarce) {
        if (w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR)) return MissileRole.ARMOR_BREAKER;
        if (dt == DamageType.KINETIC) return MissileRole.SHIELD_BREAKER;
        return (w.hasAIHint(AIHints.STRIKE) || w.hasAIHint(AIHints.CONSERVE_ALL)
                || w.hasAIHint(AIHints.USE_LESS_VS_SHIELDS) || (dt == DamageType.HIGH_EXPLOSIVE && scarce))
                ? MissileRole.STRIKE_FINISHER : MissileRole.PRESSURE;
    }

    static GuidanceClass classifyGuidance(WeaponAPI w) {
        if (w == null) return GuidanceClass.UNGUIDED;
        MissileSpecAPI ms = getMissileSpec(w);
        String mt = (ms != null && ms.getTypeString() != null) ? ms.getTypeString() : "";
        if ("ROCKET".equals(mt) || "NO_AI".equals(mt)) {
            float tr = maxTurnRate(w, ms);
            if (tr >= 100f && !w.hasAIHint(AIHints.GUIDED_POOR)) return GuidanceClass.GUIDED;
            return (tr >= 60f || w.hasAIHint(AIHints.DO_NOT_AIM) || w.hasAIHint(AIHints.GUIDED_POOR))
                    ? GuidanceClass.POORLY_GUIDED : GuidanceClass.UNGUIDED;
        }
        return w.hasAIHint(AIHints.GUIDED_POOR) ? GuidanceClass.POORLY_GUIDED : GuidanceClass.GUIDED;
    }

    static int countLinkedBarrels(WeaponAPI w) {
        if (w == null || w.getSpec() == null) return 1;
        WeaponSpecAPI spec = w.getSpec();
        if (spec instanceof ProjectileWeaponSpecAPI) {
            String bm = ((ProjectileWeaponSpecAPI) spec).getBarrelModeString();
            if ("DUAL".equals(bm)) return 2;
            if ("LINKED".equals(bm)) {
                boolean hp = w.getSlot() != null && w.getSlot().isHardpoint();
                List<Float> o = hp ? spec.getHardpointAngleOffsets() : spec.getTurretAngleOffsets();
                if (o != null && !o.isEmpty()) return o.size();
            }
        }
        return 1;
    }

    static float computeLiveKinematicCap(WeaponAPI w, float rawRange, float demTrig, float baseCap) {
        if (w == null || baseCap >= Float.MAX_VALUE) return Float.MAX_VALUE;
        MissileSpecAPI ms = getMissileSpec(w);
        if (ms == null) return baseCap;
        float msSpeed = effectiveMissileMaxSpeed(w, ms);
        float msTime = ms.getMaxFlightTime();
        if (msSpeed <= 0f || msTime <= 0f) return baseCap;
        // Vanilla Missile.<init> scales maxFlightTime proportionally with weapon range modifiers (e.g., ITU)
        float specRange = (w.getSpec() != null && w.getSpec().getMaxRange() > 0f) ? w.getSpec().getMaxRange() : rawRange;
        float liveRange = w.getRange();
        if (specRange > 0f && liveRange > 0f) {
            msTime *= Math.max(0.5f, liveRange / specRange);
        }
        float msReach = msSpeed * msTime * 0.85f;
        if (demTrig >= 0f) {
            return Math.min(msReach + demTrig, 3750f);
        }
        if (w.getType() == WeaponType.ENERGY) {
            float extraRadius = "ora_invocation".equals(w.getId()) ? 300f : 0f;
            return msReach + extraRadius;
        }
        return baseCap;
    }

    static float computeCommitFlux(WeaponAPI w) {
        if (w == null) return 0f;
        // Vanilla Weapon.getFluxCostToFire() already includes burstSize when !isInterruptibleBurst(),
        // but omits simultaneous linked/dual barrels (e.g., x5 on ora_calling, x2 on ora_incantation).
        float shotFlux = Math.max(0f, w.getFluxCostToFire());
        if (shotFlux <= 0f) return 0f;
        return shotFlux * countLinkedBarrels(w);
    }

    static boolean isTargetInArc(WeaponAPI w, GuidanceClass g, boolean omniArc, ShipAPI t) {
        if (omniArc) return true;
        if (w == null || t == null || t.getLocation() == null) return false;
        float angR = (float) Math.toDegrees(Math.atan2(t.getCollisionRadius(),
                Math.max(100f, MathUtils.getDistance(w.getLocation(), t.getLocation()))));
        float tol = (g == GuidanceClass.UNGUIDED ? 8f : (g == GuidanceClass.POORLY_GUIDED ? 15f : 20f));
        return w.distanceFromArc(t.getLocation()) <= (tol + angR);
    }

    static boolean isBarrelAligned(WeaponAPI w, GuidanceClass g, Vector2f aim, ShipAPI t) {
        if (w == null || t == null || t.getLocation() == null) return false;
        if (w.hasAIHint(AIHints.DO_NOT_AIM)) return true;
        Vector2f m = (w.getFirePoint(0) != null) ? w.getFirePoint(0) : w.getLocation();
        if (m == null) return false;
        float aimAng = VectorUtils.getAngle(m, aim != null ? aim : t.getLocation());
        float angR = (float) Math.toDegrees(Math.atan2(t.getCollisionRadius(),
                Math.max(100f, MathUtils.getDistance(m, t.getLocation()))));
        float cone = (g == GuidanceClass.UNGUIDED) ? Math.max(5f, Math.min(12f, w.getCurrSpread() * 0.5f + 5f))
                : (g == GuidanceClass.POORLY_GUIDED ? Math.max(18f, Math.min(25f, w.getCurrSpread() * 0.5f + 18f)) : 30f);
        return Math.abs(MathUtils.getShortestRotation(w.getCurrAngle(), aimAng)) <= (cone + angR);
    }

    static boolean isValidTarget(ShipAPI t, boolean skipPhased) {
        return t != null && t.isAlive() && !t.isHulk() && !t.isFighter()
                && !t.isDrone() && !t.isShuttlePod() && t.getOwner() != 100
                && (!skipPhased || !t.isPhased());
    }

    static boolean isShieldBypassable(WeaponAPI w, ShipAPI t) {
        ShieldAPI sh = (t != null) ? t.getShield() : null;
        return sh == null || !sh.isOn() || sh.getArc() <= 105f
                || (sh.getArc() <= 180f && sh.getActiveArc() <= 90f)
                || (w != null && w.getLocation() != null && !sh.isWithinArc(w.getLocation()));
    }

    static boolean isShieldTankFrigate(ShipAPI t) {
        if (t == null || !t.isFrigate() || t.getShield() == null || !t.getShield().isOn()) return false;
        MutableShipStatsAPI st = t.getMutableStats();
        float m = (st != null && st.getShieldDamageTakenMult() != null)
                ? st.getShieldDamageTakenMult().getModifiedValue() : 1f;
        return t.getShield().getArc() >= 270f && (t.getShield().getFluxPerPointOfDamage() * m) <= 0.65f;
    }

    static boolean isVulnerable(ShipAPI t) {
        return t != null && (ORA_combatAIUtil.isOverloadedOrVenting(t)
                || !ORA_combatAIUtil.hasShield(t) || !t.getShield().isOn());
    }

    static float edgeDist(WeaponAPI w, ShipAPI t) {
        return (w != null && t != null && w.getLocation() != null && t.getLocation() != null)
                ? Math.max(0f, MathUtils.getDistance(w.getLocation(), t.getLocation()) - t.getCollisionRadius())
                : Float.MAX_VALUE;
    }

    static MissileSpecAPI getMissileSpec(WeaponAPI w) {
        return (w != null && w.getSpec() != null && w.getSpec().getProjectileSpec() instanceof MissileSpecAPI)
                ? (MissileSpecAPI) w.getSpec().getProjectileSpec() : null;
    }

    static float effectiveMissileMaxSpeed(WeaponAPI w, MissileSpecAPI ms) {
        if (ms == null || ms.getHullSpec() == null || ms.getHullSpec().getEngineSpec() == null) return 0f;
        float raw = Math.max(0f, ms.getHullSpec().getEngineSpec().getMaxSpeed());
        if (raw <= 0f) return 0f;
        ShipAPI o = (w != null) ? w.getShip() : null;
        MutableShipStatsAPI st = (o != null) ? o.getMutableStats() : null;
        float eff = (st != null && st.getMissileMaxSpeedBonus() != null)
                ? Math.max(0f, st.getMissileMaxSpeedBonus().computeEffective(raw)) : raw;
        if (w != null && w.getType() == WeaponType.ENERGY && st != null) {
            if (st.getEnergyProjectileSpeedMult() != null) {
                eff *= st.getEnergyProjectileSpeedMult().getModifiedValue();
            }
            if (st.getProjectileSpeedMult() != null) {
                eff *= st.getProjectileSpeedMult().getModifiedValue();
            }
        }
        return eff;
    }

    static float maxTurnRate(WeaponAPI w, MissileSpecAPI ms) {
        if (ms == null || ms.getHullSpec() == null || ms.getHullSpec().getEngineSpec() == null) return 0f;
        float raw = Math.max(0f, ms.getHullSpec().getEngineSpec().getMaxTurnRate());
        ShipAPI o = (w != null) ? w.getShip() : null;
        return (raw > 0f && o != null && o.getMutableStats() != null && o.getMutableStats().getMissileMaxTurnRateBonus() != null)
                ? Math.max(0f, o.getMutableStats().getMissileMaxTurnRateBonus().computeEffective(raw)) : raw;
    }

    static DamageType resolveDamageType(WeaponAPI w, MissileSpecAPI ms) {
        DamageType dt = w.getDamageType();
        if (dt != null && dt != DamageType.OTHER) return dt;
        return (ms != null && ms.getDamage() != null && ms.getDamage().getType() != null && ms.getDamage().getType() != DamageType.OTHER)
                ? ms.getDamage().getType() : (dt != null ? dt : DamageType.OTHER);
    }
}
