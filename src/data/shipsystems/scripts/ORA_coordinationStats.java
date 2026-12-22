package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import static data.scripts.util.ORA_txt.txt;
import java.awt.Color;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_coordinationStats extends BaseShipSystemScript {

    private static final String TRACK_PREFIX = "ORA_coordination_buffed_";
    private static final String SOURCES_PREFIX = "ORA_coordination_sources_";
    private final float EFFECT_AREA = 1500f, CR_EFFECT = 30f;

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

    @SuppressWarnings("unchecked")
    private Set<ShipAPI> getTrackedSet(CombatEngineAPI engine, String key, boolean create) {
        Object existing = engine.getCustomData().get(key);
        if (existing instanceof Set) {
            return (Set<ShipAPI>) existing;
        }
        if (!create) {
            return null;
        }
        Set<ShipAPI> created = new HashSet<>();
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

        String key = TRACK_PREFIX + caster.getId();
        if (state == State.ACTIVE) {
            Set<ShipAPI> tracked = getTrackedSet(engine, key, true);
            Set<ShipAPI> inRange = new HashSet<>();
            for (ShipAPI s : AIUtils.getNearbyAllies(caster, EFFECT_AREA)) {
                if (s != null && s.isAlive() && MathUtils.isWithinRange(s, caster, EFFECT_AREA)) {
                    inRange.add(s);
                }
            }

            Iterator<ShipAPI> it = tracked.iterator();
            while (it.hasNext()) {
                ShipAPI s = it.next();
                if (!inRange.contains(s)) {
                    removeEffect(engine, s, caster.getId(), id);
                    it.remove();
                }
            }

            for (ShipAPI s : inRange) {
                addEffect(engine, s, caster, id, tracked);
            }
        }
        caster.setJitter(caster, new Color(0.8f, 0.8f, 1f, 0.5f), effectLevel * 0.25f, Math.round(effectLevel * 5), 1, effectLevel * 5);
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        if (!(stats.getEntity() instanceof ShipAPI)) return;
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null) return;

        ShipAPI caster = (ShipAPI) stats.getEntity();
        String key = TRACK_PREFIX + caster.getId();
        Set<ShipAPI> tracked = getTrackedSet(engine, key, false);
        if (tracked != null) {
            for (ShipAPI s : tracked) {
                removeEffect(engine, s, caster.getId(), id);
            }
            tracked.clear();
            engine.getCustomData().remove(key);
        }
    }

    private void addEffect(CombatEngineAPI engine, ShipAPI s, ShipAPI source, String id, Set<ShipAPI> tracked) {
        String allyKey = SOURCES_PREFIX + s.getId();
        Set<String> sources = getSourceSet(engine, allyKey, true);
        boolean wasEmpty = sources.isEmpty();
        sources.add(source.getId());
        if (wasEmpty && s.getMutableStats().getMaxCombatReadiness().getFlatStatMod(id) == null) {
            // no decay for a while
            s.getMutableStats().getCRLossPerSecondPercent().modifyMult(id, 0f);
            // use a max CR bonus to store the current CR value (divided by 100 in case something goes wrong)
            s.getMutableStats().getMaxCombatReadiness().modifyFlat(id, s.getCurrentCR() / 100f);

            // modify the CR for a while, clamped to [0, 1]
            s.setCurrentCR(Math.min(1f, s.getCurrentCR() + CR_EFFECT / 100f));
        }
        tracked.add(s);

        // visual fluff
        s.setJitter(source, Color.WHITE, 0.25f, 2, 10);
        if (!s.isDrone() && !s.isFighter() && Math.random() < 0.01f) {
            Vector2f vel = MathUtils.getPoint(new Vector2f(), 150, VectorUtils.getAngle(s.getLocation(), source.getLocation()));
            s.addAfterimage(
                    new Color(0.8f, 0.8f, 1f, 0.25f),
                    0,
                    0,
                    vel.x,
                    vel.y,
                    5,
                    0.1f,
                    0.2f,
                    0.4f,
                    true,
                    false,
                    false
            );
            source.addAfterimage(
                    new Color(0.8f, 0.8f, 1f, 0.25f),
                    0,
                    0,
                    -vel.x,
                    -vel.y,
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