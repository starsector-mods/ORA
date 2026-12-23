//By Tartiflette, simple and fast rocket AI that tracks a target cleanly without U-turning on stale lead points.
package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;
import org.magiclib.util.MagicTargeting;

public class ORA_prayerAI implements MissileAIPlugin {

    private static final float DAMPING = 0.05f;

    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private ShipAPI target;
    private Vector2f lead;
    private final Vector2f spreadOffset = new Vector2f();
    private boolean launch = false;
    private final float MAX_SPEED;
    private final float offset;
    private final IntervalUtil reLeadTimer = new IntervalUtil(0.12f, 0.18f);

    //////////////////////
    //  DATA COLLECTING //
    //////////////////////

    public ORA_prayerAI(MissileAPI missile, ShipAPI launchingShip) {
        this.missile = missile;
        missile.setCollisionClass(CollisionClass.MISSILE_NO_FF);
        this.MAX_SPEED = missile.getMaxSpeed();
        this.offset = MathUtils.getRandomNumberInRange(2.0f, 4.0f);
        this.engine = Global.getCombatEngine();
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

        if (missile.isFading() || missile.isFizzling()) {
            if (MagicRender.screenCheck(0.1f, missile.getLocation())) {
                engine.addSmoothParticle(missile.getLocation(), missile.getVelocity(), 100, 0.5f, 0.25f, Color.blue);
                engine.addHitParticle(missile.getLocation(), missile.getVelocity(), 100, 1f, 0.1f, Color.white);
            }
            engine.removeEntity(missile);
            return;
        }

        // Forced acceleration by default
        missile.giveCommand(ShipCommand.ACCELERATE);

        if (!launch) {
            // Find proper target within 180-degree cone (matching ORA_missileDiscipline)
            target = (ShipAPI) MagicTargeting.pickMissileTarget(
                    missile,
                    MagicTargeting.targetSeeking.NO_RANDOM,
                    2000,
                    180,
                    1,
                    2,
                    4,
                    8,
                    16
            );

            if (target == null) {
                lead = MathUtils.getPoint(missile.getLocation(), 2000f,
                        missile.getFacing() + MathUtils.getRandomNumberInRange(-15f, 15f));
            } else {
                // Per-rocket spread within target collision radius so volleys saturate shields cleanly
                Vector2f rand = MathUtils.getRandomPointInCircle(new Vector2f(), target.getCollisionRadius() * 0.55f);
                spreadOffset.set(rand.x, rand.y);
                updateLead();
            }

            launch = (lead != null);
            return;
        }

        reLeadTimer.advance(amount);
        if (reLeadTimer.intervalElapsed()) {
            if (target != null) {
                if (target.isAlive() && !target.isHulk() && engine.isEntityInPlay(target)) {
                    updateLead();
                } else {
                    target = null;
                    lead = MathUtils.getPoint(missile.getLocation(), 1500f, missile.getFacing());
                }
            } else if (lead == null || MathUtils.getDistance(missile.getLocation(), lead) < 150f) {
                lead = MathUtils.getPoint(missile.getLocation(), 1500f, missile.getFacing());
            }
        }

        // Best angle for interception
        float aimAngle = (float) FastTrig.sin(offset * missile.getElapsed()) * 7f
                + MathUtils.getShortestRotation(
                        missile.getFacing(),
                        angleBetween(missile.getLocation(), lead)
                );

        if (aimAngle < 0) {
            missile.giveCommand(ShipCommand.TURN_RIGHT);
        } else {
            missile.giveCommand(ShipCommand.TURN_LEFT);
        }

        // Damp angular velocity if the missile aim is getting close to the targeted angle
        if (Math.abs(aimAngle) < Math.abs(missile.getAngularVelocity()) * DAMPING) {
            missile.setAngularVelocity(aimAngle / DAMPING);
        }
    }

    private void updateLead() {
        Vector2f intercept = AIUtils.getBestInterceptPoint(
                missile.getLocation(),
                MAX_SPEED,
                target.getLocation(),
                target.getVelocity()
        );
        if (intercept == null) {
            intercept = new Vector2f(target.getLocation());
        } else {
            intercept = new Vector2f(intercept);
        }
        intercept.x += spreadOffset.x;
        intercept.y += spreadOffset.y;
        lead = intercept;
    }

    private static float angleBetween(Vector2f from, Vector2f to) {
        float dx = to.x - from.x;
        float dy = to.y - from.y;
        if (dx == 0f && dy == 0f) {
            return 0f;
        }
        return MathUtils.clampAngle((float) Math.toDegrees(FastTrig.atan2(dy, dx)));
    }
}
