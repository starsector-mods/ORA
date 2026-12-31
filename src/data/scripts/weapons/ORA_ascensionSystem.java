package data.scripts.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;
import static data.scripts.util.ORA_txt.txt;

public class ORA_ascensionSystem implements EveryFrameWeaponEffectPlugin {

    private static final Vector2f ZERO = new Vector2f(0f, 0f);
    private static final String SHARED_LEECH_MOD_ID = "ORA_AscensionLeech";
    private static final String TARGET_STATES_KEY = "ORA_ascension_leech_targets";
    private static final String CASTER_STATES_KEY = "ORA_ascension_leech_casters";
    private static final String ID = "AscensionLeech";

    // Cap max timeflow at 1f + MAX_BUFF = 2.5f and enemy slow debuff at -35% (0.65f)
    private static final float MAX_BUFF = 1.5f;
    private static final float ENEMY_SLOW_REDUCTION = 0.35f;
    private static final int RANGE = 1000;

    public static float getEffectiveRange(ShipAPI ship) {
        if (ship == null || ship.getMutableStats() == null
                || ship.getMutableStats().getSystemRangeBonus() == null) {
            return RANGE;
        }
        return ship.getMutableStats().getSystemRangeBonus().computeEffective(RANGE);
    }

    private boolean lightOn = true;
    private float leeching = 0f, level = 0f;
    private ShipAPI ship;
    private WeaponAPI weaponRef;
    private ShipSystemAPI system;
    private boolean bonus = false, runOnce = false;
    private final IntervalUtil timer = new IntervalUtil(0.05f, 0.05f);
    private String casterId;
    private String timeKey;
    private String buffKey;

    private final String UI0 = txt("sstm_newton0");
    private final String UI1 = txt("sstm_newton1");

    private final Set<ShipAPI> leeched = new HashSet<>();
    private final List<ShipAPI> leechedList = new ArrayList<>();
    private final Set<ShipAPI> nearbySet = new HashSet<>();
    private final List<ShipAPI> nearbyList = new ArrayList<>();
    private final Set<ShipAPI> countedRoots = new HashSet<>();

    /**
     * Per-target active slow source tracker stored in CombatEngineAPI customData so
     * multiple Ascensions share a single modifier ID ("ORA_AscensionLeech") without
     * multiplicative stacking beyond -35%, and one caster turning off never clears
     * another active caster's slow.
     */
    private static final class TargetLeechState {
        ShipAPI target;
        String singleSourceId = null;
        float singleSourceMult = 1f;
        Map<String, Float> sourceMults = null;
        float appliedMult = 1f;

        TargetLeechState(ShipAPI target) {
            this.target = target;
        }

        void putSource(String srcId, float mult) {
            if (sourceMults != null) {
                sourceMults.put(srcId, mult);
                return;
            }
            if (singleSourceId == null || singleSourceId.equals(srcId)) {
                singleSourceId = srcId;
                singleSourceMult = mult;
                return;
            }
            sourceMults = new HashMap<>(4);
            sourceMults.put(singleSourceId, singleSourceMult);
            sourceMults.put(srcId, mult);
            singleSourceId = null;
            singleSourceMult = 1f;
        }

        void removeSource(String srcId) {
            if (sourceMults != null) {
                sourceMults.remove(srcId);
                return;
            }
            if (srcId != null && srcId.equals(singleSourceId)) {
                singleSourceId = null;
                singleSourceMult = 1f;
            }
        }

        boolean isEmpty() {
            if (sourceMults != null) {
                return sourceMults.isEmpty();
            }
            return singleSourceId == null;
        }

        float getMinMult() {
            if (sourceMults == null) {
                return singleSourceId != null ? singleSourceMult : 1f;
            }
            float min = 1f;
            for (Float v : sourceMults.values()) {
                if (v != null && v < min) {
                    min = v;
                }
            }
            return min;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, TargetLeechState> getTargetStatesMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(TARGET_STATES_KEY);
        if (existing instanceof Map) {
            return (Map<String, TargetLeechState>) existing;
        }
        if (!create) {
            return null;
        }
        Map<String, TargetLeechState> created = new HashMap<>();
        engine.getCustomData().put(TARGET_STATES_KEY, created);
        return created;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ORA_ascensionSystem> getCasterMap(CombatEngineAPI engine, boolean create) {
        Object existing = engine.getCustomData().get(CASTER_STATES_KEY);
        if (existing instanceof Map) {
            return (Map<String, ORA_ascensionSystem>) existing;
        }
        if (!create) {
            return null;
        }
        Map<String, ORA_ascensionSystem> created = new HashMap<>();
        engine.getCustomData().put(CASTER_STATES_KEY, created);
        return created;
    }

    /**
     * Guaranteed cleanup hook invoked from ORA_newtonStats.unapply() so retreating,
     * despawned, or disabled ships can never leak enemy slow debuffs or engine.getTimeMult().
     */
    public static void forceCleanupForShip(CombatEngineAPI engine, ShipAPI caster) {
        if (engine == null || caster == null) {
            return;
        }
        String cId = caster.getId();
        Map<String, ORA_ascensionSystem> casters = getCasterMap(engine, false);
        ORA_ascensionSystem inst = (casters != null) ? casters.remove(cId) : null;
        if (inst != null) {
            inst.cleanup(engine, inst.weaponRef);
            return;
        }
        // Fallback cleanup if no weapon instance was registered
        engine.getTimeMult().unmodify(ID + "_time_" + cId);
        if (caster.getMutableStats() != null) {
            caster.getMutableStats().getTimeMult().unmodify(ID + "_buff_" + cId);
        }
        Map<String, TargetLeechState> targetStates = getTargetStatesMap(engine, false);
        if (targetStates != null && !targetStates.isEmpty()) {
            Iterator<Map.Entry<String, TargetLeechState>> it = targetStates.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, TargetLeechState> entry = it.next();
                TargetLeechState st = entry.getValue();
                if (st == null) {
                    it.remove();
                    continue;
                }
                st.removeSource(cId);
                if (st.isEmpty()) {
                    if (st.target != null && st.target.getMutableStats() != null) {
                        unapplySharedSlow(st.target);
                    }
                    it.remove();
                } else {
                    float minMult = st.getMinMult();
                    if (Math.abs(minMult - st.appliedMult) > 0.001f
                            && st.target != null && st.target.getMutableStats() != null) {
                        applySharedSlow(st.target, minMult);
                        st.appliedMult = minMult;
                    }
                }
            }
        }
    }

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || !lightOn) return;

        if (!runOnce) {
            runOnce = true;
            ship = weapon.getShip();
            weaponRef = weapon;
            if (ship == null || ship.getOriginalOwner() == -1) {
                if (weapon.getAnimation() != null) {
                    weapon.getAnimation().setFrame(0);
                }
                lightOn = false;
                return;
            }
            system = ship.getSystem();
            casterId = ship.getId();
            timeKey = ID + "_time_" + casterId;
            buffKey = ID + "_buff_" + casterId;
            if (system == null) {
                lightOn = false;
                return;
            }
        }

        // Always clean up if caster is retreating, died, became a hulk, or is no longer in play
        if (ship.isRetreating() || !ship.isAlive() || ship.isHulk() || !engine.isEntityInPlay(ship)) {
            if (bonus || !leeched.isEmpty()) {
                cleanup(engine, weapon);
            }
            return;
        }

        if (engine.isPaused()) return;

        if (system.isActive()) {

            boolean visible = MagicRender.screenCheck(1f, ship.getLocation());
            float effRange = getEffectiveRange(ship);

            if (!bonus) {
                bonus = true;
                clearLeeched(engine);
                leeching = 0f;
                timer.forceIntervalElapsed();
                getCasterMap(engine, true).put(casterId, this);

                if (visible) {
                    MagicRender.objectspace(
                            Global.getSettings().getSprite("graphics/fx/wormhole_ring_bright2.png"),
                            ship,
                            new Vector2f(),
                            new Vector2f(),
                            new Vector2f(effRange * 2f + 200f, effRange * 2f + 200f),
                            new Vector2f(-100, -100),
                            0,
                            0,
                            false,
                            new Color(255, 0, 50, 255),
                            true,
                            0.05f,
                            0.0f,
                            0.5f,
                            true
                    );
                }
            }

            level = system.getEffectLevel();

            // Advance VFX & scan timer using undilated combat-world delta so 2.5x timeflow
            // does not spawn 2.5x sprites/particles per real second
            float shipTimeMult = Math.max(0.01f, ship.getMutableStats().getTimeMult().getModifiedValue());
            timer.advance(amount / shipTimeMult);
            if (timer.intervalElapsed()) {
                nearbySet.clear();
                nearbyList.clear();

                int shipOwner = ship.getOwner();
                Vector2f shipLoc = ship.getLocation();
                float shipRadius = ship.getCollisionRadius();
                List<ShipAPI> ships = engine.getShips();
                for (int i = 0, size = ships.size(); i < size; i++) {
                    ShipAPI s = ships.get(i);
                    if (s == null || s.getOwner() == shipOwner || s.getOwner() == 100
                            || s.isHulk() || s.isShuttlePod() || !s.isAlive() || s.isPhased()) {
                        continue;
                    }
                    float maxDist = effRange + shipRadius + s.getCollisionRadius();
                    Vector2f sLoc = s.getLocation();
                    float dx = sLoc.x - shipLoc.x;
                    if (dx > maxDist || dx < -maxDist) continue;
                    float dy = sLoc.y - shipLoc.y;
                    if (dy > maxDist || dy < -maxDist) continue;
                    if (dx * dx + dy * dy <= maxDist * maxDist && isVisibleToSide(engine, s, shipOwner)) {
                        nearbySet.add(s);
                        nearbyList.add(s);
                    }
                }

                // Unleech any previously tracked ship that left range, phased, or died
                for (int i = leechedList.size() - 1; i >= 0; i--) {
                    ShipAPI s = leechedList.get(i);
                    if (!nearbySet.contains(s)) {
                        unapplyLeech(engine, s);
                        leeched.remove(s);
                        int last = leechedList.size() - 1;
                        if (i != last) {
                            leechedList.set(i, leechedList.get(last));
                        }
                        leechedList.remove(last);
                    }
                }

                boolean sourceVisible = MagicRender.screenCheck(0.1f, shipLoc);
                int alpha = Math.max(0, Math.min(255, (int) (200 * level)));
                Color leechColor = (visible || sourceVisible) ? new Color(255, 255, 255, alpha) : null;
                SpriteAPI leechSprite = (visible || sourceVisible) ? Global.getSettings().getSprite("graphics/fx/ora_leech.png") : null;
                float mult = 1f - (level * ENEMY_SLOW_REDUCTION);
                float sourceSize = shipRadius * 2f;

                // Apply/refresh leech on all current nearby enemies
                for (int i = 0, size = nearbyList.size(); i < size; i++) {
                    ShipAPI s = nearbyList.get(i);
                    applyLeech(engine, s, ship, mult, sourceSize, visible, sourceVisible, leechColor, leechSprite);
                    if (leeched.add(s)) {
                        leechedList.add(s);
                    }
                }

                // Compute timeflow leech bonus: ignore fighters/drones and deduplicate multi-module stations
                countedRoots.clear();
                float targets = 0f;
                for (int i = 0, size = leechedList.size(); i < size; i++) {
                    ShipAPI s = leechedList.get(i);
                    if (s.isFighter() || s.isDrone()) {
                        continue;
                    }
                    ShipAPI root = s;
                    while (root.getParentStation() != null) {
                        root = root.getParentStation();
                    }
                    if (!countedRoots.add(root)) {
                        continue;
                    }
                    if (root.isCapital()) {
                        targets += 30f;
                    } else if (root.isCruiser()) {
                        targets += 15f;
                    } else if (root.isDestroyer()) {
                        targets += 7f;
                    } else if (root.isFrigate()) {
                        targets += 3f;
                    }
                }
                if (targets > 0f) {
                    // soft cap formula for leeching ratio in [0, 1)
                    leeching = 1f - (1f / ((0.05f * targets) + 1f));
                } else {
                    leeching = 0f;
                }

                // visual effect
                if (weapon.getAnimation() != null) {
                    weapon.getAnimation().setFrame(1);
                }
                if (weapon.getSprite() != null) {
                    weapon.getSprite().setColor(
                            new Color(
                                    1f,
                                    1f,
                                    1f,
                                    (float) Math.min(
                                            1f,
                                            Math.max(
                                                    0f,
                                                    level * 0.75f + 0.25 * Math.random()
                                            )
                                    )
                            )
                    );
                }
            }

            // Update ship.timeMult and engine.timeMult together on the exact same cadence every frame
            // so State.IN / State.OUT never stutter from mismatched update rates
            float timeFlow = 1f;
            if (leeching > 0f && level > 0f) {
                timeFlow = 1f + (level * leeching * MAX_BUFF);
                ship.getMutableStats().getTimeMult().modifyMult(buffKey, timeFlow);
                if (ship == engine.getPlayerShip()) {
                    engine.getTimeMult().modifyMult(timeKey, 1f / timeFlow);
                } else {
                    engine.getTimeMult().unmodify(timeKey);
                }
            } else {
                unapplyBuff(ship);
                engine.getTimeMult().unmodify(timeKey);
            }

            if (ship == engine.getPlayerShip()) {
                engine.maintainStatusForPlayerShip("ora_newton",
                        "graphics/ORA/icons/hullsys/ora_newton.png",
                        UI0,
                        UI1 + String.format(Locale.US, "%.1fx", timeFlow),
                        leeching <= 0f
                );
            }

            if (visible && leeching > 0f) {
                // jitter
                ship.setJitterUnder(ship, Color.PINK, level * leeching / 2f, (int) (10 * leeching), level * 50f * leeching);
            }
        } else if (bonus) {
            cleanup(engine, weapon);
        }
    }

    private void cleanup(CombatEngineAPI engine, WeaponAPI weapon) {
        bonus = false;
        leeching = 0f;
        if (weapon != null) {
            if (weapon.getSprite() != null) {
                weapon.getSprite().setColor(Color.black);
            }
            if (weapon.getAnimation() != null) {
                weapon.getAnimation().setFrame(0);
            }
        }
        if (engine != null) {
            if (timeKey != null) {
                engine.getTimeMult().unmodify(timeKey);
            }
            Map<String, ORA_ascensionSystem> casters = getCasterMap(engine, false);
            if (casters != null && casterId != null) {
                casters.remove(casterId);
            }
        }
        if (ship != null) {
            unapplyBuff(ship);
        }
        clearLeeched(engine);
        nearbySet.clear();
        nearbyList.clear();
        countedRoots.clear();
    }

    private void clearLeeched(CombatEngineAPI engine) {
        for (int i = 0, size = leechedList.size(); i < size; i++) {
            unapplyLeech(engine, leechedList.get(i));
        }
        leeched.clear();
        leechedList.clear();
    }

    private void applyLeech(CombatEngineAPI engine, ShipAPI target, ShipAPI source, float mult,
            float size2, boolean visible, boolean sourceVisible, Color leechColor, SpriteAPI leechSprite) {
        if (target == null || target.getMutableStats() == null) return;

        Map<String, TargetLeechState> targetStates = getTargetStatesMap(engine, true);
        String targetId = target.getId();
        TargetLeechState st = targetStates.get(targetId);
        if (st == null) {
            st = new TargetLeechState(target);
            targetStates.put(targetId, st);
        } else {
            st.target = target;
        }
        st.putSource(casterId, mult);
        float minMult = st.getMinMult();
        if (Math.abs(minMult - st.appliedMult) > 0.001f || st.appliedMult >= 0.999f) {
            applySharedSlow(target, minMult);
            st.appliedMult = minMult;
        }

        if (!visible && !sourceVisible) {
            return;
        }

        Vector2f targetLoc = target.getLocation();
        Vector2f sourceLoc = source.getLocation();
        float size = target.getCollisionRadius() * 2f;
        float angle = angleBetween(targetLoc, sourceLoc);

        int particle;

        if (target.isCapital()) {
            particle = 4;
        } else if (target.isCruiser()) {
            particle = 3;
        } else if (target.isDestroyer()) {
            particle = 2;
        } else if (target.isFrigate()) {
            particle = 1;
        } else {
            particle = 0;
        }

        if (visible) {
            MagicRender.objectspace(
                    leechSprite,
                    target,
                    new Vector2f(),
                    new Vector2f(),
                    new Vector2f(size, size),
                    new Vector2f(),
                    angle + 180f,
                    0,
                    false,
                    leechColor,
                    true,
                    0.05f,
                    0.0f,
                    0.05f,
                    true
            );

            for (int i = 0; i < particle; i++) {
                engine.addHitParticle(
                        MathUtils.getPoint(targetLoc, target.getCollisionRadius() - (float) Math.random() * 50f, angle - 10f + (20f * (float) Math.random())),
                        MathUtils.getPoint(ZERO, 100f + (float) Math.random() * 100f, angle),
                        3f + 5f * (float) Math.random(),
                        0.5f,
                        0.25f + 0.5f * (float) Math.random(),
                        Color.pink
                );
            }
        }

        if (sourceVisible) {
            MagicRender.objectspace(
                    leechSprite,
                    source,
                    new Vector2f(),
                    new Vector2f(),
                    new Vector2f(size2, size2),
                    new Vector2f(),
                    angle,
                    0,
                    false,
                    leechColor,
                    true,
                    0.05f,
                    0.0f,
                    0.1f,
                    true
            );

            for (int i = 0; i < particle; i++) {
                engine.addHitParticle(
                        MathUtils.getPoint(sourceLoc, source.getCollisionRadius() + 50f + (float) Math.random() * 100f, angle + 170f + (20f * (float) Math.random())),
                        MathUtils.getPoint(ZERO, 100f + (float) Math.random() * 100f, angle),
                        3f + 5f * (float) Math.random(),
                        0.5f,
                        0.25f + 0.5f * (float) Math.random(),
                        Color.pink
                );
            }
        }
    }

    private static void applySharedSlow(ShipAPI target, float mult) {
        if (target == null || target.getMutableStats() == null) return;
        target.getMutableStats().getMaxSpeed().modifyMult(SHARED_LEECH_MOD_ID, mult);
        target.getMutableStats().getAcceleration().modifyMult(SHARED_LEECH_MOD_ID, mult);
        target.getMutableStats().getDeceleration().modifyMult(SHARED_LEECH_MOD_ID, mult);
        target.getMutableStats().getMaxTurnRate().modifyMult(SHARED_LEECH_MOD_ID, mult);
        target.getMutableStats().getTurnAcceleration().modifyMult(SHARED_LEECH_MOD_ID, mult);
    }

    private static void unapplySharedSlow(ShipAPI target) {
        if (target == null || target.getMutableStats() == null) return;
        target.getMutableStats().getMaxSpeed().unmodify(SHARED_LEECH_MOD_ID);
        target.getMutableStats().getAcceleration().unmodify(SHARED_LEECH_MOD_ID);
        target.getMutableStats().getDeceleration().unmodify(SHARED_LEECH_MOD_ID);
        target.getMutableStats().getMaxTurnRate().unmodify(SHARED_LEECH_MOD_ID);
        target.getMutableStats().getTurnAcceleration().unmodify(SHARED_LEECH_MOD_ID);
    }

    private void unapplyLeech(CombatEngineAPI engine, ShipAPI target) {
        if (target == null || target.getMutableStats() == null) return;
        if (engine != null && casterId != null) {
            Map<String, TargetLeechState> targetStates = getTargetStatesMap(engine, false);
            if (targetStates != null) {
                String targetId = target.getId();
                TargetLeechState st = targetStates.get(targetId);
                if (st != null) {
                    st.removeSource(casterId);
                    if (!st.isEmpty()) {
                        float minMult = st.getMinMult();
                        if (Math.abs(minMult - st.appliedMult) > 0.001f) {
                            applySharedSlow(target, minMult);
                            st.appliedMult = minMult;
                        }
                        return;
                    }
                    targetStates.remove(targetId);
                }
            }
        }
        unapplySharedSlow(target);
    }

    private static float angleBetween(Vector2f from, Vector2f to) {
        float dx = to.x - from.x;
        float dy = to.y - from.y;
        if (dx == 0f && dy == 0f) {
            return 0f;
        }
        return MathUtils.clampAngle((float) Math.toDegrees(FastTrig.atan2(dy, dx)));
    }

    private static boolean isVisibleToSide(CombatEngineAPI engine, ShipAPI ship, int owner) {
        if (owner + ship.getOwner() != 1) {
            return true;
        }
        FogOfWarAPI fog = engine.getFogOfWar(owner);
        return fog == null || fog.isVisible(ship);
    }

    private void unapplyBuff(ShipAPI targetShip) {
        if (targetShip == null || targetShip.getMutableStats() == null || buffKey == null) return;
        targetShip.getMutableStats().getTimeMult().unmodify(buffKey);
    }
}
