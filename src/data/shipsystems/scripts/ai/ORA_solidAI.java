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
import data.scripts.ai.ORA_missileDiscipline;
import data.shipsystems.scripts.ORA_solid;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_solidAI implements ShipSystemAIScript {

    public static final float MAX_ACTIVATION_FLUX = 0.78f;
    public static final float MAX_ACTIVATION_HARD_FLUX = 0.72f;
    private static final float BRIDGE_MIN_FLUX = 0.48f;
    private static final float BRIDGE_MAX_HARD_FLUX = 0.48f;
    private static final float BURST_HEADROOM_SECONDS = 2.0f;
    private static final float BASE_DISS_FRAC = 0.65f;
    private static final float HEADROOM_SAFETY_MULT = 1.05f;
    private static final float CREDIBLE_ARC_DEG = 20f;
    private static final float HEADROOM_ARC_DEG = 25f;
    private static final float CREDIBLE_MAX_CD = 0.45f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.15f, 0.25f);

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
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating()) return;

        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.isOverloadedOrVenting() || flux.getMaxFlux() <= 0f) return;

        float fluxLevel = flux.getFluxLevel();
        float hardFluxLevel = flux.getHardFlux() / flux.getMaxFlux();
        SystemState state = system.getState();
        boolean inCrossfire = ORA_broadsideShipAI.isInCrossfire(engine, ship);
        boolean underHeavyThreat = ORA_broadsideShipAI.isUnderHeavyThreat(engine, ship);

        float hardFluxDiss = 0f, shieldDmgMult = 1f;
        if (ship.getMutableStats() != null) {
            if (ship.getMutableStats().getHardFluxDissipationFraction() != null) {
                hardFluxDiss = ship.getMutableStats().getHardFluxDissipationFraction().getModifiedValue();
            }
            if (ship.getMutableStats().getShieldDamageTakenMult() != null) {
                shieldDmgMult = ship.getMutableStats().getShieldDamageTakenMult().getModifiedValue();
            }
        }
        float agg = ORA_broadsideShipAI.getCaptainAggression(ship);
        boolean isCore = ORA_broadsideShipAI.isAICoreCaptain(ship);
        float threatRatio = ORA_broadsideShipAI.getThreatRatio(engine, ship);

        float effDissFrac = Math.min(0.90f, BASE_DISS_FRAC + Math.max(0f, hardFluxDiss) * 0.5f);
        float maxHardFlux = MAX_ACTIVATION_HARD_FLUX;
        if (!underHeavyThreat && (shieldDmgMult < 0.95f || hardFluxDiss > 0.01f)) {
            maxHardFlux = Math.min(0.78f, MAX_ACTIVATION_HARD_FLUX
                    + Math.max(0f, 1f - shieldDmgMult) * 0.25f + Math.max(0f, hardFluxDiss) * 0.25f);
        }
        if ((isCore || agg >= 0.9f) && threatRatio > 1.0f) {
            maxHardFlux = Math.min(maxHardFlux, 0.62f);
        }

        if (state == SystemState.IN || state == SystemState.ACTIVE) {
            flags.setFlag(AIFlags.DO_NOT_VENT, 0.35f);
            boolean cautiousBackoff = agg < -0.2f && (fluxLevel > 0.60f || flags.hasFlag(AIFlags.BACK_OFF));
            if (!inCrossfire && !cautiousBackoff && fluxLevel < MAX_ACTIVATION_FLUX && hardFluxLevel < maxHardFlux
                    && !flags.hasFlag(AIFlags.BACK_OFF) && !flags.hasFlag(AIFlags.BACKING_OFF)
                    && !flags.hasFlag(AIFlags.RUN_QUICKLY) && !flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)) {
                flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.35f);
            }
            return;
        }

        if (state != SystemState.IDLE || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()) return;

        boolean blocked = inCrossfire || flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY) || flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)
                || flags.hasFlag(AIFlags.SAFE_VENT);
        ShipAPI effTarget = isValidTarget(target) ? target
                : (isValidTarget(ship.getShipTarget()) ? ship.getShipTarget() : null);

        float now = engine.getTotalElapsedTime(false);
        // Bitmask: bit 0 = credible shot, bit 1 = flux headroom, bit 2 = actively firing primary energy
        int eval = (!blocked && effTarget != null) ? evaluateBattery(flux, effTarget, effDissFrac, now) : 0;
        boolean credibleShot = (eval & 1) != 0;
        boolean hasHeadroom = (eval & 2) != 0;
        boolean activelyFiring = (eval & 4) != 0;

        if (!blocked && credibleShot) {
            boolean inMain = fluxLevel >= ORA_solid.MIN_ACTIVATION_FLUX
                    && fluxLevel < MAX_ACTIVATION_FLUX && hardFluxLevel < maxHardFlux && hasHeadroom;
            boolean inBridge = fluxLevel >= BRIDGE_MIN_FLUX && fluxLevel < ORA_solid.MIN_ACTIVATION_FLUX
                    && hardFluxLevel < BRIDGE_MAX_HARD_FLUX && activelyFiring;
            if (inMain || inBridge) flags.setFlag(AIFlags.DO_NOT_VENT, 0.35f);
        }

        timer.advance(amount);
        if (!timer.intervalElapsed() || !AIUtils.canUseSystemThisFrame(ship)) return;

        if (blocked || !credibleShot || !hasHeadroom) return;
        if (fluxLevel <= ORA_solid.MIN_ACTIVATION_FLUX || fluxLevel >= MAX_ACTIVATION_FLUX
                || hardFluxLevel >= maxHardFlux) return;

        flags.setFlag(AIFlags.DO_NOT_VENT, 0.75f);
        ship.useSystem();
    }

    private int evaluateBattery(FluxTrackerAPI flux, ShipAPI target, float effDissFrac, float now) {
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null || weapons.isEmpty() || target.getLocation() == null) return 0;

        ORA_missileDiscipline disc = ORA_missileDiscipline.getForShip(engine, ship);
        float solidFluxMult = 1f - ORA_solid.ENERGY_FLUX_REDUCTION;
        Vector2f tgtLoc = target.getLocation();
        float tgtR = target.getCollisionRadius();

        int primaryCount = 0, primaryBearing = 0, dualBearing = 0;
        boolean primaryCredible = false, dualCredible = false, primaryFiring = false;
        float primaryFps = 0f, primaryVolley = 0f, dualFps = 0f, dualVolley = 0f;

        for (int i = 0, n = weapons.size(); i < n; i++) {
            WeaponAPI w = weapons.get(i);
            if (!isUsableEnergyWeapon(w)) continue;
            boolean isDual = w.hasAIHint(AIHints.PD_ALSO);
            boolean isPrimary = !isDual && !w.hasAIHint(AIHints.PD) && !w.hasAIHint(AIHints.PD_ONLY);
            if (!isPrimary && !isDual) continue;
            if (isPrimary) {
                primaryCount++;
                if (w.isFiring() || w.getCooldownRemaining() > 0f) primaryFiring = true;
            }
            Vector2f wLoc = w.getLocation();
            if (wLoc == null) continue;

            boolean hasDiscProfile = disc != null && disc.hasMissileProfile(w);
            float wRange = hasDiscProfile ? disc.getLiveEffectiveRangeForWeapon(w) : w.getRange();
            float edgeDist = Math.max(0f, MathUtils.getDistance(wLoc, tgtLoc) - tgtR);
            boolean doNotAim = w.hasAIHint(AIHints.DO_NOT_AIM);

            if (hasDiscProfile) {
                if (disc.isWeaponReadyAndAuthorizedForSystem(engine, w, target, now)) {
                    if (isPrimary) primaryCredible = true; else dualCredible = true;
                }
            } else if ((w.isFiring() || w.isInBurst() || w.getCooldownRemaining() <= CREDIBLE_MAX_CD)
                    && edgeDist <= wRange
                    && (doNotAim || w.distanceFromArc(tgtLoc) <= CREDIBLE_ARC_DEG)) {
                if (isPrimary) primaryCredible = true; else dualCredible = true;
            }

            if (edgeDist <= wRange && (doNotAim || w.distanceFromArc(tgtLoc) <= HEADROOM_ARC_DEG)) {
                float rawFps = (w.getDerivedStats() != null) ? w.getDerivedStats().getFluxPerSecond() : 0f;
                float shot = w.getFluxCostToFire();
                float effFps = rawFps * solidFluxMult;
                float effVolley = (shot > 0f ? shot : rawFps * 0.5f) * solidFluxMult;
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
            float required = Math.max(volley, netBurn) * HEADROOM_SAFETY_MULT;
            headroom = (flux.getMaxFlux() - flux.getCurrFlux()) >= required;
        }
        return (credible ? 1 : 0) | (headroom ? 2 : 0) | (primaryFiring ? 4 : 0);
    }

    private boolean isValidTarget(ShipAPI t) {
        return t != null && t.isAlive() && !t.isHulk() && !t.isPhased() && t.getOwner() != ship.getOwner();
    }

    private static boolean isUsableEnergyWeapon(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.isDisabled() || w.isPermanentlyDisabled()) return false;
        if (w.getType() != WeaponType.ENERGY) return false;
        if (w.usesAmmo() && w.getAmmo() <= 0 && w.getAmmoPerSecond() <= 0f) return false;
        return !w.hasAIHint(AIHints.ANTI_FTR) && !w.hasAIHint(AIHints.SYSTEM);
    }
}
