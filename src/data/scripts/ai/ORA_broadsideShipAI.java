package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.characters.PersonalityAPI;
import com.fs.starfarer.api.combat.*;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI.AssignmentInfo;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipHullSpecAPI.ShipTypeHints;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import com.fs.starfarer.api.util.Misc;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Set;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Per-ship broadside AI lifecycle & public query facade attached via engine.getCustomData().
 * Coordinates ORA_broadsideSensors, ORA_broadsideWeaponEval, ORA_broadsideTactics,
 * ORA_broadsideManeuver, ORA_missileDiscipline, and ORA_aiTelemetry.
 */
public class ORA_broadsideShipAI {

    public static boolean TELEMETRY_ENABLED = false;
    public static boolean BROADSIDE_AI_ENABLED = true;
    public static boolean SOFT_NUDGE_ENABLED = false;
    public static final float WAYPOINT_HOLD_RADIUS = 500f;
    public static final float WAYPOINT_TRANSIT_MIN_DIST = 900f;
    private static final float WAYPOINT_TRANSIT_EXIT_DIST = 600f;
    public static final String FLANK_FLIP_KEY = "ORA_broadside_flank_flip_until";

    private static final String REGISTRY_KEY = "ORA_broadside_bt_registry";
    private static final float FLAG_DURATION = ORA_broadsideManeuver.FLAG_DURATION;

    static final class Blackboard {
        CombatEngineAPI engine;
        ShipAIPlugin ai;
        ShipwideAIFlags flags;
        ShipAPI primaryTarget, biggestThreat, facingTarget;
        boolean isBroadsider, isCarrier, isCapital, shieldsOff, inCrossfire, overwhelmed;
        boolean portMostlyEnergy, stbdMostlyEnergy, isAICore;
        boolean hasTransit, hasDest, crossingActive, crossingViaWaypoint, closingCoachActive;
        boolean suppressClosingForAssignment;
        float captainAgg, energyFluxBonusMag, hardFluxDiss, shieldDmgMult = 1f, armorDmgMult = 1f;
        float now, fluxLevel, hardFluxLevel, fluxRiseRate;
        float maxOffensiveRange, effectiveBroadsideRange, desiredEngageRange;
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
    private final ORA_broadsideSensors sensors;
    private final ORA_broadsideWeaponEval weaponEval;
    private final ORA_broadsideManeuver maneuver;
    private final ORA_broadsideTactics tactics;
    private final ORA_missileDiscipline missileDiscipline;
    private final ORA_aiTelemetry telemetry;

    private ShipAIPlugin configuredAI;
    private boolean blackboardInitialized, aiControlActive, transitCommitted, weSetBowFacingOverride;
    private float prevFluxLevel, prevFluxSampleTime = -1f;

    private ORA_broadsideShipAI(CombatEngineAPI engine, ShipAPI ship) {
        this.ship = ship;
        this.sensors = new ORA_broadsideSensors(ship);
        this.weaponEval = new ORA_broadsideWeaponEval(ship);
        this.maneuver = new ORA_broadsideManeuver(ship);
        this.telemetry = new ORA_aiTelemetry(ship);
        this.tactics = new ORA_broadsideTactics(ship, maneuver, telemetry);
        this.missileDiscipline = ORA_missileDiscipline.getForShip(engine, ship);
    }

    // --- Static Registry & Query API ---

    @SuppressWarnings("unchecked")
    private static IdentityHashMap<ShipAPI, ORA_broadsideShipAI> getRegistry(CombatEngineAPI engine, boolean create) {
        if (engine == null) return null;
        Object o = engine.getCustomData().get(REGISTRY_KEY);
        if (o instanceof IdentityHashMap) return (IdentityHashMap<ShipAPI, ORA_broadsideShipAI>) o;
        if (!create) return null;
        IdentityHashMap<ShipAPI, ORA_broadsideShipAI> map = new IdentityHashMap<>(64);
        engine.getCustomData().put(REGISTRY_KEY, map);
        return map;
    }

    private static ORA_broadsideShipAI getController(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) return null;
        IdentityHashMap<ShipAPI, ORA_broadsideShipAI> map = getRegistry(engine, false);
        return (map != null) ? map.get(ship) : null;
    }

    private static final Set<String> BROADSIDE_HULLS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "ora_bliss",
                    "ora_harmony",
                    "ora_sanctuary",
                    "ora_beatitude",
                    "ora_revelation",
                    "ora_felicity",
                    "ora_enlightenment",
                    "ora_discernment"
            ))
    );

    public static boolean isDedicatedBroadsideHullSpec(ShipHullSpecAPI hullSpec) {
        if (hullSpec == null) return false;
        String baseId = hullSpec.getBaseHullId();
        if (baseId != null && BROADSIDE_HULLS.contains(baseId)) return true;
        String hullId = hullSpec.getHullId();
        return hullId != null && BROADSIDE_HULLS.contains(hullId);
    }

    public static boolean isBroadsideHull(ShipAPI ship) {
        return ship != null && isDedicatedBroadsideHullSpec(ship.getHullSpec())
                && (ship.getShield() == null || ship.getShield().getType() != ShieldType.FRONT);
    }

    public static ShipAPI getPrimaryTarget(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return (c != null && ORA_combatAIUtil.isLiveShip(c.bb.primaryTarget)) ? c.bb.primaryTarget : null;
    }

    public static boolean isCrossingViaWaypoint(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return c != null && c.bb.crossingActive && c.bb.crossingViaWaypoint;
    }

    public static boolean isClosingApproach(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return c != null && c.bb.closingCoachActive;
    }

    public static float getBroadsideGunRange(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        if (c != null && c.bb.effectiveBroadsideRange > 0f) return c.bb.effectiveBroadsideRange;
        return ship != null ? ORA_broadsideSensors.getMaxGunRange(ship, true, null) : 1000f;
    }

    public static boolean isInCrossfire(CombatEngineAPI engine, ShipAPI ship) {
        ORA_broadsideShipAI c = getController(engine, ship);
        return c != null && (c.bb.inCrossfire || c.bb.overwhelmed || c.tactics.isBreakawayActive());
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
        if (!BROADSIDE_AI_ENABLED) {
            IdentityHashMap<ShipAPI, ORA_broadsideShipAI> map = getRegistry(engine, false);
            ORA_broadsideShipAI existing = (map != null) ? map.remove(ship) : null;
            if (existing != null) existing.resetTransientState();
            clearShipTransientFlags(ship);
            return;
        }

        if (!ship.isAlive() || ship.isHulk()) {
            IdentityHashMap<ShipAPI, ORA_broadsideShipAI> map = getRegistry(engine, false);
            ORA_broadsideShipAI existing = (map != null) ? map.remove(ship) : null;
            if (existing != null) {
                existing.telemetry.logFinalSummary(engine, existing.bb);
                existing.resetTransientState();
            }
            clearShipTransientFlags(ship);
            ORA_missileDiscipline.removeShip(engine, ship);
            return;
        }
        if (ship.isRetreating()) {
            ORA_broadsideShipAI existing = getController(engine, ship);
            if (existing != null) {
                if (existing.aiControlActive) existing.resetTransientState();
                else if (existing.missileDiscipline != null) existing.missileDiscipline.restoreAutoToggledGroups();
            }
            clearShipTransientFlags(ship);
            return;
        }
        ShipAIPlugin ai = ship.getShipAI();
        if (ai == null) {
            ORA_broadsideShipAI c = getController(engine, ship);
            if (c != null && c.aiControlActive) c.resetTransientState();
            ship.removeCustomData(FLANK_FLIP_KEY);
            return;
        }
        IdentityHashMap<ShipAPI, ORA_broadsideShipAI> map = getRegistry(engine, true);
        ORA_broadsideShipAI ctrl = map.get(ship);
        if (ctrl == null) {
            ctrl = new ORA_broadsideShipAI(engine, ship);
            map.put(ship, ctrl);
        }
        ctrl.aiControlActive = true;
        ctrl.advance(engine, ai, amount);
    }

    private static void clearShipTransientFlags(ShipAPI ship) {
        ShipAIPlugin curAi = ship.getShipAI();
        if (curAi != null && curAi.getAIFlags() != null) ORA_broadsideManeuver.clearManeuverOverrides(curAi.getAIFlags());
        ship.removeCustomData(FLANK_FLIP_KEY);
    }

    // --- Per-Frame Lifecycle ---

    private void resetTransientState() {
        ShipwideAIFlags curFlags = (bb.flags != null) ? bb.flags
                : ((ship.getShipAI() != null) ? ship.getShipAI().getAIFlags() : null);
        tactics.resetTransientState(curFlags);
        if (weSetBowFacingOverride) {
            if (curFlags != null) curFlags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
            weSetBowFacingOverride = false;
        }
        blackboardInitialized = false; configuredAI = null;
        aiControlActive = false; transitCommitted = false;
        prevFluxLevel = 0f; prevFluxSampleTime = -1f; bb.fluxRiseRate = 0f;
        bb.crossingActive = false; bb.crossingViaWaypoint = false; bb.closingCoachActive = false;
        bb.crossingAngle = Float.NaN;
        bb.hasTransit = false; bb.hasDest = false; bb.moveDestDist = Float.NaN; bb.moveDestAngle = Float.NaN;
        maneuver.resetTransientState();
        if (missileDiscipline != null) missileDiscipline.restoreAutoToggledGroups();
        bb.primaryTarget = null; bb.biggestThreat = null; bb.facingTarget = null;
    }

    private void advance(CombatEngineAPI engine, ShipAIPlugin ai, float amount) {
        ShipwideAIFlags flags = ai.getAIFlags();
        if (flags == null) return;
        float now = engine.getTotalElapsedTime(false);
        boolean isBroadsider = isBroadsideHull(ship);
        if (isBroadsider) ensureAIConfig(ai, true);

        tactics.tickTimers(amount);
        boolean overloadedOrVenting = ORA_combatAIUtil.isOverloadedOrVenting(ship);
        boolean recovering = ship.isRetreating() || overloadedOrVenting;

        evalTimer.advance(amount);
        if (!blackboardInitialized || evalTimer.intervalElapsed()) {
            blackboardInitialized = true;
            refreshBlackboard(engine, ai, flags, isBroadsider);
            if (isBroadsider) {
                tactics.evaluateTactics(bb, recovering);
                syncStrafeConfig(bb);
            } else {
                evaluateNonBroadsider(bb, ai, recovering);
            }
        } else if (isBroadsider) {
            maintainBroadsiderBetweenTicks(engine, ai, flags, now, recovering);
        } else {
            maintainNonBroadsiderBetweenTicks(flags, recovering);
        }

        int lockedSide = tactics.getLockedSide();
        boolean breakawayActive = tactics.isBreakawayActive();
        if (SOFT_NUDGE_ENABLED && isBroadsider && !recovering && !breakawayActive && !bb.crossingActive && lockedSide != 0) {
            ShipAPI steerTarget = ORA_combatAIUtil.isLiveShip(bb.facingTarget) ? bb.facingTarget
                    : (ORA_combatAIUtil.isLiveShip(bb.primaryTarget) ? bb.primaryTarget : null);
            if (steerTarget != null) {
                float nudgeRange = (bb.isCarrier || bb.desiredEngageRange <= 0f)
                        ? bb.facingEnvelope
                        : Math.min(bb.facingEnvelope, bb.desiredEngageRange * 0.90f);
                if (maneuver.applySoftBroadsideHeadingNudge(engine, flags, now, lockedSide, steerTarget, nudgeRange, bb.isCarrier)) {
                    telemetry.recordNudgeFrame();
                }
            } else {
                maneuver.resetNudge();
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

    private void evaluateNonBroadsider(Blackboard b, ShipAIPlugin ai, boolean recovering) {
        if (recovering) {
            tactics.clearSysCooldown();
            telemetry.setActiveBranch("YIELD");
        } else {
            tactics.applyNonBroadsiderSolidCommitAndCooldown(b);
        }
        if (b.bowHardpointRange > 0f || weSetBowFacingOverride) {
            ensureAIConfig(ai, false);
            applyBowHardpointFlags(b, recovering);
        }
    }

    private void maintainBroadsiderBetweenTicks(CombatEngineAPI engine, ShipAIPlugin ai,
            ShipwideAIFlags flags, float now, boolean recovering) {
        if (recovering) {
            bb.engine = engine; bb.ai = ai; bb.flags = flags;
            bb.fluxLevel = ORA_combatAIUtil.fluxLevel(ship);
            tactics.runYieldCleanup(bb);
            syncStrafeConfig(bb);
            return;
        }
        if (bb.crossingActive && !tactics.isBreakawayActive()) {
            refreshLiveMoveDest(flags, bb);
            bb.crossingAngle = ORA_broadsideTactics.resolveLiveCrossingAngle(ship, bb);
            if (bb.crossingViaWaypoint) {
                if (Float.isNaN(bb.crossingAngle)) {
                    bb.crossingActive = false;
                    bb.crossingViaWaypoint = false;
                    ORA_broadsideManeuver.clearManeuverOverrides(flags);
                } else {
                    ORA_broadsideManeuver.applyCrossingFlags(flags, bb.crossingAngle);
                }
            } else if (tactics.getApproachSide() != 0 && ORA_combatAIUtil.isLiveShip(bb.primaryTarget)
                    && ship.getLocation() != null && bb.primaryTarget.getLocation() != null) {
                float liveAng = VectorUtils.getAngle(ship.getLocation(), bb.primaryTarget.getLocation());
                ORA_broadsideManeuver.applyBroadsideFlags(flags, tactics.getApproachSide(), bb.primaryTarget,
                        MathUtils.getDistance(ship, bb.primaryTarget), Float.MAX_VALUE, 0f, liveAng, false);
            } else {
                bb.crossingActive = false;
                bb.crossingAngle = Float.NaN;
                ORA_broadsideManeuver.clearManeuverOverrides(flags);
            }
            return;
        }
        int lockedSide = tactics.getLockedSide();
        if (lockedSide != 0) {
            ShipAPI fTgt = ORA_combatAIUtil.isLiveShip(bb.facingTarget) ? bb.facingTarget
                    : (ORA_combatAIUtil.isLiveShip(bb.primaryTarget) ? bb.primaryTarget : null);
            if (fTgt != null && ship.getLocation() != null && fTgt.getLocation() != null) {
                refreshLiveMoveDest(flags, bb);
                float fAng = VectorUtils.getAngle(ship.getLocation(), fTgt.getLocation());
                float fDist = MathUtils.getDistance(ship, fTgt);
                boolean allowFacing = bb.hasDest || flags.hasFlag(AIFlags.MOVEMENT_DEST)
                        || flags.hasFlag(AIFlags.ESCORT_OTHER_SHIP);
                ORA_broadsideManeuver.applyBroadsideFlags(flags, lockedSide, fTgt, fDist,
                        bb.preferEnvelope, bb.facingEnvelope, fAng, allowFacing);
                float liveFlux = (ship.getFluxTracker() != null) ? ship.getFluxTracker().getFluxLevel() : bb.fluxLevel;
                if (now < tactics.getFlipShieldUntil() && liveFlux < ORA_broadsideTactics.getKeepShieldsCutoff(bb)
                        && !flags.hasFlag(AIFlags.SAFE_VENT)) {
                    ORA_combatAIUtil.setFlagFresh(flags, AIFlags.KEEP_SHIELDS_ON, 0.35f);
                }
            } else {
                ORA_broadsideManeuver.clearManeuverOverrides(flags);
            }
        }
    }

    private void maintainNonBroadsiderBetweenTicks(ShipwideAIFlags flags, boolean recovering) {
        if (recovering) {
            tactics.clearSysCooldown();
            flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
            flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
            telemetry.setActiveBranch("YIELD");
        }
        if (bb.bowHardpointRange > 0f || weSetBowFacingOverride) {
            bb.flags = flags;
            refreshLiveMoveDest(flags, bb);
            applyBowHardpointFlags(bb, recovering);
        }
    }

    private void refreshBlackboard(CombatEngineAPI engine, ShipAIPlugin ai, ShipwideAIFlags flags, boolean isBroadsider) {
        if (missileDiscipline != null) missileDiscipline.ensureCacheFresh(engine);
        bb.engine = engine; bb.ai = ai; bb.flags = flags; bb.isBroadsider = isBroadsider;
        bb.now = engine.getTotalElapsedTime(false);
        bb.isCarrier = ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER);
        bb.isCapital = ship.isCapital();
        bb.suppressClosingForAssignment = checkSuppressClosingForAssignment(engine);
        bb.shieldsOff = ship.getShield() == null || ship.getShield().isOff();
        bb.fluxLevel = ORA_combatAIUtil.fluxLevel(ship);
        bb.hardFluxLevel = ORA_combatAIUtil.hardFluxLevel(ship);
        if (prevFluxSampleTime >= 0f) {
            float dt = bb.now - prevFluxSampleTime;
            if (dt > 0.02f) bb.fluxRiseRate = (bb.fluxLevel - prevFluxLevel) / dt;
        } else {
            bb.fluxRiseRate = 0f;
        }
        prevFluxLevel = bb.fluxLevel;
        prevFluxSampleTime = bb.now;
        bb.maxMissileEngageRange = (missileDiscipline != null) ? missileDiscipline.getMaxCachedMissileRange(true) : 0f;
        bb.captainAgg = getCaptainAggression(ship);
        bb.isAICore = isAICoreCaptain(ship);
        refreshLiveMoveDest(flags, bb);
        sensors.refreshStatsAndTarget(bb, engine);
        sensors.refreshFlankArmor(bb);
        if (isBroadsider) {
            bb.bowHardpointRange = 0f; bb.bowHardpointAngle = 0f;
            weaponEval.evaluateBroadsideWeapons(bb, missileDiscipline, tactics.getLockedSide());
        } else {
            sensors.refreshNonBroadsider(bb, missileDiscipline);
        }
        sensors.scanCrossfireThreats(bb);
    }

    private void ensureAIConfig(ShipAIPlugin ai, boolean isBroadsider) {
        if (configuredAI == ai) return;
        configuredAI = ai;
        ShipAIConfig cfg = ai.getConfig();
        if (cfg == null) return;
        boolean nimbleHull = !ship.isCruiser() && !ship.isCapital()
                && !(ship.getHullSpec() != null && ship.getHullSpec().getHints().contains(ShipTypeHints.CARRIER));
        cfg.alwaysStrafeOffensively = nimbleHull && getCaptainAggression(ship) >= 0.5f;
        if (isBroadsider) {
            cfg.turnToFaceWithUndamagedArmor = false;
            cfg.forceAllowTurnToUndamagedArmorIncapOnly = true;
        }
    }

    private void syncStrafeConfig(Blackboard b) {
        if (b == null || b.ai == null || !b.isBroadsider) return;
        ShipAIConfig cfg = b.ai.getConfig();
        if (cfg == null) return;
        boolean nimbleHull = !ship.isCruiser() && !ship.isCapital() && !b.isCarrier;
        cfg.alwaysStrafeOffensively = nimbleHull && !b.crossingActive && b.captainAgg >= 0.5f;
    }

    private boolean checkSuppressClosingForAssignment(CombatEngineAPI engine) {
        if (engine == null || ship.getLocation() == null) return false;
        CombatFleetManagerAPI fm = engine.getFleetManager(ship.getOwner());
        CombatTaskManagerAPI tm = (fm != null) ? fm.getTaskManager(ship.isAlly()) : null;
        AssignmentInfo info = (tm != null) ? tm.getAssignmentFor(ship) : null;
        if (info == null || info.getType() == null) return false;
        CombatAssignmentType type = info.getType();
        if (type == CombatAssignmentType.AVOID || type == CombatAssignmentType.HARASS
                || type == CombatAssignmentType.RETREAT || type == CombatAssignmentType.REPAIR_AND_REFIT) {
            return true;
        }
        if (type == CombatAssignmentType.LIGHT_ESCORT || type == CombatAssignmentType.MEDIUM_ESCORT
                || type == CombatAssignmentType.HEAVY_ESCORT || type == CombatAssignmentType.DEFEND
                || type == CombatAssignmentType.CONTROL || type == CombatAssignmentType.RALLY_TASK_FORCE
                || type == CombatAssignmentType.RALLY_CARRIER || type == CombatAssignmentType.RALLY_CIVILIAN
                || type == CombatAssignmentType.RALLY_STRIKE_FORCE) {
            AssignmentTargetAPI at = info.getTarget();
            return at != null && at.getLocation() != null
                    && MathUtils.getDistance(ship.getLocation(), at.getLocation()) <= 1800f;
        }
        return false;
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
                if (b.moveDestDist > WAYPOINT_TRANSIT_MIN_DIST) transitCommitted = true;
                else if (b.moveDestDist <= WAYPOINT_TRANSIT_EXIT_DIST) transitCommitted = false;
                b.hasTransit = b.moveDestDist > WAYPOINT_TRANSIT_MIN_DIST
                        || (transitCommitted && b.moveDestDist > WAYPOINT_TRANSIT_EXIT_DIST);
                b.hasDest = b.moveDestDist > WAYPOINT_HOLD_RADIUS;
                return;
            }
        }
        transitCommitted = false;
    }

    private void applyBowHardpointFlags(Blackboard b, boolean recovering) {
        boolean moveOrEscort = b.hasDest || b.flags.hasFlag(AIFlags.MOVEMENT_DEST)
                || b.flags.hasFlag(AIFlags.ESCORT_OTHER_SHIP);
        if (recovering || !ORA_combatAIUtil.isLiveShip(b.primaryTarget) || b.bowHardpointRange <= 0f
                || b.hasTransit || !moveOrEscort
                || b.flags.hasFlag(AIFlags.BACK_OFF) || b.flags.hasFlag(AIFlags.BACKING_OFF)
                || b.flags.hasFlag(AIFlags.RUN_QUICKLY) || b.flags.hasFlag(AIFlags.AVOIDING_BORDER)) {
            if (weSetBowFacingOverride) {
                b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
                weSetBowFacingOverride = false;
            }
            return;
        }
        float dist = MathUtils.getDistance(ship, b.primaryTarget);
        if (dist > b.bowHardpointRange + 250f || (b.hasDest && dist > b.bowHardpointRange * 0.85f)) {
            if (weSetBowFacingOverride) {
                b.flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
                weSetBowFacingOverride = false;
            }
            return;
        }
        ORA_combatAIUtil.setFlagFresh(b.flags, AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                Float.valueOf(Misc.normalizeAngle(VectorUtils.getAngle(ship.getLocation(), b.primaryTarget.getLocation()) - b.bowHardpointAngle)));
        weSetBowFacingOverride = true;
    }
}
