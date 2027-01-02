package data.shipsystems.scripts;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponSize;
import com.fs.starfarer.api.combat.WeaponAPI.WeaponType;
import com.fs.starfarer.api.impl.combat.BaseShipSystemScript;
import data.scripts.ai.ORA_combatAIUtil;
import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.CombatUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Arc Emitter (ora_emp) — Multi-pulse Chain EMP system for the Sanctuary.
 *
 * Fires 3 high-voltage kinetic/EMP pulses over its 1.1s active duration out to 800 su
 * (scaled by Systems Expertise). Prioritizes point-blank heavy torpedoes or dense missile
 * swarms first, then locked/preferred hostile ships, chaining each primary arc to up to
 * 2 nearby hostile ships, fighters, or missiles within 300 su.
 */
public class ORA_emp extends BaseShipSystemScript {

    public static final String STATE_KEY = "ORA_emp_arc_state";

    public static final float BASE_RANGE = 800f;
    public static final float CHAIN_RANGE = 300f;
    public static final int MAX_PULSES = 3;
    public static final int MAX_CHAINS = 2;
    public static final float PULSE_INTERVAL = 0.42f;

    public static final float PRIMARY_DAMAGE = 200f;
    public static final float PRIMARY_EMP = 650f;
    public static final float CHAIN_DAMAGE = 100f;
    public static final float CHAIN_EMP = 325f;

    public static final float COOKOFF_DMG_SMALL = 75f;
    public static final float COOKOFF_DMG_MEDIUM = 125f;
    public static final float COOKOFF_DMG_LARGE = 200f;

    public static final float EMERGENCY_MISSILE_RANGE = 350f;
    public static final float AI_MISSILE_DEFENSE_RANGE = 450f;
    public static final float HEAVY_MISSILE_DAMAGE = 400f;
    public static final int SWARM_MISSILE_COUNT = 3;

    private static final float PRIMARY_THICKNESS = 28f;
    private static final float CHAIN_THICKNESS = 18f;
    private static final String IMPACT_SOUND = "system_emp_emitter_impact";
    private static final String COOKOFF_SOUND = "explosion_missile";

    private static final Color FRINGE_COLOR = new Color(215, 130, 255, 220);
    private static final Color CORE_COLOR = new Color(255, 240, 255, 255);
    private static final Color COOKOFF_FLASH_COLOR = new Color(255, 210, 120, 245);
    private static final Color COOKOFF_BURST_COLOR = new Color(255, 115, 35, 185);
    private static final Color COOKOFF_TEXT_COLOR = new Color(255, 175, 70, 255);

    private static final class ArcState {
        int pulsesFired = 0;
        float nextPulseTime = -1f;
        boolean burstActive = false;
        ShipAPI aiPreferredTarget = null;
    }

    private static ArcState getOrCreateState(ShipAPI ship) {
        Object existing = ship.getCustomData().get(STATE_KEY);
        if (existing instanceof ArcState) {
            return (ArcState) existing;
        }
        ArcState created = new ArcState();
        ship.setCustomData(STATE_KEY, created);
        return created;
    }

    public static void setAIPreferredTarget(ShipAPI ship, ShipAPI preferredTarget) {
        if (ship == null) {
            return;
        }
        getOrCreateState(ship).aiPreferredTarget = preferredTarget;
    }

    public static float getEffectiveRange(ShipAPI ship) {
        if (ship == null || ship.getMutableStats() == null
                || ship.getMutableStats().getSystemRangeBonus() == null) {
            return BASE_RANGE;
        }
        return ship.getMutableStats().getSystemRangeBonus().computeEffective(BASE_RANGE);
    }

    private static boolean isValidHostileShip(CombatEngineAPI engine, ShipAPI self, ShipAPI candidate) {
        return candidate != null && candidate != self
                && candidate.isAlive() && !candidate.isHulk() && !candidate.isPhased()
                && candidate.getOwner() != self.getOwner() && candidate.getOwner() != 100
                && candidate.getLocation() != null
                && (engine == null || ORA_combatAIUtil.isVisibleToSide(engine, candidate, self.getOwner()));
    }

    private static boolean isValidHostileMissile(CombatEngineAPI engine, ShipAPI self, MissileAPI m) {
        if (m == null || m.isFading() || m.isFizzling() || m.isFlare()
                || m.getOwner() == self.getOwner() || m.getOwner() == 100
                || m.getLocation() == null) {
            return false;
        }
        if (engine != null && (self.getOwner() + m.getOwner() == 1)) {
            FogOfWarAPI fog = engine.getFogOfWar(self.getOwner());
            if (fog != null && !fog.isVisible(m)) {
                return false;
            }
        }
        return true;
    }

    private static float edgeDistance(ShipAPI self, CombatEntityAPI target) {
        float centerDist = MathUtils.getDistance(self.getLocation(), target.getLocation());
        return Math.max(0f, centerDist - self.getCollisionRadius() - target.getCollisionRadius());
    }

    public static boolean isWorthwhileAIMissileTarget(ShipAPI ship, MissileAPI primary, float range) {
        CombatEngineAPI engine = Global.getCombatEngine();
        if (ship == null || ship.getLocation() == null || !isValidHostileMissile(engine, ship, primary)) {
            return false;
        }
        float defenseCap = Math.min(range, AI_MISSILE_DEFENSE_RANGE);
        float primaryDist = edgeDistance(ship, primary);
        if (primaryDist > defenseCap) {
            return false;
        }
        if (primary.getDamageAmount() >= HEAVY_MISSILE_DAMAGE) {
            return true;
        }
        List<MissileAPI> nearby = CombatUtils.getMissilesWithinRange(
                ship.getLocation(), defenseCap + ship.getCollisionRadius() + 40f);
        if (nearby == null) {
            return false;
        }
        int count = 0;
        for (int i = 0, n = nearby.size(); i < n; i++) {
            MissileAPI m = nearby.get(i);
            if (isValidHostileMissile(engine, ship, m) && edgeDistance(ship, m) <= defenseCap) {
                count++;
                if (count >= SWARM_MISSILE_COUNT) {
                    return true;
                }
            }
        }
        return false;
    }

    public static CombatEntityAPI findPrimaryTarget(CombatEngineAPI engine, ShipAPI ship, float range) {
        return findPrimaryTarget(engine, ship, range, null);
    }

    public static CombatEntityAPI findPrimaryTarget(CombatEngineAPI engine, ShipAPI ship, float range, ShipAPI preferredTarget) {
        if (engine == null || ship == null || ship.getLocation() == null) {
            return null;
        }

        List<MissileAPI> missiles = CombatUtils.getMissilesWithinRange(ship.getLocation(), range + ship.getCollisionRadius());

        // 1. Point-blank emergency torpedo (>= 400 dmg) or dense missile swarm (>= 3 warheads) within 350 su
        if (missiles != null) {
            float emergencyCap = Math.min(range, EMERGENCY_MISSILE_RANGE);
            MissileAPI bestHeavy = null;
            float bestHeavyScore = -1f;
            MissileAPI bestSwarm = null;
            float bestSwarmScore = -1f;
            int closeCount = 0;
            for (int i = 0, n = missiles.size(); i < n; i++) {
                MissileAPI m = missiles.get(i);
                if (!isValidHostileMissile(engine, ship, m)) continue;
                float dist = edgeDistance(ship, m);
                if (dist > emergencyCap) continue;
                closeCount++;
                float dmg = Math.max(50f, m.getDamageAmount());
                float score = dmg / Math.max(60f, dist);
                if (m.getDamageAmount() >= HEAVY_MISSILE_DAMAGE && score > bestHeavyScore) {
                    bestHeavyScore = score;
                    bestHeavy = m;
                }
                if (score > bestSwarmScore) {
                    bestSwarmScore = score;
                    bestSwarm = m;
                }
            }
            if (bestHeavy != null) {
                return bestHeavy;
            }
            if (closeCount >= SWARM_MISSILE_COUNT && bestSwarm != null) {
                return bestSwarm;
            }
        }

        // 2. Explicit combat target or locked ship target (player R-target / AI shipTarget) if in range
        if (isValidHostileShip(engine, ship, preferredTarget) && edgeDistance(ship, preferredTarget) <= range) {
            return preferredTarget;
        }
        ShipAPI locked = ship.getShipTarget();
        if (isValidHostileShip(engine, ship, locked) && edgeDistance(ship, locked) <= range) {
            return locked;
        }

        // 3. Nearest hostile ship / fighter in range (prefer non-fighters slightly, then fighters)
        ShipAPI bestShip = null;
        float bestShipDist = Float.MAX_VALUE;
        ShipAPI bestFighter = null;
        float bestFighterDist = Float.MAX_VALUE;
        List<ShipAPI> nearbyShips = CombatUtils.getShipsWithinRange(ship.getLocation(), range + ship.getCollisionRadius() + 250f);
        if (nearbyShips != null) {
            for (int i = 0, n = nearbyShips.size(); i < n; i++) {
                ShipAPI s = nearbyShips.get(i);
                if (!isValidHostileShip(engine, ship, s)) continue;
                float dist = edgeDistance(ship, s);
                if (dist > range) continue;
                if (s.isFighter()) {
                    if (dist < bestFighterDist) {
                        bestFighterDist = dist;
                        bestFighter = s;
                    }
                } else {
                    if (dist < bestShipDist) {
                        bestShipDist = dist;
                        bestShip = s;
                    }
                }
            }
        }
        if (bestShip != null) {
            return bestShip;
        }
        if (bestFighter != null) {
            return bestFighter;
        }

        // 4. Any hostile missile out to full range
        MissileAPI closestFar = null;
        float closestFarDist = Float.MAX_VALUE;
        if (missiles != null) {
            for (int i = 0, n = missiles.size(); i < n; i++) {
                MissileAPI m = missiles.get(i);
                if (!isValidHostileMissile(engine, ship, m)) continue;
                float dist = edgeDistance(ship, m);
                if (dist <= range && dist < closestFarDist) {
                    closestFarDist = dist;
                    closestFar = m;
                }
            }
        }
        return closestFar;
    }

    private static List<CombatEntityAPI> findChainTargets(CombatEngineAPI engine, ShipAPI ship,
            CombatEntityAPI primary, Vector2f origin) {
        List<CombatEntityAPI> result = new ArrayList<>(MAX_CHAINS);
        if (origin == null) {
            return result;
        }

        List<CombatEntityAPI> candidates = new ArrayList<>();
        List<ShipAPI> ships = CombatUtils.getShipsWithinRange(origin, CHAIN_RANGE + 200f);
        if (ships != null) {
            for (int i = 0, n = ships.size(); i < n; i++) {
                ShipAPI s = ships.get(i);
                if (s == primary || !isValidHostileShip(engine, ship, s)) continue;
                float dist = Math.max(0f, MathUtils.getDistance(origin, s.getLocation()) - s.getCollisionRadius());
                if (dist <= CHAIN_RANGE) {
                    candidates.add(s);
                }
            }
        }
        List<MissileAPI> missiles = CombatUtils.getMissilesWithinRange(origin, CHAIN_RANGE + 40f);
        if (missiles != null) {
            for (int i = 0, n = missiles.size(); i < n; i++) {
                MissileAPI m = missiles.get(i);
                if (m == primary || !isValidHostileMissile(engine, ship, m)) continue;
                if (MathUtils.getDistance(origin, m.getLocation()) <= CHAIN_RANGE) {
                    candidates.add(m);
                }
            }
        }

        // Pick up to MAX_CHAINS closest distinct targets
        for (int pick = 0; pick < MAX_CHAINS && !candidates.isEmpty(); pick++) {
            int bestIdx = -1;
            float bestDist = Float.MAX_VALUE;
            for (int i = 0; i < candidates.size(); i++) {
                CombatEntityAPI c = candidates.get(i);
                float d = MathUtils.getDistance(origin, c.getLocation());
                if (d < bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                result.add(candidates.remove(bestIdx));
            }
        }
        return result;
    }

    private static boolean isShieldProtectingFrom(ShipAPI target, Vector2f arcOrigin) {
        if (target == null || arcOrigin == null) {
            return false;
        }
        ShieldAPI shield = target.getShield();
        if (shield == null || shield.getType() == ShieldType.NONE
                || shield.getType() == ShieldType.PHASE || shield.isOff()) {
            return false;
        }
        return shield.isWithinArc(arcOrigin);
    }

    private static boolean isCookoffCandidate(WeaponAPI w) {
        if (w == null || w.getType() != WeaponType.MISSILE
                || w.isDecorative() || w.isPermanentlyDisabled() || w.isDisabled()
                || w.getLocation() == null) {
            return false;
        }
        if (w.getSlot() != null && (w.getSlot().isSystemSlot() || w.getSlot().isHidden())) {
            return false;
        }
        if (w.hasAIHint(WeaponAPI.AIHints.SYSTEM)) {
            return false;
        }
        return !w.usesAmmo() || w.getAmmo() > 0;
    }

    public static boolean hasCookoffTarget(ShipAPI ship) {
        if (ship == null || !ship.isAlive() || ship.isHulk() || ship.isFighter()) {
            return false;
        }
        List<WeaponAPI> weapons = ship.getAllWeapons();
        if (weapons == null) {
            return false;
        }
        for (int i = 0, n = weapons.size(); i < n; i++) {
            if (isCookoffCandidate(weapons.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static float getCookoffDamage(WeaponSize size) {
        if (size == WeaponSize.LARGE) {
            return COOKOFF_DMG_LARGE;
        }
        if (size == WeaponSize.MEDIUM) {
            return COOKOFF_DMG_MEDIUM;
        }
        return COOKOFF_DMG_SMALL;
    }

    /**
     * When an arc strikes exposed armor or hull (bypassing shields), cooks off the closest loaded
     * missile mount: deals small internal HE damage, disables the rack briefly, and strips 1 round
     * from finite-ammo launchers.
     */
    private static void tryMissileCookoff(CombatEngineAPI engine, ShipAPI source,
            CombatEntityAPI targetEntity, Vector2f arcOrigin) {
        if (engine == null || source == null || !(targetEntity instanceof ShipAPI) || arcOrigin == null) {
            return;
        }
        ShipAPI target = (ShipAPI) targetEntity;
        if (!target.isAlive() || target.isHulk() || target.isFighter() || target.isPhased()
                || isShieldProtectingFrom(target, arcOrigin)) {
            return;
        }
        List<WeaponAPI> weapons = target.getAllWeapons();
        if (weapons == null || weapons.isEmpty()) {
            return;
        }

        WeaponAPI closest = null;
        float bestDistSq = Float.MAX_VALUE;
        for (int i = 0, n = weapons.size(); i < n; i++) {
            WeaponAPI w = weapons.get(i);
            if (!isCookoffCandidate(w)) {
                continue;
            }
            float dSq = MathUtils.getDistanceSquared(arcOrigin, w.getLocation());
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                closest = w;
            }
        }
        if (closest == null) {
            return;
        }

        Vector2f mountLoc = new Vector2f(closest.getLocation());
        float dmg = getCookoffDamage(closest.getSize());
        if (closest.usesAmmo() && closest.getAmmo() > 0) {
            closest.setAmmo(Math.max(0, closest.getAmmo() - 1));
        }
        closest.disable(false);

        engine.applyDamage(
                target,
                mountLoc,
                dmg,
                DamageType.HIGH_EXPLOSIVE,
                0f,
                true,
                false,
                source,
                false
        );

        Vector2f tVel = target.getVelocity() != null ? target.getVelocity() : new Vector2f();
        engine.addHitParticle(mountLoc, tVel, 45f + dmg * 0.25f, 0.90f, 0.22f, COOKOFF_FLASH_COLOR);
        engine.addSmoothParticle(mountLoc, tVel, 70f + dmg * 0.35f, 0.65f, 0.45f, COOKOFF_BURST_COLOR);
        Global.getSoundPlayer().playSound(COOKOFF_SOUND, 1.15f, 0.45f, mountLoc, tVel);

        int viewerSide = (engine.getPlayerShip() != null) ? engine.getPlayerShip().getOwner() : 0;
        if (ORA_combatAIUtil.isVisibleToSide(engine, target, viewerSide)) {
            engine.addFloatingText(mountLoc, "COOK-OFF -" + Math.round(dmg), 18f,
                    COOKOFF_TEXT_COLOR, target, 0.5f, 0.8f);
        }
    }

    private static void firePulse(CombatEngineAPI engine, ShipAPI ship, float range, ShipAPI preferredTarget) {
        CombatEntityAPI primary = findPrimaryTarget(engine, ship, range, preferredTarget);
        if (primary == null || primary.getLocation() == null) {
            return;
        }
        Vector2f shipLoc = new Vector2f(ship.getLocation());
        Vector2f primaryLoc = new Vector2f(primary.getLocation());
        List<CombatEntityAPI> chains = findChainTargets(engine, ship, primary, primaryLoc);

        engine.spawnEmpArc(
                ship,
                shipLoc,
                ship,
                primary,
                DamageType.KINETIC,
                PRIMARY_DAMAGE,
                PRIMARY_EMP,
                range + 250f,
                IMPACT_SOUND,
                PRIMARY_THICKNESS,
                FRINGE_COLOR,
                CORE_COLOR
        );
        tryMissileCookoff(engine, ship, primary, shipLoc);

        CombatEntityAPI chainAnchor = (primary instanceof MissileAPI || !engine.isEntityInPlay(primary))
                ? null : primary;
        for (int i = 0; i < chains.size(); i++) {
            CombatEntityAPI secondary = chains.get(i);
            if (secondary == null || secondary.getLocation() == null) continue;
            engine.spawnEmpArc(
                    ship,
                    primaryLoc,
                    chainAnchor,
                    secondary,
                    DamageType.KINETIC,
                    CHAIN_DAMAGE,
                    CHAIN_EMP,
                    CHAIN_RANGE + 150f,
                    IMPACT_SOUND,
                    CHAIN_THICKNESS,
                    FRINGE_COLOR,
                    CORE_COLOR
            );
            tryMissileCookoff(engine, ship, secondary, primaryLoc);
        }
    }

    @Override
    public void apply(MutableShipStatsAPI stats, String id, State state, float effectLevel) {
        if (!(stats.getEntity() instanceof ShipAPI)) {
            return;
        }
        ShipAPI ship = (ShipAPI) stats.getEntity();
        if (!ship.isAlive() || ship.isHulk()) {
            return;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || engine.isPaused()) {
            return;
        }

        ArcState arcState = getOrCreateState(ship);
        if (state == State.ACTIVE) {
            float now = engine.getTotalElapsedTime(false);
            if (!arcState.burstActive) {
                arcState.burstActive = true;
                arcState.pulsesFired = 0;
                arcState.nextPulseTime = now;
            }
            if (arcState.pulsesFired < MAX_PULSES && now >= arcState.nextPulseTime) {
                if (ship == engine.getPlayerShip() && !engine.isUIAutopilotOn()) {
                    arcState.aiPreferredTarget = null;
                }
                float range = getEffectiveRange(ship);
                firePulse(engine, ship, range, arcState.aiPreferredTarget);
                arcState.pulsesFired++;
                float timeMult = (stats.getTimeMult() != null)
                        ? Math.max(0.25f, Math.min(4f, stats.getTimeMult().getModifiedValue())) : 1f;
                arcState.nextPulseTime = Math.max(now + 0.05f, arcState.nextPulseTime + (PULSE_INTERVAL / timeMult));
            }
        } else if (state == State.OUT && arcState.burstActive) {
            if (arcState.pulsesFired < MAX_PULSES) {
                if (ship == engine.getPlayerShip() && !engine.isUIAutopilotOn()) {
                    arcState.aiPreferredTarget = null;
                }
                firePulse(engine, ship, getEffectiveRange(ship), arcState.aiPreferredTarget);
                arcState.pulsesFired++;
            }
            arcState.burstActive = false;
        }
    }

    @Override
    public void unapply(MutableShipStatsAPI stats, String id) {
        if (stats.getEntity() instanceof ShipAPI) {
            ArcState arcState = getOrCreateState((ShipAPI) stats.getEntity());
            arcState.burstActive = false;
            arcState.pulsesFired = 0;
            arcState.nextPulseTime = -1f;
            arcState.aiPreferredTarget = null;
        }
    }

    @Override
    public boolean isUsable(ShipSystemAPI system, ShipAPI ship) {
        if (system != null && system.isActive()) {
            return true;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null || ship == null || !ship.isAlive()) {
            return false;
        }
        return findPrimaryTarget(engine, ship, getEffectiveRange(ship)) != null;
    }

    @Override
    public String getInfoText(ShipSystemAPI system, ShipAPI ship) {
        if (system == null || ship == null || !ship.isAlive()) {
            return null;
        }
        if (system.isOutOfAmmo() || system.isCoolingDown()) {
            return null;
        }
        SystemState sysState = system.getState();
        if (sysState == SystemState.IN || sysState == SystemState.ACTIVE || sysState == SystemState.OUT) {
            return "ARCING";
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine != null && findPrimaryTarget(engine, ship, getEffectiveRange(ship)) != null) {
            return "READY";
        }
        return "OUT OF RANGE";
    }

    @Override
    public StatusData getStatusData(int index, State state, float effectLevel) {
        if (index == 0 && effectLevel > 0f) {
            return new StatusData("Discharging chain EMP arcs", false);
        }
        return null;
    }
}
