package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.loading.MissileSpecAPI;
import com.fs.starfarer.api.loading.ProjectileWeaponSpecAPI;
import com.fs.starfarer.api.loading.WeaponGroupType;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Generalized, spec-driven per-frame missile and launcher fire discipline for ORA ships.
 *
 * Policy split grounded in Starsector 0.98.5a bytecode:
 * - Autofire groups (combat.ai.P): vanilla has zero DamageType, target-flux,
 *   overload/vent, armor-grid, conserve-hint, or in-flight overkill checks and never
 *   emits SELECT_GROUP. Enforce full spec-driven discipline (anti-fighter, arc, own-flux,
 *   effective range, in-flight cap, salvo stagger, concurrency, and TargetShieldState/flux
 *   windows).
 * - Manual groups (AttackAIModule): vanilla already runs full shield/flux/armor-grid/
 *   conserve scoring and emits one-shot SELECT_GROUP commands. Enforce only what
 *   AttackAIModule lacks (anti-fighter, broadside arc guard, own-flux safety, in-flight
 *   cap, effective range, salvo stagger, per-frame concurrency, plus scarce kinetic vs
 *   shieldless hull guard) without second-guessing vanilla shield/flux timing or touching
 *   SELECT_GROUP.
 *
 * Performance design for large battles:
 * - Caches per-ship gated WeaponProfile arrays rebuilt only when
 *   ship.getAllWeapons().size() changes (zero per-frame HashMap/JSON/String allocations).
 * - Ships with zero gated launchers fast-return in O(1) without touching engine.getMissiles().
 * - Shares a single per-frame in-flight missile index on CombatEngineAPI.getCustomData()
 *   so engine.getMissiles() is iterated at most once per frame across all ORA ships (O(M)).
 */
public final class ORA_missileDiscipline {

    enum MissileRole {
        NONE,
        SHIELD_BREAKER,
        ARMOR_BREAKER,
        STRIKE_FINISHER,
        PRESSURE_SUPPRESSION,
        LONG_RANGE_HARASS,
        EMP_FLANKER,
        GENERAL_MISSILE
    }

    enum GuidanceClass {
        UNGUIDED,
        POORLY_GUIDED,
        GUIDED
    }

    enum AmmoEconomy {
        FINITE_SCARCE,
        HIGH_CAPACITY,
        UNLIMITED_OR_FAST_REGEN
    }

    enum TargetShieldState {
        NO_SHIELD,
        OVERLOADED_OR_VENTING,
        SHIELD_DOWN,
        SHIELD_ACTIVE
    }

    static final class WeaponProfile {
        final WeaponAPI weapon;
        final String id;
        final MissileRole role;
        final GuidanceClass guidance;
        final AmmoEconomy economy;
        final boolean usesAmmo;
        final boolean guidedDoNotAim;
        final boolean omniArcAllowed;
        final float maxTurnRate;
        final int burstSize;
        final int salvoProjectiles;
        final float cachedRawRange;
        final float baseEffectiveRange;
        final float baseCloseRange;
        final float fluxCost;
        final float baseCooldown;
        final boolean heavyAlpha;
        final boolean doNotConserve;
        final boolean useVsFrigates;
        final boolean fireWhenInefficient;

        int prevAmmo;
        float prevCd;
        boolean inBurstPrev;
        boolean prevFiring;
        boolean authorizedThisFrame;
        boolean staggerStampedForShot;

        WeaponProfile(WeaponAPI weapon, String id, MissileRole role, GuidanceClass guidance,
                AmmoEconomy economy, boolean usesAmmo, boolean guidedDoNotAim,
                boolean omniArcAllowed, float maxTurnRate, int burstSize,
                int salvoProjectiles, float cachedRawRange, float baseEffectiveRange,
                float baseCloseRange, float fluxCost, float baseCooldown, boolean heavyAlpha,
                boolean doNotConserve, boolean useVsFrigates, boolean fireWhenInefficient) {
            this.weapon = weapon;
            this.id = id;
            this.role = role;
            this.guidance = guidance;
            this.economy = economy;
            this.usesAmmo = usesAmmo;
            this.guidedDoNotAim = guidedDoNotAim;
            this.omniArcAllowed = omniArcAllowed;
            this.maxTurnRate = maxTurnRate;
            this.burstSize = burstSize;
            this.salvoProjectiles = salvoProjectiles;
            this.cachedRawRange = cachedRawRange;
            this.baseEffectiveRange = baseEffectiveRange;
            this.baseCloseRange = baseCloseRange;
            this.fluxCost = fluxCost;
            this.baseCooldown = baseCooldown;
            this.heavyAlpha = heavyAlpha;
            this.doNotConserve = doNotConserve;
            this.useVsFrigates = useVsFrigates;
            this.fireWhenInefficient = fireWhenInefficient;
            this.prevAmmo = usesAmmo ? weapon.getAmmo() : -1;
            this.prevCd = usesAmmo ? -1f : weapon.getCooldownRemaining();
            this.inBurstPrev = weapon.isInBurst();
            this.prevFiring = weapon.isFiring();
        }

        float getLiveEffectiveRange() {
            float liveRaw = weapon.getRange();
            if (liveRaw <= 0f || cachedRawRange <= 0f || Math.abs(liveRaw - cachedRawRange) < 1f) {
                return baseEffectiveRange;
            }
            return Math.max(300f, baseEffectiveRange * (liveRaw / cachedRawRange));
        }

        float getLiveCloseRange() {
            return Math.min(getLiveEffectiveRange() * 0.72f, 750f);
        }
    }

    private static final int ROLE_COUNT = MissileRole.values().length;
    private static final float LAST_STAND_HULL = 0.35f;
    private static final String INDEX_KEY = "ORA_missile_discipline_index";
    private static final WeaponProfile[] EMPTY_PROFILES = new WeaponProfile[0];

    /**
     * Per-engine single-pass in-flight missile index stored in engine.getCustomData().
     */
    private static final class SharedMissileIndex {
        float lastIndexedTime = -1f;
        final IdentityHashMap<ShipAPI, int[]> countsByShip = new IdentityHashMap<>(64);
        final IdentityHashMap<WeaponAPI, MissileRole> weaponRoleCache = new IdentityHashMap<>(128);
        final ArrayList<ShipAPI> trackedShips = new ArrayList<>(64);
        final ArrayList<int[]> arrayPool = new ArrayList<>(32);
        final int[] emptyCounts = new int[ROLE_COUNT];

        int[] registerShip(ShipAPI ship) {
            int[] existing = countsByShip.get(ship);
            if (existing != null) {
                return existing;
            }
            int[] counts = arrayPool.isEmpty() ? new int[ROLE_COUNT] : arrayPool.remove(arrayPool.size() - 1);
            Arrays.fill(counts, 0);
            countsByShip.put(ship, counts);
            trackedShips.add(ship);
            return counts;
        }

        void removeShip(ShipAPI ship) {
            int[] removed = countsByShip.remove(ship);
            if (removed == null) {
                return;
            }
            for (int i = trackedShips.size() - 1; i >= 0; i--) {
                if (trackedShips.get(i) == ship) {
                    int last = trackedShips.size() - 1;
                    trackedShips.set(i, trackedShips.get(last));
                    trackedShips.remove(last);
                    break;
                }
            }
            releaseShipWeapons(ship);
            Arrays.fill(removed, 0);
            arrayPool.add(removed);
        }

        private void releaseShipWeapons(ShipAPI ship) {
            if (ship == null) {
                return;
            }
            List<WeaponAPI> weapons = ship.getAllWeapons();
            if (weapons == null) {
                return;
            }
            for (int i = 0; i < weapons.size(); i++) {
                weaponRoleCache.remove(weapons.get(i));
            }
        }

        int[] getCountsForShip(CombatEngineAPI engine, ShipAPI ship, float now) {
            int[] ownCounts = registerShip(ship);
            if (lastIndexedTime == now) {
                return ownCounts;
            }
            lastIndexedTime = now;

            // Reset live counters and prune dead/hulk/expired ships in one pass
            for (int i = trackedShips.size() - 1; i >= 0; i--) {
                ShipAPI s = trackedShips.get(i);
                if (s == null || !s.isAlive() || s.isHulk() || s.isExpired()) {
                    int[] arr = countsByShip.remove(s);
                    int last = trackedShips.size() - 1;
                    trackedShips.set(i, trackedShips.get(last));
                    trackedShips.remove(last);
                    if (s != null) {
                        releaseShipWeapons(s);
                    }
                    if (arr != null) {
                        Arrays.fill(arr, 0);
                        arrayPool.add(arr);
                    }
                } else {
                    int[] arr = countsByShip.get(s);
                    if (arr != null) {
                        Arrays.fill(arr, 0);
                    }
                }
            }

            List<MissileAPI> missiles = engine.getMissiles();
            if (missiles != null && !missiles.isEmpty()) {
                for (int i = 0; i < missiles.size(); i++) {
                    MissileAPI m = missiles.get(i);
                    if (m == null || m.isFizzling() || m.isFading() || m.isExpired()) {
                        continue;
                    }
                    ShipAPI src = m.getSource();
                    int[] counts = countsByShip.get(src);
                    if (counts == null) {
                        continue;
                    }
                    MissileRole r;
                    WeaponAPI srcWep = m.getWeapon();
                    if (srcWep != null) {
                        r = weaponRoleCache.get(srcWep);
                        if (r == null) {
                            r = classifyWeaponRole(srcWep);
                            weaponRoleCache.put(srcWep, r);
                        }
                    } else {
                        // Split submunitions without a weapon back-reference: infer from damage/EMP
                        DamageType dt = m.getDamageType();
                        if (dt == DamageType.KINETIC) {
                            r = MissileRole.SHIELD_BREAKER;
                        } else if (m.getEmpAmount() >= 300f && m.getEmpAmount() > m.getDamageAmount()) {
                            r = MissileRole.EMP_FLANKER;
                        } else if (dt == DamageType.HIGH_EXPLOSIVE) {
                            r = MissileRole.STRIKE_FINISHER;
                        } else if (dt == DamageType.ENERGY || dt == DamageType.FRAGMENTATION) {
                            r = MissileRole.GENERAL_MISSILE;
                        } else {
                            r = MissileRole.NONE;
                        }
                    }
                    if (r != MissileRole.NONE) {
                        counts[r.ordinal()]++;
                    }
                }
            }

            int[] refreshed = countsByShip.get(ship);
            return refreshed != null ? refreshed : emptyCounts;
        }
    }

    private final ShipAPI ship;

    // Flat per-ship cached weapon profiles (rebuilt only when ship.getAllWeapons().size() changes)
    private int cachedWeaponListSize = -1;
    private WeaponProfile[] profiles = EMPTY_PROFILES;

    // Flat per-role salvo pacing, commit latch, launcher counts & concurrency counters
    private final float[] roleNextFireTime = new float[ROLE_COUNT];
    private final float[] roleCommitUntil = new float[ROLE_COUNT];
    private final int[] roleLauncherCount = new int[ROLE_COUNT];
    private final int[] unblockedThisFrame = new int[ROLE_COUNT];
    private final boolean[] roleStaggerStampedThisFrame = new boolean[ROLE_COUNT];
    private float lastAuthFrameTime = Float.NaN;
    private float lastEnforceFrameTime = Float.NaN;
    private int[] cachedInFlightCounts = null;
    // Pure-missile groups temporarily switched to autofire while under AI/autopilot control
    // so AttackAIModule never cycles SELECT_GROUP between kinetic/missile groups; restored on manual control
    private final ArrayList<WeaponGroupAPI> autoToggledGroups = new ArrayList<>(4);
    private boolean missileGroupsSynced = false;

    ORA_missileDiscipline(ShipAPI ship) {
        this.ship = ship;
        Arrays.fill(roleNextFireTime, -1f);
        Arrays.fill(roleCommitUntil, -1f);
    }

    static ORA_missileDiscipline getForShip(CombatEngineAPI engine, ShipAPI ship) {
        return ORA_broadsideShipAI.getOrCreateDiscipline(engine, ship);
    }

    static void removeShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) {
            return;
        }
        Object existing = engine.getCustomData().get(INDEX_KEY);
        if (existing instanceof SharedMissileIndex) {
            ((SharedMissileIndex) existing).removeShip(ship);
        }
    }

    private static SharedMissileIndex getOrCreateIndex(CombatEngineAPI engine) {
        Object existing = engine.getCustomData().get(INDEX_KEY);
        if (existing instanceof SharedMissileIndex) {
            return (SharedMissileIndex) existing;
        }
        SharedMissileIndex index = new SharedMissileIndex();
        engine.getCustomData().put(INDEX_KEY, index);
        return index;
    }

    void ensureCacheFresh(CombatEngineAPI engine) {
        List<WeaponAPI> allWeapons = ship.getAllWeapons();
        int currSize = (allWeapons != null) ? allWeapons.size() : 0;
        if (currSize != cachedWeaponListSize) {
            rebuildWeaponCache(engine, allWeapons, currSize);
            missileGroupsSynced = false;
        }
    }

    /**
     * Keeps pure WeaponType.MISSILE disciplined groups on autofire so AutofireManagerV2's
     * 0.4-0.7s toggleOff() sweep never strands missiles in manual mode, while syncing
     * WeaponType.ENERGY launcher groups (ora_invocation, ora_calling) only once when
     * flux flags permit and never overriding AutofireManagerV2 flux throttling.
     */
    private void syncPureMissileGroupsToAutofire() {
        List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
        if (groups == null || groups.isEmpty()) {
            missileGroupsSynced = true;
            return;
        }
        ShipwideAIFlags flags = (ship.getShipAI() != null) ? ship.getShipAI().getAIFlags() : null;
        boolean fluxRestricted = flags != null
                && (flags.hasFlag(AIFlags.DO_NOT_USE_FLUX)
                || flags.hasFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS));

        for (int i = 0; i < groups.size(); i++) {
            WeaponGroupAPI grp = groups.get(i);
            if (grp == null || grp.isAutofiring()) {
                continue;
            }
            List<WeaponAPI> grpWeapons = grp.getWeaponsCopy();
            if (grpWeapons == null || grpWeapons.isEmpty()) {
                continue;
            }
            int disciplinedCount = 0;
            boolean pureDisciplined = true;
            boolean allPureMissileType = true;
            for (int wi = 0; wi < grpWeapons.size(); wi++) {
                WeaponAPI w = grpWeapons.get(wi);
                if (w == null || w.isDecorative()) {
                    continue;
                }
                WeaponProfile p = findCachedProfile(w);
                if (p == null) {
                    pureDisciplined = false;
                    break;
                }
                if (w.getType() != WeaponType.MISSILE) {
                    allPureMissileType = false;
                }
                disciplinedCount++;
            }
            if (!pureDisciplined || disciplinedCount == 0) {
                continue;
            }
            if (allPureMissileType) {
                grp.toggleOn();
                if (!autoToggledGroups.contains(grp)) {
                    autoToggledGroups.add(grp);
                }
            } else if (!missileGroupsSynced && !fluxRestricted) {
                grp.toggleOn();
                if (!autoToggledGroups.contains(grp)) {
                    autoToggledGroups.add(grp);
                }
            }
        }
        if (!fluxRestricted) {
            missileGroupsSynced = true;
        }
    }

    /** Restores any missile groups auto-toggled for AI control when the player takes manual control. */
    void restoreAutoToggledGroups() {
        for (int i = 0; i < autoToggledGroups.size(); i++) {
            WeaponGroupAPI grp = autoToggledGroups.get(i);
            if (grp != null && grp.isAutofiring()) {
                grp.toggleOff();
            }
        }
        autoToggledGroups.clear();
        missileGroupsSynced = false;
        lastAuthFrameTime = Float.NaN;
        lastEnforceFrameTime = Float.NaN;
        cachedInFlightCounts = null;
        Arrays.fill(roleCommitUntil, -1f);
    }

    private void beginFrameIfNeeded(CombatEngineAPI engine, float now) {
        boolean newFrame = Float.isNaN(lastAuthFrameTime)
                || Float.compare(lastAuthFrameTime, now) != 0
                || Float.compare(lastEnforceFrameTime, now) == 0;
        if (!newFrame) {
            ensureCacheFresh(engine);
            return;
        }
        lastAuthFrameTime = now;
        lastEnforceFrameTime = Float.NaN;
        ensureCacheFresh(engine);
        Arrays.fill(unblockedThisFrame, 0);
        Arrays.fill(roleStaggerStampedThisFrame, false);
        for (int i = 0; i < profiles.length; i++) {
            profiles[i].authorizedThisFrame = false;
        }
        if (engine != null && profiles.length > 0) {
            cachedInFlightCounts = getOrCreateIndex(engine).getCountsForShip(engine, ship, now);
        } else {
            cachedInFlightCounts = null;
        }
    }

    boolean authorizeAutofireShot(WeaponAPI w, ShipAPI target, float now) {
        return authorizeAutofireShot(w, target, now, true);
    }

    /**
     * Synchronous per-frame firing authorization called by ORA_missileAutofireAI.shouldFire()
     * during WeaponGroup.advanceAuto() (which runs before HullModEffect.advanceInCombat() -> enforce()).
     * When reserve=true, reserves concurrency and stagger synchronously so sibling launchers never
     * pile onto the same frame; when reserve=false (read-only query), performs all checks without
     * mutating frame/stagger counters.
     */
    boolean authorizeAutofireShot(WeaponAPI w, ShipAPI target, float now, boolean reserve) {
        if (w == null || w.isDisabled() || w.getSpec() == null || w.getSlot() == null) {
            return false;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) {
            return false;
        }
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()) {
            return false;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return false;
        }

        beginFrameIfNeeded(engine, now);
        if (profiles.length == 0) {
            return false;
        }
        WeaponProfile p = findCachedProfile(w);
        if (p == null) {
            return false;
        }
        if (p.authorizedThisFrame) {
            return true;
        }

        boolean lastStand = ship.getHullLevel() < LAST_STAND_HULL;
        if (lastStand) {
            if (p.usesAmmo && w.getAmmo() <= 0) {
                return false;
            }
            if (!isValidMissileTarget(target, p.role != MissileRole.PRESSURE_SUPPRESSION)) {
                return false;
            }
            if (w.getLocation() == null || target.getLocation() == null) {
                return false;
            }
            float edgeDist = Math.max(0f,
                    MathUtils.getDistance(w.getLocation(), target.getLocation()) - target.getCollisionRadius());
            if (edgeDist > w.getRange()) {
                return false;
            }
            if (reserve) {
                p.authorizedThisFrame = true;
            }
            return true;
        }

        if (p.usesAmmo && w.getAmmo() <= 0) {
            return false;
        }
        if (w.getCooldownRemaining() > 0.05f) {
            return false;
        }
        if (w.isInBurst() || (w.isFiring() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) {
            if (reserve) {
                p.authorizedThisFrame = true;
            }
            return true;
        }

        int roleIdx = p.role.ordinal();
        if (now < roleNextFireTime[roleIdx]) {
            return false;
        }
        int maxConcurrent = getMaxLaunchersPerFrame(p, target, roleLauncherCount[roleIdx]);
        if (unblockedThisFrame[roleIdx] >= maxConcurrent) {
            return false;
        }

        int inFlight = (cachedInFlightCounts != null) ? cachedInFlightCounts[roleIdx] : 0;
        boolean committed = now < roleCommitUntil[roleIdx];
        if (!canProfileFireNow(p, w, true, target, inFlight, roleLauncherCount[roleIdx], committed)) {
            return false;
        }

        if (!reserve) {
            return true;
        }

        unblockedThisFrame[roleIdx]++;
        p.authorizedThisFrame = true;

        float stagger = getSalvoStaggerSeconds(p, target, roleLauncherCount[roleIdx]);
        float commitWindow = Math.max(1.5f, stagger + 0.9f);
        if (now + commitWindow > roleCommitUntil[roleIdx]) {
            roleCommitUntil[roleIdx] = now + commitWindow;
        }
        if (unblockedThisFrame[roleIdx] >= maxConcurrent) {
            float nextUntil = now + stagger;
            if (nextUntil > roleNextFireTime[roleIdx]) {
                roleNextFireTime[roleIdx] = nextUntil;
            }
            roleStaggerStampedThisFrame[roleIdx] = true;
            p.staggerStampedForShot = true;
        }
        return true;
    }

    /** Zero-allocation cached lookup for ORA_broadsideManeuver. */
    WeaponProfile findCachedProfile(WeaponAPI w) {
        for (int i = 0; i < profiles.length; i++) {
            if (profiles[i].weapon == w) {
                return profiles[i];
            }
        }
        return null;
    }

    /** Zero-allocation cached max effective missile range across active launchers. */
    float getMaxCachedMissileRange(boolean broadsideOnly) {
        return getMaxCachedMissileRangeInternal(broadsideOnly, false);
    }

    /** Max effective range excluding LONG_RANGE_HARASS (Pilum/LRMs) so mixed carriers don't kite out of mid-range missile range. */
    float getMaxCachedNonLrmMissileRange(boolean broadsideOnly) {
        return getMaxCachedMissileRangeInternal(broadsideOnly, true);
    }

    private float getMaxCachedMissileRangeInternal(boolean broadsideOnly, boolean excludeLrm) {
        float maxRange = 0f;
        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i];
            if (excludeLrm && p.role == MissileRole.LONG_RANGE_HARASS) {
                continue;
            }
            WeaponAPI w = p.weapon;
            if (w == null || w.isDisabled() || w.getSlot() == null) {
                continue;
            }
            if (p.usesAmmo && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) {
                continue;
            }
            if (broadsideOnly) {
                float angle = ORA_broadsideManeuver.normalizeAngle(w.getSlot().getAngle());
                if (Math.abs(angle) < 15f || Math.abs(angle) > 165f) {
                    continue;
                }
            }
            float eff = p.getLiveEffectiveRange();
            if (eff > maxRange) {
                maxRange = eff;
            }
        }
        return maxRange;
    }

    /**
     * Stops opening-range alpha-strike missile dumps and simultaneous multi-pod overkill:
     *   1. Counts live missiles this ship already has in flight via the shared per-frame index.
     *   2. Enforces per-profile arc, effective-range, own-flux, and role-appropriate gates
     *      (full shield/flux windows on autofire groups; non-overlapping core controls on
     *      manual groups managed by AttackAIModule).
     *   3. Unblocks AT MOST 1 ready/active launcher per role per frame (2 on cruiser/capital
     *      saturation or capital finisher windows), never letting unselected manual launchers
     *      consume concurrency budget.
     *   4. Applies salvo stagger once per burst start (not per sub-shot of a multi-shot burst).
     *   5. Releases tactical holds below 35% own hull (last stand), still rejecting fighters.
     */
    void enforce(CombatEngineAPI engine, float now, boolean overloadedOrVenting,
            ShipAPI primaryTarget, ORA_aiTelemetry telemetry) {
        beginFrameIfNeeded(engine, now);
        if (profiles.length == 0) {
            lastEnforceFrameTime = now;
            return;
        }
        syncPureMissileGroupsToAutofire();

        if (overloadedOrVenting) {
            // Keep ammo/cooldown/burst trackers synced across overload/vent windows
            for (int i = 0; i < profiles.length; i++) {
                WeaponProfile p = profiles[i];
                WeaponAPI w = p.weapon;
                if (w != null) {
                    p.prevAmmo = p.usesAmmo ? w.getAmmo() : -1;
                    p.prevCd = p.usesAmmo ? -1f : w.getCooldownRemaining();
                    p.inBurstPrev = w.isInBurst();
                    p.prevFiring = w.isFiring();
                    p.staggerStampedForShot = false;
                }
            }
            lastEnforceFrameTime = now;
            return;
        }

        boolean lastStand = ship.getHullLevel() < LAST_STAND_HULL;
        WeaponGroupAPI selectedGroup = ship.getSelectedGroupAPI();
        ShipAPI manualAimTarget = resolveManualAimTarget(engine, primaryTarget);

        int[] inFlightCounts = (cachedInFlightCounts != null)
                ? cachedInFlightCounts
                : getOrCreateIndex(engine).getCountsForShip(engine, ship, now);

        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i];
            WeaponAPI w = p.weapon;
            if (w == null || w.isDisabled() || w.getSpec() == null || w.getSlot() == null) {
                continue;
            }
            MissileRole role = p.role;
            int roleIdx = role.ordinal();

            WeaponGroupAPI group = ship.getWeaponGroupFor(w);
            boolean autofiring = (group != null && group.isAutofiring());
            boolean managedByOraAutofire = autofiring && group.getAutofirePlugin(w) instanceof ORA_missileAutofireAI;
            boolean canFireThisGroup = autofiring || (group == null) || (group == selectedGroup);

            ShipAPI target = getWeaponTarget(w, group, autofiring, manualAimTarget);

            // Detect actual firing events (apply stagger & telemetry once per burst/chargeup initiation)
            boolean isBurstNow = w.isInBurst();
            boolean isFiringNow = w.isFiring();
            boolean firedThisFrame = didWeaponJustFire(p, w);
            if (firedThisFrame && !p.inBurstPrev) {
                telemetry.recordMissileFired();
                if (ORA_broadsideShipAI.TELEMETRY_ENABLED && target != null) {
                    float edgeDist = Math.max(0f,
                            MathUtils.getDistance(w.getLocation(), target.getLocation()) - target.getCollisionRadius());
                    telemetry.logMissileFire(engine, p.id, role, p.usesAmmo,
                            p.usesAmmo ? w.getAmmo() : -1, target, edgeDist,
                            ORA_broadsideManeuver.getTargetFluxLevel(target),
                            ORA_broadsideManeuver.isTargetShieldOn(target),
                            inFlightCounts[roleIdx]);
                }
                if (!p.staggerStampedForShot && !roleStaggerStampedThisFrame[roleIdx]) {
                    float stagger = getSalvoStaggerSeconds(p, target, roleLauncherCount[roleIdx]);
                    float nextUntil = now + stagger;
                    if (nextUntil > roleNextFireTime[roleIdx]) {
                        roleNextFireTime[roleIdx] = nextUntil;
                    }
                    roleStaggerStampedThisFrame[roleIdx] = true;
                    p.staggerStampedForShot = true;
                    float commitWindow = Math.max(1.5f, stagger + 0.9f);
                    if (now + commitWindow > roleCommitUntil[roleIdx]) {
                        roleCommitUntil[roleIdx] = now + commitWindow;
                    }
                }
            } else if (p.authorizedThisFrame && !p.staggerStampedForShot && !roleStaggerStampedThisFrame[roleIdx]
                    && !p.prevFiring && (isFiringNow || isBurstNow)) {
                float stagger = getSalvoStaggerSeconds(p, target, roleLauncherCount[roleIdx]);
                float nextUntil = now + stagger;
                if (nextUntil > roleNextFireTime[roleIdx]) {
                    roleNextFireTime[roleIdx] = nextUntil;
                }
                roleStaggerStampedThisFrame[roleIdx] = true;
                p.staggerStampedForShot = true;
            }
            if ((!isFiringNow && !isBurstNow) || w.getCooldownRemaining() > 0.05f) {
                p.staggerStampedForShot = false;
            }
            p.inBurstPrev = isBurstNow;
            p.prevFiring = isFiringNow;

            if (p.authorizedThisFrame) {
                // Already approved and counted synchronously during WeaponGroup.advanceAuto()
                continue;
            }

            if (lastStand) {
                if (p.usesAmmo && w.getAmmo() <= 0) {
                    continue;
                }
                // Even in a last stand, never waste anti-ship missiles on fighters, hulks, or out-of-range targets
                boolean validLastStand = isValidMissileTarget(target, role != MissileRole.PRESSURE_SUPPRESSION)
                        && w.getLocation() != null && target.getLocation() != null
                        && Math.max(0f, MathUtils.getDistance(w.getLocation(), target.getLocation()) - target.getCollisionRadius()) <= w.getRange();
                if (!validLastStand) {
                    if (canFireThisGroup && !managedByOraAutofire) {
                        w.setForceNoFireOneFrame(true);
                        if (w.getCooldownRemaining() <= 0.05f) {
                            telemetry.recordHeldArcOrTarget();
                        }
                    }
                }
                continue;
            }
            if (p.usesAmmo && w.getAmmo() <= 0) {
                continue;
            }
            // Don't interrupt an already-firing burst or active chargeup mid-shot
            if (isBurstNow || (isFiringNow && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) {
                continue;
            }

            // Hard per-role salvo stagger
            if (now < roleNextFireTime[roleIdx]) {
                if (canFireThisGroup) {
                    if (!managedByOraAutofire) {
                        w.setForceNoFireOneFrame(true);
                    }
                    if (w.getCooldownRemaining() <= 0.05f) {
                        telemetry.recordHeldStagger();
                    }
                }
                continue;
            }

            // Per-frame concurrency budget (only active autofire or currently selected manual launchers)
            int maxConcurrent = getMaxLaunchersPerFrame(p, target, roleLauncherCount[roleIdx]);
            if (canFireThisGroup && unblockedThisFrame[roleIdx] >= maxConcurrent) {
                if (!managedByOraAutofire) {
                    w.setForceNoFireOneFrame(true);
                }
                if (w.getCooldownRemaining() <= 0.05f) {
                    telemetry.recordHeldStagger();
                }
                continue;
            }

            boolean committed = now < roleCommitUntil[roleIdx];
            if (!canProfileFireNow(p, w, autofiring, target, inFlightCounts[roleIdx], roleLauncherCount[roleIdx], committed)) {
                if (canFireThisGroup) {
                    if (!managedByOraAutofire) {
                        w.setForceNoFireOneFrame(true);
                    }
                    if (w.getCooldownRemaining() <= 0.05f) {
                        if (!isValidMissileTarget(target, role != MissileRole.PRESSURE_SUPPRESSION)
                                || !isTargetInMissileArc(w, p, target)) {
                            telemetry.recordHeldArcOrTarget();
                        } else if (inFlightCounts[roleIdx] >= getMaxInFlight(p, target, roleLauncherCount[roleIdx])) {
                            telemetry.recordHeldInFlight();
                        } else {
                            telemetry.recordHeldWindow();
                        }
                    }
                }
            } else {
                // Reloaded regenerating/cooldown omni-homing harass/EMP missiles (Pilum, Salamander,
                // Heatseeker, modded LRMs) and regenerating CONSERVE_* launchers (ora_prayer, ora_calling):
                // vanilla combat.ai.P holds regenerating Pilum until ammo>=5 (50s!) and AttackAIModule
                // holds CONSERVE_1/2 at low ammo. Force-fire cleanly once reloaded and in arc whenever
                // all discipline gates (stagger, concurrency, in-flight, range, non-phased) pass.
                if (canFireThisGroup && shouldForceFireReloaded(engine, p, w, target, unblockedThisFrame[roleIdx], maxConcurrent)) {
                    w.setForceFireOneFrame(true);
                    unblockedThisFrame[roleIdx]++;
                } else if (canFireThisGroup && isLauncherReadyToShoot(w, group, autofiring, selectedGroup)
                        && (p.omniArcAllowed || hasActualInArcClearance(w, p, target))) {
                    unblockedThisFrame[roleIdx]++;
                }
            }
        }
        lastEnforceFrameTime = now;
    }

    private static boolean hasConserveHint(WeaponAPI w) {
        return w.hasAIHint(AIHints.CONSERVE_1)
                || w.hasAIHint(AIHints.CONSERVE_2)
                || w.hasAIHint(AIHints.CONSERVE_3)
                || w.hasAIHint(AIHints.CONSERVE_4)
                || w.hasAIHint(AIHints.CONSERVE_5);
    }

    private static boolean hasActualInArcClearance(WeaponAPI w, WeaponProfile p, ShipAPI target) {
        if (w == null || target == null || target.getLocation() == null) {
            return false;
        }
        float centerDist = Math.max(100f, MathUtils.getDistance(w.getLocation(), target.getLocation()));
        float targetAngRadius = (float) Math.toDegrees(Math.atan2(target.getCollisionRadius(), centerDist));
        float slack = (p.guidance == GuidanceClass.UNGUIDED) ? 5f : 10f;
        return w.distanceFromArc(target.getLocation()) <= (slack + targetAngRadius);
    }

    private boolean shouldForceFireReloaded(CombatEngineAPI engine, WeaponProfile p, WeaponAPI w, ShipAPI target,
            int unblockedCount, int maxConcurrent) {
        if (target == null || ship.isHoldFire() || ship.isRetreating()) {
            return false;
        }
        if (unblockedCount >= maxConcurrent) {
            return false;
        }
        boolean isHarassOrEmp = (p.role == MissileRole.LONG_RANGE_HARASS || p.role == MissileRole.EMP_FLANKER)
                && p.omniArcAllowed;
        boolean isRegenConserve = p.economy == AmmoEconomy.UNLIMITED_OR_FAST_REGEN
                && hasConserveHint(w)
                && (!p.usesAmmo || w.getAmmo() >= p.burstSize);
        if (!isHarassOrEmp && !isRegenConserve) {
            return false;
        }
        // Only assist regenerating or infinite-cooldown launchers (Pilum, Salamander, Heatseeker,
        // modded regen LRMs, ora_prayer, ora_calling)
        if (p.usesAmmo && w.getAmmoPerSecond() <= 0f) {
            return false;
        }
        if (w.getCooldownRemaining() > 0.05f || (p.usesAmmo && w.getAmmo() <= 0)) {
            return false;
        }
        if (target.isPhased()) {
            return false;
        }
        // Enforce friendly-fire raycast guard on FF-enabled projectiles
        if (ORA_missileAutofireAI.isBlockedByFriendlyFire(engine, ship, w, target)) {
            return false;
        }
        // Respect own-flux safety on force-fire as well
        if (p.fluxCost > 0f && ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f) {
            float ownFlux = ship.getFluxTracker().getFluxLevel();
            float costFrac = p.fluxCost / ship.getFluxTracker().getMaxFlux();
            if (ownFlux + costFrac > 0.88f || (costFrac >= 0.15f && ownFlux >= 0.78f)) {
                return false;
            }
        }
        // Verify actual in-arc clearance before force-firing (unless omni-launch)
        if (!p.omniArcAllowed && !hasActualInArcClearance(w, p, target)) {
            return false;
        }
        float edgeDist = Math.max(0f,
                MathUtils.getDistance(w.getLocation(), target.getLocation()) - target.getCollisionRadius());
        return edgeDist <= Math.min(w.getRange(), p.getLiveEffectiveRange());
    }

    private void rebuildWeaponCache(CombatEngineAPI engine, List<WeaponAPI> allWeapons, int size) {
        cachedWeaponListSize = size;
        Arrays.fill(roleLauncherCount, 0);
        if (allWeapons == null || size == 0) {
            profiles = EMPTY_PROFILES;
            removeShip(engine, ship);
            return;
        }

        int count = 0;
        for (int i = 0; i < size; i++) {
            WeaponAPI w = allWeapons.get(i);
            if (classifyWeaponRole(w) != MissileRole.NONE) {
                count++;
            }
        }

        if (count == 0) {
            profiles = EMPTY_PROFILES;
            removeShip(engine, ship);
            return;
        }

        WeaponProfile[] built = new WeaponProfile[count];
        int idx = 0;
        for (int i = 0; i < size; i++) {
            WeaponAPI w = allWeapons.get(i);
            WeaponProfile p = buildWeaponProfile(w);
            if (p != null) {
                built[idx++] = p;
                roleLauncherCount[p.role.ordinal()]++;
            }
        }
        profiles = (idx == count) ? built : Arrays.copyOf(built, idx);

        if (profiles.length > 0) {
            getOrCreateIndex(engine).registerShip(ship);
        } else {
            removeShip(engine, ship);
        }
    }

    private static boolean didWeaponJustFire(WeaponProfile p, WeaponAPI w) {
        boolean fired = false;
        if (p.usesAmmo) {
            int currAmmo = w.getAmmo();
            if (p.prevAmmo >= 0 && currAmmo < p.prevAmmo) {
                fired = true;
            }
            if (p.prevAmmo != currAmmo) {
                p.prevAmmo = currAmmo;
            }
        } else {
            float currCd = w.getCooldownRemaining();
            if (p.prevCd >= 0f && currCd > p.prevCd + 0.25f) {
                fired = true;
            }
            if (Float.compare(p.prevCd, currCd) != 0) {
                p.prevCd = currCd;
            }
        }
        return fired;
    }

    // =========================================================================
    // Spec-Driven Classification & Profile Extraction (Zero Hardcoded IDs)
    // =========================================================================

    public static boolean isExemptLauncher(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.getSpec() == null || w.getSlot() == null || w.getId() == null) {
            return true;
        }
        // Any PD / ANTI_FTR / SYSTEM / NO_MANUAL_FIRE / BOMB weapon fires freely without anti-ship missile gating
        if (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY) || w.hasAIHint(AIHints.PD_ALSO)
                || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)
                || w.hasAIHint(AIHints.NO_MANUAL_FIRE) || w.hasAIHint(AIHints.BOMB)) {
            return true;
        }
        MissileSpecAPI mSpec = getMissileSpec(w);
        if (mSpec != null) {
            String mt = mSpec.getTypeString();
            if ("FLARE".equals(mt) || "FLARE_SEEKER".equals(mt) || "FLARE_JAMMER".equals(mt)
                    || "PHASE_MINE".equals(mt) || "PHASE_CHARGE".equals(mt)
                    || "BOMB".equals(mt) || "BOMB_WITH_SLOW".equals(mt)) {
                return true;
            }
        }
        if (w.getType() == WeaponType.MISSILE) {
            return false;
        }
        // Non-MISSILE weapons (e.g. ENERGY/BALLISTIC torpedo/orb launchers) qualify only if they fire
        // a MissileSpecAPI and exhibit launcher/strike/conserve/ammo traits (excludes arc emitters like Reality Disruptor)
        if (mSpec == null) {
            return true;
        }
        return !(w.usesAmmo()
                || w.hasAIHint(AIHints.STRIKE)
                || w.hasAIHint(AIHints.CONSERVE_ALL)
                || w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR)
                || w.hasAIHint(AIHints.USE_LESS_VS_SHIELDS)
                || w.hasAIHint(AIHints.GUIDED_POOR)
                || w.hasAIHint(AIHints.HEATSEEKER)
                || w.hasAIHint(AIHints.CONSERVE_1)
                || w.hasAIHint(AIHints.CONSERVE_2)
                || w.hasAIHint(AIHints.CONSERVE_3)
                || w.hasAIHint(AIHints.CONSERVE_4)
                || w.hasAIHint(AIHints.CONSERVE_5)
                || getDamagePerShot(w) >= 500f);
    }

    private static float getDamagePerShot(WeaponAPI w) {
        if (w == null) {
            return 0f;
        }
        if (w.getDerivedStats() != null) {
            return w.getDerivedStats().getDamagePerShot();
        }
        return w.getDamage() != null ? w.getDamage().getDamage() : 0f;
    }

    private static float getEmpPerShot(WeaponAPI w) {
        if (w == null) {
            return 0f;
        }
        if (w.getDerivedStats() != null) {
            return w.getDerivedStats().getEmpPerShot();
        }
        return w.getDamage() != null ? w.getDamage().getFluxComponent() : 0f;
    }

    private static float getBurstDamage(WeaponAPI w, int burstSize) {
        if (w == null) {
            return 0f;
        }
        if (w.getDerivedStats() != null) {
            float bd = w.getDerivedStats().getBurstDamage();
            if (bd > 0f) {
                return bd;
            }
        }
        return getDamagePerShot(w) * Math.max(1, burstSize);
    }

    private static int getLinkedBarrelCount(WeaponAPI w, WeaponSpecAPI spec) {
        if (!(spec instanceof ProjectileWeaponSpecAPI)) {
            return 1;
        }
        String barrelMode = ((ProjectileWeaponSpecAPI) spec).getBarrelModeString();
        if ("LINKED".equals(barrelMode)) {
            List<Float> offsets = (w.getSlot() != null && w.getSlot().isHardpoint())
                    ? spec.getHardpointAngleOffsets()
                    : (w.getSlot() != null && w.getSlot().isHidden())
                    ? spec.getHiddenAngleOffsets()
                    : spec.getTurretAngleOffsets();
            return (offsets != null && !offsets.isEmpty()) ? offsets.size() : 1;
        }
        if ("DUAL".equals(barrelMode)) {
            return 2;
        }
        return 1;
    }

    static MissileRole classifyWeaponRole(WeaponAPI w) {
        if (isExemptLauncher(w)) {
            return MissileRole.NONE;
        }
        WeaponSpecAPI spec = w.getSpec();
        MissileSpecAPI mSpec = getMissileSpec(w);
        String mt = (mSpec != null && mSpec.getTypeString() != null) ? mSpec.getTypeString() : "";
        DamageType dt = resolveDamageType(w, mSpec);
        int burstSize = Math.max(1, spec.getBurstSize());
        GuidanceClass guidance = classifyGuidance(w, mt);
        AmmoEconomy economy = classifyEconomy(w, burstSize);
        return resolveRole(w, mt, dt, guidance, economy);
    }

    static float computeEffectiveRange(WeaponAPI w) {
        if (isExemptLauncher(w)) {
            return 0f;
        }
        WeaponSpecAPI spec = w.getSpec();
        MissileSpecAPI mSpec = getMissileSpec(w);
        String mt = (mSpec != null && mSpec.getTypeString() != null) ? mSpec.getTypeString() : "";
        DamageType dt = resolveDamageType(w, mSpec);
        int burstSize = Math.max(1, spec.getBurstSize());
        GuidanceClass guidance = classifyGuidance(w, mt);
        AmmoEconomy economy = classifyEconomy(w, burstSize);
        MissileRole role = resolveRole(w, mt, dt, guidance, economy);
        if (role == MissileRole.NONE) {
            return 0f;
        }
        float demTriggerDist = extractDemTriggerDist(mSpec);
        boolean isDem = demTriggerDist >= 0f;
        float rawRange = Math.max(300f, w.getRange());
        return computeEffectiveRange(rawRange, role, guidance, economy, isDem, isDem ? demTriggerDist : 0f);
    }

    /** Returns >= 0 (max triggerDistance, possibly 0) if DEM payloadWeaponId is present, else -1f. */
    private static float extractDemTriggerDist(MissileSpecAPI mSpec) {
        if (mSpec == null) {
            return -1f;
        }
        JSONObject beh = mSpec.getBehaviorJSON();
        if (beh == null) {
            return -1f;
        }
        String payloadId = beh.optString("payloadWeaponId", "");
        if (payloadId == null || payloadId.isEmpty()) {
            return -1f;
        }
        float maxTrig = 0f;
        JSONArray trigArr = beh.optJSONArray("triggerDistance");
        if (trigArr != null && trigArr.length() > 0) {
            for (int i = 0; i < trigArr.length(); i++) {
                float v = (float) trigArr.optDouble(i, 0.0);
                if (v > maxTrig) {
                    maxTrig = v;
                }
            }
        } else {
            maxTrig = (float) beh.optDouble("triggerDistance", 0.0);
        }
        return maxTrig;
    }

    static boolean isGuidedDoNotAim(WeaponAPI w) {
        if (w == null || !w.hasAIHint(AIHints.DO_NOT_AIM)) {
            return false;
        }
        MissileSpecAPI mSpec = getMissileSpec(w);
        String mt = (mSpec != null && mSpec.getTypeString() != null) ? mSpec.getTypeString() : "";
        return classifyGuidance(w, mt) == GuidanceClass.GUIDED;
    }

    private static WeaponProfile buildWeaponProfile(WeaponAPI w) {
        if (isExemptLauncher(w)) {
            return null;
        }
        WeaponSpecAPI spec = w.getSpec();
        MissileSpecAPI mSpec = getMissileSpec(w);
        String mt = (mSpec != null && mSpec.getTypeString() != null) ? mSpec.getTypeString() : "";
        DamageType dt = resolveDamageType(w, mSpec);

        int burstSize = Math.max(1, spec.getBurstSize());
        int linkedBarrels = getLinkedBarrelCount(w, spec);
        int mirvSubCount = 1;
        if (mSpec != null) {
            JSONObject beh = mSpec.getBehaviorJSON();
            if (beh != null && "MIRV".equals(beh.optString("behavior", ""))) {
                mirvSubCount = Math.max(1, beh.optInt("numShots", 1));
            }
        }
        float demTriggerDist = extractDemTriggerDist(mSpec);
        boolean isDem = demTriggerDist >= 0f;

        GuidanceClass guidance = classifyGuidance(w, mt);
        AmmoEconomy economy = classifyEconomy(w, burstSize);
        MissileRole role = resolveRole(w, mt, dt, guidance, economy);
        if (role == MissileRole.NONE) {
            return null;
        }

        float rawRange = Math.max(300f, w.getRange());
        float effectiveRange = computeEffectiveRange(rawRange, role, guidance, economy, isDem, isDem ? demTriggerDist : 0f);
        float closeRange = Math.min(effectiveRange * 0.72f, 750f);
        int salvoProjectiles = Math.max(1, Math.min(36, burstSize * linkedBarrels * mirvSubCount));
        float burstDamage = getBurstDamage(w, burstSize);
        boolean heavyAlpha = burstDamage >= 1800f || w.hasAIHint(AIHints.STRIKE);
        float maxTurnRate = extractMaxTurnRate(mSpec);
        boolean guidedDoNotAim = w.hasAIHint(AIHints.DO_NOT_AIM)
                && (guidance == GuidanceClass.GUIDED || maxTurnRate >= 110f);
        boolean omniArcAllowed = w.hasAIHint(AIHints.DO_NOT_AIM)
                || (w.getSlot() != null && w.getSlot().getArc() >= 359f);

        return new WeaponProfile(
                w, w.getId(), role, guidance, economy, w.usesAmmo(), guidedDoNotAim,
                omniArcAllowed, maxTurnRate, burstSize, salvoProjectiles, rawRange, effectiveRange,
                closeRange, Math.max(0f, w.getFluxCostToFire()), Math.max(0f, w.getCooldown()),
                heavyAlpha, w.hasAIHint(AIHints.DO_NOT_CONSERVE),
                w.hasAIHint(AIHints.USE_VS_FRIGATES),
                w.hasAIHint(AIHints.FIRE_WHEN_INEFFICIENT));
    }

    private static float extractMaxTurnRate(MissileSpecAPI mSpec) {
        if (mSpec == null) {
            return 0f;
        }
        ShipHullSpecAPI hull = mSpec.getHullSpec();
        if (hull == null || hull.getEngineSpec() == null) {
            return 0f;
        }
        return Math.max(0f, hull.getEngineSpec().getMaxTurnRate());
    }

    private static MissileSpecAPI getMissileSpec(WeaponAPI w) {
        if (w == null || w.getSpec() == null) {
            return null;
        }
        Object proj = w.getSpec().getProjectileSpec();
        return (proj instanceof MissileSpecAPI) ? (MissileSpecAPI) proj : null;
    }

    private static DamageType resolveDamageType(WeaponAPI w, MissileSpecAPI mSpec) {
        DamageType dt = w.getDamageType();
        if (dt != null && dt != DamageType.OTHER) {
            return dt;
        }
        if (mSpec != null) {
            if (mSpec.getDamage() != null && mSpec.getDamage().getType() != null
                    && mSpec.getDamage().getType() != DamageType.OTHER) {
                return mSpec.getDamage().getType();
            }
            JSONObject beh = mSpec.getBehaviorJSON();
            if (beh != null) {
                String payloadId = beh.optString("payloadWeaponId", "");
                if (payloadId != null && !payloadId.isEmpty()) {
                    try {
                        WeaponSpecAPI payloadSpec = Global.getSettings().getWeaponSpec(payloadId);
                        if (payloadSpec != null && payloadSpec.getDamageType() != null) {
                            return payloadSpec.getDamageType();
                        }
                    } catch (Throwable ignored) {
                        // Missing or dynamic payload spec
                    }
                }
            }
        }
        return dt != null ? dt : DamageType.OTHER;
    }

    static GuidanceClass classifyGuidanceForWeapon(WeaponAPI w) {
        if (w == null) {
            return GuidanceClass.UNGUIDED;
        }
        MissileSpecAPI mSpec = getMissileSpec(w);
        String mt = (mSpec != null && mSpec.getTypeString() != null) ? mSpec.getTypeString() : "";
        return classifyGuidance(w, mt);
    }

    private static GuidanceClass classifyGuidance(WeaponAPI w, String missileType) {
        if ("ROCKET".equals(missileType) || "NO_AI".equals(missileType)) {
            float maxTurnRate = extractMaxTurnRate(getMissileSpec(w));
            if (maxTurnRate >= 100f && !w.hasAIHint(AIHints.GUIDED_POOR)) {
                return GuidanceClass.GUIDED;
            }
            if (maxTurnRate >= 60f || w.hasAIHint(AIHints.DO_NOT_AIM) || w.hasAIHint(AIHints.GUIDED_POOR)) {
                return GuidanceClass.POORLY_GUIDED;
            }
            return GuidanceClass.UNGUIDED;
        }
        if (w.hasAIHint(AIHints.GUIDED_POOR)) {
            return GuidanceClass.POORLY_GUIDED;
        }
        return GuidanceClass.GUIDED;
    }

    private static AmmoEconomy classifyEconomy(WeaponAPI w, int burstSize) {
        if (!w.usesAmmo() || w.getAmmoPerSecond() >= 0.15f || w.hasAIHint(AIHints.DO_NOT_CONSERVE)) {
            return AmmoEconomy.UNLIMITED_OR_FAST_REGEN;
        }
        int maxAmmo = w.getMaxAmmo();
        float salvos = maxAmmo / (float) Math.max(1, burstSize);
        if (maxAmmo >= 30 || salvos >= 8.0f) {
            return AmmoEconomy.HIGH_CAPACITY;
        }
        return AmmoEconomy.FINITE_SCARCE;
    }

    private static MissileRole resolveRole(WeaponAPI w, String missileType, DamageType dt,
            GuidanceClass guidance, AmmoEconomy economy) {
        boolean isStrike = w.hasAIHint(AIHints.STRIKE);
        boolean isConserveAll = w.hasAIHint(AIHints.CONSERVE_ALL);
        boolean isAntiArmor = w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR);
        boolean isUseLessVsShields = w.hasAIHint(AIHints.USE_LESS_VS_SHIELDS);

        // 1. Dedicated EMP / engine-disabler flankers (Heatseeker, Salamander, modded EMP missiles)
        float empPerShot = getEmpPerShot(w);
        float dmgPerShot = getDamagePerShot(w);
        if (w.hasAIHint(AIHints.HEATSEEKER) || "HEATSEEKER".equals(missileType)
                || (!isStrike && empPerShot >= 400f
                && empPerShot >= dmgPerShot * 1.25f
                && w.getRange() < 2800f)) {
            return MissileRole.EMP_FLANKER;
        }

        // 2. Long-range regenerating / cruise harassment missiles (Pilum, modded LRMs)
        if (w.getRange() >= 2200f
                && (!w.usesAmmo() || w.getAmmoPerSecond() > 0f)
                && !isStrike && !isConserveAll && !isAntiArmor
                && dt != DamageType.KINETIC) {
            return MissileRole.LONG_RANGE_HARASS;
        }

        // 3. Dedicated armor crackers (Breach, Devouring Swarm, modded anti-armor)
        if (isAntiArmor) {
            return MissileRole.ARMOR_BREAKER;
        }

        // 4. Anti-shield kinetic specialists (Sabot, Squall, Gazer, Resonator, Neutron, modded kinetic)
        if (dt == DamageType.KINETIC) {
            return MissileRole.SHIELD_BREAKER;
        }

        // 5. Strike torpedoes & finishers (Reaper, Hammer, Atropos, Harpoon, Hurricane, Dragon, Rift Torp, ORA Invocation)
        if (isStrike || isConserveAll || isUseLessVsShields
                || (dt == DamageType.HIGH_EXPLOSIVE && economy == AmmoEconomy.FINITE_SCARCE)) {
            return MissileRole.STRIKE_FINISHER;
        }

        // 6. High-capacity / regenerating suppression rockets & sustained-pressure launchers (Annihilator, ORA Prayer/Calling)
        if (((guidance != GuidanceClass.GUIDED || "ROCKET".equals(missileType)) && economy != AmmoEconomy.FINITE_SCARCE)
                || (dt == DamageType.HIGH_EXPLOSIVE && economy != AmmoEconomy.FINITE_SCARCE)) {
            return MissileRole.PRESSURE_SUPPRESSION;
        }

        // 7. Versatile / DEM / Energy / Frag general-purpose missiles (Gorgon, Hydra, AMSRM, modded general)
        return MissileRole.GENERAL_MISSILE;
    }

    private static float computeEffectiveRange(float rawRange, MissileRole role, GuidanceClass guidance,
            AmmoEconomy economy, boolean isDem, float demTriggerDist) {
        float eff;
        if (guidance == GuidanceClass.UNGUIDED) {
            eff = (role == MissileRole.PRESSURE_SUPPRESSION)
                    ? Math.min(rawRange * 0.94f, 1380f)
                    : Math.min(rawRange * 0.92f, 1150f);
        } else if (guidance == GuidanceClass.POORLY_GUIDED) {
            if (role == MissileRole.SHIELD_BREAKER && (economy != AmmoEconomy.FINITE_SCARCE || rawRange >= 1500f)) {
                eff = Math.min(rawRange * 0.95f, 2250f);
            } else if (role == MissileRole.PRESSURE_SUPPRESSION) {
                eff = Math.min(rawRange * 0.95f, 1350f);
            } else {
                eff = Math.min(rawRange * 0.95f, 1180f);
            }
        } else {
            switch (role) {
                case LONG_RANGE_HARASS:
                    eff = Math.min(rawRange * 0.95f, 3750f);
                    break;
                case SHIELD_BREAKER:
                case STRIKE_FINISHER:
                    eff = (rawRange > 2500f)
                            ? Math.min(rawRange * 0.95f, 2400f)
                            : rawRange * 0.95f;
                    break;
                case EMP_FLANKER:
                case ARMOR_BREAKER:
                case PRESSURE_SUPPRESSION:
                case GENERAL_MISSILE:
                default:
                    eff = rawRange * 0.95f;
                    break;
            }
        }
        if (isDem && demTriggerDist > 0f) {
            eff = Math.max(eff, Math.min(rawRange * 0.95f, demTriggerDist + 550f));
        }
        return Math.max(300f, eff);
    }

    // =========================================================================
    // Per-Profile Pacing, Concurrency, In-Flight Caps & Firing Windows
    // =========================================================================

    private static float getSalvoStaggerSeconds(WeaponProfile p, ShipAPI target, int launcherCount) {
        boolean isCap = target != null && target.isCapital();
        boolean isCruiser = target != null && target.isCruiser();
        float base;
        switch (p.role) {
            case SHIELD_BREAKER:
                if (p.economy != AmmoEconomy.FINITE_SCARCE) {
                    base = isCap ? 0.50f : (isCruiser ? 0.80f : 1.15f);
                } else {
                    base = isCap ? 0.85f : (isCruiser ? 1.15f : 1.65f);
                }
                break;
            case STRIKE_FINISHER:
                if (isCap && target.getHullLevel() > 0.35f
                        && (ORA_broadsideManeuver.isTargetOverloadedOrVenting(target)
                        || !ORA_broadsideManeuver.isTargetShieldOn(target))) {
                    base = 0.45f;
                } else {
                    base = (isCap || isCruiser) ? 0.95f : 1.40f;
                }
                break;
            case ARMOR_BREAKER:
                base = isCap ? 0.75f : 1.25f;
                break;
            case PRESSURE_SUPPRESSION:
                if (p.baseCooldown >= 1.0f && p.economy == AmmoEconomy.UNLIMITED_OR_FAST_REGEN) {
                    base = isCap ? 0.55f : 0.85f;
                } else {
                    base = 0.28f;
                }
                break;
            case LONG_RANGE_HARASS:
                base = 1.10f;
                break;
            case EMP_FLANKER:
                base = (isCap || isCruiser) ? 1.00f : 1.45f;
                break;
            case GENERAL_MISSILE:
                base = isCap ? 0.70f : 1.10f;
                break;
            default:
                return 0f;
        }
        // Ships mounting 4+ launchers of the same role cycle waves faster instead of stalling spare pods
        if (launcherCount >= 4) {
            base = Math.max(0.25f, base * 0.65f);
        }
        return base;
    }

    private static int getMaxLaunchersPerFrame(WeaponProfile p, ShipAPI target, int launcherCount) {
        if (target == null) {
            return 1;
        }
        if (p.role == MissileRole.STRIKE_FINISHER && target.isCapital()
                && target.getHullLevel() > 0.35f
                && (ORA_broadsideManeuver.isTargetOverloadedOrVenting(target)
                || !ORA_broadsideManeuver.isTargetShieldOn(target))) {
            return 2; // Double-salvo pummel on vulnerable healthy capitals
        }
        if ((p.role == MissileRole.SHIELD_BREAKER
                || p.role == MissileRole.PRESSURE_SUPPRESSION
                || p.role == MissileRole.LONG_RANGE_HARASS
                || ((p.role == MissileRole.EMP_FLANKER || p.role == MissileRole.GENERAL_MISSILE) && launcherCount >= 4)
                || (p.role == MissileRole.ARMOR_BREAKER && p.economy != AmmoEconomy.FINITE_SCARCE))
                && (target.isCapital() || target.isCruiser())) {
            return 2; // Cohesive 2-launcher salvo to saturate PD on cruisers/capitals
        }
        return 1;
    }

    private static int getMaxInFlight(WeaponProfile p, ShipAPI target, int launcherCount) {
        int salvo = p.salvoProjectiles;
        int pods = Math.max(1, launcherCount);
        boolean isCap = target != null && target.isCapital();
        boolean isCruiser = target != null && target.isCruiser();
        boolean vulnerable = target != null
                && (ORA_broadsideManeuver.isTargetOverloadedOrVenting(target)
                || !ORA_broadsideManeuver.isTargetShieldOn(target));
        switch (p.role) {
            case PRESSURE_SUPPRESSION: {
                int mult = isCap ? 3 : 2;
                int floor = isCap ? 32 : (isCruiser ? 26 : 20);
                return Math.min(72, Math.max(floor, salvo * Math.max(mult, Math.min(pods, 5))));
            }
            case SHIELD_BREAKER: {
                if (p.economy != AmmoEconomy.FINITE_SCARCE) {
                    int mult = (salvo >= 10) ? (isCap ? 2 : 1) : (isCap ? 3 : 2);
                    int floor = isCap ? 18 : 12;
                    return Math.min(56, Math.max(floor, salvo * mult));
                }
                int mult = isCap ? Math.min(pods, 3) : (isCruiser ? Math.min(pods, 2) : 1);
                int floor = isCap ? 6 : (isCruiser ? 4 : 2);
                return Math.max(floor, salvo * Math.max(1, mult));
            }
            case ARMOR_BREAKER: {
                int mult = isCap ? Math.min(pods, 3) : Math.min(pods, 2);
                return Math.max(isCap ? 6 : 3, salvo * Math.max(1, mult));
            }
            case STRIKE_FINISHER: {
                int mult = isCap
                        ? (vulnerable ? Math.min(pods, 4) : Math.min(pods, 2))
                        : (isCruiser ? (vulnerable ? Math.min(pods, 3) : Math.min(pods, 2)) : 1);
                int floor = isCap ? 4 : (isCruiser ? 3 : 2);
                return Math.max(floor, salvo * Math.max(1, mult));
            }
            case LONG_RANGE_HARASS: {
                int activePods = Math.min(pods, isCap ? 6 : 4);
                return Math.max(isCap ? 10 : 6, salvo * Math.max(2, activePods));
            }
            case EMP_FLANKER: {
                int activePods = Math.min(pods, isCap ? 5 : 3);
                return Math.max(isCap ? 6 : 4, salvo * Math.max(2, activePods));
            }
            case GENERAL_MISSILE: {
                int mult = (p.economy != AmmoEconomy.FINITE_SCARCE)
                        ? Math.min(pods, isCap ? 4 : 3)
                        : Math.min(pods, isCap ? 3 : 2);
                return Math.max(isCap ? 8 : 4, salvo * Math.max(1, mult));
            }
            default:
                return 4;
        }
    }

    private static boolean isLauncherReadyToShoot(WeaponAPI w, WeaponGroupAPI group,
            boolean autofiring, WeaponGroupAPI selectedGroup) {
        if (w.getCooldownRemaining() > 0.05f) {
            return false;
        }
        if (group == null) {
            return true;
        }
        if (autofiring) {
            AutofireAIPlugin plugin = group.getAutofirePlugin(w);
            if (plugin instanceof ORA_missileAutofireAI) {
                return ((ORA_missileAutofireAI) plugin).isReadyWithoutReservation();
            }
            return plugin == null || plugin.shouldFire();
        }
        // Unselected manual groups cannot fire this frame and must never consume concurrency budget
        if (group != selectedGroup) {
            return false;
        }
        if (group.getType() == WeaponGroupType.ALTERNATING) {
            WeaponAPI active = group.getActiveWeapon();
            return active == null || active == w;
        }
        return true;
    }

    private static ShipAPI getWeaponTarget(WeaponAPI w, WeaponGroupAPI group,
            boolean autofiring, ShipAPI primaryTarget) {
        if (autofiring && group != null) {
            AutofireAIPlugin plugin = group.getAutofirePlugin(w);
            if (plugin != null) {
                // Never waste anti-ship missiles aiming at enemy missiles
                if (plugin.getTargetMissile() != null) {
                    return null;
                }
                ShipAPI autoShip = plugin.getTargetShip();
                if (autoShip != null && autoShip.isAlive() && !autoShip.isHulk()) {
                    return autoShip;
                }
            }
        }
        return (primaryTarget != null && primaryTarget.isAlive() && !primaryTarget.isHulk()) ? primaryTarget : null;
    }

    /**
     * Resolves the enemy ship AttackAIModule is actually aiming at via ship.getMouseTarget()
     * so manual (autofire: false) missiles targeting a secondary enemy are never wrongly
     * gated against a distant or opposite-flank primaryTarget.
     */
    private ShipAPI resolveManualAimTarget(CombatEngineAPI engine, ShipAPI primaryTarget) {
        Vector2f aim = ship.getMouseTarget();
        if (aim == null || engine == null) {
            return primaryTarget;
        }
        if (primaryTarget != null && primaryTarget.isAlive() && !primaryTarget.isHulk()) {
            float dx = primaryTarget.getLocation().x - aim.x;
            float dy = primaryTarget.getLocation().y - aim.y;
            float r = primaryTarget.getCollisionRadius() + 260f;
            if (dx * dx + dy * dy <= r * r) {
                return primaryTarget;
            }
        }
        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty()) {
            return primaryTarget;
        }
        int ownOwner = ship.getOwner();
        ShipAPI best = null;
        float bestDistSq = Float.MAX_VALUE;
        for (int i = 0; i < ships.size(); i++) {
            ShipAPI other = ships.get(i);
            if (other == null || other.getOwner() == ownOwner
                    || !other.isAlive() || other.isHulk() || other.isFighter()) {
                continue;
            }
            float dx = other.getLocation().x - aim.x;
            float dy = other.getLocation().y - aim.y;
            float maxR = other.getCollisionRadius() + 260f;
            float dSq = dx * dx + dy * dy;
            if (dSq <= maxR * maxR && dSq < bestDistSq) {
                bestDistSq = dSq;
                best = other;
            }
        }
        return (best != null) ? best : primaryTarget;
    }

    static boolean isTargetInMissileArc(WeaponAPI w, WeaponProfile p, ShipAPI target) {
        return isTargetInMissileArc(w, p.guidance, p.omniArcAllowed, target);
    }

    static boolean isTargetInMissileArc(WeaponAPI w, GuidanceClass guidance, boolean omniArcAllowed, ShipAPI target) {
        // Omni-launch DO_NOT_AIM missiles (harpoon, breach, pilum, heatseeker, salamander, squall,
        // gazer, gorgon, hydra, dragon, hurricane, resonator, modded VLS) and true 360-degree
        // turrets can cleanly launch toward off-flank targets. Side-mounted turrets (even firing
        // high-agility homing missiles like ora_invocation, ora_prayer, ora_calling) remain
        // arc-checked so off-flank launchers never consume concurrency ahead of in-arc launchers.
        if (omniArcAllowed) {
            return true;
        }
        if (w == null || target == null || target.getLocation() == null) {
            return false;
        }
        float centerDist = Math.max(100f, MathUtils.getDistance(w.getLocation(), target.getLocation()));
        float targetAngRadius = (float) Math.toDegrees(Math.atan2(target.getCollisionRadius(), centerDist));
        float baseSlack = (guidance == GuidanceClass.UNGUIDED) ? 32f : 65f;
        return w.distanceFromArc(target.getLocation()) <= (baseSlack + targetAngRadius);
    }

    static TargetShieldState classifyTargetShieldState(ShipAPI target) {
        if (target == null) {
            return TargetShieldState.NO_SHIELD;
        }
        ShieldAPI shield = target.getShield();
        if (shield == null || shield.getType() == null
                || shield.getType() == ShieldType.NONE
                || shield.getType() == ShieldType.PHASE) {
            return TargetShieldState.NO_SHIELD;
        }
        if (ORA_broadsideManeuver.isTargetOverloadedOrVenting(target)) {
            return TargetShieldState.OVERLOADED_OR_VENTING;
        }
        return shield.isOn() ? TargetShieldState.SHIELD_ACTIVE : TargetShieldState.SHIELD_DOWN;
    }

    private boolean canProfileFireNow(WeaponProfile p, WeaponAPI w, boolean autofiring,
            ShipAPI target, int inFlight, int launcherCount, boolean committed) {
        if (!isValidMissileTarget(target, p.role != MissileRole.PRESSURE_SUPPRESSION)) {
            return false;
        }
        if (!isTargetInMissileArc(w, p, target)) {
            return false;
        }

        // Universal own-flux gate for any flux-cost missile/orb launcher
        float ownFlux = (ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f)
                ? ship.getFluxTracker().getFluxLevel() : 0f;
        if (p.fluxCost > 0f && ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f) {
            float costFrac = p.fluxCost / ship.getFluxTracker().getMaxFlux();
            if (ownFlux + costFrac > 0.88f || (costFrac >= 0.15f && ownFlux >= 0.78f)) {
                return false;
            }
        }

        if (inFlight >= getMaxInFlight(p, target, launcherCount)) {
            return false;
        }

        // Measure edge distance to target hull/shield (matching Starsector's weapon range check)
        float dist = Math.max(0f,
                MathUtils.getDistance(w.getLocation(), target.getLocation()) - target.getCollisionRadius());
        float effectiveRange = p.getLiveEffectiveRange();
        float maxDist = committed ? Math.min(w.getRange(), effectiveRange * 1.08f) : effectiveRange;
        if (dist > maxDist) {
            return false;
        }
        float closeRange = p.getLiveCloseRange();

        TargetShieldState shieldState = classifyTargetShieldState(target);
        float tHull = target.getHullLevel();

        // Manual (autofire: false) groups are already scored by Starsector's AttackAIModule
        // (26 shield checks, 21 flux checks, armor grid, conserve hints). Avoid second-guessing
        // its shield/flux thresholds so it never cycles weapon groups over vetoed shots; only
        // guard vanilla's one kinetic-vs-shieldless panic misfire (L4507-4564).
        if (!autofiring) {
            if (p.role == MissileRole.SHIELD_BREAKER
                    && !p.fireWhenInefficient
                    && !p.doNotConserve
                    && shieldState == TargetShieldState.NO_SHIELD
                    && p.economy == AmmoEconomy.FINITE_SCARCE) {
                return tHull < 0.50f && dist <= closeRange;
            }
            return true;
        }

        // Autofire (autofire: true) groups run under combat.ai.P, which lacks DamageType,
        // target-flux, overload/vent, armor-grid, and conserve-hint checks — enforce full
        // target-defense windows here (zero SELECT_GROUP conflict).
        boolean shieldsOn = (shieldState == TargetShieldState.SHIELD_ACTIVE);
        boolean overloadedOrVenting = (shieldState == TargetShieldState.OVERLOADED_OR_VENTING)
                || ORA_broadsideManeuver.isTargetOverloadedOrVenting(target);
        float tFlux = ORA_broadsideManeuver.getTargetFluxLevel(target);
        // Once committed to a salvo, apply hysteresis so minor flux/range jitter never aborts mid-salvo
        float fluxHyst = committed ? 0.10f : 0f;

        if (p.doNotConserve) {
            if (p.role == MissileRole.SHIELD_BREAKER && !p.fireWhenInefficient
                    && (shieldState == TargetShieldState.SHIELD_DOWN
                    || shieldState == TargetShieldState.OVERLOADED_OR_VENTING)) {
                return p.economy == AmmoEconomy.UNLIMITED_OR_FAST_REGEN
                        && (!w.usesAmmo() || w.getAmmo() >= p.burstSize);
            }
            return true;
        }

        switch (p.role) {
            case SHIELD_BREAKER: {
                boolean regenAmmoHealthy = p.economy == AmmoEconomy.UNLIMITED_OR_FAST_REGEN
                        && (!w.usesAmmo() || w.getAmmo() >= p.burstSize);
                switch (shieldState) {
                    case SHIELD_ACTIVE:
                        if (committed) {
                            return true;
                        }
                        if (p.economy != AmmoEconomy.FINITE_SCARCE) {
                            return tFlux >= 0.05f || dist <= effectiveRange * 0.92f;
                        }
                        if (target.isFrigate()) {
                            return p.useVsFrigates || tFlux >= 0.12f || dist <= closeRange;
                        }
                        return tFlux >= 0.05f || dist <= effectiveRange * 0.90f;

                    case NO_SHIELD:
                        if (p.fireWhenInefficient || regenAmmoHealthy) {
                            return true;
                        }
                        if (p.economy != AmmoEconomy.FINITE_SCARCE) {
                            return (p.useVsFrigates || !(target.isFrigate() && dist > 850f))
                                    && (tHull < 0.75f || dist <= closeRange);
                        }
                        return tHull < 0.50f && dist <= closeRange;

                    case SHIELD_DOWN:
                    case OVERLOADED_OR_VENTING:
                    default:
                        return p.fireWhenInefficient || regenAmmoHealthy;
                }
            }

            case ARMOR_BREAKER:
                if (p.fireWhenInefficient || !shieldsOn || overloadedOrVenting || tFlux >= (0.60f - fluxHyst)) {
                    return true;
                }
                return p.economy != AmmoEconomy.FINITE_SCARCE
                        && (target.isCapital() || target.isCruiser() || p.useVsFrigates)
                        && tFlux >= (0.45f - fluxHyst);

            case STRIKE_FINISHER:
                if (p.fireWhenInefficient) {
                    return true;
                }
                if (p.economy == AmmoEconomy.UNLIMITED_OR_FAST_REGEN) {
                    if (ownFlux < 0.55f && dist <= effectiveRange) {
                        return true;
                    }
                    if (!p.useVsFrigates && target.isFrigate() && !overloadedOrVenting && tHull > 0.55f) {
                        return false;
                    }
                    return !shieldsOn || overloadedOrVenting || tFlux >= (0.30f - fluxHyst) || tHull < 0.55f
                            || (dist <= closeRange && (!target.isFrigate() || p.useVsFrigates));
                }
                return overloadedOrVenting
                        || !shieldsOn
                        || tFlux >= (0.55f - fluxHyst)
                        || tHull < 0.55f
                        || (dist <= closeRange * 0.70f && tFlux >= (0.40f - fluxHyst));

            case PRESSURE_SUPPRESSION: {
                if (!committed && !p.useVsFrigates && target.isFrigate() && dist > 750f && shieldsOn && tFlux < 0.20f) {
                    return false;
                }
                int lowAmmoThreshold = Math.max(5, p.burstSize * 2);
                if (p.usesAmmo && w.getAmmo() <= lowAmmoThreshold) {
                    return !shieldsOn || overloadedOrVenting || tFlux >= (0.15f - fluxHyst) || dist <= closeRange;
                }
                return true;
            }

            case LONG_RANGE_HARASS:
            case EMP_FLANKER:
                // Regenerating / cooldown LRMs (Pilum) and EMP flankers (Salamander/Heatseeker)
                // should fire freely whenever reloaded and in range, including vs fast frigates
                return true;

            case GENERAL_MISSILE:
                if (!committed && !p.useVsFrigates && target.isFrigate() && dist > 800f && shieldsOn && tFlux < 0.35f) {
                    return false;
                }
                return p.fireWhenInefficient || !shieldsOn || overloadedOrVenting
                        || tFlux >= ((p.economy == AmmoEconomy.FINITE_SCARCE ? 0.20f : 0.10f) - fluxHyst)
                        || dist <= closeRange;

            default:
                return true;
        }
    }

    static boolean isValidMissileTarget(ShipAPI target, boolean skipPhased) {
        return target != null
                && target.isAlive()
                && !target.isHulk()
                && !target.isFighter()
                && (!skipPhased || !target.isPhased());
    }
}
