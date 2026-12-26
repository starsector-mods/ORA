package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import data.scripts.weapons.ORA_ascensionSystem;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Custom AI for ORA Newton Slinger (ora_newton on ora_ascension).
 * Matches ORA_ascensionSystem's effective leech radius (including SystemRangeBonus),
 * phased/fighter/drone exclusions, station-module deduplication, and hull-size
 * weighting (30/15/7/3) so Ascension activates when meaningful non-fighter enemy
 * mass is inside leech range.
 */
public class ORA_newtonAI implements ShipSystemAIScript {

    private static final float CLOSE_DUEL_RANGE = 700f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private ShipwideAIFlags flags;
    private final IntervalUtil timer = new IntervalUtil(0.20f, 0.35f);
    private final Set<ShipAPI> countedRoots = new HashSet<>();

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
        // Do not trigger while dead, hulked, retreating (system cleans up on retreat), or already active
        if (!ship.isAlive() || ship.isHulk() || ship.isRetreating() || system.isActive()) {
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

        float fluxLevel = ship.getFluxTracker() != null ? ship.getFluxTracker().getFluxLevel() : 0f;
        boolean escaping = flags.hasFlag(AIFlags.BACKING_OFF)
                || flags.hasFlag(AIFlags.RUN_QUICKLY);

        if (!escaping && fluxLevel >= 0.80f) {
            return;
        }
        if (escaping && fluxLevel >= 0.92f) {
            return;
        }

        List<ShipAPI> ships = engine.getShips();
        int shipOwner = ship.getOwner();
        Vector2f shipLoc = ship.getLocation();
        float shipRadius = ship.getCollisionRadius();
        float leechRange = ORA_ascensionSystem.getEffectiveRange(ship) * 0.95f;

        countedRoots.clear();
        float leechWeight = 0f;
        boolean hasCloseNonFighter = false;
        boolean hasAnyNonFighter = false;

        for (int i = 0, size = ships.size(); i < size; i++) {
            ShipAPI e = ships.get(i);
            if (e == null || e.getOwner() == shipOwner || !e.isAlive() || e.isHulk()
                    || e.isShuttlePod() || e.isFighter() || e.isDrone() || e.isPhased()) {
                continue;
            }
            float eRadius = e.getCollisionRadius();
            float maxDist = leechRange + shipRadius + eRadius;
            Vector2f eLoc = e.getLocation();
            float dx = eLoc.x - shipLoc.x;
            if (dx > maxDist || dx < -maxDist) continue;
            float dy = eLoc.y - shipLoc.y;
            if (dy > maxDist || dy < -maxDist) continue;
            float distSq = dx * dx + dy * dy;
            if (distSq > maxDist * maxDist || !isVisibleToSide(engine, e, shipOwner)) {
                continue;
            }

            if (!hasCloseNonFighter) {
                float closeMax = CLOSE_DUEL_RANGE + shipRadius + eRadius;
                if (distSq <= closeMax * closeMax) {
                    hasCloseNonFighter = true;
                }
            }

            // Deduplicate multi-module stations to match ORA_ascensionSystem
            ShipAPI root = e;
            while (root.getParentStation() != null) {
                root = root.getParentStation();
            }
            if (!countedRoots.add(root)) {
                continue;
            }

            if (root.isCapital()) {
                leechWeight += 30f;
                hasAnyNonFighter = true;
            } else if (root.isCruiser()) {
                leechWeight += 15f;
                hasAnyNonFighter = true;
            } else if (root.isDestroyer()) {
                leechWeight += 7f;
                hasAnyNonFighter = true;
            } else if (root.isFrigate()) {
                leechWeight += 3f;
                hasAnyNonFighter = true;
            }
        }

        // Never pop Newton Slinger solely for fighters/drones
        if (!hasAnyNonFighter) {
            return;
        }

        // Strong timeflow leech (cruiser+, or destroyer+escorts) in range
        if (leechWeight >= 10f) {
            ship.useSystem();
            return;
        }

        // Active close duel against frigate/destroyer or escaping under pressure
        if (hasCloseNonFighter && (escaping || (target != null && target.isAlive() && !target.isHulk()
                && !target.isFighter() && !target.isDrone()))) {
            ship.useSystem();
        }
    }

    private static boolean isVisibleToSide(CombatEngineAPI engine, ShipAPI ship, int owner) {
        if (owner + ship.getOwner() != 1) {
            return true;
        }
        FogOfWarAPI fog = engine.getFogOfWar(owner);
        return fog == null || fog.isVisible(ship.getLocation());
    }
}
