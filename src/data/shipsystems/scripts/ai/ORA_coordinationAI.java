package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Coordinated Engagement (ora_coordination on ora_discernment).
 * ORA_coordinationStats projects a 1500su fleet aura granting +30% CR (clamped to 100%)
 * and halting CR decay for nearby allies. Activates when allied combat ships are inside
 * the aura during active combat — especially when allies are suffering CR loss.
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
        if (!AIUtils.canUseSystemThisFrame(ship)) {
            return;
        }
        if (ship.getFluxTracker() != null && ship.getFluxTracker().isOverloadedOrVenting()) {
            return;
        }

        // Only spend charges when enemy combat ships are close enough for the aura to matter
        List<ShipAPI> nearbyEnemies = AIUtils.getNearbyEnemies(ship, COMBAT_PROXIMITY);
        boolean combatActive = false;
        if (nearbyEnemies != null) {
            for (int i = 0; i < nearbyEnemies.size(); i++) {
                ShipAPI e = nearbyEnemies.get(i);
                if (e != null && e.isAlive() && !e.isHulk() && !e.isFighter()) {
                    combatActive = true;
                    break;
                }
            }
        }
        if (!combatActive) {
            return;
        }

        List<ShipAPI> allies = AIUtils.getNearbyAllies(ship, AURA_RANGE);
        if (allies == null || allies.isEmpty()) {
            return;
        }

        float totalBenefitScore = 0f;
        for (int i = 0; i < allies.size(); i++) {
            ShipAPI ally = allies.get(i);
            if (ally == null || ally == ship || !ally.isAlive() || ally.isHulk()
                    || ally.isFighter() || ally.isDrone()) {
                continue;
            }
            if (!MathUtils.isWithinRange(ally, ship, AURA_RANGE)) {
                continue;
            }

            float sizeWeight = allyWeight(ally);
            float cr = ally.getCurrentCR();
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
        }

        if (totalBenefitScore >= 4.0f) {
            ship.useSystem();
        }
    }

    private static float allyWeight(ShipAPI s) {
        if (s.isCapital()) return 6.0f;
        if (s.isCruiser()) return 3.5f;
        if (s.isDestroyer()) return 2.0f;
        return 1.0f;
    }
}
