package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.shipsystems.scripts.ORA_coordinationStats;
import java.util.List;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Coordinated Engagement (ora_coordination on ora_discernment,
 * ora_felicity, and ora_communion).
 * ORA_coordinationStats projects a 1500su fleet aura granting +30% CR (clamped to 100%)
 * and halting CR decay for nearby allies. Activates when unbuffed allied combat ships are
 * inside the aura during active combat — especially when allies are suffering CR loss.
 */
public class ORA_coordinationAI implements ShipSystemAIScript {

    private static final float AURA_RANGE = 1450f;
    private static final float COMBAT_PROXIMITY = 2600f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private final IntervalUtil timer = new IntervalUtil(0.40f, 0.70f);

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (engine == null || engine.isPaused() || ship == null || system == null) {
            return;
        }
        if (!ship.isAlive() || ship.isHulk() || system.isActive()) {
            return;
        }

        timer.advance(amount);
        if (!timer.intervalElapsed()) {
            return;
        }
        if (system.getState() != SystemState.IDLE
                || system.isOutOfAmmo() || system.getAmmo() <= 0 || !system.canBeActivated()
                || ship.isShipSystemDisabled() || ship.controlsLocked()
                || (ship.getTravelDrive() != null && ship.getTravelDrive().isActive())
                || !AIUtils.canUseSystemThisFrame(ship)) {
            return;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return;
        }

        // Single zero-allocation pass checking both enemy combat proximity and allied aura benefit score
        List<ShipAPI> ships = engine.getShips();
        int shipOwner = ship.getOwner();
        Vector2f shipLoc = ship.getLocation();
        float shipRadius = ship.getCollisionRadius();
        boolean combatActive = false;
        float totalBenefitScore = 0f;

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI s = ships.get(i);
            if (s == null || !s.isAlive() || s.isHulk() || s.isShuttlePod() || s.isFighter()) {
                continue;
            }
            if (s.getOwner() != shipOwner) {
                if (combatActive) {
                    continue;
                }
                float maxDist = COMBAT_PROXIMITY + shipRadius + s.getCollisionRadius();
                Vector2f sLoc = s.getLocation();
                float dx = sLoc.x - shipLoc.x;
                if (dx > maxDist || dx < -maxDist) continue;
                float dy = sLoc.y - shipLoc.y;
                if (dy > maxDist || dy < -maxDist) continue;
                if (dx * dx + dy * dy <= maxDist * maxDist && isVisibleToSide(engine, s, shipOwner)) {
                    combatActive = true;
                    if (totalBenefitScore >= 4.0f) {
                        ship.useSystem();
                        return;
                    }
                }
            } else if (s != ship && !s.isDrone()) {
                // Skip allies already covered by another carrier's aura so carriers stagger activations
                if (ORA_coordinationStats.hasActiveAura(engine, s)) {
                    continue;
                }
                float maxDist = AURA_RANGE + shipRadius + s.getCollisionRadius();
                Vector2f sLoc = s.getLocation();
                float dx = sLoc.x - shipLoc.x;
                if (dx > maxDist || dx < -maxDist) continue;
                float dy = sLoc.y - shipLoc.y;
                if (dy > maxDist || dy < -maxDist) continue;
                if (dx * dx + dy * dy <= maxDist * maxDist) {
                    float sizeWeight = allyWeight(s);
                    float cr = s.getCurrentCR();
                    // Highest value when allies are losing CR (<0.75) or below peak bonus (<0.95)
                    float crMult;
                    if (cr < 0.70f) {
                        crMult = 2.0f;
                    } else if (cr < 0.90f) {
                        crMult = 1.35f;
                    } else if (cr < 0.99f) {
                        crMult = 0.85f;
                    } else {
                        crMult = 0.35f; // Already at 100% CR; still halts decay during prolonged fights
                    }
                    totalBenefitScore += sizeWeight * crMult;
                    if (combatActive && totalBenefitScore >= 4.0f) {
                        ship.useSystem();
                        return;
                    }
                }
            }
        }
    }

    private static boolean isVisibleToSide(CombatEngineAPI engine, ShipAPI ship, int owner) {
        if (owner + ship.getOwner() != 1) {
            return true;
        }
        FogOfWarAPI fog = engine.getFogOfWar(owner);
        return fog == null || fog.isVisible(ship.getLocation());
    }

    private static float allyWeight(ShipAPI s) {
        if (s.isCapital()) return 6.0f;
        if (s.isCruiser()) return 3.5f;
        if (s.isDestroyer()) return 2.0f;
        return 1.0f;
    }
}
