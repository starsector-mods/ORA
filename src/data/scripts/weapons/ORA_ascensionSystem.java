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
import org.magiclib.util.MagicRender;
import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lwjgl.util.vector.Vector2f;
import static data.scripts.util.ORA_txt.txt;

public class ORA_ascensionSystem implements EveryFrameWeaponEffectPlugin {

    private static final Vector2f ZERO = new Vector2f(0f, 0f);
    private boolean lightOn = true;
    private float leeching = 0f, level = 0f;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private boolean bonus = false, runOnce = false;
    private final IntervalUtil timer = new IntervalUtil(0.05f, 0.05f);
    private final String ID = "AscensionLeech";
    private String leechId;
    private String timeKey;
    private String buffKey;

    private final String UI0 = txt("sstm_newton0");
    private final String UI1 = txt("sstm_newton1");
    private final String UI2 = txt("%");

    private final Set<ShipAPI> leeched = new HashSet<>();
    private final List<ShipAPI> leechedList = new ArrayList<>();
    private final Set<ShipAPI> nearbySet = new HashSet<>();
    private final List<ShipAPI> nearbyList = new ArrayList<>();
    private final Set<ShipAPI> countedRoots = new HashSet<>();
    // Cap max timeflow at 1f + MAX_BUFF = 2.5f and enemy slow debuff at -35% (0.65f)
    private static final float MAX_BUFF = 1.5f;
    private static final float ENEMY_SLOW_REDUCTION = 0.35f;
    private static final int RANGE = 1000;

    @Override
    public void advance(float amount, CombatEngineAPI engine, WeaponAPI weapon) {
        if (engine == null || !lightOn) return;

        if (!runOnce) {
            runOnce = true;
            ship = weapon.getShip();
            if (ship == null || ship.getOriginalOwner() == -1) {
                if (weapon.getAnimation() != null) {
                    weapon.getAnimation().setFrame(0);
                }
                lightOn = false;
                return;
            }
            system = ship.getSystem();
            leechId = ID + "_" + ship.getId();
            timeKey = ID + "_time_" + ship.getId();
            buffKey = ID + "_buff_" + ship.getId();
            if (system == null) {
                lightOn = false;
                return;
            }
        }

        // Always clean up if caster died, became a hulk, or is no longer in play
        if (!ship.isAlive() || ship.isHulk() || !engine.isEntityInPlay(ship)) {
            if (bonus || !leeched.isEmpty()) {
                cleanup(engine, weapon);
            }
            return;
        }

        if (engine.isPaused()) return;

        if (system.isActive()) {

            boolean visible = MagicRender.screenCheck(1f, ship.getLocation());

            if (!bonus) {
                bonus = true;
                clearLeeched();
                leeching = 0f;

                if (visible) {
                    MagicRender.objectspace(
                            Global.getSettings().getSprite("graphics/fx/wormhole_ring_bright2.png"),
                            ship,
                            new Vector2f(),
                            new Vector2f(),
                            new Vector2f(RANGE * 2 + 200, RANGE * 2 + 200),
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
                    if (s == null || s.getOwner() == shipOwner || s.isHulk() || s.isShuttlePod() || !s.isAlive()) {
                        continue;
                    }
                    float maxDist = RANGE + shipRadius + s.getCollisionRadius();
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

                // Unleech any previously tracked ship that left range or died
                for (int i = leechedList.size() - 1; i >= 0; i--) {
                    ShipAPI s = leechedList.get(i);
                    if (!nearbySet.contains(s)) {
                        unapplyLeech(s);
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
            if (leeching > 0f && level > 0f) {
                float timeFlow = 1f + (level * leeching * MAX_BUFF);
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
                        UI1 + Math.round(level * leeching * 100f * (1f - (1f / (MAX_BUFF + 1f)))) + UI2,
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
        if (weapon.getSprite() != null) {
            weapon.getSprite().setColor(Color.black);
        }
        if (weapon.getAnimation() != null) {
            weapon.getAnimation().setFrame(0);
        }
        engine.getTimeMult().unmodify(timeKey);
        if (ship != null) {
            unapplyBuff(ship);
        }
        clearLeeched();
        nearbySet.clear();
        nearbyList.clear();
        countedRoots.clear();
    }

    private void clearLeeched() {
        for (int i = 0, size = leechedList.size(); i < size; i++) {
            unapplyLeech(leechedList.get(i));
        }
        leeched.clear();
        leechedList.clear();
    }

    private void applyLeech(CombatEngineAPI engine, ShipAPI target, ShipAPI source, float mult,
            float size2, boolean visible, boolean sourceVisible, Color leechColor, SpriteAPI leechSprite) {
        if (target == null || target.getMutableStats() == null) return;
        target.getMutableStats().getMaxSpeed().modifyMult(leechId, mult);
        target.getMutableStats().getAcceleration().modifyMult(leechId, mult);
        target.getMutableStats().getDeceleration().modifyMult(leechId, mult);
        target.getMutableStats().getMaxTurnRate().modifyMult(leechId, mult);
        target.getMutableStats().getTurnAcceleration().modifyMult(leechId, mult);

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
        return fog == null || fog.isVisible(ship.getLocation());
    }

    private void unapplyLeech(ShipAPI target) {
        if (target == null || target.getMutableStats() == null) return;
        target.getMutableStats().getMaxSpeed().unmodify(leechId);
        target.getMutableStats().getAcceleration().unmodify(leechId);
        target.getMutableStats().getDeceleration().unmodify(leechId);
        target.getMutableStats().getMaxTurnRate().unmodify(leechId);
        target.getMutableStats().getTurnAcceleration().unmodify(leechId);
    }

    private void unapplyBuff(ShipAPI targetShip) {
        if (targetShip == null || targetShip.getMutableStats() == null) return;
        targetShip.getMutableStats().getTimeMult().unmodify(buffKey);
    }
}
