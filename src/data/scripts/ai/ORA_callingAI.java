//By Tartiflette, simple and fast rocket AI that will try to attack a target, and not reengage any if it misses.
package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.GuidedMissileAI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.util.IntervalUtil;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_callingAI implements MissileAIPlugin, GuidedMissileAI {

    private static final float DAMPING = 0.05f;
    private static final float RANDOMNESS = 20f;
    private static final Vector2f ZERO = new Vector2f(0f, 0f);

    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private CombatEntityAPI target;
    private Vector2f lead;
    private float deviation = 0f;
    private final IntervalUtil timer = new IntervalUtil(0.12f, 0.18f);
    private final int side;

    public ORA_callingAI(MissileAPI missile, ShipAPI launchingShip) {
        this.missile = missile;
        this.engine = Global.getCombatEngine();
        this.side = missile.getOwner();
        missile.setCollisionClass(CollisionClass.MISSILE_NO_FF);

        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        // Preserve energy projectile speed bonuses (e.g., ora_solid, ora_stabilizers) on missile-class orbs
        if (source != null && source.getMutableStats() != null && missile.getEngineStats() != null) {
            MutableShipStatsAPI st = source.getMutableStats();
            float spdMult = (st.getEnergyProjectileSpeedMult() != null ? st.getEnergyProjectileSpeedMult().getModifiedValue() : 1f)
                    * (st.getProjectileSpeedMult() != null ? st.getProjectileSpeedMult().getModifiedValue() : 1f);
            if (Math.abs(spdMult - 1f) > 0.01f) {
                missile.getEngineStats().getMaxSpeed().modifyMult("ORA_energy_proj_spd", spdMult);
                missile.getEngineStats().getAcceleration().modifyMult("ORA_energy_proj_spd", spdMult);
                missile.updateMaxSpeed();
                if (missile.getVelocity() != null) {
                    missile.getVelocity().scale(spdMult);
                }
            }
        }
        FogOfWarAPI fog = (engine != null && (source == null || !source.isDrone())) ? engine.getFogOfWar(side) : null;
        float range = missile.getWeapon() != null
                ? missile.getWeapon().getRange()
                : missile.getMaxFlightTime() * missile.getMaxSpeed();

        // Acquire target across full 360-degree omni arc, matching ORA_missileDiscipline omniArcAllowed=true
        ShipAPI leadTarget = ORA_missileAIHelper.getAutofireTargetShip(source, missile.getWeapon());
        if (!isValidWarshipTarget(leadTarget, fog)) leadTarget = null;
        if (leadTarget == null && source != null) {
            ShipAPI st = source.getShipTarget();
            if (isValidWarshipTarget(st, fog) && MathUtils.getDistance(missile, st) <= range + 250f) {
                leadTarget = st;
            }
        }
        if (leadTarget == null && engine != null) {
            List<ShipAPI> ships = engine.getShips();
            float bestDist = range + 250f;
            for (int i = 0, n = (ships != null) ? ships.size() : 0; i < n; i++) {
                ShipAPI s = ships.get(i);
                if (!isValidWarshipTarget(s, fog)) continue;
                float d = MathUtils.getDistance(missile, s);
                if (d <= bestDist) {
                    bestDist = d;
                    leadTarget = s;
                }
            }
        }

        this.target = leadTarget;
        if (target != null && target.getLocation() != null) {
            lead = AIUtils.getBestInterceptPoint(
                    missile.getLocation(),
                    missile.getMaxSpeed(),
                    target.getLocation(),
                    target.getVelocity() != null ? target.getVelocity() : ZERO
            );
            if (lead == null) lead = new Vector2f(target.getLocation());
        } else {
            lead = MathUtils.getPoint(missile.getLocation(), Math.max(1000f, range), missile.getFacing());
        }
        timer.forceIntervalElapsed();
    }

    @Override
    public void advance(float amount) {
        if (engine == null) engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) return;
        if (ORA_missileAIHelper.handleBlueFadeOrFizzle(engine, missile, missile.getOwner() != side)) return;

        missile.giveCommand(ShipCommand.ACCELERATE);

        timer.advance(amount);
        if (timer.intervalElapsed()) {
            float maxFT = Math.max(1f, missile.getMaxFlightTime());
            float factor = Math.max(0f, Math.min(1f, (maxFT - missile.getFlightTime()) / maxFT));
            deviation = (-(RANDOMNESS * 0.5f) + (float) Math.random() * RANDOMNESS) * factor;

            // Continuously re-lead live target so orbs converge and never U-turn on stale coordinates
            if (target != null) {
                if (ORA_missileAIHelper.isLiveTrackedTarget(engine, target)) {
                    Vector2f updated = AIUtils.getBestInterceptPoint(
                            missile.getLocation(),
                            missile.getMaxSpeed(),
                            target.getLocation(),
                            target.getVelocity() != null ? target.getVelocity() : ZERO
                    );
                    lead = (updated != null) ? updated : target.getLocation();
                } else {
                    target = null;
                    lead = MathUtils.getPoint(missile.getLocation(), 1000f, missile.getFacing());
                }
            } else if (lead == null || MathUtils.getDistance(missile.getLocation(), lead) < 150f) {
                lead = MathUtils.getPoint(missile.getLocation(), 1000f, missile.getFacing());
            }
        }

        float aimAngle = deviation + MathUtils.getShortestRotation(
                missile.getFacing(),
                ORA_combatAIUtil.angleBetween(missile.getLocation(), lead)
        );
        ORA_missileAIHelper.steerWithDamping(missile, aimAngle, DAMPING);
    }

    private boolean isValidWarshipTarget(ShipAPI s, FogOfWarAPI fog) {
        if (s == null || !s.isAlive() || s.isHulk() || s.isFighter() || s.isDrone()
                || s.isShuttlePod() || s.isPhased() || s.getOwner() == side || s.getOwner() == 100
                || s.getLocation() == null) {
            return false;
        }
        if (engine != null && !engine.isEntityInPlay(s)) return false;
        return fog == null || fog.isVisible(s);
    }

    @Override
    public CombatEntityAPI getTarget() {
        return target;
    }

    @Override
    public void setTarget(CombatEntityAPI target) {
        this.target = target;
        if (target != null && target.getLocation() != null) {
            this.lead = target.getLocation();
        }
    }
}
