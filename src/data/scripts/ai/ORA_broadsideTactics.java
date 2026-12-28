package data.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.Misc;
import data.scripts.ai.ORA_broadsideShipAI.Blackboard;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Broadside tactical behavior tree state machine:
 * YIELD -> BREAKAWAY -> SYS_ACTIVE -> SURVIVAL_OR_CD -> CROSSING -> CARRIER -> APPROACH_OR_ENGAGE,
 * plus shared Solid State Capacitors commit/cooldown coaching and flank lock/flip state.
 */
final class ORA_broadsideTactics {

    private static final float HYSTERESIS_SECONDS = 10.0f;
    private static final float FLIP_COOLDOWN_SECONDS = 6.0f;
    private static final float FLAG_DURATION = ORA_broadsideManeuver.FLAG_DURATION;
    private static final float FLIP_BOOST_DURATION = 2.5f;
    private static final float REEVAL_COOLDOWN = 2.5f;
    private static final float BREAKAWAY_MIN_COMMIT_SECONDS = 2.5f;
    private static final float CARRIER_DESIRED_STANDOFF = 1100f;
    private static final float SURVIVAL_MIN_HOLD_SECONDS = 1.5f;

    private final ShipAPI ship;
    private final ORA_broadsideManeuver maneuver;
    private final ORA_aiTelemetry telemetry;
    private final Vector2f escapeDest = new Vector2f();

    private ShipAPI lastLockedTarget;
    private boolean engagedCommitted, breakawayActive, survivalActive, sysCooldownActive, weSetEscapeSidetrack;
    private int lockedSide = 0, approachSide = 0; // +1 = LEFT (port, +90), -1 = RIGHT (starboard, -90), 0 = unlocked
    private float lockRemaining, flipCooldown, reevalCooldown, flipShieldUntil, breakawayUntil;
    private float survivalUntil, approachSideCooldown;

    ORA_broadsideTactics(ShipAPI ship, ORA_broadsideManeuver maneuver, ORA_aiTelemetry telemetry) {
        this.ship = ship;
        this.maneuver = maneuver;
        this.telemetry = telemetry;
    }

    int getLockedSide() { return lockedSide; }
    int getApproachSide() { return approachSide; }
    boolean isBreakawayActive() { return breakawayActive; }
    float getFlipShieldUntil() { return flipShieldUntil; }
    void clearSysCooldown() { sysCooldownActive = false; }

    void tickTimers(float amount) {
        if (lockRemaining > 0f) lockRemaining = Math.max(0f, lockRemaining - amount);
        if (flipCooldown > 0f) flipCooldown = Math.max(0f, flipCooldown - amount);
        if (reevalCooldown > 0f) reevalCooldown = Math.max(0f, reevalCooldown - amount);
        if (approachSideCooldown > 0f) approachSideCooldown = Math.max(0f, approachSideCooldown - amount);
    }

    void resetTransientState(ShipwideAIFlags curFlags) {
        clearEscapeSidetrack(curFlags);
        engagedCommitted = false; breakawayActive = false; survivalActive = false; sysCooldownActive = false;
        lockedSide = 0; approachSide = 0;
        lockRemaining = 0f; flipCooldown = 0f; reevalCooldown = 0f;
        flipShieldUntil = 0f; breakawayUntil = 0f; survivalUntil = 0f; approachSideCooldown = 0f;
        lastLockedTarget = null;
    }

    // Flat priority evaluation: YIELD -> BREAKAWAY -> SYS_ACTIVE -> SURVIVAL_OR_CD -> CROSSING -> CARRIER -> APPROACH_OR_ENGAGE
    void evaluateTactics(Blackboard b, boolean recovering) {
        b.crossingActive = false;
        b.crossingViaWaypoint = false;
        b.closingCoachActive = false;
        b.crossingAngle = Float.NaN;
        if (recovering) {
            runYieldCleanup(b);
            return;
        }
        if (b.overwhelmed || (breakawayActive && b.now < breakawayUntil && b.threatRatio >= 0.90f)) {
            runBreakaway(b);
            return;
        }
        if (breakawayActive) {
            telemetry.logBreakawayEnd(b.engine, null, b.totalThreat, true, b.fluxLevel, ship.getHullLevel());
            lockRemaining = Math.max(lockRemaining, 1.5f);
            breakawayActive = false;
            breakawayUntil = 0f;
            clearEscapeSidetrack(b.flags);
        }
        if (tryActiveSystemCommit(b) || trySurvivalOrCooldown(b)) return;
        if (tryWaypointTransit(b)) return;
        if (b.isCarrier) {
            runCarrierStandoff(b);
            return;
        }
        runApproachOrEngage(b);
    }

    void runYieldCleanup(Blackboard b) {
        if (breakawayActive) telemetry.logBreakawayEnd(b.engine, "recovering", 0f, false, b.fluxLevel, ship.getHullLevel());
        telemetry.setActiveBranch("YIELD");
        lockRemaining = 0f;
        breakawayActive = false; breakawayUntil = 0f;
        survivalActive = false; survivalUntil = 0f; sysCooldownActive = false;
        b.crossingActive = false; b.crossingViaWaypoint = false; b.closingCoachActive = false;
        b.crossingAngle = Float.NaN;
        disengageBroadside(b, true);
        ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
    }

    void applyNonBroadsiderSolidCommitAndCooldown(Blackboard b) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || !"ora_solid".equals(sys.getId())) {
            sysCooldownActive = false;
            telemetry.setActiveBranch("NATIVE");
            return;
        }
        if (isSolidSystemActive(sys)) {
            sysCooldownActive = false;
            if (!canCommitSolidSystem(b)) {
                telemetry.setActiveBranch("NATIVE");
                return;
            }
            telemetry.setActiveBranch("SYS_ACTIVE");
            applySolidActiveFlags(b);
            return;
        }
        if (shouldEnterSolidCooldown(b, sys)) {
            sysCooldownActive = true;
            telemetry.setActiveBranch("SYS_COOLDOWN");
            applyBackOffFlags(b, b.primaryTarget, 0.60f, (b.defensiveRange > 100f) ? b.defensiveRange * 1.05f : 0f, 0f, 0.75f);
            return;
        }
        sysCooldownActive = false;
        telemetry.setActiveBranch("NATIVE");
    }

    private void runBreakaway(Blackboard b) {
        survivalActive = false; survivalUntil = 0f; sysCooldownActive = false;
        telemetry.setActiveBranch("BREAKAWAY");
        engagedCommitted = false; approachSide = 0; maneuver.resetNudge();
        if (!breakawayActive) {
            breakawayActive = true; telemetry.recordBreakawayStart();
            breakawayUntil = b.now + BREAKAWAY_MIN_COMMIT_SECONDS;
            telemetry.logBreakawayStart(b.engine, b.totalThreat, b.threatenedQuadrants, b.escapeAngle, b.fluxLevel, b.leftArmor, b.rightArmor);
            forceReevalIfReady(b);
        } else if (b.overwhelmed) {
            breakawayUntil = Math.max(breakawayUntil, b.now + 1.0f);
        }
        ShipAPI sTgt = (b.biggestThreat != null) ? b.biggestThreat : b.primaryTarget;
        switchSideIfAllowed(b, ORA_broadsideManeuver.pickFreshFlankForTarget(b,
                (b.biggestThreat != null) ? b.biggestThreatBearing : b.targetRelBearing), 2.0f, "breakaway", false);
        if (lockedSide != 0) lastLockedTarget = b.primaryTarget;
        float sAng = (sTgt != null) ? VectorUtils.getAngle(ship.getLocation(), sTgt.getLocation()) : b.angleToTarget;
        float sDist = (sTgt != null) ? MathUtils.getDistance(ship, sTgt) : b.targetDist;
        float defEnv = Math.max(1800f, Math.max(b.defensiveRange, b.maxOffensiveRange) + 450f);
        setBroadsidePosture(b, lockedSide, sTgt, sDist, defEnv, defEnv, sAng);
        applyBackOffFlags(b, sTgt, FLAG_DURATION, Math.max(1200f, b.defensiveRange * 1.35f), 0.50f, 0.72f);
        setEscapeSidetrack(b);
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.RUN_QUICKLY, FLAG_DURATION);
        b.flags.setFlag(AIFlags.NEEDS_HELP, 1.50f);
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
    }

    private boolean tryActiveSystemCommit(Blackboard b) {
        if (!isSolidSystemActive(ship.getSystem()) || !canCommitSolidSystem(b)) return false;
        survivalActive = false; survivalUntil = 0f; sysCooldownActive = false;
        clearEscapeSidetrack(b.flags);
        telemetry.setActiveBranch("SYS_ACTIVE");
        engagedCommitted = true;
        if (lockedSide == 0) {
            lockedSide = b.desiredSide;
            ORA_broadsideWeaponEval.syncActiveEffectiveRange(b, lockedSide);
            lockRemaining = HYSTERESIS_SECONDS;
        }
        lastLockedTarget = b.primaryTarget;
        float env = b.maxOffensiveRange + 650f;
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, env, env, b.angleToTarget);
        applySolidActiveFlags(b);
        return true;
    }

    private boolean trySurvivalOrCooldown(Blackboard b) {
        float minArmor = Math.min(b.leftArmor, b.rightArmor);
        float shBonus = Math.max(0f, 1.0f - b.shieldDmgMult) * 0.25f, armAdj = (b.armorDmgMult <= 0.80f) ? 0.08f : 0f;
        float survFlux = Math.max(0.42f, Math.min(0.72f, 0.55f + b.captainAgg * 0.08f + b.hardFluxDiss * 0.20f + shBonus));
        float survHard = Math.max(0.42f, Math.min(0.72f, 0.55f + b.captainAgg * 0.08f + b.hardFluxDiss * 0.30f + shBonus));
        float highFlux = Math.min(0.88f, 0.80f + b.hardFluxDiss * 0.15f);

        float survHyst = survivalActive ? 0.08f : 0f;
        float effSurvFlux = Math.max(0.30f, survFlux - survHyst);
        float effSurvHard = Math.max(0.30f, survHard - survHyst);
        float effHighFlux = Math.max(0.65f, highFlux - survHyst);

        boolean heavyDps = isHeavyDps(b, effSurvFlux, 0.55f - armAdj, true, effSurvHard * 0.85f);
        boolean crossfire = b.inCrossfire && (b.fluxLevel > effSurvFlux || minArmor < Math.max(0.32f, 0.45f - armAdj));
        boolean hardFlux = b.fluxLevel > effHighFlux && b.hardFluxLevel > effSurvHard;
        boolean holdSurvival = survivalActive && b.now < survivalUntil;

        float turnLead = computeTurnLead();
        float exitRange = computeExitRange(b, b.desiredEngageRange, computeEnterRange(b, b.desiredEngageRange, turnLead));

        if (heavyDps || crossfire || hardFlux || holdSurvival) {
            if (!survivalActive) {
                survivalActive = true;
                survivalUntil = b.now + SURVIVAL_MIN_HOLD_SECONDS;
            }
            sysCooldownActive = false;
            telemetry.setActiveBranch("SURVIVAL");
            if (b.primaryTarget == null || (exitRange > 0f && b.targetDist > exitRange)) engagedCommitted = false;

            boolean faceBiggest = b.biggestThreat != null && b.primaryTarget != null && b.biggestThreat != b.primaryTarget
                    && Math.abs(MathUtils.getShortestRotation(b.biggestThreatBearing, b.targetRelBearing)) > 90f;
            ShipAPI sTgt = faceBiggest ? b.biggestThreat : b.primaryTarget;
            int newSide = faceBiggest
                    ? ORA_broadsideManeuver.pickFreshFlankForTarget(b, b.biggestThreatBearing)
                    : ORA_broadsideManeuver.pickDefensiveSide(b);
            if (lockedSide == 0 || !b.inCrossfire || ORA_broadsideManeuver.isFlipCrossfireSafe(b, newSide)) {
                switchSideIfAllowed(b, newSide, 2.0f, "survival", true);
            }
            if (lockedSide != 0) lastLockedTarget = b.primaryTarget;
            float sAng = (sTgt != null && ship.getLocation() != null && sTgt.getLocation() != null)
                    ? VectorUtils.getAngle(ship.getLocation(), sTgt.getLocation()) : b.angleToTarget;
            float sDist = (sTgt != null) ? MathUtils.getDistance(ship, sTgt) : b.targetDist;
            float defEnv = Math.max(1800f, Math.max(b.defensiveRange, b.maxOffensiveRange) + 450f);
            setBroadsidePosture(b, lockedSide, sTgt, sDist, defEnv, defEnv, sAng);
            applyBackOffFlags(b, sTgt, FLAG_DURATION,
                    (b.defensiveRange > 100f) ? Math.max(1100f, b.defensiveRange * 1.15f) : 0f, 0.45f, 0.75f);
            if (b.inCrossfire) setEscapeSidetrack(b);
            else clearEscapeSidetrack(b.flags);
            return true;
        }
        survivalActive = false;
        survivalUntil = 0f;

        if (shouldEnterSolidCooldown(b, ship.getSystem())) {
            sysCooldownActive = true;
            telemetry.setActiveBranch("SYS_COOLDOWN");
            if (exitRange > 0f && b.targetDist > exitRange) engagedCommitted = false;
            updateLockWithFlipCheck(b, 2.5f, true);
            if (lockedSide != 0) lastLockedTarget = b.primaryTarget;
            float defEnv = Math.max(1800f, b.maxOffensiveRange + 450f);
            setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, defEnv, defEnv, b.angleToTarget);
            applyBackOffFlags(b, b.primaryTarget, 0.60f, (b.defensiveRange > 100f) ? b.defensiveRange * 1.05f : 0f, 0f, 0.75f);
            syncCrossfireEscape(b);
            return true;
        }
        sysCooldownActive = false;
        return false;
    }

    private boolean isWaypointPressure(Blackboard b) {
        return b.inCrossfire || b.threatRatio >= 1.15f || isHeavyDps(b, 0.45f, 0.55f, false, 1f)
                || b.fluxLevel >= 0.55f || b.hardFluxLevel >= 0.35f || getActiveFlankArmor(b) < 0.55f;
    }

    private boolean tryWaypointTransit(Blackboard b) {
        float desired = b.desiredEngageRange;
        float waypointBreakDist = Math.max(800f, (desired > 0f ? desired : b.maxOffensiveRange) * 0.85f);
        if (!b.hasTransit || Float.isNaN(b.moveDestAngle) || isWaypointPressure(b)
                || (b.primaryTarget != null && b.targetDist <= waypointBreakDist)) {
            return false;
        }
        telemetry.setActiveBranch("CROSSING");
        disengageBroadside(b, true);
        enterWaypointCrossing(b);
        return true;
    }

    private void runCarrierStandoff(Blackboard b) {
        telemetry.setActiveBranch("CARRIER");
        float turnRef = Math.max(b.effectiveBroadsideRange, b.projectedNonLrmRange);
        if (turnRef <= 0f) turnRef = Math.max(b.maxOffensiveRange, b.projectedMissileRange);
        if (turnRef <= 0f) turnRef = Math.max(b.defensiveRange, b.maxMissileEngageRange);

        float standoff = (b.captainAgg >= 0.5f) ? CARRIER_DESIRED_STANDOFF * 0.78f
                : (b.captainAgg < -0.2f ? CARRIER_DESIRED_STANDOFF * 1.12f : CARRIER_DESIRED_STANDOFF);
        float kiteRef = Math.max(standoff, b.defensiveRange > 0f ? b.defensiveRange : turnRef);
        if (b.projectedNonLrmRange > 0f && kiteRef > b.projectedNonLrmRange) {
            kiteRef = Math.min(kiteRef, Math.max(b.captainAgg >= 0.5f ? 750f : 950f, b.projectedNonLrmRange));
        }
        boolean alreadyBackingOff = b.flags.hasFlag(AIFlags.BACKING_OFF);
        float kiteTrig = Math.min(kiteRef * (alreadyBackingOff ? 0.72f : 0.65f), 1150f);

        if (b.captainAgg >= 0.5f || (b.primaryTarget != null && turnRef > 0f
                && b.targetDist > Math.max(turnRef * 0.95f, kiteTrig * 1.15f) && b.fluxLevel < 0.45f)) {
            b.flags.unsetFlag(AIFlags.DO_NOT_PURSUE);
        } else {
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
        float enterEnv = turnRef + 350f, exitEnv = turnRef + 550f;
        if (b.primaryTarget == null || turnRef <= 0f || b.targetDist > (engagedCommitted ? exitEnv : enterEnv)) {
            disengageBroadside(b, false);
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return;
        }
        engagedCommitted = true;
        if (!tryAdoptOppositeFlankOnTargetSwitch(b)) {
            updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, true);
        }
        if (lockedSide != 0) lastLockedTarget = b.primaryTarget;
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, exitEnv, exitEnv, b.angleToTarget);

        float kiteFluxThresh = alreadyBackingOff ? 0.22f : 0.30f;
        if (b.targetDist < kiteTrig && (b.fluxLevel > kiteFluxThresh || b.targetDist < Math.min(kiteRef * 0.55f, 900f))) {
            if (b.fluxLevel > 0.65f) applyBackOffFlags(b, b.primaryTarget, FLAG_DURATION, kiteRef * 0.95f, 0f, 1.0f);
            else ORA_broadsideManeuver.applyClampedBackOff(b.flags, ship, b.primaryTarget, kiteRef, 0.68f, 0.90f, FLAG_DURATION);
        } else {
            b.flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
            b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        }
        syncCrossfireEscape(b);
    }

    private void runApproachOrEngage(Blackboard b) {
        boolean hasWeapons = b.portAvailablePower > 0.1f || b.stbdAvailablePower > 0.1f;
        float desired = b.desiredEngageRange;
        float turnLead = computeTurnLead();
        float enterRange = computeEnterRange(b, desired, turnLead);
        float exitRange = computeExitRange(b, desired, enterRange);
        boolean waypointPressure = isWaypointPressure(b);

        if (b.primaryTarget == null || !hasWeapons || enterRange <= 0f) {
            telemetry.setActiveBranch("APPROACH");
            disengageBroadside(b, true);
            if (b.hasDest && !Float.isNaN(b.moveDestAngle) && !waypointPressure) enterWaypointCrossing(b);
            else ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return;
        }

        // Hysteresis with short-range cigar-hull turn-time floor
        boolean jetsBursting = ship.getSystem() != null && "ora_attitude".equals(ship.getSystem().getId()) && ship.getSystem().isOn();
        float effectiveEnter = (jetsBursting && desired > 0f)
                ? Math.max(desired * 1.08f, Math.min(enterRange, 450f)) : enterRange;
        if (!engagedCommitted && b.targetDist <= effectiveEnter) engagedCommitted = true;
        else if (engagedCommitted && b.targetDist > exitRange) engagedCommitted = false;

        if (!engagedCommitted) {
            runApproachPhase(b, waypointPressure);
            return;
        }

        if (lockedSide == 0 && approachSide != 0) {
            lockedSide = (b.primaryTarget == lastLockedTarget) ? approachSide : b.desiredSide;
            ORA_broadsideWeaponEval.syncActiveEffectiveRange(b, lockedSide);
            lockRemaining = HYSTERESIS_SECONDS;
            lastLockedTarget = b.primaryTarget;
        }
        approachSide = 0;

        boolean adoptedOpposite = tryAdoptOppositeFlankOnTargetSwitch(b);
        if (!adoptedOpposite && lockedSide != 0 && b.desiredSide != 0 && b.desiredSide != lockedSide
                && ORA_broadsideManeuver.shouldBreakLockForFlip(ship, b, lockedSide, flipCooldown)
                && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            telemetry.setActiveBranch("FLANK_FLIP");
            commitFlankSwitch(b, b.desiredSide, HYSTERESIS_SECONDS, null, true, true);
        } else {
            telemetry.setActiveBranch("ENGAGE");
            if (!adoptedOpposite) updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, false);
        }
        if (lockedSide != 0) lastLockedTarget = b.primaryTarget;

        float liveEnter = computeEnterRange(b, b.desiredEngageRange, turnLead);
        float liveExit = computeExitRange(b, b.desiredEngageRange, liveEnter);
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, liveExit, liveExit, b.angleToTarget);
        applyClosingCoach(b);
        if (ship.isCapital() && b.primaryTarget.isFrigate() && b.targetDist > b.effectiveBroadsideRange * 0.85f) {
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
        syncCrossfireEscape(b);
    }

    private void runApproachPhase(Blackboard b, boolean waypointPressure) {
        telemetry.setActiveBranch("APPROACH");
        lockedSide = 0; flipShieldUntil = 0f;
        maneuver.resetNudge(); ship.removeCustomData(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        if (b.hasDest && !Float.isNaN(b.moveDestAngle) && !waypointPressure) {
            approachSide = 0;
            clearEscapeSidetrack(b.flags);
            enterWaypointCrossing(b);
            return;
        }
        boolean capVsFrig = ship.isCapital() && b.primaryTarget.isFrigate() && !b.hasDest;
        boolean cautiousHold = b.captainAgg < -0.2f && !b.hasDest;
        boolean hasAttitudeSys = ship.getSystem() != null && "ora_attitude".equals(ship.getSystem().getId());

        if (approachSide == 0 || b.primaryTarget != lastLockedTarget) {
            approachSide = b.desiredSide;
            lastLockedTarget = b.primaryTarget;
            approachSideCooldown = 2.0f;
        } else if (approachSide != b.desiredSide && approachSideCooldown <= 0f) {
            float activeCore = (approachSide > 0) ? b.leftCoreScore : b.rightCoreScore;
            float otherCore = (approachSide > 0) ? b.rightCoreScore : b.leftCoreScore;
            if ((otherCore - activeCore) >= 0.30f) {
                approachSide = b.desiredSide;
                approachSideCooldown = 2.0f;
            }
        }
        if ((!capVsFrig && !cautiousHold) || hasAttitudeSys) {
            b.crossingActive = true;
            b.crossingViaWaypoint = false;
            b.crossingAngle = resolveLiveCrossingAngle(ship, b);
        }
        b.flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        ORA_broadsideManeuver.applyBroadsideFlags(b.flags, approachSide, b.primaryTarget,
                b.targetDist, Float.MAX_VALUE, 0f, b.angleToTarget, false);
        applyClosingCoach(b);
        syncCrossfireEscape(b);
    }

    private boolean tryAdoptOppositeFlankOnTargetSwitch(Blackboard b) {
        if (lockedSide == 0 || b.primaryTarget == null || b.primaryTarget == lastLockedTarget) return false;
        lastLockedTarget = b.primaryTarget;
        float oppBrg = -b.targetRelBearing * lockedSide;
        float oppArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        float curAvail = (lockedSide > 0) ? b.portAvailablePower : b.stbdAvailablePower;
        float oppAvail = (lockedSide > 0) ? b.stbdAvailablePower : b.portAvailablePower;
        if (oppBrg >= 45f && oppArmor >= 0.45f && oppAvail >= curAvail * 0.65f) {
            lockedSide = -lockedSide;
            ORA_broadsideWeaponEval.syncActiveEffectiveRange(b, lockedSide);
            lockRemaining = HYSTERESIS_SECONDS;
            return true;
        }
        return false;
    }

    private void applyClosingCoach(Blackboard b) {
        b.closingCoachActive = false;
        ShipSystemAPI sys = ship.getSystem();
        boolean fortressOn = sys != null && "ora_fortressshield".equals(sys.getId()) && sys.isOn();
        if (b.isCarrier || b.hasTransit || b.hasDest || b.captainAgg < -0.2f || fortressOn
                || b.primaryTarget == null || b.effectiveBroadsideRange <= 0f || b.desiredEngageRange <= 0f
                || (ship.isCapital() && b.primaryTarget.isFrigate())
                || b.inCrossfire || b.overwhelmed || breakawayActive || b.threatRatio >= 1.10f
                || b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY) || b.flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || isHeavyDps(b, 0.42f, 0.50f, false, 1f)
                || b.fluxLevel >= (0.52f + b.captainAgg * 0.10f)
                || b.hardFluxLevel >= (0.36f + b.captainAgg * 0.08f)
                || getActiveFlankArmor(b) < 0.45f) {
            b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
            return;
        }

        float maxCenterRange = b.desiredEngageRange * 0.94f
                + ship.getCollisionRadius() + b.primaryTarget.getCollisionRadius();
        if (b.targetDist > b.desiredEngageRange * 1.10f) {
            b.closingCoachActive = true;
            b.flags.unsetFlag(AIFlags.MAINTAINING_STRIKE_RANGE);
            b.flags.unsetFlag(AIFlags.DO_NOT_PURSUE);
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.BACK_OFF_MAX_RANGE, FLAG_DURATION, Float.valueOf(maxCenterRange));
        } else if (engagedCommitted) {
            b.flags.unsetFlag(AIFlags.MAINTAINING_STRIKE_RANGE);
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.BACK_OFF_MAX_RANGE, FLAG_DURATION, Float.valueOf(maxCenterRange));
        } else {
            b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        }
    }

    // --- Shared Solid Commit, Flank Lock & Flag Helpers ---

    private boolean isSolidSystemActive(ShipSystemAPI sys) {
        if (sys == null || !"ora_solid".equals(sys.getId())) return false;
        SystemState st = sys.getState();
        return st == SystemState.IN || st == SystemState.ACTIVE;
    }

    private boolean canCommitSolidSystem(Blackboard b) {
        float engR = b.maxOffensiveRange;
        if (b.primaryTarget == null || engR <= 0f || b.targetDist > engR + 650f) return false;
        float maxHard = ORA_combatAIUtil.computeSolidMaxHardFlux(
                ship, b.hardFluxDiss, b.shieldDmgMult, b.isAICore, b.captainAgg, b.threatRatio);
        float commitMaxHard = Math.min(0.82f, maxHard + 0.08f);
        return b.fluxLevel < 0.86f && b.hardFluxLevel < commitMaxHard
                && !(b.captainAgg < -0.2f && b.fluxLevel > 0.66f)
                && getActiveFlankArmor(b) >= 0.45f && !b.inCrossfire
                && !b.flags.hasFlag(AIFlags.RUN_QUICKLY);
    }

    private void applySolidActiveFlags(Blackboard b) {
        b.flags.unsetFlag(AIFlags.BACK_OFF);
        b.flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.DO_NOT_BACK_OFF, 0.50f);
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.DO_NOT_VENT, 0.50f);
        if (b.fluxLevel < Math.max(0.75f, getKeepShieldsCutoff(b))
                && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.KEEP_SHIELDS_ON, 0.45f);
        }
    }

    private boolean shouldEnterSolidCooldown(Blackboard b, ShipSystemAPI sys) {
        if (sys == null || !"ora_solid".equals(sys.getId()) || !sys.isCoolingDown() || sys.getCooldownRemaining() <= 2.0f) {
            return false;
        }
        float cdHard = Math.max(0.48f, Math.min(0.74f, 0.58f + b.hardFluxDiss * 0.30f + b.captainAgg * 0.06f));
        float effCdHard = sysCooldownActive ? Math.max(0.36f, cdHard - 0.08f) : cdHard;
        return b.hardFluxLevel > effCdHard && b.primaryTarget != null
                && b.maxOffensiveRange > 0f && b.targetDist <= b.maxOffensiveRange + 650f;
    }

    private void disengageBroadside(Blackboard b, boolean clearApproach) {
        lockedSide = 0;
        if (clearApproach) approachSide = 0;
        engagedCommitted = false;
        flipShieldUntil = 0f;
        lastLockedTarget = null;
        maneuver.resetNudge();
        ship.removeCustomData(ORA_broadsideShipAI.FLANK_FLIP_KEY);
        clearEscapeSidetrack(b.flags);
    }

    private void enterWaypointCrossing(Blackboard b) {
        b.crossingActive = true;
        b.crossingViaWaypoint = true;
        b.crossingAngle = b.moveDestAngle;
        ORA_broadsideManeuver.applyCrossingFlags(b.flags, b.crossingAngle);
    }

    private void syncCrossfireEscape(Blackboard b) {
        if (b.inCrossfire && b.threatRatio >= 1.15f) setEscapeSidetrack(b);
        else clearEscapeSidetrack(b.flags);
    }

    private boolean isHeavyDps(Blackboard b, float fluxThresh, float armorThresh, boolean allowHardThreatFallback, float hardThresh) {
        if (b.fluxLevel <= fluxThresh) return false;
        if (b.fluxRiseRate >= 0.14f) return true;
        if (!b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) || ship.getSinceLastDamageTaken() >= 0.60f) return false;
        return getActiveFlankArmor(b) < armorThresh
                || (allowHardThreatFallback && b.hardFluxLevel > hardThresh && b.threatRatio >= 1.15f);
    }

    private void updateLockWithFlipCheck(Blackboard b, float defaultLockDur, boolean allowBreak) {
        if (lockedSide == 0) {
            lockedSide = b.desiredSide; ORA_broadsideWeaponEval.syncActiveEffectiveRange(b, lockedSide);
            lockRemaining = defaultLockDur;
            lastLockedTarget = b.primaryTarget;
        } else if (lockRemaining <= 0f) {
            if (b.desiredSide != 0 && b.desiredSide != lockedSide
                    && ORA_broadsideManeuver.shouldAllowTimedFlip(ship, b, lockedSide, flipCooldown)
                    && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
                commitFlankSwitch(b, b.desiredSide, defaultLockDur, null, true, false);
            } else {
                lockRemaining = 1.5f;
            }
        } else if (allowBreak && b.desiredSide != 0 && b.desiredSide != lockedSide
                && ORA_broadsideManeuver.shouldBreakLockForFlip(ship, b, lockedSide, flipCooldown)
                && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            commitFlankSwitch(b, b.desiredSide, HYSTERESIS_SECONDS, null, true, true);
        }
    }

    private void switchSideIfAllowed(Blackboard b, int newSide, float lockDur, String reason, boolean urgent) {
        if (newSide == 0 || lockedSide == newSide) return;
        if (lockedSide == 0 || (ship.getHullLevel() >= 0.25f
                && (flipCooldown <= 0f || ORA_broadsideManeuver.isEmergencyArmorCollapse(b, lockedSide)))) {
            commitFlankSwitch(b, newSide, lockDur, reason, false, urgent);
        }
    }

    private void commitFlankSwitch(Blackboard b, int newSide, float lockDur, String reason, boolean hasPwr, boolean urgent) {
        int oldSide = lockedSide;
        lockedSide = newSide; ORA_broadsideWeaponEval.syncActiveEffectiveRange(b, lockedSide); lockRemaining = lockDur;
        if (oldSide == 0 || oldSide == lockedSide) return;
        float yawToNew = Math.abs(MathUtils.getShortestRotation(newSide * 90f, b.targetRelBearing));
        if (yawToNew > 55f) {
            telemetry.recordFlankFlipRequested(oldSide, lockedSide, b.now);
            telemetry.logFlankFlip(b.engine, oldSide, lockedSide, reason, b.leftArmor, b.rightArmor,
                    hasPwr ? b.portAvailablePower : 0f, hasPwr ? b.stbdAvailablePower : 0f, hasPwr, b.fluxLevel);
            flipCooldown = FLIP_COOLDOWN_SECONDS;
            if (b.fluxLevel < getKeepShieldsCutoff(b) && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
                ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.KEEP_SHIELDS_ON, 0.85f);
                flipShieldUntil = b.now + 1.00f;
            }
            ship.setCustomData(ORA_broadsideShipAI.FLANK_FLIP_KEY, b.now + FLIP_BOOST_DURATION);
        }
        if (urgent) forceReevalIfReady(b);
    }

    private void setBroadsidePosture(Blackboard b, int side, ShipAPI target, float dist, float prefEnv, float faceEnv, float angle) {
        b.facingTarget = target; b.preferEnvelope = prefEnv; b.facingEnvelope = faceEnv;
        boolean allowFacingOverride = b.hasDest || b.flags.hasFlag(AIFlags.MOVEMENT_DEST)
                || b.flags.hasFlag(AIFlags.ESCORT_OTHER_SHIP);
        ORA_broadsideManeuver.applyBroadsideFlags(b.flags, side, target, dist, prefEnv, faceEnv, angle, allowFacingOverride);
    }

    private void applyBackOffFlags(Blackboard b, ShipAPI refTarget, float dur, float minEdgeRange, float shieldDur, float hardCutoff) {
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.BACK_OFF, dur);
        if (minEdgeRange > 0f) {
            float pad = (refTarget != null) ? (ship.getCollisionRadius() + refTarget.getCollisionRadius()) : 0f;
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.BACK_OFF_MIN_RANGE, dur, Float.valueOf(minEdgeRange + pad));
        } else {
            b.flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        }
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        if (shieldDur > 0f && b.fluxLevel < getKeepShieldsCutoff(b)
                && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.KEEP_SHIELDS_ON, shieldDur);
        }
        if (b.hardFluxLevel > hardCutoff || b.fluxLevel > 0.85f) b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.50f);
    }

    private void setEscapeSidetrack(Blackboard b) {
        if (b.hasDest || ship.getLocation() == null) {
            clearEscapeSidetrack(b.flags);
            return;
        }
        double rad = Math.toRadians(b.escapeAngle);
        float ex = ship.getLocation().x + (float) Math.cos(rad) * 1500f;
        float ey = ship.getLocation().y + (float) Math.sin(rad) * 1500f;
        if (b.engine != null && b.engine.getMapWidth() > 2000f && b.engine.getMapHeight() > 2000f) {
            float hw = b.engine.getMapWidth() * 0.5f - 300f;
            float hh = b.engine.getMapHeight() * 0.5f - 300f;
            ex = Math.max(-hw, Math.min(hw, ex));
            ey = Math.max(-hh, Math.min(hh, ey));
        }
        escapeDest.set(ex, ey);
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.MOVEMENT_DEST_WHILE_SIDETRACKED, 1.5f, escapeDest);
        weSetEscapeSidetrack = true;
    }

    private void clearEscapeSidetrack(ShipwideAIFlags flags) {
        if (weSetEscapeSidetrack) {
            if (flags != null) flags.unsetFlag(AIFlags.MOVEMENT_DEST_WHILE_SIDETRACKED);
            weSetEscapeSidetrack = false;
        }
    }

    private float getActiveFlankArmor(Blackboard b) {
        return (lockedSide > 0) ? b.leftArmor : (lockedSide < 0 ? b.rightArmor : Math.max(b.leftArmor, b.rightArmor));
    }

    private float computeTurnLead() { return Math.min(350f, ship.getMaxSpeed() * 1.6f); }

    private float computeEnterRange(Blackboard b, float desired, float turnLead) {
        return (desired > 0f) ? Math.max(desired * 1.28f, desired + turnLead) : (b.maxOffensiveRange * 1.05f);
    }

    private float computeExitRange(Blackboard b, float desired, float enterRange) {
        return (desired > 0f) ? Math.max(enterRange + 180f, desired * 1.48f) : (b.maxOffensiveRange * 1.25f);
    }

    private void forceReevalIfReady(Blackboard b) {
        if (reevalCooldown <= 0f && b.ai != null) { reevalCooldown = REEVAL_COOLDOWN; b.ai.forceCircumstanceEvaluation(); }
    }

    static float resolveLiveCrossingAngle(ShipAPI ship, Blackboard b) {
        if (b.crossingViaWaypoint) return b.hasDest ? b.moveDestAngle : Float.NaN;
        if (ORA_combatAIUtil.isLiveShip(b.primaryTarget) && ship.getLocation() != null && b.primaryTarget.getLocation() != null) {
            return VectorUtils.getAngle(ship.getLocation(), b.primaryTarget.getLocation());
        }
        return Float.NaN;
    }

    static float getKeepShieldsCutoff(Blackboard b) {
        return Math.min(0.80f, 0.72f + Math.max(0f, 1.0f - b.shieldDmgMult) * 0.40f + b.hardFluxDiss * 0.25f);
    }
}
