package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import com.fs.starfarer.api.util.IntervalUtil;
import static data.scripts.util.ORA_txt.txt;
import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.lazywizard.lazylib.FastTrig;
import org.lwjgl.util.vector.Vector2f;

public class ORA_coordinationStats extends BaseShipSystemScript {

    private static final String STATE_PREFIX = "ORA_coordination_state_";
    private static final String SOURCES_PREFIX = "ORA_coordination_sources_";

    public static boolean hasActiveAura(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) {
            return false;
        }
        Object existing = engine.getCustomData().get(SOURCES_PREFIX + ship.getId());
        return (existing instanceof Set) && !((Set<?>) existing).isEmpty();
    }
    private static final float EFFECT_AREA = 1500f;
    private static final float CR_EFFECT = 30f;
    private static final Color JITTER_COLOR = new Color(0.8f, 0.8f, 1f, 0.5f);
    private static final Color AFTERIMAGE_COLOR = new Color(0.8f, 0.8f, 1f, 0.25f);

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
    private Set<String> getSourceSet(CombatEngineAPI engine, String allyKey, boolean create) {
        Object existing = engine.getCustomData().get(allyKey);
        if (existing instanceof Set) {
            return (Set<String>) existing;
        }
        if (!create) {
            return null;
        }
        Set<String> created = new HashSet<>();
        engine.getCustomData().put(allyKey, created);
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
        if (!caster.isAlive()) {
            unapply(stats, id);
            return;
        }

        if (state == State.ACTIVE) {
            String key = STATE_PREFIX + caster.getId();
            AuraState aura = getAuraState(engine, key, true);
            if (!engine.isPaused()) {
                aura.timer.advance(engine.getElapsedInLastFrame());
                if (aura.timer.intervalElapsed()) {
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
                        float maxDist = EFFECT_AREA + casterRadius + s.getCollisionRadius();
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
                        if (!aura.inRange.contains(s)) {
                            removeEffect(engine, s, casterId, id);
                            aura.tracked.remove(s);
                            int last = aura.trackedList.size() - 1;
                            if (i != last) {
                                aura.trackedList.set(i, aura.trackedList.get(last));
                            }
                            aura.trackedList.remove(last);
                        }
                    }

                    for (int i = 0, size = aura.inRangeList.size(); i < size; i++) {
                        ShipAPI s = aura.inRangeList.get(i);
                        if (aura.tracked.add(s)) {
                            aura.trackedList.add(s);
                            addEffect(engine, s, casterId, id);
                        }
                    }
                }
            }

            // visual fluff on tracked allies (zero-allocation indexed loop)
            for (int i = 0, size = aura.trackedList.size(); i < size; i++) {
                ShipAPI s = aura.trackedList.get(i);
                s.setJitter(caster, Color.WHITE, 0.25f, 2, 10);
                if (!s.isDrone() && !s.isFighter() && Math.random() < 0.01f) {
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
                removeEffect(engine, aura.trackedList.get(i), casterId, id);
            }
            aura.tracked.clear();
            aura.trackedList.clear();
            aura.inRange.clear();
            aura.inRangeList.clear();
            engine.getCustomData().remove(key);
        }
    }

    private void addEffect(CombatEngineAPI engine, ShipAPI s, String casterId, String id) {
        if (s == null || s.getMutableStats() == null) return;
        String allyKey = SOURCES_PREFIX + s.getId();
        Set<String> sources = getSourceSet(engine, allyKey, true);
        boolean wasEmpty = sources.isEmpty();
        sources.add(casterId);
        if (wasEmpty && s.getMutableStats().getMaxCombatReadiness().getFlatStatMod(id) == null) {
            // no decay for a while
            s.getMutableStats().getCRLossPerSecondPercent().modifyMult(id, 0f);
            // use a max CR bonus to store the current CR value (divided by 100 in case something goes wrong)
            s.getMutableStats().getMaxCombatReadiness().modifyFlat(id, s.getCurrentCR() / 100f);

            // modify the CR for a while, clamped to [0, 1]
            s.setCurrentCR(Math.min(1f, s.getCurrentCR() + CR_EFFECT / 100f));
        }
    }

    private void removeEffect(CombatEngineAPI engine, ShipAPI s, String casterId, String id) {
        if (s == null || s.getMutableStats() == null) return;
        String allyKey = SOURCES_PREFIX + s.getId();
        Set<String> sources = getSourceSet(engine, allyKey, false);
        if (sources != null) {
            sources.remove(casterId);
            if (!sources.isEmpty()) {
                return;
            }
            engine.getCustomData().remove(allyKey);
        }
        if (s.getMutableStats().getMaxCombatReadiness().getFlatStatMod(id) != null) {
            // restore the saved CR value
            float savedCR = s.getMutableStats().getMaxCombatReadiness().getFlatStatMod(id).getValue() * 100f;
            s.setCurrentCR(Math.min(1f, Math.max(0f, savedCR)));
            s.getMutableStats().getCRLossPerSecondPercent().unmodify(id);
            s.getMutableStats().getMaxCombatReadiness().unmodify(id);
        }
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index == 0) {
            return new StatusData(txt("+") + (int) (CR_EFFECT) + txt("sstem_coord"), false);
        }
        return null;
    }
}