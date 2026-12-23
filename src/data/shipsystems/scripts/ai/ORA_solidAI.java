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
import com.fs.starfarer.api.util.IntervalUtil;
import data.shipsystems.scripts.ORA_solid;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_solidAI implements ShipSystemAIScript {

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
        if (ship == null || system == null || flags == null || engine == null || engine.isPaused()) {
            return;
        }
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating()) {
            return;
        }

        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.isOverloadedOrVenting() || flux.getMaxFlux() <= 0f) {
            return;
        }

        float fluxLevel = flux.getFluxLevel();
        float hardFluxLevel = flux.getHardFlux() / flux.getMaxFlux();
        SystemState state = system.getState();

        // While charging up or active, avoid premature back-off only while flux and danger are safe
        if (state == SystemState.IN || state == SystemState.ACTIVE) {
            flags.setFlag(AIFlags.DO_NOT_VENT, 0.35f);
            if (fluxLevel < 0.78f && hardFluxLevel < 0.72f
                    && !flags.hasFlag(AIFlags.RUN_QUICKLY)
                    && !flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER)) {
                flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.35f);
            }
            return;
        }

        if (state != SystemState.IDLE || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()) {
            return;
        }

        // Never override survival / retreat / critical-DPS danger flags
        boolean dangerFlags = flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY)
                || flags.hasFlag(AIFlags.IN_CRITICAL_DPS_DANGER);

        ShipAPI effectiveTarget = pickValidTarget(target);

        // Suppress premature venting only in safe activation windows (never trap a ship at 45-50% or high hard flux)
        if (!dangerFlags && !flags.hasFlag(AIFlags.BACK_OFF)
                && effectiveTarget != null && isTargetInEnergyRange(effectiveTarget)) {
            boolean inMainWindow = fluxLevel >= ORA_solid.MIN_ACTIVATION_FLUX
                    && fluxLevel < 0.78f && hardFluxLevel < 0.70f;
            boolean inBridgeWindow = fluxLevel >= 0.48f && fluxLevel < ORA_solid.MIN_ACTIVATION_FLUX
                    && hardFluxLevel < 0.45f && isActivelyFiringEnergy();
            if (inMainWindow || inBridgeWindow) {
                flags.setFlag(AIFlags.DO_NOT_VENT, 0.35f);
            }
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }
        if (!AIUtils.canUseSystemThisFrame(ship)) {
            return;
        }

        // Gate activation strictly on safe flux/hard-flux ceiling and no survival/backoff override
        if (dangerFlags || flags.hasFlag(AIFlags.BACK_OFF)) {
            return;
        }
        if (fluxLevel <= ORA_solid.MIN_ACTIVATION_FLUX || fluxLevel >= 0.80f || hardFluxLevel >= 0.72f) {
            return;
        }
        if (effectiveTarget == null || !isTargetInEnergyRange(effectiveTarget)) {
            return;
        }

        flags.setFlag(AIFlags.DO_NOT_VENT, 0.75f);
        ship.useSystem();
    }

    private ShipAPI pickValidTarget(ShipAPI target) {
        if (isValidTarget(target)) {
            return target;
        }
        ShipAPI shipTarget = ship.getShipTarget();
        if (isValidTarget(shipTarget)) {
            return shipTarget;
        }
        return null;
    }

    private boolean isValidTarget(ShipAPI t) {
        return t != null && t.isAlive() && !t.isHulk() && !t.isPhased() && t.getOwner() != ship.getOwner();
    }

    private boolean isTargetInEnergyRange(ShipAPI t) {
        if (!isValidTarget(t)) {
            return false;
        }
        float maxEnergyRange = getMaxEnergyWeaponRange();
        return maxEnergyRange > 0f && MathUtils.getDistance(ship, t) <= maxEnergyRange * 1.05f;
    }

    private boolean isActivelyFiringEnergy() {
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) {
            return false;
        }
        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (!isOffensiveEnergyWeapon(w)) {
                continue;
            }
            if (w.isFiring() || w.getCooldownRemaining() > 0f) {
                return true;
            }
        }
        return false;
    }

    private float getMaxEnergyWeaponRange() {
        float maxRange = 0f;
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) {
            return 0f;
        }
        for (int i = 0, size = weapons.size(); i < size; i++) {
            WeaponAPI w = weapons.get(i);
            if (!isOffensiveEnergyWeapon(w)) {
                continue;
            }
            float r = w.getRange();
            if (r > maxRange) {
                maxRange = r;
            }
        }
        return maxRange;
    }

    private static boolean isOffensiveEnergyWeapon(WeaponAPI w) {
        if (w == null || w.isDecorative() || w.isDisabled() || w.isPermanentlyDisabled()) {
            return false;
        }
        if (w.getType() != WeaponAPI.WeaponType.ENERGY) {
            return false;
        }
        boolean purePd = (w.hasAIHint(AIHints.PD) || w.hasAIHint(AIHints.PD_ONLY))
                && !w.hasAIHint(AIHints.PD_ALSO);
        return !purePd;
    }
}