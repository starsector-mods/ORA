package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import org.apache.log4j.Logger;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;

/**
 * Low-noise combat behavior telemetry for ORA_broadsideShipAI.
 *
 * Every logging path checks ORA_broadsideShipAI.TELEMETRY_ENABLED before any
 * string formatting or concatenation so runtime overhead is essentially zero when
 * telemetry is disabled.
 */
final class ORA_aiTelemetry {

    private static final Logger LOG = Global.getLogger(ORA_broadsideShipAI.class);
    private static final float TELEMETRY_INTERVAL_SECONDS = 5.0f;

    private final ShipAPI ship;

    private String activeBranch = "INIT";
    private float nextTelemetryTime = -1f;
    private int windowTotalFrames = 0;
    private int windowNudgeFrames = 0;
    private int windowBreakawayFrames = 0;
    private float windowBearingSum = 0f;
    private int windowBearingSamples = 0;
    private int windowMissilesFired = 0;
    private int windowHeldStagger = 0;
    private int windowHeldInFlight = 0;
    private int windowHeldWindow = 0;
    private int windowHeldArcOrTarget = 0;
    private int totalMissilesFired = 0;
    private int totalFlankFlips = 0;
    private int totalBreakaways = 0;

    ORA_aiTelemetry(ShipAPI ship) {
        this.ship = ship;
    }

    void setActiveBranch(String branch) {
        this.activeBranch = branch;
    }

    void recordNudgeFrame() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowNudgeFrames++;
    }

    void recordBreakawayFrame() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowBreakawayFrames++;
    }

    void recordBreakawayStart() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        totalBreakaways++;
    }

    void recordFlankFlip() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        totalFlankFlips++;
    }

    void recordMissileFired() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowMissilesFired++;
        totalMissilesFired++;
    }

    void recordHeldStagger() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowHeldStagger++;
    }

    void recordHeldInFlight() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowHeldInFlight++;
    }

    void recordHeldWindow() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowHeldWindow++;
    }

    void recordHeldArcOrTarget() {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) return;
        windowHeldArcOrTarget++;
    }

    void recordFrame(CombatEngineAPI engine, float now, boolean isBroadsider,
            int lockedSide, ShipAPI primaryTarget, float targetDist, float maxBroadsideRange,
            float fluxLevel, float hardFluxLevel, float leftArmor, float rightArmor,
            float totalThreat, int threatenedQuadrants, boolean breakawayActive) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) {
            return;
        }
        windowTotalFrames++;
        if (isBroadsider && lockedSide != 0 && primaryTarget != null
                && primaryTarget.isAlive() && !primaryTarget.isHulk()
                && targetDist <= Math.max(1800f, maxBroadsideRange + 400f)) {
            float rel = MathUtils.getShortestRotation(ship.getFacing(),
                    VectorUtils.getAngle(ship.getLocation(), primaryTarget.getLocation()));
            windowBearingSum += rel * lockedSide;
            windowBearingSamples++;
        }

        if (nextTelemetryTime < 0f) {
            nextTelemetryTime = now + TELEMETRY_INTERVAL_SECONDS;
            return;
        }
        if (now < nextTelemetryTime) {
            return;
        }
        nextTelemetryTime = now + TELEMETRY_INTERVAL_SECONDS;

        // Only log when ship has an enemy within reasonable tactical distance or fired missiles
        if (targetDist > 3000f && windowMissilesFired == 0 && !breakawayActive) {
            resetWindow();
            return;
        }

        float avgBearing = windowBearingSamples > 0 ? (windowBearingSum / windowBearingSamples) : 0f;
        int nudgePct = windowTotalFrames > 0 ? Math.round(100f * windowNudgeFrames / windowTotalFrames) : 0;
        int brkPct = windowTotalFrames > 0 ? Math.round(100f * windowBreakawayFrames / windowTotalFrames) : 0;

        String summary = "branch=" + activeBranch
                + " side=" + sideLabel(lockedSide)
                + " avgBrg=" + Math.round(avgBearing) + "deg"
                + " nudge=" + nudgePct + "%"
                + " brk=" + brkPct + "%"
                + " dist=" + (targetDist < 99999f ? Math.round(targetDist) : -1)
                + " flux=" + pct(fluxLevel) + "(H:" + pct(hardFluxLevel) + ")"
                + " hull=" + pct(ship.getHullLevel())
                + " armor=" + pct(leftArmor) + "/" + pct(rightArmor)
                + " threat=" + f1(totalThreat) + "(q=" + threatenedQuadrants + ")"
                + " mslFired=" + windowMissilesFired + "(tot=" + totalMissilesFired + ")"
                + " held(win=" + windowHeldWindow + ",stg=" + windowHeldStagger
                + ",flt=" + windowHeldInFlight + ",arc=" + windowHeldArcOrTarget + ")"
                + " flips=" + totalFlankFlips + " brks=" + totalBreakaways;
        logRaw(engine, "SUMMARY", summary);
        resetWindow();
    }

    void logBreakawayStart(CombatEngineAPI engine, float totalThreat, int threatenedQuadrants,
            float escapeAngle, float fluxLevel, float leftArmor, float rightArmor) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) {
            return;
        }
        logRaw(engine, "BREAKAWAY_START", "threat=" + f1(totalThreat)
                + " quads=" + threatenedQuadrants
                + " esc=" + Math.round(escapeAngle) + "deg"
                + " flux=" + pct(fluxLevel)
                + " armor=" + pct(leftArmor) + "/" + pct(rightArmor));
    }

    void logBreakawayEnd(CombatEngineAPI engine, String reason, float totalThreat,
            boolean hasThreat, float fluxLevel, float hullLevel) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) {
            return;
        }
        if (reason != null) {
            logRaw(engine, "BREAKAWAY_END", "reason=" + reason
                    + " flux=" + pct(fluxLevel)
                    + " hull=" + pct(hullLevel));
        } else {
            logRaw(engine, "BREAKAWAY_END", (hasThreat ? "threat=" + f1(totalThreat) : "")
                    + " flux=" + pct(fluxLevel)
                    + " hull=" + pct(hullLevel));
        }
    }

    void logFlankFlip(CombatEngineAPI engine, int oldSide, int newSide, String reason,
            float leftArmor, float rightArmor, float leftPower, float rightPower,
            boolean hasPower, float fluxLevel) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED) {
            return;
        }
        StringBuilder sb = new StringBuilder(96);
        sb.append(sideLabel(oldSide)).append("->").append(sideLabel(newSide));
        if (reason != null) {
            sb.append(" reason=").append(reason);
        }
        sb.append(" armor=").append(pct(leftArmor)).append('/').append(pct(rightArmor));
        if (hasPower) {
            sb.append(" pwr=").append(Math.round(leftPower)).append('/').append(Math.round(rightPower));
        }
        sb.append(" flux=").append(pct(fluxLevel));
        logRaw(engine, "FLANK_FLIP", sb.toString());
    }

    void logMissileFire(CombatEngineAPI engine, String wid, ORA_missileDiscipline.MissileRole role,
            boolean usesAmmo, int ammo, ShipAPI target, float edgeDist,
            float tgtFlux, boolean tgtShieldOn, int inFlight) {
        if (!ORA_broadsideShipAI.TELEMETRY_ENABLED || target == null) {
            return;
        }
        String tgtId = target.getHullSpec() != null ? target.getHullSpec().getHullId() : target.getId();
        logRaw(engine, "MISSILE_FIRE", "wep=" + wid
                + " role=" + role
                + " ammo=" + (usesAmmo ? ammo : -1)
                + " tgt=" + tgtId
                + " dist=" + Math.round(edgeDist)
                + " tgtFlux=" + pct(tgtFlux)
                + " tgtShld=" + (tgtShieldOn ? "ON" : "OFF")
                + " inFlight=" + inFlight);
    }

    private void resetWindow() {
        windowTotalFrames = 0;
        windowNudgeFrames = 0;
        windowBreakawayFrames = 0;
        windowBearingSum = 0f;
        windowBearingSamples = 0;
        windowMissilesFired = 0;
        windowHeldStagger = 0;
        windowHeldInFlight = 0;
        windowHeldWindow = 0;
        windowHeldArcOrTarget = 0;
    }

    private void logRaw(CombatEngineAPI engine, String eventType, String details) {
        String hullId = (ship.getHullSpec() != null) ? ship.getHullSpec().getHullId() : "unknown";
        String name = (ship.getName() != null && !ship.getName().isEmpty()) ? ship.getName() : ship.getId();
        float t = (engine != null) ? engine.getTotalElapsedTime(false) : 0f;
        LOG.info("[ORA_AI] t=" + f1(t) + "s [" + eventType + "] " + name + " (" + hullId + ") " + details);
    }

    private static String sideLabel(int side) {
        if (side > 0) return "L";
        if (side < 0) return "R";
        return "-";
    }

    private static String pct(float v) {
        return Math.round(v * 100f) + "%";
    }

    private static String f1(float v) {
        return String.valueOf(Math.round(v * 10f) / 10f);
    }
}
