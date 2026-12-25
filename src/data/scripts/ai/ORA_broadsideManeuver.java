package data.scripts.ai;

import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.util.Misc;
import java.util.ArrayList;
import java.util.List;
import org.lazywizard.lazylib.CollisionUtils;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Broadside flank scoring, 4-quadrant/border threat scanning, 8-direction open
 * escape corridor solving, hysteresis heading nudge, and breakaway thrust.
 *
 * Expensive ship/asteroid collision & blocking scans are throttled to ~0.11s
 * cached booleans using zero-allocation squared-distance loops, and asteroid
 * scans are skipped entirely when the asteroid list is empty or the ship lies
 * outside the cached asteroid field bounds.
 */
final class ORA_broadsideManeuver {

    static final float FLAG_DURATION = 0.75f;

    // Soft deadband broadside heading nudge parameters (centered on 90 deg with margin inside 225 deg centerline arcs)
    private static final float NUDGE_TARGET_OFFSET_DEG = 90f;
    private static final float NUDGE_ENTER_MIN_DEG = 74f;
    private static final float NUDGE_ENTER_MAX_DEG = 106f;
    private static final float NUDGE_EXIT_MIN_DEG = 80f;
    private static final float NUDGE_EXIT_MAX_DEG = 100f;
    // Tighter alignment band when locked flank mounts HARDPOINT or narrow-arc (<=45 deg) non-omni weapons
    private static final float NUDGE_HARDPOINT_OFFSET_DEG = 90f;
    private static final float NUDGE_HP_ENTER_MIN_DEG = 76f;
    private static final float NUDGE_HP_ENTER_MAX_DEG = 104f;
    private static final float NUDGE_HP_EXIT_MIN_DEG = 82f;
    private static final float NUDGE_HP_EXIT_MAX_DEG = 98f;
    private static final float NUDGE_ACTIVE_MIN_DEG = 5f;
    private static final float NUDGE_ACTIVE_MAX_DEG = 155f;
    private static final float NUDGE_BRAKE_TOLERANCE_DEG = 3.0f;

    // Bow hardpoint / narrow-arc fixed-forward weapon alignment parameters (non-ora_shield ORA hulls)
    private static final float BOW_HP_ENTER_DEG = 5.0f;
    private static final float BOW_HP_EXIT_DEG = 2.5f;
    private static final float BOW_HP_MAX_DEG = 80.0f;
    private static final float BOW_HP_BRAKE_TOL_DEG = 1.8f;

    // Multi-sided encirclement breakaway parameters
    private static final float BREAKAWAY_BORDER_MARGIN = 1100f;
    private static final float BREAKAWAY_ALLY_SCAN = 2600f;

    // Throttled collision/blocking scan interval (~0.10-0.12s)
    private static final float COLLISION_SCAN_INTERVAL = 0.11f;
    private static final float ASTEROID_BOUNDS_INTERVAL = 1.0f;
    private static final String ASTEROID_BOUNDS_KEY = "ORA_broadside_asteroid_bounds";

    private static final class AsteroidBounds {
        float nextRefreshTime = -1f;
        boolean empty = true;
        float minX;
        float maxX;
        float minY;
        float maxY;
        float maxRadius;

        void refreshIfNeeded(CombatEngineAPI engine, float now) {
            if (now < nextRefreshTime) {
                return;
            }
            nextRefreshTime = now + ASTEROID_BOUNDS_INTERVAL;
            List<CombatEntityAPI> asteroids = engine.getAsteroids();
            if (asteroids == null || asteroids.isEmpty()) {
                empty = true;
                return;
            }
            float mnX = Float.MAX_VALUE;
            float mxX = -Float.MAX_VALUE;
            float mnY = Float.MAX_VALUE;
            float mxY = -Float.MAX_VALUE;
            float mxR = 0f;
            boolean found = false;
            for (int i = 0; i < asteroids.size(); i++) {
                CombatEntityAPI ast = asteroids.get(i);
                if (ast == null || ast.getCollisionRadius() < 15f) {
                    continue;
                }
                found = true;
                float ax = ast.getLocation().x;
                float ay = ast.getLocation().y;
                float r = ast.getCollisionRadius();
                if (ax < mnX) mnX = ax;
                if (ax > mxX) mxX = ax;
                if (ay < mnY) mnY = ay;
                if (ay > mxY) mxY = ay;
                if (r > mxR) mxR = r;
            }
            empty = !found;
            minX = mnX;
            maxX = mxX;
            minY = mnY;
            maxY = mxY;
            maxRadius = mxR;
        }
    }

    private final ShipAPI ship;
    private final float[] flankArmorBuf = new float[]{1f, 1f};
    private final ArrayList<ShipAPI> nearbyEnemiesBuf = new ArrayList<>(16);

    private boolean armorMaskBuilt = false;
    private boolean[][] armorInteriorMask = null;
    private boolean useLeftArmorMask = false;
    private boolean useRightArmorMask = false;

    private boolean nudgeActive = false;
    private int nudgeSide = 0;
    private boolean bowNudgeActive = false;

    // Throttled collision/blocking scan caches
    private float nextAllyRiskCheckTime = -1f;
    private boolean cachedAllyRisk = false;
    private float nextBlockCheckTime = -1f;
    private float cachedBlockAngle = -999f;
    private boolean cachedBlocked = false;
    private float nextCorridorCheckTime = -1f;
    private float cachedCorridorAngle = -999f;
    private boolean cachedCorridorBlocked = false;

    ORA_broadsideManeuver(ShipAPI ship) {
        this.ship = ship;
    }

    void resetTransientState() {
        nudgeActive = false;
        nudgeSide = 0;
        bowNudgeActive = false;
        nextAllyRiskCheckTime = -1f;
        cachedAllyRisk = false;
        nextBlockCheckTime = -1f;
        cachedBlockAngle = -999f;
        cachedBlocked = false;
        nextCorridorCheckTime = -1f;
        cachedCorridorAngle = -999f;
        cachedCorridorBlocked = false;
    }

    void resetNudge() {
        nudgeActive = false;
        nudgeSide = 0;
        bowNudgeActive = false;
    }

    void scanCrossfireThreats(ORA_broadsideShipAI.Blackboard bb, ShipwideAIFlags flags, boolean breakawayActive) {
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

        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;
        float ownRadius = ship.getCollisionRadius();
        nearbyEnemiesBuf.clear();

        List<ShipAPI> enemies = AIUtils.getEnemiesOnMap(ship);
        if (enemies != null) {
            for (int i = 0; i < enemies.size(); i++) {
                ShipAPI e = enemies.get(i);
                if (e == null || !e.isAlive() || e.isHulk()) {
                    continue;
                }
                float maxCenterDist = scanRadius + ownRadius + e.getCollisionRadius();
                float dx = e.getLocation().x - sx;
                float dy = e.getLocation().y - sy;
                if (dx * dx + dy * dy > maxCenterDist * maxCenterDist) {
                    continue;
                }
                float d = MathUtils.getDistance(ship, e);
                if (d > scanRadius) {
                    continue;
                }
                nearbyEnemiesBuf.add(e);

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
            if (Math.abs(sx) > halfW - 900f) pinnedByBorder++;
            if (Math.abs(sy) > halfH - 900f) pinnedByBorder++;
        }

        bb.inCrossfire = bb.leftThreat >= 1.5f && bb.rightThreat >= 1.5f;

        float[] armor = computeFlankArmorFractions(flankArmorBuf);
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
            bb.escapeAngle = computeOpenEscapeAngle(bb.engine, nearbyEnemiesBuf);
        }
    }

    /**
     * Evaluates 8 compass directions around the ship to find the cleanest open-space
     * breakout corridor: strongly avoids enemy-occupied directions & map borders while
     * favoring friendly support lines and bow-aligned full-speed thrust.
     */
    private float computeOpenEscapeAngle(CombatEngineAPI engine, List<ShipAPI> nearbyEnemies) {
        List<ShipAPI> allShips = (engine != null) ? engine.getShips() : null;
        float mapHalfW = (engine != null && engine.getMapWidth() > 0f) ? engine.getMapWidth() * 0.5f : 0f;
        float mapHalfH = (engine != null && engine.getMapHeight() > 0f) ? engine.getMapHeight() * 0.5f : 0f;
        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;
        int owner = ship.getOwner();
        float ownRadius = ship.getCollisionRadius();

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

            // Reward directions leading back toward allied combat ships (zero-allocation loop)
            if (allShips != null) {
                for (int j = 0; j < allShips.size(); j++) {
                    ShipAPI a = allShips.get(j);
                    if (a == null || a == ship || a.getOwner() != owner
                            || !a.isAlive() || a.isHulk() || a.isFighter() || a.isShuttlePod()) {
                        continue;
                    }
                    float ax = a.getLocation().x - sx;
                    float ay = a.getLocation().y - sy;
                    float maxDist = BREAKAWAY_ALLY_SCAN + ownRadius + a.getCollisionRadius();
                    float distSq = ax * ax + ay * ay;
                    if (distSq > maxDist * maxDist) {
                        continue;
                    }
                    float dist = Math.max(150f, (float) Math.sqrt(distSq));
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

    void scoreFlanks(ORA_broadsideShipAI.Blackboard bb, ORA_missileDiscipline discipline) {
        boolean targetShielded = bb.primaryTarget != null
                && isTargetShieldOn(bb.primaryTarget)
                && !isTargetOverloadedOrVenting(bb.primaryTarget)
                && getTargetFluxLevel(bb.primaryTarget) < 0.72f;
        boolean targetVulnerable = bb.primaryTarget != null
                && (!targetShielded || getTargetFluxLevel(bb.primaryTarget) >= 0.75f);

        bb.leftPower = computeFlankWeaponPower(ship, true, targetShielded, targetVulnerable, discipline);
        bb.rightPower = computeFlankWeaponPower(ship, false, targetShielded, targetVulnerable, discipline);

        float armorWeight = (bb.shieldsOff || bb.fluxLevel > 0.45f) ? 1.35f : 0.65f;
        float totalPower = Math.max(1f, bb.leftPower + bb.rightPower);
        bb.leftCoreScore = (bb.leftPower / totalPower) * 2.0f + bb.leftArmor * armorWeight;
        bb.rightCoreScore = (bb.rightPower / totalPower) * 2.0f + bb.rightArmor * armorWeight;
        bb.leftScore = bb.leftCoreScore;
        bb.rightScore = bb.rightCoreScore;

        if (bb.targetRelBearing > 12f) {
            bb.leftScore += 0.25f;
        } else if (bb.targetRelBearing < -12f) {
            bb.rightScore += 0.25f;
        }

        bb.desiredSide = (bb.leftScore >= bb.rightScore) ? 1 : -1;
    }

    /**
     * Soft, physics-damped deadband heading nudge for ora_shield broadsiders.
     * Tightens the deadband around 90 deg when the locked flank carries HARDPOINT or
     * narrow-arc (<=45 deg) non-omni weapons so they stay cleanly inside their firing cone.
     * Returns true when a turn command was issued this frame.
     */
    boolean applySoftBroadsideHeadingNudge(CombatEngineAPI engine, ShipwideAIFlags flags,
            float now, int lockedSide, boolean isRecovering,
            ShipAPI target, float maxBroadsideRange, float fluxLevel, boolean hasTightBroadsideArc) {
        return applySoftBroadsideHeadingNudge(engine, flags, now, lockedSide, isRecovering,
                target, maxBroadsideRange, fluxLevel, hasTightBroadsideArc, false);
    }

    boolean applySoftBroadsideHeadingNudge(CombatEngineAPI engine, ShipwideAIFlags flags,
            float now, int lockedSide, boolean isRecovering,
            ShipAPI target, float maxBroadsideRange, float fluxLevel, boolean hasTightBroadsideArc,
            boolean isCarrier) {
        if (lockedSide == 0 || isRecovering) {
            resetNudge();
            return false;
        }
        if (nudgeSide != lockedSide) {
            nudgeActive = false;
            nudgeSide = lockedSide;
        }
        if (target == null || !target.isAlive() || target.isHulk() || maxBroadsideRange <= 0f) {
            nudgeActive = false;
            return false;
        }
        float lockBuffer = isCarrier ? 350f : 150f;
        boolean highFluxBackOff = (flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF))
                && fluxLevel > 0.65f;
        boolean outOfGunTransit = (flags.hasFlag(AIFlags.PURSUING) || flags.hasFlag(AIFlags.HARASS_MOVE_IN)
                || flags.hasFlag(AIFlags.MOVEMENT_DEST))
                && !flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE)
                && MathUtils.getDistance(ship, target) > maxBroadsideRange + (isCarrier ? 350f : 0f);
        if (flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                || highFluxBackOff
                || outOfGunTransit
                || flags.hasFlag(AIFlags.RUN_QUICKLY)) {
            nudgeActive = false;
            return false;
        }

        float liveDist = MathUtils.getDistance(ship, target);
        if (liveDist > maxBroadsideRange + lockBuffer) {
            nudgeActive = false;
            return false;
        }
        if (hasNearbyAllyCollisionRisk(engine, now)) {
            nudgeActive = false;
            return false;
        }

        float liveAngleToTarget = VectorUtils.getAngle(ship.getLocation(), target.getLocation());
        float liveRelBearing = MathUtils.getShortestRotation(ship.getFacing(), liveAngleToTarget);
        float signedBearing = liveRelBearing * lockedSide;

        float activeMinDeg = isCarrier ? -25f : NUDGE_ACTIVE_MIN_DEG;
        if (signedBearing < activeMinDeg || signedBearing > NUDGE_ACTIVE_MAX_DEG) {
            nudgeActive = false;
            return false;
        }

        float enterMin = hasTightBroadsideArc ? NUDGE_HP_ENTER_MIN_DEG : NUDGE_ENTER_MIN_DEG;
        float enterMax = hasTightBroadsideArc ? NUDGE_HP_ENTER_MAX_DEG : NUDGE_ENTER_MAX_DEG;
        float exitMin = hasTightBroadsideArc ? NUDGE_HP_EXIT_MIN_DEG : NUDGE_EXIT_MIN_DEG;
        float exitMax = hasTightBroadsideArc ? NUDGE_HP_EXIT_MAX_DEG : NUDGE_EXIT_MAX_DEG;
        float targetOffset = hasTightBroadsideArc ? NUDGE_HARDPOINT_OFFSET_DEG : NUDGE_TARGET_OFFSET_DEG;

        // Hysteresis band: engage outside enterMin..enterMax, settle rotation cleanly inside exitMin..exitMax
        // (do not release control while still carrying high angular velocity, which caused 78->106->70 deg weaving)
        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float brakeTol = Math.max(NUDGE_BRAKE_TOLERANCE_DEG, Math.min(8.0f, turnAccel * 0.14f));
        if (nudgeActive) {
            if (signedBearing >= exitMin && signedBearing <= exitMax) {
                if (Math.abs(angVel) <= 4.0f) {
                    nudgeActive = false;
                    return false;
                }
                // Actively brake residual angular velocity before handing steering back to BasicShipAI
                if (angVel > 4.0f) {
                    ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
                    ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
                } else {
                    ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
                    ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
                }
                return true;
            }
        } else {
            if (signedBearing >= enterMin && signedBearing <= enterMax) {
                return false;
            }
            nudgeActive = true;
        }

        float desiredFacing = Misc.normalizeAngle(liveAngleToTarget - (lockedSide * targetOffset));
        float yawError = MathUtils.getShortestRotation(ship.getFacing(), desiredFacing);

        // Signed rotational stopping angle if braking from current angular velocity
        float stoppingAngle = (angVel * Math.abs(angVel)) / (2f * turnAccel);
        float predictedError = yawError - stoppingAngle;

        if (predictedError > brakeTol) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
            return true;
        } else if (predictedError < -brakeTol) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            return true;
        }
        return false;
    }

    /**
     * Soft, physics-damped nose-alignment nudge for non-ora_shield ORA hulls that mount bow
     * HARDPOINT or narrow-arc (<=30 deg) fixed-forward weapons (e.g. ora_ascension, ora_elevation).
     * Ensures autofire and manual hardpoints actually line up on target instead of drifting off-axis.
     */
    boolean applyBowHardpointHeadingNudge(CombatEngineAPI engine, ShipwideAIFlags flags,
            float now, boolean isRecovering, ShipAPI target,
            float bowHardpointRange, float bowHardpointAngle, float fluxLevel) {
        if (isRecovering || bowHardpointRange <= 0f || target == null || !target.isAlive() || target.isHulk()) {
            bowNudgeActive = false;
            return false;
        }
        boolean highFluxBackOff = (flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF))
                && fluxLevel > 0.65f;
        if (flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                || highFluxBackOff
                || flags.hasFlag(AIFlags.RUN_QUICKLY)) {
            bowNudgeActive = false;
            return false;
        }

        float liveDist = MathUtils.getDistance(ship, target);
        if (liveDist > bowHardpointRange + 220f) {
            bowNudgeActive = false;
            return false;
        }
        if (hasNearbyAllyCollisionRisk(engine, now)) {
            bowNudgeActive = false;
            return false;
        }

        float liveAngleToTarget = VectorUtils.getAngle(ship.getLocation(), target.getLocation());
        float desiredFacing = Misc.normalizeAngle(liveAngleToTarget - bowHardpointAngle);
        float yawError = MathUtils.getShortestRotation(ship.getFacing(), desiredFacing);
        float absYaw = Math.abs(yawError);

        if (absYaw > BOW_HP_MAX_DEG) {
            bowNudgeActive = false;
            return false;
        }
        if (bowNudgeActive) {
            if (absYaw <= BOW_HP_EXIT_DEG) {
                bowNudgeActive = false;
                return false;
            }
        } else {
            if (absYaw <= BOW_HP_ENTER_DEG) {
                return false;
            }
            bowNudgeActive = true;
        }

        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float stoppingAngle = (angVel * Math.abs(angVel)) / (2f * turnAccel);
        float predictedError = yawError - stoppingAngle;

        if (predictedError > BOW_HP_BRAKE_TOL_DEG) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
            return true;
        } else if (predictedError < -BOW_HP_BRAKE_TOL_DEG) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            return true;
        }
        return false;
    }

    /**
     * Scans bow HARDPOINT / narrow-arc (<=30 deg) offensive weapons (|slotAngle| <= 20 deg).
     * Writes [maxBowRange, weightedCenterAngle] into out[2].
     */
    static void scanBowHardpoints(ShipAPI ship, ORA_missileDiscipline discipline, float[] out) {
        out[0] = 0f;
        out[1] = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) {
            return;
        }
        float maxRange = 0f;
        float angleSum = 0f;
        float weightSum = 0f;
        for (int i = 0; i < weapons.size(); i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) {
                continue;
            }
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) {
                continue;
            }
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) {
                continue;
            }
            float slotAngle = normalizeAngle(w.getSlot().getAngle());
            if (Math.abs(slotAngle) > 20f) {
                continue;
            }
            boolean isHardpointOrNarrow = w.getSlot().isHardpoint() || w.getSlot().getArc() <= 30f;
            if (!isHardpointOrNarrow) {
                continue;
            }
            ORA_missileDiscipline.WeaponProfile prof = (discipline != null) ? discipline.findCachedProfile(w) : null;
            if (prof != null && prof.omniArcAllowed) {
                continue;
            }
            float rng = (prof != null) ? prof.getLiveEffectiveRange() : w.getRange();
            if (rng > maxRange) {
                maxRange = rng;
            }
            float op = Math.max(1f, w.getSpec().getOrdnancePointCost(null));
            angleSum += slotAngle * op;
            weightSum += op;
        }
        out[0] = maxRange;
        out[1] = weightSum > 0f ? (angleSum / weightSum) : 0f;
    }

    /** Returns true if the given broadside flank (+1 left / -1 right) has active HARDPOINT or narrow-arc (<=45 deg) non-omni weapons. */
    static boolean hasTightBroadsideWeapons(ShipAPI ship, int side, ORA_missileDiscipline discipline) {
        if (side == 0) {
            return false;
        }
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) {
            return false;
        }
        for (int i = 0; i < weapons.size(); i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null) {
                continue;
            }
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) {
                continue;
            }
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) {
                continue;
            }
            float angle = normalizeAngle(w.getSlot().getAngle());
            boolean onFlank = (side > 0) ? (angle >= 45f && angle <= 135f) : (angle <= -45f && angle >= -135f);
            if (!onFlank) {
                continue;
            }
            if (!(w.getSlot().isHardpoint() || w.getSlot().getArc() <= 45f)) {
                continue;
            }
            ORA_missileDiscipline.WeaponProfile prof = (discipline != null) ? discipline.findCachedProfile(w) : null;
            if (prof != null && prof.omniArcAllowed) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Per-frame directional breakaway thrust while encircled.
     * Returns true when any thrust command was issued this frame.
     */
    boolean applyBreakawayThrust(CombatEngineAPI engine, ShipwideAIFlags flags,
            float now, boolean isRecovering, float escapeAngle) {
        if (isRecovering || flags.hasFlag(AIFlags.AVOIDING_BORDER)) {
            return false;
        }
        if (hasBlockingShipAlongAngle(engine, escapeAngle, now)) {
            return false;
        }

        float relEscapeDeg = MathUtils.getShortestRotation(ship.getFacing(), escapeAngle);
        double rad = Math.toRadians(relEscapeDeg);
        float forwardComp = (float) Math.cos(rad);
        float leftComp = (float) Math.sin(rad);

        boolean issuedThrust = false;
        if (forwardComp > 0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS);
            ship.blockCommandForOneFrame(ShipCommand.DECELERATE);
            ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
            issuedThrust = true;
        } else if (forwardComp < -0.45f) {
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE);
            ship.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0);
            issuedThrust = true;
        }

        if (leftComp > 0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT);
            ship.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
            issuedThrust = true;
        } else if (leftComp < -0.35f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT);
            ship.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
            issuedThrust = true;
        }
        return issuedThrust;
    }

    private boolean hasNearbyAllyCollisionRisk(CombatEngineAPI engine, float now) {
        if (now < nextAllyRiskCheckTime) {
            return cachedAllyRisk;
        }
        nextAllyRiskCheckTime = now + COLLISION_SCAN_INTERVAL;

        List<ShipAPI> ships = engine.getShips();
        if (ships == null || ships.isEmpty()) {
            cachedAllyRisk = false;
            return false;
        }
        int owner = ship.getOwner();
        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;
        float ownRadius = ship.getCollisionRadius();
        for (int i = 0; i < ships.size(); i++) {
            ShipAPI ally = ships.get(i);
            if (ally == null || ally == ship || ally.getOwner() != owner
                    || !ally.isAlive() || ally.isHulk() || ally.isFighter()) {
                continue;
            }
            float minDist = ownRadius + ally.getCollisionRadius() + 90f;
            float dx = ally.getLocation().x - sx;
            float dy = ally.getLocation().y - sy;
            if (dx * dx + dy * dy < minDist * minDist) {
                cachedAllyRisk = true;
                return true;
            }
        }
        cachedAllyRisk = false;
        return false;
    }

    private boolean hasBlockingShipAlongAngle(CombatEngineAPI engine, float worldAngleDeg, float now) {
        if (now < nextBlockCheckTime
                && Math.abs(MathUtils.getShortestRotation(cachedBlockAngle, worldAngleDeg)) < 15f) {
            return cachedBlocked;
        }
        nextBlockCheckTime = now + COLLISION_SCAN_INTERVAL;
        cachedBlockAngle = worldAngleDeg;

        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;
        float ownRadius = ship.getCollisionRadius();

        List<ShipAPI> ships = engine.getShips();
        if (ships != null) {
            for (int i = 0; i < ships.size(); i++) {
                ShipAPI other = ships.get(i);
                if (other == null || other == ship || other.isFighter()) {
                    continue;
                }
                if (!other.isAlive() && !other.isHulk()) {
                    continue;
                }
                float minDist = ownRadius + other.getCollisionRadius() + (other.isHulk() ? 95f : 110f);
                float dx = other.getLocation().x - sx;
                float dy = other.getLocation().y - sy;
                if (dx * dx + dy * dy < minDist * minDist) {
                    float angleToOther = VectorUtils.getAngle(ship.getLocation(), other.getLocation());
                    if (Math.abs(MathUtils.getShortestRotation(worldAngleDeg, angleToOther)) < 48f) {
                        cachedBlocked = true;
                        return true;
                    }
                }
            }
        }

        List<CombatEntityAPI> asteroids = engine.getAsteroids();
        if (asteroids != null && !asteroids.isEmpty()) {
            AsteroidBounds bounds = getOrCreateAsteroidBounds(engine);
            bounds.refreshIfNeeded(engine, now);
            float pad = ownRadius + bounds.maxRadius + 250f;
            if (!bounds.empty
                    && sx >= bounds.minX - pad && sx <= bounds.maxX + pad
                    && sy >= bounds.minY - pad && sy <= bounds.maxY + pad) {
                for (int i = 0; i < asteroids.size(); i++) {
                    CombatEntityAPI ast = asteroids.get(i);
                    if (ast == null || ast.getCollisionRadius() < 15f) {
                        continue;
                    }
                    float minDist = ownRadius + ast.getCollisionRadius() + 75f;
                    float dx = ast.getLocation().x - sx;
                    float dy = ast.getLocation().y - sy;
                    if (dx * dx + dy * dy < minDist * minDist) {
                        float angleToAst = VectorUtils.getAngle(ship.getLocation(), ast.getLocation());
                        if (Math.abs(MathUtils.getShortestRotation(worldAngleDeg, angleToAst)) < 42f) {
                            cachedBlocked = true;
                            return true;
                        }
                    }
                }
            }
        }

        cachedBlocked = false;
        return false;
    }

    /**
     * Swept-circle corridor lookahead along moveAngle scaled to the ship's braking distance
     * (v^2 / 2a, clamped 220..750su) so high-speed Attitude Jets burns yield early to allies,
     * hulks, or asteroids lying downrange.
     */
    private boolean hasBlockedStraightCorridor(CombatEngineAPI engine, float worldAngleDeg,
            float now, ShipAPI ignoreTarget) {
        if (now < nextCorridorCheckTime
                && Math.abs(MathUtils.getShortestRotation(cachedCorridorAngle, worldAngleDeg)) < 12f) {
            return cachedCorridorBlocked;
        }
        nextCorridorCheckTime = now + COLLISION_SCAN_INTERVAL;
        cachedCorridorAngle = worldAngleDeg;

        double rad = Math.toRadians(worldAngleDeg);
        float dirX = (float) Math.cos(rad);
        float dirY = (float) Math.sin(rad);
        float perpX = -dirY;
        float perpY = dirX;

        float curSpeed = ship.getVelocity() != null ? ship.getVelocity().length() : 0f;
        float projSpeed = Math.max(curSpeed, ship.getMaxSpeed());
        float decel = Math.max(10f, ship.getDeceleration());
        float stoppingDist = (projSpeed * projSpeed) / (2f * decel);
        float lookahead = Math.max(180f, Math.min(600f, stoppingDist + 80f));

        float sx = ship.getLocation().x;
        float sy = ship.getLocation().y;
        float ownHalfW = projectedHalfWidth(ship, perpX, perpY);

        List<ShipAPI> ships = engine.getShips();
        if (ships != null) {
            for (int i = 0; i < ships.size(); i++) {
                ShipAPI other = ships.get(i);
                if (other == null || other == ship || other == ignoreTarget || other.isFighter()) {
                    continue;
                }
                if (!other.isAlive() && !other.isHulk()) {
                    continue;
                }
                float otherR = other.getCollisionRadius();
                float dx = other.getLocation().x - sx;
                float dy = other.getLocation().y - sy;
                float along = dx * dirX + dy * dirY;
                if (along < -otherR || along > lookahead + otherR) {
                    continue;
                }
                float otherHalfW = projectedHalfWidth(other, perpX, perpY);
                float perp = Math.abs(dx * perpX + dy * perpY);
                float clearR = ownHalfW + otherHalfW + (other.isHulk() ? 35f : 45f);
                if (perp < clearR) {
                    cachedCorridorBlocked = true;
                    return true;
                }
            }
        }

        List<CombatEntityAPI> asteroids = engine.getAsteroids();
        if (asteroids != null && !asteroids.isEmpty()) {
            AsteroidBounds bounds = getOrCreateAsteroidBounds(engine);
            bounds.refreshIfNeeded(engine, now);
            float pad = ownHalfW + bounds.maxRadius + lookahead + 100f;
            if (!bounds.empty
                    && sx >= bounds.minX - pad && sx <= bounds.maxX + pad
                    && sy >= bounds.minY - pad && sy <= bounds.maxY + pad) {
                for (int i = 0; i < asteroids.size(); i++) {
                    CombatEntityAPI ast = asteroids.get(i);
                    if (ast == null || ast.getCollisionRadius() < 15f) {
                        continue;
                    }
                    float astR = ast.getCollisionRadius();
                    float dx = ast.getLocation().x - sx;
                    float dy = ast.getLocation().y - sy;
                    float along = dx * dirX + dy * dirY;
                    if (along < -astR || along > lookahead + astR) {
                        continue;
                    }
                    float perp = Math.abs(dx * perpX + dy * perpY);
                    float clearR = ownHalfW + astR + 30f;
                    if (perp < clearR) {
                        cachedCorridorBlocked = true;
                        return true;
                    }
                }
            }
        }

        cachedCorridorBlocked = false;
        return false;
    }

    /**
     * Computes a ship's true half-width projected onto unit axis (perpX, perpY) using sprite
     * dimensions instead of circular collisionRadius so slender ORA hulls flying side-by-side
     * do not falsely block each other's straight-line corridor.
     */
    private static float projectedHalfWidth(ShipAPI s, float perpX, float perpY) {
        if (s == null) {
            return 0f;
        }
        if (s.getSpriteAPI() == null) {
            return s.getCollisionRadius();
        }
        float halfW = s.getSpriteAPI().getWidth() * 0.5f;
        float halfL = s.getSpriteAPI().getHeight() * 0.5f;
        if (halfW <= 0f || halfL <= 0f) {
            return s.getCollisionRadius();
        }
        double fRad = Math.toRadians(s.getFacing());
        float fwdX = (float) Math.cos(fRad);
        float fwdY = (float) Math.sin(fRad);
        float sideX = -fwdY;
        float sideY = fwdX;
        return halfL * Math.abs(fwdX * perpX + fwdY * perpY)
                + halfW * Math.abs(sideX * perpX + sideY * perpY);
    }

    private static AsteroidBounds getOrCreateAsteroidBounds(CombatEngineAPI engine) {
        Object existing = engine.getCustomData().get(ASTEROID_BOUNDS_KEY);
        if (existing instanceof AsteroidBounds) {
            return (AsteroidBounds) existing;
        }
        AsteroidBounds bounds = new AsteroidBounds();
        engine.getCustomData().put(ASTEROID_BOUNDS_KEY, bounds);
        return bounds;
    }

    static boolean isEmergencyArmorCollapse(ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (lockedSide == 0) {
            return false;
        }
        float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float otherArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        return activeArmor < 0.25f && (otherArmor - activeArmor) >= 0.25f;
    }

    static boolean shouldAllowTimedFlip(ORA_broadsideShipAI.Blackboard b, int lockedSide, float flipCooldown) {
        if (flipCooldown > 0f) {
            return false;
        }
        float activeCore = (lockedSide > 0) ? b.leftCoreScore : b.rightCoreScore;
        float otherCore = (lockedSide > 0) ? b.rightCoreScore : b.leftCoreScore;
        boolean targetCrossedFar = (lockedSide > 0 && b.targetRelBearing < -55f)
                || (lockedSide < 0 && b.targetRelBearing > 55f);
        return (otherCore - activeCore) >= 0.25f || targetCrossedFar;
    }

    static int pickFreshFlankForTarget(ORA_broadsideShipAI.Blackboard b, float relBearingToTarget) {
        if (Math.abs(b.leftArmor - b.rightArmor) < 0.15f) {
            return (relBearingToTarget >= 0f) ? 1 : -1;
        }
        return (b.leftArmor >= b.rightArmor) ? 1 : -1;
    }

    static int pickDefensiveSide(ORA_broadsideShipAI.Blackboard b) {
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

    static boolean shouldBreakLockForFlip(ORA_broadsideShipAI.Blackboard b, int lockedSide, float flipCooldown) {
        if (flipCooldown > 0f) {
            return false;
        }
        float activeArmor = (lockedSide > 0) ? b.leftArmor : b.rightArmor;
        float otherArmor = (lockedSide > 0) ? b.rightArmor : b.leftArmor;
        float activePower = (lockedSide > 0) ? b.leftPower : b.rightPower;
        float otherPower = (lockedSide > 0) ? b.rightPower : b.leftPower;

        boolean armorCollapse = activeArmor < 0.35f && (otherArmor - activeArmor) >= 0.25f
                && (b.shieldsOff || b.fluxLevel > 0.40f);
        boolean weaponLoss = otherPower > 1f && activePower < otherPower * 0.60f;
        boolean targetCrossed = (lockedSide > 0 && b.targetRelBearing < -55f)
                || (lockedSide < 0 && b.targetRelBearing > 55f);

        // Compare core weapon+armor scores (WITHOUT the bearing tie-breaker) so equal flanks never thrash
        float activeCore = (lockedSide > 0) ? b.leftCoreScore : b.rightCoreScore;
        float otherCore = (lockedSide > 0) ? b.rightCoreScore : b.leftCoreScore;
        return armorCollapse || weaponLoss || (targetCrossed && (otherCore - activeCore) >= 0.30f);
    }

    static boolean isFlipCrossfireSafe(ORA_broadsideShipAI.Blackboard b, int newSide) {
        if (!b.inCrossfire) {
            return true;
        }
        float backArmorAfterFlip = (newSide > 0) ? b.rightArmor : b.leftArmor;
        float crossfireThreat = (b.targetRelBearing >= 0f) ? b.rightThreat : b.leftThreat;
        float primarySideThreat = (b.targetRelBearing >= 0f) ? b.leftThreat : b.rightThreat;

        return !(backArmorAfterFlip < 0.35f && crossfireThreat > primarySideThreat * 0.85f);
    }

    static void clearManeuverOverrides(ShipwideAIFlags flags) {
        flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        flags.unsetFlag(AIFlags.BACK_OFF_MIN_RANGE);
        flags.unsetFlag(AIFlags.BACK_OFF_MAX_RANGE);
    }

    static void applyClampedBackOff(ShipwideAIFlags flags, float maxBroadsideRange,
            float minMult, float maxMult, float duration) {
        flags.setFlag(AIFlags.BACK_OFF, duration);
        if (maxBroadsideRange > 100f) {
            flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, duration, Float.valueOf(maxBroadsideRange * minMult));
            flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, duration, Float.valueOf(maxBroadsideRange * maxMult));
        }
    }

    /**
     * When Attitude Jets (ora_attitude) is active for transit or closing distance without
     * incoming fire, releases sideways broadside posture, rotates bow toward the travel/target
     * vector, and suppresses lateral strafing once aligned so the ship flies straight at full speed.
     */
    boolean applyStraightAttitudeAdvance(CombatEngineAPI engine, ShipwideAIFlags flags,
            float now, boolean isRecovering, float moveAngle, boolean hasMoveAngle,
            ShipAPI ignoreTarget, float fluxLevel) {
        boolean mineDanger = flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                && (flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) || fluxLevel > 0.35f || ship.getHullLevel() < 0.75f);
        if (isRecovering || !hasMoveAngle
                || flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || mineDanger
                || flags.hasFlag(AIFlags.RUN_QUICKLY)
                || flags.hasFlag(AIFlags.BACK_OFF)
                || flags.hasFlag(AIFlags.BACKING_OFF)) {
            return false;
        }
        if (hasBlockedStraightCorridor(engine, moveAngle, now, ignoreTarget)) {
            return false;
        }

        resetNudge();
        flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
        flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);

        float yawError = MathUtils.getShortestRotation(ship.getFacing(), moveAngle);
        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float brakeTol = Math.max(NUDGE_BRAKE_TOLERANCE_DEG, Math.min(8.0f, turnAccel * 0.14f));
        float stoppingAngle = (angVel * Math.abs(angVel)) / (2f * turnAccel);
        float predictedError = yawError - stoppingAngle;

        if (predictedError > brakeTol) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
            ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
        } else if (predictedError < -brakeTol) {
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
            ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
        } else if (Math.abs(yawError) <= brakeTol && Math.abs(angVel) > 3.0f) {
            if (angVel > 3.0f) {
                ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
                ship.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            } else {
                ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
                ship.giveCommand(ShipCommand.TURN_LEFT, null, 0);
            }
        }

        // Kill sideways strafe immediately during a straight Attitude Jets burn (even while turning bow onto target)
        float latVel = 0f;
        if (ship.getVelocity() != null) {
            double fRad = Math.toRadians(ship.getFacing());
            float leftX = -(float) Math.sin(fRad);
            float leftY = (float) Math.cos(fRad);
            latVel = ship.getVelocity().x * leftX + ship.getVelocity().y * leftY;
        }
        if (latVel > 8f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT);
            ship.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
        } else if (latVel < -8f) {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT);
            ship.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
        } else {
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_LEFT);
            ship.blockCommandForOneFrame(ShipCommand.STRAFE_RIGHT);
        }

        if (Math.abs(yawError) <= 55f) {
            ship.blockCommandForOneFrame(ShipCommand.DECELERATE);
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS);
            ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
        }
        return true;
    }

    static void applyBroadsideFlags(ShipwideAIFlags flags, int side,
            ShipAPI target, float targetDist, float maxBroadsideRange, float angleToTarget) {
        applyBroadsideFlags(flags, side, target, targetDist, maxBroadsideRange, angleToTarget, false);
    }

    static void applyBroadsideFlags(ShipwideAIFlags flags, int side,
            ShipAPI target, float targetDist, float maxBroadsideRange, float angleToTarget, boolean isCarrier) {
        if (side > 0) {
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_LEFT_BROADSIDE, FLAG_DURATION);
        } else if (side < 0) {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_RIGHT_BROADSIDE, FLAG_DURATION);
        }

        // Only lock sideways broadside facing when within actual gun/missile lock range (+350su carrier / +150su gunship)
        // or actively under incoming fire; outside range let BasicShipAI fly bow-forward.
        float lockBuffer = isCarrier ? 350f : 150f;
        boolean inCombatArcRange = maxBroadsideRange > 0f && targetDist <= maxBroadsideRange + lockBuffer;
        boolean underFire = flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);
        if (side != 0 && target != null && (inCombatArcRange || (underFire && targetDist <= Math.max(1800f, maxBroadsideRange + 650f)))) {
            float broadsideFacing = Misc.normalizeAngle(angleToTarget - (side * 90f));
            flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS,
                    FLAG_DURATION, Float.valueOf(broadsideFacing));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    static float ownThreatCapacity(HullSize size) {
        if (size == null) return 2.5f;
        switch (size) {
            case FRIGATE: return 1.8f;
            case DESTROYER: return 3.0f;
            case CRUISER: return 4.8f;
            case CAPITAL_SHIP: return 7.2f;
            default: return 2.5f;
        }
    }

    static ShipAPI findNearestNonIgnoredEnemy(ShipAPI ship) {
        List<ShipAPI> enemies = AIUtils.getEnemiesOnMap(ship);
        ShipAPI best = null;
        float bestDistSq = Float.MAX_VALUE;
        if (enemies != null) {
            float sx = ship.getLocation().x;
            float sy = ship.getLocation().y;
            for (int i = 0; i < enemies.size(); i++) {
                ShipAPI e = enemies.get(i);
                if (e == null || !e.isAlive() || e.isHulk() || e.isFighter() || e.isBeingIgnored(false)) {
                    continue;
                }
                float dx = e.getLocation().x - sx;
                float dy = e.getLocation().y - sy;
                float dSq = dx * dx + dy * dy;
                if (dSq < bestDistSq) {
                    bestDistSq = dSq;
                    best = e;
                }
            }
        }
        return best != null ? best : AIUtils.getNearestEnemy(ship);
    }

    static float getMaxGunRange(ShipAPI ship, boolean broadsideOnly, ORA_missileDiscipline discipline) {
        float maxGunRange = 0f;
        float maxNonLrmMissileRange = 0f;
        float maxLrmMissileRange = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return 0f;
        for (int i = 0; i < weapons.size(); i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null) continue;
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;
            if (broadsideOnly) {
                float angle = normalizeAngle(w.getSlot().getAngle());
                if (Math.abs(angle) < 15f || Math.abs(angle) > 165f) continue;
            }
            ORA_missileDiscipline.WeaponProfile prof = (discipline != null) ? discipline.findCachedProfile(w) : null;
            ORA_missileDiscipline.MissileRole role = (prof != null)
                    ? prof.role
                    : ((discipline == null) ? ORA_missileDiscipline.classifyWeaponRole(w) : ORA_missileDiscipline.MissileRole.NONE);
            if (role != ORA_missileDiscipline.MissileRole.NONE) {
                if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) continue;
                float effMissileRange = (prof != null)
                        ? prof.getLiveEffectiveRange()
                        : ORA_missileDiscipline.computeEffectiveRange(w);
                if (role == ORA_missileDiscipline.MissileRole.LONG_RANGE_HARASS) {
                    if (effMissileRange > maxLrmMissileRange) {
                        maxLrmMissileRange = effMissileRange;
                    }
                } else if (effMissileRange > maxNonLrmMissileRange) {
                    maxNonLrmMissileRange = effMissileRange;
                }
            } else if (w.getType() != WeaponType.MISSILE && w.getRange() > maxGunRange) {
                maxGunRange = w.getRange();
            }
        }
        // Missile-only broadsiders prefer non-LRM missile range so Pilum/LRMs don't hold them at 3750su;
        // only fall back to LRM range if the ship mounts neither guns nor non-LRM missiles.
        if (maxGunRange > 0f) {
            return maxGunRange;
        }
        return maxNonLrmMissileRange > 0f ? maxNonLrmMissileRange : maxLrmMissileRange;
    }

    static float computeFlankWeaponPower(ShipAPI ship, boolean leftSide,
            boolean targetShielded, boolean targetVulnerable, ORA_missileDiscipline discipline) {
        float power = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return 0f;
        for (int i = 0; i < weapons.size(); i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) {
                continue;
            }
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) {
                continue;
            }
            ORA_missileDiscipline.WeaponProfile prof = (discipline != null) ? discipline.findCachedProfile(w) : null;
            boolean isDisciplinedMissile = (prof != null)
                    || (discipline == null && ORA_missileDiscipline.classifyWeaponRole(w) != ORA_missileDiscipline.MissileRole.NONE);
            if (w.getType() == WeaponType.MISSILE && !isDisciplinedMissile) {
                continue;
            }

            float angle = normalizeAngle(w.getSlot().getAngle());
            boolean isLeftSlot = angle >= 15f && angle <= 165f;
            boolean isRightSlot = angle <= -15f && angle >= -165f;
            if ((leftSide && !isLeftSlot) || (!leftSide && !isRightSlot)) {
                continue;
            }

            float op = Math.max(1f, w.getSpec().getOrdnancePointCost(null));
            boolean guidedDoNotAim = (prof != null)
                    ? prof.guidedDoNotAim
                    : (isDisciplinedMissile && ORA_missileDiscipline.isGuidedDoNotAim(w));
            if (guidedDoNotAim) {
                // Aimed guns & unguided/poorly-guided rockets drive facing preference slightly more
                // than omni-launch guided missiles, while pure-missile broadsides still score strongly
                op *= 0.70f;
            }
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

    static boolean isPurePD(WeaponAPI w) {
        return (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY)) && !w.hasAIHint(AIHints.PD_ALSO);
    }

    static boolean isTargetShieldOn(ShipAPI target) {
        return target.getShield() != null && target.getShield().isOn();
    }

    static boolean isTargetOverloadedOrVenting(ShipAPI target) {
        return target.getFluxTracker() != null && target.getFluxTracker().isOverloadedOrVenting();
    }

    static float getTargetFluxLevel(ShipAPI target) {
        return target.getFluxTracker() != null ? target.getFluxTracker().getFluxLevel() : 0f;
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

    private void ensureArmorInteriorMask(ArmorGridAPI grid, float[][] cells) {
        if (armorMaskBuilt) {
            return;
        }
        armorMaskBuilt = true;
        int width = cells.length;
        int midX = width / 2;
        boolean[][] mask = new boolean[width][];
        int leftHits = 0;
        int rightHits = 0;

        if (ship.getExactBounds() != null) {
            ship.getExactBounds().update(ship.getLocation(), ship.getFacing());
        }
        for (int x = 0; x < width; x++) {
            float[] col = cells[x];
            if (col == null) {
                continue;
            }
            boolean[] mCol = new boolean[col.length];
            mask[x] = mCol;
            boolean isLeft = x < midX;
            boolean isRight = x > midX || (width % 2 == 0 && x >= midX);
            if (!isLeft && !isRight) {
                continue;
            }
            for (int y = 0; y < col.length; y++) {
                Vector2f cellWorld = grid.getLocation(x, y);
                if (cellWorld != null && CollisionUtils.isPointWithinBounds(cellWorld, ship)) {
                    mCol[y] = true;
                    if (isLeft) {
                        leftHits++;
                    } else {
                        rightHits++;
                    }
                }
            }
        }
        armorInteriorMask = mask;
        useLeftArmorMask = leftHits > 0;
        useRightArmorMask = rightHits > 0;
    }

    private float[] computeFlankArmorFractions(float[] out) {
        ArmorGridAPI grid = ship.getArmorGrid();
        if (grid == null || grid.getGrid() == null || grid.getMaxArmorInCell() <= 0f) {
            out[0] = 1f;
            out[1] = 1f;
            return out;
        }
        float[][] cells = grid.getGrid();
        int width = cells.length;
        if (width < 2) {
            out[0] = 1f;
            out[1] = 1f;
            return out;
        }
        ensureArmorInteriorMask(grid, cells);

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
            boolean filterSide = isLeft ? useLeftArmorMask : useRightArmorMask;
            boolean[] mCol = (filterSide && armorInteriorMask != null && x < armorInteriorMask.length)
                    ? armorInteriorMask[x] : null;
            for (int y = 0; y < col.length; y++) {
                if (mCol != null && (y >= mCol.length || !mCol[y])) {
                    continue;
                }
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
        out[0] = leftCount > 0 ? (leftSum / leftCount) : 1f;
        out[1] = rightCount > 0 ? (rightSum / rightCount) : 1f;
        return out;
    }

    static float normalizeAngle(float angle) {
        while (angle > 180f) angle -= 360f;
        while (angle <= -180f) angle += 360f;
        return angle;
    }
}
