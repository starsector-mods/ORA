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
import com.fs.starfarer.api.util.IntervalUtil;
import data.shipsystems.scripts.ORA_solid;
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
        if (flux == null || flux.isOverloadedOrVenting()) {
            return;
        }

        float fluxLevel = flux.getFluxLevel();
        SystemState state = system.getState();

        // While charging up or active, keep all ora_solid hulls (including non-ora_shield ships)
        // from venting or prematurely backing off during the damage window
        if (state == SystemState.IN || state == SystemState.ACTIVE) {
            flags.setFlag(AIFlags.DO_NOT_VENT, 0.35f);
            if (fluxLevel < 0.85f) {
                flags.setFlag(AIFlags.DO_NOT_BACK_OFF, 0.35f);
            }
            return;
        }

        if (state != SystemState.IDLE || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()) {
            return;
        }

        // Prevent BasicShipAI from venting while engaged in the >50% window before ora_solid fires
        if (!flags.hasFlag(AIFlags.RUN_QUICKLY) && fluxLevel >= 0.45f && fluxLevel < 0.88f) {
            ShipAPI threatCheck = (target != null && target.isAlive() && !target.isHulk())
                    ? target : ship.getShipTarget();
            if (threatCheck != null && threatCheck.isAlive() && !threatCheck.isHulk()
                    && isTargetInEnergyRange(threatCheck)) {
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

        // Activation requires >50% flux; avoid locking out venting near forced overload
        if (fluxLevel <= ORA_solid.MIN_ACTIVATION_FLUX || fluxLevel >= 0.90f) {
            return;
        }

        ShipAPI effectiveTarget = (target != null && target.isAlive() && !target.isHulk())
                ? target : ship.getShipTarget();
        if (effectiveTarget == null || !effectiveTarget.isAlive() || effectiveTarget.isHulk()
                || !isTargetInEnergyRange(effectiveTarget)) {
            return;
        }

        // Fire even if BasicShipAI raised SAFE_VENT — spending the >50% window first beats venting early
        boolean backingOff = flags.hasFlag(AIFlags.BACK_OFF) || flags.hasFlag(AIFlags.BACKING_OFF);
        if ((!backingOff && fluxLevel > ORA_solid.MIN_ACTIVATION_FLUX) || fluxLevel >= 0.65f) {
            flags.setFlag(AIFlags.DO_NOT_VENT, 0.75f);
            ship.useSystem();
        }
    }

    private boolean isTargetInEnergyRange(ShipAPI t) {
        float maxEnergyRange = getMaxEnergyWeaponRange();
        return maxEnergyRange > 0f && MathUtils.getDistance(ship, t) <= maxEnergyRange * 1.15f;
    }

    private float getMaxEnergyWeaponRange() {
        float maxRange = 0f;
        for (WeaponAPI w : ship.getAllWeapons()) {
            if (w == null || w.isDecorative() || w.isDisabled() || w.isPermanentlyDisabled()) {
                continue;
            }
            if (w.getType() == WeaponAPI.WeaponType.ENERGY) {
                float r = w.getRange();
                if (r > maxRange) {
                    maxRange = r;
                }
            }
        }
        return maxRange;
    }
}