package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.loading.WeaponGroupType;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;

/**
 * Lightweight, zero-allocation Priority Behavior Tree + Missile Fire Discipline
 * controller attached per ORA ship via engine.getCustomData().
 *
 * - Runs the Broadside Behavior Tree on hulls with ora_shield.
 * - Runs strict per-frame Missile & Strike Fire Discipline on ALL ORA combat hulls
 *   (attached via both ORA_design and ORA_shield, deduplicated per frame).
 *
 * Coaches Starsector 0.98.5a's native BasicShipAI directly without wrapping it
 * (BasicShipAI.advance enforces strict instance identity on ship.getAI()).
 */
public class ORA_broadsideShipAI {

    private static final String STATE_PREFIX = "ORA_broadside_bt_";
    public static final String FLANK_FLIP_KEY = "ORA_broadside_flank_flip_until";

    private static final float HYSTERESIS_SECONDS = 4.5f;
    private static final float FLAG_DURATION = 0.75f;
    private static final float FLIP_BOOST_DURATION = 2.5f;
    private static final float REEVAL_COOLDOWN = 2.5f;
    private static final float LAST_STAND_HULL = 0.35f;

    // Soft deadband broadside heading nudge parameters (aligned with ORA_shield 65..115 deg plateau)
    private static final float NUDGE_TARGET_OFFSET_DEG = 85f;
    private static final float NUDGE_DEADBAND_MIN_DEG = 68f;
    private static final float NUDGE_DEADBAND_MAX_DEG = 108f;
    private static final float NUDGE_ACTIVE_MIN_DEG = 20f;
    private static final float NUDGE_ACTIVE_MAX_DEG = 155f;
    private static final float NUDGE_BRAKE_TOLERANCE_DEG = 3.0f;

    // Multi-sided encirclement breakaway parameters
    private static final float BREAKAWAY_MIN_COMMIT_SECONDS = 2.5f;
    private static final float BREAKAWAY_BORDER_MARGIN = 1100f;
    private static final float BREAKAWAY_ALLY_SCAN = 2600f;

    private enum Status {
        SUCCESS,
        FAILURE
    }

    private enum MissileRole {
        NONE,
        INVOCATION,
        PRAYER,
        ROCKET_SUPPRESSION,
        LONG_RANGE_HARASS,
        SHIELD_BREAKER,
        ARMOR_BREAKER,
        FINISHER,
        GENERAL_MISSILE
    }

    private interface BTNode {
        Status tick(Blackboard bb);
    }

    private static final class Selector implements BTNode {
        private final BTNode[] children;

        Selector(BTNode... children) {
            this.children = children;
        }

        @Override
        public Status tick(Blackboard bb) {
            for (int i = 0; i < children.length; i++) {
                if (children[i].tick(bb) == Status.SUCCESS) {
                    return Status.SUCCESS;
                }
            }
            return Status.FAILURE;
        }
    }

    private static final class Blackboard {
        CombatEngineAPI engine;
        ShipAIPlugin ai;
        ShipwideAIFlags flags;
        ShipAPI primaryTarget;
        ShipAPI biggestThreat;

        boolean isBroadsider;
        boolean isCarrier;
        boolean shieldsOff;
        boolean inCrossfire;
        boolean overwhelmed;

        float now;
        float fluxLevel;
        float hardFluxLevel;
        float maxBroadsideRange;
        float targetDist;
        float angleToTarget;
        float targetRelBearing;
        float biggestThreatBearing;

        float leftPower;
        float rightPower;
        float leftArmor;
        float rightArmor;
        float leftThreat;
        float rightThreat;
        float bowThreat;
        float sternThreat;
        float totalThreat;
        int threatenedQuadrants;
        float escapeAngle;
        float leftScore;
        float rightScore;
        int desiredSide;
    }

    private final ShipAPI ship;
    private final IntervalUtil evalTimer = new IntervalUtil(0.20f, 0.30f);
    private final Blackboard bb = new Blackboard();
    private final BTNode root;

    private ShipAIPlugin configuredAI = null;
    private float lastAdvancedTime = -1f;
    private boolean blackboardInitialized = false;

    private int lockedSide = 0; // +1 = LEFT (port, +90), -1 = RIGHT (starboard, -90), 0 = unlocked
    private float lockRemaining = 0f;
    private float reevalCooldown = 0f;
    private float flipShieldUntil = 0f;
    private float breakawayUntil = 0f;
    private boolean breakawayActive = false;

    // Per-slot ammo/firing tracking & per-role salvo pacing
    private final Map<String, Integer> prevAmmoBySlot = new HashMap<>();
    private final Map<String, Float> prevCooldownBySlot = new HashMap<>();
    private final EnumMap<MissileRole, Float> roleNextFireTime = new EnumMap<>(MissileRole.class);
    private final int[] inFlightCounts = new int[MissileRole.values().length];
    private final int[] unblockedThisFrame = new int[MissileRole.values().length];

    private ORA_broadsideShipAI(ShipAPI ship) {
        this.ship = ship;
        this.root = new Selector(
                this::branchYieldIfRecovering,
                this::branchEncircledBreakaway,
                this::branchCrossfireAndSurvival,
                this::branchCarrierStandOff,
                this::branchSystemWindowCommit,
                this::branchDeliberateFlankFlip,
                this::branchSteadyBroadsideEngage
        );
    }

    public static void advanceForShip(ShipAPI ship, float amount) {
        if (ship == null || !ship.isAlive() || ship.isHulk()
                || ship.isFighter() || ship.isStation() || ship.isStationModule()) {
            return;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) {
            return;
        }
        ShipAIPlugin ai = ship.getShipAI();
        if (ai == null || (ship == engine.getPlayerShip() && !engine.isUIAutopilotOn())) {
            return;
        }

        String key = STATE_PREFIX + ship.getId();
        Object existing = engine.getCustomData().get(key);
        ORA_broadsideShipAI controller;
        if (existing instanceof ORA_broadsideShipAI) {
            controller = (ORA_broadsideShipAI) existing;
        } else {
            controller = new ORA_broadsideShipAI(ship);
            engine.getCustomData().put(key, controller);
        }
        controller.advance(engine, ai, amount);
    }

    private void advance(CombatEngineAPI engine, ShipAIPlugin ai, float amount) {
        // Deduplicate if both ORA_design and ORA_shield invoke advanceForShip on the same frame
        float now = engine.getTotalElapsedTime(false);
        if (now == lastAdvancedTime) {
            return;
        }
        lastAdvancedTime = now;

        ShipwideAIFlags flags = ai.getAIFlags();
        if (flags == null) {
            return;
        }

        boolean isBroadsider = ship.getVariant() != null && ship.getVariant().hasHullMod("ora_shield");
        if (isBroadsider) {
            ensureAIConfig(ai);
        }
        tickTimers(amount);

        evalTimer.advance(amount);
        if (!blackboardInitialized || evalTimer.intervalElapsed()) {
            blackboardInitialized = true;
            refreshBlackboard(engine, ai, flags, isBroadsider);
            if (isBroadsider) {
                root.tick(bb);
            }
        } else if (isBroadsider && lockedSide != 0 && !isRecovering()) {
            applyBroadsideFlags(flags, lockedSide, bb.primaryTarget, bb.targetDist, bb.maxBroadsideRange, bb.angleToTarget);
            if (now < flipShieldUntil && getFluxLevel() < 0.88f) {
                flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.35f);
            }
        }

        // Per-frame directional breakaway thrust when encircled, else soft broadside heading nudge
        if (isBroadsider) {
            if (breakawayActive) {
                applyBreakawayThrust(flags);
            } else {
                applySoftBroadsideHeadingNudge(flags);
            }
        }

        // Per-frame weapon fire discipline (forceNoFireOneFrame resets every frame in O0oO.advance)
        enforceMissileDiscipline(engine, flags, now);
    }

    private void ensureAIConfig(ShipAIPlugin ai) {
        if (configuredAI == ai) {
            return;
        }
        configuredAI = ai;
        ShipAIConfig config = ai.getConfig();
        if (config != null) {
            config.alwaysStrafeOffensively = true;
            config.turnToFaceWithUndamagedArmor = true;
        }
    }

    private void tickTimers(float amount) {
        if (lockRemaining > 0f) {
            lockRemaining = Math.max(0f, lockRemaining - amount);
        }
        if (reevalCooldown > 0f) {
            reevalCooldown = Math.max(0f, reevalCooldown - amount);
        }
    }

    private boolean isRecovering() {
        return ship.isRetreating()
                || (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting());
    }

    // =========================================================================
    // Broadside Behavior Tree Branches (ora_shield hulls only)
    // =========================================================================

    private Status branchYieldIfRecovering(Blackboard b) {
        if (isRecovering()) {
            lockedSide = 0;
            flipShieldUntil = 0f;
            breakawayActive = false;
            breakawayUntil = 0f;
            clearManeuverOverrides(b.flags);
            return Status.SUCCESS;
        }
        return Status.FAILURE;
    }

    /**
     * Branch 2: Multi-sided encirclement / overwhelmed breakaway.
     * Fires when enemies surround the broadsider from opposite flanks or 3+ quadrants
     * with overwhelming threat weight while under pressure. Computes the lowest-threat
     * open-space corridor (away from enemies & map borders, biased toward allies and bow
     * speed), triggers RUN_QUICKLY + NEEDS_HELP, keeps the fresher ORA_shield flank toward
     * the heaviest threat, and uses per-frame directional thrust to punch out cleanly.
     */
    private Status branchEncircledBreakaway(Blackboard b) {
        boolean stillCommitted = breakawayActive && b.now < breakawayUntil
                && b.totalThreat >= ownThreatCapacity(ship.getHullSize()) * 0.90f;

        if (!b.overwhelmed && !stillCommitted) {
            breakawayActive = false;
            return Status.FAILURE;
        }

        if (!breakawayActive) {
            breakawayActive = true;
            breakawayUntil = b.now + BREAKAWAY_MIN_COMMIT_SECONDS;
            if (reevalCooldown <= 0f && b.ai != null) {
                reevalCooldown = REEVAL_COOLDOWN;
                b.ai.cancelCurrentManeuver();
                b.ai.forceCircumstanceEvaluation();
            }
        } else if (b.overwhelmed) {
            // Refresh commit window while still actively surrounded
            breakawayUntil = Math.max(breakawayUntil, b.now + 1.0f);
        }

        // Present the fresher flank toward the heaviest threat so ORA_shield covers the breakout
        int defensiveSide = pickDefensiveSide(b);
        if (lockedSide != defensiveSide) {
            boolean wasLocked = lockedSide != 0;
            lockedSide = defensiveSide;
            lockRemaining = 2.0f;
            if (wasLocked) {
                triggerFlipBoost(b, false);
            }
        }

        ShipAPI shieldTarget = (b.biggestThreat != null) ? b.biggestThreat : b.primaryTarget;
        float shieldAngle = (shieldTarget != null)
                ? VectorUtils.getAngle(ship.getLocation(), shieldTarget.getLocation())
                : b.angleToTarget;
        applyBroadsideFlags(b.flags, lockedSide, shieldTarget, b.targetDist,
                Math.max(1000f, b.maxBroadsideRange), shieldAngle);

        float minStandOff = Math.max(1200f, b.maxBroadsideRange * 1.35f);
        b.flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION);
        b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, Float.valueOf(minStandOff));
        b.flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, FLAG_DURATION, Float.valueOf(minStandOff + 450f));
        b.flags.setFlag(AIFlags.RUN_QUICKLY, FLAG_DURATION);
        b.flags.setFlag(AIFlags.NEEDS_HELP, 1.50f);
        b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);

        if (b.fluxLevel < 0.90f) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.70f);
        }
        if (b.hardFluxLevel > 0.55f) {
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.70f);
        }
        return Status.SUCCESS;
    }

    private Status branchCrossfireAndSurvival(Blackboard b) {
        breakawayActive = false;
        float minArmor = Math.min(b.leftArmor, b.rightArmor);
        boolean heavyIncomingDps = (b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                || (b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && ship.getSinceLastDamageTaken() < 0.60f
                && minArmor < 0.55f))
                && b.fluxLevel > 0.55f;
        boolean crossfireDanger = b.inCrossfire && (b.fluxLevel > 0.55f || minArmor < 0.45f);
        boolean hardFluxDanger = b.fluxLevel > 0.80f && b.hardFluxLevel > 0.55f;

        if (!heavyIncomingDps && !crossfireDanger && !hardFluxDanger) {
            return Status.FAILURE;
        }

        int defensiveSide = pickDefensiveSide(b);
        if (lockedSide != defensiveSide) {
            boolean wasLocked = lockedSide != 0;
            lockedSide = defensiveSide;
            lockRemaining = 2.0f;
            if (wasLocked) {
                triggerFlipBoost(b, true);
            }
        }

        applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);
        applyClampedBackOff(b.flags, b.maxBroadsideRange, 0.90f, 1.35f, FLAG_DURATION);
        if (b.fluxLevel < 0.92f) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.60f);
        }
        if (b.hardFluxLevel > 0.70f) {
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.60f);
        }
        return Status.SUCCESS;
    }

    private Status branchCarrierStandOff(Blackboard b) {
        if (!b.isCarrier) {
            return Status.FAILURE;
        }

        b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);

        if (b.primaryTarget == null || b.maxBroadsideRange <= 0f || b.targetDist > b.maxBroadsideRange + 350f) {
            lockedSide = 0;
            clearManeuverOverrides(b.flags);
            return Status.SUCCESS;
        }

        updateLockWithFlipCheck(b, HYSTERESIS_SECONDS);
        applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);

        if (b.targetDist < b.maxBroadsideRange * 0.78f && (b.fluxLevel > 0.30f || b.targetDist < b.maxBroadsideRange * 0.60f)) {
            applyClampedBackOff(b.flags, b.maxBroadsideRange, 0.85f, 1.15f, FLAG_DURATION);
        }
        return Status.SUCCESS;
    }

    private Status branchSystemWindowCommit(Blackboard b) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || sys.getId() == null) {
            return Status.FAILURE;
        }
        String sysId = sys.getId();
        boolean isSolid = "ora_solid".equals(sysId);
        boolean isCompactFortress = "ora_fortressshield".equals(sysId);
        if (!isSolid && !isCompactFortress) {
            return Status.FAILURE;
        }
        if (b.primaryTarget == null || b.maxBroadsideRange <= 0f || b.targetDist > b.maxBroadsideRange + 650f) {
            return Status.FAILURE;
        }

        if (sys.isActive()) {
            if (lockedSide == 0) {
                lockedSide = b.desiredSide;
                lockRemaining = HYSTERESIS_SECONDS;
            }
            applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);
            b.flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.50f);
            b.flags.setFlag(AIFlags.DO_NOT_VENT, 0.50f);
            if (b.fluxLevel < 0.93f) {
                b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.50f);
            }
            return Status.SUCCESS;
        }

        if (isSolid && sys.isCoolingDown() && b.hardFluxLevel > 0.58f) {
            updateLockWithFlipCheck(b, 2.5f);
            applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);
            applyClampedBackOff(b.flags, b.maxBroadsideRange, 0.88f, 1.20f, 0.60f);
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.50f);
            return Status.SUCCESS;
        }

        return Status.FAILURE;
    }

    private Status branchDeliberateFlankFlip(Blackboard b) {
        if (b.primaryTarget == null || lockedSide == 0 || b.desiredSide == lockedSide) {
            return Status.FAILURE;
        }
        if (b.maxBroadsideRange <= 0f || b.targetDist > Math.max(2000f, b.maxBroadsideRange + 900f)) {
            return Status.FAILURE;
        }
        if (!shouldBreakLockForFlip(b) || !isFlipCrossfireSafe(b, b.desiredSide)) {
            return Status.FAILURE;
        }

        lockedSide = b.desiredSide;
        lockRemaining = HYSTERESIS_SECONDS;
        applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);
        triggerFlipBoost(b, true);
        return Status.SUCCESS;
    }

    private Status branchSteadyBroadsideEngage(Blackboard b) {
        if (b.primaryTarget == null || b.maxBroadsideRange <= 0f
                || b.targetDist > Math.max(2000f, b.maxBroadsideRange + 900f)
                || (b.leftPower <= 0.1f && b.rightPower <= 0.1f)) {
            lockedSide = 0;
            clearManeuverOverrides(b.flags);
            return Status.FAILURE;
        }

        if (lockedSide == 0 || lockRemaining <= 0f) {
            boolean flipped = lockedSide != 0 && lockedSide != b.desiredSide;
            if (!flipped || isFlipCrossfireSafe(b, b.desiredSide)) {
                lockedSide = b.desiredSide;
                lockRemaining = HYSTERESIS_SECONDS;
                if (flipped) {
                    triggerFlipBoost(b, false);
                }
            }
        }

        applyBroadsideFlags(b.flags, lockedSide, b.primaryTarget, b.targetDist, b.maxBroadsideRange, b.angleToTarget);

        if (ship.isCapital() && b.primaryTarget.isFrigate() && b.targetDist > b.maxBroadsideRange * 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
        return Status.SUCCESS;
    }

    // =========================================================================
    // Broadside Flank Selection & Maneuver Coaching Helpers
    // =========================================================================

    private void updateLockWithFlipCheck(Blackboard b, float defaultLockDuration) {
        if (lockedSide == 0 || lockRemaining <= 0f) {
            lockedSide = b.desiredSide;
            lockRemaining = defaultLockDuration;
        } else if (shouldBreakLockForFlip(b) && isFlipCrossfireSafe(b, b.desiredSide)) {
            lockedSide = b.desiredSide;
            lockRemaining = HYSTERESIS_SECONDS;
            triggerFlipBoost(b, true);
        }
    }

    private int pickDefensiveSide(Blackboard b) {
        boolean preferFreshTowardTarget = true;
        if (b.biggestThreat != null && b.primaryTarget != null && b.biggestThreat != b.primaryTarget) {
            float sep = Math.abs(MathUtils.getShortestRotation(b.biggestThreatBearing, b.targetRelBearing));
            if (sep > 90f) {
                preferFreshTowardTarget = false;
            }
        }
        if (Math.abs(b.leftArmor - b.rightArmor) < 0.15f) {
            return (b.targetRelBearing >= 0f) ? 1 : -1;
        }
        int fresherFlank = (b.leftArmor >= b.rightArmor) ? 1 : -1;
        return preferFreshTowardTarget ? fresherFlank : -fresherFlank;
    }

    private boolean shouldBreakLockForFlip(Blackboard b) {
        float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float otherArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        float activePower = (lockedSide > 0) ? b.leftPower : b.rightPower;
        float otherPower = (lockedSide > 0) ? b.rightPower : b.leftPower;

        boolean armorCollapse = activeArmor < 0.35f && (otherArmor - activeArmor) >= 0.25f
                && (b.shieldsOff || b.fluxLevel > 0.40f);
        boolean weaponLoss = otherPower > 1f && activePower < otherPower * 0.60f;
        boolean targetCrossed = (lockedSide > 0 && b.targetRelBearing < -55f)
                || (lockedSide < 0 && b.targetRelBearing > 55f);

        return armorCollapse || weaponLoss || (targetCrossed && Math.abs(b.leftScore - b.rightScore) > 0.15f);
    }

    private boolean isFlipCrossfireSafe(Blackboard b, int newSide) {
        if (!b.inCrossfire) {
            return true;
        }
        float backArmorAfterFlip = (newSide > 0) ? b.rightArmor : b.leftArmor;
        float crossfireThreat = (b.targetRelBearing >= 0f) ? b.rightThreat : b.leftThreat;
        float primarySideThreat = (b.targetRelBearing >= 0f) ? b.leftThreat : b.rightThreat;

        return !(backArmorAfterFlip < 0.35f && crossfireThreat > primarySideThreat * 0.85f);
    }

    private void triggerFlipBoost(Blackboard b, boolean urgent) {
        b.flags.setFlag(AIFlags.TURN_QUICKLY, FLIP_BOOST_DURATION);
        if (b.fluxLevel < 0.88f) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 1.20f);
            flipShieldUntil = b.now + 1.50f;
        }
        ship.setCustomData(FLANK_FLIP_KEY, b.now + FLIP_BOOST_DURATION);
        if (urgent && reevalCooldown <= 0f && b.ai != null) {
            reevalCooldown = REEVAL_COOLDOWN;
            b.ai.cancelCurrentManeuver();
            b.ai.forceCircumstanceEvaluation();
        }
    }

    private static void clearManeuverOverrides(ShipwideAIFlags flags) {
        flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
    }

    private static void applyClampedBackOff(ShipwideAIFlags flags, float maxBroadsideRange,
            float minMult, float maxMult, float duration) {
        flags.setFlag(AIFlags.BACK_OFF, duration);
        if (maxBroadsideRange > 100f) {
            flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, duration, Float.valueOf(maxBroadsideRange * minMult));
            flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, duration, Float.valueOf(maxBroadsideRange * maxMult));
        }
    }

    private static void applyBroadsideFlags(ShipwideAIFlags flags, int side,
            ShipAPI target, float targetDist, float maxBroadsideRange, float angleToTarget) {
        if (side > 0) {
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_LEFT_BROADSIDE, FLAG_DURATION);
        } else if (side < 0) {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_RIGHT_BROADSIDE, FLAG_DURATION);
        }

        if (side != 0 && target != null && maxBroadsideRange > 0f
                && targetDist <= Math.max(1800f, maxBroadsideRange + 650f)) {
            float broadsideFacing = Misc.normalizeAngle(angleToTarget - (side * 90f));
            flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS,
                    FLAG_DURATION, Float.valueOf(broadsideFacing));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    /**
     * Soft, physics-damped deadband heading nudge for ora_shield broadsiders.
     *
     * Stays 100% hands-off whenever the ship already sits inside the 68..108 deg sweet spot
     * (inside ORA_shield's 65..115 deg full-expansion plateau), and yields immediately to
     * recovery, border/mine avoidance, back-off maneuvers, and nearby ally collision avoidance.
     *
     * Runs inside HullModEffect.advanceInCombat (after Ship.advance clears current-frame
     * commands), so blockCommandForOneFrame(opposite) + giveCommand(turn) takes effect cleanly
     * on the next frame without colliding with BasicShipAI's own turn commands.
     */
    private void applySoftBroadsideHeadingNudge(ShipwideAIFlags flags) {
        if (lockedSide == 0 || isRecovering()) {
            return;
        }
        ShipAPI target = bb.primaryTarget;
        if (target == null || !target.isAlive() || target.isHulk() || bb.maxBroadsideRange <= 0f) {
            return;
        }
        if (flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                || flags.hasFlag(AIFlags.BACK_OFF)
                || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY)) {
            return;
        }

        float liveDist = MathUtils.getDistance(ship, target);
        if (liveDist > bb.maxBroadsideRange + 150f) {
            return;
        }
        if (hasNearbyAllyCollisionRisk(ship)) {
            return;
        }

        float liveAngleToTarget = VectorUtils.getAngle(ship.getLocation(), target.getLocation());
        float liveRelBearing = MathUtils.getShortestRotation(ship.getFacing(), liveAngleToTarget);
        float signedBearing = liveRelBearing * lockedSide;

        // Hands-off inside comfortable broadside band, or when target is way off-axis (gross maneuver)
        if (signedBearing >= NUDGE_DEADBAND_MIN_DEG && signedBearing <= NUDGE_DEADBAND_MAX_DEG) {
            return;
        }
        if (signedBearing < NUDGE_ACTIVE_MIN_DEG || signedBearing > NUDGE_ACTIVE_MAX_DEG) {
            return;
        }

        float desiredFacing = Misc.normalizeAngle(liveAngleToTarget - (lockedSide * NUDGE_TARGET_OFFSET_DEG));
        float yawError = MathUtils.getShortestRotation(ship.getFacing(), desiredFacing);
        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());

        // Signed rotational stopping angle if braking from current angular velocity
        float stoppingAngle = (angVel * Math.abs(angVel)) / (2f * turnAccel);
        float predictedError = yawError - stoppingAngle;

        if (predictedError > NUDGE_BRAKE_TOLERANCE_DEG) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
        } else if (predictedError < -NUDGE_BRAKE_TOLERANCE_DEG) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
        }
    }

    private static boolean hasNearbyAllyCollisionRisk(ShipAPI ship) {
        float checkRadius = ship.getCollisionRadius() * 2.2f + 120f;
        List<ShipAPI> allies = AIUtils.getNearbyAllies(ship, checkRadius);
        if (allies == null || allies.isEmpty()) {
            return false;
        }
        float ownRadius = ship.getCollisionRadius();
        for (int i = 0; i < allies.size(); i++) {
            ShipAPI ally = allies.get(i);
            if (ally == null || ally == ship || !ally.isAlive() || ally.isFighter()) {
                continue;
            }
            float centerDist = MathUtils.getDistance(ship.getLocation(), ally.getLocation());
            if (centerDist < ownRadius + ally.getCollisionRadius() + 90f) {
                return true;
            }
        }
        return false;
    }

    /**
     * Per-frame directional breakaway thrust while encircled.
     * Translates the computed open-corridor escapeAngle into ship-local forward/back and
     * lateral strafe commands so the broadsider punches cleanly out of a pincer at full
     * thrust while keeping its wide ORA_shield flank angled toward the heaviest threat.
     */
    private void applyBreakawayThrust(ShipwideAIFlags flags) {
        if (isRecovering() || flags.hasFlag(AIFlags.AVOIDING_BORDER)) {
            return;
        }
        if (hasBlockingShipAlongAngle(ship, bb.escapeAngle)) {
            return;
        }

        float relEscapeDeg = MathUtils.getShortestRotation(ship.getFacing(), bb.escapeAngle);
        double rad = Math.toRadians(relEscapeDeg);
        float forwardComp = (float) Math.cos(rad);
        float leftComp = (float) Math.sin(rad);

        if (forwardComp > 0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS);
            ship.blockCommandForOneFrame(ShipCommand.DECELERATE);
            ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
        } else if (forwardComp < -0.45f) {
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE);
            ship.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0);
        }

        if (leftComp > 0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT);
            ship.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
        } else if (leftComp < -0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT);
            ship.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
        }
    }

    private static boolean hasBlockingShipAlongAngle(ShipAPI ship, float worldAngleDeg) {
        float checkRadius = ship.getCollisionRadius() * 2.5f + 160f;
        List<ShipAPI> allies = AIUtils.getNearbyAllies(ship, checkRadius);
        if (allies == null || allies.isEmpty()) {
            return false;
        }
        float ownRadius = ship.getCollisionRadius();
        for (int i = 0; i < allies.size(); i++) {
            ShipAPI ally = allies.get(i);
            if (ally == null || ally == ship || !ally.isAlive() || ally.isFighter()) {
                continue;
            }
            float dist = MathUtils.getDistance(ship.getLocation(), ally.getLocation());
            if (dist < ownRadius + ally.getCollisionRadius() + 110f) {
                float angleToAlly = VectorUtils.getAngle(ship.getLocation(), ally.getLocation());
                if (Math.abs(MathUtils.getShortestRotation(worldAngleDeg, angleToAlly)) < 48f) {
                    return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // Blackboard Refresh & Flank Scoring
    // =========================================================================

    private void refreshBlackboard(CombatEngineAPI engine, ShipAIPlugin ai, ShipwideAIFlags flags, boolean isBroadsider) {
        bb.engine = engine;
        bb.ai = ai;
        bb.flags = flags;
        bb.isBroadsider = isBroadsider;
        bb.now = engine.getTotalElapsedTime(false);
        bb.isCarrier = ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER);
        bb.shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        bb.fluxLevel = getFluxLevel();
        bb.hardFluxLevel = getHardFluxLevel();
        bb.maxBroadsideRange = getMaxGunRange(ship, isBroadsider);

        ShipAPI target = ship.getShipTarget();
        if (target == null || !target.isAlive() || target.isHulk() || target.isBeingIgnored(false)) {
            target = findNearestNonIgnoredEnemy(ship);
        }
        bb.primaryTarget = (target != null && target.isAlive() && !target.isHulk()) ? target : null;

        if (bb.primaryTarget != null) {
            bb.targetDist = MathUtils.getDistance(ship, bb.primaryTarget);
            bb.angleToTarget = VectorUtils.getAngle(ship.getLocation(), bb.primaryTarget.getLocation());
            bb.targetRelBearing = MathUtils.getShortestRotation(ship.getFacing(), bb.angleToTarget);
        } else {
            bb.targetDist = Float.MAX_VALUE;
            bb.angleToTarget = ship.getFacing();
            bb.targetRelBearing = 0f;
        }

        if (isBroadsider) {
            scanCrossfireThreats(flags);
            scoreFlanks();
        }
    }

    private void scanCrossfireThreats(ShipwideAIFlags flags) {
        float scanRadius = Math.max(1800f, bb.maxBroadsideRange + 650f);
        bb.leftThreat = 0f;
        bb.rightThreat = 0f;
        bb.bowThreat = 0f;
        bb.sternThreat = 0f;
        bb.totalThreat = 0f;
        bb.threatenedQuadrants = 0;
        bb.biggestThreat = null;
        float maxThreatWeight = 0f;

        Object customBiggest = flags.getCustom(AIFlags.BIGGEST_THREAT);
        if (customBiggest instanceof ShipAPI) {
            ShipAPI bt = (ShipAPI) customBiggest;
            if (bt.isAlive() && !bt.isHulk() && bt.getOwner() != ship.getOwner()) {
                bb.biggestThreat = bt;
            }
        }

        List<ShipAPI> enemies = AIUtils.getNearbyEnemies(ship, scanRadius);
        if (enemies != null) {
            for (ShipAPI e : enemies) {
                if (e == null || !e.isAlive() || e.isHulk()) continue;
                float d = MathUtils.getDistance(ship, e);
                float w = hullThreatWeight(e.getHullSize()) / (0.35f + d / 1000f);
                bb.totalThreat += w;

                float rel = MathUtils.getShortestRotation(ship.getFacing(),
                        VectorUtils.getAngle(ship.getLocation(), e.getLocation()));
                if (rel >= 15f && rel <= 165f) {
                    bb.leftThreat += w;
                } else if (rel <= -15f && rel >= -165f) {
                    bb.rightThreat += w;
                }

                // 4-quadrant encirclement accounting (bow, port, stern, starboard)
                float absRel = Math.abs(rel);
                if (absRel <= 45f) {
                    bb.bowThreat += w;
                } else if (absRel >= 135f) {
                    bb.sternThreat += w;
                }

                if (!e.isFighter() && w > maxThreatWeight) {
                    maxThreatWeight = w;
                    if (bb.biggestThreat == null) {
                        bb.biggestThreat = e;
                    }
                }
            }
        }

        if (bb.biggestThreat != null) {
            bb.biggestThreatBearing = MathUtils.getShortestRotation(
                    ship.getFacing(), VectorUtils.getAngle(ship.getLocation(), bb.biggestThreat.getLocation()));
        } else {
            bb.biggestThreatBearing = bb.targetRelBearing;
        }

        if (bb.bowThreat >= 1.25f) bb.threatenedQuadrants++;
        if (bb.sternThreat >= 1.25f) bb.threatenedQuadrants++;
        if (bb.leftThreat >= 1.5f) bb.threatenedQuadrants++;
        if (bb.rightThreat >= 1.5f) bb.threatenedQuadrants++;

        // Treat a close map edge (<=900su) as a pinning wall so enemies trapping a broadsider
        // against the map border also trigger breakaway along the open border-parallel corridor
        int pinnedByBorder = 0;
        if (bb.engine != null && bb.engine.getMapWidth() > 2000f && bb.engine.getMapHeight() > 2000f) {
            float halfW = bb.engine.getMapWidth() * 0.5f;
            float halfH = bb.engine.getMapHeight() * 0.5f;
            if (Math.abs(ship.getLocation().x) > halfW - 900f) pinnedByBorder++;
            if (Math.abs(ship.getLocation().y) > halfH - 900f) pinnedByBorder++;
        }

        bb.inCrossfire = bb.leftThreat >= 1.5f && bb.rightThreat >= 1.5f;

        float[] armor = computeFlankArmorFractions(ship);
        bb.leftArmor = armor[0];
        bb.rightArmor = armor[1];
        float minArmor = Math.min(bb.leftArmor, bb.rightArmor);

        boolean multiSided = (bb.threatenedQuadrants + pinnedByBorder) >= 3
                || bb.inCrossfire
                || (bb.bowThreat >= 1.5f && bb.sternThreat >= 1.5f);
        boolean underPressure = bb.fluxLevel > 0.45f || minArmor < 0.50f || ship.getHullLevel() < 0.70f;
        boolean heavilyOutnumbered = bb.totalThreat >= ownThreatCapacity(ship.getHullSize()) * 1.40f;

        bb.overwhelmed = multiSided && underPressure && heavilyOutnumbered;
        if (bb.overwhelmed || breakawayActive) {
            bb.escapeAngle = computeOpenEscapeAngle(enemies);
        }
    }

    /**
     * Evaluates 8 compass directions around the ship to find the cleanest open-space
     * breakout corridor: strongly avoids enemy-occupied directions & map borders while
     * favoring friendly support lines and bow-aligned full-speed thrust.
     */
    private float computeOpenEscapeAngle(List<ShipAPI> nearbyEnemies) {
        List<ShipAPI> allies = AIUtils.getNearbyAllies(ship, BREAKAWAY_ALLY_SCAN);
        float mapHalfW = (bb.engine != null && bb.engine.getMapWidth() > 0f) ? bb.engine.getMapWidth() * 0.5f : 0f;
        float mapHalfH = (bb.engine != null && bb.engine.getMapHeight() > 0f) ? bb.engine.getMapHeight() * 0.5f : 0f;
        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;

        float bestAngle = Misc.normalizeAngle(ship.getFacing());
        float bestScore = -Float.MAX_VALUE;

        for (int i = 0; i < 8; i++) {
            float candDeg = i * 45f;
            double rad = Math.toRadians(candDeg);
            float dx = (float) Math.cos(rad);
            float dy = (float) Math.sin(rad);

            float score = 0f;

            // Penalize directions pointing into nearby enemies (heavier penalty for close blockers)
            if (nearbyEnemies != null) {
                for (int j = 0; j < nearbyEnemies.size(); j++) {
                    ShipAPI e = nearbyEnemies.get(j);
                    if (e == null || !e.isAlive() || e.isHulk()) continue;
                    float ex = e.getLocation().x - sx;
                    float ey = e.getLocation().y - sy;
                    float dist = Math.max(100f, (float) Math.hypot(ex, ey));
                    float dot = (ex * dx + ey * dy) / dist;
                    float w = hullThreatWeight(e.getHullSize()) / (0.25f + dist / 900f);
                    if (dot > 0f) {
                        score -= w * (dot * dot * 2.5f + dot * 1.2f);
                    } else {
                        // Modest reward for moving directly away from threats
                        score += w * (-dot) * 0.55f;
                    }
                }
            }

            // Reward directions leading back toward allied combat ships (rejoin the line)
            if (allies != null) {
                for (int j = 0; j < allies.size(); j++) {
                    ShipAPI a = allies.get(j);
                    if (a == null || a == ship || !a.isAlive() || a.isHulk() || a.isFighter()) continue;
                    float ax = a.getLocation().x - sx;
                    float ay = a.getLocation().y - sy;
                    float dist = Math.max(150f, (float) Math.hypot(ax, ay));
                    float dot = (ax * dx + ay * dy) / dist;
                    if (dot > 0f) {
                        float aw = hullThreatWeight(a.getHullSize()) / (0.6f + dist / 1400f);
                        score += aw * dot * 0.65f;
                    }
                }
            }

            // Strongly penalize escaping straight into a map edge
            if (mapHalfW > BREAKAWAY_BORDER_MARGIN && mapHalfH > BREAKAWAY_BORDER_MARGIN) {
                float projX = sx + dx * BREAKAWAY_BORDER_MARGIN;
                float projY = sy + dy * BREAKAWAY_BORDER_MARGIN;
                if (Math.abs(projX) > mapHalfW - 250f) {
                    score -= 12.0f;
                }
                if (Math.abs(projY) > mapHalfH - 250f) {
                    score -= 12.0f;
                }
            }

            // Slight preference for bow-aligned breakout (main engines are much faster than reverse)
            float bowAlign = (float) Math.cos(Math.toRadians(MathUtils.getShortestRotation(ship.getFacing(), candDeg)));
            score += bowAlign * 0.45f;

            if (score > bestScore) {
                bestScore = score;
                bestAngle = candDeg;
            }
        }
        return Misc.normalizeAngle(bestAngle);
    }

    private static float ownThreatCapacity(HullSize size) {
        if (size == null) return 2.5f;
        switch (size) {
            case FRIGATE: return 1.8f;
            case DESTROYER: return 3.0f;
            case CRUISER: return 4.8f;
            case CAPITAL_SHIP: return 7.2f;
            default: return 2.5f;
        }
    }

    private void scoreFlanks() {
        boolean targetShielded = bb.primaryTarget != null
                && isTargetShieldOn(bb.primaryTarget)
                && !isTargetOverloadedOrVenting(bb.primaryTarget)
                && getTargetFluxLevel(bb.primaryTarget) < 0.72f;
        boolean targetVulnerable = bb.primaryTarget != null
                && (!targetShielded || getTargetFluxLevel(bb.primaryTarget) >= 0.75f);

        bb.leftPower = computeFlankWeaponPower(ship, true, targetShielded, targetVulnerable);
        bb.rightPower = computeFlankWeaponPower(ship, false, targetShielded, targetVulnerable);

        float armorWeight = (bb.shieldsOff || bb.fluxLevel > 0.45f) ? 1.35f : 0.65f;
        float totalPower = Math.max(1f, bb.leftPower + bb.rightPower);
        bb.leftScore = (bb.leftPower / totalPower) * 2.0f + bb.leftArmor * armorWeight;
        bb.rightScore = (bb.rightPower / totalPower) * 2.0f + bb.rightArmor * armorWeight;

        if (bb.targetRelBearing > 12f) {
            bb.leftScore += 0.25f;
        } else if (bb.targetRelBearing < -12f) {
            bb.rightScore += 0.25f;
        }

        bb.desiredSide = (bb.leftScore >= bb.rightScore) ? 1 : -1;
    }

    private float getFluxLevel() {
        return ship.getFluxTracker() != null ? ship.getFluxTracker().getFluxLevel() : 0f;
    }

    private float getHardFluxLevel() {
        if (ship.getFluxTracker() == null || ship.getFluxTracker().getMaxFlux() <= 0f) {
            return 0f;
        }
        return ship.getFluxTracker().getHardFlux() / ship.getFluxTracker().getMaxFlux();
    }

    private static ShipAPI findNearestNonIgnoredEnemy(ShipAPI ship) {
        List<ShipAPI> enemies = AIUtils.getEnemiesOnMap(ship);
        ShipAPI best = null;
        float bestDistSq = Float.MAX_VALUE;
        if (enemies != null) {
            for (ShipAPI e : enemies) {
                if (e == null || !e.isAlive() || e.isHulk() || e.isFighter() || e.isBeingIgnored(false)) {
                    continue;
                }
                float dSq = MathUtils.getDistanceSquared(ship.getLocation(), e.getLocation());
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    best = e;
                }
            }
        }
        return best != null ? best : AIUtils.getNearestEnemy(ship);
    }

    private static float hullThreatWeight(HullSize size) {
        if (size == null) return 1f;
        switch (size) {
            case FIGHTER: return 0.2f;
            case FRIGATE: return 1.0f;
            case DESTROYER: return 2.0f;
            case CRUISER: return 3.5f;
            case CAPITAL_SHIP: return 6.0f;
            default: return 1.0f;
        }
    }

    private static float getMaxGunRange(ShipAPI ship, boolean broadsideOnly) {
        float maxRange = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return 0f;
        for (WeaponAPI w : weapons) {
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null) continue;
            if (isPurePD(w) || w.getType() == WeaponType.MISSILE) continue;
            if (broadsideOnly) {
                float angle = normalizeAngle(w.getSlot().getAngle());
                if (Math.abs(angle) < 15f || Math.abs(angle) > 165f) continue;
            }
            if (w.getRange() > maxRange) {
                maxRange = w.getRange();
            }
        }
        return maxRange;
    }

    private static float computeFlankWeaponPower(ShipAPI ship, boolean leftSide,
            boolean targetShielded, boolean targetVulnerable) {
        float power = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return 0f;
        for (WeaponAPI w : weapons) {
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) {
                continue;
            }
            if (isPurePD(w)) continue;
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getSpec().getAmmoPerSecond() <= 0f) {
                continue;
            }
            if (w.getType() == WeaponType.MISSILE
                    && (w.hasAIHint(AIHints.DO_NOT_AIM) || w.hasAIHint(AIHints.GUIDED_POOR))) {
                continue;
            }

            float angle = normalizeAngle(w.getSlot().getAngle());
            boolean isLeftSlot = angle >= 15f && angle <= 165f;
            boolean isRightSlot = angle <= -15f && angle >= -165f;
            if ((leftSide && !isLeftSlot) || (!leftSide && !isRightSlot)) {
                continue;
            }

            float op = Math.max(1f, w.getSpec().getOrdnancePointCost(null));
            DamageType dt = w.getDamageType();
            if (targetShielded && dt == DamageType.KINETIC) {
                op *= 1.30f;
            } else if (targetVulnerable && (dt == DamageType.HIGH_EXPLOSIVE || dt == DamageType.FRAGMENTATION)) {
                op *= 1.35f;
            }
            power += op;
        }
        return power;
    }

    private static boolean isPurePD(WeaponAPI w) {
        return (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY)) && !w.hasAIHint(AIHints.PD_ALSO);
    }

    private static float[] computeFlankArmorFractions(ShipAPI ship) {
        ArmorGridAPI grid = ship.getArmorGrid();
        if (grid == null || grid.getGrid() == null || grid.getMaxArmorInCell() <= 0f) {
            return new float[]{1f, 1f};
        }
        float[][] cells = grid.getGrid();
        int width = cells.length;
        if (width < 2) {
            return new float[]{1f, 1f};
        }
        int midX = width / 2;
        float maxCell = grid.getMaxArmorInCell();
        float leftSum = 0f, rightSum = 0f;
        int leftCount = 0, rightCount = 0;

        for (int x = 0; x < width; x++) {
            float[] col = cells[x];
            if (col == null) continue;
            boolean isLeft = x < midX;
            boolean isRight = x > midX || (width % 2 == 0 && x >= midX);
            if (!isLeft && !isRight) continue;
            for (int y = 0; y < col.length; y++) {
                float frac = Math.max(0f, Math.min(1f, col[y] / maxCell));
                if (isLeft) {
                    leftSum += frac;
                    leftCount++;
                } else {
                    rightSum += frac;
                    rightCount++;
                }
            }
        }
        return new float[]{
                leftCount > 0 ? (leftSum / leftCount) : 1f,
                rightCount > 0 ? (rightSum / rightCount) : 1f
        };
    }

    private static float normalizeAngle(float angle) {
        while (angle > 180f) angle -= 360f;
        while (angle <= -180f) angle += 360f;
        return angle;
    }

    // =========================================================================
    // Per-Frame Missile & Strike Fire Discipline (ALL ORA combat hulls)
    // =========================================================================

    /**
     * Stops opening-range alpha-strike missile dumps and simultaneous multi-pod overkill:
     *   1. Counts live missiles this ship already has in flight by role.
     *   2. Enforces per-role firing-arc check, target defense-layer check, and flux threshold.
     *   3. Unblocks AT MOST 1 launcher per role per frame (2 only when pummeling a vulnerable
     *      healthy capital), blocking every other ready launcher with setForceNoFireOneFrame(true)
     *      so 4-8 pod ships cannot fire all racks simultaneously.
     *   4. Applies flight-time-matched salvo stagger whenever a launcher fires so the ship waits
     *      for impact/pressure before committing follow-up salvos.
     *   5. Releases all holds below 35% own hull (last stand).
     */
    private void enforceMissileDiscipline(CombatEngineAPI engine, ShipwideAIFlags flags, float now) {
        if (isRecovering()) {
            return;
        }
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null || weapons.isEmpty()) {
            return;
        }

        boolean lastStand = ship.getHullLevel() < LAST_STAND_HULL;
        updateDelayStrikeFlag(flags, lastStand);

        // Reset zero-allocation per-frame counters and count live in-flight missiles from this ship
        for (int i = 0; i < inFlightCounts.length; i++) {
            inFlightCounts[i] = 0;
            unblockedThisFrame[i] = 0;
        }
        countOwnInFlightMissiles(engine);

        for (WeaponAPI w : weapons) {
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSpec() == null || w.getSlot() == null) {
                continue;
            }
            String wid = w.getId();
            MissileRole role = classifyWeaponRole(w, wid);
            if (role == MissileRole.NONE) {
                continue;
            }

            ShipAPI target = getWeaponTarget(w);

            // Detect actual firing events (ammo drop OR cooldown jump for non-ammo weapons like ora_invocation)
            if (didWeaponJustFire(w, role)) {
                float stagger = getSalvoStaggerSeconds(role, target);
                Float existingUntil = roleNextFireTime.get(role);
                float nextUntil = now + stagger;
                if (existingUntil == null || nextUntil > existingUntil) {
                    roleNextFireTime.put(role, nextUntil);
                }
            }

            if (lastStand) {
                continue;
            }
            if (w.usesAmmo() && w.getAmmo() <= 0) {
                continue;
            }
            // Don't interrupt an already-firing burst mid-shot
            if (w.isInBurst()) {
                continue;
            }

            // Hard per-role salvo stagger & per-frame concurrency budget
            int roleIdx = role.ordinal();
            Float nextAllowed = roleNextFireTime.get(role);
            if (nextAllowed != null && now < nextAllowed) {
                w.setForceNoFireOneFrame(true);
                continue;
            }

            int maxConcurrent = getMaxLaunchersPerFrame(role, target);
            if (unblockedThisFrame[roleIdx] >= maxConcurrent) {
                w.setForceNoFireOneFrame(true);
                continue;
            }

            if (!canRoleFireNow(w, wid, role, target, inFlightCounts[roleIdx])) {
                w.setForceNoFireOneFrame(true);
            } else if (isLauncherReadyToShoot(w)) {
                unblockedThisFrame[roleIdx]++;
            }
        }
    }

    private void countOwnInFlightMissiles(CombatEngineAPI engine) {
        List<MissileAPI> missiles = engine.getMissiles();
        if (missiles == null || missiles.isEmpty()) {
            return;
        }
        for (int i = 0; i < missiles.size(); i++) {
            MissileAPI m = missiles.get(i);
            if (m == null || m.getSource() != ship || m.isFizzling() || m.isFading() || m.isExpired()) {
                continue;
            }
            WeaponAPI srcWep = m.getWeapon();
            MissileRole r;
            if (srcWep != null) {
                r = classifyWeaponRole(srcWep, srcWep.getId());
            } else {
                // Split submunitions without a weapon back-reference: infer from damage type
                DamageType dt = m.getDamageType();
                if (dt == DamageType.KINETIC) {
                    r = MissileRole.SHIELD_BREAKER;
                } else if (dt == DamageType.HIGH_EXPLOSIVE) {
                    r = MissileRole.FINISHER;
                } else if (dt == DamageType.ENERGY) {
                    r = MissileRole.GENERAL_MISSILE;
                } else {
                    r = MissileRole.NONE;
                }
            }
            if (r != MissileRole.NONE) {
                inFlightCounts[r.ordinal()]++;
            }
        }
    }

    private boolean didWeaponJustFire(WeaponAPI w, MissileRole role) {
        String slotId = w.getSlot().getId();
        boolean fired = false;

        if (w.usesAmmo()) {
            int currAmmo = w.getAmmo();
            Integer prev = prevAmmoBySlot.get(slotId);
            if (prev != null && currAmmo < prev) {
                fired = true;
            }
            prevAmmoBySlot.put(slotId, currAmmo);
        } else {
            float currCd = w.getCooldownRemaining();
            Float prevCd = prevCooldownBySlot.get(slotId);
            if (prevCd != null && currCd > prevCd + 0.25f) {
                fired = true;
            }
            prevCooldownBySlot.put(slotId, currCd);
        }
        return fired;
    }

    private void updateDelayStrikeFlag(ShipwideAIFlags flags, boolean lastStand) {
        if (lastStand || bb.primaryTarget == null) {
            return;
        }
        float refRange = bb.maxBroadsideRange > 0f ? bb.maxBroadsideRange : 800f;
        boolean outsideDuel = bb.targetDist > refRange * 1.05f;
        boolean targetUnpressured = !isTargetOverloadedOrVenting(bb.primaryTarget)
                && isTargetShieldOn(bb.primaryTarget)
                && getTargetFluxLevel(bb.primaryTarget) < 0.55f;

        if (outsideDuel || targetUnpressured) {
            flags.setFlag(AIFlags.DELAY_STRIKE_FIRE, 0.35f);
        } else if (!isTargetShieldOn(bb.primaryTarget)
                || isTargetOverloadedOrVenting(bb.primaryTarget)
                || getTargetFluxLevel(bb.primaryTarget) >= 0.72f
                || bb.primaryTarget.getHullLevel() < 0.45f) {
            flags.unsetFlag(AIFlags.DELAY_STRIKE_FIRE);
        }
    }

    /**
     * Spec-driven classification covering ALL vanilla & modded anti-ship missiles
     * (finite, slow-regenerating, or infinite-ammo like heatseeker/salamander) plus
     * ORA's special missile-like energy launchers (ora_invocation, ora_calling).
     * Pure PD, ANTI_FTR, and SYSTEM launchers always return NONE so they fire freely.
     */
    private static MissileRole classifyWeaponRole(WeaponAPI w, String wid) {
        if ("ora_invocation".equals(wid)) {
            return MissileRole.INVOCATION;
        }
        if ("ora_prayer".equals(wid) || "ora_calling".equals(wid)) {
            return MissileRole.PRAYER;
        }
        if (w.getType() != WeaponType.MISSILE) {
            return MissileRole.NONE;
        }
        if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) {
            return MissileRole.NONE;
        }
        if (w.hasAIHint(AIHints.HEATSEEKER)
                || wid.startsWith("pilum")
                || wid.contains("salamander")
                || (w.getRange() >= 2200f && w.getAmmoPerSecond() > 0f)) {
            return MissileRole.LONG_RANGE_HARASS;
        }
        if (w.hasAIHint(AIHints.CONSERVE_FOR_ANTI_ARMOR) || wid.contains("breach")) {
            return MissileRole.ARMOR_BREAKER;
        }
        if (w.getDamageType() == DamageType.KINETIC || wid.contains("sabot") || wid.contains("squall") || wid.contains("gazer")) {
            return MissileRole.SHIELD_BREAKER;
        }
        if ("annihilator".equals(wid) || "annihilatorpod".equals(wid)
                || (w.getMaxAmmo() >= 40 && w.getDamageType() == DamageType.HIGH_EXPLOSIVE
                && !w.hasAIHint(AIHints.STRIKE) && !w.hasAIHint(AIHints.CONSERVE_ALL))) {
            return MissileRole.ROCKET_SUPPRESSION;
        }
        if (w.hasAIHint(AIHints.STRIKE) || w.hasAIHint(AIHints.CONSERVE_ALL)
                || w.getDamageType() == DamageType.HIGH_EXPLOSIVE) {
            return MissileRole.FINISHER;
        }
        // Catch-all for all other anti-ship missiles (gorgon, hydra, amsrm, modded DEM/energy/frag/regen missiles)
        return MissileRole.GENERAL_MISSILE;
    }

    private static float getSalvoStaggerSeconds(MissileRole role, ShipAPI target) {
        boolean isCap = target != null && target.isCapital();
        boolean isCruiser = target != null && target.isCruiser();
        switch (role) {
            case SHIELD_BREAKER:
                if (isCap) return 1.10f;
                if (isCruiser) return 1.50f;
                return 2.20f;
            case FINISHER:
                if (isCap && target != null && target.getHullLevel() > 0.35f
                        && (isTargetOverloadedOrVenting(target) || !isTargetShieldOn(target))) {
                    return 0.50f;
                }
                return isCruiser ? 1.25f : 1.80f;
            case ARMOR_BREAKER:
                return isCap ? 0.85f : 1.50f;
            case PRAYER:
                return isCap ? 0.90f : 1.40f;
            case ROCKET_SUPPRESSION:
                return 0.65f;
            case LONG_RANGE_HARASS:
                return 1.80f;
            case INVOCATION:
                return 1.50f;
            case GENERAL_MISSILE:
                return isCap ? 0.85f : 1.35f;
            default:
                return 0f;
        }
    }

    private static int getMaxLaunchersPerFrame(MissileRole role, ShipAPI target) {
        if (role == MissileRole.FINISHER && target != null && target.isCapital()
                && target.getHullLevel() > 0.35f
                && (isTargetOverloadedOrVenting(target) || !isTargetShieldOn(target))) {
            return 2; // Double-salvo pummel on vulnerable healthy capitals
        }
        return 1;
    }

    private boolean isLauncherReadyToShoot(WeaponAPI w) {
        if (w.getCooldownRemaining() > 0.05f) {
            return false;
        }
        WeaponGroupAPI group = ship.getWeaponGroupFor(w);
        if (group == null) {
            return true;
        }
        if (group.isAutofiring()) {
            AutofireAIPlugin plugin = group.getAutofirePlugin(w);
            return plugin == null || plugin.shouldFire();
        }
        if (group.getType() == WeaponGroupType.ALTERNATING) {
            WeaponAPI active = group.getActiveWeapon();
            return active == null || active == w;
        }
        return true;
    }

    private ShipAPI getWeaponTarget(WeaponAPI w) {
        WeaponGroupAPI group = ship.getWeaponGroupFor(w);
        if (group != null && group.isAutofiring()) {
            AutofireAIPlugin plugin = group.getAutofirePlugin(w);
            if (plugin != null) {
                ShipAPI autoShip = plugin.getTargetShip();
                if (autoShip != null && autoShip.isAlive()) {
                    return autoShip;
                }
                // Autofire has no live ship target (e.g., aiming at missile/fighter/empty space): don't fire anti-ship missiles
                return null;
            }
        }
        return (bb.primaryTarget != null && bb.primaryTarget.isAlive()) ? bb.primaryTarget : null;
    }

    private boolean canRoleFireNow(WeaponAPI w, String wid, MissileRole role, ShipAPI target, int inFlight) {
        if (!isValidMissileTarget(target, role != MissileRole.ROCKET_SUPPRESSION)) {
            return false;
        }
        // Require target to actually lie within (or within 15 deg of) this launcher's firing arc
        if (w.distanceFromArc(target.getLocation()) > 15f) {
            return false;
        }

        float dist = MathUtils.getDistance(w.getLocation(), target.getLocation());
        boolean shieldsOn = isTargetShieldOn(target);
        boolean overloadedOrVenting = isTargetOverloadedOrVenting(target);
        float tFlux = getTargetFluxLevel(target);
        float tHull = target.getHullLevel();

        switch (role) {
            case INVOCATION:
                if (getFluxLevel() >= 0.65f) return false;
                if (inFlight >= (target.isCapital() ? 2 : 1)) return false;
                if (dist > Math.min(w.getRange() * 0.90f, 950f)) return false;
                if (target.isFrigate() && !overloadedOrVenting && tHull > 0.55f) return false;
                return !shieldsOn || overloadedOrVenting || tFlux >= 0.35f || dist <= 750f;

            case PRAYER:
                if (inFlight >= (target.isCapital() ? 12 : 6)) return false;
                if (dist > Math.min(w.getRange() * 0.78f, 720f)) return false;
                boolean prayerWindow = !shieldsOn || overloadedOrVenting || tFlux >= 0.30f;
                if (target.isFrigate() && dist > 520f && !prayerWindow) return false;
                if (w.getAmmo() <= 10 && !prayerWindow && dist > 560f) return false;
                return prayerWindow || dist <= 550f;

            case ROCKET_SUPPRESSION:
                if (inFlight >= (target.isCapital() ? 10 : 6)) return false;
                if (dist > Math.min(w.getRange() * 0.72f, 850f)) return false;
                if (target.isFrigate() && dist > 600f) return false;
                return !shieldsOn || overloadedOrVenting || tFlux >= 0.25f || dist <= 650f;

            case LONG_RANGE_HARASS:
                if (inFlight >= 3) return false;
                return dist <= Math.min(w.getRange() * 0.65f, 1450f);

            case SHIELD_BREAKER:
                // Never waste kinetic missiles on bare armor, overloaded, or venting targets
                if (!shieldsOn || overloadedOrVenting) return false;
                boolean kineticBarrage = w.getMaxAmmo() >= 60; // e.g. Squall continuous kinetic stream
                float maxKineticDist = kineticBarrage
                        ? Math.min(w.getRange() * 0.65f, 1150f)
                        : Math.min(w.getRange() * 0.75f, 750f);
                if (dist > maxKineticDist) return false;
                int maxKineticInFlight = kineticBarrage
                        ? 16
                        : (target.isCapital() ? 10 : (target.isCruiser() ? 5 : 2));
                if (inFlight >= maxKineticInFlight) return false;
                if (target.isFrigate()) {
                    return tFlux >= 0.45f;
                }
                if (target.isDestroyer()) {
                    return tFlux >= 0.35f;
                }
                if (target.isCruiser()) {
                    return tFlux >= 0.35f || (dist <= 550f && tFlux >= 0.25f);
                }
                return tFlux >= 0.30f || (dist <= 600f && tFlux >= 0.20f);

            case ARMOR_BREAKER:
                if (inFlight >= (target.isCapital() ? 4 : 2)) return false;
                if (dist > Math.min(w.getRange() * 0.75f, 850f)) return false;
                return !shieldsOn || overloadedOrVenting || tFlux >= 0.72f;

            case FINISHER:
                boolean unguided = wid.contains("hammer") || wid.contains("reaper");
                float rangeCap = unguided ? 700f : 900f;
                if (dist > Math.min(w.getRange() * 0.78f, rangeCap)) return false;
                int maxFinisherInFlight = target.isCapital() ? 4 : 2;
                if (inFlight >= maxFinisherInFlight) return false;
                return overloadedOrVenting
                        || !shieldsOn
                        || tFlux >= (unguided ? 0.85f : 0.78f)
                        || tHull < 0.40f;

            case GENERAL_MISSILE:
                // DEMs (gorgon, hydra), energy missiles, and modded anti-ship missiles
                if (inFlight >= (target.isCapital() ? 6 : 3)) return false;
                if (dist > Math.min(w.getRange() * 0.75f, 950f)) return false;
                if (target.isFrigate() && dist > 650f && shieldsOn && tFlux < 0.45f) return false;
                return !shieldsOn || overloadedOrVenting || tFlux >= 0.35f || dist <= 650f;

            default:
                return true;
        }
    }

    private static boolean isValidMissileTarget(ShipAPI target, boolean skipPhased) {
        return target != null
                && target.isAlive()
                && !target.isHulk()
                && !target.isFighter()
                && (!skipPhased || !target.isPhased());
    }

    private static boolean isTargetShieldOn(ShipAPI target) {
        return target.getShield() != null && target.getShield().isOn();
    }

    private static boolean isTargetOverloadedOrVenting(ShipAPI target) {
        return target.getFluxTracker() != null && target.getFluxTracker().isOverloadedOrVenting();
    }

    private static float getTargetFluxLevel(ShipAPI target) {
        return target.getFluxTracker() != null ? target.getFluxTracker().getFluxLevel() : 0f;
    }
}
