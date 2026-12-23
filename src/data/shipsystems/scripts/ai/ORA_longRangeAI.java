package data.shipsystems.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAIScript;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.util.IntervalUtil;
import java.util.List;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_longRangeAI implements ShipSystemAIScript {

    private static final float MIN_RANGE = 4000f;
    private static final float MAX_RANGE = 8000f;

    private CombatEngineAPI engine;
    private ShipAPI ship;
    private ShipSystemAPI system;
    private final IntervalUtil timer = new IntervalUtil(0.5f, 1.5f);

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
        if (timer.intervalElapsed()) {
            if (!AIUtils.canUseSystemThisFrame(ship)) {
                return;
            }
            int shipOwner = ship.getOwner();
            Vector2f shipLoc = ship.getLocation();
            float shipRadius = ship.getCollisionRadius();
            List<ShipAPI> ships = engine.getShips();
            boolean hasWithin8000 = false;

            for (int i = 0, size = ships.size(); i < size; i++) {
                ShipAPI e = ships.get(i);
                if (e == null || e.getOwner() == shipOwner || e.isHulk() || e.isShuttlePod()) {
                    continue;
                }
                Vector2f eLoc = e.getLocation();
                float eRadius = e.getCollisionRadius();
                float dx = eLoc.x - shipLoc.x;
                float dy = eLoc.y - shipLoc.y;
                float max8000 = MAX_RANGE + shipRadius + eRadius;
                if (dx > max8000 || dx < -max8000 || dy > max8000 || dy < -max8000) {
                    continue;
                }
                float distSq = dx * dx + dy * dy;
                if (distSq > max8000 * max8000) {
                    continue;
                }
                if (!isVisibleToSide(engine, e, shipOwner)) {
                    continue;
                }
                float max4000 = MIN_RANGE + shipRadius + eRadius;
                if (distSq <= max4000 * max4000) {
                    return;
                }
                hasWithin8000 = true;
            }

            if (hasWithin8000) {
                ship.useSystem();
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
}