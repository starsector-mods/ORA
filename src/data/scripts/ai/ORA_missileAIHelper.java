package data.scripts.ai;

import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import java.awt.Color;
import org.magiclib.util.MagicRender;

/**
 * Shared boilerplate for custom ORA guided missile/orb AI plugins:
 * autofire-target capture on spawn, live target checks, blue/white fade-fizzle cleanup,
 * and damped proportional-derivative turn steering.
 */
final class ORA_missileAIHelper {

    private ORA_missileAIHelper() {}

    static boolean handleBlueFadeOrFizzle(CombatEngineAPI engine, MissileAPI missile, boolean extraAbort) {
        if (!missile.isFading() && !missile.isFizzling() && !extraAbort) return false;
        if (MagicRender.screenCheck(0.1f, missile.getLocation())) {
            engine.addSmoothParticle(missile.getLocation(), missile.getVelocity(), 100, 0.5f, 0.25f, Color.blue);
            engine.addHitParticle(missile.getLocation(), missile.getVelocity(), 100, 1f, 0.1f, Color.white);
        }
        engine.removeEntity(missile);
        return true;
    }

    static ShipAPI getAutofireTargetShip(ShipAPI source, WeaponAPI weapon) {
        if (source == null || weapon == null) return null;
        WeaponGroupAPI group = source.getWeaponGroupFor(weapon);
        if (group == null || !group.isAutofiring()) return null;
        AutofireAIPlugin auto = group.getAutofirePlugin(weapon);
        return (auto != null) ? auto.getTargetShip() : null;
    }

    static boolean isLiveTrackedTarget(CombatEngineAPI engine, CombatEntityAPI candidate) {
        if (candidate == null || candidate.getLocation() == null) return false;
        if (engine != null && !engine.isEntityInPlay(candidate)) return false;
        if (candidate instanceof ShipAPI) {
            ShipAPI s = (ShipAPI) candidate;
            return s.isAlive() && !s.isHulk();
        }
        if (candidate instanceof MissileAPI) {
            MissileAPI m = (MissileAPI) candidate;
            return !m.isFizzling() && !m.isFading();
        }
        return false;
    }

    static void steerWithDamping(MissileAPI missile, float aimAngle, float damping) {
        if (aimAngle < 0f) {
            missile.giveCommand(ShipCommand.TURN_RIGHT);
        } else {
            missile.giveCommand(ShipCommand.TURN_LEFT);
        }
        if (Math.abs(aimAngle) < Math.abs(missile.getAngularVelocity()) * damping) {
            missile.setAngularVelocity(aimAngle / damping);
        }
    }
}
