package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Newton Slinger (ora_newton on ora_ascension).
 * Matches ORA_ascensionSystem's 1000su leech radius and hull-size weighting
 * (30/15/7/3/1) so Ascension activates when meaningful non-fighter enemy mass
 * is inside leech range rather than wasting charges on lone passing fighters.
 */
public class ORA_newtonAI implements ShipSystemAIScript {

    private static final float LEECH_RANGE = 950f;
    private static final float CLOSE_DUEL_RANGE = 700f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.20f, 0.35f);

    @Override
    public void init(ShipAPI ship, ShipSystemAPI system, ShipwideAIFlags flags, CombatEngineAPI engine) {
        this.ship = ship;
        this.system = system;
        this.flags = flags;
        this.engine = engine;
    }

    @Override
    public void advance(float amount, Vector2f missileDangerDir, Vector2f collisionDangerDir, ShipAPI target) {
        if (engine == null || engine.isPaused() || ship == null || system == null || flags == null) {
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

        float fluxLevel = ship.getFluxTracker() != null ? ship.getFluxTracker().getFluxLevel() : 0f;
        boolean escaping = ship.isRetreating()
                || flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY);

        if (!escaping && fluxLevel >= 0.80f) {
            return;
        }
        if (escaping && fluxLevel >= 0.92f) {
            return;
        }

        List<ShipAPI> nearby = AIUtils.getNearbyEnemies(ship, LEECH_RANGE);
        if (nearby == null || nearby.isEmpty()) {
            return;
        }

        float leechWeight = 0f;
        boolean hasCloseNonFighter = false;
        boolean hasAnyNonFighter = false;

        for (int i = 0; i < nearby.size(); i++) {
            ShipAPI e = nearby.get(i);
            if (e == null || !e.isAlive() || e.isHulk()) {
                continue;
            }
            if (e.isCapital()) {
                leechWeight += 30f;
                hasAnyNonFighter = true;
            } else if (e.isCruiser()) {
                leechWeight += 15f;
                hasAnyNonFighter = true;
            } else if (e.isDestroyer()) {
                leechWeight += 7f;
                hasAnyNonFighter = true;
            } else if (e.isFrigate()) {
                leechWeight += 3f;
                hasAnyNonFighter = true;
            } else {
                leechWeight += 1f;
            }

            if (!e.isFighter() && MathUtils.getDistance(ship, e) <= CLOSE_DUEL_RANGE) {
                hasCloseNonFighter = true;
            }
        }

        // Never pop Newton Slinger solely for a handful of passing fighters
        if (!hasAnyNonFighter) {
            return;
        }

        // Strong timeflow leech (cruiser+, or destroyer+escorts) in range
        if (leechWeight >= 10f) {
            ship.useSystem();
            return;
        }

        // Active close duel against frigate/destroyer or escaping under pressure
        if (hasCloseNonFighter && (escaping || (target != null && target.isAlive() && !target.isFighter()))) {
            ship.useSystem();
        }
    }
}
