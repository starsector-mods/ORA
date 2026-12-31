//By Tartiflette
package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CollisionGridAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.GuidedMissileAI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import org.magiclib.util.MagicRender;
import java.awt.Color;
import java.util.Iterator;
import java.util.List;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_echoesAI implements MissileAIPlugin, GuidedMissileAI {

    private static final float SHIP_RANGE = 50f;
    private static final float EMP_DAMAGE = 125f;
    private static final float MISSILE_RANGE = 150f;
    private static final float MISSILE_RANGE_SQ = MISSILE_RANGE * MISSILE_RANGE;
    private static final float MISSILE_BOX = MISSILE_RANGE * 2f;
    private static final Vector2f ZERO = new Vector2f(0f, 0f);
    private static final Color WAVE_COLOR = new Color(50, 150, 250, 250);
    private static final Color EMP_FRINGE_COLOR = new Color(150, 50, 250, 64);
    private static final Color EMP_CORE_COLOR = new Color(150, 200, 250, 64);
    private static final Color[] SHIMMER_COLORS = new Color[32];

    static {
        for (int i = 0; i < SHIMMER_COLORS.length; i++) {
            SHIMMER_COLORS[i] = new Color(
                    0.8f + 0.2f * (float) Math.random(),
                    0.8f + 0.2f * (float) Math.random(),
                    0.8f + 0.2f * (float) Math.random()
            );
        }
    }

    //////////////////////
    //    VARIABLES     //
    //////////////////////

    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private final SpriteAPI sprite;
    private final Vector2f scratchPos = new Vector2f();
    private CombatEntityAPI target;
    private final IntervalUtil timer = new IntervalUtil(0.05f, 0.15f);
    private final IntervalUtil flickerTimer = new IntervalUtil(0.03f, 0.05f);

    //////////////////////
    //  DATA COLLECTING //
    //////////////////////

    public ORA_echoesAI(MissileAPI missile, ShipAPI launchingShip) {
        this.engine = Global.getCombatEngine();
        this.missile = missile;
        target = null;
        missile.setCollisionClass(CollisionClass.NONE);
        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        if (source != null && source.getMutableStats() != null && missile.getEngineStats() != null) {
            MutableShipStatsAPI st = source.getMutableStats();
            float spdMult = (st.getEnergyProjectileSpeedMult() != null ? st.getEnergyProjectileSpeedMult().getModifiedValue() : 1f)
                    * (st.getProjectileSpeedMult() != null ? st.getProjectileSpeedMult().getModifiedValue() : 1f);
            if (Math.abs(spdMult - 1f) > 0.01f) {
                missile.getEngineStats().getMaxSpeed().modifyMult("ORA_energy_proj_spd", spdMult);
                missile.getEngineStats().getAcceleration().modifyMult("ORA_energy_proj_spd", spdMult);
                missile.updateMaxSpeed();
                if (missile.getVelocity() != null) {
                    missile.getVelocity().scale(spdMult);
                }
            }
        }
        this.sprite = missile.getSpriteAPI();
        if (this.sprite != null) {
            this.sprite.setAdditiveBlend();
        }
    }

    //////////////////////
    //   MAIN AI LOOP   //
    //////////////////////

    @Override
    public void advance(float amount) {
        if (engine == null) {
            engine = Global.getCombatEngine();
        }
        if (engine == null || engine.isPaused()) {
            return;
        }

        Vector2f mLoc = missile.getLocation();
        Vector2f mVel = missile.getVelocity();
        boolean visible = MagicRender.screenCheck(0.1f, mLoc);

        // Clean end-of-life fade/fizzle handling outside the interval timer
        if (missile.isFizzling() || missile.isFading()) {
            if (visible) {
                engine.spawnExplosion(mLoc, ZERO, WAVE_COLOR, 175f, 0.5f);
                engine.addHitParticle(mLoc, ZERO, 150f, 1f, 0.25f, WAVE_COLOR);
                engine.addHitParticle(mLoc, ZERO, 150f, 1f, 0.1f, Color.white);
            }
            engine.removeEntity(missile);
            return;
        }

        missile.giveCommand(ShipCommand.ACCELERATE);

        Global.getSoundPlayer().playLoop("ora_echoesS", missile, 1, 0.5f, mLoc, mVel);

        flickerTimer.advance(amount);
        if (flickerTimer.intervalElapsed() && sprite != null && visible) {
            sprite.setColor(SHIMMER_COLORS[(int) (Math.random() * SHIMMER_COLORS.length)]);

            int flip = (Math.random() > 0.5) ? -1 : 1;
            sprite.setSize(
                    flip * (88f * (0.8f + 0.4f * (float) Math.random())),
                    88f * (0.8f + 0.2f * (float) Math.random())
            );
            sprite.setCenter(
                    flip * (39f + 10f * (float) Math.random()),
                    39f + 10f * (float) Math.random()
            );
        }

        if (mVel != null && mVel.lengthSquared() > 1f) {
            missile.setFacing(VectorUtils.getFacing(mVel));
        }

        timer.advance(amount);

        if (timer.intervalElapsed()) {
            if (visible) {
                engine.addHitParticle(
                        mLoc,
                        mVel,
                        200f * (0.75f + 0.25f * (float) Math.random()),
                        1f,
                        0.1f,
                        WAVE_COLOR
                );

                double a1 = Math.random() * Math.PI * 2.0;
                float d1 = (float) Math.sqrt(Math.random()) * 44f;
                scratchPos.set(mLoc.x + (float) Math.cos(a1) * d1, mLoc.y + (float) Math.sin(a1) * d1);
                engine.addHitParticle(scratchPos, ZERO, 10f, 1f, 0.5f, WAVE_COLOR);

                double a2 = Math.random() * Math.PI * 2.0;
                float d2 = (float) Math.sqrt(Math.random()) * 44f;
                scratchPos.set(mLoc.x + (float) Math.cos(a2) * d2, mLoc.y + (float) Math.sin(a2) * d2);
                engine.addHitParticle(scratchPos, ZERO, 20f, 1f, 0.2f, WAVE_COLOR);
            }

            int missileOwner = missile.getOwner();
            float missileRadius = missile.getCollisionRadius();
            ShipAPI source = missile.getSource();
            if (source != null) {
                float dmgMult = 1f;
                if (source.getMutableStats() != null
                        && source.getMutableStats().getEnergyWeaponDamageMult() != null) {
                    dmgMult = source.getMutableStats().getEnergyWeaponDamageMult().getModifiedValue();
                }
                float arcDamage = 20f * dmgMult;

                List<ShipAPI> ships = engine.getShips();
                for (int i = 0, size = ships.size(); i < size; i++) {
                    ShipAPI s = ships.get(i);
                    if (s == null || !s.isAlive() || s.getOwner() == missileOwner || s.getOwner() == 100
                            || s.isHulk() || s.isShuttlePod()
                            || s.getCollisionClass() == CollisionClass.NONE || s.getLocation() == null) {
                        continue;
                    }
                    float maxDist = SHIP_RANGE + missileRadius + s.getCollisionRadius();
                    Vector2f sLoc = s.getLocation();
                    float dx = sLoc.x - mLoc.x;
                    if (dx > maxDist || dx < -maxDist) continue;
                    float dy = sLoc.y - mLoc.y;
                    if (dy > maxDist || dy < -maxDist) continue;
                    if (dx * dx + dy * dy <= maxDist * maxDist && ORA_combatAIUtil.isVisibleToSide(engine, s, missileOwner)) {
                        engine.spawnEmpArc(source,
                                mLoc,
                                s,
                                s,
                                DamageType.ENERGY,
                                arcDamage,
                                EMP_DAMAGE,
                                1000f,
                                null,
                                3f,
                                EMP_FRINGE_COLOR,
                                EMP_CORE_COLOR
                        );
                    }
                }
            }

            CollisionGridAPI missileGrid = engine.getMissileGrid();
            if (missileGrid == null) {
                return;
            }
            Iterator<Object> mIt = missileGrid.getCheckIterator(mLoc, MISSILE_BOX, MISSILE_BOX);
            while (mIt.hasNext()) {
                Object o = mIt.next();
                if (!(o instanceof MissileAPI)) continue;
                MissileAPI m = (MissileAPI) o;
                if (m == missile || m.getOwner() == missileOwner || m.getCollisionClass() == CollisionClass.NONE
                        || m.isFizzling() || m.isFading() || m.isFlare() || m.isMine()
                        || m.getLocation() == null) {
                    continue;
                }
                Vector2f otherLoc = m.getLocation();
                float dx = otherLoc.x - mLoc.x;
                if (dx > MISSILE_RANGE || dx < -MISSILE_RANGE) continue;
                float dy = otherLoc.y - mLoc.y;
                if (dy > MISSILE_RANGE || dy < -MISSILE_RANGE) continue;
                if (dx * dx + dy * dy > MISSILE_RANGE_SQ) continue;

                float r = (float) Math.random();
                if (r > 0.75f) {
                    m.setArmedWhileFizzling(false);
                }
                if (r <= 0.5f) continue;

                m.flameOut();
                if (visible) {
                    engine.addHitParticle(
                            otherLoc,
                            m.getVelocity(),
                            50f,
                            1f,
                            0.25f,
                            WAVE_COLOR
                    );
                }
            }
        }
    }

    @Override
    public CombatEntityAPI getTarget() {
        return target;
    }

    @Override
    public void setTarget(CombatEntityAPI target) {
        this.target = target;
    }
    
    public void init(CombatEngineAPI engine) {}
}