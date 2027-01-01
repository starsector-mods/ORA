package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseCombatLayeredRenderingPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEngineLayers;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_combatAIUtil;
import java.awt.Color;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.lwjgl.opengl.GL11;
import org.lwjgl.util.vector.Vector2f;

public class ORA_coordinationStats extends BaseShipSystemScript {

    private static final String STATE_PREFIX = "ORA_coordination_state_";
    private static final String ACTIVE_AURAS_KEY = "ORA_coordination_active_auras";
    private static final String RENDERER_KEY = "ORA_coordination_tether_renderer";
    private static final String ALLY_STATES_KEY = "ORA_coordination_ally_states";
    private static final String AURA_MOD_ID = "ora_coordination_aura";

    private static final float CAPITAL_AREA = 1500f;
    private static final float CRUISER_AREA = 1200f;
    private static final float DESTROYER_AREA = 900f;

    public static final int TIER_DESTROYER = 1;
    public static final int TIER_CRUISER = 2;
    public static final int TIER_CAPITAL = 3;

    // Tier 1 (Frigate/Destroyer): +5% dmg, -5% dmg taken, +5% speed, +10% flux dissipation
    // Tier 2 (Cruiser):           +7.5% dmg, -7.5% dmg taken, +7.5% speed, +15% flux dissipation
    // Tier 3 (Capital):           +10% dmg, -10% dmg taken, +10% speed, +20% flux dissipation
    private static final float[] TIER_DMG_PCT = {0f, 5f, 7.5f, 10f};
    private static final float[] TIER_DMG_TAKEN_MULT = {1f, 0.95f, 0.925f, 0.90f};
    private static final float[] TIER_SPEED_PCT = {0f, 5f, 7.5f, 10f};
    private static final float[] TIER_DISS_PCT = {0f, 10f, 15f, 20f};

    private static final Color JITTER_COLOR = new Color(0.8f, 0.8f, 1f, 0.5f);
    private static final Color ALLY_UNDER_JITTER_COLOR = new Color(145, 135, 255, 75);

    public static float getRangeForShip(ShipAPI caster) {
        float base;
        if (caster == null || caster.isCapital()) {
            base = CAPITAL_AREA;
        } else if (caster.isCruiser()) {
            base = CRUISER_AREA;
        } else {
            base = DESTROYER_AREA;
        }
        if (caster == null || caster.getMutableStats() == null
                || caster.getMutableStats().getSystemRangeBonus() == null) {
            return base;
        }
        return caster.getMutableStats().getSystemRangeBonus().computeEffective(base);
    }

    public static float getEffectArea(ShipAPI caster) {
        return getRangeForShip(caster);
    }

    public static int getTierForShip(ShipAPI caster) {
        if (caster == null || caster.isCapital()) {
            return TIER_CAPITAL;
        }
        if (caster.isCruiser()) {
            return TIER_CRUISER;
        }
        return TIER_DESTROYER;
    }

    public static int getActiveTier(CombatEngineAPI engine, ShipAPI ally) {
        if (engine == null || ally == null) {
            return 0;
        }
        Map<String, AllyBuffState> allyStates = getAllyStatesMap(engine, false);
        if (allyStates == null) {
            return 0;
        }
        AllyBuffState buff = allyStates.get(ally.getId());
        return buff != null ? buff.appliedTier : 0;
    }

    public static boolean hasActiveAura(CombatEngineAPI engine, ShipAPI ship) {
        return getActiveTier(engine, ship) > 0;
    }

    /**
     * Lightweight per-ally overlap tracker: stores a single source inline without
     * allocating a HashMap (avoiding per-fighter Map allocations) and only lazily
     * creates sourceTiers if two or more carriers overlap on the same ally.
     */
    private static final class AllyBuffState {
        String singleSourceId = null;
        int singleSourceTier = 0;
        Map<String, Integer> sourceTiers = null;
        int appliedTier = 0;

        void putSource(String casterId, int tier) {
            if (sourceTiers != null) {
                sourceTiers.put(casterId, tier);
                return;
            }
            if (singleSourceId == null || singleSourceId.equals(casterId)) {
                singleSourceId = casterId;
                singleSourceTier = tier;
                return;
            }
            sourceTiers = new HashMap<>(4);
            sourceTiers.put(singleSourceId, singleSourceTier);
            sourceTiers.put(casterId, tier);
            singleSourceId = null;
            singleSourceTier = 0;
        }

        void removeSource(String casterId) {
            if (sourceTiers != null) {
                sourceTiers.remove(casterId);
                return;
            }
            if (casterId != null && casterId.equals(singleSourceId)) {
                singleSourceId = null;
                singleSourceTier = 0;
            }
        }

        boolean isEmpty() {
            if (sourceTiers != null) {
                return sourceTiers.isEmpty();
            }
            return singleSourceId == null;
        }

        int getMaxTier() {
            if (sourceTiers == null) {
                return singleSourceId != null ? singleSourceTier : 0;
            }
            int max = 0;
            for (Integer v : sourceTiers.values()) {
                if (v != null && v > max) {
                    max = v;
                }
            }
            return max;
        }
    }

    private static final class AuraState {
        final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);
        final Set<ShipAPI> tracked = new HashSet<>();
        final List<ShipAPI> trackedList = new ArrayList<>();
        final Set<ShipAPI> inRange = new HashSet<>();
        final List<ShipAPI> inRangeList = new ArrayList<>();
        ShipAPI caster = null;
        float effectArea = CRUISER_AREA;
        float visualLevel = 0f;
        int linkedHullCount = 0;
        int linkedFighterCount = 0;

        AuraState() {
            timer.forceIntervalElapsed();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, AuraState> getActiveAurasMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(ACTIVE_AURAS_KEY);
        if (existing instanceof Map) {
            return (Map<String, AuraState>) existing;
        }
        if (!create) {
            return null;
        }
        Map<String, AuraState> created = new HashMap<>();
        engine.getCustomData().put(ACTIVE_AURAS_KEY, created);
        return created;
    }

    private static void ensureRendererRegistered(CombatEngineAPI engine) {
        if (engine.getCustomData().containsKey(RENDERER_KEY)) {
            return;
        }
        CoordinationTetherRenderer renderer = new CoordinationTetherRenderer();
        engine.getCustomData().put(RENDERER_KEY, renderer);
        engine.addLayeredRenderingPlugin(renderer);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, AllyBuffState> getAllyStatesMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(ALLY_STATES_KEY);
        if (existing instanceof Map) {
            return (Map<String, AllyBuffState>) existing;
        }
        if (!create) {
            return null;
        }
        Map<String, AllyBuffState> created = new HashMap<>();
        engine.getCustomData().put(ALLY_STATES_KEY, created);
        return created;
    }

    private AuraState getAuraState(CombatEngineAPI engine, String key, boolean create) {
        Object existing = engine.getCustomData().get(key);
        if (existing instanceof AuraState) {
            return (AuraState) existing;
        }
        if (!create) {
            return null;
        }
        AuraState created = new AuraState();
        engine.getCustomData().put(key, created);
        return created;
    }

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        if (!(stats.getEntity() instanceof ShipAPI)) return;
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null) return;

        ShipAPI caster = (ShipAPI) stats.getEntity();
        if (!caster.isAlive() || caster.isHulk() || caster.isRetreating()) {
            unapply(stats, id);
            return;
        }

        if (state == State.OUT && effectLevel <= 0f) {
            unapply(stats, id);
            return;
        }

        if (state == State.ACTIVE || state == State.OUT) {
            int tier = getTierForShip(caster);
            float effectArea = getRangeForShip(caster);
            String key = STATE_PREFIX + caster.getId();
            AuraState aura = getAuraState(engine, key, true);
            aura.caster = caster;
            aura.effectArea = effectArea;
            ensureRendererRegistered(engine);
            getActiveAurasMap(engine, true).put(key, aura);

            float dt = engine.isPaused() ? 0f : engine.getElapsedInLastFrame();
            if (state == State.ACTIVE) {
                aura.visualLevel = Math.min(1f, aura.visualLevel + dt * 4.0f);
            } else {
                aura.visualLevel = Math.max(0f, Math.min(aura.visualLevel, effectLevel));
            }

            if (!engine.isPaused()) {
                aura.timer.advance(dt);
                if (aura.timer.intervalElapsed()) {
                    updateAuraMembership(engine, caster, aura, effectArea, tier);
                }
            }

            // Visuals fade with effectLevel during State.OUT; prune dead ships safely before rendering
            ShipAPI playerShip = engine.getPlayerShip();
            float clampedLevel = Math.max(0f, Math.min(1f, effectLevel));
            float jitterAlpha = clampedLevel * 0.20f;
            int hullCount = 0;
            int fighterCount = 0;
            for (int i = aura.trackedList.size() - 1; i >= 0; i--) {
                ShipAPI s = aura.trackedList.get(i);
                if (s == null || !s.isAlive() || s.isHulk() || s.isRetreating() || !engine.isEntityInPlay(s)) {
                    if (s != null) {
                        removeEffect(engine, s, caster.getId());
                        aura.tracked.remove(s);
                    }
                    int last = aura.trackedList.size() - 1;
                    if (i != last) {
                        aura.trackedList.set(i, aura.trackedList.get(last));
                    }
                    aura.trackedList.remove(last);
                    continue;
                }
                if (s.isFighter() || s.isDrone()) {
                    fighterCount++;
                } else if (!isSecondaryModuleTracked(aura, s)) {
                    hullCount++;
                }
                if (jitterAlpha > 0.01f) {
                    s.setJitterUnder(caster, ALLY_UNDER_JITTER_COLOR, clampedLevel * 0.55f, 3, 4f);
                    s.setJitter(caster, Color.WHITE, jitterAlpha, 2, 6f);
                }
                if (s == playerShip) {
                    int activeTier = getActiveTier(engine, s);
                    if (activeTier > 0) {
                        engine.maintainStatusForPlayerShip(
                                AURA_MOD_ID,
                                "graphics/icons/hullsys/targeting_feed.png",
                                "Coordinated Engagement (T" + activeTier + ")",
                                "+" + formatPct(TIER_DMG_PCT[activeTier]) + "% dmg/spd, -"
                                        + formatPct(TIER_DMG_PCT[activeTier]) + "% taken, +"
                                        + Math.round(TIER_DISS_PCT[activeTier]) + "% diss, 0 CR loss",
                                false
                        );
                    }
                }
            }
            aura.linkedHullCount = hullCount;
            aura.linkedFighterCount = fighterCount;
        }
        caster.setJitter(caster, JITTER_COLOR, effectLevel * 0.25f, Math.round(effectLevel * 5), 1, effectLevel * 5);
    }

    private void updateAuraMembership(CombatEngineAPI engine, ShipAPI caster,
            AuraState aura, float effectArea, int tier) {
        aura.inRange.clear();
        aura.inRangeList.clear();

        int casterOwner = caster.getOwner();
        Vector2f casterLoc = caster.getLocation();
        if (casterLoc == null) {
            return;
        }
        float casterRadius = caster.getCollisionRadius();
        List<ShipAPI> ships = engine.getShips();
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s == caster || s.getOwner() != casterOwner
                    || s.isHulk() || s.isShuttlePod() || !s.isAlive()
                    || s.isRetreating() || !engine.isEntityInPlay(s)) {
                continue;
            }
            float maxDist = effectArea + casterRadius + s.getCollisionRadius();
            Vector2f sLoc = s.getLocation();
            if (sLoc == null) {
                continue;
            }
            float dx = sLoc.x - casterLoc.x;
            if (dx > maxDist || dx < -maxDist) continue;
            float dy = sLoc.y - casterLoc.y;
            if (dy > maxDist || dy < -maxDist) continue;
            if (dx * dx + dy * dy <= maxDist * maxDist) {
                aura.inRange.add(s);
                aura.inRangeList.add(s);
            }
        }

        String casterId = caster.getId();
        for (int i = aura.trackedList.size() - 1; i >= 0; i--) {
            ShipAPI s = aura.trackedList.get(i);
            if (aura.inRange.contains(s)) {
                continue;
            }
            removeEffect(engine, s, casterId);
            aura.tracked.remove(s);
            int last = aura.trackedList.size() - 1;
            if (i != last) {
                aura.trackedList.set(i, aura.trackedList.get(last));
            }
            aura.trackedList.remove(last);
        }

        for (int i = 0, size = aura.inRangeList.size(); i < size; i++) {
            ShipAPI s = aura.inRangeList.get(i);
            if (aura.tracked.add(s)) {
                aura.trackedList.add(s);
                addEffect(engine, s, casterId, tier);
            }
        }
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        if (!(stats.getEntity() instanceof ShipAPI)) return;
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null) return;

        ShipAPI caster = (ShipAPI) stats.getEntity();
        String key = STATE_PREFIX + caster.getId();
        Map<String, AuraState> activeAuras = getActiveAurasMap(engine, false);
        if (activeAuras != null) {
            activeAuras.remove(key);
        }
        AuraState aura = getAuraState(engine, key, false);
        if (aura != null) {
            String casterId = caster.getId();
            for (int i = 0, size = aura.trackedList.size(); i < size; i++) {
                removeEffect(engine, aura.trackedList.get(i), casterId);
            }
            aura.tracked.clear();
            aura.trackedList.clear();
            aura.inRange.clear();
            aura.inRangeList.clear();
            aura.visualLevel = 0f;
            aura.linkedHullCount = 0;
            aura.linkedFighterCount = 0;
            engine.getCustomData().remove(key);
        }
    }

    private void addEffect(CombatEngineAPI engine, ShipAPI s, String casterId, int tier) {
        if (s == null || s.getMutableStats() == null) return;
        Map<String, AllyBuffState> allyStates = getAllyStatesMap(engine, true);
        String allyId = s.getId();
        AllyBuffState buff = allyStates.get(allyId);
        if (buff == null) {
            buff = new AllyBuffState();
            allyStates.put(allyId, buff);
        }
        buff.putSource(casterId, tier);
        int maxTier = buff.getMaxTier();
        if (maxTier != buff.appliedTier) {
            applyTierStats(s.getMutableStats(), maxTier);
            buff.appliedTier = maxTier;
        }
    }

    private static boolean isSecondaryModuleTracked(AuraState aura, ShipAPI ship) {
        if (!ship.isStationModule() || ship.getParentStation() == null) {
            return false;
        }
        ShipAPI parent = ship.getParentStation();
        if (aura.tracked.contains(parent)) {
            return true;
        }
        // When parent hull is out of range or dead, only keep the first tracked module of that station
        for (int i = 0, n = aura.trackedList.size(); i < n; i++) {
            ShipAPI other = aura.trackedList.get(i);
            if (other == ship) {
                return false;
            }
            if (other != null && other.isStationModule() && other.getParentStation() == parent) {
                return true;
            }
        }
        return false;
    }

    private static void removeEffect(CombatEngineAPI engine, ShipAPI s, String casterId) {
        if (s == null || s.getMutableStats() == null) return;
        Map<String, AllyBuffState> allyStates = getAllyStatesMap(engine, false);
        String allyId = s.getId();
        AllyBuffState buff = (allyStates != null) ? allyStates.get(allyId) : null;
        if (buff != null) {
            buff.removeSource(casterId);
            if (!buff.isEmpty()) {
                int maxTier = buff.getMaxTier();
                if (maxTier != buff.appliedTier) {
                    applyTierStats(s.getMutableStats(), maxTier);
                    buff.appliedTier = maxTier;
                }
                return;
            }
            allyStates.remove(allyId);
        }
        unapplyTierStats(s.getMutableStats());
    }

    private static void applyTierStats(MutableShipStatsAPI allyStats, int tier) {
        int t = Math.max(TIER_DESTROYER, Math.min(TIER_CAPITAL, tier));
        float dmgPct = TIER_DMG_PCT[t];
        float dmgTakenMult = TIER_DMG_TAKEN_MULT[t];
        float speedPct = TIER_SPEED_PCT[t];
        float dissPct = TIER_DISS_PCT[t];

        allyStats.getBallisticWeaponDamageMult().modifyPercent(AURA_MOD_ID, dmgPct);
        allyStats.getEnergyWeaponDamageMult().modifyPercent(AURA_MOD_ID, dmgPct);
        allyStats.getMissileWeaponDamageMult().modifyPercent(AURA_MOD_ID, dmgPct);

        allyStats.getHullDamageTakenMult().modifyMult(AURA_MOD_ID, dmgTakenMult);
        allyStats.getArmorDamageTakenMult().modifyMult(AURA_MOD_ID, dmgTakenMult);
        allyStats.getShieldDamageTakenMult().modifyMult(AURA_MOD_ID, dmgTakenMult);

        allyStats.getMaxSpeed().modifyPercent(AURA_MOD_ID, speedPct);
        allyStats.getFluxDissipation().modifyPercent(AURA_MOD_ID, dissPct);

        allyStats.getCRLossPerSecondPercent().modifyMult(AURA_MOD_ID, 0f);
        allyStats.getWeaponMalfunctionChance().modifyMult(AURA_MOD_ID, 0f);
        allyStats.getEngineMalfunctionChance().modifyMult(AURA_MOD_ID, 0f);
    }

    private static void unapplyTierStats(MutableShipStatsAPI allyStats) {
        allyStats.getBallisticWeaponDamageMult().unmodify(AURA_MOD_ID);
        allyStats.getEnergyWeaponDamageMult().unmodify(AURA_MOD_ID);
        allyStats.getMissileWeaponDamageMult().unmodify(AURA_MOD_ID);

        allyStats.getHullDamageTakenMult().unmodify(AURA_MOD_ID);
        allyStats.getArmorDamageTakenMult().unmodify(AURA_MOD_ID);
        allyStats.getShieldDamageTakenMult().unmodify(AURA_MOD_ID);

        allyStats.getMaxSpeed().unmodify(AURA_MOD_ID);
        allyStats.getFluxDissipation().unmodify(AURA_MOD_ID);

        allyStats.getCRLossPerSecondPercent().unmodify(AURA_MOD_ID);
        allyStats.getWeaponMalfunctionChance().unmodify(AURA_MOD_ID);
        allyStats.getEngineMalfunctionChance().unmodify(AURA_MOD_ID);
    }

    private static String formatPct(float pct) {
        int rounded = Math.round(pct);
        if (Math.abs(pct - rounded) < 0.05f) {
            return String.valueOf(rounded);
        }
        return String.valueOf(pct);
    }

    @Override
    public String getInfoText(ShipSystemAPI system, ShipAPI ship) {
        if (system == null || ship == null || system.isCoolingDown() || system.isOutOfAmmo()) {
            return null;
        }
        if (system.isChargeup()) {
            return "CHARGING...";
        }
        int tier = getTierForShip(ship);
        if (system.isActive()) {
            return "T" + tier + " +" + formatPct(TIER_DMG_PCT[tier]) + "% / +"
                    + Math.round(TIER_DISS_PCT[tier]) + "%";
        }
        return "T" + tier + " (" + Math.round(getRangeForShip(ship)) + "su)";
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if ((state != State.ACTIVE && state != State.OUT)
                || (state == State.OUT && effectLevel <= 0f)) {
            return null;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        ShipAPI player = (engine != null) ? engine.getPlayerShip() : null;
        int tier = (player != null && player.getSystem() != null
                && "ora_coordination".equals(player.getSystem().getId()))
                ? getTierForShip(player) : 0;
        if (index == 0) {
            if (tier > 0) {
                String pct = formatPct(TIER_DMG_PCT[tier]);
                return new StatusData("Allies in " + Math.round(getRangeForShip(player)) + "su: +"
                        + pct + "% dmg/spd, -" + pct + "% taken, +"
                        + Math.round(TIER_DISS_PCT[tier]) + "% diss", false);
            }
            return new StatusData("Fleet coordination aura active", false);
        }
        if (index == 1) {
            if (tier > 0 && player != null) {
                AuraState aura = getAuraState(engine, STATE_PREFIX + player.getId(), false);
                if (aura != null) {
                    if (aura.linkedHullCount == 0 && aura.linkedFighterCount == 0) {
                        return new StatusData("No allied hulls in range — halts CR decay & malfunctions", false);
                    }
                    return new StatusData("Linked: " + aura.linkedHullCount + " hulls, "
                            + aura.linkedFighterCount + " fighters (0 CR loss & malfunctions)", false);
                }
            }
            return new StatusData("Halts ally CR decay & malfunctions", false);
        }
        return null;
    }

    /**
     * Single battle-scoped OpenGL tether renderer drawing faint, feathered lavender-blue
     * telemetry lines beneath hulls (UNDER_SHIPS_LAYER) between each active Coordinated Engagement
     * carrier and its linked non-fighter allied ships.
     */
    private static final class CoordinationTetherRenderer extends BaseCombatLayeredRenderingPlugin {

        private static final EnumSet<CombatEngineLayers> LAYERS =
                EnumSet.of(CombatEngineLayers.UNDER_SHIPS_LAYER);
        private static final int SEGMENTS = 4;
        private static final float OUTER_HALF_WIDTH = 4.5f;
        private static final float CORE_HALF_WIDTH = 1.4f;

        private float pulseClock = 0f;

        @Override
        public EnumSet<CombatEngineLayers> getActiveLayers() {
            return LAYERS;
        }

        @Override
        public float getRenderRadius() {
            return Float.MAX_VALUE;
        }

        @Override
        public void advance(float amount) {
            CombatEngineAPI engine = Global.getCombatEngine();
            if (engine == null) {
                return;
            }
            pruneStaleAuras(engine);
            if (engine.isPaused()) {
                return;
            }
            pulseClock = (pulseClock + amount * 0.55f) % 1000f;
        }

        private void pruneStaleAuras(CombatEngineAPI engine) {
            Map<String, AuraState> activeAuras = getActiveAurasMap(engine, false);
            if (activeAuras == null || activeAuras.isEmpty()) {
                return;
            }
            List<String> staleKeys = null;
            for (Map.Entry<String, AuraState> entry : activeAuras.entrySet()) {
                AuraState aura = entry.getValue();
                ShipAPI caster = aura != null ? aura.caster : null;
                boolean stale = aura == null || caster == null || !caster.isAlive()
                        || caster.isHulk() || caster.isRetreating() || !engine.isEntityInPlay(caster)
                        || caster.getSystem() == null || !caster.getSystem().isActive();
                if (stale) {
                    if (staleKeys == null) {
                        staleKeys = new ArrayList<>();
                    }
                    staleKeys.add(entry.getKey());
                }
            }
            if (staleKeys == null) {
                return;
            }
            for (int i = 0, n = staleKeys.size(); i < n; i++) {
                String key = staleKeys.get(i);
                AuraState aura = activeAuras.remove(key);
                if (aura != null) {
                    String casterId = (aura.caster != null) ? aura.caster.getId() : null;
                    if (casterId != null) {
                        for (int j = 0, m = aura.trackedList.size(); j < m; j++) {
                            removeEffect(engine, aura.trackedList.get(j), casterId);
                        }
                    }
                    aura.tracked.clear();
                    aura.trackedList.clear();
                    aura.inRange.clear();
                    aura.inRangeList.clear();
                    aura.visualLevel = 0f;
                    aura.linkedHullCount = 0;
                    aura.linkedFighterCount = 0;
                }
                engine.getCustomData().remove(key);
            }
        }

        @Override
        public void render(CombatEngineLayers layer, ViewportAPI viewport) {
            if (layer != CombatEngineLayers.UNDER_SHIPS_LAYER || viewport == null) {
                return;
            }
            CombatEngineAPI engine = Global.getCombatEngine();
            if (engine == null) {
                return;
            }
            Map<String, AuraState> activeAuras = getActiveAurasMap(engine, false);
            if (activeAuras == null || activeAuras.isEmpty()) {
                return;
            }

            float vx0 = viewport.getLLX() - 40f;
            float vy0 = viewport.getLLY() - 40f;
            float vx1 = viewport.getLLX() + viewport.getVisibleWidth() + 40f;
            float vy1 = viewport.getLLY() + viewport.getVisibleHeight() + 40f;
            int viewerSide = (engine.getPlayerShip() != null) ? engine.getPlayerShip().getOwner() : 0;

            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT
                    | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT | GL11.GL_HINT_BIT);
            GL11.glPushMatrix();
            try {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE);
                GL11.glEnable(GL11.GL_LINE_SMOOTH);
                GL11.glHint(GL11.GL_LINE_SMOOTH_HINT, GL11.GL_NICEST);
                GL11.glLineWidth(1.0f);

                // Pass 1: Soft feathered world-space glow & inner core ribbons (zero hard edges)
                GL11.glBegin(GL11.GL_QUADS);
                try {
                    for (AuraState aura : activeAuras.values()) {
                        renderAuraTethers(engine, aura, viewerSide, vx0, vy0, vx1, vy1, true);
                    }
                } finally {
                    GL11.glEnd();
                }

                // Pass 2: Faint 1px sub-pixel hairline so tethers stay readable at max tactical zoom-out
                GL11.glBegin(GL11.GL_LINES);
                try {
                    for (AuraState aura : activeAuras.values()) {
                        renderAuraTethers(engine, aura, viewerSide, vx0, vy0, vx1, vy1, false);
                    }
                } finally {
                    GL11.glEnd();
                }
            } finally {
                GL11.glColor4f(1f, 1f, 1f, 1f);
                GL11.glPopMatrix();
                GL11.glPopAttrib();
            }
        }

        private void renderAuraTethers(CombatEngineAPI engine, AuraState aura, int viewerSide,
                float vx0, float vy0, float vx1, float vy1, boolean quadPass) {
            if (aura == null || aura.visualLevel <= 0.005f) {
                return;
            }
            ShipAPI caster = aura.caster;
            if (caster == null || !caster.isAlive() || caster.isHulk()
                    || caster.isRetreating() || !engine.isEntityInPlay(caster)) {
                return;
            }
            if (!ORA_combatAIUtil.isVisibleToSide(engine, caster, viewerSide)) {
                return;
            }

            Vector2f cLoc = caster.getLocation();
            if (cLoc == null) {
                return;
            }
            float cRad = caster.getCollisionRadius();

            for (int i = 0, size = aura.trackedList.size(); i < size; i++) {
                ShipAPI ally = aura.trackedList.get(i);
                if (ally == null || ally == caster || !ally.isAlive() || ally.isHulk()
                        || ally.isRetreating() || !engine.isEntityInPlay(ally)
                        || ally.isFighter() || ally.isDrone() || ally.isShuttlePod() || ally.isPhased()) {
                    continue;
                }
                if (isSecondaryModuleTracked(aura, ally)) {
                    continue;
                }
                if (!ORA_combatAIUtil.isVisibleToSide(engine, ally, viewerSide)) {
                    continue;
                }

                Vector2f aLoc = ally.getLocation();
                if (aLoc == null) {
                    continue;
                }

                // Viewport AABB cull
                if (Math.max(cLoc.x, aLoc.x) < vx0 || Math.min(cLoc.x, aLoc.x) > vx1
                        || Math.max(cLoc.y, aLoc.y) < vy0 || Math.min(cLoc.y, aLoc.y) > vy1) {
                    continue;
                }

                float dx = aLoc.x - cLoc.x;
                float dy = aLoc.y - cLoc.y;
                float distSq = dx * dx + dy * dy;
                if (distSq < 25f) {
                    continue;
                }
                float dist = (float) Math.sqrt(distSq);
                float ux = dx / dist;
                float uy = dy / dist;
                float nx = -uy;
                float ny = ux;

                float aRad = ally.getCollisionRadius();
                float maxDist = Math.max(1f, aura.effectArea + cRad + aRad);
                float rangeFrac = Math.min(1f, dist / maxDist);
                float edgeFade = (rangeFrac > 0.85f)
                        ? (1f - 0.45f * ((rangeFrac - 0.85f) / 0.15f))
                        : 1f;
                float baseAlpha = aura.visualLevel * edgeFade;
                if (baseAlpha <= 0.005f) {
                    continue;
                }

                float startOffset = Math.min(dist * 0.25f, cRad * 0.35f);
                float endOffset = Math.min(dist * 0.25f, aRad * 0.35f);
                float span = dist - startOffset - endOffset;
                if (span <= 4f) {
                    continue;
                }

                float phaseOffset = ((ally.getId().hashCode() & 0xFF) / 256f);
                float pulseT = (pulseClock + phaseOffset) % 1f;

                float prevX = cLoc.x + ux * startOffset;
                float prevY = cLoc.y + uy * startOffset;
                float prevAlpha = baseAlpha * stationWeight(0f, pulseT);

                for (int seg = 1; seg <= SEGMENTS; seg++) {
                    float t = (float) seg / (float) SEGMENTS;
                    float curX = cLoc.x + ux * (startOffset + span * t);
                    float curY = cLoc.y + uy * (startOffset + span * t);
                    float curAlpha = baseAlpha * stationWeight(t, pulseT);

                    if (quadPass) {
                        // Outer soft lavender glow ribbon (center -> 0 edge falloff)
                        emitFeatheredRibbonSegment(prevX, prevY, curX, curY, nx, ny,
                                OUTER_HALF_WIDTH, 0.52f, 0.45f, 1.0f,
                                0.11f * prevAlpha, 0.11f * curAlpha);
                        // Inner cool pale filament ribbon
                        emitFeatheredRibbonSegment(prevX, prevY, curX, curY, nx, ny,
                                CORE_HALF_WIDTH, 0.82f, 0.86f, 1.0f,
                                0.22f * prevAlpha, 0.22f * curAlpha);
                    } else {
                        GL11.glColor4f(0.82f, 0.86f, 1.0f, 0.16f * prevAlpha);
                        GL11.glVertex2f(prevX, prevY);
                        GL11.glColor4f(0.82f, 0.86f, 1.0f, 0.16f * curAlpha);
                        GL11.glVertex2f(curX, curY);
                    }

                    prevX = curX;
                    prevY = curY;
                    prevAlpha = curAlpha;
                }
            }
        }

        private static float stationWeight(float t, float pulseT) {
            float endTaper = (t <= 0.01f || t >= 0.99f) ? 0.30f : 1.0f;
            float dp = t - pulseT;
            // Wrap distance on [0,1] circle so pulse loop has no seam
            if (dp > 0.5f) dp -= 1f;
            else if (dp < -0.5f) dp += 1f;
            float pulseBoost = 1.0f + 0.50f * (float) Math.exp(-(dp * dp) / 0.03f);
            return endTaper * pulseBoost;
        }

        private static void emitFeatheredRibbonSegment(
                float x0, float y0, float x1, float y1,
                float nx, float ny, float halfWidth,
                float r, float g, float b, float a0, float a1) {
            float ox = nx * halfWidth;
            float oy = ny * halfWidth;

            // +N half-strip: centerline (alpha a0/a1) to +outer edge (alpha 0)
            GL11.glColor4f(r, g, b, a0);
            GL11.glVertex2f(x0, y0);
            GL11.glColor4f(r, g, b, a1);
            GL11.glVertex2f(x1, y1);
            GL11.glColor4f(r, g, b, 0f);
            GL11.glVertex2f(x1 + ox, y1 + oy);
            GL11.glColor4f(r, g, b, 0f);
            GL11.glVertex2f(x0 + ox, y0 + oy);

            // -N half-strip: -outer edge (alpha 0) to centerline (alpha a0/a1)
            GL11.glColor4f(r, g, b, 0f);
            GL11.glVertex2f(x0 - ox, y0 - oy);
            GL11.glColor4f(r, g, b, 0f);
            GL11.glVertex2f(x1 - ox, y1 - oy);
            GL11.glColor4f(r, g, b, a1);
            GL11.glVertex2f(x1, y1);
            GL11.glColor4f(r, g, b, a0);
            GL11.glVertex2f(x0, y0);
        }
    }
}