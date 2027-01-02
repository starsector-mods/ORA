package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_combatAIUtil;
import data.shipsystems.scripts.ORA_bulwarkStats;
import org.lwjgl.util.vector.Vector2f;

/**
 * AI controller for Bulwark Shield (ora_bulwark).
 * Tracks actual incoming hard-flux rate so Grace only braces against missile threats or real
 * heavy fire that exceeds Bulwark's 0.015x base flux capacity/sec self-drain break-even,
 * instead of self-cooking on stray light lasers.
 */
public class ORA_bulwarkAI implements ShipSystemAIScript {

    private static final float SELF_DRAIN_FRAC_PER_SEC = 0.015f;
    private static final float REDUCTION_FRAC = ORA_bulwarkStats.SHIELD_DAMAGE_REDUCTION_PCT / 100f;
    // Break-even incoming hard flux (pre-reduction) = selfDrain / reductionFrac (~2.86x selfDrain)
    private static final float ENABLE_RATIO = 0.90f / REDUCTION_FRAC;
    private static final float HOLD_RATIO = 0.55f / REDUCTION_FRAC;
    private static final float MAX_FLUX_TO_ENABLE = 0.72f;
    private static final float MAX_FLUX_TO_HOLD = 0.84f;
    private static final float RELEASE_SAFE_DELAY = 0.65f;
    private static final float RATE_SMOOTHING_TAU = 1.0f;

    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private CombatEngineAPI engine;
    private final IntervalUtil timer = new IntervalUtil(0.10f, 0.16f);

    private float prevHardFlux = -1f;
    private float smoothedExternalHardFluxRate = 0f;
    private float safeElapsed = 0f;

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (ship == null || system == null || flags == null || engine == null || engine.isPaused() || amount <= 0f) {
            return;
        }
        if (!ORA_combatAIUtil.isLiveShip(ship) || ship.isShipSystemDisabled() || ship.controlsLocked()) {
            prevHardFlux = -1f;
            smoothedExternalHardFluxRate = 0f;
            return;
        }
        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.getMaxFlux() <= 0f) {
            return;
        }

        boolean isOn = system.isOn();
        SystemState sysState = system.getState();
        float currHardFlux = flux.getHardFlux();
        float selfDrainRate = system.getFluxPerSecond();
        if (selfDrainRate <= 0f) {
            float baseCap = ship.getMutableStats() != null
                    ? ship.getMutableStats().getFluxCapacity().getBaseValue()
                    : flux.getMaxFlux();
            selfDrainRate = SELF_DRAIN_FRAC_PER_SEC * baseCap;
        }

        ShieldAPI shield = ship.getShield();
        boolean shieldUp = shield != null && shield.isOn();
        float fluxLevel = flux.getFluxLevel();

        // Estimate pre-reduction external hard-flux pressure (flux/sec) arriving on shields,
        // adding back active hard-flux dissipation while shields are up.
        // Starsector charges f/s at 100% whenever system.isOn() (IN and ACTIVE), and 0 during OUT.
        if (prevHardFlux >= 0f) {
            float hardDissRate = (shieldUp && currHardFlux > 0f && ship.getMutableStats() != null)
                    ? ORA_combatAIUtil.getHardFluxDiss(ship)
                        * Math.max(0f, ship.getMutableStats().getFluxDissipation().getModifiedValue())
                    : 0f;
            float deltaHard = Math.max(0f, (currHardFlux - prevHardFlux) + hardDissRate * amount);
            float rawRate = deltaHard / amount;
            float externalPreReductionRate;
            if (isOn || sysState == SystemState.OUT) {
                float netHitRate = isOn ? Math.max(0f, rawRate - selfDrainRate) : rawRate;
                float effMult = Math.max(ORA_bulwarkStats.MIN_SHIELD_DAMAGE_MULT,
                        1f - REDUCTION_FRAC * Math.max(0f, system.getEffectLevel()));
                externalPreReductionRate = netHitRate / effMult;
            } else {
                externalPreReductionRate = rawRate;
            }
            float alpha = Math.min(1f, amount / RATE_SMOOTHING_TAU);
            smoothedExternalHardFluxRate += (externalPreReductionRate - smoothedExternalHardFluxRate) * alpha;
        }
        prevHardFlux = currHardFlux;

        // Immediate safety drop if overloaded/venting, shield dropped (after IN finishes queuing
        // SHIELD_MOD's auto-raise), or approaching overload
        boolean shieldDroppedAfterStartup = !shieldUp && sysState != SystemState.IN;
        if (isOn && (flux.isOverloadedOrVenting() || shieldDroppedAfterStartup || fluxLevel >= MAX_FLUX_TO_HOLD
                || flags.hasFlag(AIFlags.SAFE_VENT))) {
            safeElapsed = 0f;
            if (system.canBeActivated()) {
                ship.useSystem();
            }
            return;
        }

        boolean worthHolding = missileDangerDir != null
                || smoothedExternalHardFluxRate >= selfDrainRate * HOLD_RATIO;
        if (worthHolding) {
            safeElapsed = 0f;
        } else if (isOn) {
            safeElapsed += amount;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }

        if (!isOn) {
            if (!ORA_combatAIUtil.hasShield(ship) || ship.isPhased()
                    || flux.isOverloadedOrVenting() || fluxLevel > MAX_FLUX_TO_ENABLE
                    || flags.hasFlag(AIFlags.SAFE_VENT) || system.getCooldownRemaining() > 0f
                    || !system.canBeActivated()) {
                return;
            }
            boolean heavyBurst = smoothedExternalHardFluxRate >= selfDrainRate * ENABLE_RATIO;
            boolean emergencyHull = ship.getHullLevel() < 0.45f && flags.hasFlag(AIFlags.HAS_INCOMING_DAMAGE);
            if (missileDangerDir != null || heavyBurst || emergencyHull) {
                safeElapsed = 0f;
                ship.useSystem();
            }
        } else if (safeElapsed >= RELEASE_SAFE_DELAY && system.canBeActivated()) {
            safeElapsed = 0f;
            ship.useSystem();
        }
    }
}
