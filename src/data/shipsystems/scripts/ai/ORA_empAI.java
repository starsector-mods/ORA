package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.ai.ORA_combatAIUtil;
import data.shipsystems.scripts.ORA_emp;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * AI controller for Arc Emitter (ora_emp).
 *
 * Actively discharges chain EMP barrages at incoming missiles, fighters, and
 * hostile ships within effective range, reserving the final charge only against
 * distant low-flux shielded targets beyond 80% range.
 */
public class ORA_empAI implements ShipSystemAIScript {

    private static final float MAX_FLUX_FOR_NORMAL_USE = 0.82f;
    private static final float MAX_FLUX_FOR_MISSILE_DEFENSE = 0.92f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.16f, 0.24f);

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
        if (!ORA_combatAIUtil.isLiveShip(ship)) return;

        FluxTrackerAPI flux = ship.getFluxTracker();
        if (flux == null || flux.isOverloadedOrVenting() || flux.getMaxFlux() <= 0f) return;

        if (system.getState() != SystemState.IDLE || system.getCooldownRemaining() > 0f
                || system.isOutOfAmmo() || ship.isShipSystemDisabled() || ship.controlsLocked()) {
            return;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) return;

        float freeFlux = flux.getMaxFlux() - flux.getCurrFlux();
        float cost = Math.max(0f, system.getFluxPerUse());
        if (freeFlux <= cost * 1.10f) return;

        float range = ORA_emp.getEffectiveRange(ship);
        ShipAPI effTarget = ORA_combatAIUtil.resolveCombatTarget(engine, ship, target, false);
        CombatEntityAPI primary = ORA_emp.findPrimaryTarget(engine, ship, range, effTarget);
        if (primary == null) return;

        float fluxLevel = flux.getFluxLevel();
        boolean isMissile = primary instanceof MissileAPI;
        boolean lastCharge = system.getMaxAmmo() > 1 && system.getAmmo() <= 1;

        if (isMissile) {
            if (fluxLevel >= MAX_FLUX_FOR_MISSILE_DEFENSE) return;
            if (!ORA_emp.isWorthwhileAIMissileTarget(ship, (MissileAPI) primary, range)) return;
        } else {
            if (fluxLevel >= MAX_FLUX_FOR_NORMAL_USE || flags.hasFlag(AIFlags.SAFE_VENT)) return;
            if (lastCharge && primary instanceof ShipAPI) {
                ShipAPI s = (ShipAPI) primary;
                float edgeDist = Math.max(0f, MathUtils.getDistance(ship.getLocation(), s.getLocation())
                        - ship.getCollisionRadius() - s.getCollisionRadius());
                boolean highValue = s.isFighter()
                        || edgeDist <= range * 0.80f
                        || (s.getFluxTracker() != null && (s.getFluxTracker().isOverloadedOrVenting()
                                || s.getFluxTracker().getFluxLevel() >= 0.45f))
                        || s.getShield() == null || s.getShield().isOff()
                        || s.getHullLevel() <= 0.60f
                        || (ORA_emp.hasCookoffTarget(s)
                                && (s.getShield() == null || s.getShield().isOff()
                                        || !s.getShield().isWithinArc(ship.getLocation())));
                if (!highValue) return;
            }
        }

        if (!system.canBeActivated() || !AIUtils.canUseSystemThisFrame(ship)) return;
        ORA_emp.setAIPreferredTarget(ship, effTarget);
        ship.useSystem();
    }
}
