package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.GuidedMissileAI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import java.awt.Color;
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
    private static final float BASE_SHARD_SPEED = 1000f;
    private static final float DETONATION_RANGE = 250f;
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
        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        // Preserve energy projectile speed bonuses (e.g., ora_solid, ora_stabilizers) on missile-class carrier orb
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
        this.MAX_SPEED = missile.getMaxSpeed();
        this.searchRange = (missile.getWeapon() != null ? (int) missile.getWeapon().getRange() : 1150) + 300;
        missile.setCollisionClass(CollisionClass.NONE);

        CombatEntityAPI picked = ORA_missileAIHelper.getAutofireTargetShip(source, missile.getWeapon());
        if (!isValidTarget(picked)) picked = null;
        if (picked == null && source != null) {
            ShipAPI st = source.getShipTarget();
            if (isValidTarget(st) && MathUtils.getDistance(missile, st) <= searchRange + st.getCollisionRadius()) {
                picked = st;
            }
        }
        if (picked == null) picked = acquireFallbackTarget();

        setTarget(picked);
        if (this.target != null && this.target.getLocation() != null) {
            updateLead();
        }
    }

    @Override
    public void advance(float amount) {
        if (engine == null) engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) return;
        if (ORA_missileAIHelper.handleBlueFadeOrFizzle(engine, missile, false)) return;

        // Always accelerate even without a target so the missile doesn't stall unpowered
        missile.giveCommand(ShipCommand.ACCELERATE);

        timer += amount;
        if (!isValidTarget(target)) {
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
            if (target == null) return;
        } else {
            // Detonation check every frame so high-velocity ora_solid orbs never overshoot between 0.10s ticks
            boolean targetPhased = (target instanceof ShipAPI) && ((ShipAPI) target).isPhased();
            if (!targetPhased && MathUtils.isWithinRange(missile, target, DETONATION_RANGE)) {
                detonateAndSpawnShards();
                return;
            }
            if (timer >= CHECK_INTERVAL) {
                timer -= CHECK_INTERVAL;
                updateLead();
            }
        }

        if (lead == null) lead = target.getLocation();
        float aimAngle = MathUtils.getShortestRotation(
                missile.getFacing(),
                ORA_combatAIUtil.angleBetween(missile.getLocation(), lead)
        );
        ORA_missileAIHelper.steerWithDamping(missile, aimAngle, DAMPING);
    }

    private void detonateAndSpawnShards() {
        Vector2f detAim = (target.getLocation() != null)
                ? AIUtils.getBestInterceptPoint(
                        missile.getLocation(),
                        resolveShardSpeed(),
                        target.getLocation(),
                        target.getVelocity() != null ? target.getVelocity() : ZERO
                )
                : null;
        if (detAim == null) detAim = target.getLocation();
        float aim = (detAim != null)
                ? ORA_combatAIUtil.angleBetween(missile.getLocation(), detAim)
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
            engine.addSmoothParticle(missile.getLocation(), ZERO, 800, 0.5f, 0.3f, Color.blue);
            engine.addHitParticle(missile.getLocation(), ZERO, 600, 1f, 0.2f, Color.white);
            engine.spawnExplosion(missile.getLocation(), ZERO, EXPLOSION_COLOR, 500, 0.25f);
        }

        Global.getSoundPlayer().playSound("ora_invocated", 1, 1, missile.getLocation(), missile.getVelocity());
        engine.removeEntity(missile);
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

    private float resolveShardSpeed() {
        float speed = BASE_SHARD_SPEED;
        ShipAPI src = missile.getSource();
        if (src != null && src.getMutableStats() != null) {
            MutableShipStatsAPI st = src.getMutableStats();
            if (st.getEnergyProjectileSpeedMult() != null) {
                speed *= st.getEnergyProjectileSpeedMult().getModifiedValue();
            }
            if (st.getProjectileSpeedMult() != null) {
                speed *= st.getProjectileSpeedMult().getModifiedValue();
            }
        }
        return Math.max(100f, speed);
    }

    private boolean isValidTarget(CombatEntityAPI candidate) {
        if (candidate == null || candidate.getOwner() == missile.getOwner() || candidate.getOwner() == 100) {
            return false;
        }
        if (engine != null && !engine.isEntityInPlay(candidate)) return false;
        if (candidate instanceof ShipAPI) {
            ShipAPI s = (ShipAPI) candidate;
            return s.isAlive() && !s.isHulk() && !s.isFighter() && !s.isDrone() && !s.isShuttlePod();
        }
        return false;
    }

    private void updateLead() {
        Vector2f tVel = target.getVelocity() != null ? target.getVelocity() : new Vector2f();
        lead = AIUtils.getBestInterceptPoint(
                missile.getLocation(),
                MAX_SPEED,
                target.getLocation(),
                tVel
        );
        if (lead == null) lead = target.getLocation();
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
