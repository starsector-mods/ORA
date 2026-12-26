package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.GuidedMissileAI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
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
    private static final int SHARD_COUNT = 3;
    private static final float SHARD_CONE = 18f;
    private static final float DETONATION_RANGE = 300f;
    private static final float DAMPING = 0.1f;
    private static final float CHECK_INTERVAL = 0.10f;

    private final float MAX_SPEED;
    private final int searchRange;
    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private CombatEntityAPI target;
    private Vector2f lead;
    private float timer = CHECK_INTERVAL;

    public ORA_invocationAI(MissileAPI missile, ShipAPI launchingShip) {
        this.engine = Global.getCombatEngine();
        this.missile = missile;
        this.MAX_SPEED = missile.getMaxSpeed();
        this.searchRange = (missile.getWeapon() != null ? (int) missile.getWeapon().getRange() : 1150) + 300;
        missile.setCollisionClass(CollisionClass.NONE);

        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        CombatEntityAPI picked = null;

        // Capture intended autofire target immediately in constructor before shipTarget changes
        if (source != null && missile.getWeapon() != null) {
            WeaponGroupAPI group = source.getWeaponGroupFor(missile.getWeapon());
            if (group != null && group.isAutofiring() && group.getAutofirePlugin(missile.getWeapon()) != null) {
                AutofireAIPlugin auto = group.getAutofirePlugin(missile.getWeapon());
                ShipAPI autoTarget = auto.getTargetShip();
                if (isValidTarget(autoTarget)) {
                    picked = autoTarget;
                }
            }
        }
        if (picked == null && source != null) {
            ShipAPI st = source.getShipTarget();
            if (isValidTarget(st) && MathUtils.getDistance(missile, st) <= searchRange + st.getCollisionRadius()) {
                picked = st;
            }
        }
        if (picked == null) {
            picked = acquireFallbackTarget();
        }

        setTarget(picked);
        if (this.target != null && this.target.getLocation() != null) {
            updateLead();
        }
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

        // Always accelerate even without a target so the missile doesn't stall unpowered
        missile.giveCommand(ShipCommand.ACCELERATE);

        timer += amount;
        boolean targetInvalid = !isValidTarget(target);
        if (targetInvalid) {
            target = null;
            lead = null;
            if (timer >= CHECK_INTERVAL) {
                timer -= CHECK_INTERVAL;
                CombatEntityAPI reacquired = acquireFallbackTarget();
                if (isValidTarget(reacquired)) {
                    setTarget(reacquired);
                    updateLead();
                }
            }
            if (target == null) {
                return;
            }
        } else if (timer >= CHECK_INTERVAL) {
            timer -= CHECK_INTERVAL;

            // Detonation check
            if (MathUtils.isWithinRange(missile, target, DETONATION_RANGE)) {
                float aim = (target.getLocation() != null)
                        ? angleBetween(missile.getLocation(), target.getLocation())
                        : (missile.getVelocity().lengthSquared() > 1f
                                ? VectorUtils.getFacing(missile.getVelocity())
                                : missile.getFacing());

                float step = SHARD_CONE / (SHARD_COUNT - 1);
                float startAngle = aim - (SHARD_CONE * 0.5f);
                for (int i = 0; i < SHARD_COUNT; i++) {
                    float shardAngle = MathUtils.clampAngle(startAngle + step * i);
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

            updateLead();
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

    private CombatEntityAPI acquireFallbackTarget() {
        CombatEntityAPI picked = MagicTargeting.pickTarget(
                missile, MagicTargeting.targetSeeking.NO_RANDOM, searchRange, 180, 0, 1, 1, 1, 1, true);
        if (!isValidTarget(picked)) {
            picked = MagicTargeting.pickTarget(
                    missile, MagicTargeting.targetSeeking.NO_RANDOM, searchRange, 360, 0, 1, 1, 1, 1, true);
        }
        return isValidTarget(picked) ? picked : null;
    }

    private boolean isValidTarget(CombatEntityAPI candidate) {
        if (candidate == null || candidate.getOwner() == missile.getOwner()) {
            return false;
        }
        if (engine != null && !engine.isEntityInPlay(candidate)) {
            return false;
        }
        if (candidate instanceof ShipAPI) {
            ShipAPI s = (ShipAPI) candidate;
            return s.isAlive() && !s.isHulk();
        }
        return true;
    }

    private void updateLead() {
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
