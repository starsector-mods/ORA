package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.characters.PersonalityAPI;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import data.shipsystems.scripts.ai.ORA_solidAI;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Zero-allocation broadside tactics + missile fire discipline coordinator attached per ORA ship
 * via engine.getCustomData(). Coaches native BasicShipAI directly via ShipwideAIFlags.
 */
public class ORA_broadsideShipAI {

    public static boolean TELEMETRY_ENABLED = false;
    public static final float WAYPOINT_HOLD_RADIUS = 500f;
    public static final float WAYPOINT_TRANSIT_MIN_DIST = 900f;
    public static final String FLANK_FLIP_KEY = "ORA_broadside_flank_flip_until";

    private static final String STATE_PREFIX = "ORA_broadside_bt_";
    private static final float HYSTERESIS_SECONDS = 10.0f, FLIP_COOLDOWN_SECONDS = 6.0f;
    private static final float FLAG_DURATION = ORA_broadsideManeuver.FLAG_DURATION;
    private static final float FLIP_BOOST_DURATION = 2.5f, REEVAL_COOLDOWN = 2.5f;
    private static final float BREAKAWAY_MIN_COMMIT_SECONDS = 2.5f, CARRIER_DESIRED_STANDOFF = 1100f;

    static final class Blackboard {
        CombatEngineAPI engine;
        ShipAIPlugin ai;
        ShipwideAIFlags flags;
        ShipAPI primaryTarget, biggestThreat, facingTarget;
        boolean isBroadsider, isCarrier, shieldsOff, inCrossfire, overwhelmed;
        boolean portMostlyEnergy, stbdMostlyEnergy, isAICore;
        boolean hasTransit, hasDest, crossingActive, crossingViaWaypoint;
        float captainAgg, energyFluxBonusMag, hardFluxDiss, shieldDmgMult = 1f, armorDmgMult = 1f;
        float now, fluxLevel, hardFluxLevel, maxOffensiveRange, effectiveBroadsideRange, desiredEngageRange;
        float portEffectiveRange, stbdEffectiveRange, defensiveRange;
        float maxMissileEngageRange, projectedMissileRange, projectedNonLrmRange;
        float bowHardpointRange, bowHardpointAngle, targetDist, angleToTarget;
        float moveDestDist = Float.NaN, moveDestAngle = Float.NaN, crossingAngle = Float.NaN;
        float preferEnvelope, facingEnvelope, targetRelBearing, biggestThreatBearing;
        float portAvailablePower, stbdAvailablePower, portExclusivePower, stbdExclusivePower, sharedPower;
        float leftArmor = 1f, rightArmor = 1f;
        float leftThreat, rightThreat, bowThreat, sternThreat, totalThreat, threatRatio, escapeAngle;
        int threatenedQuadrants, desiredSide;
        float leftCoreScore, rightCoreScore;
    }

    private final ShipAPI ship;
    private final IntervalUtil evalTimer = new IntervalUtil(0.20f, 0.30f);
    private final Blackboard bb = new Blackboard();
    private final ORA_broadsideManeuver maneuver;
    private final ORA_missileDiscipline missileDiscipline;
    private final ORA_aiTelemetry telemetry;

    private ShipAIPlugin configuredAI;
    private boolean blackboardInitialized, aiControlActive, engagedCommitted, breakawayActive;
    private int lockedSide = 0; // +1 = LEFT (port, +90), -1 = RIGHT (starboard, -90), 0 = unlocked
    private float lockRemaining, flipCooldown, reevalCooldown, flipShieldUntil, breakawayUntil;

    private ORA_broadsideShipAI(CombatEngineAPI engine, ShipAPI ship) {
        this.ship = ship;
        this.maneuver = new ORA_broadsideManeuver(ship);
        this.missileDiscipline = ORA_missileDiscipline.getForShip(engine, ship);
        this.telemetry = new ORA_aiTelemetry(ship);
    }

    private static ORA_broadsideShipAI getController(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) return null;
        Object o = engine.getCustomData().get(STATE_PREFIX + ship.getId());
        return (o instanceof ORA_broadsideShipAI) ? (ORA_broadsideShipAI) o : null;
    }

    public static float getBroadsideGunRange(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        if (c != null && c.bb.effectiveBroadsideRange > 0f) return c.bb.effectiveBroadsideRange;
        return ship != null ? ORA_broadsideManeuver.getMaxGunRange(ship, true, null) : 1000f;
    }

    public static boolean isInCrossfire(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return c != null && (c.bb.inCrossfire || c.bb.overwhelmed || c.breakawayActive);
    }

    public static boolean isInCrossfire(ShipAPI ship) { return isInCrossfire(Global.getCombatEngine(), ship); }
    public static boolean isAICoreCaptain(ShipAPI ship) { return ship != null && ship.getCaptain() != null && ship.getCaptain().isAICore(); }
    public static float getThreatRatio(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return (c != null) ? c.bb.threatRatio : 0f;
    }
    public static boolean isUnderHeavyThreat(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return c != null && (c.bb.inCrossfire || c.bb.threatRatio >= 1.15f);
    }
    public static float getCrossingAngle(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return (c != null && c.bb.crossingActive) ? c.bb.crossingAngle : Float.NaN;
    }

    static String resolvePersonalityId(ShipAPI ship) {
        if (ship == null) return null;
        ShipAIPlugin ai = ship.getShipAI();
        if (ai != null && ai.getConfig() != null && ai.getConfig().personalityOverride != null
                && !ai.getConfig().personalityOverride.isEmpty()) return ai.getConfig().personalityOverride;
        PersonAPI cap = ship.getCaptain();
        PersonalityAPI p = (cap != null) ? cap.getPersonalityAPI() : null;
        return (p != null) ? p.getId() : null;
    }

    public static float getCaptainAggression(ShipAPI ship) {
        String id = resolvePersonalityId(ship);
        if (id == null) return 0.0f;
        switch (id) {
            case "timid": return -1.0f;
            case "cautious": return -0.5f;
            case "aggressive": return 0.5f;
            case "reckless":
            case "fearless": return 1.0f;
            default: return 0.0f;
        }
    }

    public static void advanceForShip(ShipAPI ship, float amount) {
        if (ship == null || ship.isFighter() || ship.isStation() || ship.isStationModule()) return;
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) return;
        String key = STATE_PREFIX + ship.getId();
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating()) {
            Object existing = engine.getCustomData().remove(key);
            if (existing instanceof ORA_broadsideShipAI) {
                ORA_broadsideShipAI c = (ORA_broadsideShipAI) existing;
                c.telemetry.logFinalSummary(engine, c.bb);
                c.resetTransientState();
            }
            ShipAIPlugin curAi = ship.getShipAI();
            if (curAi != null && curAi.getAIFlags() != null) ORA_broadsideManeuver.clearManeuverOverrides(curAi.getAIFlags());
            ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_missileDiscipline.removeShip(engine, ship);
            return;
        }
        ShipAIPlugin ai = ship.getShipAI();
        if (ai == null) {
            ORA_broadsideShipAI c = getController(engine, ship);
            if (c != null && c.aiControlActive) c.resetTransientState();
            ship.removeCustomData(FLANK_FLIP_KEY);
            return;
        }
        ORA_broadsideShipAI ctrl = getController(engine, ship);
        if (ctrl == null) {
            ctrl = new ORA_broadsideShipAI(engine, ship);
            engine.getCustomData().put(key, ctrl);
        }
        ctrl.aiControlActive = true;
        ctrl.advance(engine, ai, amount);
    }

    private void resetTransientState() {
        aiControlActive = false; engagedCommitted = false; breakawayActive = false;
        lockedSide = 0; lockRemaining = 0f; flipShieldUntil = 0f; breakawayUntil = 0f;
        bb.crossingActive = false; bb.crossingViaWaypoint = false; bb.crossingAngle = Float.NaN;
        bb.hasTransit = false; bb.hasDest = false; bb.moveDestDist = Float.NaN; bb.moveDestAngle = Float.NaN;
        maneuver.resetTransientState();
        if (missileDiscipline != null) missileDiscipline.restoreAutoToggledGroups();
        bb.primaryTarget = null; bb.biggestThreat = null; bb.facingTarget = null;
    }

    private void advance(CombatEngineAPI engine, ShipAIPlugin ai, float amount) {
        ShipwideAIFlags flags = ai.getAIFlags();
        if (flags == null) return;
        float now = engine.getTotalElapsedTime(false);
        boolean isBroadsider = ship.getVariant() != null && ship.getVariant().hasHullMod("ora_shield");
        if (isBroadsider) ensureAIConfig(ai, true);

        if (lockRemaining > 0f) lockRemaining = Math.max(0f, lockRemaining - amount);
        if (flipCooldown > 0f) flipCooldown = Math.max(0f, flipCooldown - amount);
        if (reevalCooldown > 0f) reevalCooldown = Math.max(0f, reevalCooldown - amount);

        boolean overloadedOrVenting = ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting();
        boolean recovering = ship.isRetreating() || overloadedOrVenting;

        evalTimer.advance(amount);
        if (!blackboardInitialized || evalTimer.intervalElapsed()) {
            blackboardInitialized = true;
            refreshBlackboard(engine, ai, flags, isBroadsider);
            if (isBroadsider) evaluateTactics(bb, recovering);
            else if (bb.bowHardpointRange > 0f) { ensureAIConfig(ai, false); applyBowHardpointFlags(bb, recovering); }
        } else if (isBroadsider && !recovering) {
            if (bb.crossingActive && !breakawayActive) {
                refreshLiveMoveDest(flags, bb);
                bb.crossingAngle = resolveLiveCrossingAngle(bb);
                ORA_broadsideManeuver.applyCrossingFlags(flags, bb.crossingAngle);
            } else if (lockedSide != 0) {
                ShipAPI fTgt = isLiveShip(bb.facingTarget) ? bb.facingTarget : bb.primaryTarget;
                float fAng = (fTgt != null) ? VectorUtils.getAngle(ship.getLocation(), fTgt.getLocation()) : bb.angleToTarget;
                float fDist = (fTgt != null) ? MathUtils.getDistance(ship, fTgt) : bb.targetDist;
                ORA_broadsideManeuver.applyBroadsideFlags(flags, lockedSide, fTgt, fDist, bb.preferEnvelope, bb.facingEnvelope, fAng);
                if (now < flipShieldUntil && bb.fluxLevel < getKeepShieldsCutoff(bb) && !flags.hasFlag(AIFlags.SAFE_VENT)) {
                    flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.35f);
                }
            }
        } else if (!isBroadsider && bb.bowHardpointRange > 0f) {
            applyBowHardpointFlags(bb, recovering);
        }

        if (isBroadsider && !recovering && !breakawayActive) {
            if (bb.crossingActive && !Float.isNaN(bb.crossingAngle)) {
                float stopDist = resolveCrossingStopDist(bb);
                maneuver.applyCrossingSteering(engine, flags, now, bb.crossingAngle, bb.primaryTarget, bb.fluxLevel, stopDist);
            } else if (lockedSide != 0) {
                ShipAPI steerTarget = isLiveShip(bb.facingTarget) ? bb.facingTarget : bb.primaryTarget;
                if (maneuver.applySoftBroadsideHeadingNudge(engine, flags, now, lockedSide, steerTarget, bb.facingEnvelope, bb.isCarrier)) {
                    telemetry.recordNudgeFrame();
                }
            }
        }
        if (missileDiscipline != null) missileDiscipline.enforce(engine, now, overloadedOrVenting, bb.primaryTarget, telemetry);
        if (TELEMETRY_ENABLED) {
            String br = telemetry.getActiveBranch();
            boolean backingOff = recovering || breakawayActive || flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                    || flags.hasFlag(AIFlags.RUN_QUICKLY) || "SURVIVAL".equals(br) || "SYS_COOLDOWN".equals(br);
            telemetry.recordFrame(bb, amount, lockedSide, breakawayActive, backingOff, missileDiscipline);
        }
    }

    private void ensureAIConfig(ShipAIPlugin ai, boolean isBroadsider) {
        if (configuredAI == ai) return;
        configuredAI = ai;
        ShipAIConfig cfg = ai.getConfig();
        if (cfg == null) return;
        if (getCaptainAggression(ship) >= 0f && !(ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER))) {
            cfg.alwaysStrafeOffensively = true;
        }
        if (isBroadsider) cfg.turnToFaceWithUndamagedArmor = false;
    }

    private void syncStrafeConfig(Blackboard b) {
        if (b == null || b.ai == null || !b.isBroadsider) return;
        ShipAIConfig cfg = b.ai.getConfig();
        if (cfg == null) return;
        cfg.alwaysStrafeOffensively = !b.isCarrier && !b.crossingActive && b.captainAgg >= 0f;
    }

    private void refreshLiveMoveDest(ShipwideAIFlags flags, Blackboard b) {
        b.moveDestDist = Float.NaN;
        b.moveDestAngle = Float.NaN;
        b.hasTransit = false;
        b.hasDest = false;
        if (flags != null && flags.hasFlag(AIFlags.MOVEMENT_DEST) && ship.getLocation() != null) {
            Object dest = flags.getCustom(AIFlags.MOVEMENT_DEST);
            if (dest instanceof Vector2f) {
                Vector2f destVec = (Vector2f) dest;
                b.moveDestDist = MathUtils.getDistance(ship.getLocation(), destVec);
                if (b.moveDestDist > 10f) b.moveDestAngle = VectorUtils.getAngle(ship.getLocation(), destVec);
                b.hasTransit = b.moveDestDist > WAYPOINT_TRANSIT_MIN_DIST;
                b.hasDest = b.moveDestDist > WAYPOINT_HOLD_RADIUS;
            }
        }
    }

    private float resolveLiveCrossingAngle(Blackboard b) {
        if (b.crossingViaWaypoint || (b.hasDest && !Float.isNaN(b.moveDestAngle))) {
            if (!Float.isNaN(b.moveDestAngle)) return b.moveDestAngle;
        }
        if (isLiveShip(b.primaryTarget) && ship.getLocation() != null) {
            return VectorUtils.getAngle(ship.getLocation(), b.primaryTarget.getLocation());
        }
        return !Float.isNaN(b.moveDestAngle) ? b.moveDestAngle : Float.NaN;
    }

    private float resolveCrossingStopDist(Blackboard b) {
        if (b.crossingViaWaypoint || (b.hasDest && !Float.isNaN(b.moveDestDist))) {
            return b.moveDestDist;
        }
        if (isLiveShip(b.primaryTarget)) {
            float desired = b.desiredEngageRange;
            float enterRange = (desired > 0f) ? (desired * 1.28f) : (b.maxOffensiveRange * 1.05f);
            return Math.max(0f, MathUtils.getDistance(ship, b.primaryTarget) - enterRange);
        }
        return Float.NaN;
    }

    private void applyBowHardpointFlags(Blackboard b, boolean recovering) {
        if (recovering || !isLiveShip(b.primaryTarget) || b.bowHardpointRange <= 0f
                || b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY) || b.flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || MathUtils.getDistance(ship, b.primaryTarget) > b.bowHardpointRange + 250f) {
            b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
            return;
        }
        b.flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                Float.valueOf(Misc.normalizeAngle(VectorUtils.getAngle(ship.getLocation(), b.primaryTarget.getLocation()) - b.bowHardpointAngle)));
    }

    private void refreshBlackboard(CombatEngineAPI engine, ShipAIPlugin ai, ShipwideAIFlags flags, boolean isBroadsider) {
        if (missileDiscipline != null) missileDiscipline.ensureCacheFresh(engine);
        bb.engine = engine; bb.ai = ai; bb.flags = flags; bb.isBroadsider = isBroadsider;
        bb.now = engine.getTotalElapsedTime(false);
        bb.isCarrier = ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER);
        bb.shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        FluxTrackerAPI ft = ship.getFluxTracker();
        bb.fluxLevel = (ft != null) ? ft.getFluxLevel() : 0f;
        bb.hardFluxLevel = (ft != null && ft.getMaxFlux() > 0f) ? ft.getHardFlux() / ft.getMaxFlux() : 0f;
        bb.maxMissileEngageRange = (missileDiscipline != null) ? missileDiscipline.getMaxCachedMissileRange(true) : 0f;
        bb.captainAgg = getCaptainAggression(ship);
        bb.isAICore = isAICoreCaptain(ship);
        refreshLiveMoveDest(flags, bb);
        maneuver.refreshStatsAndTarget(bb, engine);
        maneuver.refreshFlankArmor(bb);
        if (isBroadsider) {
            bb.bowHardpointRange = 0f; bb.bowHardpointAngle = 0f;
            maneuver.evaluateBroadsideWeapons(bb, missileDiscipline, lockedSide);
        } else {
            maneuver.refreshNonBroadsider(bb, missileDiscipline);
        }
        maneuver.scanCrossfireThreats(bb, flags);
    }

    // Flat priority evaluation: YIELD -> BREAKAWAY -> SYS_ACTIVE -> SURVIVAL_OR_CD -> CARRIER -> CROSSING / APPROACH_OR_ENGAGE
    private void evaluateTactics(Blackboard b, boolean recovering) {
        b.crossingActive = false;
        b.crossingViaWaypoint = false;
        b.crossingAngle = Float.NaN;
        if (recovering) {
            if (breakawayActive) telemetry.logBreakawayEnd(b.engine, "recovering", 0f, false, b.fluxLevel, ship.getHullLevel());
            telemetry.setActiveBranch("YIELD");
            lockedSide = 0; engagedCommitted = false; lockRemaining = 0f;
            breakawayActive = false; breakawayUntil = 0f; flipShieldUntil = 0f;
            maneuver.resetNudge(); ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            syncStrafeConfig(b);
            return;
        }
        if (b.overwhelmed || (breakawayActive && b.now < breakawayUntil && b.threatRatio >= 0.90f)) { runBreakaway(b); syncStrafeConfig(b); return; }
        if (breakawayActive) {
            telemetry.logBreakawayEnd(b.engine, null, b.totalThreat, true, b.fluxLevel, ship.getHullLevel());
            lockRemaining = Math.max(lockRemaining, 1.5f); breakawayActive = false; breakawayUntil = 0f;
        }
        if (tryActiveSystemCommit(b) || trySurvivalOrCooldown(b)) { syncStrafeConfig(b); return; }
        if (b.isCarrier) { runCarrierStandoff(b); syncStrafeConfig(b); return; }
        runApproachOrEngage(b);
        syncStrafeConfig(b);
    }

    private void runBreakaway(Blackboard b) {
        telemetry.setActiveBranch("BREAKAWAY");
        engagedCommitted = false; maneuver.resetNudge();
        if (!breakawayActive) {
            breakawayActive = true; telemetry.recordBreakawayStart();
            breakawayUntil = b.now + BREAKAWAY_MIN_COMMIT_SECONDS;
            telemetry.logBreakawayStart(b.engine, b.totalThreat, b.threatenedQuadrants, b.escapeAngle, b.fluxLevel, b.leftArmor, b.rightArmor);
            forceReevalIfReady(b);
        } else if (b.overwhelmed) {
            breakawayUntil = Math.max(breakawayUntil, b.now + 1.0f);
        }
        ShipAPI sTgt = (b.biggestThreat != null) ? b.biggestThreat : b.primaryTarget;
        switchSideIfAllowed(b, ORA_broadsideManeuver.pickFreshFlankForTarget(b, (b.biggestThreat != null) ? b.biggestThreatBearing : b.targetRelBearing), 2.0f, "breakaway", false);
        float sAng = (sTgt != null) ? VectorUtils.getAngle(ship.getLocation(), sTgt.getLocation()) : b.angleToTarget;
        float sDist = (sTgt != null) ? MathUtils.getDistance(ship, sTgt) : b.targetDist;
        float defEnv = Math.max(1800f, Math.max(b.defensiveRange, b.maxOffensiveRange) + 450f);
        setBroadsidePosture(b, lockedSide, sTgt, sDist, defEnv, defEnv, sAng);
        applyBackOffFlags(b, FLAG_DURATION, Math.max(1200f, b.defensiveRange * 1.35f), 0.50f, 0.72f);
        b.flags.setFlag(AIFlags.RUN_QUICKLY, FLAG_DURATION);
        b.flags.setFlag(AIFlags.NEEDS_HELP, 1.50f);
        b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
    }

    private boolean tryActiveSystemCommit(Blackboard b) {
        ShipSystemAPI sys = ship.getSystem();
        if (sys == null || !"ora_solid".equals(sys.getId()) || (!sys.isActive() && !sys.isChargeup())) return false;
        float engR = Math.max(b.maxOffensiveRange, b.maxMissileEngageRange);
        if (b.primaryTarget == null || engR <= 0f || b.targetDist > engR + 650f) return false;
        float maxHard = ((b.isAICore || b.captainAgg >= 0.9f) && b.threatRatio > 1.0f)
                ? Math.min(ORA_solidAI.MAX_ACTIVATION_HARD_FLUX, 0.62f) : ORA_solidAI.MAX_ACTIVATION_HARD_FLUX;
        if (b.fluxLevel >= ORA_solidAI.MAX_ACTIVATION_FLUX || b.hardFluxLevel >= maxHard
                || Math.min(b.leftArmor, b.rightArmor) < 0.45f || b.inCrossfire
                || b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY) || b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)) return false;

        telemetry.setActiveBranch("SYS_ACTIVE");
        engagedCommitted = true;
        if (lockedSide == 0) {
            lockedSide = b.desiredSide;
            ORA_broadsideManeuver.syncActiveEffectiveRange(b, lockedSide);
            lockRemaining = HYSTERESIS_SECONDS;
        }
        float env = engR + 650f;
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, env, env, b.angleToTarget);
        b.flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.50f);
        b.flags.setFlag(AIFlags.DO_NOT_VENT, 0.50f);
        if (b.fluxLevel < Math.max(0.75f, getKeepShieldsCutoff(b)) && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.45f);
        }
        return true;
    }

    private boolean trySurvivalOrCooldown(Blackboard b) {
        float minArmor = Math.min(b.leftArmor, b.rightArmor);
        float shBonus = Math.max(0f, 1.0f - b.shieldDmgMult) * 0.25f, armAdj = (b.armorDmgMult <= 0.80f) ? 0.08f : 0f;
        float survFlux = Math.max(0.42f, Math.min(0.72f, 0.55f + b.captainAgg * 0.08f + b.hardFluxDiss * 0.20f + shBonus));
        float survHard = Math.max(0.42f, Math.min(0.72f, 0.55f + b.captainAgg * 0.08f + b.hardFluxDiss * 0.30f + shBonus));

        boolean heavyDps = (b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                || (b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) && ship.getSinceLastDamageTaken() < 0.60f
                && minArmor < (0.55f - armAdj))) && b.fluxLevel > survFlux;
        boolean crossfire = b.inCrossfire && (b.fluxLevel > survFlux || minArmor < Math.max(0.32f, 0.45f - armAdj));
        boolean hardFlux = b.fluxLevel > Math.min(0.88f, 0.80f + b.hardFluxDiss * 0.15f) && b.hardFluxLevel > survHard;

        if (heavyDps || crossfire || hardFlux) {
            telemetry.setActiveBranch("SURVIVAL");
            engagedCommitted = false;
            switchSideIfAllowed(b, ORA_broadsideManeuver.pickDefensiveSide(b), 2.0f, "survival", true);
            float defEnv = Math.max(1800f, Math.max(b.defensiveRange, b.maxMissileEngageRange) + 450f);
            setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, defEnv, defEnv, b.angleToTarget);
            applyBackOffFlags(b, FLAG_DURATION, (b.defensiveRange > 100f) ? Math.max(1100f, b.defensiveRange * 1.15f) : 0f, 0.45f, 0.75f);
            return true;
        }

        ShipSystemAPI sys = ship.getSystem();
        float cdHard = Math.max(0.48f, Math.min(0.74f, 0.58f + b.hardFluxDiss * 0.30f + b.captainAgg * 0.06f));
        float engR = Math.max(b.defensiveRange, b.maxMissileEngageRange);
        if (sys != null && "ora_solid".equals(sys.getId()) && sys.isCoolingDown() && sys.getCooldownRemaining() > 2.0f
                && b.hardFluxLevel > cdHard && b.primaryTarget != null && engR > 0f && b.targetDist <= engR + 650f) {
            telemetry.setActiveBranch("SYS_COOLDOWN");
            engagedCommitted = false;
            updateLockWithFlipCheck(b, 2.5f, true);
            float defEnv = Math.max(1800f, engR + 450f);
            setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, defEnv, defEnv, b.angleToTarget);
            applyBackOffFlags(b, 0.60f, (b.defensiveRange > 100f) ? b.defensiveRange * 1.05f : 0f, 0f, 0.75f);
            return true;
        }
        return false;
    }

    private void runCarrierStandoff(Blackboard b) {
        telemetry.setActiveBranch("CARRIER");
        float turnRef = Math.max(b.effectiveBroadsideRange, b.projectedNonLrmRange);
        if (turnRef <= 0f) turnRef = Math.max(b.maxOffensiveRange, b.projectedMissileRange);
        if (turnRef <= 0f) turnRef = Math.max(b.defensiveRange, b.maxMissileEngageRange);

        if (b.captainAgg >= 0.5f || (b.primaryTarget != null && turnRef > 0f && b.targetDist > turnRef * 0.95f && b.fluxLevel < 0.45f)) {
            b.flags.unsetFlag(AIFlags.DO_NOT_PURSUE);
        } else {
            b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
        float enterEnv = turnRef + 350f, exitEnv = turnRef + 550f;
        if (b.primaryTarget == null || turnRef <= 0f || b.targetDist > (engagedCommitted ? exitEnv : enterEnv)) {
            lockedSide = 0; engagedCommitted = false; flipShieldUntil = 0f;
            maneuver.resetNudge(); ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return;
        }
        engagedCommitted = true;
        updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, true);
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, exitEnv, exitEnv, b.angleToTarget);

        float standoff = (b.captainAgg >= 0.5f) ? CARRIER_DESIRED_STANDOFF * 0.78f
                : (b.captainAgg < -0.2f ? CARRIER_DESIRED_STANDOFF * 1.12f : CARRIER_DESIRED_STANDOFF);
        float kiteRef = Math.max(standoff, b.defensiveRange > 0f ? b.defensiveRange : turnRef);
        if (b.projectedNonLrmRange > 0f && kiteRef > b.projectedNonLrmRange) {
            kiteRef = Math.min(kiteRef, Math.max(b.captainAgg >= 0.5f ? 750f : 950f, b.projectedNonLrmRange));
        }
        float kiteTrig = Math.min(kiteRef * (b.flags.hasFlag(AIFlags.BACKING_OFF) ? 0.72f : 0.65f), 1150f);
        if (b.targetDist < kiteTrig && (b.fluxLevel > 0.30f || b.targetDist < Math.min(kiteRef * 0.55f, 900f))) {
            if (b.fluxLevel > 0.65f) applyBackOffFlags(b, FLAG_DURATION, kiteRef * 0.95f, 0f, 1.0f);
            else ORA_broadsideManeuver.applyClampedBackOff(b.flags, kiteRef, 0.68f, 0.90f, FLAG_DURATION);
        }
    }

    private void runApproachOrEngage(Blackboard b) {
        boolean hasWeapons = b.portAvailablePower > 0.1f || b.stbdAvailablePower > 0.1f;
        float desired = b.desiredEngageRange;
        float enterRange = (desired > 0f) ? (desired * 1.28f) : (b.maxOffensiveRange * 1.05f);
        float exitRange = (desired > 0f) ? (desired * 1.45f) : (b.maxOffensiveRange * 1.25f);

        float minArmor = Math.min(b.leftArmor, b.rightArmor);
        boolean waypointPressure = b.inCrossfire || b.threatRatio >= 1.15f
                || b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                || b.fluxLevel >= 0.55f || b.hardFluxLevel >= 0.35f || minArmor < 0.55f;
        float waypointBreakDist = Math.max(800f, (desired > 0f ? desired : b.maxOffensiveRange) * 0.85f);
        boolean waypointTransit = b.hasTransit && !Float.isNaN(b.moveDestAngle)
                && !waypointPressure && (b.primaryTarget == null || b.targetDist > waypointBreakDist);

        if (waypointTransit) {
            telemetry.setActiveBranch("CROSSING");
            lockedSide = 0; engagedCommitted = false; flipShieldUntil = 0f;
            maneuver.resetNudge(); ship.removeCustomData(FLANK_FLIP_KEY);
            b.crossingActive = true;
            b.crossingViaWaypoint = true;
            b.crossingAngle = b.moveDestAngle;
            b.flags.unsetFlag(AIFlags.PURSUING);
            b.flags.unsetFlag(AIFlags.HARASS_MOVE_IN);
            ORA_broadsideManeuver.applyCrossingFlags(b.flags, b.crossingAngle);
            return;
        }

        if (b.primaryTarget == null || !hasWeapons || enterRange <= 0f) {
            telemetry.setActiveBranch("APPROACH");
            lockedSide = 0; engagedCommitted = false; flipShieldUntil = 0f;
            maneuver.resetNudge(); ship.removeCustomData(FLANK_FLIP_KEY);
            ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            return;
        }

        // Hysteresis: enter ENGAGE <= 1.28x desired (or 1.05x maxOff), stay until > 1.45x desired
        if (!engagedCommitted && b.targetDist <= enterRange) engagedCommitted = true;
        else if (engagedCommitted && b.targetDist > exitRange) engagedCommitted = false;

        if (!engagedCommitted) {
            telemetry.setActiveBranch("APPROACH");
            lockedSide = 0; flipShieldUntil = 0f;
            maneuver.resetNudge(); ship.removeCustomData(FLANK_FLIP_KEY);
            boolean capVsFrig = ship.isCapital() && b.primaryTarget.isFrigate() && !b.hasDest;
            boolean cautiousHold = b.captainAgg < -0.2f && !b.hasDest;
            boolean hasAttitudeSys = ship.getSystem() != null && "ora_attitude".equals(ship.getSystem().getId());
            if ((!capVsFrig && !cautiousHold) || hasAttitudeSys || b.hasDest) {
                b.crossingActive = true;
                b.crossingViaWaypoint = b.hasDest && !Float.isNaN(b.moveDestAngle);
                b.crossingAngle = resolveLiveCrossingAngle(b);
                ORA_broadsideManeuver.applyCrossingFlags(b.flags, b.crossingAngle);
            } else {
                b.flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
                b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
                ORA_broadsideManeuver.clearManeuverOverrides(b.flags);
            }
            applyClosingCoach(b);
            return;
        }

        if (lockedSide != 0 && b.desiredSide != 0 && b.desiredSide != lockedSide
                && ORA_broadsideManeuver.shouldBreakLockForFlip(ship, b, lockedSide, flipCooldown)
                && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            telemetry.setActiveBranch("FLANK_FLIP");
            commitFlankSwitch(b, b.desiredSide, HYSTERESIS_SECONDS, null, true, true);
        } else {
            telemetry.setActiveBranch("ENGAGE");
            updateLockWithFlipCheck(b, HYSTERESIS_SECONDS, false);
        }

        float liveExit = (b.desiredEngageRange > 0f) ? (b.desiredEngageRange * 1.45f) : exitRange;
        setBroadsidePosture(b, lockedSide, b.primaryTarget, b.targetDist, liveExit, liveExit, b.angleToTarget);
        applyClosingCoach(b);
        if (ship.isCapital() && b.primaryTarget.isFrigate() && b.targetDist > b.effectiveBroadsideRange * 0.85f) {
            b.flags.setFlag(AIFlags.DO_NOT_PURSUE, FLAG_DURATION);
        }
    }

    private void applyClosingCoach(Blackboard b) {
        if (b.isCarrier || b.hasTransit || b.primaryTarget == null || b.effectiveBroadsideRange <= 0f || b.desiredEngageRange <= 0f) return;
        if ((ship.isCapital() && b.primaryTarget.isFrigate()) || b.inCrossfire || b.overwhelmed
                || breakawayActive || b.threatRatio >= 1.10f) return;
        if (b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY) || b.flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || b.flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)) return;
        if (b.fluxLevel >= (0.52f + b.captainAgg * 0.10f) || b.hardFluxLevel >= (0.36f + b.captainAgg * 0.08f)
                || Math.min(b.leftArmor, b.rightArmor) < 0.45f) return;

        if (b.targetDist > b.desiredEngageRange * 1.10f) {
            b.flags.unsetFlag(AIFlags.MAINTAINING_STRIKE_RANGE);
            b.flags.unsetFlag(AIFlags.DO_NOT_PURSUE);
            b.flags.setFlag(AIFlags.MANEUVER_RANGE_FROM_TARGET, FLAG_DURATION, Float.valueOf(b.desiredEngageRange * 0.88f));
            b.flags.setFlag(AIFlags.HARASS_MOVE_IN, FLAG_DURATION);
            if (b.targetDist > b.desiredEngageRange * 1.20f && b.captainAgg >= -0.3f) b.flags.setFlag(AIFlags.PURSUING, FLAG_DURATION);
        } else if (engagedCommitted) {
            b.flags.unsetFlag(AIFlags.MAINTAINING_STRIKE_RANGE);
            b.flags.setFlag(AIFlags.MANEUVER_RANGE_FROM_TARGET, FLAG_DURATION, Float.valueOf(b.desiredEngageRange * 0.88f));
        }
    }

    private void updateLockWithFlipCheck(Blackboard b, float defaultLockDur, boolean allowBreak) {
        if (lockedSide == 0) {
            lockedSide = b.desiredSide; ORA_broadsideManeuver.syncActiveEffectiveRange(b, lockedSide); lockRemaining = defaultLockDur;
        } else if (lockRemaining <= 0f) {
            if (b.desiredSide != 0 && b.desiredSide != lockedSide
                    && ORA_broadsideManeuver.shouldAllowTimedFlip(ship, b, lockedSide, flipCooldown)
                    && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
                commitFlankSwitch(b, b.desiredSide, defaultLockDur, null, true, false);
            } else lockRemaining = 1.5f;
        } else if (allowBreak && b.desiredSide != 0 && b.desiredSide != lockedSide
                && ORA_broadsideManeuver.shouldBreakLockForFlip(ship, b, lockedSide, flipCooldown)
                && ORA_broadsideManeuver.isFlipCrossfireSafe(b, b.desiredSide)) {
            commitFlankSwitch(b, b.desiredSide, HYSTERESIS_SECONDS, null, true, true);
        }
    }

    private void switchSideIfAllowed(Blackboard b, int newSide, float lockDur, String reason, boolean urgent) {
        if (newSide == 0 || lockedSide == newSide) return;
        if (lockedSide == 0 || (ship.getHullLevel() >= 0.25f && (flipCooldown <= 0f || ORA_broadsideManeuver.isEmergencyArmorCollapse(b, lockedSide)))) {
            commitFlankSwitch(b, newSide, lockDur, reason, false, urgent);
        }
    }

    private void commitFlankSwitch(Blackboard b, int newSide, float lockDur, String reason, boolean hasPwr, boolean urgent) {
        int oldSide = lockedSide;
        lockedSide = newSide; ORA_broadsideManeuver.syncActiveEffectiveRange(b, lockedSide); lockRemaining = lockDur;
        if (oldSide == 0 || oldSide == lockedSide) return;
        telemetry.recordFlankFlipRequested(oldSide, lockedSide, b.now);
        telemetry.logFlankFlip(b.engine, oldSide, lockedSide, reason, b.leftArmor, b.rightArmor,
                hasPwr ? b.portAvailablePower : 0f, hasPwr ? b.stbdAvailablePower : 0f, hasPwr, b.fluxLevel);
        flipCooldown = FLIP_COOLDOWN_SECONDS;
        b.flags.setFlag(AIFlags.TURN_QUICKLY, FLIP_BOOST_DURATION);
        if (b.fluxLevel < getKeepShieldsCutoff(b) && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, 0.85f); flipShieldUntil = b.now + 1.00f;
        }
        ship.setCustomData(FLANK_FLIP_KEY, b.now + FLIP_BOOST_DURATION);
        if (urgent) forceReevalIfReady(b);
    }

    private void setBroadsidePosture(Blackboard b, int side, ShipAPI target, float dist, float prefEnv, float faceEnv, float angle) {
        b.facingTarget = target; b.preferEnvelope = prefEnv; b.facingEnvelope = faceEnv;
        ORA_broadsideManeuver.applyBroadsideFlags(b.flags, side, target, dist, prefEnv, faceEnv, angle);
    }

    private void applyBackOffFlags(Blackboard b, float dur, float minRange, float shieldDur, float hardCutoff) {
        b.flags.setFlag(AIFlags.BACK_OFF, dur);
        if (minRange > 0f) b.flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, dur, Float.valueOf(minRange));
        b.flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        if (shieldDur > 0f && b.fluxLevel < getKeepShieldsCutoff(b) && b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) && !b.flags.hasFlag(AIFlags.SAFE_VENT)) {
            b.flags.setFlag(AIFlags.KEEP_SHIELDS_ON, shieldDur);
        }
        if (b.hardFluxLevel > hardCutoff || b.fluxLevel > 0.85f) b.flags.setFlag(AIFlags.DO_NOT_AUTOFIRE_NON_ESSENTIAL_GROUPS, 0.50f);
    }

    private void forceReevalIfReady(Blackboard b) {
        if (reevalCooldown <= 0f && b.ai != null) { reevalCooldown = REEVAL_COOLDOWN; b.ai.cancelCurrentManeuver(); b.ai.forceCircumstanceEvaluation(); }
    }

    private static boolean isLiveShip(ShipAPI s) { return s != null && s.isAlive() && !s.isHulk(); }
    private static float getKeepShieldsCutoff(Blackboard b) {
        return Math.min(0.80f, 0.72f + Math.max(0f, 1.0f - b.shieldDmgMult) * 0.40f + b.hardFluxDiss * 0.25f);
    }
}
