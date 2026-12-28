//By Tartiflette, simple and fast rocket AI that tracks a target cleanly without U-turning on stale lead points.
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
import com.fs.starfarer.api.util.IntervalUtil;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;
import org.magiclib.util.MagicTargeting;

public class ORA_prayerAI implements MissileAIPlugin, GuidedMissileAI {

    private static final float DAMPING = 0.05f;
    // Forward search cone: 150-degree full cone (75-degree half-angle), capped at 85 deg max off-bore (+ target angular radius)
    private static final int FALLBACK_FULL_CONE_DEG = 150;
    private static final float MAX_HALF_ANGLE_DEG = 85f;
    private static final float WOBBLE_DECAY_RANGE = 350f;
    private static final Vector2f ZERO = new Vector2f(0f, 0f);

    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private CombatEntityAPI target;
    private Vector2f lead;
    private final Vector2f spreadOffset = new Vector2f();
    private final float MAX_SPEED;
    private final float offset;
    private final IntervalUtil reLeadTimer = new IntervalUtil(0.12f, 0.18f);

    public ORA_prayerAI(MissileAPI missile, ShipAPI launchingShip) {
        this.missile = missile;
        missile.setCollisionClass(CollisionClass.MISSILE_NO_FF);
        this.MAX_SPEED = missile.getMaxSpeed();
        this.offset = MathUtils.getRandomNumberInRange(2.0f, 4.0f);
        this.engine = Global.getCombatEngine();

        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        int searchRange = Math.max(1700,
                (missile.getWeapon() != null ? (int) missile.getWeapon().getRange() : 1400) + 300);

        // Capture intended autofire target immediately in constructor before shipTarget changes
        ShipAPI picked = ORA_missileAIHelper.getAutofireTargetShip(source, missile.getWeapon());
        if (!isValidForwardTarget(picked)) picked = null;
        if (picked == null && source != null) {
            ShipAPI st = source.getShipTarget();
            if (isValidForwardTarget(st)
                    && MathUtils.getDistance(missile, st) <= searchRange + st.getCollisionRadius()) {
                picked = st;
            }
        }
        if (picked == null) {
            ShipAPI fallback = MagicTargeting.pickMissileTarget(
                    missile,
                    MagicTargeting.targetSeeking.NO_RANDOM,
                    searchRange,
                    FALLBACK_FULL_CONE_DEG,
                    0,
                    2,
                    4,
                    8,
                    16
            );
            if (isValidForwardTarget(fallback)) picked = fallback;
        }

        this.target = picked;
        if (this.target != null) {
            // Per-rocket spread within target collision radius so volleys saturate shields cleanly
            Vector2f rand = MathUtils.getRandomPointInCircle(new Vector2f(), target.getCollisionRadius() * 0.55f);
            spreadOffset.set(rand.x, rand.y);
            updateLead();
        } else {
            lead = MathUtils.getPoint(missile.getLocation(), 2000f,
                    missile.getFacing() + MathUtils.getRandomNumberInRange(-15f, 15f));
        }
    }

    @Override
    public void advance(float amount) {
        if (engine == null) engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) return;
        if (ORA_missileAIHelper.handleBlueFadeOrFizzle(engine, missile, false)) return;

        missile.giveCommand(ShipCommand.ACCELERATE);

        reLeadTimer.advance(amount);
        if (reLeadTimer.intervalElapsed()) {
            if (target != null) {
                if (ORA_missileAIHelper.isLiveTrackedTarget(engine, target)) {
                    updateLead();
                } else {
                    target = null;
                    lead = MathUtils.getPoint(missile.getLocation(), 1500f, missile.getFacing());
                }
            } else if (lead == null || MathUtils.getDistance(missile.getLocation(), lead) < 150f) {
                lead = MathUtils.getPoint(missile.getLocation(), 1500f, missile.getFacing());
            }
        }

        // Decay sine wobble linearly below WOBBLE_DECAY_RANGE from target edge for crisp terminal accuracy
        float wobbleScale = 1f;
        if (target != null && target.getLocation() != null) {
            float edgeDist = Math.max(0f,
                    MathUtils.getDistance(missile.getLocation(), target.getLocation()) - target.getCollisionRadius());
            if (edgeDist < WOBBLE_DECAY_RANGE) wobbleScale = edgeDist / WOBBLE_DECAY_RANGE;
        }

        float aimAngle = (float) FastTrig.sin(offset * missile.getElapsed()) * 7f * wobbleScale
                + MathUtils.getShortestRotation(
                        missile.getFacing(),
                        ORA_combatAIUtil.angleBetween(missile.getLocation(), lead)
                );
        ORA_missileAIHelper.steerWithDamping(missile, aimAngle, DAMPING);
    }

    private boolean isValidForwardTarget(ShipAPI candidate) {
        if (candidate == null || candidate.getOwner() == missile.getOwner() || candidate.getOwner() == 100
                || !candidate.isAlive() || candidate.isHulk() || candidate.isFighter()
                || candidate.isDrone() || candidate.isShuttlePod() || candidate.isPhased()
                || candidate.getLocation() == null) {
            return false;
        }
        if (engine != null && !engine.isEntityInPlay(candidate)) return false;
        float dist = Math.max(100f, MathUtils.getDistance(missile.getLocation(), candidate.getLocation()));
        float angRadius = (float) Math.toDegrees(Math.atan2(candidate.getCollisionRadius(), dist));
        float angOff = Math.abs(MathUtils.getShortestRotation(
                missile.getFacing(),
                ORA_combatAIUtil.angleBetween(missile.getLocation(), candidate.getLocation())
        ));
        return angOff <= MAX_HALF_ANGLE_DEG + angRadius;
    }

    private void updateLead() {
        Vector2f intercept = AIUtils.getBestInterceptPoint(
                missile.getLocation(),
                MAX_SPEED,
                target.getLocation(),
                target.getVelocity() != null ? target.getVelocity() : ZERO
        );
        intercept = (intercept == null) ? new Vector2f(target.getLocation()) : new Vector2f(intercept);
        if (target instanceof ShipAPI) {
            intercept.x += spreadOffset.x;
            intercept.y += spreadOffset.y;
        }
        lead = intercept;
    }

    @Override
    public CombatEntityAPI getTarget() {
        return target;
    }

    @Override
    public void setTarget(CombatEntityAPI target) {
        this.target = target;
        if (target != null && target.getLocation() != null) {
            this.lead = target.getLocation();
        }
    }
}
