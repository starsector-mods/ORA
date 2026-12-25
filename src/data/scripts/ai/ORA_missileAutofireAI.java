package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.loading.MissileSpecAPI;
import data.scripts.ai.ORA_missileDiscipline.GuidanceClass;
import data.scripts.ai.ORA_missileDiscipline.MissileRole;
import data.scripts.ai.ORA_missileDiscipline.WeaponProfile;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AutofireAIPlugin for non-exempt missile/orb launchers on non-fighter ORA hulls.
 *
 * Replaces vanilla com.fs.starfarer.combat.ai.P to eliminate:
 * - USE_LESS_VS_SHIELDS + !usesAmmo() permanent shield lockouts and frigate exclusions.
 * - Ballistic-lead vs narrow-arc (e.g., 30-deg WS0001 on ora_elevation) stalls on slow homing orbs.
 * - Multi-hundred-ms IntervalTracker acquisition penalties on forceOff() when groups toggle.
 *
 * Under AI control (ship.getShipAI() != null), delegates firing authorization synchronously
 * to ORA_missileDiscipline.authorizeAutofireShot(weapon, target, now).
 * Under manual player autofire (ship.getShipAI() == null), performs readiness, Fog-of-War,
 * slot-arc, range, unguided intercept/barrel-alignment, and friendly-fire checks directly.
 */
public final class ORA_missileAutofireAI implements AutofireAIPlugin {

    private final WeaponAPI weapon;
    private final Vector2f aimPoint = new Vector2f();

    private ShipAPI target = null;
    private boolean hasAimPoint = false;

    private boolean specInitialized = false;
    private GuidanceClass fallbackGuidance = GuidanceClass.GUIDED;
    private boolean fallbackOmniArc = false;
    private boolean fallbackSkipPhased = true;
    private float fallbackBaseEffectiveRange = 0f;
    private float fallbackCachedRawRange = 0f;

    public ORA_missileAutofireAI(WeaponAPI weapon) {
        this.weapon = weapon;
        ensureSpecInitialized();
    }

    private void ensureSpecInitialized() {
        if (specInitialized || weapon == null || weapon.getSpec() == null) {
            return;
        }
        specInitialized = true;
        fallbackGuidance = ORA_missileDiscipline.classifyGuidanceForWeapon(weapon);
        fallbackOmniArc = weapon.hasAIHint(AIHints.DO_NOT_AIM)
                || (weapon.getSlot() != null && weapon.getSlot().getArc() >= 359f);
        MissileRole role = ORA_missileDiscipline.classifyWeaponRole(weapon);
        fallbackSkipPhased = (role != MissileRole.PRESSURE_SUPPRESSION);
        fallbackCachedRawRange = Math.max(300f, weapon.getRange());
        float eff = ORA_missileDiscipline.computeEffectiveRange(weapon);
        fallbackBaseEffectiveRange = (eff > 0f) ? eff : fallbackCachedRawRange;
    }

    private float getFallbackLiveEffectiveRange() {
        ensureSpecInitialized();
        float liveRaw = weapon.getRange();
        if (liveRaw <= 0f || fallbackCachedRawRange <= 0f || Math.abs(liveRaw - fallbackCachedRawRange) < 1f) {
            return fallbackBaseEffectiveRange > 0f ? fallbackBaseEffectiveRange : Math.max(300f, liveRaw);
        }
        return Math.max(300f, fallbackBaseEffectiveRange * (liveRaw / fallbackCachedRawRange));
    }

    private float resolveMissileSpeed() {
        float speed = weapon.getProjectileSpeed();
        if (speed > 1f) {
            return speed;
        }
        if (weapon.getSpec() != null && weapon.getSpec().getProjectileSpec() instanceof MissileSpecAPI) {
            MissileSpecAPI mSpec = (MissileSpecAPI) weapon.getSpec().getProjectileSpec();
            if (mSpec.getHullSpec() != null && mSpec.getHullSpec().getEngineSpec() != null) {
                float mSpeed = mSpec.getHullSpec().getEngineSpec().getMaxSpeed();
                if (mSpeed > 1f) {
                    return mSpeed;
                }
            }
        }
        return 500f;
    }

    @Override
    public void advance(float amount) {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null) {
            return;
        }
        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || weapon.isDisabled() || weapon.isForceDisabled()) {
            target = null;
            hasAimPoint = false;
            return;
        }

        ensureSpecInitialized();
        ORA_missileDiscipline discipline = ORA_missileDiscipline.getForShip(engine, ship);
        WeaponProfile profile = null;
        if (discipline != null) {
            discipline.ensureCacheFresh(engine);
            profile = discipline.findCachedProfile(weapon);
        }

        GuidanceClass guidance = (profile != null) ? profile.guidance : fallbackGuidance;
        boolean omniArc = (profile != null) ? profile.omniArcAllowed : fallbackOmniArc;
        boolean skipPhased = (profile != null) ? (profile.role != MissileRole.PRESSURE_SUPPRESSION) : fallbackSkipPhased;
        float effRange = (profile != null) ? profile.getLiveEffectiveRange() : getFallbackLiveEffectiveRange();
        float preAimRange = Math.max(effRange, weapon.getRange() + 200f);

        ShipAPI chosen = null;
        ShipAPI shipTarget = ship.getShipTarget();
        if (isValidTarget(shipTarget, ship, engine, skipPhased)
                && ORA_missileDiscipline.isTargetInMissileArc(weapon, guidance, omniArc, shipTarget)
                && getEdgeDistance(weapon, shipTarget) <= effRange) {
            chosen = shipTarget;
        }

        if (chosen == null) {
            chosen = findNearestInArcEnemy(engine, ship, guidance, omniArc, skipPhased, effRange);
        }
        if (chosen == null) {
            if (isValidTarget(shipTarget, ship, engine, skipPhased)
                    && ORA_missileDiscipline.isTargetInMissileArc(weapon, guidance, omniArc, shipTarget)
                    && getEdgeDistance(weapon, shipTarget) <= preAimRange) {
                chosen = shipTarget;
            } else {
                chosen = findNearestInArcEnemy(engine, ship, guidance, omniArc, skipPhased, preAimRange);
            }
        }

        target = chosen;
        if (target == null || target.getLocation() == null) {
            hasAimPoint = false;
            return;
        }

        Vector2f muzzle = weapon.getFirePoint(0);
        if (muzzle == null) {
            muzzle = weapon.getLocation();
        }
        if (muzzle == null) {
            hasAimPoint = false;
            return;
        }

        Vector2f intercept = AIUtils.getBestInterceptPoint(
                muzzle,
                resolveMissileSpeed(),
                target.getLocation(),
                target.getVelocity()
        );
        if (intercept != null) {
            aimPoint.set(intercept);
            hasAimPoint = true;
        } else if (guidance != GuidanceClass.UNGUIDED) {
            // Slow guided/poorly-guided projectiles (e.g., 300-350 su/s homing orbs) still home reliably
            // when a faster target makes straight-line ballistic intercept return null.
            aimPoint.set(target.getLocation());
            hasAimPoint = true;
        } else {
            hasAimPoint = false;
        }
    }

    @Override
    public boolean shouldFire() {
        return evaluateShouldFire(true);
    }

    /** Read-only readiness query for ORA_missileDiscipline.enforce() without mutating frame/stagger state. */
    boolean isReadyWithoutReservation() {
        return evaluateShouldFire(false);
    }

    private boolean evaluateShouldFire(boolean reserve) {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused() || weapon == null) {
            return false;
        }
        ShipAPI ship = weapon.getShip();
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || ship.isHoldFire() || ship.isHoldFireOneFrame()
                || ship.controlsLocked() || ship.isPhased()) {
            return false;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return false;
        }
        if (weapon.isDisabled() || weapon.isForceDisabled() || weapon.isForceNoFireOneFrame()) {
            return false;
        }
        if (weapon.getCooldownRemaining() > 0.05f) {
            return false;
        }
        if (weapon.usesAmmo() && weapon.getAmmo() <= 0) {
            return false;
        }
        float fluxCost = weapon.getFluxCostToFire();
        if (fluxCost > 0f && ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f) {
            float avail = ship.getFluxTracker().getMaxFlux() - ship.getFluxTracker().getCurrFlux();
            if (avail < fluxCost) {
                return false;
            }
        }
        if (target == null) {
            return false;
        }

        ensureSpecInitialized();
        ORA_missileDiscipline discipline = (ship.getShipAI() != null)
                ? ORA_missileDiscipline.getForShip(engine, ship)
                : null;
        WeaponProfile profile = null;
        if (discipline != null) {
            discipline.ensureCacheFresh(engine);
            profile = discipline.findCachedProfile(weapon);
        }

        GuidanceClass guidance = (profile != null) ? profile.guidance : fallbackGuidance;
        boolean omniArc = (profile != null) ? profile.omniArcAllowed : fallbackOmniArc;
        boolean skipPhased = (profile != null) ? (profile.role != MissileRole.PRESSURE_SUPPRESSION) : fallbackSkipPhased;
        float effRange = (profile != null) ? profile.getLiveEffectiveRange() : getFallbackLiveEffectiveRange();

        if (!isValidTarget(target, ship, engine, skipPhased)) {
            return false;
        }
        if (!ORA_missileDiscipline.isTargetInMissileArc(weapon, guidance, omniArc, target)) {
            return false;
        }

        if (guidance == GuidanceClass.UNGUIDED) {
            if (!hasAimPoint) {
                return false;
            }
            Vector2f muzzle = weapon.getFirePoint(0);
            if (muzzle == null) {
                muzzle = weapon.getLocation();
            }
            if (muzzle == null || target.getLocation() == null) {
                return false;
            }
            float aimAngle = VectorUtils.getAngle(muzzle, aimPoint);
            float centerDist = Math.max(100f, MathUtils.getDistance(muzzle, target.getLocation()));
            float targetAngRadius = (float) Math.toDegrees(Math.atan2(target.getCollisionRadius(), centerDist));
            float leadSlack = Math.max(5f, Math.min(12f, weapon.getCurrSpread() * 0.5f + 5f));
            if (Math.abs(MathUtils.getShortestRotation(weapon.getCurrAngle(), aimAngle)) > leadSlack + targetAngRadius) {
                return false;
            }
        }

        if (isBlockedByFriendlyFire(engine, ship, weapon, target)) {
            return false;
        }

        if (ship.getShipAI() != null) {
            if (discipline != null) {
                return discipline.authorizeAutofireShot(weapon, target, engine.getTotalElapsedTime(false), reserve);
            }
            return getEdgeDistance(weapon, target) <= effRange;
        }

        // Manual player autofire: enforce range & readiness without P's USE_LESS_VS_SHIELDS / CONSERVE vetoes
        return getEdgeDistance(weapon, target) <= effRange;
    }

    @Override
    public void forceOff() {
        // Clear target without IntervalTracker acquisition delay so group re-toggles reacquire immediately.
        target = null;
        hasAimPoint = false;
    }

    @Override
    public Vector2f getTarget() {
        return hasAimPoint ? aimPoint : null;
    }

    @Override
    public ShipAPI getTargetShip() {
        return target;
    }

    @Override
    public WeaponAPI getWeapon() {
        return weapon;
    }

    @Override
    public MissileAPI getTargetMissile() {
        return null;
    }

    private ShipAPI findNearestInArcEnemy(CombatEngineAPI engine, ShipAPI ship,
            GuidanceClass guidance, boolean omniArc, boolean skipPhased, float maxEdgeRange) {
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty() || weapon.getLocation() == null) {
            return null;
        }
        ShipAPI bestNonIgnored = null;
        float bestNonIgnoredDist = Float.MAX_VALUE;
        ShipAPI bestAny = null;
        float bestAnyDist = Float.MAX_VALUE;

        for (int i = 0; i < ships.size(); i++) {
            ShipAPI candidate = ships.get(i);
            if (!isValidTarget(candidate, ship, engine, skipPhased)) {
                continue;
            }
            if (!ORA_missileDiscipline.isTargetInMissileArc(weapon, guidance, omniArc, candidate)) {
                continue;
            }
            float edgeDist = getEdgeDistance(weapon, candidate);
            if (edgeDist > maxEdgeRange) {
                continue;
            }
            if (!candidate.isBeingIgnored(false)) {
                if (edgeDist < bestNonIgnoredDist) {
                    bestNonIgnoredDist = edgeDist;
                    bestNonIgnored = candidate;
                }
            }
            if (edgeDist < bestAnyDist) {
                bestAnyDist = edgeDist;
                bestAny = candidate;
            }
        }
        return (bestNonIgnored != null) ? bestNonIgnored : bestAny;
    }

    private static boolean isValidTarget(ShipAPI candidate, ShipAPI ownShip,
            CombatEngineAPI engine, boolean skipPhased) {
        if (candidate == null || candidate == ownShip || candidate.getOwner() == ownShip.getOwner()) {
            return false;
        }
        if (candidate.isShuttlePod() || !ORA_missileDiscipline.isValidMissileTarget(candidate, skipPhased)) {
            return false;
        }
        if (!ownShip.isDrone()) {
            FogOfWarAPI fog = engine.getFogOfWar(ownShip.getOwner());
            if (fog != null && !fog.isVisible(candidate)) {
                return false;
            }
        }
        return true;
    }

    private static float getEdgeDistance(WeaponAPI weapon, ShipAPI target) {
        if (weapon == null || target == null || weapon.getLocation() == null || target.getLocation() == null) {
            return Float.MAX_VALUE;
        }
        return Math.max(0f, MathUtils.getDistance(weapon.getLocation(), target.getLocation()) - target.getCollisionRadius());
    }

    static boolean isBlockedByFriendlyFire(CombatEngineAPI engine, ShipAPI ship, WeaponAPI weapon, ShipAPI target) {
        if (engine == null || ship == null || weapon == null || target == null) {
            return false;
        }
        CollisionClass cc = weapon.getProjectileCollisionClass();
        if (cc != CollisionClass.MISSILE_FF
                && cc != CollisionClass.PROJECTILE_FF
                && cc != CollisionClass.HITS_SHIPS_ONLY_FF) {
            return false;
        }
        Vector2f origin = weapon.getFirePoint(0);
        if (origin == null) {
            origin = weapon.getLocation();
        }
        if (origin == null || target.getLocation() == null) {
            return false;
        }
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty()) {
            return false;
        }

        float targetDist = Math.max(0f, MathUtils.getDistance(origin, target.getLocation()) - target.getCollisionRadius());
        float checkDist = Math.min(Math.max(0f, weapon.getRange()), targetDist);
        if (checkDist <= 1f) {
            return false;
        }

        double rad = Math.toRadians(weapon.getCurrAngle());
        float dirX = (float) Math.cos(rad);
        float dirY = (float) Math.sin(rad);
        int owner = ship.getOwner();

        for (int i = 0; i < ships.size(); i++) {
            ShipAPI other = ships.get(i);
            if (other == null || other == ship || other.getOwner() != owner || other.isFighter()) {
                continue;
            }
            if (!other.isAlive() && !other.isHulk()) {
                continue;
            }
            if (other.getLocation() == null) {
                continue;
            }
            float dx = other.getLocation().x - origin.x;
            float dy = other.getLocation().y - origin.y;
            float along = dx * dirX + dy * dirY;
            float otherR = other.getCollisionRadius();
            if (along < -otherR || along > checkDist + otherR) {
                continue;
            }
            float clampedAlong = Math.max(0f, Math.min(checkDist, along));
            float closestX = origin.x + dirX * clampedAlong;
            float closestY = origin.y + dirY * clampedAlong;
            float offX = other.getLocation().x - closestX;
            float offY = other.getLocation().y - closestY;
            float clearR = otherR + 16f;
            if (offX * offX + offY * offY <= clearR * clearR) {
                return true;
            }
        }
        return false;
    }
}
