package data.scripts.ai;

import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.loading.*;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lazywizard.lazylib.*;
import org.lwjgl.util.vector.Vector2f;

/**
 * Spec-driven missile/launcher fire discipline for ORA ships.
 * ORA_missileAutofireAI weapons authorize synchronously via authorizeAutofireShot() with zero
 * forceNoFireOneFrame spam; enforce() handles firing telemetry and non-ORA-autofire safety only.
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
        final float rawRange, effRange;
        int prevAmmo;
        float prevCd;
        boolean inBurstPrev, authThisFrame, staggerStamped;

        WeaponProfile(WeaponAPI w, MissileRole role, GuidanceClass g, boolean scarce, boolean harass,
                boolean guidedNoAim, boolean omniArc, int salvo, float rawRange, float effRange) {
            this.weapon = w; this.role = role; this.guidance = g;
            this.scarce = scarce; this.harass = harass; this.guidedNoAim = guidedNoAim; this.omniArc = omniArc;
            this.salvo = salvo; this.rawRange = rawRange; this.effRange = effRange;
            this.prevAmmo = w.usesAmmo() ? w.getAmmo() : -1;
            this.prevCd = w.usesAmmo() ? -1f : w.getCooldownRemaining();
            this.inBurstPrev = w.isInBurst();
        }
        float liveEffRange() {
            float live = weapon.getRange();
            return (live <= 0f || rawRange <= 0f || Math.abs(live - rawRange) < 1f) ? effRange : Math.max(300f, effRange * (live / rawRange));
        }
    }
    private static final int ROLE_COUNT = MissileRole.values().length;
    private static final float LAST_STAND_HULL = 0.35f;
    private static final String INDEX_KEY = "ORA_missile_discipline_index", SHIP_DISC_PREFIX = "ORA_missile_disc_";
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
            for (int i = ships.size() - 1; i >= 0; i--) {
                ShipAPI s = ships.get(i);
                if (s == null || !s.isAlive() || s.isHulk() || s.isExpired()) remove(s); else Arrays.fill(byShip.get(s), 0);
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
                    Object d = engine.getCustomData().get(SHIP_DISC_PREFIX + src.getId());
                    WeaponProfile p = (d instanceof ORA_missileDiscipline) ? ((ORA_missileDiscipline) d).findCachedProfile(w) : null;
                    r = (p != null) ? p.role : (isExemptLauncher(w) ? MissileRole.NONE
                            : resolveRole(w, resolveDamageType(w, getMissileSpec(w)), isScarce(w, Math.max(1, w.getSpec().getBurstSize()))));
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
    private final int[] rolePods = new int[ROLE_COUNT], unblocked = new int[ROLE_COUNT];
    private float lastAuthTime = Float.NaN, lastEnforceTime = Float.NaN;
    private int[] cachedInFlight;
    private final ArrayList<WeaponGroupAPI> autoToggled = new ArrayList<>(4);
    private boolean groupsSynced;

    ORA_missileDiscipline(ShipAPI ship) {
        this.ship = ship;
        Arrays.fill(roleNextFire, -1f);
        Arrays.fill(roleCommitUntil, -1f);
    }
    public static ORA_missileDiscipline getForShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null || ship.isFighter() || ship.isStation() || ship.isStationModule()
                || !ship.isAlive() || ship.isHulk() || ship.isRetreating()) return null;
        String key = SHIP_DISC_PREFIX + ship.getId();
        Object ex = engine.getCustomData().get(key);
        if (ex instanceof ORA_missileDiscipline) return (ORA_missileDiscipline) ex;
        ORA_missileDiscipline d = new ORA_missileDiscipline(ship);
        engine.getCustomData().put(key, d);
        return d;
    }
    static void removeShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) return;
        engine.getCustomData().remove(SHIP_DISC_PREFIX + ship.getId());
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
    void ensureCacheFresh(CombatEngineAPI engine) {
        List<WeaponAPI> all = ship.getAllWeapons();
        int sz = (all != null) ? all.size() : 0;
        if (sz == cachedWeaponCount) return;
        cachedWeaponCount = sz; groupsSynced = false; Arrays.fill(rolePods, 0);
        WeaponProfile[] tmp = (sz > 0) ? new WeaponProfile[sz] : EMPTY_PROFILES;
        int k = 0;
        for (int i = 0; i < sz; i++) { WeaponProfile p = buildProfile(all.get(i)); if (p != null) { tmp[k++] = p; rolePods[p.role.ordinal()]++; } }
        profiles = (k == 0) ? EMPTY_PROFILES : (k == sz ? tmp : Arrays.copyOf(tmp, k));
        if (engine != null) {
            if (k > 0) getIndex(engine).register(ship);
            else if (engine.getCustomData().get(INDEX_KEY) instanceof SharedMissileIndex) ((SharedMissileIndex) engine.getCustomData().get(INDEX_KEY)).remove(ship);
        }
    }
    void restoreAutoToggledGroups() {
        for (int i = 0; i < autoToggled.size(); i++) { WeaponGroupAPI g = autoToggled.get(i); if (g != null && g.isAutofiring()) g.toggleOff(); }
        autoToggled.clear(); groupsSynced = false; lastAuthTime = Float.NaN; lastEnforceTime = Float.NaN; cachedInFlight = null;
        Arrays.fill(roleCommitUntil, -1f);
    }
    private void syncMissileGroups() {
        List<WeaponGroupAPI> gs = ship.getWeaponGroupsCopy();
        if (gs == null || gs.isEmpty()) { groupsSynced = true; return; }
        ShipwideAIFlags f = (ship.getShipAI() != null) ? ship.getShipAI().getAIFlags() : null;
        boolean fluxLim = f != null && (f.hasFlag(AIFlags.DO_NOT_USE_FLUX) || f.hasFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS));
        for (int i = 0; i < gs.size(); i++) {
            WeaponGroupAPI g = gs.get(i);
            List<WeaponAPI> ws = (g != null && !g.isAutofiring()) ? g.getWeaponsCopy() : null;
            if (ws == null || ws.isEmpty()) continue;
            int n = 0; boolean pure = true, allMis = true;
            for (int j = 0; j < ws.size(); j++) {
                WeaponAPI w = ws.get(j);
                if (w == null || w.isDecorative()) continue;
                if (findCachedProfile(w) == null) { pure = false; break; }
                if (w.getType() != WeaponType.MISSILE) allMis = false;
                n++;
            }
            if (pure && n > 0 && (allMis || (!groupsSynced && !fluxLim))) { g.toggleOn(); if (!autoToggled.contains(g)) autoToggled.add(g); }
        }
        if (!fluxLim) groupsSynced = true;
    }
    private void beginFrame(CombatEngineAPI engine, float now) {
        boolean fresh = Float.isNaN(lastAuthTime) || Float.compare(lastAuthTime, now) != 0 || Float.compare(lastEnforceTime, now) == 0;
        ensureCacheFresh(engine);
        if (!fresh) return;
        lastAuthTime = now; lastEnforceTime = Float.NaN; Arrays.fill(unblocked, 0);
        for (int i = 0; i < profiles.length; i++) profiles[i].authThisFrame = false;
        cachedInFlight = (engine != null && profiles.length > 0) ? getIndex(engine).counts(engine, ship, now) : null;
    }

    boolean authorizeAutofireShot(CombatEngineAPI engine, WeaponAPI w, ShipAPI target, float now, ORA_aiTelemetry telemetry) {
        if (engine == null || engine.isPaused() || w == null || w.isDisabled()
                || ship == null || !ship.isAlive() || ship.isHulk() || ship.isRetreating() || isOvOrVent(ship)) return false;
        beginFrame(engine, now);
        WeaponProfile p = findCachedProfile(w);
        if (p == null) return false;
        if (p.authThisFrame) return true;
        if (w.usesAmmo() && w.getAmmo() <= 0) return false;
        if (ship.getHullLevel() < LAST_STAND_HULL) {
            if (!isValidTarget(target, p.role != MissileRole.PRESSURE) || edgeDist(w, target) > w.getRange()) return false;
            p.authThisFrame = true; return true;
        }
        if (w.getCooldownRemaining() > 0.05f) return false;
        if (w.isInBurst() || (w.isFiring() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) { p.authThisFrame = true; return true; }
        int r = p.role.ordinal(), maxConc = getMaxPerFrame(p, target);
        if (now < roleNextFire[r] || unblocked[r] >= maxConc) return false;
        if (!canFireNow(engine, p, w, true, target, cachedInFlight != null ? cachedInFlight[r] : 0, rolePods[r], now < roleCommitUntil[r])) return false;
        unblocked[r]++; p.authThisFrame = true;
        stampPacing(p, target, now, unblocked[r] >= maxConc);
        return true;
    }

    void enforce(CombatEngineAPI engine, float now, boolean overloadedOrVenting, ShipAPI primaryTarget, ORA_aiTelemetry telemetry) {
        beginFrame(engine, now);
        if (profiles.length == 0) { lastEnforceTime = now; return; }
        syncMissileGroups();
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
                    : ((primaryTarget != null && primaryTarget.isAlive() && !primaryTarget.isHulk()) ? primaryTarget : null);
            boolean inBurst = w.isInBurst();
            if (didFire(p, w) && !p.inBurstPrev) {
                if (telemetry != null) telemetry.recordMissileFired(engine, now, w, p.role.name(), tgt, edgeDist(w, tgt), inFl[r]);
                if (!p.staggerStamped) stampPacing(p, tgt, now, true);
            }
            if ((!w.isFiring() && !inBurst) || w.getCooldownRemaining() > 0.05f) p.staggerStamped = false;
            p.inBurstPrev = inBurst;
            // ORA_missileAutofireAI enforces discipline in shouldFire() with zero forceNoFireOneFrame/held spam
            if (pl instanceof ORA_missileAutofireAI || p.authThisFrame || (!auto && grp != null && grp != selGroup)
                    || (w.usesAmmo() && w.getAmmo() <= 0) || inBurst
                    || (w.isFiring() && w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f)) continue;
            boolean readyCd = telemetry != null && w.getCooldownRemaining() <= 0.05f;
            if (lastStand) {
                if (!isValidTarget(tgt, p.role != MissileRole.PRESSURE) || edgeDist(w, tgt) > w.getRange()) { w.setForceNoFireOneFrame(true); if (readyCd) telemetry.recordHeldArc(); }
            } else if (now < roleNextFire[r] || unblocked[r] >= getMaxPerFrame(p, tgt)) {
                w.setForceNoFireOneFrame(true); if (readyCd) telemetry.recordHeldStagger();
            } else if (!canFireNow(engine, p, w, auto, tgt, inFl[r], rolePods[r], now < roleCommitUntil[r])) {
                w.setForceNoFireOneFrame(true);
                if (readyCd) {
                    if (!isValidTarget(tgt, p.role != MissileRole.PRESSURE) || !isTargetInArc(w, p.guidance, p.omniArc, tgt)) telemetry.recordHeldArc();
                    else if (inFl[r] >= getMaxInFlight(p, tgt, rolePods[r])) telemetry.recordHeldInFlight();
                    else telemetry.recordHeldWindow();
                }
            } else if (w.getCooldownRemaining() <= 0.05f && (grp == null || auto || grp.getType() != WeaponGroupType.ALTERNATING || grp.getActiveWeapon() == w)) {
                unblocked[r]++;
            }
        }
        lastEnforceTime = now;
    }

    private void stampPacing(WeaponProfile p, ShipAPI tgt, float now, boolean stampNext) {
        int r = p.role.ordinal();
        float stag = getStagger(p, tgt, rolePods[r]);
        if (now + Math.max(1.5f, stag + 0.9f) > roleCommitUntil[r]) roleCommitUntil[r] = now + Math.max(1.5f, stag + 0.9f);
        if (stampNext) { if (now + stag > roleNextFire[r]) roleNextFire[r] = now + stag; p.staggerStamped = true; }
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
        return (p != null) ? p.harass : classifyHarass(w);
    }
    boolean isGuidedDoNotAimWeapon(WeaponAPI w) {
        WeaponProfile p = findCachedProfile(w);
        return (p != null) ? p.guidedNoAim : (w != null && w.hasAIHint(AIHints.DO_NOT_AIM)
                && (classifyGuidance(w) == GuidanceClass.GUIDED || maxTurnRate(w, getMissileSpec(w)) >= 110f));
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
        if (!isValidTarget(target, p.role != MissileRole.PRESSURE) || !isTargetInArc(w, p.guidance, p.omniArc, target)) return false;
        float dist = edgeDist(w, target), eff = p.liveEffRange();
        return dist <= eff && passesWindow(engine, p, w, target, dist, eff, fluxOf(ship), now < roleCommitUntil[p.role.ordinal()]);
    }

    public static boolean isExemptLauncher(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.getSpec() == null || w.getSlot() == null || w.getId() == null) return true;
        if (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY) || w.hasAIHint(AIHints.PD_ALSO) || w.hasAIHint(AIHints.ANTI_FTR)
                || w.hasAIHint(AIHints.SYSTEM) || w.hasAIHint(AIHints.NO_MANUAL_FIRE) || w.hasAIHint(AIHints.BOMB)) return true;
        MissileSpecAPI ms = getMissileSpec(w);
        String mt = (ms != null) ? ms.getTypeString() : null;
        if ("FLARE".equals(mt) || "FLARE_SEEKER".equals(mt) || "FLARE_JAMMER".equals(mt) || "PHASE_MINE".equals(mt)
                || "PHASE_CHARGE".equals(mt) || "BOMB".equals(mt) || "BOMB_WITH_SLOW".equals(mt)) return true;
        if (w.getType() == WeaponType.MISSILE) return false;
        if (ms == null) return true;
        float dmg = (w.getDerivedStats() != null) ? w.getDerivedStats().getDamagePerShot() : (w.getDamage() != null ? w.getDamage().getDamage() : 0f);
        return !(w.usesAmmo() || dmg >= 500f || w.hasAIHint(AIHints.STRIKE) || w.hasAIHint(AIHints.CONSERVE_ALL)
                || w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR) || w.hasAIHint(AIHints.USE_LESS_VS_SHIELDS)
                || w.hasAIHint(AIHints.GUIDED_POOR) || w.hasAIHint(AIHints.HEATSEEKER) || w.hasAIHint(AIHints.CONSERVE_1)
                || w.hasAIHint(AIHints.CONSERVE_2) || w.hasAIHint(AIHints.CONSERVE_3) || w.hasAIHint(AIHints.CONSERVE_4) || w.hasAIHint(AIHints.CONSERVE_5));
    }
    static float computeEffectiveRange(WeaponAPI w) { WeaponProfile p = buildProfile(w); return (p != null) ? p.effRange : 0f; }
    private static WeaponProfile buildProfile(WeaponAPI w) {
        if (isExemptLauncher(w)) return null;
        WeaponSpecAPI spec = w.getSpec(); MissileSpecAPI ms = getMissileSpec(w);
        int burst = Math.max(1, spec.getBurstSize()), mirv = 1, barrels = 1;
        boolean scarce = isScarce(w, burst), harass = classifyHarass(w);
        MissileRole role = resolveRole(w, resolveDamageType(w, ms), scarce);
        if (role == MissileRole.NONE) return null;
        GuidanceClass g = classifyGuidance(w);
        float raw = Math.max(300f, w.getRange());
        JSONObject beh = (ms != null) ? ms.getBehaviorJSON() : null;
        float demTrig = extractDemTriggerDist(beh);
        float eff = (demTrig >= 0f) ? Math.min(raw * 0.95f + demTrig, 3750f)
                : (g == GuidanceClass.UNGUIDED) ? Math.min(raw * 0.92f, role == MissileRole.PRESSURE ? 1380f : 1150f)
                : (g == GuidanceClass.POORLY_GUIDED) ? ((role == MissileRole.SHIELD_BREAKER && (!scarce || raw >= 1500f)) ? Math.min(raw * 0.95f, 2250f) : Math.min(raw * 0.95f, role == MissileRole.PRESSURE ? 1350f : 1180f))
                : (harass && role == MissileRole.PRESSURE) ? Math.min(raw * 0.95f, 3750f)
                : ((role == MissileRole.SHIELD_BREAKER || role == MissileRole.STRIKE_FINISHER) && raw > 2500f) ? Math.min(raw * 0.95f, 2400f) : raw * 0.95f;
        if (beh != null && "MIRV".equals(beh.optString("behavior", ""))) mirv = Math.max(1, beh.optInt("numShots", 1));
        if (spec instanceof ProjectileWeaponSpecAPI) {
            String bm = ((ProjectileWeaponSpecAPI) spec).getBarrelModeString();
            if ("DUAL".equals(bm)) barrels = 2;
            else if ("LINKED".equals(bm)) { List<Float> o = w.getSlot().isHardpoint() ? spec.getHardpointAngleOffsets() : spec.getTurretAngleOffsets(); if (o != null && !o.isEmpty()) barrels = o.size(); }
        }
        return new WeaponProfile(w, role, g, scarce, harass, w.hasAIHint(AIHints.DO_NOT_AIM) && (g == GuidanceClass.GUIDED || maxTurnRate(w, ms) >= 110f),
                w.hasAIHint(AIHints.DO_NOT_AIM) || w.getSlot().getArc() >= 359f, Math.max(1, Math.min(36, burst * barrels * mirv)), raw, Math.max(300f, eff));
    }

    private static float extractDemTriggerDist(JSONObject beh) {
        if (beh == null) return -1f;
        String payloadId = beh.optString("payloadWeaponId", "");
        if (payloadId == null || payloadId.isEmpty()) return -1f;
        JSONArray arr = beh.optJSONArray("triggerDistance");
        if (arr == null || arr.length() == 0) return Math.max(0f, (float) beh.optDouble("triggerDistance", 0.0));
        float maxTrig = 0f;
        for (int i = 0; i < arr.length(); i++) maxTrig = Math.max(maxTrig, (float) arr.optDouble(i, 0.0));
        return maxTrig;
    }

    private static boolean classifyHarass(WeaponAPI w) {
        if (w == null || w.getType() != WeaponType.MISSILE || isExemptLauncher(w)) return false;
        float baseR = (w.getSpec() != null && w.getSpec().getMaxRange() > 0f) ? w.getSpec().getMaxRange() : w.getRange();
        return w.hasAIHint(AIHints.HEATSEEKER) || (w.hasAIHint(AIHints.DO_NOT_AIM) && baseR >= 1800f) || baseR >= 2200f;
    }
    private static boolean isScarce(WeaponAPI w, int burst) {
        WeaponSpecAPI s = w.getSpec();
        if (!w.usesAmmo() || w.hasAIHint(AIHints.DO_NOT_CONSERVE) || w.getAmmoPerSecond() >= 0.15f || (s != null && s.getAmmoPerSecond() > 0f)) return false;
        int specMax = (s != null && s.getMaxAmmo() > 0) ? s.getMaxAmmo() : w.getMaxAmmo();
        return specMax < 30 && (specMax / (float) Math.max(1, burst)) < 8.0f;
    }
    private static MissileRole resolveRole(WeaponAPI w, DamageType dt, boolean scarce) {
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
            return (tr >= 60f || w.hasAIHint(AIHints.DO_NOT_AIM) || w.hasAIHint(AIHints.GUIDED_POOR)) ? GuidanceClass.POORLY_GUIDED : GuidanceClass.UNGUIDED;
        }
        return w.hasAIHint(AIHints.GUIDED_POOR) ? GuidanceClass.POORLY_GUIDED : GuidanceClass.GUIDED;
    }

    private float liveRateScale(WeaponProfile p) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || p.weapon == null) return 1f;
        float rof = (p.weapon.getType() == WeaponType.MISSILE && st.getMissileRoFMult() != null) ? st.getMissileRoFMult().getModifiedValue()
                : (p.weapon.getType() == WeaponType.ENERGY && st.getEnergyRoFMult() != null ? st.getEnergyRoFMult().getModifiedValue() : 1f);
        return Math.max(1.0f, Math.min(2.2f, rof * ((st.getTimeMult() != null) ? st.getTimeMult().getModifiedValue() : 1f)));
    }
    private float getStagger(WeaponProfile p, ShipAPI tgt, int pods) {
        boolean cap = tgt != null && tgt.isCapital(), cr = tgt != null && tgt.isCruiser();
        float base = (p.role == MissileRole.SHIELD_BREAKER) ? (!p.scarce ? (cap ? 0.50f : (cr ? 0.80f : 1.15f)) : (cap ? 0.85f : (cr ? 1.15f : 1.65f)))
                : (p.role == MissileRole.STRIKE_FINISHER) ? ((cap && tgt.getHullLevel() > 0.35f && isVulnerable(tgt)) ? 0.45f : ((cap || cr) ? 0.95f : 1.40f))
                : (p.role == MissileRole.ARMOR_BREAKER) ? (cap ? 0.75f : 1.25f)
                : (p.harass ? 1.05f : (p.weapon.getCooldown() >= 1.0f ? (cap ? 0.55f : 0.85f) : 0.28f));
        return ((pods >= 4) ? Math.max(0.25f, base * 0.65f) : base) / liveRateScale(p);
    }
    private static int getMaxPerFrame(WeaponProfile p, ShipAPI tgt) {
        if (tgt == null) return 1;
        if (p.role == MissileRole.STRIKE_FINISHER && tgt.isCapital() && tgt.getHullLevel() > 0.35f && isVulnerable(tgt)) return 2;
        return ((tgt.isCapital() || tgt.isCruiser()) && (p.role == MissileRole.SHIELD_BREAKER || p.role == MissileRole.PRESSURE
                || (p.role == MissileRole.ARMOR_BREAKER && !p.scarce))) ? 2 : 1;
    }
    private int getMaxInFlight(WeaponProfile p, ShipAPI tgt, int pods) {
        int s = p.salvo, n = Math.max(1, pods);
        boolean cap = tgt != null && tgt.isCapital(), cr = tgt != null && tgt.isCruiser();
        int base = (p.role == MissileRole.SHIELD_BREAKER)
                ? (!p.scarce ? Math.min(56, Math.max(cap ? 18 : 12, s * ((s >= 10) ? (cap ? 2 : 1) : (cap ? 3 : 2))))
                        : Math.max(cap ? 6 : (cr ? 4 : 2), s * (cap ? Math.min(n, 3) : (cr ? Math.min(n, 2) : 1))))
                : (p.role == MissileRole.ARMOR_BREAKER) ? Math.max(cap ? 6 : 3, s * Math.min(n, cap ? 3 : 2))
                : (p.role == MissileRole.STRIKE_FINISHER)
                        ? Math.max(cap ? 4 : (cr ? 3 : 2), s * Math.max(1, cap ? Math.min(n, isVulnerable(tgt) ? 4 : 2) : (cr ? Math.min(n, isVulnerable(tgt) ? 3 : 2) : 1)))
                : (p.harass ? Math.max(cap ? 10 : 6, s * Math.max(2, Math.min(n, cap ? 6 : 4)))
                        : Math.min(72, Math.max(cap ? 32 : (cr ? 26 : 20), s * Math.max(cap ? 3 : 2, Math.min(n, 5)))));
        return Math.round(base * liveRateScale(p));
    }

    private boolean canFireNow(CombatEngineAPI engine, WeaponProfile p, WeaponAPI w, boolean auto,
            ShipAPI tgt, int inFl, int pods, boolean committed) {
        if (!isValidTarget(tgt, p.role != MissileRole.PRESSURE) || !isTargetInArc(w, p.guidance, p.omniArc, tgt)) return false;
        float ownFlux = fluxOf(ship), shotFlux = Math.max(0f, w.getFluxCostToFire());
        if (shotFlux > 0f && ship.getFluxTracker() != null && ship.getFluxTracker().getMaxFlux() > 0f) {
            float frac = shotFlux / ship.getFluxTracker().getMaxFlux();
            float cap = (ship.getSystem() != null && ship.getSystem().isActive() && "ora_solid".equals(ship.getSystem().getId())) ? 0.92f : 0.88f;
            if (ownFlux + frac > cap || (frac >= 0.15f && ownFlux >= cap - 0.10f)) return false;
        }
        if (inFl >= getMaxInFlight(p, tgt, pods)) return false;
        float dist = edgeDist(w, tgt), eff = p.liveEffRange();
        if (dist > (committed ? Math.min(w.getRange(), eff * 1.08f) : eff)) return false;
        if (!auto) {
            return !(p.role == MissileRole.SHIELD_BREAKER && p.scarce && !w.hasAIHint(AIHints.FIRE_WHEN_INEFFICIENT)
                    && !w.hasAIHint(AIHints.DO_NOT_CONSERVE) && !hasShield(tgt)) || (tgt.getHullLevel() < 0.50f && dist <= Math.min(eff * 0.72f, 750f));
        }
        return passesWindow(engine, p, w, tgt, dist, eff, ownFlux, committed);
    }
    private boolean passesWindow(CombatEngineAPI engine, WeaponProfile p, WeaponAPI w, ShipAPI tgt,
            float dist, float eff, float ownFlux, boolean committed) {
        boolean hasSh = hasShield(tgt), ov = isOvOrVent(tgt), shOn = hasSh && !ov && tgt.getShield().isOn();
        boolean fireIneff = w.hasAIHint(AIHints.FIRE_WHEN_INEFFICIENT), vsFrig = w.hasAIHint(AIHints.USE_VS_FRIGATES);
        float tFlux = fluxOf(tgt), tHull = tgt.getHullLevel(), close = Math.min(eff * 0.72f, 750f), hyst = committed ? 0.10f : 0f;
        int burst = (w.getSpec() != null) ? Math.max(1, w.getSpec().getBurstSize()) : 1;
        boolean regenOk = !p.scarce && (!w.usesAmmo() || w.getAmmo() >= burst);
        if (w.hasAIHint(AIHints.DO_NOT_CONSERVE)) return !(p.role == MissileRole.SHIELD_BREAKER && !fireIneff && hasSh && !shOn) || regenOk;
        switch (p.role) {
            case SHIELD_BREAKER:
                if (shOn) return committed || (!p.scarce ? (tFlux >= 0.05f || dist <= eff * 0.92f)
                        : (tgt.isFrigate() ? (vsFrig || tFlux >= 0.12f || dist <= close) : (tFlux >= 0.05f || dist <= eff * 0.90f)));
                if (!hasSh) return fireIneff || regenOk || (!p.scarce
                        ? ((vsFrig || !(tgt.isFrigate() && dist > 850f)) && (tHull < 0.75f || dist <= close))
                        : (tHull < 0.50f && dist <= close));
                return fireIneff || regenOk;
            case ARMOR_BREAKER:
                return fireIneff || !shOn || ov || tFlux >= (0.55f - hyst)
                        || (!p.scarce && (tgt.isCapital() || tgt.isCruiser() || vsFrig) && tFlux >= (0.45f - hyst));
            case STRIKE_FINISHER: {
                if (fireIneff) return true;
                boolean narrow = isShieldBypassable(w, tgt), tankFrig = isShieldTankFrigate(tgt);
                if (!p.scarce) {
                    if (ov || !shOn || narrow) return true;
                    if (tankFrig && tFlux < (0.55f - hyst)) return false;
                    return tFlux >= (0.40f - hyst) || (tHull < 0.55f && tFlux >= (0.30f - hyst))
                            || ((tgt.isCruiser() || tgt.isCapital()) && dist <= eff * 0.85f && tFlux >= (0.30f - hyst) && ownFlux < 0.65f);
                }
                if (tankFrig && shOn && !ov && tFlux < (0.65f - hyst)) return false;
                if (tgt.isFrigate() && !vsFrig) {
                    if (shOn && !ov && !narrow && tFlux < (0.55f - hyst)) return false;
                    if ((tgt.getDeployCost() <= 5f || tgt.getMaxHitpoints() <= 1600f) && hasBetterTarget(engine, w, eff)) return false;
                }
                if (shOn && !ov && !narrow && tFlux < (0.35f - hyst)) return false;
                return ov || !shOn || narrow || tFlux >= (0.55f - hyst) || tHull < 0.55f || (dist <= close * 0.70f && tFlux >= (0.40f - hyst));
            }
            default:
                if (p.harass) return true;
                if (!committed && !vsFrig && tgt.isFrigate() && dist > 750f && shOn && tFlux < 0.25f) return false;
                return !(w.usesAmmo() && p.scarce && w.getAmmo() <= Math.max(5, burst * 2))
                        || (!shOn || ov || tFlux >= (0.15f - hyst) || dist <= close);
        }
    }

    static boolean isTargetInArc(WeaponAPI w, GuidanceClass g, boolean omniArc, ShipAPI t) {
        if (omniArc) return true;
        if (w == null || t == null || t.getLocation() == null) return false;
        float angR = (float) Math.toDegrees(Math.atan2(t.getCollisionRadius(), Math.max(100f, MathUtils.getDistance(w.getLocation(), t.getLocation()))));
        return w.distanceFromArc(t.getLocation()) <= ((g == GuidanceClass.UNGUIDED ? 8f : (g == GuidanceClass.POORLY_GUIDED ? 15f : 20f)) + angR);
    }
    static boolean isBarrelAligned(WeaponAPI w, GuidanceClass g, Vector2f aim, ShipAPI t) {
        if (w == null || t == null || t.getLocation() == null) return false;
        if (w.hasAIHint(AIHints.DO_NOT_AIM)) return true;
        Vector2f m = (w.getFirePoint(0) != null) ? w.getFirePoint(0) : w.getLocation();
        if (m == null) return false;
        float aimAng = VectorUtils.getAngle(m, aim != null ? aim : t.getLocation());
        float angR = (float) Math.toDegrees(Math.atan2(t.getCollisionRadius(), Math.max(100f, MathUtils.getDistance(m, t.getLocation()))));
        float cone = (g == GuidanceClass.UNGUIDED) ? Math.max(5f, Math.min(12f, w.getCurrSpread() * 0.5f + 5f))
                : (g == GuidanceClass.POORLY_GUIDED ? Math.max(18f, Math.min(25f, w.getCurrSpread() * 0.5f + 18f)) : 30f);
        return Math.abs(MathUtils.getShortestRotation(w.getCurrAngle(), aimAng)) <= (cone + angR);
    }
    static boolean isValidTarget(ShipAPI t, boolean skipPhased) { return t != null && t.isAlive() && !t.isHulk() && !t.isFighter() && (!skipPhased || !t.isPhased()); }
    private static boolean didFire(WeaponProfile p, WeaponAPI w) {
        if (w.usesAmmo()) { int c = w.getAmmo(); boolean f = p.prevAmmo >= 0 && c < p.prevAmmo; p.prevAmmo = c; return f; }
        float cd = w.getCooldownRemaining(); boolean f = p.prevCd >= 0f && cd > p.prevCd + 0.25f; p.prevCd = cd; return f;
    }
    private boolean hasBetterTarget(CombatEngineAPI engine, WeaponAPI w, float eff) {
        List<ShipAPI> ss = (engine != null && w != null && w.getLocation() != null) ? engine.getShips() : null;
        if (ss == null) return false;
        FogOfWarAPI fog = ship.isDrone() ? null : engine.getFogOfWar(ship.getOwner());
        Vector2f o = w.getLocation(); float range = Math.max(eff * 1.35f, 2200f);
        for (int i = 0, n = ss.size(); i < n; i++) {
            ShipAPI s = ss.get(i);
            if (s == null || s.getOwner() == ship.getOwner() || !s.isAlive() || s.isHulk() || s.isFighter()
                    || s.isDrone() || s.isShuttlePod() || s.isFrigate() || s.getLocation() == null || (fog != null && !fog.isVisible(s))) continue;
            float m = range + s.getCollisionRadius(), dx = s.getLocation().x - o.x, dy = s.getLocation().y - o.y;
            if (dx * dx + dy * dy <= m * m) return true;
        }
        return false;
    }
    private static boolean isShieldBypassable(WeaponAPI w, ShipAPI t) {
        ShieldAPI sh = (t != null) ? t.getShield() : null;
        return sh == null || !sh.isOn() || sh.getArc() <= 105f || sh.getActiveArc() <= 90f || (w != null && w.getLocation() != null && !sh.isWithinArc(w.getLocation()));
    }
    private static boolean isShieldTankFrigate(ShipAPI t) {
        if (t == null || !t.isFrigate() || t.getShield() == null || !t.getShield().isOn()) return false;
        float m = (t.getMutableStats() != null && t.getMutableStats().getShieldDamageTakenMult() != null) ? t.getMutableStats().getShieldDamageTakenMult().getModifiedValue() : 1f;
        return t.getShield().getArc() >= 270f && (t.getShield().getFluxPerPointOfDamage() * m) <= 0.65f;
    }
    private static boolean hasShield(ShipAPI t) { ShieldAPI sh = (t != null) ? t.getShield() : null; return sh != null && sh.getType() != null && sh.getType() != ShieldType.NONE && sh.getType() != ShieldType.PHASE; }
    private static boolean isOvOrVent(ShipAPI t) { return t != null && t.getFluxTracker() != null && t.getFluxTracker().isOverloadedOrVenting(); }
    private static boolean isVulnerable(ShipAPI t) { return t != null && (isOvOrVent(t) || !hasShield(t) || !t.getShield().isOn()); }
    private static float fluxOf(ShipAPI s) { return (s != null && s.getFluxTracker() != null && s.getFluxTracker().getMaxFlux() > 0f) ? s.getFluxTracker().getFluxLevel() : 0f; }
    private static float edgeDist(WeaponAPI w, ShipAPI t) { return (w != null && t != null && w.getLocation() != null && t.getLocation() != null) ? Math.max(0f, MathUtils.getDistance(w.getLocation(), t.getLocation()) - t.getCollisionRadius()) : Float.MAX_VALUE; }
    private static MissileSpecAPI getMissileSpec(WeaponAPI w) { return (w != null && w.getSpec() != null && w.getSpec().getProjectileSpec() instanceof MissileSpecAPI) ? (MissileSpecAPI) w.getSpec().getProjectileSpec() : null; }
    private static float maxTurnRate(WeaponAPI w, MissileSpecAPI ms) {
        if (ms == null || ms.getHullSpec() == null || ms.getHullSpec().getEngineSpec() == null) return 0f;
        float raw = Math.max(0f, ms.getHullSpec().getEngineSpec().getMaxTurnRate()); ShipAPI o = (w != null) ? w.getShip() : null;
        return (raw > 0f && o != null && o.getMutableStats() != null && o.getMutableStats().getMissileMaxTurnRateBonus() != null)
                ? Math.max(0f, o.getMutableStats().getMissileMaxTurnRateBonus().computeEffective(raw)) : raw;
    }
    private static DamageType resolveDamageType(WeaponAPI w, MissileSpecAPI ms) {
        DamageType dt = w.getDamageType();
        if (dt != null && dt != DamageType.OTHER) return dt;
        return (ms != null && ms.getDamage() != null && ms.getDamage().getType() != null && ms.getDamage().getType() != DamageType.OTHER) ? ms.getDamage().getType() : (dt != null ? dt : DamageType.OTHER);
    }
}
