package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.GuidedMissileAI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import java.awt.Color;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicRender;
import org.magiclib.util.MagicTargeting;

public class ORA_invocationAI implements MissileAIPlugin, GuidedMissileAI {

    private static final Vector2f ZERO = new Vector2f(0f, 0f);
    private static final Color EXPLOSION_COLOR = new Color(100, 25, 200, 255);
    private static final int SHARD_COUNT = 6;
    private static final float SHARD_CONE = 24f;

    //////////////////////
    //     SETTINGS     //
    //////////////////////

    // Damping of the turn speed when closing on the desired aim. The smaller the snappier.
    private final float DAMPING = 0.1f;

    // Max speed of the missile after modifiers.
    private final float MAX_SPEED;
    private final float DETONATION_RANGE = 300f;
    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private CombatEntityAPI target;
    private Vector2f lead;
    private boolean launch = true;
    private float timer = 0f;
    private final float check = 0.10f;

    public ORA_invocationAI(MissileAPI missile, ShipAPI launchingShip) {
        this.engine = Global.getCombatEngine();
        this.missile = missile;
        this.MAX_SPEED = missile.getMaxSpeed();
    }

    @Override
    public void advance(float amount) {
        if (engine == null) {
            engine = Global.getCombatEngine();
        }
        if (engine == null || engine.isPaused()) {
            return;
        }

        // Instant fade of disabled missiles
        if (missile.isFizzling() || missile.isFading()) {
            if (MagicRender.screenCheck(0.1f, missile.getLocation())) {
                engine.addSmoothParticle(missile.getLocation(), missile.getVelocity(), 100, 0.5f, 0.25f, Color.blue);
                engine.addHitParticle(missile.getLocation(), missile.getVelocity(), 100, 1f, 0.1f, Color.white);
            }
            engine.removeEntity(missile);
            return;
        }

        // Target acquisition on launch (prefer 180-degree forward cone, fall back to 360-degree omni so off-bore shots never dud)
        if (launch) {
            launch = false;
            int range = missile.getWeapon() != null ? (int) missile.getWeapon().getRange() : 1150;
            CombatEntityAPI picked = MagicTargeting.pickTarget(
                    missile, MagicTargeting.targetSeeking.NO_RANDOM, range, 180, 0, 1, 1, 1, 1, true);
            if (picked == null) {
                picked = MagicTargeting.pickTarget(
                        missile, MagicTargeting.targetSeeking.NO_RANDOM, range, 360, 0, 1, 1, 1, 1, true);
            }
            setTarget(picked);
            missile.setCollisionClass(CollisionClass.NONE);
            timer = check;
        }

        // Always accelerate even without a target so the missile doesn't stall unpowered
        missile.giveCommand(ShipCommand.ACCELERATE);

        if (target == null || !engine.isEntityInPlay(target)) {
            return;
        }

        timer += amount;
        if (timer >= check) {
            timer -= check;

            // Detonation check
            if (MathUtils.isWithinRange(missile, target, DETONATION_RANGE)) {
                float aim = missile.getVelocity().lengthSquared() > 1f
                        ? VectorUtils.getFacing(missile.getVelocity())
                        : missile.getFacing();

                float step = SHARD_CONE / (SHARD_COUNT - 1);
                float startAngle = aim - (SHARD_CONE * 0.5f);
                for (int i = 0; i < SHARD_COUNT; i++) {
                    float shardAngle = startAngle + step * i + ((float) Math.random() - 0.5f) * 2f;
                    engine.spawnProjectile(
                            missile.getSource(),
                            missile.getWeapon(),
                            "ora_invoked",
                            missile.getLocation(),
                            shardAngle,
                            ZERO
                    );
                }

                if (MagicRender.screenCheck(0.2f, missile.getLocation())) {
                    // shockwave
                    MagicRender.battlespace(
                            Global.getSettings().getSprite("graphics/fx/ora_shockwave.png"),
                            new Vector2f(missile.getLocation()),
                            MathUtils.getPoint(ZERO, 400, aim),
                            new Vector2f(1, 1),
                            new Vector2f(1100, 1400),
                            aim - 90,
                            0,
                            Color.white,
                            true,
                            0f,
                            0.3f,
                            0.3f
                    );

                    // flare1
                    MagicRender.battlespace(
                            Global.getSettings().getSprite("graphics/ORA/weapons/ora_flare1.png"),
                            new Vector2f(missile.getLocation()),
                            new Vector2f(),
                            (Vector2f) (new Vector2f(500, 40)).scale(0.75f + 0.25f * (float) Math.random()),
                            new Vector2f(1000, 80),
                            0,
                            0,
                            Color.white,
                            true,
                            0f,
                            0.1f,
                            0.2f
                    );

                    // flare2
                    MagicRender.battlespace(
                            Global.getSettings().getSprite("graphics/ORA/weapons/ora_flare2.png"),
                            new Vector2f(missile.getLocation()),
                            new Vector2f(),
                            (Vector2f) (new Vector2f(600, 60)).scale(0.5f + (float) Math.random()),
                            new Vector2f(1200, 120),
                            0,
                            0,
                            Color.white,
                            true,
                            0f,
                            0.1f,
                            0.2f
                    );

                    // flash
                    engine.addSmoothParticle(missile.getLocation(), ZERO, 800, 0.5f, 0.3f, Color.blue);
                    engine.addHitParticle(missile.getLocation(), ZERO, 600, 1f, 0.2f, Color.white);
                    engine.spawnExplosion(missile.getLocation(), ZERO, EXPLOSION_COLOR, 500, 0.25f);
                }

                // sound
                Global.getSoundPlayer().playSound("ora_invocated", 1, 1, missile.getLocation(), missile.getVelocity());

                engine.removeEntity(missile);
                return;
            }

            // Best intercepting point
            lead = AIUtils.getBestInterceptPoint(
                    missile.getLocation(),
                    MAX_SPEED,
                    target.getLocation(),
                    target.getVelocity()
            );
            if (lead == null) {
                lead = target.getLocation();
            }
        }

        if (lead == null) {
            lead = target.getLocation();
        }

        // Aim angle for interception
        float correctAngle = angleBetween(missile.getLocation(), lead);
        float aimAngle = MathUtils.getShortestRotation(missile.getFacing(), correctAngle);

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

    @Override
    public CombatEntityAPI getTarget() {
        return target;
    }

    @Override
    public void setTarget(CombatEntityAPI target) {
        this.target = target;
    }
}