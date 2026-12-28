package data.scripts.ai;

import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.util.Misc;
import java.util.List;
import org.lazywizard.lazylib.CollisionUtils;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Broadside weapon & flank scoring, projected mount reach, 50% sustained-DPS median
 * effective range (with point-blank floor), exclusive 4-quadrant threat scanning,
 * reversal economics guards, and lightweight hysteresis heading nudge.
 */
final class ORA_broadsideManeuver {

    static final float FLAG_DURATION = 0.75f;
    static final float DUAL_PURPOSE_PD_WEIGHT = 0.35f;
    static final float REGEN_ENERGY_LAUNCHER_WEIGHT = 0.90f;

    private static final float SHORT_RANGE_THRESHOLD = 450f;
    private static final float SHORT_RANGE_FLOOR_RATIO = 0.75f;
    private static final float SHORT_RANGE_DOMINANCE_FRAC = 0.60f;
    private static final float COLLISION_SCAN_INTERVAL = 0.11f;

    enum TacticalWeaponTier {
        DEDICATED_PD, PRIMARY_GUN, PRIMARY_ENERGY_LAUNCHER, DUAL_PURPOSE_PD, OPPORTUNISTIC_MISSILE, HARASSMENT_MISSILE
    }

    /** Zero-allocation reusable per-flank weapon range buckets. */
    private static final class FlankRangeBuckets {
        float[] gunR = new float[32], gunD = new float[32];
        float[] mslR = new float[32], mslD = new float[32];
        float[] lrmR = new float[32], lrmD = new float[32];
        int gunN, mslN, lrmN;
        float gunSum, energySum, mslSum, lrmSum;

        void reset(int capNeeded) {
            if (capNeeded > gunR.length) {
                int cap = Math.max(capNeeded, gunR.length * 2);
                gunR = new float[cap]; gunD = new float[cap];
                mslR = new float[cap]; mslD = new float[cap];
                lrmR = new float[cap]; lrmD = new float[cap];
            }
            gunN = 0; mslN = 0; lrmN = 0;
            gunSum = 0f; energySum = 0f; mslSum = 0f; lrmSum = 0f;
        }

        void add(int bucket, float range, float dps, boolean isEnergy) {
            if (range <= 0f || dps <= 0f) return;
            if (bucket == 0) {
                gunR[gunN] = range; gunD[gunN++] = dps;
                gunSum += dps;
                if (isEnergy) energySum += dps;
            } else if (bucket == 1) {
                mslR[mslN] = range; mslD[mslN++] = dps;
                mslSum += dps;
            } else {
                lrmR[lrmN] = range; lrmD[lrmN++] = dps;
                lrmSum += dps;
            }
        }

        boolean isMostlyEnergy() {
            return gunSum > 0f && energySum >= gunSum * 0.50f;
        }

        float resolveEffectiveRange() {
            if (gunN > 0 && gunSum > 0f) return computePrimaryMedianWithFloor(gunR, gunD, gunN, gunSum);
            if (mslN > 0 && mslSum > 0f) { sortDescending(mslR, mslD, mslN); return scanWeightedMedian(mslR, mslD, mslN, mslSum); }
            if (lrmN > 0 && lrmSum > 0f) { sortDescending(lrmR, lrmD, lrmN); return scanWeightedMedian(lrmR, lrmD, lrmN, lrmSum); }
            return 0f;
        }
    }

    private final ShipAPI ship;
    private final float[] flankArmorBuf = new float[]{1f, 1f};
    private final float[] bowHardpointBuf = new float[2];
    private final FlankRangeBuckets portBuckets = new FlankRangeBuckets();
    private final FlankRangeBuckets stbdBuckets = new FlankRangeBuckets();

    private boolean armorMaskBuilt = false, useLeftArmorMask = false, useRightArmorMask = false;
    private boolean[][] armorInteriorMask = null;
    private boolean nudgeActive = false, cachedAllyRisk = false, cachedCorridorRisk = false;
    private int nudgeSide = 0;
    private float nextAllyRiskCheckTime = -1f, nextCorridorRiskCheckTime = -1f, cachedCorridorAngle = 0f;

    ORA_broadsideManeuver(ShipAPI ship) {
        this.ship = ship;
    }

    void resetTransientState() {
        resetNudge();
        nextAllyRiskCheckTime = -1f;
        nextCorridorRiskCheckTime = -1f;
        cachedAllyRisk = false;
        cachedCorridorRisk = false;
    }

    void resetNudge() {
        nudgeActive = false;
        nudgeSide = 0;
    }

    void refreshStatsAndTarget(ORA_broadsideShipAI.Blackboard bb, CombatEngineAPI engine) {
        MutableShipStatsAPI st = ship.getMutableStats();
        bb.energyFluxBonusMag = (st != null && st.getEnergyWeaponFluxBasedBonusDamageMagnitude() != null)
                ? st.getEnergyWeaponFluxBasedBonusDamageMagnitude().getModifiedValue() : 0f;
        bb.hardFluxDiss = (st != null && st.getHardFluxDissipationFraction() != null)
                ? Math.max(0f, Math.min(1f, st.getHardFluxDissipationFraction().getModifiedValue())) : 0f;
        bb.shieldDmgMult = (st != null && st.getShieldDamageTakenMult() != null)
                ? Math.max(0.1f, st.getShieldDamageTakenMult().getModifiedValue()) : 1f;
        bb.armorDmgMult = (st != null && st.getArmorDamageTakenMult() != null)
                ? Math.max(0.1f, st.getArmorDamageTakenMult().getModifiedValue()) : 1f;
        ShipAPI target = ship.getShipTarget();
        if (target == null || !target.isAlive() || target.isHulk() || target.isFighter() || target.isBeingIgnored(false)) {
            target = findNearestNonIgnoredEnemy(engine, ship);
        }
        bb.primaryTarget = (target != null && target.isAlive() && !target.isHulk()) ? target : null;
        if (bb.primaryTarget != null) {
            bb.targetDist = MathUtils.getDistance(ship, bb.primaryTarget);
            bb.angleToTarget = VectorUtils.getAngle(ship.getLocation(), bb.primaryTarget.getLocation());
            bb.targetRelBearing = MathUtils.getShortestRotation(ship.getFacing(), bb.angleToTarget);
        } else {
            bb.targetDist = Float.MAX_VALUE; bb.angleToTarget = ship.getFacing(); bb.targetRelBearing = 0f;
        }
        bb.facingTarget = bb.primaryTarget;
    }

    void refreshFlankArmor(ORA_broadsideShipAI.Blackboard bb) {
        float[] armor = computeFlankArmorFractions(flankArmorBuf);
        bb.leftArmor = armor[0];
        bb.rightArmor = armor[1];
    }

    void refreshNonBroadsider(ORA_broadsideShipAI.Blackboard bb, ORA_missileDiscipline discipline) {
        float r = getMaxGunRange(ship, false, discipline);
        bb.maxOffensiveRange = r; bb.effectiveBroadsideRange = r; bb.desiredEngageRange = r;
        bb.portEffectiveRange = r; bb.stbdEffectiveRange = r; bb.defensiveRange = r;
        bb.projectedMissileRange = bb.maxMissileEngageRange;
        bb.projectedNonLrmRange = (discipline != null) ? discipline.getMaxCachedMissileRange(false) : 0f;
        bb.portAvailablePower = 0f; bb.stbdAvailablePower = 0f;
        bb.portExclusivePower = 0f; bb.stbdExclusivePower = 0f; bb.sharedPower = 0f;
        scanBowHardpoints(ship, discipline, bowHardpointBuf);
        bb.bowHardpointRange = bowHardpointBuf[0];
        bb.bowHardpointAngle = bowHardpointBuf[1];
    }

    /** Exclusive 4-quadrant threat scan + single-pass away-from-threat escape angle. */
    void scanCrossfireThreats(ORA_broadsideShipAI.Blackboard bb, ShipwideAIFlags flags) {
        float scanRadius = Math.max(1800f, bb.defensiveRange + 650f);
        bb.leftThreat = 0f; bb.rightThreat = 0f; bb.bowThreat = 0f; bb.sternThreat = 0f;
        bb.totalThreat = 0f; bb.threatenedQuadrants = 0; bb.biggestThreat = null;
        boolean hasNativeBiggest = false;
        float maxThreatWeight = 0f;

        Object customBiggest = flags.getCustom(AIFlags.BIGGEST_THREAT);
        if (customBiggest instanceof ShipAPI) {
            ShipAPI bt = (ShipAPI) customBiggest;
            if (bt.isAlive() && !bt.isHulk() && bt.getOwner() != ship.getOwner()) {
                bb.biggestThreat = bt;
                hasNativeBiggest = true;
            }
        }

        float sx = ship.getLocation().x, sy = ship.getLocation().y, ownR = ship.getCollisionRadius();
        float escX = 0f, escY = 0f;
        List<ShipAPI> allShips = (bb.engine != null) ? bb.engine.getShips() : null;
        FogOfWarAPI fog = (bb.engine != null) ? bb.engine.getFogOfWar(ship.getOwner()) : null;
        if (allShips != null) {
            for (int i = 0, size = allShips.size(); i < size; i++) {
                ShipAPI e = allShips.get(i);
                if (!isVisibleEnemy(bb.engine, ship, e, fog)) continue;
                float dx = e.getLocation().x - sx, dy = e.getLocation().y - sy;
                float maxCenter = scanRadius + ownR + e.getCollisionRadius();
                if (dx * dx + dy * dy > maxCenter * maxCenter) continue;
                float d = MathUtils.getDistance(ship, e);
                if (d > scanRadius) continue;

                float w = hullThreatWeight(e.getHullSize()) / (0.35f + d / 1000f);
                bb.totalThreat += w;
                float invHypot = 1f / Math.max(100f, (float) Math.hypot(dx, dy));
                escX -= w * dx * invHypot;
                escY -= w * dy * invHypot;

                float rel = MathUtils.getShortestRotation(ship.getFacing(),
                        VectorUtils.getAngle(ship.getLocation(), e.getLocation()));
                float absRel = Math.abs(rel);
                if (absRel <= 45f) bb.bowThreat += w;
                else if (absRel >= 135f) bb.sternThreat += w;
                else if (rel > 0f) bb.leftThreat += w;
                else bb.rightThreat += w;

                if (!hasNativeBiggest && !e.isFighter() && w > maxThreatWeight) {
                    maxThreatWeight = w;
                    bb.biggestThreat = e;
                }
            }
        }

        bb.biggestThreatBearing = (bb.biggestThreat != null)
                ? MathUtils.getShortestRotation(ship.getFacing(), VectorUtils.getAngle(ship.getLocation(), bb.biggestThreat.getLocation()))
                : bb.targetRelBearing;

        if (bb.bowThreat >= 1.25f) bb.threatenedQuadrants++;
        if (bb.sternThreat >= 1.25f) bb.threatenedQuadrants++;
        if (bb.leftThreat >= 1.5f) bb.threatenedQuadrants++;
        if (bb.rightThreat >= 1.5f) bb.threatenedQuadrants++;

        int pinnedByBorder = 0;
        if (bb.engine != null && bb.engine.getMapWidth() > 2000f && bb.engine.getMapHeight() > 2000f) {
            if (Math.abs(sx) > bb.engine.getMapWidth() * 0.5f - 900f) { pinnedByBorder++; escX += (sx > 0f ? -4f : 4f); }
            if (Math.abs(sy) > bb.engine.getMapHeight() * 0.5f - 900f) { pinnedByBorder++; escY += (sy > 0f ? -4f : 4f); }
        }

        bb.inCrossfire = bb.leftThreat >= 1.5f && bb.rightThreat >= 1.5f;
        bb.threatRatio = bb.totalThreat / Math.max(1f, ownThreatCapacity(ship.getHullSize()));

        float minArmor = Math.min(bb.leftArmor, bb.rightArmor);
        float brkFlux = Math.max(0.28f, Math.min(0.72f, 0.45f + bb.captainAgg * 0.12f + bb.hardFluxDiss * 0.25f));
        float armorAdj = (bb.armorDmgMult <= 0.80f) ? 0.08f : Math.max(0f, (1.0f - bb.armorDmgMult) * 0.40f);
        boolean multiSided = (bb.threatenedQuadrants + pinnedByBorder) >= 3 || bb.inCrossfire
                || (bb.bowThreat >= 1.5f && bb.sternThreat >= 1.5f);
        boolean underPressure = bb.fluxLevel > brkFlux || minArmor < Math.max(0.32f, 0.50f - armorAdj) || ship.getHullLevel() < 0.70f;
        bb.overwhelmed = multiSided && underPressure && bb.threatRatio >= Math.max(1.15f, 1.40f + bb.captainAgg * 0.20f);
        bb.escapeAngle = (escX * escX + escY * escY > 0.01f)
                ? Misc.normalizeAngle((float) Math.toDegrees(Math.atan2(escY, escX)))
                : Misc.normalizeAngle(ship.getFacing());
    }

    /** Projected mount hull-gap reach at 90-deg broadside: sqrt((R + rt)^2 - x^2) + s * y - rs - rt. */
    static float computeProjectedHullGapReach(ShipAPI ship, WeaponAPI w, float weaponRange, int flankSide, float targetRadius) {
        if (ship == null) return weaponRange;
        float rTarget = (targetRadius > 0f) ? targetRadius : 100f;
        float rShip = ship.getCollisionRadius();
        float x = 0f, y = 0f;
        if (w != null && w.getSlot() != null && w.getSlot().getLocation() != null) {
            Vector2f loc = w.getSlot().getLocation();
            x = loc.x; y = loc.y;
        }
        float sumR = weaponRange + rTarget;
        float under = sumR * sumR - x * x;
        float gap = (under > 0f) ? ((float) Math.sqrt(under) + flankSide * y - rShip - rTarget) : Math.max(0f, weaponRange - rShip);
        return Math.max(0f, gap);
    }

    static TacticalWeaponTier classifyTacticalTier(WeaponAPI w, boolean isDisciplinedMissile, boolean isHarass) {
        if (w == null || isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) return TacticalWeaponTier.DEDICATED_PD;
        if (isDualPurposePD(w)) return TacticalWeaponTier.DUAL_PURPOSE_PD;
        if (!isDisciplinedMissile && w.getType() != WeaponType.MISSILE) return TacticalWeaponTier.PRIMARY_GUN;
        if (isDisciplinedMissile) {
            if (isHarass) return TacticalWeaponTier.HARASSMENT_MISSILE;
            if (w.getType() == WeaponType.ENERGY && (!w.usesAmmo() || w.getAmmoPerSecond() > 0f)) return TacticalWeaponTier.PRIMARY_ENERGY_LAUNCHER;
            return TacticalWeaponTier.OPPORTUNISTIC_MISSILE;
        }
        return TacticalWeaponTier.DEDICATED_PD;
    }

    /** Single-pass zero-allocation weapon evaluation: 4-category arc split, DPS flank scoring, projected reach & 50% median. */
    void evaluateBroadsideWeapons(ORA_broadsideShipAI.Blackboard bb, ORA_missileDiscipline discipline, int lockedSide) {
        boolean targetShielded = bb.primaryTarget != null && isTargetShieldOn(bb.primaryTarget)
                && !isTargetOverloadedOrVenting(bb.primaryTarget) && getTargetFluxLevel(bb.primaryTarget) < 0.72f;
        boolean targetVuln = bb.primaryTarget != null && (!targetShielded || getTargetFluxLevel(bb.primaryTarget) >= 0.75f);
        float targetRadius = (bb.primaryTarget != null) ? bb.primaryTarget.getCollisionRadius() : 0f;

        float portExcl = 0f, stbdExcl = 0f, shared = 0f;
        float maxOffNonPd = 0f, maxOffPdAlso = 0f, projMslMax = 0f, projNonLrmMax = 0f;
        float defGun = 0f, defPd = 0f, defNonLrm = 0f, defLrm = 0f;
        float allGun = 0f, allPd = 0f, allNonLrm = 0f, allLrm = 0f;

        List<WeaponAPI> weapons = ship.getAllWeapons();
        int count = (weapons != null) ? weapons.size() : 0;
        portBuckets.reset(count);
        stbdBuckets.reset(count);

        for (int i = 0; i < count; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) continue;
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;

            boolean exhausted = w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f;
            boolean isDiscMsl = (discipline != null) ? discipline.hasMissileProfile(w) : (w.getType() == WeaponType.MISSILE);
            boolean isHarass = isDiscMsl && (discipline != null) && discipline.isLongRangeHarassWeapon(w);
            float liveMslR = isDiscMsl
                    ? ((discipline != null) ? discipline.getLiveEffectiveRangeForWeapon(w) : ORA_missileDiscipline.computeEffectiveRange(w))
                    : 0f;

            boolean inPort = isWeaponInBroadsideArc(w, 90f);
            boolean inStbd = isWeaponInBroadsideArc(w, -90f);
            boolean onSide = inPort || inStbd;

            if (!exhausted) {
                if (isDiscMsl) {
                    if (isHarass) { allLrm = Math.max(allLrm, liveMslR); if (onSide) defLrm = Math.max(defLrm, liveMslR); }
                    else { allNonLrm = Math.max(allNonLrm, liveMslR); if (onSide) defNonLrm = Math.max(defNonLrm, liveMslR); }
                } else if (w.getType() != WeaponType.MISSILE) {
                    float r = w.getRange();
                    if (isDualPurposePD(w)) { allPd = Math.max(allPd, r); if (onSide) defPd = Math.max(defPd, r); }
                    else { allGun = Math.max(allGun, r); if (onSide) defGun = Math.max(defGun, r); }
                }
            }
            if (exhausted || !onSide || (w.getType() == WeaponType.MISSILE && !isDiscMsl)) continue;

            float pwr = computeLiveFlankPowerWeight(w, bb.energyFluxBonusMag, bb.targetDist);
            if (isDualPurposePD(w)) pwr *= DUAL_PURPOSE_PD_WEIGHT;
            if (isDiscMsl && discipline != null && discipline.isGuidedDoNotAimWeapon(w)) pwr *= 0.70f;
            DamageType dt = w.getDamageType();
            if (targetShielded && dt == DamageType.KINETIC) pwr *= 1.30f;
            else if (targetVuln && (dt == DamageType.HIGH_EXPLOSIVE || dt == DamageType.FRAGMENTATION)) pwr *= 1.35f;

            if (inPort && inStbd) shared += pwr;
            else if (inPort) portExcl += pwr;
            else stbdExcl += pwr;

            if (isDiscMsl) {
                if (inPort) {
                    float rp = computeProjectedHullGapReach(ship, w, liveMslR, 1, targetRadius);
                    projMslMax = Math.max(projMslMax, rp);
                    if (!isHarass) projNonLrmMax = Math.max(projNonLrmMax, rp);
                }
                if (inStbd) {
                    float rs = computeProjectedHullGapReach(ship, w, liveMslR, -1, targetRadius);
                    projMslMax = Math.max(projMslMax, rs);
                    if (!isHarass) projNonLrmMax = Math.max(projNonLrmMax, rs);
                }
            }

            TacticalWeaponTier tier = classifyTacticalTier(w, isDiscMsl, isHarass);
            int bucket = -1;
            float baseRange = 0f;
            float tierDps = computeSustainedDpsWeight(w);
            boolean dualPd = false;
            switch (tier) {
                case PRIMARY_GUN: bucket = 0; baseRange = w.getRange(); break;
                case PRIMARY_ENERGY_LAUNCHER: bucket = 0; baseRange = liveMslR; tierDps *= REGEN_ENERGY_LAUNCHER_WEIGHT; break;
                case DUAL_PURPOSE_PD: bucket = 0; baseRange = w.getRange(); tierDps *= DUAL_PURPOSE_PD_WEIGHT; dualPd = true; break;
                case OPPORTUNISTIC_MISSILE: bucket = 1; baseRange = liveMslR; break;
                case HARASSMENT_MISSILE: bucket = 2; baseRange = liveMslR; break;
                default: break;
            }
            if (bucket < 0) continue;

            boolean isEnergy = (w.getType() == WeaponType.ENERGY);
            if (inPort) {
                float rp = computeProjectedHullGapReach(ship, w, baseRange, 1, targetRadius);
                if (dualPd) maxOffPdAlso = Math.max(maxOffPdAlso, rp); else maxOffNonPd = Math.max(maxOffNonPd, rp);
                portBuckets.add(bucket, rp, tierDps, isEnergy);
            }
            if (inStbd) {
                float rs = computeProjectedHullGapReach(ship, w, baseRange, -1, targetRadius);
                if (dualPd) maxOffPdAlso = Math.max(maxOffPdAlso, rs); else maxOffNonPd = Math.max(maxOffNonPd, rs);
                stbdBuckets.add(bucket, rs, tierDps, isEnergy);
            }
        }

        bb.portExclusivePower = portExcl;
        bb.stbdExclusivePower = stbdExcl;
        bb.sharedPower = shared;
        bb.portAvailablePower = portExcl + shared;
        bb.stbdAvailablePower = stbdExcl + shared;
        bb.portMostlyEnergy = portBuckets.isMostlyEnergy();
        bb.stbdMostlyEnergy = stbdBuckets.isMostlyEnergy();

        float maxOff = (maxOffNonPd > 0f) ? maxOffNonPd : maxOffPdAlso;
        bb.defensiveRange = firstPositive(defGun, defNonLrm, defPd, defLrm, allGun, allNonLrm, allPd, allLrm, maxOff);
        bb.projectedMissileRange = projMslMax;
        bb.projectedNonLrmRange = projNonLrmMax;
        bb.maxOffensiveRange = (maxOff > 0f) ? maxOff : bb.defensiveRange;
        bb.portEffectiveRange = portBuckets.resolveEffectiveRange();
        bb.stbdEffectiveRange = stbdBuckets.resolveEffectiveRange();

        float armorW = (bb.shieldsOff || bb.fluxLevel > 0.45f) ? 1.35f : 0.65f;
        float totalExcl = portExcl + stbdExcl;
        if (totalExcl > 0.1f) {
            bb.leftCoreScore = (portExcl / totalExcl) * 2.0f + bb.leftArmor * armorW;
            bb.rightCoreScore = (stbdExcl / totalExcl) * 2.0f + bb.rightArmor * armorW;
        } else {
            bb.leftCoreScore = 1.0f + bb.leftArmor * armorW;
            bb.rightCoreScore = 1.0f + bb.rightArmor * armorW;
        }
        float leftScore = bb.leftCoreScore + (bb.targetRelBearing > 12f ? 0.25f : 0f);
        float rightScore = bb.rightCoreScore + (bb.targetRelBearing < -12f ? 0.25f : 0f);
        bb.desiredSide = (leftScore >= rightScore) ? 1 : -1;
        syncActiveEffectiveRange(bb, lockedSide);
    }

    static void syncActiveEffectiveRange(ORA_broadsideShipAI.Blackboard bb, int lockedSide) {
        int activeSide = (lockedSide != 0) ? lockedSide : bb.desiredSide;
        float eff = Math.max(0f, (activeSide > 0) ? bb.portEffectiveRange : bb.stbdEffectiveRange);
        bb.effectiveBroadsideRange = eff;
        if (eff <= 0f) {
            bb.desiredEngageRange = 0f;
            return;
        }
        float mult = Math.max(0.78f, Math.min(1.08f, 0.95f - bb.captainAgg * 0.12f));
        float desired = eff * mult;
        boolean mostlyEnergy = (activeSide > 0) ? bb.portMostlyEnergy : bb.stbdMostlyEnergy;
        if (bb.energyFluxBonusMag > 0.10f && bb.captainAgg >= 0f && mostlyEnergy) {
            desired = Math.min(desired, bb.captainAgg >= 0.4f ? 680f : 760f);
        }
        bb.desiredEngageRange = desired;
    }

    /** Exact 50% sustained-DPS median; point-blank (<450su) weapons cannot pull below 0.75 * maxPrimary unless >= 60% DPS. */
    private static float computePrimaryMedianWithFloor(float[] ranges, float[] dps, int count, float totalDps) {
        if (count <= 0 || totalDps <= 0f) return 0f;
        if (count == 1) return ranges[0];
        sortDescending(ranges, dps, count);
        float median = scanWeightedMedian(ranges, dps, count, totalDps);
        float shortDps = 0f;
        int longCount = 0;
        for (int i = 0; i < count; i++) {
            if (ranges[i] < SHORT_RANGE_THRESHOLD) shortDps += dps[i];
            else longCount++;
        }
        if (shortDps > 0f && shortDps < totalDps * SHORT_RANGE_DOMINANCE_FRAC && longCount > 0) {
            float floor = Math.min(scanWeightedMedian(ranges, dps, longCount, totalDps - shortDps),
                    ranges[0] * SHORT_RANGE_FLOOR_RATIO);
            if (median < floor) median = floor;
        }
        return median;
    }

    private static float scanWeightedMedian(float[] ranges, float[] dps, int count, float totalDps) {
        float target = totalDps * 0.50f, accum = 0f;
        for (int i = 0; i < count; i++) {
            accum += dps[i];
            while (i + 1 < count && ranges[i + 1] == ranges[i]) accum += dps[++i];
            if (accum >= target) return ranges[i];
        }
        return ranges[count - 1];
    }

    /** Zero-allocation in-place descending insertion sort (optimal for small per-ship weapon counts). */
    private static void sortDescending(float[] ranges, float[] weights, int n) {
        for (int i = 1; i < n; i++) {
            float keyR = ranges[i], keyW = weights[i];
            int j = i - 1;
            while (j >= 0 && ranges[j] < keyR) {
                ranges[j + 1] = ranges[j];
                weights[j + 1] = weights[j];
                j--;
            }
            ranges[j + 1] = keyR;
            weights[j + 1] = keyW;
        }
    }

    static float computeSustainedDpsWeight(WeaponAPI w) {
        if (w.getDerivedStats() != null) {
            float s = w.getDerivedStats().getSustainedDps();
            if (s > 0.1f) return s;
            float d = w.getDerivedStats().getDps();
            if (d > 0.1f) return d;
            float p = w.getDerivedStats().getDamagePerShot();
            if (p > 0.1f) return p / Math.max(0.5f, w.getCooldown());
        }
        return ((w.getSpec() != null) ? Math.max(1f, w.getSpec().getOrdnancePointCost(null)) : 4f) * 15f;
    }

    static float computeLiveFlankPowerWeight(WeaponAPI w, float energyFluxBonusMag, float targetDist) {
        float pwr = computeSustainedDpsWeight(w);
        if (energyFluxBonusMag > 0.10f && w.getType() == WeaponType.ENERGY && targetDist <= 850f) {
            pwr *= (1.0f + energyFluxBonusMag * Math.max(0f, Math.min(1f, (900f - targetDist) / 300f)));
        }
        return Math.max(1f, pwr);
    }

    /** Soft physics-damped broadside heading nudge; unconditionally yields on backoff/run/border/mine/ally risk. */
    boolean applySoftBroadsideHeadingNudge(CombatEngineAPI engine, ShipwideAIFlags flags, float now,
            int lockedSide, ShipAPI target, float maxNudgeRange, boolean isCarrier) {
        if (lockedSide == 0 || target == null || !target.isAlive() || target.isHulk() || maxNudgeRange <= 0f) {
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
        if (signedBrg < (isCarrier ? -25f : 5f) || signedBrg > 155f) {
            nudgeActive = false;
            return false;
        }

        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float brakeTol = Math.max(3.0f, Math.min(8.0f, turnAccel * 0.14f));
        if (nudgeActive) {
            if (signedBrg >= 81f && signedBrg <= 99f) {
                if (Math.abs(angVel) <= 4.0f) { nudgeActive = false; return false; }
                issueTurn(angVel < 0f);
                return true;
            }
        } else {
            if (signedBrg >= 75f && signedBrg <= 105f) return false;
            nudgeActive = true;
        }

        float desiredFacing = Misc.normalizeAngle(angleToTarget - (lockedSide * 90f));
        float predictedErr = MathUtils.getShortestRotation(ship.getFacing(), desiredFacing)
                - (angVel * Math.abs(angVel)) / (2f * turnAccel);
        if (predictedErr > brakeTol) { issueTurn(true); return true; }
        if (predictedErr < -brakeTol) { issueTurn(false); return true; }
        return false;
    }

    /**
     * Aligns ship bow along crossingAngle before weapon aiming kicks in during transit or approach,
     * damping sideways drift and holding forward thrust once roughly aligned. Yields cleanly on
     * escape, border, real mine threat, or close forward obstacle collision risk.
     */
    boolean applyCrossingSteering(CombatEngineAPI engine, ShipwideAIFlags flags, float now,
            float crossingAngle, ShipAPI ignoreTarget, float fluxLevel, float stopCheckDist) {
        if (ship == null || flags == null || Float.isNaN(crossingAngle)) return false;
        boolean mineDanger = flags.hasFlag(AIFlags.HAS_POTENTIAL_MINE_TRIGGER_NEARBY)
                && (flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) || fluxLevel > 0.35f || ship.getHullLevel() < 0.75f);
        if (mineDanger || flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY) || flags.hasFlag(AIFlags.AVOIDING_BORDER)
                || hasNearbyAllyCollisionRisk(engine, now)
                || hasForwardCorridorCollisionRisk(engine, now, crossingAngle, ignoreTarget)) {
            return false;
        }

        resetNudge();
        float yawErr = MathUtils.getShortestRotation(ship.getFacing(), crossingAngle);
        float angVel = ship.getAngularVelocity();
        float turnAccel = Math.max(5f, ship.getTurnAcceleration());
        float turnDecel = Math.max(5f, ship.getTurnDeceleration());
        float brakeTol = Math.max(2.5f, Math.min(7.0f, turnAccel * 0.14f));
        float stoppingAngle = (angVel * Math.abs(angVel)) / (2f * turnDecel);
        float predictedErr = yawErr - stoppingAngle;

        if (predictedErr > brakeTol) {
            issueTurn(true);
        } else if (predictedErr < -brakeTol) {
            issueTurn(false);
        } else if (Math.abs(angVel) > 3.5f) {
            issueTurn(angVel < 0f);
        } else {
            // Hold deadband so StrafeTargetManeuverV2 cannot twist nose toward weapon aim on idle frames
            ship.blockCommandForOneFrame(ShipCommand.TURN_LEFT);
            ship.blockCommandForOneFrame(ShipCommand.TURN_RIGHT);
        }

        boolean jetActive = ship.getSystem() != null
                && (ship.getSystem().isActive() || ship.getSystem().isChargeup());
        if (jetActive || Math.abs(yawErr) <= 55f) {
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
        }

        float curSpeed = (ship.getVelocity() != null) ? ship.getVelocity().length() : 0f;
        float decel = Math.max(8f, ship.getDeceleration());
        float stopDist = (curSpeed * curSpeed) / (2f * decel);
        boolean allowAccel = Float.isNaN(stopCheckDist) || stopCheckDist > stopDist + 220f;
        if (Math.abs(yawErr) > 95f) {
            // Avoid thrusting in the wrong direction while turning nose onto crossing course
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE);
        } else if (Math.abs(yawErr) <= 45f && allowAccel) {
            ship.blockCommandForOneFrame(ShipCommand.DECELERATE);
            ship.blockCommandForOneFrame(ShipCommand.ACCELERATE_BACKWARDS);
            ship.giveCommand(ShipCommand.ACCELERATE, null, 0);
        }
        return true;
    }

    private boolean hasForwardCorridorCollisionRisk(CombatEngineAPI engine, float now,
            float worldAngleDeg, ShipAPI ignoreTarget) {
        if (now < nextCorridorRiskCheckTime
                && Math.abs(MathUtils.getShortestRotation(cachedCorridorAngle, worldAngleDeg)) < 12f) {
            return cachedCorridorRisk;
        }
        nextCorridorRiskCheckTime = now + COLLISION_SCAN_INTERVAL;
        cachedCorridorAngle = worldAngleDeg;
        List<ShipAPI> ships = (engine != null) ? engine.getShips() : null;
        if (ships == null || ships.isEmpty() || ship.getLocation() == null) {
            cachedCorridorRisk = false;
            return false;
        }
        double rad = Math.toRadians(worldAngleDeg);
        float dirX = (float) Math.cos(rad), dirY = (float) Math.sin(rad);
        float perpX = -dirY, perpY = dirX;
        float curSpeed = (ship.getVelocity() != null) ? ship.getVelocity().length() : 0f;
        float decel = Math.max(8f, ship.getDeceleration());
        float lookahead = Math.max(150f, Math.min(480f, (curSpeed * curSpeed) / (2f * decel) + 120f));
        float sx = ship.getLocation().x, sy = ship.getLocation().y;
        float ownR = ship.getCollisionRadius();

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI other = ships.get(i);
            if (other == null || other == ship || other == ignoreTarget || other.isFighter()) continue;
            if (!other.isAlive() && !other.isHulk()) continue;
            if (other.getLocation() == null) continue;
            float otherR = other.getCollisionRadius();
            float dx = other.getLocation().x - sx, dy = other.getLocation().y - sy;
            float along = dx * dirX + dy * dirY;
            if (along < 0f || along > lookahead + ownR + otherR) continue;
            float perp = Math.abs(dx * perpX + dy * perpY);
            if (perp < ownR * 0.70f + otherR * 0.85f + 35f) {
                cachedCorridorRisk = true;
                return true;
            }
        }
        cachedCorridorRisk = false;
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
            if (ally == null || ally == ship || ally.getOwner() != owner || !ally.isAlive() || ally.isHulk() || ally.isFighter()) continue;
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

    private static boolean areBothFlanksHealthyAndEqual(ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (b.leftArmor < 0.75f || b.rightArmor < 0.75f) return false;
        float availRatio = Math.min(b.portAvailablePower, b.stbdAvailablePower)
                / Math.max(1f, Math.max(b.portAvailablePower, b.stbdAvailablePower));
        float maxExcl = Math.max(b.portExclusivePower, b.stbdExclusivePower);
        float exclRatio = (maxExcl > 0.1f) ? (Math.min(b.portExclusivePower, b.stbdExclusivePower) / maxExcl) : 1.0f;
        return availRatio >= 0.85f && exclRatio >= 0.85f;
    }

    private static boolean isTargetFarBehindOppositeFlankSafe(ShipAPI ship, ORA_broadsideShipAI.Blackboard b, int lockedSide) {
        if (b.inCrossfire || b.flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE) || ship.getSinceLastDamageTaken() <= 2.0f) return false;
        float oppBrg = -b.targetRelBearing * lockedSide;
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
        if (areBothFlanksHealthyAndEqual(b, lockedSide)) return isTargetFarBehindOppositeFlankSafe(ship, b, lockedSide);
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
        if (areBothFlanksHealthyAndEqual(b, lockedSide)) return false;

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
        return (Math.abs(b.leftArmor - b.rightArmor) < 0.15f) ? (relBearing >= 0f ? 1 : -1) : (b.leftArmor >= b.rightArmor ? 1 : -1);
    }

    static int pickDefensiveSide(ORA_broadsideShipAI.Blackboard b) {
        boolean towardTgt = !(b.biggestThreat != null && b.primaryTarget != null && b.biggestThreat != b.primaryTarget
                && Math.abs(MathUtils.getShortestRotation(b.biggestThreatBearing, b.targetRelBearing)) > 90f);
        if (Math.abs(b.leftArmor - b.rightArmor) < 0.15f) return (b.targetRelBearing >= 0f) ? 1 : -1;
        int fresher = (b.leftArmor >= b.rightArmor) ? 1 : -1;
        return towardTgt ? fresher : -fresher;
    }

    // AI flag coaching & weapon/target/armor utilities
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
            flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                    Float.valueOf(Misc.normalizeAngle(crossingAngle)));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    static void applyClampedBackOff(ShipwideAIFlags flags, float range, float minMult, float maxMult, float duration) {
        flags.setFlag(AIFlags.BACK_OFF, duration);
        if (range > 100f) {
            flags.setFlag(AIFlags.BACK_OFF_MIN_RANGE, duration, Float.valueOf(range * minMult));
            flags.setFlag(AIFlags.BACK_OFF_MAX_RANGE, duration, Float.valueOf(range * maxMult));
        }
    }

    static void applyBroadsideFlags(ShipwideAIFlags flags, int side, ShipAPI target,
            float targetDist, float preferEnvelope, float facingEnvelope, float angleToTarget) {
        boolean inPrefer = side != 0 && target != null && preferEnvelope > 0f && targetDist <= preferEnvelope;
        if (inPrefer && side > 0) {
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_LEFT_BROADSIDE, FLAG_DURATION);
        } else if (inPrefer && side < 0) {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            flags.setFlag(AIFlags.PREFER_RIGHT_BROADSIDE, FLAG_DURATION);
        } else {
            flags.unsetFlag(AIFlags.PREFER_LEFT_BROADSIDE);
            flags.unsetFlag(AIFlags.PREFER_RIGHT_BROADSIDE);
        }
        if (side != 0 && target != null && facingEnvelope > 0f && targetDist <= facingEnvelope) {
            flags.setFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS, FLAG_DURATION,
                    Float.valueOf(Misc.normalizeAngle(angleToTarget - (side * 90f))));
        } else {
            flags.unsetFlag(AIFlags.FACING_OVERRIDE_FOR_MOVE_AND_ESCORT_MANEUVERS);
        }
    }

    static void scanBowHardpoints(ShipAPI ship, ORA_missileDiscipline discipline, float[] out) {
        out[0] = 0f; out[1] = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return;
        float maxR = 0f, angleSum = 0f, weightSum = 0f;
        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) continue;
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) continue;
            float slotAngle = normalizeAngle(w.getSlot().getAngle());
            if (Math.abs(slotAngle) > 20f || (!w.getSlot().isHardpoint() && w.getSlot().getArc() > 30f)) continue;
            if (w.hasAIHint(AIHints.DO_NOT_AIM) || (discipline != null && discipline.isGuidedDoNotAimWeapon(w))) continue;
            float r = (discipline != null && discipline.hasMissileProfile(w)) ? discipline.getLiveEffectiveRangeForWeapon(w) : w.getRange();
            if (r > maxR) maxR = r;
            float op = Math.max(1f, w.getSpec().getOrdnancePointCost(null));
            angleSum += slotAngle * op;
            weightSum += op;
        }
        out[0] = maxR;
        out[1] = weightSum > 0f ? (angleSum / weightSum) : 0f;
    }

    static float getMaxGunRange(ShipAPI ship, boolean broadsideOnly, ORA_missileDiscipline discipline) {
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null || weapons.isEmpty()) return 0f;
        float maxGun = 0f, maxPd = 0f, maxNonLrm = 0f, maxLrm = 0f;
        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null) continue;
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;
            if (broadsideOnly && !canCoverBroadside(w, 1) && !canCoverBroadside(w, -1)) continue;
            boolean isDiscMsl = (discipline != null) ? discipline.hasMissileProfile(w) : (w.getType() == WeaponType.MISSILE);
            if (isDiscMsl) {
                if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) continue;
                float r = (discipline != null) ? discipline.getLiveEffectiveRangeForWeapon(w) : ORA_missileDiscipline.computeEffectiveRange(w);
                if (discipline != null && discipline.isLongRangeHarassWeapon(w)) maxLrm = Math.max(maxLrm, r);
                else maxNonLrm = Math.max(maxNonLrm, r);
            } else if (w.getType() != WeaponType.MISSILE) {
                if (isDualPurposePD(w)) maxPd = Math.max(maxPd, w.getRange());
                else maxGun = Math.max(maxGun, w.getRange());
            }
        }
        return firstPositive(maxGun, maxNonLrm, maxPd, maxLrm, 0f, 0f, 0f, 0f, 0f);
    }

    static ShipAPI findNearestNonIgnoredEnemy(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null || ship.getLocation() == null) return null;
        List<ShipAPI> allShips = engine.getShips();
        if (allShips == null || allShips.isEmpty()) return null;
        FogOfWarAPI fog = engine.getFogOfWar(ship.getOwner());
        ShipAPI bestNonIgnored = null, bestAny = null;
        float bestNonIgnoredSq = Float.MAX_VALUE, bestAnySq = Float.MAX_VALUE;
        float sx = ship.getLocation().x, sy = ship.getLocation().y;
        for (int i = 0, size = allShips.size(); i < size; i++) {
            ShipAPI e = allShips.get(i);
            if (!isVisibleEnemy(engine, ship, e, fog)) continue;
            float dx = e.getLocation().x - sx, dy = e.getLocation().y - sy;
            float dSq = dx * dx + dy * dy;
            if (dSq < bestAnySq) { bestAnySq = dSq; bestAny = e; }
            if (!e.isFighter() && !e.isBeingIgnored(false) && dSq < bestNonIgnoredSq) {
                bestNonIgnoredSq = dSq; bestNonIgnored = e;
            }
        }
        return bestNonIgnored != null ? bestNonIgnored : bestAny;
    }

    private static boolean isVisibleEnemy(CombatEngineAPI engine, ShipAPI ship, ShipAPI other, FogOfWarAPI fog) {
        return other != null && other != ship && other.getOwner() != ship.getOwner() && other.getOwner() != 100
                && other.isAlive() && !other.isHulk() && engine.isEntityInPlay(other)
                && (fog == null || fog.isVisible(other));
    }

    static boolean isWeaponInBroadsideArc(WeaponAPI w, float targetBearingDeg) {
        return w != null && w.getSlot() != null
                && Misc.isInArc(Misc.normalizeAngle(w.getSlot().getAngle()), Math.max(1f, w.getSlot().getArc()), targetBearingDeg);
    }

    static boolean canCoverBroadside(WeaponAPI w, int side) { return side != 0 && isWeaponInBroadsideArc(w, side > 0 ? 90f : -90f); }
    static boolean isPurePD(WeaponAPI w) { return (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY)) && !w.hasAIHint(AIHints.PD_ALSO); }
    static boolean isDualPurposePD(WeaponAPI w) { return w != null && w.hasAIHint(AIHints.PD_ALSO); }
    static boolean isTargetShieldOn(ShipAPI target) { return target.getShield() != null && target.getShield().isOn(); }
    static boolean isTargetOverloadedOrVenting(ShipAPI target) { return target.getFluxTracker() != null && target.getFluxTracker().isOverloadedOrVenting(); }
    static float getTargetFluxLevel(ShipAPI target) { return target.getFluxTracker() != null ? target.getFluxTracker().getFluxLevel() : 0f; }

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

    private static float firstPositive(float a, float b, float c, float d, float e, float f, float g, float h, float fb) {
        if (a > 0f) return a; if (b > 0f) return b; if (c > 0f) return c; if (d > 0f) return d;
        if (e > 0f) return e; if (f > 0f) return f; if (g > 0f) return g; if (h > 0f) return h;
        return fb;
    }

    private float[] computeFlankArmorFractions(float[] out) {
        ArmorGridAPI grid = ship.getArmorGrid();
        if (grid == null || grid.getGrid() == null || grid.getMaxArmorInCell() <= 0f || grid.getGrid().length < 2) {
            out[0] = 1f; out[1] = 1f; return out;
        }
        float[][] cells = grid.getGrid();
        int width = cells.length, midX = width / 2;
        if (!armorMaskBuilt) {
            armorMaskBuilt = true;
            armorInteriorMask = new boolean[width][];
            int lHits = 0, rHits = 0;
            if (ship.getExactBounds() != null) ship.getExactBounds().update(ship.getLocation(), ship.getFacing());
            for (int x = 0; x < width; x++) {
                if (cells[x] == null) continue;
                boolean isL = x < midX, isR = x > midX || (width % 2 == 0 && x >= midX);
                if (!isL && !isR) continue;
                boolean[] mCol = new boolean[cells[x].length];
                armorInteriorMask[x] = mCol;
                for (int y = 0; y < cells[x].length; y++) {
                    Vector2f pt = grid.getLocation(x, y);
                    if (pt != null && CollisionUtils.isPointWithinBounds(pt, ship)) {
                        mCol[y] = true;
                        if (isL) lHits++; else rHits++;
                    }
                }
            }
            useLeftArmorMask = lHits > 0;
            useRightArmorMask = rHits > 0;
        }
        float maxCell = grid.getMaxArmorInCell(), lSum = 0f, rSum = 0f;
        int lCnt = 0, rCnt = 0;
        for (int x = 0; x < width; x++) {
            float[] col = cells[x];
            if (col == null) continue;
            boolean isL = x < midX, isR = x > midX || (width % 2 == 0 && x >= midX);
            if (!isL && !isR) continue;
            boolean[] mCol = ((isL ? useLeftArmorMask : useRightArmorMask) && x < armorInteriorMask.length) ? armorInteriorMask[x] : null;
            for (int y = 0; y < col.length; y++) {
                if (mCol != null && (y >= mCol.length || !mCol[y])) continue;
                float frac = Math.max(0f, Math.min(1f, col[y] / maxCell));
                if (isL) { lSum += frac; lCnt++; } else { rSum += frac; rCnt++; }
            }
        }
        out[0] = lCnt > 0 ? (lSum / lCnt) : 1f;
        out[1] = rCnt > 0 ? (rSum / rCnt) : 1f;
        return out;
    }

    static float normalizeAngle(float angle) {
        while (angle > 180f) angle -= 360f;
        while (angle <= -180f) angle += 360f;
        return angle;
    }
}
