//By Tartiflette, simple and fast rocket AI that will try to attack a target in a frontal cone, and not reengage any if it misses.
//V2 done
package data.scripts.ai;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AutofireAIPlugin;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.util.IntervalUtil;
import java.awt.Color;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.VectorUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

public class ORA_callingAI implements MissileAIPlugin {
    
    private CombatEngineAPI engine;
    private final MissileAPI missile;
    private Vector2f lead = new Vector2f();
    private float deviation=0;
    private final IntervalUtil timer = new IntervalUtil(0.1f,0.5f);
    private final float DAMPING = 0.05f, RANDOMNESS;
    private final int side;
    
    //////////////////////
    //  DATA COLLECTING //
    //////////////////////
    
    public ORA_callingAI(MissileAPI missile, ShipAPI launchingShip) {
        this.missile = missile;
        lead = null;
        ShipAPI source = missile.getSource() != null ? missile.getSource() : launchingShip;
        float range = missile.getWeapon() != null
                ? missile.getWeapon().getRange()
                : missile.getMaxFlightTime() * missile.getMaxSpeed();

        // force a lead point since the autofire AI doesn't lead with missiles
        if (source != null && missile.getWeapon() != null) {
            WeaponGroupAPI group = source.getWeaponGroupFor(missile.getWeapon());
            if (group != null && group.getAutofirePlugin(missile.getWeapon()) != null) {
                AutofireAIPlugin auto = group.getAutofirePlugin(missile.getWeapon());
                if (group.isAutofiring() && auto.getTargetShip() != null) {
                    lead = AIUtils.getBestInterceptPoint(
                            missile.getLocation(),
                            missile.getMaxSpeed(),
                            auto.getTargetShip().getLocation(),
                            auto.getTargetShip().getVelocity()
                    );
                    if (lead != null) {
                        lead = MathUtils.getPoint(missile.getLocation(), range, VectorUtils.getAngle(missile.getLocation(), lead));
                    } else {
                        lead = MathUtils.getPoint(missile.getLocation(), range, missile.getFacing());
                    }
                } else {
                    lead = MathUtils.getPoint(missile.getLocation(), range, missile.getFacing());
                }
            }
        }

        if (lead == null) {
            lead = MathUtils.getPoint(missile.getLocation(), range, missile.getFacing());
        }

        this.engine = Global.getCombatEngine();
        timer.forceIntervalElapsed();
        RANDOMNESS = 45;
        // scale base damage by energy weapon damage mult (avoid double-penalizing Missile Specialization)
        if (source != null && source.getMutableStats() != null) {
            float energyMult = source.getMutableStats().getEnergyWeaponDamageMult().getModifiedValue();
            missile.setDamageAmount(missile.getBaseDamageAmount() * energyMult);
        }
        side = missile.getOwner();
        missile.setCollisionClass(CollisionClass.MISSILE_NO_FF);
    }
    
    //////////////////////
    //   MAIN AI LOOP   //
    //////////////////////
    
    @Override
    public void advance(float amount) {                
        
        //skip the AI if the game is paused, the missile is engineless or fading
        if (engine == null) {
            engine = Global.getCombatEngine();
        }
        if (engine == null || engine.isPaused()) { return; }
        
        if(missile.isFading() || missile.isFizzling() || missile.getOwner()!=side){
            engine.addSmoothParticle(missile.getLocation(), missile.getVelocity(), 100, 0.5f, 0.25f, Color.blue);
            engine.addHitParticle(missile.getLocation(), missile.getVelocity(), 100, 1f, 0.1f, Color.white);
            engine.removeEntity(missile);
            return;
        }
        
        //forced acceleration by default
        missile.giveCommand(ShipCommand.ACCELERATE);
       
        timer.advance(amount);
        if(timer.intervalElapsed()){
            deviation = (-(RANDOMNESS/2)+(float)Math.random()*RANDOMNESS)*(4-missile.getFlightTime())/3;
//            float d=missile.getBaseDamageAmount()*0.95f;
//            missile.setDamageAmount(d);
            
            //debug
//            engine.addFloatingText(missile.getLocation(), ""+d, 20, Color.yellow, missile, 1, 1);
//            engine.addFloatingText(missile.getLocation(), ""+missile.getDamageAmount(), 20, Color.yellow, missile, 1, 1);
        }
        
        //best angle for interception        
        float aimAngle = deviation + 
                MathUtils.getShortestRotation(
                    missile.getFacing(),
                    VectorUtils.getAngle(
                            missile.getLocation(),
                            lead
                    )
        );
        
        if (aimAngle < 0) {
            missile.giveCommand(ShipCommand.TURN_RIGHT);
        } else {
            missile.giveCommand(ShipCommand.TURN_LEFT);
        }  
        
        // Damp angular velocity if the missile aim is getting close to the targeted angle
        if (Math.abs(aimAngle) < Math.abs(missile.getAngularVelocity()) * DAMPING) {
            missile.setAngularVelocity(aimAngle / DAMPING);
        }
    }
}
