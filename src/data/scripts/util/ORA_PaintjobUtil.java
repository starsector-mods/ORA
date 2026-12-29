package data.scripts.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.EngagementResultForFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.util.Misc;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.log4j.Logger;
import org.magiclib.paintjobs.MagicPaintjobHullMod;
import org.magiclib.paintjobs.MagicPaintjobManager;
import org.magiclib.paintjobs.MagicPaintjobSpec;

/**
 * ORA MagicPaintjobs utilities: progression-gated livery unlocks (1 diplomatic + 8 combat),
 * transient combat-event tracking for trophy/alliance/capital liveries, and
 * deleted-paintjob cleanup strictly scoped to ORA paintjobs and ORA hulls.
 */
public final class ORA_PaintjobUtil {

    public static final String ORA_FACTION_ID = "ORA";
    public static final String SCY_FACTION_ID = "SCY";
    public static final String DIABLE_FACTION_ID = "diableavionics";

    public static final String FAMILY_IMPERIAL = "Imperial";
    public static final String FAMILY_EQUINOX_EMBER = "EquinoxEmber";
    public static final String FAMILY_RED_FRACTAL = "RedFractal";
    public static final String FAMILY_CRIMSON_OBSIDIAN = "CrimsonObsidian";
    public static final String FAMILY_BOREAL_FROST = "BorealFrost";
    public static final String FAMILY_VERNAL_BLOOM = "VernalBloom";
    public static final String FAMILY_DIABLE_VANGUARD = "DiableVanguard";
    public static final String FAMILY_SCY_AEGIS = "ScyAegis";
    public static final String FAMILY_SOLSTICE_AZURE = "SolsticeAzure";

    public static final String UNLOCKED_DIABLE_KEY = "$ora_pj_unlocked_diable";
    public static final String UNLOCKED_SCY_KEY = "$ora_pj_unlocked_scy";
    public static final String UNLOCKED_SOLSTICE_KEY = "$ora_pj_unlocked_solstice";

    public static final int DIABLE_FALLBACK_MIN_ENEMY_FP = 100;
    public static final int SCY_FALLBACK_MIN_ENEMY_FP = 60;

    private static final String BOUNTY_SHUFFLE_SUCCEEDED_KEY = "$ora_bounty_shuffle_done_succeeded";
    private static final String BOUNTY_MALACHITE_SUCCEEDED_KEY = "$ora_bounty_malachite_done_succeeded";
    private static final String BOUNTY_ASSEMBLY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";
    private static final String AMBUSH_DEFEATED_KEY = "$ora_harmonic_ambush_defeated";
    private static final String DEFEATED_EXPEDITION_KEY = "$ora_defeatedExpedition";

    private static final String ORA_PAINTJOB_PREFIX = "ORA_";
    private static final String ORA_HULL_PREFIX = "ora_";
    private static final Logger LOG = Global.getLogger(ORA_PaintjobUtil.class);

    private ORA_PaintjobUtil() {
    }

    /**
     * Checks all 9 ORA progression paintjob conditions (Imperial + all 8 combat-gated
     * new paintjob families) and unlocks any earned families idempotently.
     * Returns true once all 9 progression families have been earned and unlocked.
     */
    public static boolean checkAndUnlockProgressionPaintjobs() {
        SectorAPI sector = Global.getSector();
        if (sector == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }

        FactionAPI ora = sector.getFaction(ORA_FACTION_ID);
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();

        boolean earnedImperial = (ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY))
                || ORA_FACTION_ID.equals(Misc.getCommissionFactionId());
        boolean earnedEquinox = sectorMem.getBoolean(BOUNTY_SHUFFLE_SUCCEEDED_KEY);
        boolean earnedRedFractal = sectorMem.getBoolean(BOUNTY_MALACHITE_SUCCEEDED_KEY);
        boolean earnedCrimson = sectorMem.getBoolean(BOUNTY_ASSEMBLY_SUCCEEDED_KEY);
        boolean earnedBoreal = playerMem.getBoolean(AMBUSH_DEFEATED_KEY);
        boolean earnedVernal = playerMem.getBoolean(DEFEATED_EXPEDITION_KEY);
        boolean earnedDiable = playerMem.getBoolean(UNLOCKED_DIABLE_KEY);
        boolean earnedScy = playerMem.getBoolean(UNLOCKED_SCY_KEY);
        boolean earnedSolstice = playerMem.getBoolean(UNLOCKED_SOLSTICE_KEY);

        if (earnedImperial) {
            unlockOraPaintjobFamily(FAMILY_IMPERIAL);
        }
        if (earnedEquinox) {
            unlockOraPaintjobFamily(FAMILY_EQUINOX_EMBER);
        }
        if (earnedRedFractal) {
            unlockOraPaintjobFamily(FAMILY_RED_FRACTAL);
        }
        if (earnedCrimson) {
            unlockOraPaintjobFamily(FAMILY_CRIMSON_OBSIDIAN);
        }
        if (earnedBoreal) {
            unlockOraPaintjobFamily(FAMILY_BOREAL_FROST);
        }
        if (earnedVernal) {
            unlockOraPaintjobFamily(FAMILY_VERNAL_BLOOM);
        }
        if (earnedDiable) {
            unlockOraPaintjobFamily(FAMILY_DIABLE_VANGUARD);
        }
        if (earnedScy) {
            unlockOraPaintjobFamily(FAMILY_SCY_AEGIS);
        }
        if (earnedSolstice) {
            unlockOraPaintjobFamily(FAMILY_SOLSTICE_AZURE);
        }

        return earnedImperial && earnedEquinox && earnedRedFractal
                && earnedCrimson && earnedBoreal && earnedVernal
                && earnedDiable && earnedScy && earnedSolstice;
    }

    /**
     * Unlocks every ORA paintjob belonging to {@code family}.
     * Returns true if at least one paintjob spec was newly unlocked by this call.
     */
    public static boolean unlockOraPaintjobFamily(String family) {
        if (family == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }
        Set<MagicPaintjobSpec> allSpecs = MagicPaintjobManager.getPaintjobs();
        if (allSpecs == null || allSpecs.isEmpty()) {
            return false;
        }
        Set<String> alreadyUnlocked = MagicPaintjobManager.getUnlockedPaintjobIds();
        boolean unlockedAny = false;
        for (MagicPaintjobSpec spec : allSpecs) {
            if (spec == null || spec.getId() == null) {
                continue;
            }
            if (!spec.getId().startsWith(ORA_PAINTJOB_PREFIX) || !family.equals(spec.getPaintjobFamily())) {
                continue;
            }
            if (alreadyUnlocked == null || !alreadyUnlocked.contains(spec.getId())) {
                MagicPaintjobManager.unlockPaintjob(spec.getId());
                unlockedAny = true;
            }
        }
        return unlockedAny;
    }

    /**
     * Unlocks an ORA paintjob family immediately and prints a highlighted confirmation line
     * in an active interaction dialog if any spec was newly unlocked.
     */
    public static boolean unlockFamilyWithDialogText(String family, String displayName, TextPanelAPI text) {
        boolean newlyUnlocked = unlockOraPaintjobFamily(family);
        if (newlyUnlocked && text != null && displayName != null) {
            text.addPara("Unlocked O.R.A. fleet livery: %s.", Misc.getPositiveHighlightColor(), displayName);
        }
        return newlyUnlocked;
    }

    /**
     * Posts a clean intel notification for a newly unlocked combat livery.
     */
    public static void notifyCombatLiveryUnlocked(String displayName, String reason) {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getCampaignUI() == null || displayName == null) {
            return;
        }
        MessageIntel msg = new MessageIntel(
                "Unlocked O.R.A. fleet livery: " + displayName,
                Misc.getPositiveHighlightColor());
        if (reason != null && !reason.isEmpty()) {
            msg.addLine("  " + reason, Misc.getTextColor());
        }
        FactionAPI ora = sector.getFaction(ORA_FACTION_ID);
        if (ora != null) {
            msg.setIcon(ora.getCrest());
        }
        msg.setSound(Sounds.REP_GAIN);
        sector.getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
    }

    /**
     * Idempotently attaches the transient combat-paintjob listener to the sector.
     */
    public static void ensureCombatPaintjobListenerAttached(SectorAPI sector) {
        if (sector == null) {
            return;
        }
        List<?> listeners = sector.getAllListeners();
        if (listeners != null) {
            for (Object listener : listeners) {
                if (listener instanceof ORA_CombatPaintjobListener) {
                    return;
                }
            }
        }
        sector.addTransientListener(new ORA_CombatPaintjobListener());
    }

    public static boolean isOraHull(FleetMemberAPI member) {
        if (member == null || member.getHullSpec() == null) {
            return false;
        }
        String baseId = member.getHullSpec().getBaseHullId();
        if (baseId != null && baseId.startsWith(ORA_HULL_PREFIX)) {
            return true;
        }
        String hullId = member.getHullSpec().getHullId();
        return hullId != null && hullId.startsWith(ORA_HULL_PREFIX);
    }

    private static boolean fleetHasOraHull(CampaignFleetAPI fleet) {
        if (fleet == null || fleet.getFleetData() == null) {
            return false;
        }
        List<FleetMemberAPI> members = fleet.getFleetData().getMembersListCopy();
        if (members == null) {
            return false;
        }
        for (FleetMemberAPI member : members) {
            if (isOraHull(member)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDeployedOraHull(EngagementResultForFleetAPI fleetResult) {
        if (fleetResult == null) {
            return false;
        }
        List<DeployedFleetMemberAPI> deployed = fleetResult.getAllEverDeployedCopy();
        if (deployed != null) {
            for (DeployedFleetMemberAPI dfm : deployed) {
                if (dfm != null && isOraHull(dfm.getMember())) {
                    return true;
                }
            }
        }
        List<FleetMemberAPI> simpleDeployed = fleetResult.getDeployed();
        if (simpleDeployed != null) {
            for (FleetMemberAPI member : simpleDeployed) {
                if (isOraHull(member)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean destroyedOrDisabledCapital(EngagementResultForFleetAPI loserResult) {
        if (loserResult == null) {
            return false;
        }
        List<FleetMemberAPI> destroyed = loserResult.getDestroyed();
        if (destroyed != null) {
            for (FleetMemberAPI m : destroyed) {
                if (m != null && m.isCapital() && !m.isStation()) {
                    return true;
                }
            }
        }
        List<FleetMemberAPI> disabled = loserResult.getDisabled();
        if (disabled != null) {
            for (FleetMemberAPI m : disabled) {
                if (m != null && m.isCapital() && !m.isStation()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean sideHasFaction(List<CampaignFleetAPI> fleets, String factionId, CampaignFleetAPI exclude) {
        if (fleets == null || factionId == null) {
            return false;
        }
        for (CampaignFleetAPI fleet : fleets) {
            if (fleet == null || fleet == exclude || fleet.getFaction() == null) {
                continue;
            }
            if (factionId.equals(fleet.getFaction().getId())) {
                return true;
            }
        }
        return false;
    }

    private static int sumFleetPoints(List<CampaignFleetAPI> fleets) {
        if (fleets == null) {
            return 0;
        }
        int total = 0;
        for (CampaignFleetAPI fleet : fleets) {
            if (fleet != null) {
                total += Math.max(0, fleet.getFleetPoints());
            }
        }
        return total;
    }

    private static boolean hasInstalledFaction(SectorAPI sector, String factionId) {
        if (sector == null || factionId == null) {
            return false;
        }
        List<FactionAPI> all = sector.getAllFactions();
        if (all != null) {
            for (FactionAPI f : all) {
                if (f != null && factionId.equals(f.getId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void evaluateBattleUnlocks(BattleAPI battle, boolean deployedOra, boolean killedCapital) {
        SectorAPI sector = Global.getSector();
        if (sector == null || battle == null || !battle.isPlayerInvolved()) {
            return;
        }
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();
        CampaignFleetAPI playerFleet = sector.getPlayerFleet();
        List<CampaignFleetAPI> playerSide = battle.getPlayerSideSnapshot();
        List<CampaignFleetAPI> enemySide = battle.getNonPlayerSideSnapshot();
        int enemyFp = sumFleetPoints(enemySide);
        boolean playerHasOra = deployedOra || fleetHasOraHull(playerFleet);

        // DiableVanguard: defeat a Diable Avionics fleet (or 100+ FP hostile fleet with an ORA hull if Diable absent)
        if (!playerMem.getBoolean(UNLOCKED_DIABLE_KEY)) {
            boolean hasDiableMod = hasInstalledFaction(sector, DIABLE_FACTION_ID);
            boolean earnedDiable = hasDiableMod
                    ? sideHasFaction(enemySide, DIABLE_FACTION_ID, null)
                    : (playerHasOra && enemyFp >= DIABLE_FALLBACK_MIN_ENEMY_FP);
            if (earnedDiable) {
                playerMem.set(UNLOCKED_DIABLE_KEY, true);
                unlockOraPaintjobFamily(FAMILY_DIABLE_VANGUARD);
                String reason = hasDiableMod
                        ? "Recovered oxide-iron trophy coatings from a defeated Diable Avionics force."
                        : "Recovered experimental vanguard oxide-iron coatings after breaking a heavy hostile fleet.";
                notifyCombatLiveryUnlocked("Diable Vanguard", reason);
            }
        }

        // ScyAegis: win alongside a Scy Nation fleet (or alongside an ORA fleet vs 60+ FP if SCY absent)
        if (!playerMem.getBoolean(UNLOCKED_SCY_KEY)) {
            boolean hasScyMod = hasInstalledFaction(sector, SCY_FACTION_ID);
            boolean earnedScy = hasScyMod
                    ? sideHasFaction(playerSide, SCY_FACTION_ID, playerFleet)
                    : (sideHasFaction(playerSide, ORA_FACTION_ID, playerFleet) && enemyFp >= SCY_FALLBACK_MIN_ENEMY_FP);
            if (earnedScy) {
                playerMem.set(UNLOCKED_SCY_KEY, true);
                unlockOraPaintjobFamily(FAMILY_SCY_AEGIS);
                String reason = hasScyMod
                        ? "Joint Scy–Alliance Aegis defense-exchange livery awarded after fighting side-by-side."
                        : "Allied Aegis escort livery awarded after winning a joint battle alongside an O.R.A. fleet.";
                notifyCombatLiveryUnlocked("Scy Aegis", reason);
            }
        }

        // SolsticeAzure: destroy/disable a hostile Capital-class ship while deploying an ORA hull
        if (!playerMem.getBoolean(UNLOCKED_SOLSTICE_KEY) && deployedOra && killedCapital) {
            playerMem.set(UNLOCKED_SOLSTICE_KEY, true);
            unlockOraPaintjobFamily(FAMILY_SOLSTICE_AZURE);
            notifyCombatLiveryUnlocked("Solstice Azure",
                    "Maritime line-breaker honors granted after downing an enemy capital ship with Alliance steel.");
        }
    }

    /**
     * Transient listener tracking live combat victories for DiableVanguard, ScyAegis, and SolsticeAzure.
     */
    public static final class ORA_CombatPaintjobListener extends BaseCampaignEventListener {
        public ORA_CombatPaintjobListener() {
            super(false);
        }

        @Override
        public void reportPlayerEngagement(EngagementResultAPI result) {
            if (result == null) {
                return;
            }
            EngagementResultForFleetAPI winner = result.getWinnerResult();
            EngagementResultForFleetAPI loser = result.getLoserResult();
            if (winner == null || !winner.isPlayer() || loser == null) {
                return;
            }
            boolean deployedOra = hasDeployedOraHull(winner);
            boolean killedCapital = destroyedOrDisabledCapital(loser);
            evaluateBattleUnlocks(result.getBattle(), deployedOra, killedCapital);
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null || !battle.isPlayerInvolved() || primaryWinner == null) {
                return;
            }
            if (!battle.isOnPlayerSide(primaryWinner)) {
                return;
            }
            evaluateBattleUnlocks(battle, false, false);
        }
    }

    /**
     * Extracts the raw paintjob ID from a variant's ML_paintjob-* tag without querying specs.
     */
    public static String getAppliedPaintjobId(ShipVariantAPI variant) {
        if (variant == null) {
            return null;
        }
        for (String tag : variant.getTags()) {
            if (tag != null && tag.startsWith(MagicPaintjobHullMod.PAINTJOB_TAG_PREFIX)) {
                return tag.substring(MagicPaintjobHullMod.PAINTJOB_TAG_PREFIX.length());
            }
        }
        return null;
    }

    private static boolean isOraPaintjobId(String paintjobId) {
        return paintjobId != null && paintjobId.startsWith(ORA_PAINTJOB_PREFIX);
    }

    private static boolean isOraHull(ShipVariantAPI variant) {
        return variant != null
                && variant.getHullSpec() != null
                && variant.getHullSpec().getHullId() != null
                && variant.getHullSpec().getHullId().startsWith(ORA_HULL_PREFIX);
    }

    private static boolean isPaintjobRegistered(String paintjobId) {
        return paintjobId != null && !paintjobId.isEmpty()
                && MagicPaintjobManager.getPaintjob(paintjobId) != null;
    }

    /**
     * Removes stale ORA paintjob tags and orphaned ML_skinSwap hullmods on ORA hulls
     * from a variant (and its modules). Leaves non-ORA paintjobs and valid paintjobs untouched.
     */
    public static boolean cleanupDeletedPaintjob(ShipVariantAPI variant, String shipLabel) {
        if (variant == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }
        boolean cleaned = cleanupSingleVariant(variant, shipLabel);
        Map<String, String> modules = variant.getStationModules();
        if (modules != null && !modules.isEmpty()) {
            for (String slotId : modules.keySet()) {
                ShipVariantAPI moduleVariant = variant.getModuleVariant(slotId);
                if (cleanupSingleVariant(moduleVariant, shipLabel + " [" + slotId + "]")) {
                    cleaned = true;
                }
            }
        }
        return cleaned;
    }

    public static boolean cleanupDeletedPaintjob(FleetMemberAPI member) {
        if (member == null || member.getVariant() == null) {
            return false;
        }
        String label = member.getShipName() != null ? member.getShipName() : member.getHullId();
        return cleanupDeletedPaintjob(member.getVariant(), label);
    }

    private static boolean cleanupSingleVariant(ShipVariantAPI variant, String label) {
        if (variant == null) {
            return false;
        }
        String appliedId = getAppliedPaintjobId(variant);
        if (appliedId != null) {
            if (!isOraPaintjobId(appliedId) || isPaintjobRegistered(appliedId)) {
                return false;
            }
            LOG.warn("Detected deleted ORA paintjob '" + appliedId + "' on " + label + "; removing stale skin state.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        if (isOraHull(variant) && variant.hasHullMod(MagicPaintjobHullMod.ID)) {
            LOG.warn("Detected orphaned ML_skinSwap hullmod without paintjob tag on ORA hull " + label + "; removing.");
            MagicPaintjobManager.removePaintjobFromShip(variant);
            return true;
        }
        return false;
    }

    /**
     * Scans a fleet once and cleans up any members carrying deleted ORA paintjobs
     * or orphaned ML_skinSwap hullmods on ORA hulls.
     */
    public static int cleanupDeletedPaintjobsInFleet(CampaignFleetAPI fleet) {
        if (fleet == null || fleet.getFleetData() == null || !MagicPaintjobManager.isEnabled()) {
            return 0;
        }
        int cleaned = 0;
        for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
            if (cleanupDeletedPaintjob(member)) {
                cleaned++;
            }
        }
        return cleaned;
    }
}
