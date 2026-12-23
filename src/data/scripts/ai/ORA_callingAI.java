//By Tartiflette, simple and fast rocket AI that will try to attack a target, and not reengage any if it misses.
package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;

public class ORA_callingAI implements MissileAIPlugin {

    private static final float DAMPING = 0.05f;
    private static final float RANDOMNESS = 20f;

    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private ShipAPI target;
    private Vector2f lead;
    private float deviation = 0f;
    private final IntervalUtil timer = new IntervalUtil(0.12f, 0.18f);
    private final int side;

    //////////////////////
    //  DATA COLLECTING //
    //////////////////////

    public ORA_callingAI(MissileAPI missile, ShipAPI launchingShip) {
        this.missile = missile;
        this.engine = Global.getCombatEngine();
        this.side = missile.getOwner();
        missile.setCollisionClass(CollisionClass.MISSILE_NO_FF);

        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        float range = missile.getWeapon() != null
                ? missile.getWeapon().getRange()
                : missile.getMaxFlightTime() * missile.getMaxSpeed();

        // Acquire target across full 180-degree half-angle (360-degree omni), matching ORA_missileDiscipline omniArcAllowed=true
        ShipAPI leadTarget = null;
        if (source != null && missile.getWeapon() != null) {
            WeaponGroupAPI group = source.getWeaponGroupFor(missile.getWeapon());
            if (group != null && group.isAutofiring() && group.getAutofirePlugin(missile.getWeapon()) != null) {
                AutofireAIPlugin auto = group.getAutofirePlugin(missile.getWeapon());
                if (auto.getTargetShip() != null && auto.getTargetShip().isAlive() && !auto.getTargetShip().isHulk()) {
                    leadTarget = auto.getTargetShip();
                }
            }
        }
        if (leadTarget == null && source != null) {
            ShipAPI st = source.getShipTarget();
            if (st != null && st.isAlive() && !st.isHulk() && st.getOwner() != missile.getOwner()) {
                float angOff = Math.abs(MathUtils.getShortestRotation(
                        missile.getFacing(), VectorUtils.getAngle(missile.getLocation(), st.getLocation())));
                if (angOff <= 180f && MathUtils.getDistance(missile, st) <= range + 250f) {
                    leadTarget = st;
                }
            }
        }
        if (leadTarget == null && source != null) {
            ShipAPI nearest = AIUtils.getNearestEnemy(missile);
            if (nearest != null && nearest.isAlive() && !nearest.isHulk() && !nearest.isFighter()) {
                float angOff = Math.abs(MathUtils.getShortestRotation(
                        missile.getFacing(), VectorUtils.getAngle(missile.getLocation(), nearest.getLocation())));
                if (angOff <= 180f && MathUtils.getDistance(missile, nearest) <= range + 250f) {
                    leadTarget = nearest;
                }
            }
        }

        this.target = leadTarget;
        if (target != null) {
            lead = AIUtils.getBestInterceptPoint(
                    missile.getLocation(),
                    missile.getMaxSpeed(),
                    target.getLocation(),
                    target.getVelocity()
            );
            if (lead == null) {
                lead = new Vector2f(target.getLocation());
            }
        } else {
            lead = MathUtils.getPoint(missile.getLocation(), Math.max(1000f, range), missile.getFacing());
        }

        timer.forceIntervalElapsed();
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

        if (missile.isFading() || missile.isFizzling() || missile.getOwner() != side) {
            if (MagicRender.screenCheck(0.1f, missile.getLocation())) {
                engine.addSmoothParticle(missile.getLocation(), missile.getVelocity(), 100, 0.5f, 0.25f, Color.blue);
                engine.addHitParticle(missile.getLocation(), missile.getVelocity(), 100, 1f, 0.1f, Color.white);
            }
            engine.removeEntity(missile);
            return;
        }

        // Forced acceleration by default
        missile.giveCommand(ShipCommand.ACCELERATE);

        timer.advance(amount);
        if (timer.intervalElapsed()) {
            float maxFT = Math.max(1f, missile.getMaxFlightTime());
            float factor = Math.max(0f, Math.min(1f, (maxFT - missile.getFlightTime()) / maxFT));
            deviation = (-(RANDOMNESS * 0.5f) + (float) Math.random() * RANDOMNESS) * factor;

            // Continuously re-lead live target so orbs converge and never U-turn on stale coordinates
            if (target != null) {
                if (target.isAlive() && !target.isHulk() && engine.isEntityInPlay(target)) {
                    Vector2f updated = AIUtils.getBestInterceptPoint(
                            missile.getLocation(),
                            missile.getMaxSpeed(),
                            target.getLocation(),
                            target.getVelocity()
                    );
                    lead = (updated != null) ? updated : target.getLocation();
                } else {
                    target = null;
                    lead = MathUtils.getPoint(missile.getLocation(), 1000f, missile.getFacing());
                }
            } else if (lead == null || MathUtils.getDistance(missile.getLocation(), lead) < 150f) {
                lead = MathUtils.getPoint(missile.getLocation(), 1000f, missile.getFacing());
            }
        }

        // Best angle for interception
        float aimAngle = deviation + MathUtils.getShortestRotation(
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

    private static float angleBetween(Vector2f from, Vector2f to) {
        float dx = to.x - from.x;
        float dy = to.y - from.y;
        if (dx == 0f && dy == 0f) {
            return 0f;
        }
        return MathUtils.clampAngle((float) Math.toDegrees(FastTrig.atan2(dy, dx)));
    }
}
