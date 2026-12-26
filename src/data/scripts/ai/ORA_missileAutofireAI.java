package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.loading.MissileSpecAPI;
import data.scripts.ai.ORA_missileDiscipline.GuidanceClass;
import data.scripts.ai.ORA_missileDiscipline.MissileRole;
import data.scripts.ai.ORA_missileDiscipline.WeaponProfile;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * AutofireAIPlugin for non-exempt missile/orb launchers on ORA hulls.
 * Zero per-frame heap allocations, live MissileSpecAPI speed lead, friendly-fire line check,
 * and synchronous delegation to ORA_missileDiscipline.authorizeAutofireShot().
 */
public final class ORA_missileAutofireAI implements AutofireAIPlugin {

    private final WeaponAPI weapon;
    private final Vector2f aimPoint = new Vector2f();
    private ShipAPI target;
    private boolean hasAimPoint;

    public ORA_missileAutofireAI(WeaponAPI weapon) {
        this.weapon = weapon;
    }

    private float resolveMissileSpeed() {
        if (weapon != null && weapon.getSpec() != null
                && weapon.getSpec().getProjectileSpec() instanceof MissileSpecAPI) {
            MissileSpecAPI mSpec = (MissileSpecAPI) weapon.getSpec().getProjectileSpec();
            if (mSpec.getHullSpec() != null && mSpec.getHullSpec().getEngineSpec() != null) {
                float baseSpeed = mSpec.getHullSpec().getEngineSpec().getMaxSpeed();
                if (baseSpeed > 1f) {
                    ShipAPI owner = weapon.getShip();
                    if (owner != null && owner.getMutableStats() != null
                            && owner.getMutableStats().getMissileMaxSpeedBonus() != null) {
                        float eff = owner.getMutableStats().getMissileMaxSpeedBonus().computeEffective(baseSpeed);
                        if (eff > 1f) return eff;
                    }
                    return baseSpeed;
                }
            }
        }
        float speed = (weapon != null) ? weapon.getProjectileSpeed() : 0f;
        return speed > 1f ? speed : 500f;
    }

    @Override
    public void advance(float amount) {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null) return;
        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || weapon.isDisabled() || weapon.isForceDisabled()) {
            target = null;
            hasAimPoint = false;
            return;
        }

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        WeaponProfile p = null;
        if (disc != null) {
            disc.ensureCacheFresh(engine);
            p = disc.findCachedProfile(weapon);
        }

        GuidanceClass g = (p != null) ? p.guidance : ORA_missileDiscipline.classifyGuidance(weapon);
        boolean omni = (p != null) ? p.omniArc
                : (weapon.hasAIHint(AIHints.DO_NOT_AIM) || (weapon.getSlot() != null && weapon.getSlot().getArc() >= 359f));
        boolean skipPhased = (p == null) || p.role != MissileRole.PRESSURE;
        float effRange = (p != null) ? p.liveEffRange() : Math.max(300f, weapon.getRange());
        float preAimRange = Math.max(effRange, weapon.getRange() + 200f);

        ShipAPI shipTgt = ship.getShipTarget();
        ShipAPI chosen = pickTarget(engine, ship, shipTgt, g, omni, skipPhased, effRange);
        if (chosen == null) chosen = pickTarget(engine, ship, shipTgt, g, omni, skipPhased, preAimRange);

        target = chosen;
        if (target == null || target.getLocation() == null) {
            hasAimPoint = false;
            return;
        }
        Vector2f muzzle = (weapon.getFirePoint(0) != null) ? weapon.getFirePoint(0) : weapon.getLocation();
        if (muzzle == null) {
            hasAimPoint = false;
            return;
        }
        Vector2f intercept = AIUtils.getBestInterceptPoint(muzzle, resolveMissileSpeed(),
                target.getLocation(), target.getVelocity());
        if (intercept != null) {
            aimPoint.set(intercept);
            hasAimPoint = true;
        } else if (g != GuidanceClass.UNGUIDED) {
            aimPoint.set(target.getLocation());
            hasAimPoint = true;
        } else {
            hasAimPoint = false;
        }
    }

    @Override
    public boolean shouldFire() {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null || target == null) return false;
        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || ship.isHoldFire() || ship.isHoldFireOneFrame()
                || ship.controlsLocked() || ship.isPhased()) return false;
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) return false;
        if (weapon.isDisabled() || weapon.isForceDisabled() || weapon.isForceNoFireOneFrame()) return false;
        if (weapon.getCooldownRemaining() > 0.05f || (weapon.usesAmmo() && weapon.getAmmo() <= 0)) return false;

        float fluxCost = weapon.getFluxCostToFire();
        if (fluxCost > 0f && ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f
                && (ship.getFluxTracker().getMaxFlux() - ship.getFluxTracker().getCurrFlux()) < fluxCost) return false;

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        WeaponProfile p = null;
        if (disc != null) {
            disc.ensureCacheFresh(engine);
            p = disc.findCachedProfile(weapon);
        }
        GuidanceClass g = (p != null) ? p.guidance : ORA_missileDiscipline.classifyGuidance(weapon);
        boolean omni = (p != null) ? p.omniArc
                : (weapon.hasAIHint(AIHints.DO_NOT_AIM) || (weapon.getSlot() != null && weapon.getSlot().getArc() >= 359f));
        boolean skipPhased = (p == null) || p.role != MissileRole.PRESSURE;

        if (!isValidTarget(target, ship, engine, skipPhased)) return false;
        if (!ORA_missileDiscipline.isTargetInArc(weapon, g, omni, target)) return false;
        if (g == GuidanceClass.UNGUIDED && !hasAimPoint) return false;
        if (!ORA_missileDiscipline.isBarrelAligned(weapon, g, hasAimPoint ? aimPoint : null, target)) return false;
        if (isBlockedByFriendlyFire(engine, ship, weapon, target)) return false;

        if (disc != null) {
            return disc.authorizeAutofireShot(engine, weapon, target, engine.getTotalElapsedTime(false), null);
        }
        return getEdgeDistance(weapon, target) <= Math.max(300f, weapon.getRange());
    }

    @Override
    public void forceOff() { target = null; hasAimPoint = false; }

    @Override
    public Vector2f getTarget() { return hasAimPoint ? aimPoint : null; }

    @Override
    public ShipAPI getTargetShip() { return target; }

    @Override
    public WeaponAPI getWeapon() { return weapon; }

    @Override
    public MissileAPI getTargetMissile() { return null; }

    private ShipAPI pickTarget(CombatEngineAPI engine, ShipAPI ship, ShipAPI preferred,
            GuidanceClass g, boolean omni, boolean skipPhased, float maxRange) {
        if (isValidTarget(preferred, ship, engine, skipPhased)
                && ORA_missileDiscipline.isTargetInArc(weapon, g, omni, preferred)
                && getEdgeDistance(weapon, preferred) <= maxRange) {
            return preferred;
        }
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty() || weapon.getLocation() == null) return null;
        ShipAPI bestNorm = null, bestAny = null;
        float normDist = Float.MAX_VALUE, anyDist = Float.MAX_VALUE;
        for (int i = 0, n = ships.size(); i < n; i++) {
            ShipAPI c = ships.get(i);
            if (!isValidTarget(c, ship, engine, skipPhased)) continue;
            if (!ORA_missileDiscipline.isTargetInArc(weapon, g, omni, c)) continue;
            float d = getEdgeDistance(weapon, c);
            if (d > maxRange) continue;
            if (!c.isBeingIgnored(false) && d < normDist) { normDist = d; bestNorm = c; }
            if (d < anyDist) { anyDist = d; bestAny = c; }
        }
        return bestNorm != null ? bestNorm : bestAny;
    }

    private static boolean isValidTarget(ShipAPI c, ShipAPI own, CombatEngineAPI engine, boolean skipPhased) {
        if (c == null || c == own || c.getOwner() == own.getOwner() || c.isShuttlePod()
                || !ORA_missileDiscipline.isValidTarget(c, skipPhased)) return false;
        if (!own.isDrone()) {
            FogOfWarAPI fog = engine.getFogOfWar(own.getOwner());
            if (fog != null && !fog.isVisible(c)) return false;
        }
        return true;
    }

    private static float getEdgeDistance(WeaponAPI w, ShipAPI t) {
        if (w == null || t == null || w.getLocation() == null || t.getLocation() == null) return Float.MAX_VALUE;
        return Math.max(0f, MathUtils.getDistance(w.getLocation(), t.getLocation()) - t.getCollisionRadius());
    }

    static boolean isBlockedByFriendlyFire(CombatEngineAPI engine, ShipAPI ship, WeaponAPI weapon, ShipAPI target) {
        if (engine == null || ship == null || weapon == null || target == null) return false;
        CollisionClass cc = weapon.getProjectileCollisionClass();
        if (cc != CollisionClass.MISSILE_FF && cc != CollisionClass.PROJECTILE_FF
                && cc != CollisionClass.HITS_SHIPS_ONLY_FF) return false;
        Vector2f origin = (weapon.getFirePoint(0) != null) ? weapon.getFirePoint(0) : weapon.getLocation();
        if (origin == null || target.getLocation() == null) return false;
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty()) return false;
        float checkDist = Math.min(Math.max(0f, weapon.getRange()),
                Math.max(0f, MathUtils.getDistance(origin, target.getLocation()) - target.getCollisionRadius()));
        if (checkDist <= 1f) return false;

        double rad = Math.toRadians(weapon.getCurrAngle());
        float dirX = (float) Math.cos(rad), dirY = (float) Math.sin(rad);
        int owner = ship.getOwner();
        for (int i = 0, n = ships.size(); i < n; i++) {
            ShipAPI o = ships.get(i);
            if (o == null || o == ship || o.getOwner() != owner || o.isFighter()
                    || (!o.isAlive() && !o.isHulk()) || o.getLocation() == null) continue;
            float dx = o.getLocation().x - origin.x, dy = o.getLocation().y - origin.y;
            float along = dx * dirX + dy * dirY, r = o.getCollisionRadius();
            if (along < -r || along > checkDist + r) continue;
            float cl = Math.max(0f, Math.min(checkDist, along));
            float ox = o.getLocation().x - (origin.x + dirX * cl);
            float oy = o.getLocation().y - (origin.y + dirY * cl);
            float clearR = r + 16f;
            if (ox * ox + oy * oy <= clearR * clearR) return true;
        }
        return false;
    }
}
