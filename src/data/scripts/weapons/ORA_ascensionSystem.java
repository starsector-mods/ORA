package data.scripts.weapons;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.EveryFrameWeaponEffectPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import org.magiclib.util.MagicRender;
import java.awt.Color;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import static data.scripts.util.ORA_txt.txt;

public class ORA_ascensionSystem implements EveryFrameWeaponEffectPlugin {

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
    // Cap max timeflow at 1f + MAX_BUFF = 3.0f (matching Scarab/Chronos balance)
    private final float MAX_BUFF = 2f;
    private final int RANGE = 1000;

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

            // maintain player status and timewarp; always unmodify timeKey if player transferred away
            if (ship == engine.getPlayerShip()) {
                engine.maintainStatusForPlayerShip("ora_newton",
                        "graphics/ORA/icons/hullsys/ora_newton.png",
                        UI0,
                        UI1 + Math.round(level * leeching * 100f * (1f - (1f / (MAX_BUFF + 1f)))) + UI2,
                        leeching <= 0f
                );

                float slowdown = 1f + (level * leeching * MAX_BUFF);
                engine.getTimeMult().modifyMult(timeKey, 1f / slowdown);
            } else {
                engine.getTimeMult().unmodify(timeKey);
            }

            if (visible) {
                // jitter
                ship.setJitterUnder(ship, Color.PINK, level * leeching / 2f, (int) (10 * leeching), level * 50f * leeching);
            }

            timer.advance(amount);
            if (timer.intervalElapsed()) {

                List<ShipAPI> nearby = AIUtils.getNearbyEnemies(ship, RANGE);
                Set<ShipAPI> nearbySet = new HashSet<>();
                for (ShipAPI s : nearby) {
                    if (s != null && s.isAlive()) {
                        nearbySet.add(s);
                    }
                }

                // Unleech any previously tracked ship that left range or died
                Iterator<ShipAPI> it = leeched.iterator();
                while (it.hasNext()) {
                    ShipAPI s = it.next();
                    if (!nearbySet.contains(s)) {
                        unapplyLeech(s);
                        it.remove();
                    }
                }

                // Apply/refresh leech on all current nearby enemies
                for (ShipAPI s : nearbySet) {
                    applyLeech(s, ship, level, visible);
                    leeched.add(s);
                }

                // apply the leeching bonus
                if (!leeched.isEmpty()) {
                    float targets = 0f;
                    for (ShipAPI s : leeched) {
                        if (s.isCapital()) {
                            targets += 30f;
                        } else if (s.isCruiser()) {
                            targets += 15f;
                        } else if (s.isDestroyer()) {
                            targets += 7f;
                        } else if (s.isFrigate()) {
                            targets += 3f;
                        } else {
                            targets += 1f;
                        }
                    }
                    // soft cap formula for leeching ratio in [0, 1)
                    leeching = 1f - (1f / ((0.05f * targets) + 1f));
                    applyBuff(ship, leeching, level);
                } else {
                    unapplyBuff(ship);
                    leeching = 0f;
                }

                // visual effect
                float effLevel = system.getEffectLevel();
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
                                                    effLevel * 0.75f + 0.25 * Math.random()
                                            )
                                    )
                            )
                    );
                }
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
    }

    private void clearLeeched() {
        for (ShipAPI s : leeched) {
            unapplyLeech(s);
        }
        leeched.clear();
    }

    private void applyLeech(ShipAPI target, ShipAPI source, float level, boolean visible) {
        if (target == null || target.getMutableStats() == null) return;
        float mult = 1f - (level * 0.5f);
        target.getMutableStats().getMaxSpeed().modifyMult(leechId, mult);
        target.getMutableStats().getAcceleration().modifyMult(leechId, mult);
        target.getMutableStats().getDeceleration().modifyMult(leechId, mult);
        target.getMutableStats().getMaxTurnRate().modifyMult(leechId, mult);
        target.getMutableStats().getTurnAcceleration().modifyMult(leechId, mult);

        float size = target.getCollisionRadius() * 2f;
        float angle = VectorUtils.getAngle(target.getLocation(), source.getLocation());
        float size2 = source.getCollisionRadius() * 2f;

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
                    Global.getSettings().getSprite("graphics/fx/ora_leech.png"),
                    target,
                    new Vector2f(),
                    new Vector2f(),
                    new Vector2f(size, size),
                    new Vector2f(),
                    angle + 180f,
                    0,
                    false,
                    new Color(255, 255, 255, (int) (200 * level)),
                    true,
                    0.05f,
                    0.0f,
                    0.05f,
                    true
            );

            for (int i = 0; i < particle; i++) {
                Global.getCombatEngine().addHitParticle(
                        MathUtils.getPoint(target.getLocation(), target.getCollisionRadius() - (float) Math.random() * 50f, angle - 10f + (20f * (float) Math.random())),
                        MathUtils.getPoint(new Vector2f(), 100f + (float) Math.random() * 100f, angle),
                        3f + 5f * (float) Math.random(),
                        0.5f,
                        0.25f + 0.5f * (float) Math.random(),
                        Color.pink
                );
            }
        }

        if (MagicRender.screenCheck(0.1f, source.getLocation())) {
            MagicRender.objectspace(
                    Global.getSettings().getSprite("graphics/fx/ora_leech.png"),
                    source,
                    new Vector2f(),
                    new Vector2f(),
                    new Vector2f(size2, size2),
                    new Vector2f(),
                    angle,
                    0,
                    false,
                    new Color(255, 255, 255, (int) (200 * level)),
                    true,
                    0.05f,
                    0.0f,
                    0.1f,
                    true
            );

            for (int i = 0; i < particle; i++) {
                Global.getCombatEngine().addHitParticle(
                        MathUtils.getPoint(source.getLocation(), source.getCollisionRadius() + 50f + (float) Math.random() * 100f, angle + 170f + (20f * (float) Math.random())),
                        MathUtils.getPoint(new Vector2f(), 100f + (float) Math.random() * 100f, angle),
                        3f + 5f * (float) Math.random(),
                        0.5f,
                        0.25f + 0.5f * (float) Math.random(),
                        Color.pink
                );
            }
        }
    }

    private void unapplyLeech(ShipAPI target) {
        if (target == null || target.getMutableStats() == null) return;
        target.getMutableStats().getMaxSpeed().unmodify(leechId);
        target.getMutableStats().getAcceleration().unmodify(leechId);
        target.getMutableStats().getDeceleration().unmodify(leechId);
        target.getMutableStats().getMaxTurnRate().unmodify(leechId);
        target.getMutableStats().getTurnAcceleration().unmodify(leechId);
    }

    private void applyBuff(ShipAPI targetShip, float bonusMult, float level) {
        targetShip.getMutableStats().getTimeMult().modifyMult(buffKey, 1f + level * bonusMult * MAX_BUFF);
    }

    private void unapplyBuff(ShipAPI targetShip) {
        if (targetShip == null || targetShip.getMutableStats() == null) return;
        targetShip.getMutableStats().getTimeMult().unmodify(buffKey);
    }
}
