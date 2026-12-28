package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.lazywizard.lazylib.FastTrig;
import org.lwjgl.util.vector.Vector2f;

public class ORA_coordinationStats extends BaseShipSystemScript {

    private static final String STATE_PREFIX = "ORA_coordination_state_";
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
    private static final Color AFTERIMAGE_COLOR = new Color(0.8f, 0.8f, 1f, 0.25f);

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

        AuraState() {
            timer.forceIntervalElapsed();
        }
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

            if (!engine.isPaused()) {
                aura.timer.advance(engine.getElapsedInLastFrame());
                if (aura.timer.intervalElapsed()) {
                    updateAuraMembership(engine, caster, aura, effectArea, tier);
                }
            }

            // Visuals fade with effectLevel during State.OUT; prune dead ships safely before rendering
            ShipAPI playerShip = engine.getPlayerShip();
            float jitterAlpha = Math.max(0f, Math.min(1f, effectLevel)) * 0.25f;
            float afterimageChance = (!engine.isPaused() && state == State.ACTIVE)
                    ? Math.min(0.5f, engine.getElapsedInLastFrame() * 0.6f)
                    : 0f;
            for (int i = aura.trackedList.size() - 1; i >= 0; i--) {
                ShipAPI s = aura.trackedList.get(i);
                if (s == null || !s.isAlive() || s.isHulk()) {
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
                if (jitterAlpha > 0.01f) {
                    s.setJitter(caster, Color.WHITE, jitterAlpha, 2, 10);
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
                if (afterimageChance > 0f && !s.isDrone() && !s.isFighter() && Math.random() < afterimageChance) {
                    Vector2f sLoc = s.getLocation();
                    Vector2f cLoc = caster.getLocation();
                    double rad = FastTrig.atan2(cLoc.y - sLoc.y, cLoc.x - sLoc.x);
                    float vx = (float) Math.cos(rad) * 150f;
                    float vy = (float) Math.sin(rad) * 150f;
                    s.addAfterimage(
                            AFTERIMAGE_COLOR,
                            0,
                            0,
                            vx,
                            vy,
                            5,
                            0.1f,
                            0.2f,
                            0.4f,
                            true,
                            false,
                            false
                    );
                    caster.addAfterimage(
                            AFTERIMAGE_COLOR,
                            0,
                            0,
                            -vx,
                            -vy,
                            5,
                            0.1f,
                            0.2f,
                            0.4f,
                            true,
                            false,
                            false
                    );
                }
            }
        }
        caster.setJitter(caster, JITTER_COLOR, effectLevel * 0.25f, Math.round(effectLevel * 5), 1, effectLevel * 5);
    }

    private void updateAuraMembership(CombatEngineAPI engine, ShipAPI caster,
            AuraState aura, float effectArea, int tier) {
        aura.inRange.clear();
        aura.inRangeList.clear();

        int casterOwner = caster.getOwner();
        Vector2f casterLoc = caster.getLocation();
        float casterRadius = caster.getCollisionRadius();
        List<ShipAPI> ships = engine.getShips();
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || s == caster || s.getOwner() != casterOwner
                    || s.isHulk() || s.isShuttlePod() || !s.isAlive()) {
                continue;
            }
            float maxDist = effectArea + casterRadius + s.getCollisionRadius();
            Vector2f sLoc = s.getLocation();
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

    private void removeEffect(CombatEngineAPI engine, ShipAPI s, String casterId) {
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
            return new StatusData("Halts ally CR decay & malfunctions", false);
        }
        return null;
    }
}