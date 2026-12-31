package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.AIHints;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_broadsideShipAI;
import data.scripts.ai.ORA_combatAIUtil;
import data.scripts.ai.ORA_missileDiscipline;
import data.shipsystems.scripts.ORA_solid;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * AI controller for Solid State Capacitors (ora_solid — 2-charge Supercooled Hyper-Cycle).
 *
 * Fires freely when aligned energy weapons have a credible shot and flux is safe,
 * while reserving the final charge for opportunistic kill/pressure windows or low flux.
 */
public class ORA_solidAI implements ShipSystemAIScript {

    public static final float MAX_ACTIVATION_FLUX = 0.70f;
    public static final float MAX_ACTIVATION_HARD_FLUX = ORA_combatAIUtil.SOLID_MAX_ACTIVATION_HARD_FLUX;
    private static final float ACTIVE_HOLD_MAX_FLUX = 0.72f;
    private static final float LAST_CHARGE_MAX_FLUX = 0.55f;
    private static final float BURST_HEADROOM_SECONDS = 1.5f;
    private static final float BASE_DISS_FRAC = 0.65f;
    private static final float CREDIBLE_ARC_SLOP_DEG = 8f;
    private static final float HEADROOM_ARC_SLOP_DEG = 12f;
    private static final float ACTIVATION_MAX_CD = 0.85f;
    private static final float CONTINUOUS_BEAM_MIN_FLUX = 0.40f;
    private static final float SEMPITERNAL_FPS_MULT = 1.4f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);

    public static float computeMaxHardFlux(ShipAPI ship, float hardFluxDiss, float shieldDmgMult,
            boolean isAICore, float captainAgg, float threatRatio) {
        return ORA_combatAIUtil.computeSolidMaxHardFlux(
                ship, hardFluxDiss, shieldDmgMult, isAICore, captainAgg, threatRatio);
    }

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (ship == null || system == null || flags == null || engine == null || engine.isPaused()) return;
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isRetreating()) return;

        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.isOverloadedOrVenting() || flux.getMaxFlux() <= 0f) return;

        float fluxLevel = flux.getFluxLevel();
        float hardFluxLevel = flux.getHardFlux() / flux.getMaxFlux();
        SystemState state = system.getState();

        if (state == SystemState.IN || state == SystemState.ACTIVE) {
            boolean inCrossfire = ORA_broadsideShipAI.isInCrossfire(engine, ship);
            float hardFluxDiss = ORA_combatAIUtil.getHardFluxDiss(ship);
            float shieldDmgMult = ORA_combatAIUtil.getShieldDmgMult(ship);
            float agg = ORA_broadsideShipAI.getCaptainAggression(ship);
            boolean isCore = ORA_broadsideShipAI.isAICoreCaptain(ship);
            float threatRatio = ORA_broadsideShipAI.getThreatRatio(engine, ship);
            float maxHardFlux = computeMaxHardFlux(ship, hardFluxDiss, shieldDmgMult, isCore, agg, threatRatio);

            boolean cautiousBackoff = agg < -0.2f && (fluxLevel > 0.60f || flags.hasFlag(AIFlags.BACK_OFF));
            if (!inCrossfire && !cautiousBackoff && fluxLevel < ACTIVE_HOLD_MAX_FLUX && hardFluxLevel < maxHardFlux
                    && !flags.hasFlag(AIFlags.BACK_OFF) && !flags.hasFlag(AIFlags.BACKING_OFF)
                    && !flags.hasFlag(AIFlags.RUN_QUICKLY) && !flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                    && !flags.hasFlag(AIFlags.SAFE_VENT)) {
                ORA_combatAIUtil.setFlagFresh(flags, AIFlags.DO_NOT_VENT, 0.35f);
                ORA_combatAIUtil.setFlagFresh(flags, AIFlags.DO_NOT_BACK_OFF, 0.35f);
            }
            return;
        }

        if (state != SystemState.IDLE || system.getCooldownRemaining() > 0f || system.isOutOfAmmo()
                || ship.isShipSystemDisabled() || ship.controlsLocked()) return;

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;

        boolean inCrossfire = ORA_broadsideShipAI.isInCrossfire(engine, ship);
        boolean blocked = inCrossfire || flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY) || flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                || flags.hasFlag(AIFlags.SAFE_VENT);
        if (blocked) return;

        ShipAPI effTarget = ORA_combatAIUtil.resolveCombatTarget(engine, ship, target, false);
        if (effTarget == null) return;

        float hardFluxDiss = ORA_combatAIUtil.getHardFluxDiss(ship);
        float shieldDmgMult = ORA_combatAIUtil.getShieldDmgMult(ship);
        float agg = ORA_broadsideShipAI.getCaptainAggression(ship);
        boolean isCore = ORA_broadsideShipAI.isAICoreCaptain(ship);
        float threatRatio = ORA_broadsideShipAI.getThreatRatio(engine, ship);
        float maxHardFlux = computeMaxHardFlux(ship, hardFluxDiss, shieldDmgMult, isCore, agg, threatRatio);

        if (fluxLevel >= MAX_ACTIVATION_FLUX || hardFluxLevel >= maxHardFlux) return;

        boolean lastCharge = system.getMaxAmmo() > 1 && system.getAmmo() <= 1;
        if (lastCharge && !isTargetOpportunistic(effTarget) && fluxLevel > LAST_CHARGE_MAX_FLUX) {
            return;
        }

        // Net flux/sec under active Hyper-Cycle is 2.0 * 0.5 = 1.0x baseline
        float effDissFrac = Math.min(0.90f, BASE_DISS_FRAC + Math.max(0f, hardFluxDiss) * 0.5f);
        float shotCostMult = ORA_solid.FLUX_COST_MULT;
        float effFpsMult = 1f;
        int eval = evaluateBattery(flux, effTarget, effDissFrac, effFpsMult, shotCostMult);
        boolean credibleShot = (eval & 1) != 0;
        boolean hasHeadroom = (eval & 2) != 0;

        if (!credibleShot || !hasHeadroom) return;
        if (!system.canBeActivated() || !AIUtils.canUseSystemThisFrame(ship)) return;

        ORA_combatAIUtil.setFlagFresh(flags, AIFlags.DO_NOT_VENT, 0.50f);
        ship.useSystem();
    }

    private static boolean isTargetOpportunistic(ShipAPI target) {
        if (target == null) return false;
        FluxTrackerAPI tFlux = target.getFluxTracker();
        if (tFlux != null && (tFlux.isOverloadedOrVenting() || tFlux.getFluxLevel() >= 0.55f)) {
            return true;
        }
        return target.getShield() == null || target.getShield().isOff() || target.getHullLevel() <= 0.55f;
    }

    private int evaluateBattery(FluxTrackerAPI flux, ShipAPI target, float effDissFrac,
            float effFpsMult, float shotCostMult) {
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null || weapons.isEmpty() || target.getLocation() == null) return 0;

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        if (disc != null) disc.ensureCacheFresh(engine);
        float now = engine.getTotalElapsedTime(false);
        float fluxLevel = (flux.getMaxFlux() > 0f) ? flux.getFluxLevel() : 0f;
        Vector2f tgtLoc = target.getLocation();
        float tgtR = target.getCollisionRadius();

        int primaryCount = 0, primaryBearing = 0, dualBearing = 0;
        boolean primaryCredible = false, dualCredible = false;
        float primaryFps = 0f, primaryVolley = 0f, dualFps = 0f, dualVolley = 0f;

        for (int i = 0, n = weapons.size(); i < n; i++) {
            WeaponAPI w = weapons.get(i);
            if (!isUsableEnergyWeapon(w)) continue;
            boolean isDual = w.hasAIHint(AIHints.PD_ALSO);
            boolean isPrimary = !isDual && !w.hasAIHint(AIHints.PD) && !w.hasAIHint(AIHints.PD_ONLY);
            if (!isPrimary && !isDual) continue;
            if (isPrimary) primaryCount++;
            if (w.usesAmmo() && w.getAmmo() <= 0) continue;
            Vector2f wLoc = w.getLocation();
            if (wLoc == null) continue;

            boolean hasDiscProfile = disc != null && disc.hasMissileProfile(w);
            float wRange = hasDiscProfile ? disc.getLiveEffectiveRangeForWeapon(w) : w.getRange();
            float centerDist = MathUtils.getDistance(wLoc, tgtLoc);
            float edgeDist = Math.max(0f, centerDist - tgtR);
            if (edgeDist > wRange) continue;

            float tgtAngDeg = (float) Math.toDegrees(Math.atan2(tgtR, Math.max(100f, centerDist)));
            float aimAng = VectorUtils.getAngle(wLoc, tgtLoc);
            boolean doNotAim = w.hasAIHint(AIHints.DO_NOT_AIM);
            boolean inCredibleArc = doNotAim || w.distanceFromArc(tgtLoc) <= (CREDIBLE_ARC_SLOP_DEG + tgtAngDeg);
            boolean barrelReady = doNotAim
                    || Math.abs(MathUtils.getShortestRotation(w.getCurrAngle(), aimAng))
                            <= Math.max(40f, w.getTurnRate() * 1.3f + tgtAngDeg);

            boolean continuousBeam = w.isBeam() && !w.isBurstBeam();
            boolean discReady = !hasDiscProfile
                    || disc.isWeaponReadyAndAuthorizedForSystem(engine, w, target, now);
            if (inCredibleArc && barrelReady && discReady
                    && (!continuousBeam || fluxLevel >= CONTINUOUS_BEAM_MIN_FLUX)
                    && (w.isFiring() || w.isInBurst() || w.getCooldownRemaining() <= ACTIVATION_MAX_CD)) {
                if (isPrimary) primaryCredible = true; else dualCredible = true;
            }

            if (doNotAim || w.distanceFromArc(tgtLoc) <= (HEADROOM_ARC_SLOP_DEG + tgtAngDeg)) {
                float rawFps = (w.getDerivedStats() != null) ? w.getDerivedStats().getFluxPerSecond() : 0f;
                if ("ora_sempiternal".equals(w.getId()) && w.getChargeLevel() >= 0.8f) {
                    rawFps *= SEMPITERNAL_FPS_MULT;
                }
                float shot = ORA_missileDiscipline.computeCommitFlux(w) * shotCostMult;
                float effFps = rawFps * effFpsMult;
                float effVolley = (shot > 0f ? shot : effFps * 0.5f);
                if (isPrimary) {
                    primaryFps += effFps; primaryVolley += effVolley; primaryBearing++;
                } else {
                    dualFps += effFps; dualVolley += effVolley; dualBearing++;
                }
            }
        }

        boolean credible = (primaryCount > 0) ? primaryCredible : dualCredible;
        int bearing = (primaryCount > 0) ? primaryBearing : dualBearing;
        boolean headroom = false;
        if (bearing > 0) {
            float fps = (primaryCount > 0) ? primaryFps : dualFps;
            float volley = (primaryCount > 0) ? primaryVolley : dualVolley;
            float diss = (ship.getMutableStats() != null && ship.getMutableStats().getFluxDissipation() != null)
                    ? ship.getMutableStats().getFluxDissipation().getModifiedValue() : 0f;
            float netBurn = Math.max(0f, fps - diss * effDissFrac) * BURST_HEADROOM_SECONDS;
            float required = Math.max(volley, netBurn);
            headroom = (flux.getMaxFlux() - flux.getCurrFlux()) >= required;
        }
        return (credible ? 1 : 0) | (headroom ? 2 : 0);
    }

    private static boolean isUsableEnergyWeapon(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.isDisabled() || w.isPermanentlyDisabled()) return false;
        if (w.getType() != WeaponType.ENERGY) return false;
        if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) return false;
        return !w.hasAIHint(AIHints.ANTI_FTR) && !w.hasAIHint(AIHints.SYSTEM);
    }
}
