package data.scripts.ai;

import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import java.util.List;
import org.lwjgl.util.vector.Vector2f;

/**
 * Single-pass zero-allocation broadside weapon scoring, projected mount hull-gap reach,
 * 50% sustained-DPS median effective range (with point-blank floor), and flank preference scoring.
 */
final class ORA_broadsideWeaponEval {

    static final float DUAL_PURPOSE_PD_WEIGHT = 0.35f;
    static final float REGEN_ENERGY_LAUNCHER_WEIGHT = 0.90f;

    private static final float SHORT_RANGE_THRESHOLD = 450f;
    private static final float SHORT_RANGE_FLOOR_RATIO = 0.75f;
    private static final float SHORT_RANGE_DOMINANCE_FRAC = 0.60f;

    enum TacticalWeaponTier {
        DEDICATED_PD, PRIMARY_GUN, PRIMARY_ENERGY_LAUNCHER, DUAL_PURPOSE_PD, OPPORTUNISTIC_MISSILE, HARASSMENT_MISSILE
    }

    /** Zero-allocation reusable per-flank weapon range buckets. */
    private static final class FlankRangeBuckets {
        float[] gunR = new float[32], gunD = new float[32];
        float[] pureGunR = new float[32], pureGunD = new float[32];
        float[] mslR = new float[32], mslD = new float[32];
        float[] lrmR = new float[32], lrmD = new float[32];
        int gunN, pureGunN, mslN, lrmN;
        float gunSum, pureGunSum, energySum, pureEnergySum, mslSum, lrmSum;

        void reset(int capNeeded) {
            if (capNeeded > gunR.length) {
                int cap = Math.max(capNeeded, gunR.length * 2);
                gunR = new float[cap]; gunD = new float[cap];
                pureGunR = new float[cap]; pureGunD = new float[cap];
                mslR = new float[cap]; mslD = new float[cap];
                lrmR = new float[cap]; lrmD = new float[cap];
            }
            gunN = 0; pureGunN = 0; mslN = 0; lrmN = 0;
            gunSum = 0f; pureGunSum = 0f; energySum = 0f; pureEnergySum = 0f; mslSum = 0f; lrmSum = 0f;
        }

        void add(int bucket, float range, float dps, boolean isEnergy, boolean isPrimaryGun) {
            if (range <= 0f || dps <= 0f) return;
            if (bucket == 0) {
                gunR[gunN] = range; gunD[gunN++] = dps;
                gunSum += dps;
                if (isEnergy) energySum += dps;
                if (isPrimaryGun) {
                    pureGunR[pureGunN] = range; pureGunD[pureGunN++] = dps;
                    pureGunSum += dps;
                    if (isEnergy) pureEnergySum += dps;
                }
            } else if (bucket == 1) {
                mslR[mslN] = range; mslD[mslN++] = dps;
                mslSum += dps;
            } else {
                lrmR[lrmN] = range; lrmD[lrmN++] = dps;
                lrmSum += dps;
            }
        }

        boolean isMostlyEnergy() {
            if (pureGunN > 0 && gunSum > 0f && pureGunSum >= gunSum * 0.60f) {
                return pureEnergySum >= pureGunSum * 0.50f;
            }
            return gunSum > 0f && energySum >= gunSum * 0.50f;
        }

        float resolveEffectiveRange() {
            if (gunN > 0 && gunSum > 0f) {
                if (pureGunN > 0 && pureGunSum >= gunSum * 0.60f) {
                    return computePrimaryMedianWithFloor(pureGunR, pureGunD, pureGunN, pureGunSum);
                }
                return computePrimaryMedianWithFloor(gunR, gunD, gunN, gunSum);
            }
            if (mslN > 0 && mslSum > 0f) { sortDescending(mslR, mslD, mslN); return scanWeightedMedian(mslR, mslD, mslN, mslSum); }
            if (lrmN > 0 && lrmSum > 0f) { sortDescending(lrmR, lrmD, lrmN); return scanWeightedMedian(lrmR, lrmD, lrmN, lrmSum); }
            return 0f;
        }
    }

    private final ShipAPI ship;
    private final FlankRangeBuckets portBuckets = new FlankRangeBuckets();
    private final FlankRangeBuckets stbdBuckets = new FlankRangeBuckets();

    ORA_broadsideWeaponEval(ShipAPI ship) {
        this.ship = ship;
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
        float gap = (under > 0f)
                ? ((float) Math.sqrt(under) + flankSide * y - rShip - rTarget)
                : Math.max(0f, weaponRange - rShip);
        return Math.max(0f, gap);
    }

    static TacticalWeaponTier classifyTacticalTier(WeaponAPI w, boolean isDisciplinedMissile, boolean isHarass) {
        if (w == null || ORA_broadsideSensors.isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) {
            return TacticalWeaponTier.DEDICATED_PD;
        }
        if (ORA_broadsideSensors.isDualPurposePD(w)) return TacticalWeaponTier.DUAL_PURPOSE_PD;
        if (!isDisciplinedMissile && w.getType() != WeaponType.MISSILE) return TacticalWeaponTier.PRIMARY_GUN;
        if (isDisciplinedMissile) {
            if (isHarass) return TacticalWeaponTier.HARASSMENT_MISSILE;
            if (w.getType() == WeaponType.ENERGY && (!w.usesAmmo() || w.getAmmoPerSecond() > 0f)) {
                return TacticalWeaponTier.PRIMARY_ENERGY_LAUNCHER;
            }
            return TacticalWeaponTier.OPPORTUNISTIC_MISSILE;
        }
        return TacticalWeaponTier.DEDICATED_PD;
    }

    void evaluateBroadsideWeapons(ORA_broadsideShipAI.Blackboard bb, ORA_missileDiscipline discipline, int lockedSide) {
        boolean targetShielded = bb.primaryTarget != null && ORA_combatAIUtil.isShieldOn(bb.primaryTarget)
                && !ORA_combatAIUtil.isOverloadedOrVenting(bb.primaryTarget)
                && ORA_combatAIUtil.fluxLevel(bb.primaryTarget) < 0.72f;
        boolean targetVuln = bb.primaryTarget != null
                && (!targetShielded || ORA_combatAIUtil.fluxLevel(bb.primaryTarget) >= 0.75f);
        float targetRadius = (bb.primaryTarget != null) ? bb.primaryTarget.getCollisionRadius() : 0f;

        float portExcl = 0f, stbdExcl = 0f, shared = 0f;
        float maxOffNonPd = 0f, maxOffPdAlso = 0f, maxOffHarass = 0f, projMslMax = 0f, projNonLrmMax = 0f;
        float defGun = 0f, defPd = 0f, defNonLrm = 0f, defLrm = 0f;
        float allGun = 0f, allPd = 0f, allNonLrm = 0f, allLrm = 0f;

        List<WeaponAPI> weapons = ship.getAllWeapons();
        int count = (weapons != null) ? weapons.size() : 0;
        portBuckets.reset(count);
        stbdBuckets.reset(count);

        for (int i = 0; i < count; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) continue;
            if (ORA_broadsideSensors.isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;

            boolean exhausted = w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f;
            boolean isDiscMsl = (discipline != null) ? discipline.hasMissileProfile(w) : (w.getType() == WeaponType.MISSILE);
            boolean isHarass = isDiscMsl && (discipline != null) && discipline.isLongRangeHarassWeapon(w);
            float liveMslR = isDiscMsl
                    ? ((discipline != null) ? discipline.getLiveEffectiveRangeForWeapon(w) : ORA_missileDiscipline.computeEffectiveRange(w))
                    : 0f;

            boolean inPort = ORA_broadsideSensors.isWeaponInBroadsideArc(w, 90f);
            boolean inStbd = ORA_broadsideSensors.isWeaponInBroadsideArc(w, -90f);
            boolean onSide = inPort || inStbd;

            if (!exhausted) {
                if (isDiscMsl) {
                    if (isHarass) { allLrm = Math.max(allLrm, liveMslR); if (onSide) defLrm = Math.max(defLrm, liveMslR); }
                    else { allNonLrm = Math.max(allNonLrm, liveMslR); if (onSide) defNonLrm = Math.max(defNonLrm, liveMslR); }
                } else if (w.getType() != WeaponType.MISSILE) {
                    float r = w.getRange();
                    if (ORA_broadsideSensors.isDualPurposePD(w)) { allPd = Math.max(allPd, r); if (onSide) defPd = Math.max(defPd, r); }
                    else { allGun = Math.max(allGun, r); if (onSide) defGun = Math.max(defGun, r); }
                }
            }
            if (exhausted || !onSide || (w.getType() == WeaponType.MISSILE && !isDiscMsl)) continue;

            float pwr = computeLiveFlankPowerWeight(w, bb.energyFluxBonusMag, bb.targetDist);
            if (ORA_broadsideSensors.isDualPurposePD(w)) pwr *= DUAL_PURPOSE_PD_WEIGHT;
            boolean guidedNoAim = isDiscMsl && discipline != null && discipline.isGuidedDoNotAimWeapon(w);
            if (guidedNoAim) pwr *= 0.70f;
            DamageType dt = w.getDamageType();
            if (targetShielded && dt == DamageType.KINETIC) pwr *= 1.30f;
            else if (targetVuln && (dt == DamageType.HIGH_EXPLOSIVE || dt == DamageType.FRAGMENTATION)) pwr *= 1.35f;

            if (guidedNoAim || (inPort && inStbd)) shared += pwr;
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
            boolean isPrimaryGun = (tier == TacticalWeaponTier.PRIMARY_GUN);
            if (inPort) {
                float rp = computeProjectedHullGapReach(ship, w, baseRange, 1, targetRadius);
                if (dualPd) maxOffPdAlso = Math.max(maxOffPdAlso, rp);
                else if (bucket == 2) maxOffHarass = Math.max(maxOffHarass, rp);
                else maxOffNonPd = Math.max(maxOffNonPd, rp);
                portBuckets.add(bucket, rp, tierDps, isEnergy, isPrimaryGun);
            }
            if (inStbd) {
                float rs = computeProjectedHullGapReach(ship, w, baseRange, -1, targetRadius);
                if (dualPd) maxOffPdAlso = Math.max(maxOffPdAlso, rs);
                else if (bucket == 2) maxOffHarass = Math.max(maxOffHarass, rs);
                else maxOffNonPd = Math.max(maxOffNonPd, rs);
                stbdBuckets.add(bucket, rs, tierDps, isEnergy, isPrimaryGun);
            }
        }

        bb.portExclusivePower = portExcl;
        bb.stbdExclusivePower = stbdExcl;
        bb.sharedPower = shared;
        bb.portAvailablePower = portExcl + shared;
        bb.stbdAvailablePower = stbdExcl + shared;
        bb.portMostlyEnergy = portBuckets.isMostlyEnergy();
        bb.stbdMostlyEnergy = stbdBuckets.isMostlyEnergy();

        float maxOff = (maxOffNonPd > 0f) ? maxOffNonPd : (maxOffPdAlso > 0f ? maxOffPdAlso : maxOffHarass);
        bb.defensiveRange = ORA_combatAIUtil.firstPositive(
                defGun, defNonLrm, defPd, defLrm, allGun, allNonLrm, allPd, allLrm, maxOff);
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
        if (!bb.isCapital && eff <= 1050f && bb.energyFluxBonusMag > 0.10f && bb.captainAgg >= 0f && mostlyEnergy) {
            float ewmCap = Math.max(eff * 0.82f, bb.captainAgg >= 0.4f ? 680f : 760f);
            desired = Math.min(desired, ewmCap);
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
}
