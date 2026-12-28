package data.scripts.ai;

import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipAPI.HullSize;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.util.Misc;
import java.util.Arrays;
import java.util.List;
import org.lazywizard.lazylib.CollisionUtils;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Spatial sensing, target acquisition, 4-quadrant scaled crossfire threat scanning
 * (with station-module deduplication and fighter caps), flank armor grid analysis,
 * and bow-hardpoint / fallback gun-range scanning for ORA_broadsideShipAI.
 */
final class ORA_broadsideSensors {

    private final ShipAPI ship;
    private final float[] flankArmorBuf = new float[]{1f, 1f};
    private final float[] bowHardpointBuf = new float[2];
    // [bow, stern, left, right, escX, escY]
    private final float[] shipThreatAccum = new float[6];
    private final float[] ftrThreatAccum = new float[6];

    // Reusable zero-churn buffers for station/modular-ship threat deduplication
    private ShipAPI[] stRoot = new ShipAPI[8];
    private ShipAPI[] stBestShip = new ShipAPI[8];
    private float[] stBestW = new float[8], stDx = new float[8], stDy = new float[8], stRel = new float[8];

    private boolean armorMaskBuilt = false, useLeftArmorMask = false, useRightArmorMask = false;
    private boolean[][] armorInteriorMask = null;
    private int armorMidYMin = 0, armorMidYMax = 0;

    ORA_broadsideSensors(ShipAPI ship) {
        this.ship = ship;
    }

    void refreshStatsAndTarget(ORA_broadsideShipAI.Blackboard bb, CombatEngineAPI engine) {
        bb.energyFluxBonusMag = ORA_combatAIUtil.getEnergyFluxBonusMag(ship);
        bb.hardFluxDiss = ORA_combatAIUtil.getHardFluxDiss(ship);
        bb.shieldDmgMult = ORA_combatAIUtil.getShieldDmgMult(ship);
        bb.armorDmgMult = ORA_combatAIUtil.getArmorDmgMult(ship);

        ShipAPI target = ship.getShipTarget();
        if (!isValidPrimaryTarget(engine, ship, target)) {
            target = null;
            if (bb.flags != null) {
                Object mt = bb.flags.getCustom(AIFlags.MANEUVER_TARGET);
                if (mt instanceof ShipAPI && isValidPrimaryTarget(engine, ship, (ShipAPI) mt)) {
                    target = (ShipAPI) mt;
                }
            }
            if (target == null) target = findNearestNonIgnoredEnemy(engine, ship);
        }
        bb.primaryTarget = ORA_combatAIUtil.isLiveShip(target) ? target : null;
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

    /** Scaled 4-quadrant threat scan with station-module dedup, fighter caps, smooth blending & away-from-threat escape. */
    void scanCrossfireThreats(ORA_broadsideShipAI.Blackboard bb) {
        float scanRadius = Math.max(1800f, bb.defensiveRange + 650f);
        boolean wasInCrossfire = bb.inCrossfire;
        bb.leftThreat = 0f; bb.rightThreat = 0f; bb.bowThreat = 0f; bb.sternThreat = 0f;
        bb.totalThreat = 0f; bb.threatenedQuadrants = 0; bb.biggestThreat = null;
        if (ship.getLocation() == null) {
            bb.inCrossfire = false; bb.overwhelmed = false; bb.threatRatio = 0f;
            bb.escapeAngle = Misc.normalizeAngle(ship.getFacing());
            return;
        }

        Arrays.fill(shipThreatAccum, 0f);
        Arrays.fill(ftrThreatAccum, 0f);
        float maxThreatWeight = 0f, ftrTotal = 0f;
        float sx = ship.getLocation().x, sy = ship.getLocation().y, ownR = ship.getCollisionRadius();
        int stCount = 0;

        List<ShipAPI> allShips = (bb.engine != null) ? bb.engine.getShips() : null;
        FogOfWarAPI fog = (bb.engine != null) ? bb.engine.getFogOfWar(ship.getOwner()) : null;
        if (allShips != null) {
            for (int i = 0, size = allShips.size(); i < size; i++) {
                ShipAPI e = allShips.get(i);
                if (!ORA_combatAIUtil.isVisibleEnemy(bb.engine, ship, e, fog)) continue;
                if (e.isDrone() || e.isShuttlePod() || e.isPhased()) continue;
                float dx = e.getLocation().x - sx, dy = e.getLocation().y - sy;
                float maxCenter = scanRadius + ownR + e.getCollisionRadius();
                if (dx * dx + dy * dy > maxCenter * maxCenter) continue;
                float d = MathUtils.getDistance(ship, e);
                if (d > scanRadius) continue;

                float w = hullThreatWeight(e.getHullSize()) / (0.35f + d / 1000f);
                float rel = MathUtils.getShortestRotation(ship.getFacing(),
                        VectorUtils.getAngle(ship.getLocation(), e.getLocation()));

                boolean isModular = (e.getParentStation() != null) || e.isStation() || e.isStationModule() || e.isShipWithModules();
                if (isModular) {
                    stCount = recordStationCandidate(e, w, dx, dy, rel, stCount);
                    continue;
                }

                if (e.isFighter()) {
                    ftrTotal += w;
                    accumulateQuadrantAndEscape(ftrThreatAccum, w, dx, dy, rel);
                } else {
                    accumulateQuadrantAndEscape(shipThreatAccum, w, dx, dy, rel);
                    if (w > maxThreatWeight) {
                        maxThreatWeight = w;
                        bb.biggestThreat = e;
                    }
                }
            }
        }

        for (int k = 0; k < stCount; k++) {
            float w = stBestW[k];
            ShipAPI best = stBestShip[k];
            accumulateQuadrantAndEscape(shipThreatAccum, w, stDx[k], stDy[k], stRel[k]);
            stRoot[k] = null;
            stBestShip[k] = null;
            if (w > maxThreatWeight) {
                maxThreatWeight = w;
                bb.biggestThreat = best;
            }
        }

        float ownCap = Math.max(1f, ownThreatCapacity(ship.getHullSize()));
        float ftrCap = ownCap * 0.20f;
        float cFtrBow = Math.min(ftrThreatAccum[0], ftrCap);
        float cFtrStern = Math.min(ftrThreatAccum[1], ftrCap);
        float cFtrLeft = Math.min(ftrThreatAccum[2], ftrCap);
        float cFtrRight = Math.min(ftrThreatAccum[3], ftrCap);
        float cFtrTotal = cFtrBow + cFtrStern + cFtrLeft + cFtrRight;

        float escX = shipThreatAccum[4], escY = shipThreatAccum[5];
        if (ftrTotal > 0.001f && cFtrTotal > 0f) {
            float ftrScale = Math.min(1f, cFtrTotal / ftrTotal);
            escX += ftrThreatAccum[4] * ftrScale;
            escY += ftrThreatAccum[5] * ftrScale;
        }

        bb.bowThreat = shipThreatAccum[0] + cFtrBow;
        bb.sternThreat = shipThreatAccum[1] + cFtrStern;
        bb.leftThreat = shipThreatAccum[2] + cFtrLeft;
        bb.rightThreat = shipThreatAccum[3] + cFtrRight;
        bb.totalThreat = bb.bowThreat + bb.sternThreat + bb.leftThreat + bb.rightThreat;

        bb.biggestThreatBearing = (bb.biggestThreat != null)
                ? MathUtils.getShortestRotation(ship.getFacing(), VectorUtils.getAngle(ship.getLocation(), bb.biggestThreat.getLocation()))
                : bb.targetRelBearing;

        float sideThresh = ownCap * 0.34f;
        float bowSternThresh = ownCap * 0.28f;
        if (bb.bowThreat >= bowSternThresh) bb.threatenedQuadrants++;
        if (bb.sternThreat >= bowSternThresh) bb.threatenedQuadrants++;
        if (bb.leftThreat >= sideThresh) bb.threatenedQuadrants++;
        if (bb.rightThreat >= sideThresh) bb.threatenedQuadrants++;

        int pinnedByBorder = 0;
        if (bb.engine != null && bb.engine.getMapWidth() > 2000f && bb.engine.getMapHeight() > 2000f) {
            if (Math.abs(sx) > bb.engine.getMapWidth() * 0.5f - 900f) { pinnedByBorder++; escX += (sx > 0f ? -4f : 4f); }
            if (Math.abs(sy) > bb.engine.getMapHeight() * 0.5f - 900f) { pinnedByBorder++; escY += (sy > 0f ? -4f : 4f); }
        }

        float crossThresh = wasInCrossfire ? (sideThresh * 0.78f) : sideThresh;
        bb.inCrossfire = bb.leftThreat >= crossThresh && bb.rightThreat >= crossThresh;
        bb.threatRatio = bb.totalThreat / ownCap;

        float minArmor = Math.min(bb.leftArmor, bb.rightArmor);
        float brkFlux = Math.max(0.28f, Math.min(0.72f, 0.45f + bb.captainAgg * 0.12f + bb.hardFluxDiss * 0.25f));
        float armorAdj = (bb.armorDmgMult <= 0.80f) ? 0.08f : Math.max(0f, (1.0f - bb.armorDmgMult) * 0.40f);
        boolean multiSided = (bb.threatenedQuadrants + pinnedByBorder) >= 3 || bb.inCrossfire
                || (bb.bowThreat >= sideThresh && bb.sternThreat >= sideThresh);
        boolean underPressure = bb.fluxLevel > brkFlux || minArmor < Math.max(0.32f, 0.50f - armorAdj) || ship.getHullLevel() < 0.70f;
        bb.overwhelmed = multiSided && underPressure && bb.threatRatio >= Math.max(1.15f, 1.40f + bb.captainAgg * 0.20f);
        bb.escapeAngle = (escX * escX + escY * escY > 0.01f)
                ? Misc.normalizeAngle((float) Math.toDegrees(Math.atan2(escY, escX)))
                : Misc.normalizeAngle(ship.getFacing());
    }

    private int recordStationCandidate(ShipAPI e, float w, float dx, float dy, float rel, int stCount) {
        ShipAPI root = ORA_combatAIUtil.resolveRootStation(e);
        for (int k = 0; k < stCount; k++) {
            if (stRoot[k] == root) {
                if (w > stBestW[k]) {
                    stBestShip[k] = e; stBestW[k] = w; stDx[k] = dx; stDy[k] = dy; stRel[k] = rel;
                }
                return stCount;
            }
        }
        if (stCount == stRoot.length) {
            int nCap = stRoot.length * 2;
            stRoot = Arrays.copyOf(stRoot, nCap);
            stBestShip = Arrays.copyOf(stBestShip, nCap);
            stBestW = Arrays.copyOf(stBestW, nCap);
            stDx = Arrays.copyOf(stDx, nCap);
            stDy = Arrays.copyOf(stDy, nCap);
            stRel = Arrays.copyOf(stRel, nCap);
        }
        stRoot[stCount] = root; stBestShip[stCount] = e; stBestW[stCount] = w;
        stDx[stCount] = dx; stDy[stCount] = dy; stRel[stCount] = rel;
        return stCount + 1;
    }

    private static void accumulateQuadrantAndEscape(float[] accum, float w, float dx, float dy, float rel) {
        float invHypot = 1f / Math.max(100f, (float) Math.hypot(dx, dy));
        accum[4] -= w * dx * invHypot;
        accum[5] -= w * dy * invHypot;
        float absRel = Math.abs(rel);
        float bowFrac, sideFrac, sternFrac;
        if (absRel <= 35f) {
            bowFrac = 1f; sideFrac = 0f; sternFrac = 0f;
        } else if (absRel < 55f) {
            float t = (absRel - 35f) * 0.05f;
            bowFrac = 1f - t; sideFrac = t; sternFrac = 0f;
        } else if (absRel <= 125f) {
            bowFrac = 0f; sideFrac = 1f; sternFrac = 0f;
        } else if (absRel < 145f) {
            float t = (absRel - 125f) * 0.05f;
            bowFrac = 0f; sideFrac = 1f - t; sternFrac = t;
        } else {
            bowFrac = 0f; sideFrac = 0f; sternFrac = 1f;
        }
        accum[0] += w * bowFrac;
        accum[1] += w * sternFrac;
        if (rel >= 0f) accum[2] += w * sideFrac;
        else accum[3] += w * sideFrac;
    }

    static void scanBowHardpoints(ShipAPI ship, ORA_missileDiscipline discipline, float[] out) {
        out[0] = 0f; out[1] = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) return;
        float gunMaxR = 0f, gunAngleSum = 0f, gunWeightSum = 0f;
        float mslMaxR = 0f, mslAngleSum = 0f, mslWeightSum = 0f;
        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) continue;
            if (isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;
            if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) continue;
            float slotAngle = ORA_combatAIUtil.normalizeSignedAngle(w.getSlot().getAngle());
            if (Math.abs(slotAngle) > 20f || (!w.getSlot().isHardpoint() && w.getSlot().getArc() > 30f)) continue;
            if (w.hasAIHint(AIHints.DO_NOT_AIM) || w.hasAIHint(AIHints.HEATSEEKER)) continue;
            if (discipline != null && (discipline.isGuidedDoNotAimWeapon(w) || discipline.isLongRangeHarassWeapon(w))) continue;
            boolean isMsl = (w.getType() == WeaponType.MISSILE);
            float r = (discipline != null && discipline.hasMissileProfile(w))
                    ? discipline.getLiveEffectiveRangeForWeapon(w) : w.getRange();
            float op = Math.max(1f, w.getSpec().getOrdnancePointCost(null));
            if (!isMsl) {
                if (r > gunMaxR) gunMaxR = r;
                gunAngleSum += slotAngle * op;
                gunWeightSum += op;
            } else {
                if (r > mslMaxR) mslMaxR = r;
                mslAngleSum += slotAngle * op;
                mslWeightSum += op;
            }
        }
        if (gunMaxR > 0f) {
            out[0] = gunMaxR;
            out[1] = gunWeightSum > 0f ? (gunAngleSum / gunWeightSum) : 0f;
        } else {
            out[0] = mslMaxR;
            out[1] = mslWeightSum > 0f ? (mslAngleSum / mslWeightSum) : 0f;
        }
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
                float r = (discipline != null)
                        ? discipline.getLiveEffectiveRangeForWeapon(w)
                        : ORA_missileDiscipline.computeEffectiveRange(w);
                if (discipline != null && discipline.isLongRangeHarassWeapon(w)) maxLrm = Math.max(maxLrm, r);
                else maxNonLrm = Math.max(maxNonLrm, r);
            } else if (w.getType() != WeaponType.MISSILE) {
                if (isDualPurposePD(w)) maxPd = Math.max(maxPd, w.getRange());
                else maxGun = Math.max(maxGun, w.getRange());
            }
        }
        return ORA_combatAIUtil.firstPositive(maxGun, maxNonLrm, maxPd, maxLrm, 0f, 0f, 0f, 0f, 0f);
    }

    private static boolean isValidPrimaryTarget(CombatEngineAPI engine, ShipAPI ship, ShipAPI target) {
        return ORA_combatAIUtil.isValidCombatEnemy(ship, target, false)
                && !target.isBeingIgnored(false)
                && (engine == null || engine.isEntityInPlay(target));
    }

    static ShipAPI findNearestNonIgnoredEnemy(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null || ship.getLocation() == null) return null;
        List<ShipAPI> allShips = engine.getShips();
        if (allShips == null || allShips.isEmpty()) return null;
        FogOfWarAPI fog = engine.getFogOfWar(ship.getOwner());
        ShipAPI bestNonIgnored = null, bestAny = null;
        float bestNonIgnoredDist = Float.MAX_VALUE, bestAnyDist = Float.MAX_VALUE;
        for (int i = 0, size = allShips.size(); i < size; i++) {
            ShipAPI e = allShips.get(i);
            if (!ORA_combatAIUtil.isVisibleEnemy(engine, ship, e, fog)) continue;
            if (e.isFighter() || e.isDrone() || e.isShuttlePod()) continue;
            float d = MathUtils.getDistance(ship, e);
            if (d < bestAnyDist) { bestAnyDist = d; bestAny = e; }
            if (!e.isBeingIgnored(false) && d < bestNonIgnoredDist) {
                bestNonIgnoredDist = d; bestNonIgnored = e;
            }
        }
        return bestNonIgnored != null ? bestNonIgnored : bestAny;
    }

    static boolean isWeaponInBroadsideArc(WeaponAPI w, float targetBearingDeg) {
        return w != null && w.getSlot() != null
                && Misc.isInArc(Misc.normalizeAngle(w.getSlot().getAngle()), Math.max(1f, w.getSlot().getArc()), targetBearingDeg);
    }

    static boolean canCoverBroadside(WeaponAPI w, int side) {
        return side != 0 && isWeaponInBroadsideArc(w, side > 0 ? 90f : -90f);
    }

    static boolean isPurePD(WeaponAPI w) {
        return (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY)) && !w.hasAIHint(AIHints.PD_ALSO);
    }

    static boolean isDualPurposePD(WeaponAPI w) {
        return w != null && w.hasAIHint(AIHints.PD_ALSO);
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

    private float[] computeFlankArmorFractions(float[] out) {
        ArmorGridAPI grid = ship.getArmorGrid();
        if (grid == null || grid.getGrid() == null || grid.getMaxArmorInCell() <= 0f || grid.getGrid().length < 2) {
            out[0] = 1f; out[1] = 1f; return out;
        }
        float[][] cells = grid.getGrid();
        int width = cells.length;
        int midX = Math.max(1, Math.min(width - 1, grid.getLeftOf()));
        boolean hasCenterCol = (width >= 3) && (midX < width - 1) && (grid.getLeftOf() + grid.getRightOf() < width);
        if (!armorMaskBuilt) {
            buildArmorInteriorMask(grid, cells, width, midX, hasCenterCol);
        }
        float maxCell = grid.getMaxArmorInCell();
        float lSum = 0f, rSum = 0f, lMidSum = 0f, rMidSum = 0f;
        int lCnt = 0, rCnt = 0, lMidCnt = 0, rMidCnt = 0;
        for (int x = 0; x < width; x++) {
            float[] col = cells[x];
            if (col == null) continue;
            boolean isL = x < midX, isR = hasCenterCol ? (x > midX) : (x >= midX);
            if (!isL && !isR) continue;
            boolean[] mCol = ((isL ? useLeftArmorMask : useRightArmorMask) && x < armorInteriorMask.length)
                    ? armorInteriorMask[x] : null;
            for (int y = 0; y < col.length; y++) {
                if (mCol != null && (y >= mCol.length || !mCol[y])) continue;
                float frac = Math.max(0f, Math.min(1f, col[y] / maxCell));
                boolean inMid = (y >= armorMidYMin && y <= armorMidYMax);
                if (isL) {
                    lSum += frac; lCnt++;
                    if (inMid) { lMidSum += frac; lMidCnt++; }
                } else {
                    rSum += frac; rCnt++;
                    if (inMid) { rMidSum += frac; rMidCnt++; }
                }
            }
        }
        float lFull = lCnt > 0 ? (lSum / lCnt) : 1f;
        float rFull = rCnt > 0 ? (rSum / rCnt) : 1f;
        float lMid = lMidCnt > 0 ? (lMidSum / lMidCnt) : lFull;
        float rMid = rMidCnt > 0 ? (rMidSum / rMidCnt) : rFull;
        out[0] = Math.min(lFull, lMid);
        out[1] = Math.min(rFull, rMid);
        return out;
    }

    private void buildArmorInteriorMask(ArmorGridAPI grid, float[][] cells, int width, int midX, boolean hasCenterCol) {
        armorMaskBuilt = true;
        armorInteriorMask = new boolean[width][];
        int lHits = 0, rHits = 0;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE, maxColLen = 0;
        if (ship.getExactBounds() != null) ship.getExactBounds().update(ship.getLocation(), ship.getFacing());
        for (int x = 0; x < width; x++) {
            if (cells[x] == null) continue;
            if (cells[x].length > maxColLen) maxColLen = cells[x].length;
            boolean isL = x < midX, isR = hasCenterCol ? (x > midX) : (x >= midX);
            if (!isL && !isR) continue;
            boolean[] mCol = new boolean[cells[x].length];
            armorInteriorMask[x] = mCol;
            for (int y = 0; y < cells[x].length; y++) {
                Vector2f pt = grid.getLocation(x, y);
                if (pt != null && CollisionUtils.isPointWithinBounds(pt, ship)) {
                    mCol[y] = true;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                    if (isL) lHits++; else rHits++;
                }
            }
        }
        useLeftArmorMask = lHits > 0;
        useRightArmorMask = rHits > 0;
        if (minY > maxY) {
            minY = 0;
            maxY = Math.max(0, maxColLen - 1);
        }
        int span = maxY - minY;
        armorMidYMin = minY + Math.round(span * 0.25f);
        armorMidYMax = minY + Math.round(span * 0.75f);
    }
}
