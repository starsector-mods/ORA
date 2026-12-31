package data.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import data.scripts.ai.ORA_missileDiscipline.MissileRole;
import data.scripts.ai.ORA_missileDiscipline.WeaponProfile;
import java.util.List;
import org.lwjgl.util.vector.Vector2f;

/**
 * Stateless role-based firing-window, flux safety, tactical flag, stagger,
 * and in-flight quota rules for ORA_missileDiscipline.
 */
final class ORA_missileWindowPolicy {

    private ORA_missileWindowPolicy() {}

    static float liveRateScale(ShipAPI ship, WeaponProfile p) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || p.weapon == null) return 1f;
        float rof = (p.weapon.getType() == WeaponType.MISSILE && st.getMissileRoFMult() != null)
                ? st.getMissileRoFMult().getModifiedValue()
                : (p.weapon.getType() == WeaponType.ENERGY && st.getEnergyRoFMult() != null
                        ? st.getEnergyRoFMult().getModifiedValue() : 1f);
        return Math.max(1.0f, Math.min(2.2f, rof * ((st.getTimeMult() != null) ? st.getTimeMult().getModifiedValue() : 1f)));
    }

    static float getStagger(ShipAPI ship, WeaponProfile p, ShipAPI tgt, int pods) {
        boolean cap = tgt != null && tgt.isCapital(), cr = tgt != null && tgt.isCruiser();
        float base;
        switch (p.role) {
            case SHIELD_BREAKER:
                base = !p.scarce ? (cap ? 0.50f : (cr ? 0.80f : 1.15f)) : (cap ? 0.85f : (cr ? 1.15f : 1.65f));
                break;
            case STRIKE_FINISHER:
                base = (cap && tgt.getHullLevel() > 0.35f && ORA_missileSpecClassifier.isVulnerable(tgt))
                        ? 0.45f : ((cap || cr) ? 0.95f : 1.40f);
                break;
            case ARMOR_BREAKER:
                base = cap ? 0.75f : 1.25f;
                break;
            default:
                base = p.harass ? 1.05f : (p.weapon.getCooldown() >= 1.0f ? (cap ? 0.55f : 0.85f) : 0.28f);
                break;
        }
        float stag = ((pods >= 4) ? Math.max(0.25f, base * 0.65f) : base) / liveRateScale(ship, p);
        if (p.weapon != null && !p.weapon.usesAmmo()) {
            stag = Math.min(stag, 0.35f);
        }
        return stag;
    }

    static int getMaxPerFrame(WeaponProfile p, ShipAPI tgt) {
        if (tgt == null) return 1;
        if (p.role == MissileRole.STRIKE_FINISHER && tgt.isCapital()
                && tgt.getHullLevel() > 0.35f && ORA_missileSpecClassifier.isVulnerable(tgt)) return 2;
        return ((tgt.isCapital() || tgt.isCruiser()) && (p.role == MissileRole.SHIELD_BREAKER
                || p.role == MissileRole.PRESSURE
                || (p.role == MissileRole.ARMOR_BREAKER && !p.scarce))) ? 2 : 1;
    }

    static int getMaxInFlight(ShipAPI ship, WeaponProfile p, ShipAPI tgt, int pods) {
        int s = p.salvo, n = Math.max(1, pods);
        boolean cap = tgt != null && tgt.isCapital(), cr = tgt != null && tgt.isCruiser();
        int base;
        switch (p.role) {
            case SHIELD_BREAKER:
                base = !p.scarce
                        ? Math.min(56, Math.max(cap ? 18 : 12, s * ((s >= 10) ? (cap ? 2 : 1) : (cap ? 3 : 2))))
                        : Math.max(cap ? 6 : (cr ? 4 : 2), s * (cap ? Math.min(n, 3) : (cr ? Math.min(n, 2) : 1)));
                break;
            case ARMOR_BREAKER:
                base = Math.max(cap ? 6 : 3, s * Math.min(n, cap ? 3 : 2));
                break;
            case STRIKE_FINISHER: {
                boolean vuln = ORA_missileSpecClassifier.isVulnerable(tgt);
                base = Math.max(cap ? 4 : (cr ? 3 : 2),
                        s * Math.max(1, cap ? Math.min(n, vuln ? 4 : 2) : (cr ? Math.min(n, vuln ? 3 : 2) : 1)));
                break;
            }
            default:
                base = p.harass
                        ? Math.max(cap ? 10 : 6, s * Math.max(2, Math.min(n, cap ? 6 : 4)))
                        : Math.min(72, Math.max(cap ? 32 : (cr ? 26 : 20), s * Math.max(cap ? 3 : 2, Math.min(n, 5))));
                break;
        }
        return Math.round(base * liveRateScale(ship, p));
    }

    static boolean passesFluxSafety(ShipAPI ship, WeaponAPI w, boolean lastStand) {
        float shotFlux = ORA_missileSpecClassifier.computeCommitFlux(w);
        if (shotFlux <= 0f) return true;
        float ownFlux = ORA_combatAIUtil.fluxLevel(ship);
        if (ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f) {
            float frac = shotFlux / ship.getFluxTracker().getMaxFlux();
            float cap = (ship.getSystem() != null && ship.getSystem().isActive() && "ora_solid".equals(ship.getSystem().getId()))
                    ? 0.92f : 0.88f;
            if (ownFlux + frac > cap || (frac >= 0.15f && ownFlux >= cap - 0.10f)) return false;
        }
        ShipwideAIFlags flags = ship.getAIFlags();
        if (flags != null) {
            if (flags.hasFlag(AIFlags.DO_NOT_USE_FLUX) || flags.hasFlag(AIFlags.SAFE_VENT)) return false;
            if (!lastStand && flags.hasFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS) && ownFlux > 0.65f) return false;
        }
        return true;
    }

    static boolean passesTacticalFlags(CombatEngineAPI engine, ShipAPI ship, WeaponProfile p, float dist) {
        ShipwideAIFlags flags = ship.getAIFlags();
        boolean usesAmmo = p.weapon == null || p.weapon.usesAmmo();
        if (usesAmmo && (p.role == MissileRole.STRIKE_FINISHER || p.scarce)
                && flags != null && flags.hasFlag(AIFlags.DELAY_STRIKE_FIRE)) {
            return false;
        }
        if (ORA_broadsideShipAI.isCrossingViaWaypoint(engine, ship)) {
            float defensiveLimit = Math.max(700f, ORA_broadsideShipAI.getBroadsideGunRange(engine, ship) * 0.90f);
            if (dist > defensiveLimit) return false;
        }
        return true;
    }

    static boolean passesWindow(CombatEngineAPI engine, ShipAPI ship, WeaponProfile p, WeaponAPI w, ShipAPI tgt,
            float dist, float eff, float ownFlux, boolean committed) {
        boolean hasSh = ORA_combatAIUtil.hasShield(tgt);
        boolean ov = ORA_combatAIUtil.isOverloadedOrVenting(tgt);
        boolean shOn = hasSh && !ov && tgt.getShield().isOn();
        boolean fireIneff = w.hasAIHint(AIHints.FIRE_WHEN_INEFFICIENT), vsFrig = w.hasAIHint(AIHints.USE_VS_FRIGATES);
        float tFlux = ORA_combatAIUtil.fluxLevel(tgt), tHull = tgt.getHullLevel();
        float close = Math.min(eff * 0.72f, 750f), hyst = committed ? 0.10f : 0f;
        int burst = (w.getSpec() != null) ? Math.max(1, w.getSpec().getBurstSize()) : 1;
        float ammoPerSec = w.getAmmoPerSecond();
        boolean regenOk = !w.usesAmmo()
                || (ammoPerSec >= 0.5f && w.getAmmo() >= burst * 2)
                || (ammoPerSec > 0f && w.getMaxAmmo() > 0
                        && w.getAmmo() >= Math.max(burst * 2, Math.round(w.getMaxAmmo() * 0.65f)));

        if (w.hasAIHint(AIHints.DO_NOT_CONSERVE)) {
            return !(p.role == MissileRole.SHIELD_BREAKER && !fireIneff && hasSh && !shOn) || regenOk;
        }
        switch (p.role) {
            case SHIELD_BREAKER:
                return passesShieldBreakerWindow(p, tgt, dist, eff, close, hasSh, shOn, fireIneff, vsFrig, regenOk, tFlux, tHull, committed);
            case ARMOR_BREAKER:
                return fireIneff || !shOn || ov || tFlux >= (0.55f - hyst)
                        || (!p.scarce && (tgt.isCapital() || tgt.isCruiser() || vsFrig) && tFlux >= (0.45f - hyst));
            case STRIKE_FINISHER:
                return passesStrikeFinisherWindow(engine, ship, p, w, tgt, dist, eff, close, ownFlux, ov, shOn, fireIneff, vsFrig, tFlux, tHull, hyst);
            default:
                return passesPressureWindow(p, w, tgt, dist, close, ammoPerSec, burst, ov, shOn, vsFrig, tFlux, hyst, committed);
        }
    }

    private static boolean passesShieldBreakerWindow(WeaponProfile p, ShipAPI tgt, float dist, float eff, float close,
            boolean hasSh, boolean shOn, boolean fireIneff, boolean vsFrig, boolean regenOk,
            float tFlux, float tHull, boolean committed) {
        if (shOn) {
            return committed || (!p.scarce ? (tFlux >= 0.05f || dist <= eff * 0.92f)
                    : (tgt.isFrigate() ? (vsFrig || tFlux >= 0.12f || dist <= close) : (tFlux >= 0.05f || dist <= eff * 0.90f)));
        }
        if (!hasSh) {
            return fireIneff || regenOk || (!p.scarce
                    ? ((vsFrig || !(tgt.isFrigate() && dist > 850f)) && (tHull < 0.75f || dist <= close))
                    : (tHull < 0.50f && dist <= close));
        }
        return fireIneff || regenOk;
    }

    private static boolean passesStrikeFinisherWindow(CombatEngineAPI engine, ShipAPI ship, WeaponProfile p, WeaponAPI w,
            ShipAPI tgt, float dist, float eff, float close, float ownFlux, boolean ov, boolean shOn,
            boolean fireIneff, boolean vsFrig, float tFlux, float tHull, float hyst) {
        if (fireIneff) return true;
        boolean narrow = ORA_missileSpecClassifier.isShieldBypassable(w, tgt);
        boolean tankFrig = ORA_missileSpecClassifier.isShieldTankFrigate(tgt);
        if (!w.usesAmmo()) {
            return !(tankFrig && shOn && !ov && tFlux < 0.25f);
        }
        if (!p.scarce) {
            if (ov || !shOn || narrow) return true;
            if (tankFrig && tFlux < (0.55f - hyst)) return false;
            return tFlux >= (0.40f - hyst) || (tHull < 0.55f && tFlux >= (0.30f - hyst))
                    || ((tgt.isCruiser() || tgt.isCapital()) && dist <= eff * 0.85f && tFlux >= (0.30f - hyst) && ownFlux < 0.65f);
        }
        if (tankFrig && shOn && !ov && tFlux < (0.65f - hyst)) return false;
        if (tgt.isFrigate() && !vsFrig) {
            if (shOn && !ov && !narrow && tFlux < (0.55f - hyst)) return false;
            if ((tgt.getDeployCost() <= 5f || tgt.getMaxHitpoints() <= 1600f) && hasBetterTarget(engine, ship, w, eff)) return false;
        }
        if (shOn && !ov && !narrow && tFlux < (0.35f - hyst)) return false;
        return ov || !shOn || narrow || tFlux >= (0.55f - hyst) || tHull < 0.55f
                || (dist <= close * 0.70f && tFlux >= (0.40f - hyst));
    }

    private static boolean passesPressureWindow(WeaponProfile p, WeaponAPI w, ShipAPI tgt,
            float dist, float close, float ammoPerSec, int burst, boolean ov, boolean shOn,
            boolean vsFrig, float tFlux, float hyst, boolean committed) {
        if (p.harass) {
            boolean strictConserve = w.hasAIHint(AIHints.CONSERVE_4) || w.hasAIHint(AIHints.CONSERVE_5);
            boolean finiteNoRegen = w.usesAmmo() && ammoPerSec <= 0f;
            if (!strictConserve && !finiteNoRegen) return true;
            if (!committed && !vsFrig && tgt.isFrigate() && dist > 1000f && shOn && tFlux < (0.25f - hyst)) return false;
            boolean lowAmmo = finiteNoRegen && w.getMaxAmmo() > 0
                    && w.getAmmo() <= Math.max(burst * 2, Math.round(w.getMaxAmmo() * 0.30f));
            if (strictConserve || lowAmmo) {
                return ov || !shOn || tFlux >= (0.20f - hyst) || dist <= close
                        || (!lowAmmo && (tgt.isCapital() || tgt.isCruiser()) && tFlux >= (0.10f - hyst));
            }
            return true;
        }
        if (!committed && !vsFrig && tgt.isFrigate() && dist > 750f && shOn && tFlux < 0.25f) return false;
        return !(w.usesAmmo() && p.scarce && w.getAmmo() <= Math.max(5, burst * 2))
                || (!shOn || ov || tFlux >= (0.15f - hyst) || dist <= close);
    }

    private static boolean hasBetterTarget(CombatEngineAPI engine, ShipAPI ship, WeaponAPI w, float eff) {
        List<ShipAPI> ss = (engine != null && w != null && w.getLocation() != null) ? engine.getShips() : null;
        if (ss == null) return false;
        FogOfWarAPI fog = ship.isDrone() ? null : engine.getFogOfWar(ship.getOwner());
        Vector2f o = w.getLocation(); float range = Math.max(eff * 1.35f, 2200f);
        for (int i = 0, n = ss.size(); i < n; i++) {
            ShipAPI s = ss.get(i);
            if (!ORA_combatAIUtil.isVisibleEnemy(engine, ship, s, fog)
                    || s.isFighter() || s.isDrone() || s.isShuttlePod() || s.isFrigate()) continue;
            float m = range + s.getCollisionRadius(), dx = s.getLocation().x - o.x, dy = s.getLocation().y - o.y;
            if (dx * dx + dy * dy <= m * m) return true;
        }
        return false;
    }
}
