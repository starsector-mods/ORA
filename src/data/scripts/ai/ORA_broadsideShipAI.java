package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;

/**
 * Lightweight, zero-allocation Priority Behavior Tree + Missile Fire Discipline
 * coordinator attached per ORA ship via engine.getCustomData().
 *
 * - Runs the Broadside Behavior Tree on hulls with ora_shield via ORA_broadsideManeuver.
 * - Runs strict per-frame Missile & Strike Fire Discipline on ALL ORA combat hulls
 *   via ORA_missileDiscipline (shared single-pass per-frame missile index).
 * - Logs optional low-noise telemetry via ORA_aiTelemetry when TELEMETRY_ENABLED is true.
 *
 * Coaches Starsector 0.98.5a's native BasicShipAI directly without wrapping it
 * (BasicShipAI.advance enforces strict instance identity on ship.getAI()).
 */
public class ORA_broadsideShipAI {

    /** Set to true while tuning to emit [ORA_AI] telemetry in starsector.log. */
    public static boolean TELEMETRY_ENABLED = false;

    private static final String STATE_PREFIX = "ORA_broadside_bt_";
    public static final String FLANK_FLIP_KEY = "ORA_broadside_flank_flip_until";

    private static final float HYSTERESIS_SECONDS = 4.5f;
    private static final float FLIP_COOLDOWN_SECONDS = 3.5f;
    private static final float FLAG_DURATION = ORA_broadsideManeuver.FLAG_DURATION;
    private static final float FLIP_BOOST_DURATION = 2.5f;
    private static final float REEVAL_COOLDOWN = 2.5f;
    private static final float BREAKAWAY_MIN_COMMIT_SECONDS = 2.5f;

    private enum Status {
        SUCCESS,
        FAILURE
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

    static final class Blackboard {
        CombatEngineAPI engine;
        ShipAIPlugin ai;
        ShipwideAIFlags flags;
        ShipAPI primaryTarget;
        ShipAPI biggestThreat;
        ShipAPI facingTarget;

        boolean isBroadsider;
        boolean isCarrier;
        boolean shieldsOff;
        boolean inCrossfire;
        boolean overwhelmed;

        float now;
        float fluxLevel;
        float hardFluxLevel;
        float maxBroadsideRange;
        float maxMissileEngageRange;
        float maxNonLrmMissileRange;
        float bowHardpointRange;
        float bowHardpointAngle;
        boolean hasTightLeftArc;
        boolean hasTightRightArc;
        float targetDist;
        float angleToTarget;
        float facingAngle;
        float facingRange;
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
        float leftCoreScore;
        float rightCoreScore;
        int desiredSide;
    }

    private final ShipAPI ship;
    private final IntervalUtil evalTimer = new IntervalUtil(0.20f, 0.30f);
    private final Blackboard bb = new Blackboard();
    private final float[] bowHardpointBuf = new float[2];
    private final ORA_broadsideManeuver maneuver;
    private final ORA_missileDiscipline missileDiscipline;
    private final ORA_aiTelemetry telemetry;
    private final BTNode root;

    private ShipAIPlugin configuredAI = null;
    private boolean blackboardInitialized = false;

    private int lockedSide = 0; // +1 = LEFT (port, +90), -1 = RIGHT (starboard, -90), 0 = unlocked
    private float lockRemaining = 0f;
    private float flipCooldown = 0f;
    private float reevalCooldown = 0f;
    private float flipShieldUntil = 0f;
    private float breakawayUntil = 0f;
    private boolean breakawayActive = false;
    private boolean straightAttitudeLatched = false;
    private float nextAttitudeDiagTime = 0f;

    private ORA_broadsideShipAI(ShipAPI ship) {
        this.ship = ship;
        this.maneuver = new ORA_broadsideManeuver(ship);
        this.missileDiscipline = new ORA_missileDiscipline(ship);
        this.telemetry = new ORA_aiTelemetry(ship);
        this.root = new Selector(
                this::branchYieldIfRecovering,
                this::branchEncircledBreakaway,
                this::branchCrossfireAndSurvival,
                this::branchActiveSystemCommit,
                this::branchStraightAttitudeSprint,
                this::branchCarrierStandOff,
                this::branchSystemCooldownBackOff,
                this::branchDeliberateFlankFlip,
                this::branchSteadyBroadsideEngage
        );
    }

    static ORA_missileDiscipline getOrCreateDiscipline(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null || ship.isFighter() || ship.isStation() || ship.isStationModule()
                || !ship.isAlive() || ship.isHulk() || ship.isRetreating() || ship.getShipAI() == null) {
            return null;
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
        return controller.missileDiscipline;
    }

    public static float getBroadsideGunRange(CombatEngineAPI engine, ShipAPI ship) {
        if (engine != null && ship != null) {
            Object existing = engine.getCustomData().get(STATE_PREFIX + ship.getId());
            if (existing instanceof ORA_broadsideShipAI) {
                float r = ((ORA_broadsideShipAI) existing).bb.maxBroadsideRange;
                if (r > 0f) {
                    return r;
                }
            }
        }
        return ship != null ? ORA_broadsideManeuver.getMaxGunRange(ship, true, null) : 1000f;
    }

    public static void advanceForShip(ShipAPI ship, float amount) {
        if (ship == null || ship.isFighter() || ship.isStation() || ship.isStationModule()) {
            return;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) {
            return;
        }
        String key = STATE_PREFIX + ship.getId();
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating()) {
            Object existing = engine.getCustomData().remove(key);
            if (existing instanceof ORA_broadsideShipAI) {
                ((ORA_broadsideShipAI) existing).resetTransientState();
            }
            ShipAIPlugin curAi = ship.getShipAI();
            if (curAi != null && curAi.getAIFlags() != null) {
                ORA_broadsideManeuver.clearManeuverOverrides(curAi.getAIFlags());
            }
            ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_missileDiscipline.removeShip(engine, ship);
            return;
        }
        // Note: CombatState sets playerShip.setAI(null) during manual control and restores
        // BasicShipAI when autopilot is toggled on. Do NOT check engine.isUIAutopilotOn(),
        // which is inverted in Starsector 0.98.5a (returns !ui.isAutopilotOn()).
        ShipAIPlugin ai = ship.getShipAI();
        if (ai == null) {
            Object existing = engine.getCustomData().get(key);
            if (existing instanceof ORA_broadsideShipAI) {
                ((ORA_broadsideShipAI) existing).resetTransientState();
            }
            ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_missileDiscipline.removeShip(engine, ship);
            return;
        }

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

    private void resetTransientState() {
        lockedSide = 0;
        lockRemaining = 0f;
        flipShieldUntil = 0f;
        breakawayActive = false;
        breakawayUntil = 0f;
        straightAttitudeLatched = false;
        maneuver.resetTransientState();
        missileDiscipline.restoreAutoToggledGroups();
        bb.primaryTarget = null;
        bb.biggestThreat = null;
        bb.facingTarget = null;
    }

    private void clearFlipBoost() {
        flipShieldUntil = 0f;
        ship.removeCustomData(FLANK_FLIP_KEY);
    }

    private void advance(CombatEngineAPI engine, ShipAIPlugin ai, float amount) {
        // Note: ORA_shield skips advanceForShip when ora_design is present, so each Ship.advance()
        // sub-step (including timeMult > 1.0) executes once cleanly without skipping forceNoFireOneFrame.
        float now = engine.getTotalElapsedTime(false);

        ShipwideAIFlags flags = ai.getAIFlags();
        if (flags == null) {
            return;
        }

        boolean isBroadsider = ship.getVariant() != null && ship.getVariant().hasHullMod("ora_shield");
        if (isBroadsider) {
            ensureAIConfig(ai, true);
        }
        tickTimers(amount);

        boolean recovering = isRecovering();
        boolean overloadedOrVenting = isOverloadedOrVenting();
        evalTimer.advance(amount);
        if (!blackboardInitialized || evalTimer.intervalElapsed()) {
            blackboardInitialized = true;
            refreshBlackboard(engine, ai, flags, isBroadsider);
            if (isBroadsider) {
                root.tick(bb);
            } else if (bb.bowHardpointRange > 0f) {
                ensureAIConfig(ai, false);
                applyBowHardpointFlags(bb, recovering);
            }
        } else if (isBroadsider && lockedSide != 0 && !recovering) {
            if (!shouldUseStraightAttitudeAdvance(flags, now)) {
                ShipAPI fTarget = (bb.facingTarget != null && bb.facingTarget.isAlive() && !bb.facingTarget.isHulk())
                        ? bb.facingTarget : bb.primaryTarget;
                float fAngle = (fTarget != null)
                        ? VectorUtils.getAngle(ship.getLocation(), fTarget.getLocation())
                        : bb.facingAngle;
                float fDist = (fTarget != null) ? MathUtils.getDistance(ship, fTarget) : bb.targetDist;
                float fRange = bb.isCarrier
                        ? Math.max(bb.maxBroadsideRange, bb.maxNonLrmMissileRange)
                        : bb.maxBroadsideRange;
                if (fRange <= 0f) {
                    fRange = bb.facingRange;
                }
                ORA_broadsideManeuver.applyBroadsideFlags(flags, lockedSide, fTarget, fDist, fRange, fAngle, bb.isCarrier);
                if (now < flipShieldUntil && getFluxLevel() < 0.72f && !flags.hasFlag(AIFlags.SAFE_VENT)) {
                    flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.35f);
                }
            }
        } else if (!isBroadsider && bb.bowHardpointRange > 0f) {
            applyBowHardpointFlags(bb, recovering);
        }

        // Per-frame directional breakaway thrust when encircled, straight Attitude Jets advance
        // when closing/transiting out of gun range, soft broadside nudge on ora_shield hulls,
        // or bow hardpoint nose-alignment nudge on non-ora_shield ORA hulls (e.g. ora_ascension, ora_elevation)
        if (isBroadsider) {
            if (breakawayActive) {
                maneuver.resetNudge();
                if (maneuver.applyBreakawayThrust(engine, flags, now, recovering, bb.escapeAngle)) {
                    telemetry.recordBreakawayFrame();
                }
            } else if (shouldUseStraightAttitudeAdvance(flags, now)) {
                float moveAngle = resolveStraightMoveAngle(flags);
                boolean hasMoveAngle = !Float.isNaN(moveAngle);
                boolean applied = maneuver.applyStraightAttitudeAdvance(engine, flags, now, recovering, moveAngle, hasMoveAngle, bb.primaryTarget, bb.fluxLevel);
                if (TELEMETRY_ENABLED && now >= nextAttitudeDiagTime) {
                    nextAttitudeDiagTime = now + 0.75f;
                    float yawErr = hasMoveAngle ? Math.abs(MathUtils.getShortestRotation(ship.getFacing(), moveAngle)) : -1f;
                    Global.getLogger(ORA_broadsideShipAI.class).info(
                            "[ORA_AI] t=" + (Math.round(now * 10f) / 10f) + "s [ATTITUDE_STRAIGHT] " + ship.getId()
                            + " applied=" + applied + " hasAngle=" + hasMoveAngle
                            + " dist=" + Math.round(bb.targetDist) + " gunR=" + Math.round(bb.maxBroadsideRange)
                            + " yawErr=" + Math.round(yawErr)
                            + " moveDest=" + flags.hasFlag(AIFlags.MOVEMENT_DEST)
                            + " inc=" + flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                            + " mine=" + flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY));
                }
            } else {
                if (TELEMETRY_ENABLED && now >= nextAttitudeDiagTime) {
                    ShipSystemAPI s = ship.getSystem();
                    if (s != null && "ora_attitude".equals(s.getId()) && (s.isActive() || s.isChargeup())) {
                        nextAttitudeDiagTime = now + 0.75f;
                        Global.getLogger(ORA_broadsideShipAI.class).info(
                                "[ORA_AI] t=" + (Math.round(now * 10f) / 10f) + "s [ATTITUDE_SIDEWAYS] " + ship.getId()
                                + " dist=" + Math.round(bb.targetDist) + " gunR=" + Math.round(bb.maxBroadsideRange)
                                + " flux=" + Math.round(bb.fluxLevel * 100f) + "%"
                                + " shieldsOff=" + bb.shieldsOff
                                + " inc=" + flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                                + " backOff=" + (flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF))
                                + " run=" + flags.hasFlag(AIFlags.RUN_QUICKLY)
                                + " border=" + flags.hasFlag(AIFlags.AVOIDING_BORDER)
                                + " mine=" + flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                                + " brk=" + breakawayActive
                                + " pursue=" + (flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN)));
                    }
                }
                ShipAPI steeringTarget = (bb.facingTarget != null && bb.facingTarget.isAlive() && !bb.facingTarget.isHulk())
                        ? bb.facingTarget : bb.primaryTarget;
                boolean tightArc = (lockedSide > 0) ? bb.hasTightLeftArc : (lockedSide < 0 && bb.hasTightRightArc);
                float nudgeRange = bb.isCarrier
                        ? Math.max(bb.maxBroadsideRange, bb.maxNonLrmMissileRange)
                        : bb.maxBroadsideRange;
                if (maneuver.applySoftBroadsideHeadingNudge(engine, flags, now, lockedSide,
                        recovering, steeringTarget, nudgeRange, bb.fluxLevel, tightArc, bb.isCarrier)) {
                    telemetry.recordNudgeFrame();
                }
            }
        } else if (bb.bowHardpointRange > 0f) {
            if (maneuver.applyBowHardpointHeadingNudge(engine, flags, now, recovering,
                    bb.primaryTarget, bb.bowHardpointRange, bb.bowHardpointAngle, bb.fluxLevel)) {
                telemetry.recordNudgeFrame();
            }
        }

        // Per-frame weapon fire discipline (forceNoFireOneFrame resets every frame/sub-step in O0oO.advance)
        missileDiscipline.enforce(engine, now, overloadedOrVenting, bb.primaryTarget, telemetry);

        if (TELEMETRY_ENABLED) {
            telemetry.recordFrame(engine, now, isBroadsider, lockedSide, bb.primaryTarget,
                    bb.targetDist, bb.maxBroadsideRange, bb.fluxLevel, bb.hardFluxLevel,
                    bb.leftArmor, bb.rightArmor, bb.totalThreat, bb.threatenedQuadrants, breakawayActive);
        }
    }

    private void ensureAIConfig(ShipAIPlugin ai, boolean isBroadsider) {
        if (configuredAI == ai) {
            return;
        }
        configuredAI = ai;
        ShipAIConfig config = ai.getConfig();
        if (config != null) {
            config.alwaysStrafeOffensively = true;
            if (isBroadsider) {
                // Let the broadside BT own flank flips so BasicShipAI doesn't swing armor mid-brawl
                config.turnToFaceWithUndamagedArmor = false;
            }
        }
    }

    private void applyBowHardpointFlags(Blackboard b, boolean recovering) {
        if (recovering || b.primaryTarget == null || !b.primaryTarget.isAlive() || b.primaryTarget.isHulk()
                || b.bowHardpointRange <= 0f
                || b.flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY)
                || ((b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)) && b.fluxLevel > 0.65f)) {
            b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
            return;
        }
        float liveDist = MathUtils.getDistance(ship, b.primaryTarget);
        if (liveDist <= b.bowHardpointRange + 250f) {
            float liveAngle = VectorUtils.getAngle(ship.getLocation(), b.primaryTarget.getLocation());
            float desiredFacing = com.fs.starfarer.api.util.Misc.normalizeAngle(liveAngle - b.bowHardpointAngle);
            b.flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS,
                    FLAG_DURATION, Float.valueOf(desiredFacing));
        } else {
            b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    private void tickTimers(float amount) {
        if (lockRemaining > 0f) {
            lockRemaining = Math.max(0f, lockRemaining - amount);
        }
        if (flipCooldown > 0f) {
            flipCooldown = Math.max(0f, flipCooldown - amount);
        }
        if (reevalCooldown > 0f) {
            reevalCooldown = Math.max(0f, reevalCooldown - amount);
        }
    }

    private boolean isOverloadedOrVenting() {
        return ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting();
    }

    private boolean isRecovering() {
        return ship.isRetreating() || isOverloadedOrVenting();
    }

    private void refreshBlackboard(CombatEngineAPI engine, ShipAIPlugin ai, ShipwideAIFlags flags, boolean isBroadsider) {
        missileDiscipline.ensureCacheFresh(engine);
        bb.engine = engine;
        bb.ai = ai;
        bb.flags = flags;
        bb.isBroadsider = isBroadsider;
        bb.now = engine.getTotalElapsedTime(false);
        bb.isCarrier = ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER);
        bb.shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        bb.fluxLevel = getFluxLevel();
        bb.hardFluxLevel = getHardFluxLevel();
        bb.maxBroadsideRange = ORA_broadsideManeuver.getMaxGunRange(ship, isBroadsider, missileDiscipline);
        bb.maxMissileEngageRange = missileDiscipline.getMaxCachedMissileRange(false);
        bb.maxNonLrmMissileRange = missileDiscipline.getMaxCachedNonLrmMissileRange(false);
        if (isBroadsider) {
            bb.bowHardpointRange = 0f;
            bb.bowHardpointAngle = 0f;
            bb.hasTightLeftArc = ORA_broadsideManeuver.hasTightBroadsideWeapons(ship, 1, missileDiscipline);
            bb.hasTightRightArc = ORA_broadsideManeuver.hasTightBroadsideWeapons(ship, -1, missileDiscipline);
        } else {
            ORA_broadsideManeuver.scanBowHardpoints(ship, missileDiscipline, bowHardpointBuf);
            bb.bowHardpointRange = bowHardpointBuf[0];
            bb.bowHardpointAngle = bowHardpointBuf[1];
            bb.hasTightLeftArc = false;
            bb.hasTightRightArc = false;
        }

        ShipAPI target = ship.getShipTarget();
        if (target == null || !target.isAlive() || target.isHulk()
                || target.isFighter() || target.isBeingIgnored(false)) {
            target = ORA_broadsideManeuver.findNearestNonIgnoredEnemy(ship);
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
        bb.facingTarget = bb.primaryTarget;
        bb.facingAngle = bb.angleToTarget;
        bb.facingRange = Math.max(bb.maxBroadsideRange, bb.maxMissileEngageRange);

        if (isBroadsider) {
            maneuver.scanCrossfireThreats(bb, flags, breakawayActive);
            maneuver.scoreFlanks(bb, missileDiscipline);
        }
    }

    private static void applyAndCacheBroadsideFlags(Blackboard b, int side,
            ShipAPI target, float targetDist, float range, float angle) {
        b.facingTarget = target;
        b.facingAngle = angle;
        // Carriers turn for both guns and non-LRM broadside missiles; gunships lock on gun range so LRMs don't hold them sideways
        float lockRange = b.isCarrier
                ? Math.max(b.maxBroadsideRange, b.maxNonLrmMissileRange)
                : b.maxBroadsideRange;
        if (lockRange <= 0f) {
            lockRange = range;
        }
        b.facingRange = lockRange;
        ORA_broadsideManeuver.applyBroadsideFlags(b.flags, side, target, targetDist, lockRange, angle, b.isCarrier);
    }

    private boolean shouldUseStraightAttitudeAdvance(ShipwideAIFlags flags, float now) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || !"ora_attitude".equals(sys.getId()) || (!sys.isActive() && !sys.isChargeup())) {
            // Transitioning from straight-line sprint into State.OUT (brake & turn bonus still active):
            // snap broadside flank onto target cleanly to complete straight-line -> maneuver -> fire
            if (straightAttitudeLatched && sys != null && "ora_attitude".equals(sys.getId())
                    && sys.getState() == ShipSystemAPI.SystemState.OUT && bb.primaryTarget != null) {
                flags.setFlag(AIFlags.TURN_QUICKLY, 1.5f);
            }
            straightAttitudeLatched = false;
            return false;
        }
        if (breakawayActive
                || flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY)
                || flags.hasFlag(AIFlags.AVOIDING_BORDER)) {
            straightAttitudeLatched = false;
            return false;
        }
        Object flipObj = ship.getCustomData().get(FLANK_FLIP_KEY);
        if (flipObj instanceof Float && now <= (Float) flipObj) {
            straightAttitudeLatched = false;
            return false;
        }
        boolean incoming = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);
        if (flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                && (incoming || bb.fluxLevel > 0.35f || ship.getHullLevel() < 0.75f)) {
            straightAttitudeLatched = false;
            return false;
        }
        // Only abort for heavy pressure/high flux; ignore stray chip fire and lingering mine flags on healthy ships
        float minArmor = Math.min(bb.leftArmor, bb.rightArmor);
        boolean healthyLowFlux = bb.fluxLevel < 0.35f && minArmor > 0.70f && ship.getHullLevel() > 0.80f;
        if (incoming && !healthyLowFlux && bb.fluxLevel >= 0.45f) {
            straightAttitudeLatched = false;
            return false;
        }
        if (bb.fluxLevel >= 0.50f) {
            straightAttitudeLatched = false;
            return false;
        }
        float gunRange = bb.maxBroadsideRange;
        if (bb.primaryTarget == null) {
            straightAttitudeLatched = flags.hasFlag(AIFlags.MOVEMENT_DEST);
            return straightAttitudeLatched;
        }
        // Once committed to a straight Attitude Jets burn, hold it until close gun range
        // so BasicShipAI flickering PURSUING off near max range doesn't snap sideways mid-burn
        if (straightAttitudeLatched) {
            if (bb.targetDist <= gunRange * 0.78f) {
                flags.setFlag(AIFlags.TURN_QUICKLY, 1.25f);
                straightAttitudeLatched = false;
                return false;
            }
            return true;
        }
        boolean closing = flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN);
        if (bb.targetDist > gunRange + 100f
                || (closing && bb.targetDist > gunRange * 0.85f)
                || (bb.fluxLevel < 0.50f && minArmor > 0.60f && ship.getHullLevel() > 0.55f
                    && bb.targetDist > gunRange * 0.85f)) {
            straightAttitudeLatched = true;
            return true;
        }
        return false;
    }

    private float resolveStraightMoveAngle(ShipwideAIFlags flags) {
        if (flags.hasFlag(AIFlags.MOVEMENT_DEST)) {
            Object dest = flags.getCustom(AIFlags.MOVEMENT_DEST);
            if (dest instanceof org.lwjgl.util.vector.Vector2f) {
                org.lwjgl.util.vector.Vector2f destVec = (org.lwjgl.util.vector.Vector2f) dest;
                if (MathUtils.getDistance(ship.getLocation(), destVec) > 100f) {
                    return VectorUtils.getAngle(ship.getLocation(), destVec);
                }
            }
        }
        if (bb.primaryTarget != null && bb.primaryTarget.isAlive() && !bb.primaryTarget.isHulk()) {
            return VectorUtils.getAngle(ship.getLocation(), bb.primaryTarget.getLocation());
        }
        return Float.NaN;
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

    // =========================================================================
    // Broadside Behavior Tree Branches (ora_shield hulls only)
    // =========================================================================

    private Status branchYieldIfRecovering(Blackboard b) {
        if (isRecovering()) {
            if (breakawayActive) {
                telemetry.logBreakawayEnd(b.engine, "recovering", 0f, false, b.fluxLevel, ship.getHullLevel());
            }
            telemetry.setActiveBranch("YIELD");
            lockedSide = 0;
            lockRemaining = 0f;
            breakawayActive = false;
            breakawayUntil = 0f;
            maneuver.resetNudge();
            clearFlipBoost();
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return Status.SUCCESS;
        }
        return Status.FAILURE;
    }

    private Status branchEncircledBreakaway(Blackboard b) {
        boolean stillCommitted = breakawayActive && b.now < breakawayUntil
                && b.totalThreat >= ORA_broadsideManeuver.ownThreatCapacity(ship.getHullSize()) * 0.90f;

        if (!b.overwhelmed && !stillCommitted) {
            if (breakawayActive) {
                telemetry.logBreakawayEnd(b.engine, null, b.totalThreat, true, b.fluxLevel, ship.getHullLevel());
                lockRemaining = Math.max(lockRemaining, 1.5f);
            }
            breakawayActive = false;
            breakawayUntil = 0f;
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("BREAKAWAY");
        maneuver.resetNudge();
        if (!breakawayActive) {
            breakawayActive = true;
            telemetry.recordBreakawayStart();
            breakawayUntil = b.now + BREAKAWAY_MIN_COMMIT_SECONDS;
            telemetry.logBreakawayStart(b.engine, b.totalThreat, b.threatenedQuadrants,
                    b.escapeAngle, b.fluxLevel, b.leftArmor, b.rightArmor);
            if (reevalCooldown <= 0f && b.ai != null) {
                reevalCooldown = REEVAL_COOLDOWN;
                b.ai.cancelCurrentManeuver();
                b.ai.forceCircumstanceEvaluation();
            }
        } else if (b.overwhelmed) {
            // Refresh commit window while still actively surrounded
            breakawayUntil = Math.max(breakawayUntil, b.now + 1.0f);
        }

        // Present the fresher flank directly toward shieldTarget (biggestThreat when available)
        // so ORA_shield covers the breakout without double-negating primaryTarget-relative signs
        ShipAPI shieldTarget = (b.biggestThreat != null) ? b.biggestThreat : b.primaryTarget;
        float shieldBearing = (b.biggestThreat != null) ? b.biggestThreatBearing : b.targetRelBearing;
        int defensiveSide = ORA_broadsideManeuver.pickFreshFlankForTarget(b, shieldBearing);
        if (lockedSide != defensiveSide
                && (lockedSide == 0 || flipCooldown <= 0f
                || ORA_broadsideManeuver.isEmergencyArmorCollapse(b, lockedSide))) {
            int oldSide = lockedSide;
            lockedSide = defensiveSide;
            lockRemaining = 2.0f;
            if (oldSide != 0) {
                telemetry.recordFlankFlip();
                telemetry.logFlankFlip(b.engine, oldSide, lockedSide, "breakaway",
                        b.leftArmor, b.rightArmor, 0f, 0f, false, b.fluxLevel);
                triggerFlipBoost(b, false);
            }
        }

        float shieldAngle = (shieldTarget != null)
                ? VectorUtils.getAngle(ship.getLocation(), shieldTarget.getLocation())
                : b.angleToTarget;
        float shieldDist = (shieldTarget != null) ? MathUtils.getDistance(ship, shieldTarget) : b.targetDist;
        applyAndCacheBroadsideFlags(b, lockedSide, shieldTarget, shieldDist,
                Math.max(1000f, b.maxBroadsideRange), shieldAngle);

        // Set BACK_OFF_MIN_RANGE only (no MAX ceiling) so high-flux ships can pull all the way to SAFE_VENT distance
        float minStandOff = Math.max(1200f, b.maxBroadsideRange * 1.35f);
        b.flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION);
        b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, Float.valueOf(minStandOff));
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        b.flags.setFlag(AIFlags.RUN_QUICKLY, FLAG_DURATION);
        b.flags.setFlag(AIFlags.NEEDS_HELP, 1.50f);
        b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);

        if (b.fluxLevel < 0.72f && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.50f);
        }
        if (b.hardFluxLevel > 0.72f || b.fluxLevel > 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.50f);
        }
        return Status.SUCCESS;
    }

    private Status branchActiveSystemCommit(Blackboard b) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || !"ora_solid".equals(sys.getId())) {
            return Status.FAILURE;
        }
        if (!sys.isActive() && !sys.isChargeup()) {
            return Status.FAILURE;
        }
        float engageRange = Math.max(b.maxBroadsideRange, b.maxMissileEngageRange);
        if (b.primaryTarget == null || engageRange <= 0f || b.targetDist > engageRange + 650f) {
            return Status.FAILURE;
        }
        if (b.fluxLevel >= 0.80f || b.hardFluxLevel >= 0.72f || b.inCrossfire
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY)
                || b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)) {
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("SYS_ACTIVE");
        if (lockedSide == 0) {
            lockedSide = b.desiredSide;
            lockRemaining = HYSTERESIS_SECONDS;
        }
        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget, b.targetDist, engageRange, b.angleToTarget);
        b.flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.50f);
        b.flags.setFlag(AIFlags.DO_NOT_VENT, 0.50f);
        if (b.fluxLevel < 0.75f && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.45f);
        }
        return Status.SUCCESS;
    }

    private Status branchStraightAttitudeSprint(Blackboard b) {
        if (!shouldUseStraightAttitudeAdvance(b.flags, b.now)) {
            return Status.FAILURE;
        }
        telemetry.setActiveBranch("SPRINT");
        maneuver.resetNudge();
        b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        b.flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
        b.flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
        return Status.SUCCESS;
    }

    private Status branchCrossfireAndSurvival(Blackboard b) {
        breakawayActive = false;
        breakawayUntil = 0f;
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

        telemetry.setActiveBranch("SURVIVAL");
        int defensiveSide = ORA_broadsideManeuver.pickDefensiveSide(b);
        if (lockedSide != defensiveSide
                && (lockedSide == 0 || flipCooldown <= 0f
                || ORA_broadsideManeuver.isEmergencyArmorCollapse(b, lockedSide))) {
            int oldSide = lockedSide;
            lockedSide = defensiveSide;
            lockRemaining = 2.0f;
            if (oldSide != 0) {
                telemetry.recordFlankFlip();
                telemetry.logFlankFlip(b.engine, oldSide, lockedSide, "survival",
                        b.leftArmor, b.rightArmor, 0f, 0f, false, b.fluxLevel);
                triggerFlipBoost(b, true);
            }
        }

        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget,
                b.targetDist, Math.max(b.maxBroadsideRange, b.maxMissileEngageRange), b.angleToTarget);
        // Never clamp BACK_OFF_MAX_RANGE during survival backoff — allow full disengagement to reach SAFE_VENT
        b.flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION);
        if (b.maxBroadsideRange > 100f) {
            b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION,
                    Float.valueOf(Math.max(1100f, b.maxBroadsideRange * 1.15f)));
        }
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        if (b.fluxLevel < 0.72f && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.45f);
        }
        if (b.hardFluxLevel > 0.75f || b.fluxLevel > 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.50f);
        }
        return Status.SUCCESS;
    }

    private Status branchCarrierStandOff(Blackboard b) {
        if (!b.isCarrier) {
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("CARRIER");
        float engageRange = Math.max(b.maxBroadsideRange, b.maxMissileEngageRange);
        float turnRef = Math.max(b.maxBroadsideRange, b.maxNonLrmMissileRange);
        if (turnRef <= 0f) {
            turnRef = engageRange;
        }
        if (b.primaryTarget != null && turnRef > 0f && b.targetDist > turnRef * 0.95f && b.fluxLevel < 0.45f) {
            b.flags.unsetFlag(AIFlags.DO_NOT_PURSUE);
        } else {
            b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }

        if (b.primaryTarget == null || engageRange <= 0f || b.targetDist > turnRef + 350f) {
            lockedSide = 0;
            maneuver.resetNudge();
            clearFlipBoost();
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return Status.SUCCESS;
        }

        updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, true);
        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget, b.targetDist, turnRef, b.angleToTarget);

        // Anchor carrier kiting to non-LRM offensive range when carrying mid-range weapons (e.g. Heatseeker/Salamander + Pilum)
        // so mixed LRM carriers do not kite out of their own EMP/rocket/gun range
        float kiteRef = b.maxBroadsideRange > 0f ? b.maxBroadsideRange : turnRef;
        if (b.maxNonLrmMissileRange > 0f && kiteRef > b.maxNonLrmMissileRange) {
            kiteRef = Math.min(kiteRef, Math.max(950f, b.maxNonLrmMissileRange));
        }
        boolean alreadyBacking = b.flags.hasFlag(AIFlags.BACKING_OFF);
        float kiteTrigger = Math.min(kiteRef * (alreadyBacking ? 0.72f : 0.65f), 1150f);
        if (b.targetDist < kiteTrigger
                && (b.fluxLevel > 0.30f || b.targetDist < Math.min(kiteRef * 0.55f, 900f))) {
            if (b.fluxLevel > 0.65f) {
                // High-flux carrier needs room to safely vent, not a tight MAX range clamp
                b.flags.setFlag(AIFlags.BACK_OFF, FLAG_DURATION);
                b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, FLAG_DURATION, Float.valueOf(kiteRef * 0.95f));
                b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
            } else {
                // Keep low-flux carrier cleanly inside its own broadside weapon range while kiting
                ORA_broadsideManeuver.applyClampedBackOff(b.flags, kiteRef, 0.68f, 0.90f, FLAG_DURATION);
            }
        }
        return Status.SUCCESS;
    }

    private Status branchSystemCooldownBackOff(Blackboard b) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || !"ora_solid".equals(sys.getId()) || !sys.isCoolingDown() || b.hardFluxLevel <= 0.58f) {
            return Status.FAILURE;
        }
        float engageRange = Math.max(b.maxBroadsideRange, b.maxMissileEngageRange);
        if (b.primaryTarget == null || engageRange <= 0f || b.targetDist > engageRange + 650f) {
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("SYS_COOLDOWN");
        updateLockWithFlipCheck(b, 2.5f, true);
        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget, b.targetDist, engageRange, b.angleToTarget);
        b.flags.setFlag(AIFlags.BACK_OFF, 0.60f);
        if (b.maxBroadsideRange > 100f) {
            b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, 0.60f, Float.valueOf(b.maxBroadsideRange * 1.05f));
        }
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        if (b.hardFluxLevel > 0.75f || b.fluxLevel > 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.45f);
        }
        return Status.SUCCESS;
    }

    private Status branchDeliberateFlankFlip(Blackboard b) {
        if (b.primaryTarget == null || lockedSide == 0 || b.desiredSide == lockedSide) {
            return Status.FAILURE;
        }
        float engageRange = Math.max(b.maxBroadsideRange, b.maxMissileEngageRange);
        if (engageRange <= 0f || b.targetDist > Math.max(2000f, engageRange + 900f)) {
            return Status.FAILURE;
        }
        if (!ORA_broadsideManeuver.shouldBreakLockForFlip(b, lockedSide, flipCooldown)
                || !ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("FLANK_FLIP");
        int oldSide = lockedSide;
        lockedSide = b.desiredSide;
        lockRemaining = HYSTERESIS_SECONDS;
        telemetry.recordFlankFlip();
        telemetry.logFlankFlip(b.engine, oldSide, lockedSide, null,
                b.leftArmor, b.rightArmor, b.leftPower, b.rightPower, true, b.fluxLevel);
        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget, b.targetDist, engageRange, b.angleToTarget);
        triggerFlipBoost(b, true);
        return Status.SUCCESS;
    }

    private Status branchSteadyBroadsideEngage(Blackboard b) {
        float engageRange = Math.max(b.maxBroadsideRange, b.maxMissileEngageRange);
        if (b.primaryTarget == null || engageRange <= 0f
                || b.targetDist > Math.max(2000f, engageRange + 900f)
                || (b.leftPower <= 0.1f && b.rightPower <= 0.1f)) {
            lockedSide = 0;
            maneuver.resetNudge();
            clearFlipBoost();
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return Status.FAILURE;
        }

        telemetry.setActiveBranch("ENGAGE");
        updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, false);
        applyAndCacheBroadsideFlags(b, lockedSide, b.primaryTarget, b.targetDist, engageRange, b.angleToTarget);

        if (ship.isCapital() && b.primaryTarget.isFrigate() && b.targetDist > engageRange * 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
        return Status.SUCCESS;
    }

    private void updateLockWithFlipCheck(Blackboard b, float defaultLockDuration, boolean allowBreakLock) {
        if (lockedSide == 0) {
            lockedSide = b.desiredSide;
            lockRemaining = defaultLockDuration;
        } else if (lockRemaining <= 0f) {
            if (b.desiredSide != lockedSide
                    && ORA_broadsideManeuver.shouldAllowTimedFlip(b, lockedSide, flipCooldown)
                    && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
                int oldSide = lockedSide;
                lockedSide = b.desiredSide;
                lockRemaining = defaultLockDuration;
                telemetry.recordFlankFlip();
                telemetry.logFlankFlip(b.engine, oldSide, lockedSide, null,
                        b.leftArmor, b.rightArmor, b.leftPower, b.rightPower, true, b.fluxLevel);
                triggerFlipBoost(b, false);
            } else {
                lockRemaining = 1.5f;
            }
        } else if (allowBreakLock
                && ORA_broadsideManeuver.shouldBreakLockForFlip(b, lockedSide, flipCooldown)
                && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            int oldSide = lockedSide;
            lockedSide = b.desiredSide;
            lockRemaining = HYSTERESIS_SECONDS;
            telemetry.recordFlankFlip();
            telemetry.logFlankFlip(b.engine, oldSide, lockedSide, null,
                    b.leftArmor, b.rightArmor, b.leftPower, b.rightPower, true, b.fluxLevel);
            triggerFlipBoost(b, true);
        }
    }

    private void triggerFlipBoost(Blackboard b, boolean urgent) {
        flipCooldown = FLIP_COOLDOWN_SECONDS;
        b.flags.setFlag(AIFlags.TURN_QUICKLY, FLIP_BOOST_DURATION);
        if (b.fluxLevel < 0.72f && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.85f);
            flipShieldUntil = b.now + 1.00f;
        }
        ship.setCustomData(FLANK_FLIP_KEY, b.now + FLIP_BOOST_DURATION);
        if (urgent && reevalCooldown <= 0f && b.ai != null) {
            reevalCooldown = REEVAL_COOLDOWN;
            b.ai.cancelCurrentManeuver();
            b.ai.forceCircumstanceEvaluation();
        }
    }
}
