package data.scripts.ai;

import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.Misc;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;

/**
 * Broadside reversal economics guards, lightweight physics-damped heading nudge,
 * and ShipwideAIFlags maneuver coaching helpers for ORA_broadsideShipAI.
 */
final class ORA_broadsideManeuver {

    static final float FLAG_DURATION = 0.75f;
    private static final float COLLISION_SCAN_INTERVAL = 0.11f;

    private final ShipAPI ship;
    private boolean nudgeActive = false, cachedAllyRisk = false;
    private int nudgeSide = 0;
    private float nextAllyRiskCheckTime = -1f;

    ORA_broadsideManeuver(ShipAPI ship) {
        this.ship = ship;
    }

    void resetTransientState() {
        resetNudge();
        nextAllyRiskCheckTime = -1f;
        cachedAllyRisk = false;
    }

    void resetNudge() {
        nudgeActive = false;
        nudgeSide = 0;
    }

    /** Gentle physics-damped broadside nudge for severe close-range misalignment; never fights native 80deg broadside. */
    boolean applySoftBroadsideHeadingNudge(CombatEngineAPI engine, ShipwideAIFlags flags, float now,
            int lockedSide, ShipAPI target, float maxNudgeRange, boolean isCarrier) {
        if (lockedSide == 0 || !ORA_combatAIUtil.isLiveShip(target) || maxNudgeRange <= 0f) {
            resetNudge();
            return false;
        }
        if (nudgeSide != lockedSide) { nudgeActive = false; nudgeSide = lockedSide; }
        if (flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY) || flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                || MathUtils.getDistance(ship, target) > maxNudgeRange
                || hasNearbyAllyCollisionRisk(engine, now)) {
            nudgeActive = false;
            return false;
        }

        float angleToTarget = VectorUtils.getAngle(ship.getLocation(), target.getLocation());
        float signedBrg = MathUtils.getShortestRotation(ship.getFacing(), angleToTarget) * lockedSide;
        if (signedBrg < (isCarrier ? -25f : 5f) || signedBrg > 165f) {
            nudgeActive = false;
            return false;
        }

        // Release smoothly inside native StrafeTargetManeuverV2 broadside band (68..112deg) so we never fight BasicEngineAI
        if (nudgeActive) {
            if (signedBrg >= 68f && signedBrg <= 112f) {
                nudgeActive = false;
                return false;
            }
        } else {
            if (signedBrg >= 50f && signedBrg <= 130f) return false;
            nudgeActive = true;
        }

        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float turnDecel = Math.max(2.5f, ship.getTurnDeceleration() > 0f ? ship.getTurnDeceleration() : turnAccel * 0.5f);
        float brakeTol = Math.max(4.0f, Math.min(10.0f, turnAccel * 0.12f));
        float desiredFacing = Misc.normalizeAngle(angleToTarget - (lockedSide * 85f));
        float predictedErr = MathUtils.getShortestRotation(ship.getFacing(), desiredFacing)
                - (angVel * Math.abs(angVel)) / (2f * turnDecel);
        if (predictedErr > brakeTol) { issueTurn(true); return true; }
        if (predictedErr < -brakeTol) { issueTurn(false); return true; }
        return false;
    }

    private void issueTurn(boolean left) {
        ship.blockCommandForOneFrame(left ? ShipCommand.TURN_RIGHT : ShipCommand.TURN_LEFT);
        ship.giveCommand(left ? ShipCommand.TURN_LEFT : ShipCommand.TURN_RIGHT, null, 0);
    }

    private boolean hasNearbyAllyCollisionRisk(CombatEngineAPI engine, float now) {
        if (now < nextAllyRiskCheckTime) return cachedAllyRisk;
        nextAllyRiskCheckTime = now + COLLISION_SCAN_INTERVAL;
        List<ShipAPI> ships = (engine != null) ? engine.getShips() : null;
        if (ships == null || ships.isEmpty()) { cachedAllyRisk = false; return false; }
        int owner = ship.getOwner();
        float sx = ship.getLocation().x, sy = ship.getLocation().y, ownR = ship.getCollisionRadius();
        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI ally = ships.get(i);
            if (ally == null || ally == ship || ally.getLocation() == null) continue;
            if (ally.isFighter() || ally.isDrone() || ally.isShuttlePod()) continue;
            boolean solidHulk = ally.isHulk() && ally.getCollisionClass() != CollisionClass.NONE;
            boolean liveAlly = !ally.isHulk() && ally.isAlive() && ally.getOwner() == owner;
            if (!liveAlly && !solidHulk) continue;
            float minDist = ownR + ally.getCollisionRadius() + 90f;
            float dx = ally.getLocation().x - sx, dy = ally.getLocation().y - sy;
            if (dx * dx + dy * dy < minDist * minDist) { cachedAllyRisk = true; return true; }
        }
        cachedAllyRisk = false;
        return false;
    }

    // Flank flip economics & oscillation guards
    static boolean isEmergencyArmorCollapse(ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (lockedSide == 0) return false;
        float active = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float other = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        return active < (0.25f - (b.armorDmgMult <= 0.80f ? 0.08f : 0f)) && (other - active) >= 0.25f;
    }

    private static boolean areBothFlanksHealthyAndEqual(ORA_broadsideShipAI.Blackboard b) {
        if (b.leftArmor < 0.75f || b.rightArmor < 0.75f) return false;
        float availRatio = Math.min(b.portAvailablePower, b.stbdAvailablePower)
                / Math.max(1f, Math.max(b.portAvailablePower, b.stbdAvailablePower));
        float maxExcl = Math.max(b.portExclusivePower, b.stbdExclusivePower);
        float exclRatio = (maxExcl > 0.1f) ? (Math.min(b.portExclusivePower, b.stbdExclusivePower) / maxExcl) : 1.0f;
        return availRatio >= 0.85f && exclRatio >= 0.85f;
    }

    private static boolean isTargetFarBehindOppositeFlankSafe(ShipAPI ship, ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (b.inCrossfire) return false;
        float oppBrg = -b.targetRelBearing * lockedSide;
        if (oppBrg >= 50f && oppBrg <= 130f) {
            float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
            float oppArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
            float curAvail = (lockedSide > 0) ? b.portAvailablePower : b.stbdAvailablePower;
            float oppAvail = (lockedSide > 0) ? b.stbdAvailablePower : b.portAvailablePower;
            if (oppArmor >= activeArmor - 0.10f && oppAvail >= curAvail * 0.80f) return true;
        }
        if (b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) || ship.getSinceLastDamageTaken() <= 2.0f) return false;
        return oppBrg >= 80f && oppBrg <= 135f;
    }

    private static boolean passesWeaponLossReversalBenefit(ShipAPI ship, ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (b.inCrossfire) return false;
        float curAvail = (lockedSide > 0) ? b.portAvailablePower : b.stbdAvailablePower;
        float oppAvail = (lockedSide > 0) ? b.stbdAvailablePower : b.portAvailablePower;
        if (oppAvail <= curAvail || curAvail >= oppAvail * 0.82f) return false;
        float netGain = (oppAvail - curAvail) / Math.max(1f, oppAvail);
        float turnSec = 180f / Math.max(5f, (ship != null) ? ship.getMaxTurnRate() : 15f);
        return !(turnSec >= 12.0f && netGain < 0.32f) && !(turnSec >= 8.0f && netGain < 0.25f);
    }

    static boolean shouldAllowTimedFlip(ShipAPI ship, ORA_broadsideShipAI.Blackboard b, int lockedSide, float flipCooldown) {
        if (flipCooldown > 0f || ship == null || ship.getHullLevel() < 0.25f) return false;
        if (isEmergencyArmorCollapse(b, lockedSide)) return true;
        if (areBothFlanksHealthyAndEqual(b)) return isTargetFarBehindOppositeFlankSafe(ship, b, lockedSide);
        if (isTargetFarBehindOppositeFlankSafe(ship, b, lockedSide)) return true;
        float activeCore = (lockedSide > 0) ? b.leftCoreScore : b.rightCoreScore;
        float otherCore = (lockedSide > 0) ? b.rightCoreScore : b.leftCoreScore;
        if ((otherCore - activeCore) < 0.25f) return false;
        float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float otherArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        if (activeArmor < (0.50f - (b.armorDmgMult <= 0.80f ? 0.08f : 0f)) && (otherArmor - activeArmor) >= 0.22f) return true;
        return passesWeaponLossReversalBenefit(ship, b, lockedSide);
    }

    static boolean shouldBreakLockForFlip(ShipAPI ship, ORA_broadsideShipAI.Blackboard b, int lockedSide, float flipCooldown) {
        if (flipCooldown > 0f || ship == null || ship.getHullLevel() < 0.25f) return false;
        if (isEmergencyArmorCollapse(b, lockedSide)) return true;
        if (areBothFlanksHealthyAndEqual(b)) return false;

        float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float otherArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        float activeExcl = (lockedSide > 0) ? b.portExclusivePower : b.stbdExclusivePower;
        float otherExcl = (lockedSide > 0) ? b.stbdExclusivePower : b.portExclusivePower;
        float collapseFluxGate = (b.hardFluxDiss > 0.05f || b.shieldDmgMult <= 0.90f) ? 0.55f : 0.40f;
        boolean armorCollapse = activeArmor < (0.35f - (b.armorDmgMult <= 0.80f ? 0.08f : 0f))
                && (otherArmor - activeArmor) >= 0.25f && (b.shieldsOff || b.fluxLevel > collapseFluxGate);
        boolean weaponLoss = otherExcl > 1f && activeExcl < otherExcl * 0.60f
                && passesWeaponLossReversalBenefit(ship, b, lockedSide);
        float activeCore = (lockedSide > 0) ? b.leftCoreScore : b.rightCoreScore;
        float otherCore = (lockedSide > 0) ? b.rightCoreScore : b.leftCoreScore;
        return armorCollapse || weaponLoss
                || (isTargetFarBehindOppositeFlankSafe(ship, b, lockedSide) && (otherCore - activeCore) >= 0.30f);
    }

    static boolean isFlipCrossfireSafe(ORA_broadsideShipAI.Blackboard b, int newSide) {
        if (!b.inCrossfire) return true;
        float backArmor = (newSide > 0) ? b.rightArmor : b.leftArmor;
        float crossThreat = (b.targetRelBearing >= 0f) ? b.rightThreat : b.leftThreat;
        float primaryThreat = (b.targetRelBearing >= 0f) ? b.leftThreat : b.rightThreat;
        return !(backArmor < 0.35f && crossThreat > primaryThreat * 0.85f);
    }

    static int pickFreshFlankForTarget(ORA_broadsideShipAI.Blackboard b, float relBearing) {
        return (Math.abs(b.leftArmor - b.rightArmor) < 0.15f)
                ? (relBearing >= 0f ? 1 : -1) : (b.leftArmor >= b.rightArmor ? 1 : -1);
    }

    static int pickDefensiveSide(ORA_broadsideShipAI.Blackboard b) {
        boolean towardTgt = !(b.biggestThreat != null && b.primaryTarget != null && b.biggestThreat != b.primaryTarget
                && Math.abs(MathUtils.getShortestRotation(b.biggestThreatBearing, b.targetRelBearing)) > 90f);
        if (Math.abs(b.leftArmor - b.rightArmor) < 0.15f) return (b.targetRelBearing >= 0f) ? 1 : -1;
        int fresher = (b.leftArmor >= b.rightArmor) ? 1 : -1;
        return towardTgt ? fresher : -fresher;
    }

    // ShipwideAIFlags maneuver coaching helpers
    static void clearManeuverOverrides(ShipwideAIFlags flags) {
        flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
        flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
        flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
    }

    static void applyCrossingFlags(ShipwideAIFlags flags, float crossingAngle) {
        flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
        flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
        flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
        if (!Float.isNaN(crossingAngle)) {
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                    Float.valueOf(Misc.normalizeAngle(crossingAngle)));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    static void applyClampedBackOff(ShipwideAIFlags flags, ShipAPI ship, ShipAPI target,
            float edgeRange, float minMult, float maxMult, float duration) {
        ORA_combatAIUtil.setFlagFresh(flags, AIFlags.BACK_OFF, duration);
        if (edgeRange > 100f) {
            float pad = (ship != null && target != null) ? (ship.getCollisionRadius() + target.getCollisionRadius()) : 0f;
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.BACK_OFF_MIN_RANGE, duration, Float.valueOf(edgeRange * minMult + pad));
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.BACK_OFF_MAX_RANGE, duration, Float.valueOf(edgeRange * maxMult + pad));
        }
    }

    static void applyBroadsideFlags(ShipwideAIFlags flags, int side, ShipAPI target,
            float targetDist, float preferEnvelope, float facingEnvelope, float angleToTarget,
            boolean allowFacingOverride) {
        boolean inPrefer = side != 0 && target != null && preferEnvelope > 0f && targetDist <= preferEnvelope;
        if (inPrefer && side > 0) {
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.PREFER_LEFT_BROADSIDE, FLAG_DURATION);
        } else if (inPrefer && side < 0) {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.PREFER_RIGHT_BROADSIDE, FLAG_DURATION);
        } else {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
        }
        if (allowFacingOverride && side != 0 && target != null && facingEnvelope > 0f && targetDist <= facingEnvelope) {
            ORA_combatAIUtil.setFlagFresh(flags, AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                    Float.valueOf(Misc.normalizeAngle(angleToTarget - (side * 90f))));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }
}
