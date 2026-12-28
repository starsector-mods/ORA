package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import java.util.List;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Low-noise combat telemetry for ORA_broadsideShipAI & ORA_missileDiscipline.
 * Zero per-frame allocations; checks ORA_broadsideShipAI.TELEMETRY_ENABLED before formatting.
 */
final class ORA_aiTelemetry {

    private static final Logger LOG = Global.getLogger(ORA_broadsideShipAI.class);
    private static final float TELEMETRY_INTERVAL_SECONDS = 5.0f;
    private static final int ERR_HIST_BUCKETS = 36;
    private static final float FLIP_COMPLETE_TIMEOUT_SEC = 20.0f;

    private final ShipAPI ship;
    private final float[] errHistBuckets = new float[ERR_HIST_BUCKETS];

    private String activeBranch = "INIT";
    private float nextTelemetryTime = -1f, battleStartTime = -1f, lastRecordedNow = 0f;
    private int lastLockedSide = 0;
    private boolean finalSummaryLogged = false;

    // 5s rolling window counters
    private int windowTotalFrames, windowNudgeFrames, windowBreakawayFrames, windowBearingSamples;
    private int windowMissilesFired, windowHeldWindow, windowHeldStagger, windowHeldInFlight, windowHeldArc;
    private float windowBearingSum;

    // Cumulative certification metrics
    private int totalMissilesFired, totalBreakaways, requestedFlips, completedFlips, survivalTransitions;
    private float totalAbsBroadsideErrWeighted, totalBroadsideSampleTime, stableBroadsideTime;
    private float engagedTime, dps50AvailTime, primaryFiringTime, outOfRangeTime, weaponSampleAccum;

    // Reversal & capacitor tracking
    private boolean flipInProgress, solidCycleActive, solidFiredOffensive;
    private int flipTargetSide, solidActivations, solidWastedActivations;
    private float flipStartTime, prevFlipHull = -1f, prevFlipHardFlux = -1f, flipHullDamage, flipShieldFluxDamage;

    ORA_aiTelemetry(ShipAPI ship) {
        this.ship = ship;
    }

    String getActiveBranch() { return activeBranch; }

    void setActiveBranch(String branch) {
        if (branch == null) return;
        if (ORA_broadsideShipAI.TELEMETRY_ENABLED && isSurvival(branch) && !isSurvival(activeBranch)) {
            survivalTransitions++;
        }
        activeBranch = branch;
    }

    private static boolean isSurvival(String b) { return "SURVIVAL".equals(b) || "BREAKAWAY".equals(b); }
    void recordNudgeFrame() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) windowNudgeFrames++; }
    void recordBreakawayStart() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) totalBreakaways++; }
    void recordHeldWindow() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) windowHeldWindow++; }
    void recordHeldStagger() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) windowHeldStagger++; }
    void recordHeldInFlight() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) windowHeldInFlight++; }
    void recordHeldArc() { if (ORA_broadsideShipAI.TELEMETRY_ENABLED) windowHeldArc++; }

    void recordFlankFlipRequested(int oldSide, int newSide, float now) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED || oldSide == 0 || newSide == 0 || oldSide == newSide) return;
        requestedFlips++;
        flipInProgress = true;
        flipTargetSide = newSide;
        flipStartTime = now;
        prevFlipHull = ship.getHitpoints();
        FluxTrackerAPI ft = ship.getFluxTracker();
        prevFlipHardFlux = (ft != null) ? ft.getHardFlux() : 0f;
    }

    void recordMissileFired(CombatEngineAPI engine, float now, WeaponAPI weapon,
            String roleName, ShipAPI target, float dist, int inFlight) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowMissilesFired++;
        totalMissilesFired++;
        if (target == null) return;
        String wid = (weapon != null) ? weapon.getId() : "unknown";
        int ammo = (weapon != null && weapon.usesAmmo()) ? weapon.getAmmo() : -1;
        String tgtId = (target.getHullSpec() != null) ? target.getHullSpec().getHullId() : target.getId();
        logRaw(now, "MISSILE_FIRE", "wep=" + wid + " role=" + roleName + " ammo=" + ammo
                + " tgt=" + tgtId + " dist=" + Math.round(dist)
                + " tgtFlux=" + pct(ORA_combatAIUtil.fluxLevel(target))
                + " tgtShld=" + (ORA_combatAIUtil.isShieldOn(target) ? "ON" : "OFF")
                + " inFlight=" + inFlight);
    }

    void recordFrame(ORA_broadsideShipAI.Blackboard bb, float dt, int lockedSide,
            boolean breakawayActive, boolean backingOff, ORA_missileDiscipline discipline) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED || bb == null || bb.engine == null) return;
        float now = bb.engine.getTotalElapsedTime(false);
        if (battleStartTime < 0f) battleStartTime = now;
        lastRecordedNow = now;
        lastLockedSide = lockedSide;

        float stepDt = (dt > 0f && dt < 0.5f) ? dt : 0.0167f;
        windowTotalFrames++;
        if (breakawayActive) windowBreakawayFrames++;

        ShipAPI target = bb.primaryTarget;
        boolean validTarget = target != null && target.isAlive() && !target.isHulk()
                && target.getLocation() != null && ship.getLocation() != null;
        float rel = validTarget
                ? MathUtils.getShortestRotation(ship.getFacing(), VectorUtils.getAngle(ship.getLocation(), target.getLocation()))
                : 0f;

        if (flipInProgress) {
            float curHull = ship.getHitpoints();
            if (prevFlipHull >= 0f && curHull < prevFlipHull) flipHullDamage += (prevFlipHull - curHull);
            prevFlipHull = curHull;
            FluxTrackerAPI ft = ship.getFluxTracker();
            float curHard = (ft != null) ? ft.getHardFlux() : 0f;
            if (ship.getShield() != null && ship.getShield().isOn() && prevFlipHardFlux >= 0f && curHard > prevFlipHardFlux) {
                flipShieldFluxDamage += (curHard - prevFlipHardFlux);
            }
            prevFlipHardFlux = curHard;
            if (lockedSide == 0 || (now - flipStartTime) > FLIP_COMPLETE_TIMEOUT_SEC) {
                flipInProgress = false;
            } else if (validTarget && lockedSide == flipTargetSide) {
                float signedBrg = rel * flipTargetSide;
                if (signedBrg >= 60f && signedBrg <= 120f) { completedFlips++; flipInProgress = false; }
            }
        }

        boolean solidActiveNow = false;
        ShipSystemAPI sys = ship.getSystem();
        if (sys != null && "ora_solid".equals(sys.getId())) {
            SystemState st = sys.getState();
            boolean inOrActive = (st == SystemState.IN || st == SystemState.ACTIVE);
            if (!solidCycleActive && inOrActive) {
                solidCycleActive = true; solidFiredOffensive = false; solidActivations++;
            } else if (solidCycleActive && !inOrActive && st != SystemState.OUT) {
                if (!solidFiredOffensive) solidWastedActivations++;
                solidCycleActive = false;
            }
            solidActiveNow = solidCycleActive;
        }

        float sampleRange = Math.max(Math.max(bb.effectiveBroadsideRange, bb.maxOffensiveRange), bb.defensiveRange);
        if (bb.isBroadsider && lockedSide != 0 && validTarget && bb.targetDist <= Math.max(1800f, sampleRange + 400f)) {
            float signedBrg = rel * lockedSide;
            windowBearingSum += signedBrg;
            windowBearingSamples++;
            float absErr = Math.abs(MathUtils.getShortestRotation(lockedSide * 90f, rel));
            totalAbsBroadsideErrWeighted += absErr * stepDt;
            totalBroadsideSampleTime += stepDt;
            errHistBuckets[Math.max(0, Math.min(ERR_HIST_BUCKETS - 1, (int) (absErr / 5f)))] += stepDt;
            if (signedBrg >= 75f && signedBrg <= 105f) stableBroadsideTime += stepDt;
        }

        // Accumulate engagedTime & outOfRangeTime inside combat envelope (excluding crossing transit & backingOff)
        boolean inCombatSample = validTarget && !bb.crossingActive
                && bb.targetDist <= Math.max(2500f, bb.effectiveBroadsideRange * 2.0f)
                && bb.effectiveBroadsideRange > 0f && !backingOff;
        weaponSampleAccum = inCombatSample ? (weaponSampleAccum + stepDt) : 0f;
        boolean runDpsScan = inCombatSample && weaponSampleAccum >= 0.10f;
        float wDt = runDpsScan ? weaponSampleAccum : 0f;
        if (runDpsScan) weaponSampleAccum = 0f;

        if (runDpsScan || (solidActiveNow && !solidFiredOffensive)) {
            int evalSide = (lockedSide != 0) ? lockedSide : bb.desiredSide;
            samplePrimaryWeapons(target, validTarget, bb.isBroadsider, evalSide,
                    bb.targetDist, bb.effectiveBroadsideRange, solidActiveNow, runDpsScan, wDt, discipline);
        }

        if (nextTelemetryTime < 0f) { nextTelemetryTime = now + TELEMETRY_INTERVAL_SECONDS; return; }
        if (now < nextTelemetryTime) return;
        nextTelemetryTime = now + TELEMETRY_INTERVAL_SECONDS;
        if (bb.targetDist > 3000f && windowMissilesFired == 0 && !breakawayActive) { resetWindow(); return; }
        emitSummary(bb, "SUMMARY", now);
        resetWindow();
    }

    private void samplePrimaryWeapons(ShipAPI target, boolean validTarget, boolean isBroadsider, int evalSide,
            float targetDist, float effRange, boolean solidActiveNow, boolean runDpsScan,
            float wDt, ORA_missileDiscipline discipline) {
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null || weapons.isEmpty()) return;

        float totalPrimaryDps = 0f, availPrimaryDps = 0f, inRangePrimaryDps = 0f;
        boolean anyFiring = false;
        Vector2f tgtLoc = validTarget ? target.getLocation() : null;
        float tgtRadius = validTarget ? target.getCollisionRadius() : 0f;

        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (w == null || w.isDecorative() || w.isDisabled() || w.getSlot() == null || w.getSpec() == null) continue;
            if (ORA_broadsideSensors.isPurePD(w) || w.hasAIHint(AIHints.ANTI_FTR) || w.hasAIHint(AIHints.SYSTEM)) continue;

            boolean firing = w.isFiring() || w.isInBurst();
            if (solidActiveNow && !solidFiredOffensive && w.getType() == WeaponType.ENERGY && firing) solidFiredOffensive = true;
            if (!runDpsScan || (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f)) continue;

            boolean isDiscMsl = (discipline != null) ? discipline.hasMissileProfile(w) : (w.getType() == WeaponType.MISSILE);
            boolean isHarass = isDiscMsl && (discipline != null) && discipline.isLongRangeHarassWeapon(w);
            ORA_broadsideWeaponEval.TacticalWeaponTier tier = ORA_broadsideWeaponEval.classifyTacticalTier(w, isDiscMsl, isHarass);
            if (tier != ORA_broadsideWeaponEval.TacticalWeaponTier.PRIMARY_GUN
                    && tier != ORA_broadsideWeaponEval.TacticalWeaponTier.PRIMARY_ENERGY_LAUNCHER
                    && tier != ORA_broadsideWeaponEval.TacticalWeaponTier.DUAL_PURPOSE_PD) continue;
            if (isBroadsider && evalSide != 0 && !ORA_broadsideSensors.canCoverBroadside(w, evalSide)) continue;

            float wDps = ORA_broadsideWeaponEval.computeSustainedDpsWeight(w);
            if (tier == ORA_broadsideWeaponEval.TacticalWeaponTier.PRIMARY_ENERGY_LAUNCHER) wDps *= ORA_broadsideWeaponEval.REGEN_ENERGY_LAUNCHER_WEIGHT;
            else if (tier == ORA_broadsideWeaponEval.TacticalWeaponTier.DUAL_PURPOSE_PD) wDps *= ORA_broadsideWeaponEval.DUAL_PURPOSE_PD_WEIGHT;
            if (wDps <= 0f) continue;

            totalPrimaryDps += wDps;
            if (firing) anyFiring = true;

            Vector2f wLoc = w.getLocation();
            if (wLoc == null || tgtLoc == null) continue;
            float centerDist = Math.max(100f, MathUtils.getDistance(wLoc, tgtLoc));
            float reach = (isDiscMsl && discipline != null) ? discipline.getLiveEffectiveRangeForWeapon(w) : w.getRange();
            if (Math.max(0f, centerDist - tgtRadius) > reach) continue;

            inRangePrimaryDps += wDps;
            float tgtAngDeg = (float) Math.toDegrees(Math.atan2(tgtRadius, centerDist));
            if (w.hasAIHint(AIHints.DO_NOT_AIM) || w.distanceFromArc(tgtLoc) <= (2f + tgtAngDeg)) availPrimaryDps += wDps;
        }

        if (runDpsScan) {
            engagedTime += wDt;
            if (totalPrimaryDps > 0f) {
                if (availPrimaryDps >= totalPrimaryDps * 0.50f) dps50AvailTime += wDt;
                if (anyFiring) primaryFiringTime += wDt;
                if (inRangePrimaryDps < totalPrimaryDps * 0.50f) outOfRangeTime += wDt;
            } else if (targetDist > effRange) {
                outOfRangeTime += wDt;
            }
        }
    }

    void logFinalSummary(CombatEngineAPI engine, ORA_broadsideShipAI.Blackboard bb) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED || finalSummaryLogged || battleStartTime < 0f) return;
        if (solidCycleActive) { if (!solidFiredOffensive) solidWastedActivations++; solidCycleActive = false; }
        finalSummaryLogged = true;
        emitSummary(bb, "FINAL_SUMMARY", (engine != null) ? engine.getTotalElapsedTime(false) : lastRecordedNow);
    }

    private void emitSummary(ORA_broadsideShipAI.Blackboard bb, String eventType, float now) {
        float avgBrg = windowBearingSamples > 0 ? (windowBearingSum / windowBearingSamples) : 0f;
        int nudgePct = windowTotalFrames > 0 ? Math.round(100f * windowNudgeFrames / windowTotalFrames) : 0;
        int brkPct = windowTotalFrames > 0 ? Math.round(100f * windowBreakawayFrames / windowTotalFrames) : 0;
        float meanErr = totalBroadsideSampleTime > 0f ? (totalAbsBroadsideErrWeighted / totalBroadsideSampleTime) : 0f;
        int in75_105 = totalBroadsideSampleTime > 0f ? Math.round(100f * stableBroadsideTime / totalBroadsideSampleTime) : 0;
        int dps50Pct = engagedTime > 0f ? Math.round(100f * dps50AvailTime / engagedTime) : 0;
        int firePct = engagedTime > 0f ? Math.round(100f * primaryFiringTime / engagedTime) : 0;
        int oorPct = engagedTime > 0f ? Math.round(100f * outOfRangeTime / engagedTime) : 0;
        float survPerMin = survivalTransitions / (Math.max(5f, now - battleStartTime) / 60f);

        String summary = "branch=" + activeBranch + " side=" + sideLabel(lastLockedSide) + " pref=" + sideLabel(bb.desiredSide)
                + " avgBrg=" + Math.round(avgBrg) + "deg"
                + " err(mean=" + f1(meanErr) + "deg,p95=" + computeP95Deg(errHistBuckets, totalBroadsideSampleTime) + "deg,in75_105=" + in75_105 + "%)"
                + " dps50=" + dps50Pct + "% fire=" + firePct + "% oor=" + oorPct + "% nudge=" + nudgePct + "% brk=" + brkPct + "%"
                + " dist=" + (bb.targetDist < 99999f ? Math.round(bb.targetDist) : -1)
                + " rng(off=" + Math.round(bb.maxOffensiveRange) + ",eff=" + Math.round(bb.effectiveBroadsideRange)
                + "[L:" + Math.round(bb.portEffectiveRange) + "/R:" + Math.round(bb.stbdEffectiveRange) + "],def=" + Math.round(bb.defensiveRange) + ")"
                + " pwr(avail=" + Math.round(bb.portAvailablePower) + "/" + Math.round(bb.stbdAvailablePower)
                + ",excl=" + Math.round(bb.portExclusivePower) + "/" + Math.round(bb.stbdExclusivePower) + ",sh=" + Math.round(bb.sharedPower) + ")"
                + " flux=" + pct(bb.fluxLevel) + "(H:" + pct(bb.hardFluxLevel) + ") hull=" + pct(ship.getHullLevel())
                + " armor=" + pct(bb.leftArmor) + "/" + pct(bb.rightArmor)
                + " threat=" + f1(bb.totalThreat) + "(q=" + bb.threatenedQuadrants + ")"
                + " mslFired=" + windowMissilesFired + "(tot=" + totalMissilesFired + ")"
                + " held(win=" + windowHeldWindow + ",stg=" + windowHeldStagger + ",flt=" + windowHeldInFlight + ",arc=" + windowHeldArc + ")"
                + " flips=" + completedFlips + "/" + requestedFlips
                + " flipDmg=" + Math.round(flipHullDamage + flipShieldFluxDamage)
                + "(h:" + Math.round(flipHullDamage) + ",s:" + Math.round(flipShieldFluxDamage) + ")"
                + " solidWaste=" + solidWastedActivations + "/" + solidActivations
                + " surv/m=" + f1(survPerMin) + "(n=" + survivalTransitions + ") brks=" + totalBreakaways + " cap=" + captainLabel();
        logRaw(now, eventType, summary);
    }

    void logBreakawayStart(CombatEngineAPI engine, float threat, int quads, float esc, float flux, float lArm, float rArm) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        logRaw(engine != null ? engine.getTotalElapsedTime(false) : 0f, "BREAKAWAY_START",
                "threat=" + f1(threat) + " quads=" + quads + " esc=" + Math.round(esc) + "deg flux=" + pct(flux)
                + " armor=" + pct(lArm) + "/" + pct(rArm));
    }

    void logBreakawayEnd(CombatEngineAPI engine, String reason, float threat, boolean hasThreat, float flux, float hull) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        String pre = (reason != null) ? ("reason=" + reason) : (hasThreat ? ("threat=" + f1(threat)) : "");
        logRaw(engine != null ? engine.getTotalElapsedTime(false) : 0f, "BREAKAWAY_END",
                pre + " flux=" + pct(flux) + " hull=" + pct(hull));
    }

    void logFlankFlip(CombatEngineAPI engine, int oldSide, int newSide, String reason,
            float lArm, float rArm, float lPwr, float rPwr, boolean hasPwr, float flux) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        StringBuilder sb = new StringBuilder(96).append(sideLabel(oldSide)).append("->").append(sideLabel(newSide));
        if (reason != null) sb.append(" reason=").append(reason);
        sb.append(" armor=").append(pct(lArm)).append('/').append(pct(rArm));
        if (hasPwr) sb.append(" pwr=").append(Math.round(lPwr)).append('/').append(Math.round(rPwr));
        sb.append(" flux=").append(pct(flux));
        logRaw(engine != null ? engine.getTotalElapsedTime(false) : 0f, "FLANK_FLIP", sb.toString());
    }

    private String captainLabel() {
        String p = ORA_broadsideShipAI.resolvePersonalityId(ship);
        if (p == null || p.isEmpty()) p = "steady";
        return ORA_broadsideShipAI.isAICoreCaptain(ship) ? (p + "[AI]") : p;
    }

    private static int computeP95Deg(float[] buckets, float totalWeight) {
        if (totalWeight <= 0f) return 0;
        float thresh = totalWeight * 0.95f, accum = 0f;
        for (int i = 0; i < buckets.length; i++) {
            if ((accum += buckets[i]) >= thresh) return (i + 1) * 5;
        }
        return 180;
    }

    private void resetWindow() {
        windowTotalFrames = 0; windowNudgeFrames = 0; windowBreakawayFrames = 0;
        windowBearingSum = 0f; windowBearingSamples = 0; windowMissilesFired = 0;
        windowHeldWindow = 0; windowHeldStagger = 0; windowHeldInFlight = 0; windowHeldArc = 0;
    }

    private void logRaw(float t, String eventType, String details) {
        String hullId = (ship.getHullSpec() != null) ? ship.getHullSpec().getHullId() : "unknown";
        String name = (ship.getName() != null && !ship.getName().isEmpty()) ? ship.getName() : ship.getId();
        LOG.info("[ORA_AI] t=" + f1(t) + "s [" + eventType + "] " + name + " (" + hullId + ") " + details);
    }

    private static String sideLabel(int side) { return side > 0 ? "L" : (side < 0 ? "R" : "-"); }
    private static String pct(float v) { return Math.round(v * 100f) + "%"; }
    private static String f1(float v) { return String.valueOf(Math.round(v * 10f) / 10f); }
}
