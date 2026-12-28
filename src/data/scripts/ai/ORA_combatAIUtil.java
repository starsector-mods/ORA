package data.scripts.ai;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.FogOfWarAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShieldAPI.ShieldType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI.SystemState;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ShipwideAIFlags.AIFlags;
import org.lazywizard.lazylib.FastTrig;
import org.lazywizard.lazylib.MathUtils;
import org.lazywizard.lazylib.combat.AIUtils;
import org.lwjgl.util.vector.Vector2f;

/**
 * Shared zero-allocation combat AI predicates, stat accessors, flag helpers, and geometry utilities
 * used across ORA broadside BT, ship system AIs, missile discipline, and projectile AIs.
 */
public final class ORA_combatAIUtil {

    public static final float SOLID_MAX_ACTIVATION_HARD_FLUX = 0.72f;

    private ORA_combatAIUtil() {}

    public static void setFlagFresh(ShipwideAIFlags flags, AIFlags flag, float duration) {
        if (flags == null || flag == null) return;
        flags.unsetFlag(flag);
        flags.setFlag(flag, duration);
    }

    public static void setFlagFresh(ShipwideAIFlags flags, AIFlags flag, float duration, Object custom) {
        if (flags == null || flag == null) return;
        flags.unsetFlag(flag);
        flags.setFlag(flag, duration, custom);
    }

    public static boolean isLiveShip(ShipAPI s) {
        return s != null && s.isAlive() && !s.isHulk();
    }

    public static boolean isValidCombatEnemy(ShipAPI self, ShipAPI candidate, boolean skipPhased) {
        if (self == null || candidate == null || candidate == self) return false;
        if (!candidate.isAlive() || candidate.isHulk() || candidate.getLocation() == null) return false;
        if (candidate.getOwner() == self.getOwner() || candidate.getOwner() == 100) return false;
        if (candidate.isFighter() || candidate.isDrone() || candidate.isShuttlePod()) return false;
        return !skipPhased || !candidate.isPhased();
    }

    public static boolean isVisibleToSide(CombatEngineAPI engine, ShipAPI target, int owner) {
        if (engine == null || target == null || target.getLocation() == null) return false;
        if (owner + target.getOwner() != 1) return true;
        FogOfWarAPI fog = engine.getFogOfWar(owner);
        return fog == null || fog.isVisible(target);
    }

    public static boolean isVisibleEnemy(CombatEngineAPI engine, ShipAPI self, ShipAPI other, FogOfWarAPI fog) {
        return other != null && other != self && other.getLocation() != null
                && other.getOwner() != self.getOwner() && other.getOwner() != 100
                && other.isAlive() && !other.isHulk()
                && (engine == null || engine.isEntityInPlay(other))
                && (fog == null || fog.isVisible(other));
    }

    public static boolean isWithinRange(ShipAPI a, ShipAPI b, float edgeRange) {
        if (a == null || b == null || a.getLocation() == null || b.getLocation() == null) return false;
        float maxDist = edgeRange + a.getCollisionRadius() + b.getCollisionRadius();
        Vector2f aLoc = a.getLocation();
        Vector2f bLoc = b.getLocation();
        float dx = bLoc.x - aLoc.x;
        if (dx > maxDist || dx < -maxDist) return false;
        float dy = bLoc.y - aLoc.y;
        if (dy > maxDist || dy < -maxDist) return false;
        return dx * dx + dy * dy <= maxDist * maxDist;
    }

    public static ShipAPI resolveRootStation(ShipAPI s) {
        ShipAPI root = s;
        while (root != null && root.getParentStation() != null && root.getParentStation() != root) {
            root = root.getParentStation();
        }
        return root;
    }

    public static ShipAPI resolveCombatTarget(CombatEngineAPI engine, ShipAPI ship,
            ShipAPI fallbackTarget, boolean preferBroadsidePrimary) {
        if (ship == null) return null;
        if (preferBroadsidePrimary) {
            ShipAPI primary = ORA_broadsideShipAI.getPrimaryTarget(engine, ship);
            if (isValidCombatEnemy(ship, primary, true)) return primary;
            ShipAPI shipTgt = ship.getShipTarget();
            if (isValidCombatEnemy(ship, shipTgt, true)) return shipTgt;
            return isValidCombatEnemy(ship, fallbackTarget, true) ? fallbackTarget : null;
        }
        if (isValidCombatEnemy(ship, fallbackTarget, true)) return fallbackTarget;
        ShipAPI primary = ORA_broadsideShipAI.getPrimaryTarget(engine, ship);
        if (isValidCombatEnemy(ship, primary, true)) return primary;
        ShipAPI shipTgt = ship.getShipTarget();
        return isValidCombatEnemy(ship, shipTgt, true) ? shipTgt : null;
    }

    public static boolean canActivateSystem(ShipAPI ship, ShipSystemAPI system, boolean requirePositiveAmmo) {
        if (ship == null || system == null) return false;
        if (system.getState() != SystemState.IDLE || system.isOutOfAmmo() || !system.canBeActivated()) return false;
        if (requirePositiveAmmo && system.getAmmo() <= 0) return false;
        if (ship.isShipSystemDisabled() || ship.controlsLocked()) return false;
        if (ship.getTravelDrive() != null && ship.getTravelDrive().isActive()) return false;
        return AIUtils.canUseSystemThisFrame(ship);
    }

    public static float fluxLevel(ShipAPI s) {
        FluxTrackerAPI ft = (s != null) ? s.getFluxTracker() : null;
        return (ft != null && ft.getMaxFlux() > 0f) ? ft.getFluxLevel() : 0f;
    }

    public static float hardFluxLevel(ShipAPI s) {
        FluxTrackerAPI ft = (s != null) ? s.getFluxTracker() : null;
        return (ft != null && ft.getMaxFlux() > 0f) ? (ft.getHardFlux() / ft.getMaxFlux()) : 0f;
    }

    public static boolean isOverloadedOrVenting(ShipAPI s) {
        return s != null && s.getFluxTracker() != null && s.getFluxTracker().isOverloadedOrVenting();
    }

    public static boolean hasShield(ShipAPI s) {
        ShieldAPI sh = (s != null) ? s.getShield() : null;
        return sh != null && sh.getType() != null
                && sh.getType() != ShieldType.NONE && sh.getType() != ShieldType.PHASE;
    }

    public static boolean isShieldOn(ShipAPI s) {
        return s != null && s.getShield() != null && s.getShield().isOn();
    }

    public static float getHardFluxDiss(ShipAPI ship) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || st.getHardFluxDissipationFraction() == null) return 0f;
        return Math.max(0f, Math.min(1f, st.getHardFluxDissipationFraction().getModifiedValue()));
    }

    public static float getShieldDmgMult(ShipAPI ship) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || st.getShieldDamageTakenMult() == null) return 1f;
        return Math.max(0.1f, st.getShieldDamageTakenMult().getModifiedValue());
    }

    public static float getArmorDmgMult(ShipAPI ship) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || st.getArmorDamageTakenMult() == null) return 1f;
        return Math.max(0.1f, st.getArmorDamageTakenMult().getModifiedValue());
    }

    public static float getEnergyFluxBonusMag(ShipAPI ship) {
        MutableShipStatsAPI st = (ship != null) ? ship.getMutableStats() : null;
        if (st == null || st.getEnergyWeaponFluxBasedBonusDamageMagnitude() == null) return 0f;
        return st.getEnergyWeaponFluxBasedBonusDamageMagnitude().getModifiedValue();
    }

    public static float computeSolidMaxHardFlux(ShipAPI ship, float hardFluxDiss, float shieldDmgMult,
            boolean isAICore, float captainAgg, float threatRatio) {
        boolean underHeavyThreat = threatRatio >= 1.15f
                || (ship != null && ORA_broadsideShipAI.isInCrossfire(ship));
        float maxHardFlux = SOLID_MAX_ACTIVATION_HARD_FLUX;
        if (!underHeavyThreat && (shieldDmgMult < 0.95f || hardFluxDiss > 0.01f)) {
            maxHardFlux = Math.min(0.78f, SOLID_MAX_ACTIVATION_HARD_FLUX
                    + Math.max(0f, 1f - shieldDmgMult) * 0.25f
                    + Math.max(0f, hardFluxDiss) * 0.25f);
        }
        if ((isAICore || captainAgg >= 0.9f) && threatRatio > 1.0f) {
            maxHardFlux = Math.min(maxHardFlux, 0.62f);
        }
        return maxHardFlux;
    }

    public static float angleBetween(Vector2f from, Vector2f to) {
        if (from == null || to == null) return 0f;
        float dx = to.x - from.x;
        float dy = to.y - from.y;
        if (dx == 0f && dy == 0f) return 0f;
        return MathUtils.clampAngle((float) Math.toDegrees(FastTrig.atan2(dy, dx)));
    }

    public static float normalizeSignedAngle(float angle) {
        while (angle > 180f) angle -= 360f;
        while (angle <= -180f) angle += 360f;
        return angle;
    }

    public static float firstPositive(float a, float b, float c, float d,
            float e, float f, float g, float h, float fallback) {
        if (a > 0f) return a; if (b > 0f) return b; if (c > 0f) return c; if (d > 0f) return d;
        if (e > 0f) return e; if (f > 0f) return f; if (g > 0f) return g; if (h > 0f) return h;
        return fallback;
    }

    public static boolean isInPlayEntity(CombatEngineAPI engine, CombatEntityAPI entity) {
        return entity != null && entity.getLocation() != null
                && (engine == null || engine.isEntityInPlay(entity));
    }
}
