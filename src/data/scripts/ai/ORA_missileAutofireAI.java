package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_missileDiscipline.GuidanceClass;
import data.scripts.ai.ORA_missileDiscipline.MissileRole;
import data.scripts.ai.ORA_missileDiscipline.WeaponProfile;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * AutofireAIPlugin for non-exempt missile/orb launchers on ORA hulls.
 * Zero per-frame heap allocations, live MissileSpecAPI speed lead, friendly-fire line check,
 * two-tier discipline-aware target selection, and synchronous delegation to ORA_missileDiscipline.
 */
public final class ORA_missileAutofireAI implements AutofireAIPlugin {

    private final WeaponAPI weapon;
    private final Vector2f aimPoint = new Vector2f();
    private final Vector2f scratchLead = new Vector2f();
    private final IntervalUtil scanTimer = new IntervalUtil(0.12f, 0.20f);
    private ShipAPI target;
    private ShipAPI playerLockedTarget;
    private boolean hasAimPoint;
    private boolean scanInitialized;

    public ORA_missileAutofireAI(WeaponAPI weapon) {
        this.weapon = weapon;
    }

    private float resolveMissileSpeed(GuidanceClass g) {
        float speed = ORA_missileSpecClassifier.effectiveMissileMaxSpeed(
                weapon, ORA_missileSpecClassifier.getMissileSpec(weapon));
        if (speed <= 1f) speed = (weapon != null) ? weapon.getProjectileSpeed() : 0f;
        if (speed <= 1f) speed = 500f;
        // MIRV carriers like sabot/sabotpod have slow carrier maxSpeed (<=200) before splitting;
        // floor effective lead speed so narrow-arc turrets do not lock out past their arc limit.
        if (g == GuidanceClass.POORLY_GUIDED && speed <= 200f) {
            speed = Math.max(speed, 450f);
        }
        return speed;
    }

    private static boolean computeLeadAim(Vector2f muzzle, float speed, GuidanceClass g, ShipAPI c, Vector2f out) {
        if (muzzle == null || c == null || c.getLocation() == null) return false;
        Vector2f intercept = AIUtils.getBestInterceptPoint(muzzle, speed, c.getLocation(), c.getVelocity());
        if (intercept != null) {
            if (g == GuidanceClass.POORLY_GUIDED) {
                float tgtAng = VectorUtils.getAngle(muzzle, c.getLocation());
                float leadAng = VectorUtils.getAngle(muzzle, intercept);
                float delta = MathUtils.getShortestRotation(tgtAng, leadAng);
                if (Math.abs(delta) > 20f) {
                    float clampedAng = tgtAng + Math.copySign(20f, delta);
                    float dist = MathUtils.getDistance(muzzle, c.getLocation());
                    double rad = Math.toRadians(clampedAng);
                    out.set(muzzle.x + (float) Math.cos(rad) * dist, muzzle.y + (float) Math.sin(rad) * dist);
                    return true;
                }
            }
            out.set(intercept);
            return true;
        }
        if (g != GuidanceClass.UNGUIDED) {
            out.set(c.getLocation());
            return true;
        }
        return false;
    }

    private static boolean isLeadInArc(WeaponAPI w, GuidanceClass g, boolean omni, ShipAPI t, Vector2f leadAim) {
        if (omni) return true;
        if (w == null || w.getLocation() == null || t == null || t.getLocation() == null || leadAim == null) return false;
        float angR = (float) Math.toDegrees(Math.atan2(t.getCollisionRadius(),
                Math.max(100f, MathUtils.getDistance(w.getLocation(), t.getLocation()))));
        float tol = (g == GuidanceClass.UNGUIDED ? 5f : (g == GuidanceClass.POORLY_GUIDED ? 18f : 20f)) + angR;
        return w.distanceFromArc(leadAim) <= tol;
    }

    private WeaponProfile resolveProfile(CombatEngineAPI engine, ORA_missileDiscipline disc) {
        if (disc == null) return null;
        disc.ensureCacheFresh(engine);
        return disc.findCachedProfile(weapon);
    }

    private boolean isOmniArc(WeaponProfile p) {
        return (p != null) ? p.omniArc
                : (weapon.hasAIHint(AIHints.DO_NOT_AIM) || (weapon.getSlot() != null && weapon.getSlot().getArc() >= 359f));
    }

    @Override
    public void advance(float amount) {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null) return;
        ShipAPI ship = weapon.getShip();
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isRetreating()
                || weapon.isDisabled() || weapon.isForceDisabled()) {
            target = null;
            playerLockedTarget = null;
            hasAimPoint = false;
            return;
        }

        boolean playerControlled = ship.getShipAI() == null;
        // Snapshot explicit player R-target BEFORE WeaponGroup.advanceAuto mutates ship.setShipTarget(ai.getTargetShip())
        ShipAPI prevLocked = playerLockedTarget;
        playerLockedTarget = playerControlled ? ship.getShipTarget() : null;

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        WeaponProfile p = resolveProfile(engine, disc);
        GuidanceClass g = (p != null) ? p.guidance : ORA_missileSpecClassifier.classifyGuidance(weapon);
        boolean omni = isOmniArc(p);
        boolean skipPhased = (p == null) || p.role != MissileRole.PRESSURE;
        float effRange = (p != null) ? p.liveEffRange() : Math.max(300f, weapon.getRange());
        float preAimRange = Math.max(effRange, weapon.getRange() + 200f);
        float leadSpeed = resolveMissileSpeed(g);
        float now = engine.getTotalElapsedTime(false);

        Vector2f muzzle = (weapon.getFirePoint(0) != null) ? weapon.getFirePoint(0) : weapon.getLocation();
        scanTimer.advance(amount);
        boolean needRescan = !scanInitialized || scanTimer.intervalElapsed()
                || (playerControlled && playerLockedTarget != prevLocked)
                || !isValidTarget(target, ship, engine, skipPhased)
                || !ORA_missileSpecClassifier.isTargetInArc(weapon, g, omni, target)
                || ORA_missileSpecClassifier.edgeDist(weapon, target) > preAimRange;
        if (needRescan) {
            scanInitialized = true;
            ShipAPI preferred = playerControlled ? playerLockedTarget : ship.getShipTarget();
            target = pickTarget(engine, ship, disc, p, preferred, g, omni, skipPhased,
                    leadSpeed, muzzle, effRange, preAimRange, now, playerControlled);
        }
        if (target == null || target.getLocation() == null || muzzle == null) {
            hasAimPoint = false;
            return;
        }
        hasAimPoint = computeLeadAim(muzzle, leadSpeed, g, target, aimPoint);
    }

    @Override
    public boolean shouldFire() {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null || target == null) return false;
        ShipAPI ship = weapon.getShip();
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isRetreating()
                || ship.isHoldFire() || ship.isHoldFireOneFrame()
                || ship.controlsLocked() || ship.isPhased()
                || ORA_combatAIUtil.isOverloadedOrVenting(ship)) return false;
        if (weapon.isDisabled() || weapon.isForceDisabled() || weapon.isForceNoFireOneFrame()) return false;
        if (weapon.getCooldownRemaining() > 0.05f || (weapon.usesAmmo() && weapon.getAmmo() <= 0)) return false;

        float commitFlux = ORA_missileSpecClassifier.computeCommitFlux(weapon);
        FluxTrackerAPI ft = ship.getFluxTracker();
        if (commitFlux > 0f && ft != null && ft.getMaxFlux() > 0f
                && (ft.getMaxFlux() - ft.getCurrFlux()) < commitFlux) return false;

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        WeaponProfile p = resolveProfile(engine, disc);
        GuidanceClass g = (p != null) ? p.guidance : ORA_missileSpecClassifier.classifyGuidance(weapon);
        boolean omni = isOmniArc(p);
        boolean skipPhased = (p == null) || p.role != MissileRole.PRESSURE;

        if (!isValidTarget(target, ship, engine, skipPhased)) return false;
        if (!ORA_missileSpecClassifier.isTargetInArc(weapon, g, omni, target)) return false;
        if (g == GuidanceClass.UNGUIDED && !hasAimPoint) return false;
        if (!ORA_missileSpecClassifier.isBarrelAligned(weapon, g, hasAimPoint ? aimPoint : null, target)) return false;
        if (isBlockedByFriendlyFire(engine, ship, weapon, target)) return false;

        if (ship.getShipAI() == null) {
            if (commitFlux > 0f && ft != null && ft.getMaxFlux() > 0f
                    && (ft.getCurrFlux() + commitFlux) > ft.getMaxFlux() * 0.94f) {
                return false;
            }
            if ((playerLockedTarget != null && target == playerLockedTarget) || !weapon.usesAmmo()) {
                return ORA_missileSpecClassifier.edgeDist(weapon, target) <= Math.max(300f, weapon.getRange());
            }
        }

        if (disc != null) {
            return disc.authorizeAutofireShot(engine, weapon, target, engine.getTotalElapsedTime(false), null);
        }
        return ORA_missileSpecClassifier.edgeDist(weapon, target) <= Math.max(300f, weapon.getRange());
    }

    @Override
    public void forceOff() { target = null; playerLockedTarget = null; hasAimPoint = false; }

    @Override
    public Vector2f getTarget() { return hasAimPoint ? aimPoint : null; }

    @Override
    public ShipAPI getTargetShip() { return target; }

    @Override
    public WeaponAPI getWeapon() { return weapon; }

    @Override
    public MissileAPI getTargetMissile() { return null; }

    private ShipAPI pickTarget(CombatEngineAPI engine, ShipAPI ship, ORA_missileDiscipline disc, WeaponProfile p,
            ShipAPI preferred, GuidanceClass g, boolean omni, boolean skipPhased, float leadSpeed, Vector2f muzzle,
            float effRange, float preAimRange, float now, boolean playerControlled) {
        float tier1MaxRange = Math.max(effRange * 1.08f, Math.max(300f, weapon.getRange()));
        boolean doNotAim = weapon.hasAIHint(AIHints.DO_NOT_AIM);

        // Fast-path: player's explicit R-locked target or AI preferred target if immediately fireable (Tier 1)
        if (isValidTarget(preferred, ship, engine, skipPhased)
                && ORA_missileSpecClassifier.isTargetInArc(weapon, g, omni, preferred)) {
            float pd = ORA_missileSpecClassifier.edgeDist(weapon, preferred);
            float prefLimit = playerControlled ? Math.max(300f, weapon.getRange()) : tier1MaxRange;
            if (pd <= prefLimit && muzzle != null && computeLeadAim(muzzle, leadSpeed, g, preferred, scratchLead)
                    && isLeadInArc(weapon, g, omni, preferred, scratchLead)) {
                float checkAng = (omni || doNotAim) ? weapon.getCurrAngle() : VectorUtils.getAngle(muzzle, scratchLead);
                if (!isBlockedByFriendlyFire(engine, ship, weapon, preferred, checkAng)
                        && (playerControlled || disc == null || disc.wouldPassWindow(engine, weapon, preferred, now))) {
                    return preferred;
                }
            }
        }

        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty() || weapon.getLocation() == null) return null;

        boolean prioritizeBigVuln = p != null
                && (p.role == MissileRole.STRIKE_FINISHER || p.role == MissileRole.ARMOR_BREAKER);
        ShipAPI bestT1 = null, bestT1Ignored = null;
        float bestT1Score = -Float.MAX_VALUE, bestT1IgnoredScore = -Float.MAX_VALUE;
        ShipAPI bestT2 = null, bestT2Ignored = null;
        float bestT2Dist = Float.MAX_VALUE, bestT2IgnoredDist = Float.MAX_VALUE;

        for (int i = 0, n = ships.size(); i < n; i++) {
            ShipAPI c = ships.get(i);
            if (!isValidTarget(c, ship, engine, skipPhased)) continue;
            if (!ORA_missileSpecClassifier.isTargetInArc(weapon, g, omni, c)) continue;
            float d = ORA_missileSpecClassifier.edgeDist(weapon, c);
            if (d > preAimRange) continue;

            boolean ignored = c.isBeingIgnored(false);
            if (!ignored && d < bestT2Dist) { bestT2Dist = d; bestT2 = c; }
            if (d < bestT2IgnoredDist) { bestT2IgnoredDist = d; bestT2Ignored = c; }

            if (d > tier1MaxRange || muzzle == null) continue;
            if (!computeLeadAim(muzzle, leadSpeed, g, c, scratchLead)) continue;
            if (!isLeadInArc(weapon, g, omni, c, scratchLead)) continue;
            float checkAng = (omni || doNotAim) ? weapon.getCurrAngle() : VectorUtils.getAngle(muzzle, scratchLead);
            if (isBlockedByFriendlyFire(engine, ship, weapon, c, checkAng)) continue;
            if (disc != null && !disc.wouldPassWindow(engine, weapon, c, now)) continue;

            float score = scoreCandidate(c, preferred, d, prioritizeBigVuln);
            if (!ignored && score > bestT1Score) { bestT1Score = score; bestT1 = c; }
            if (score > bestT1IgnoredScore) { bestT1IgnoredScore = score; bestT1Ignored = c; }
        }

        if (bestT1 != null) return bestT1;
        if (bestT1Ignored != null) return bestT1Ignored;
        return bestT2 != null ? bestT2 : bestT2Ignored;
    }

    private static float scoreCandidate(ShipAPI c, ShipAPI preferred, float dist, boolean prioritizeBigVuln) {
        float score = -dist;
        if (c == preferred) score += 2000f;
        if (!prioritizeBigVuln) return score;
        if (c.isCapital()) score += 900f;
        else if (c.isCruiser()) score += 600f;
        else if (c.isDestroyer()) score += 300f;
        if (ORA_combatAIUtil.isOverloadedOrVenting(c)) score += 800f;
        else if (!ORA_combatAIUtil.hasShield(c) || !c.getShield().isOn()) score += 450f;
        else score += ORA_combatAIUtil.fluxLevel(c) * 350f;
        return score;
    }

    private static boolean isValidTarget(ShipAPI c, ShipAPI own, CombatEngineAPI engine, boolean skipPhased) {
        if (c == null || c == own || c.getOwner() == own.getOwner() || c.getOwner() == 100
                || !engine.isEntityInPlay(c)
                || !ORA_missileSpecClassifier.isValidTarget(c, skipPhased)) return false;
        if (!own.isDrone()) {
            FogOfWarAPI fog = engine.getFogOfWar(own.getOwner());
            if (fog != null && !fog.isVisible(c)) return false;
        }
        return true;
    }

    static boolean isBlockedByFriendlyFire(CombatEngineAPI engine, ShipAPI ship, WeaponAPI weapon, ShipAPI target) {
        return weapon != null && isBlockedByFriendlyFire(engine, ship, weapon, target, weapon.getCurrAngle());
    }

    private static boolean isBlockedByFriendlyFire(CombatEngineAPI engine, ShipAPI ship, WeaponAPI weapon,
            ShipAPI target, float fireAngle) {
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

        double rad = Math.toRadians(fireAngle);
        float dirX = (float) Math.cos(rad), dirY = (float) Math.sin(rad);
        int owner = ship.getOwner();
        for (int i = 0, n = ships.size(); i < n; i++) {
            ShipAPI o = ships.get(i);
            if (o == null || o == ship || o == target || o.isFighter() || o.isPhased()
                    || o.getCollisionClass() == CollisionClass.NONE || o.getLocation() == null) continue;
            boolean solidHulk = o.isHulk();
            if (!solidHulk && (!o.isAlive() || o.getOwner() != owner)) continue;
            float dx = o.getLocation().x - origin.x, dy = o.getLocation().y - origin.y;
            float along = dx * dirX + dy * dirY, r = o.getCollisionRadius();
            if (along <= 0f || along > checkDist + r) continue;
            float cl = Math.max(0f, Math.min(checkDist, along));
            float ox = o.getLocation().x - (origin.x + dirX * cl);
            float oy = o.getLocation().y - (origin.y + dirY * cl);
            float clearR = r + 16f;
            if (ox * ox + oy * oy <= clearR * clearR) return true;
        }
        return false;
    }
}
