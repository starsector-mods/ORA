package data.scripts.ai;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.loading.WeaponGroupType;
import java.util.*;
import org.lwjgl.util.vector.Vector2f;

/**
 * Per-ship runtime missile/launcher fire discipline coordinator for ORA ships.
 * Spec classification lives in ORA_missileSpecClassifier; role window & pacing math lives in
 * ORA_missileWindowPolicy. ORA_missileAutofireAI authorizes synchronously via authorizeAutofireShot().
 */
public final class ORA_missileDiscipline {

    enum MissileRole { NONE, SHIELD_BREAKER, ARMOR_BREAKER, STRIKE_FINISHER, PRESSURE }
    enum GuidanceClass { UNGUIDED, POORLY_GUIDED, GUIDED }

    static final class WeaponProfile {
        final WeaponAPI weapon;
        final MissileRole role;
        final GuidanceClass guidance;
        final boolean scarce, harass, guidedNoAim, omniArc;
        final int salvo;
        final float rawRange, effRange, demTrig, kinematicCap;
        int prevAmmo;
        float prevCd;
        boolean inBurstPrev, authThisFrame, staggerStamped, chargingThisFrame;

        WeaponProfile(WeaponAPI w, MissileRole role, GuidanceClass g, boolean scarce, boolean harass,
                boolean guidedNoAim, boolean omniArc, int salvo, float rawRange, float effRange,
                float demTrig, float kinematicCap) {
            this.weapon = w; this.role = role; this.guidance = g;
            this.scarce = scarce; this.harass = harass; this.guidedNoAim = guidedNoAim; this.omniArc = omniArc;
            this.salvo = salvo; this.rawRange = rawRange; this.effRange = effRange;
            this.demTrig = demTrig; this.kinematicCap = kinematicCap;
            this.prevAmmo = w.usesAmmo() ? w.getAmmo() : -1;
            this.prevCd = w.usesAmmo() ? -1f : w.getCooldownRemaining();
            this.inBurstPrev = w.isInBurst();
        }

        float liveEffRange() {
            float live = weapon.getRange();
            float res;
            if (live <= 0f || rawRange <= 0f || Math.abs(live - rawRange) < 1f) {
                res = effRange;
            } else if (demTrig >= 0f) {
                float baseTravel = Math.max(0f, effRange - demTrig);
                res = baseTravel * (live / rawRange) + demTrig;
            } else {
                res = effRange * (live / rawRange);
            }
            float liveCap = ORA_missileSpecClassifier.computeLiveKinematicCap(weapon, rawRange, demTrig, kinematicCap);
            if (liveCap < Float.MAX_VALUE) res = Math.min(res, liveCap);
            return Math.max(300f, res);
        }
    }

    private static final int ROLE_COUNT = MissileRole.values().length;
    private static final float LAST_STAND_HULL = 0.35f;
    private static final float SALVO_WINDOW_SEC = 0.06f;
    private static final float GROUP_SYNC_INTERVAL = 1.5f;
    private static final String INDEX_KEY = "ORA_missile_discipline_index", SHIP_MAP_KEY = "ORA_missile_discipline_map";
    private static final WeaponProfile[] EMPTY_PROFILES = new WeaponProfile[0];

    private static final class SharedMissileIndex {
        float lastTime = -1f;
        final IdentityHashMap<ShipAPI, int[]> byShip = new IdentityHashMap<>(64);
        final ArrayList<ShipAPI> ships = new ArrayList<>(64);
        final int[] empty = new int[ROLE_COUNT];

        int[] register(ShipAPI s) {
            int[] c = byShip.get(s);
            if (c == null) { c = new int[ROLE_COUNT]; byShip.put(s, c); ships.add(s); }
            return c;
        }

        void remove(ShipAPI s) {
            if (byShip.remove(s) == null) return;
            for (int i = ships.size() - 1; i >= 0; i--) {
                if (ships.get(i) == s) { ships.set(i, ships.get(ships.size() - 1)); ships.remove(ships.size() - 1); break; }
            }
        }

        int[] counts(CombatEngineAPI engine, ShipAPI ship, float now) {
            int[] own = register(ship);
            if (lastTime == now) return own;
            lastTime = now;
            IdentityHashMap<ShipAPI, ORA_missileDiscipline> discMap = getShipMap(engine, false);
            for (int i = ships.size() - 1; i >= 0; i--) {
                ShipAPI s = ships.get(i);
                if (s == null || !s.isAlive() || s.isHulk() || s.isExpired()
                        || !engine.isEntityInPlay(s)) {
                    remove(s);
                    if (discMap != null && s != null) discMap.remove(s);
                } else {
                    Arrays.fill(byShip.get(s), 0);
                }
            }
            List<MissileAPI> ms = engine.getMissiles();
            for (int i = 0, n = (ms != null) ? ms.size() : 0; i < n; i++) {
                MissileAPI m = ms.get(i);
                if (m == null || m.isFizzling() || m.isFading() || m.isExpired()) continue;
                ShipAPI src = m.getSource();
                int[] c = byShip.get(src);
                if (c == null) continue;
                WeaponAPI w = m.getWeapon();
                MissileRole r;
                if (w != null && src != null) {
                    ORA_missileDiscipline d = (discMap != null) ? discMap.get(src) : null;
                    WeaponProfile p = (d != null) ? d.findCachedProfile(w) : null;
                    r = (p != null) ? p.role : (ORA_missileSpecClassifier.isExemptLauncher(w) ? MissileRole.NONE
                            : ORA_missileSpecClassifier.resolveRole(w,
                                    ORA_missileSpecClassifier.resolveDamageType(w, ORA_missileSpecClassifier.getMissileSpec(w)),
                                    ORA_missileSpecClassifier.isScarce(w, Math.max(1, w.getSpec().getBurstSize()))));
                } else {
                    DamageType dt = m.getDamageType();
                    r = (dt == DamageType.KINETIC) ? MissileRole.SHIELD_BREAKER
                            : (dt == DamageType.HIGH_EXPLOSIVE) ? MissileRole.STRIKE_FINISHER : MissileRole.PRESSURE;
                }
                if (r != MissileRole.NONE) c[r.ordinal()]++;
            }
            int[] ref = byShip.get(ship);
            return ref != null ? ref : empty;
        }
    }

    private final ShipAPI ship;
    private int cachedWeaponCount = -1;
    private WeaponProfile[] profiles = EMPTY_PROFILES;
    private final float[] roleNextFire = new float[ROLE_COUNT], roleCommitUntil = new float[ROLE_COUNT];
    private final float[] roleSalvoStart = new float[ROLE_COUNT], roleSalvoStagger = new float[ROLE_COUNT];
    private final int[] rolePods = new int[ROLE_COUNT], unblocked = new int[ROLE_COUNT];
    private float lastAuthTime = Float.NaN, nextGroupSyncTime = -1f;
    private int[] cachedInFlight;
    private final IdentityHashMap<WeaponGroupAPI, Boolean> initialAutofire = new IdentityHashMap<>(8);
    private final ArrayList<WeaponGroupAPI> autoToggled = new ArrayList<>(4);
    private boolean groupsSynced, wasPlayerControlled, needsBaselineReset;

    ORA_missileDiscipline(ShipAPI ship) {
        this.ship = ship;
        this.wasPlayerControlled = (ship != null && ship.getShipAI() == null);
        Arrays.fill(roleNextFire, -1f);
        Arrays.fill(roleCommitUntil, -1f);
        Arrays.fill(roleSalvoStart, -1f);
    }

    @SuppressWarnings("unchecked")
    private static IdentityHashMap<ShipAPI, ORA_missileDiscipline> getShipMap(CombatEngineAPI engine, boolean create) {
        if (engine == null) return null;
        Object ex = engine.getCustomData().get(SHIP_MAP_KEY);
        if (ex instanceof IdentityHashMap<?, ?>) return (IdentityHashMap<ShipAPI, ORA_missileDiscipline>) ex;
        if (!create) return null;
        IdentityHashMap<ShipAPI, ORA_missileDiscipline> map = new IdentityHashMap<>(64);
        engine.getCustomData().put(SHIP_MAP_KEY, map);
        return map;
    }

    public static ORA_missileDiscipline getForShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null || ship.isFighter() || ship.isStation() || ship.isStationModule()
                || !ship.isAlive() || ship.isHulk()) return null;
        IdentityHashMap<ShipAPI, ORA_missileDiscipline> map = getShipMap(engine, true);
        ORA_missileDiscipline ex = map.get(ship);
        if (ex != null) return ex;
        ORA_missileDiscipline d = new ORA_missileDiscipline(ship);
        map.put(ship, d);
        return d;
    }

    static void removeShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) return;
        IdentityHashMap<ShipAPI, ORA_missileDiscipline> map = getShipMap(engine, false);
        if (map != null) map.remove(ship);
        Object ex = engine.getCustomData().get(INDEX_KEY);
        if (ex instanceof SharedMissileIndex) ((SharedMissileIndex) ex).remove(ship);
    }

    private static SharedMissileIndex getIndex(CombatEngineAPI engine) {
        Object ex = engine.getCustomData().get(INDEX_KEY);
        if (ex instanceof SharedMissileIndex) return (SharedMissileIndex) ex;
        SharedMissileIndex idx = new SharedMissileIndex();
        engine.getCustomData().put(INDEX_KEY, idx);
        return idx;
    }

    public void ensureCacheFresh(CombatEngineAPI engine) {
        List<WeaponAPI> all = ship.getAllWeapons();
        int sz = (all != null) ? all.size() : 0;
        if (sz == cachedWeaponCount) return;
        cachedWeaponCount = sz; groupsSynced = false; nextGroupSyncTime = -1f; Arrays.fill(rolePods, 0);
        recordInitialGroupStates(ship.getWeaponGroupsCopy());
        WeaponProfile[] tmp = (sz > 0) ? new WeaponProfile[sz] : EMPTY_PROFILES;
        int k = 0;
        for (int i = 0; i < sz; i++) {
            WeaponProfile p = ORA_missileSpecClassifier.buildProfile(all.get(i));
            if (p != null) { tmp[k++] = p; rolePods[p.role.ordinal()]++; }
        }
        profiles = (k == 0) ? EMPTY_PROFILES : (k == sz ? tmp : Arrays.copyOf(tmp, k));
        if (engine != null) {
            if (k > 0) getIndex(engine).register(ship);
            else if (engine.getCustomData().get(INDEX_KEY) instanceof SharedMissileIndex) {
                ((SharedMissileIndex) engine.getCustomData().get(INDEX_KEY)).remove(ship);
            }
        }
    }

    private void recordInitialGroupStates(List<WeaponGroupAPI> gs) {
        if (gs == null) return;
        for (int i = 0; i < gs.size(); i++) {
            WeaponGroupAPI g = gs.get(i);
            if (g != null && !initialAutofire.containsKey(g)) {
                initialAutofire.put(g, Boolean.valueOf(g.isAutofiring()));
            }
        }
    }

    void restoreAutoToggledGroups() {
        for (int i = 0; i < autoToggled.size(); i++) {
            WeaponGroupAPI g = autoToggled.get(i);
            if (g != null && g.isAutofiring() && !Boolean.TRUE.equals(initialAutofire.get(g))) g.toggleOff();
        }
        autoToggled.clear(); groupsSynced = false; nextGroupSyncTime = -1f;
        lastAuthTime = Float.NaN; cachedInFlight = null; needsBaselineReset = true;
        Arrays.fill(roleCommitUntil, -1f);
        Arrays.fill(roleSalvoStart, -1f);
        Arrays.fill(roleSalvoStagger, 0f);
    }

    public void onAIControlResumed() {
        resetWeaponBaselines();
        groupsSynced = false;
        nextGroupSyncTime = -1f;
        lastAuthTime = Float.NaN;
        cachedInFlight = null;
        needsBaselineReset = false;
    }

    private void resetWeaponBaselines() {
        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i];
            WeaponAPI w = (p != null) ? p.weapon : null;
            if (w == null) continue;
            p.prevAmmo = w.usesAmmo() ? w.getAmmo() : -1;
            p.prevCd = w.usesAmmo() ? -1f : w.getCooldownRemaining();
            p.inBurstPrev = w.isInBurst();
            p.staggerStamped = false;
            p.authThisFrame = false;
            p.chargingThisFrame = false;
        }
        Arrays.fill(roleSalvoStart, -1f);
        Arrays.fill(roleSalvoStagger, 0f);
    }

    private void syncMissileGroups(float now) {
        if (groupsSynced && now < nextGroupSyncTime) return;
        List<WeaponGroupAPI> gs = ship.getWeaponGroupsCopy();
        if (gs == null || gs.isEmpty()) { groupsSynced = true; nextGroupSyncTime = now + GROUP_SYNC_INTERVAL; return; }
        recordInitialGroupStates(gs);
        ShipwideAIFlags f = ship.getAIFlags();
        boolean fluxLim = f != null && (f.hasFlag(AIFlags.DO_NOT_USE_FLUX)
                || f.hasFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS)
                || f.hasFlag(AIFlags.SAFE_VENT));
        if (fluxLim) {
            nextGroupSyncTime = now + 0.5f;
            return;
        }
        WeaponGroupAPI selGroup = ship.getSelectedGroupAPI();
        for (int i = 0; i < gs.size(); i++) {
            WeaponGroupAPI g = gs.get(i);
            if (g == null || g.isAutofiring() || g == selGroup) continue;
            List<WeaponAPI> ws = g.getWeaponsCopy();
            if (ws == null || ws.isEmpty()) continue;
            int n = 0; boolean pure = true;
            for (int j = 0; j < ws.size(); j++) {
                WeaponAPI w = ws.get(j);
                if (w == null || w.isDecorative()) continue;
                if (findCachedProfile(w) == null) { pure = false; break; }
                n++;
            }
            if (pure && n > 0) {
                g.toggleOn();
                if (!Boolean.TRUE.equals(initialAutofire.get(g)) && !autoToggled.contains(g)) autoToggled.add(g);
            }
        }
        groupsSynced = true;
        nextGroupSyncTime = now + GROUP_SYNC_INTERVAL;
    }

    private void beginFrame(CombatEngineAPI engine, float now) {
        boolean fresh = Float.isNaN(lastAuthTime) || Float.compare(lastAuthTime, now) != 0;
        ensureCacheFresh(engine);
        boolean playerNow = (ship.getShipAI() == null);
        if (wasPlayerControlled && !playerNow) needsBaselineReset = true;
        wasPlayerControlled = playerNow;
        if (needsBaselineReset && !playerNow) {
            resetWeaponBaselines();
            groupsSynced = false;
            nextGroupSyncTime = -1f;
            needsBaselineReset = false;
        }
        if (!fresh) return;
        lastAuthTime = now;
        Arrays.fill(unblocked, 0);
        for (int r = 0; r < ROLE_COUNT; r++) {
            if (roleSalvoStart[r] >= 0f && now - roleSalvoStart[r] >= SALVO_WINDOW_SEC) {
                float next = roleSalvoStart[r] + roleSalvoStagger[r];
                if (next > roleNextFire[r]) roleNextFire[r] = next;
                roleSalvoStart[r] = -1f;
                roleSalvoStagger[r] = 0f;
            }
        }
        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i];
            p.authThisFrame = false;
            WeaponAPI w = p.weapon;
            p.chargingThisFrame = (w != null && !w.isDisabled() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f);
            if (p.chargingThisFrame) unblocked[p.role.ordinal()]++;
        }
        cachedInFlight = (engine != null && profiles.length > 0) ? getIndex(engine).counts(engine, ship, now) : null;
    }

    public boolean wouldPassWindow(CombatEngineAPI engine, WeaponAPI w, ShipAPI target, float now) {
        if (engine == null || w == null || w.isDisabled() || ship == null
                || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || ORA_combatAIUtil.isOverloadedOrVenting(ship)) return false;
        ensureCacheFresh(engine);
        WeaponProfile p = findCachedProfile(w);
        if (p == null || (w.usesAmmo() && w.getAmmo() <= 0)) return false;
        if (!ORA_missileSpecClassifier.isValidTarget(target, p.role != MissileRole.PRESSURE)) return false;
        float dist = ORA_missileSpecClassifier.edgeDist(w, target);
        if (ship.getHullLevel() < LAST_STAND_HULL) {
            return dist <= w.getRange() && ORA_missileWindowPolicy.passesFluxSafety(ship, w, true);
        }
        if (!ORA_missileWindowPolicy.passesFluxSafety(ship, w, false)
                || !ORA_missileWindowPolicy.passesTacticalFlags(engine, ship, p, dist)) return false;
        boolean committed = now < roleCommitUntil[p.role.ordinal()];
        float eff = p.liveEffRange();
        float maxDist = committed ? Math.min(Math.max(w.getRange(), eff), eff * 1.08f) : eff;
        if (dist > maxDist) return false;
        return ORA_missileWindowPolicy.passesWindow(
                engine, ship, p, w, target, dist, eff, ORA_combatAIUtil.fluxLevel(ship), committed);
    }

    boolean authorizeAutofireShot(CombatEngineAPI engine, WeaponAPI w, ShipAPI target, float now, ORA_aiTelemetry telemetry) {
        if (engine == null || engine.isPaused() || w == null || w.isDisabled()
                || ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating()
                || ORA_combatAIUtil.isOverloadedOrVenting(ship)) return false;
        beginFrame(engine, now);
        WeaponProfile p = findCachedProfile(w);
        if (p == null) return false;
        if (p.authThisFrame) return true;
        if (w.usesAmmo() && w.getAmmo() <= 0) return false;
        if (ship.getHullLevel() < LAST_STAND_HULL) {
            if (!ORA_missileSpecClassifier.isValidTarget(target, p.role != MissileRole.PRESSURE)
                    || ORA_missileSpecClassifier.edgeDist(w, target) > w.getRange()
                    || !ORA_missileWindowPolicy.passesFluxSafety(ship, w, true)) return false;
            p.authThisFrame = true; return true;
        }
        if (w.getCooldownRemaining() > 0.05f) return false;
        if (w.isInBurst() || (w.isFiring() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) {
            p.authThisFrame = true; return true;
        }
        int r = p.role.ordinal(), maxConc = ORA_missileWindowPolicy.getMaxPerFrame(p, target);
        int active = unblocked[r] - (p.chargingThisFrame ? 1 : 0);
        if (now < roleNextFire[r] || active >= maxConc) return false;
        if (!canFireNow(engine, p, w, true, target, cachedInFlight != null ? cachedInFlight[r] : 0,
                rolePods[r], now < roleCommitUntil[r])) return false;
        if (!p.chargingThisFrame) unblocked[r]++;
        p.authThisFrame = true;
        WeaponGroupAPI grp = ship.getWeaponGroupFor(w);
        boolean altGroup = grp != null && grp.getType() == WeaponGroupType.ALTERNATING;
        stampPacing(p, target, now, unblocked[r] >= maxConc || altGroup || rolePods[r] <= 1);
        return true;
    }

    void enforce(CombatEngineAPI engine, float now, boolean overloadedOrVenting, ShipAPI primaryTarget, ORA_aiTelemetry telemetry) {
        beginFrame(engine, now);
        if (profiles.length == 0) return;
        syncMissileGroups(now);
        boolean lastStand = ship.getHullLevel() < LAST_STAND_HULL;
        WeaponGroupAPI selGroup = ship.getSelectedGroupAPI();
        int[] inFl = (cachedInFlight != null) ? cachedInFlight : getIndex(engine).counts(engine, ship, now);
        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i]; WeaponAPI w = p.weapon;
            if (w == null || w.getSpec() == null || w.getSlot() == null) continue;
            if (overloadedOrVenting) {
                didFire(p, w); p.inBurstPrev = w.isInBurst(); p.staggerStamped = false;
                if (!w.isDisabled()) w.setForceNoFireOneFrame(true);
                continue;
            }
            if (w.isDisabled()) continue;
            int r = p.role.ordinal();
            WeaponGroupAPI grp = ship.getWeaponGroupFor(w);
            boolean auto = grp != null && grp.isAutofiring();
            AutofireAIPlugin pl = (auto && grp != null) ? grp.getAutofirePlugin(w) : null;
            ShipAPI tgt = (pl != null) ? (pl.getTargetMissile() != null ? null : pl.getTargetShip())
                    : (ORA_combatAIUtil.isLiveShip(primaryTarget) ? primaryTarget : null);
            boolean inBurst = w.isInBurst();
            if (didFire(p, w) && !p.inBurstPrev) {
                if (telemetry != null) {
                    telemetry.recordMissileFired(engine, now, w, p.role.name(), tgt,
                            ORA_missileSpecClassifier.edgeDist(w, tgt), inFl[r]);
                }
                if (!p.staggerStamped && !(pl instanceof ORA_missileAutofireAI && roleSalvoStart[r] >= 0f)) {
                    stampPacing(p, tgt, now, true);
                }
            }
            if ((!w.isFiring() && !inBurst) || w.getCooldownRemaining() > 0.05f) p.staggerStamped = false;
            p.inBurstPrev = inBurst;
            // ORA_missileAutofireAI enforces discipline in shouldFire() with zero forceNoFireOneFrame/held spam
            if (pl instanceof ORA_missileAutofireAI || p.authThisFrame || (!auto && grp != null && grp != selGroup)
                    || (w.usesAmmo() && w.getAmmo() <= 0) || inBurst
                    || (w.isFiring() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) continue;
            boolean readyCd = telemetry != null && w.getCooldownRemaining() <= 0.05f;
            int active = unblocked[r] - (p.chargingThisFrame ? 1 : 0);
            if (lastStand) {
                if (!ORA_missileSpecClassifier.isValidTarget(tgt, p.role != MissileRole.PRESSURE)
                        || ORA_missileSpecClassifier.edgeDist(w, tgt) > w.getRange()
                        || !ORA_missileWindowPolicy.passesFluxSafety(ship, w, true)) {
                    w.setForceNoFireOneFrame(true); if (readyCd) telemetry.recordHeldArc();
                }
            } else if (now < roleNextFire[r] || active >= ORA_missileWindowPolicy.getMaxPerFrame(p, tgt)) {
                w.setForceNoFireOneFrame(true); if (readyCd) telemetry.recordHeldStagger();
            } else if (!canFireNow(engine, p, w, auto, tgt, inFl[r], rolePods[r], now < roleCommitUntil[r])) {
                w.setForceNoFireOneFrame(true);
                if (readyCd) {
                    if (!ORA_missileSpecClassifier.isValidTarget(tgt, p.role != MissileRole.PRESSURE)
                            || !ORA_missileSpecClassifier.isTargetInArc(w, p.guidance, p.omniArc, tgt)) telemetry.recordHeldArc();
                    else if (inFl[r] >= ORA_missileWindowPolicy.getMaxInFlight(ship, p, tgt, rolePods[r])) telemetry.recordHeldInFlight();
                    else telemetry.recordHeldWindow();
                }
            } else if (w.getCooldownRemaining() <= 0.05f
                    && (grp == null || auto || grp.getType() != WeaponGroupType.ALTERNATING || grp.getActiveWeapon() == w)) {
                if (!p.chargingThisFrame) unblocked[r]++;
            }
        }
    }

    private void stampPacing(WeaponProfile p, ShipAPI tgt, float now, boolean stampNext) {
        int r = p.role.ordinal();
        float stag = ORA_missileWindowPolicy.getStagger(ship, p, tgt, rolePods[r]);
        float commitEnd = now + Math.max(1.5f, stag + 0.9f);
        if (commitEnd > roleCommitUntil[r]) roleCommitUntil[r] = commitEnd;
        if (stampNext) {
            if (now + stag > roleNextFire[r]) roleNextFire[r] = now + stag;
            roleSalvoStart[r] = -1f;
            roleSalvoStagger[r] = 0f;
            p.staggerStamped = true;
        } else {
            if (roleSalvoStart[r] < 0f) {
                roleSalvoStart[r] = now;
                roleSalvoStagger[r] = stag;
            } else if (stag > roleSalvoStagger[r]) {
                roleSalvoStagger[r] = stag;
            }
        }
    }

    private boolean canFireNow(CombatEngineAPI engine, WeaponProfile p, WeaponAPI w, boolean auto,
            ShipAPI tgt, int inFl, int pods, boolean committed) {
        if (!ORA_missileSpecClassifier.isValidTarget(tgt, p.role != MissileRole.PRESSURE)
                || !ORA_missileSpecClassifier.isTargetInArc(w, p.guidance, p.omniArc, tgt)) return false;
        if (!ORA_missileWindowPolicy.passesFluxSafety(ship, w, false)) return false;
        if (inFl >= ORA_missileWindowPolicy.getMaxInFlight(ship, p, tgt, pods)) return false;
        float dist = ORA_missileSpecClassifier.edgeDist(w, tgt), eff = p.liveEffRange();
        if (!ORA_missileWindowPolicy.passesTacticalFlags(engine, ship, p, dist)) return false;
        if (dist > (committed ? Math.min(Math.max(w.getRange(), eff), eff * 1.08f) : eff)) return false;
        if (!auto) {
            return !(p.role == MissileRole.SHIELD_BREAKER && p.scarce && !w.hasAIHint(AIHints.FIRE_WHEN_INEFFICIENT)
                    && !w.hasAIHint(AIHints.DO_NOT_CONSERVE) && !ORA_combatAIUtil.hasShield(tgt))
                    || (tgt.getHullLevel() < 0.50f && dist <= Math.min(eff * 0.72f, 750f));
        }
        return ORA_missileWindowPolicy.passesWindow(
                engine, ship, p, w, tgt, dist, eff, ORA_combatAIUtil.fluxLevel(ship), committed);
    }

    WeaponProfile findCachedProfile(WeaponAPI w) {
        for (int i = 0; i < profiles.length; i++) if (profiles[i].weapon == w) return profiles[i];
        return null;
    }

    public boolean hasMissileProfile(WeaponAPI w) { return findCachedProfile(w) != null; }

    public float getLiveEffectiveRangeForWeapon(WeaponAPI w) {
        if (w == null) return 0f;
        WeaponProfile p = findCachedProfile(w);
        return (p != null) ? p.liveEffRange() : w.getRange();
    }

    boolean isLongRangeHarassWeapon(WeaponAPI w) {
        WeaponProfile p = findCachedProfile(w);
        return (p != null) ? p.harass : ORA_missileSpecClassifier.classifyHarass(w);
    }

    boolean isGuidedDoNotAimWeapon(WeaponAPI w) {
        WeaponProfile p = findCachedProfile(w);
        return (p != null) ? p.guidedNoAim : (w != null && w.hasAIHint(AIHints.DO_NOT_AIM)
                && (ORA_missileSpecClassifier.classifyGuidance(w) == GuidanceClass.GUIDED
                || ORA_missileSpecClassifier.maxTurnRate(w, ORA_missileSpecClassifier.getMissileSpec(w)) >= 110f));
    }

    float getMaxCachedMissileRange(boolean includeHarass) {
        float maxR = 0f;
        for (int i = 0; i < profiles.length; i++) {
            WeaponProfile p = profiles[i]; WeaponAPI w = p.weapon;
            if ((!includeHarass && p.harass) || w == null || w.isDisabled()
                    || (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f)) continue;
            maxR = Math.max(maxR, p.liveEffRange());
        }
        return maxR;
    }

    public boolean isWeaponReadyAndAuthorizedForSystem(CombatEngineAPI engine, WeaponAPI w, ShipAPI target, float now) {
        if (w == null || w.isDisabled() || w.isPermanentlyDisabled()) return false;
        ensureCacheFresh(engine);
        WeaponProfile p = findCachedProfile(w);
        if (p == null) return true;
        if ((w.usesAmmo() && w.getAmmo() <= 0) || (!w.isFiring() && !w.isInBurst() && w.getCooldownRemaining() > 0.35f)) return false;
        if (!ORA_missileSpecClassifier.isValidTarget(target, p.role != MissileRole.PRESSURE)
                || !ORA_missileSpecClassifier.isTargetInArc(w, p.guidance, p.omniArc, target)) return false;
        float dist = ORA_missileSpecClassifier.edgeDist(w, target), eff = p.liveEffRange();
        return dist <= eff && ORA_missileWindowPolicy.passesTacticalFlags(engine, ship, p, dist)
                && ORA_missileWindowPolicy.passesWindow(engine, ship, p, w, target, dist, eff,
                        ORA_combatAIUtil.fluxLevel(ship), now < roleCommitUntil[p.role.ordinal()]);
    }

    // Public/package delegates preserving existing API contracts
    public static boolean isExemptLauncher(WeaponAPI w) { return ORA_missileSpecClassifier.isExemptLauncher(w); }
    static float computeEffectiveRange(WeaponAPI w) { WeaponProfile p = ORA_missileSpecClassifier.buildProfile(w); return (p != null) ? p.effRange : 0f; }
    static GuidanceClass classifyGuidance(WeaponAPI w) { return ORA_missileSpecClassifier.classifyGuidance(w); }
    public static float computeCommitFlux(WeaponAPI w) { return ORA_missileSpecClassifier.computeCommitFlux(w); }
    static boolean isTargetInArc(WeaponAPI w, GuidanceClass g, boolean omniArc, ShipAPI t) { return ORA_missileSpecClassifier.isTargetInArc(w, g, omniArc, t); }
    static boolean isBarrelAligned(WeaponAPI w, GuidanceClass g, Vector2f aim, ShipAPI t) { return ORA_missileSpecClassifier.isBarrelAligned(w, g, aim, t); }
    static boolean isValidTarget(ShipAPI t, boolean skipPhased) { return ORA_missileSpecClassifier.isValidTarget(t, skipPhased); }

    private static boolean didFire(WeaponProfile p, WeaponAPI w) {
        if (w.usesAmmo()) { int c = w.getAmmo(); boolean f = p.prevAmmo >= 0 && c < p.prevAmmo; p.prevAmmo = c; return f; }
        float cd = w.getCooldownRemaining(); boolean f = p.prevCd >= 0f && cd > p.prevCd + 0.25f; p.prevCd = cd; return f;
    }
}
