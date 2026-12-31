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
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.util.Misc;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.log4j.Logger;
import org.magiclib.paintjobs.MagicPaintjobHullMod;
import org.magiclib.paintjobs.MagicPaintjobManager;
import org.magiclib.paintjobs.MagicPaintjobSpec;

/**
 * ORA MagicPaintjobs utilities: progression-gated livery unlocks
 * (Imperial + 4 combat & 4 diplomatic new families), transient combat tracking
 * for DiableVanguard, and deleted-paintjob cleanup strictly scoped to ORA.
 */
public final class ORA_PaintjobUtil {

    public static final String ORA_FACTION_ID = "ORA";
    public static final String SCY_FACTION_ID = "SCY";
    public static final String DIABLE_FACTION_ID = "diableavionics";

    public static final String FAMILY_IMPERIAL = "Imperial";
    // 4 Combat unlocks
    public static final String FAMILY_EQUINOX_EMBER = "EquinoxEmber";
    public static final String FAMILY_RED_FRACTAL = "RedFractal";
    public static final String FAMILY_CRIMSON_OBSIDIAN = "CrimsonObsidian";
    public static final String FAMILY_DIABLE_VANGUARD = "DiableVanguard";
    // 4 Diplomatic unlocks
    public static final String FAMILY_SCY_AEGIS = "ScyAegis";
    public static final String FAMILY_VERNAL_BLOOM = "VernalBloom";
    public static final String FAMILY_BOREAL_FROST = "BorealFrost";
    public static final String FAMILY_SOLSTICE_AZURE = "SolsticeAzure";

    public static final String UNLOCKED_DIABLE_KEY = "$ora_pj_unlocked_diable";
    public static final int DIABLE_MIN_ENEMY_FP = 50;
    public static final int DIABLE_FALLBACK_MIN_ENEMY_FP = 100;

    private static final String BOUNTY_SHUFFLE_SUCCEEDED_KEY = "$ora_bounty_shuffle_done_succeeded";
    private static final String BOUNTY_MALACHITE_SUCCEEDED_KEY = "$ora_bounty_malachite_done_succeeded";
    private static final String BOUNTY_ASSEMBLY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";
    private static final String QUEST_OUTCOME_KEY = "$ora_quest_outcome";
    private static final String OUTCOME_KESTREL = "KESTREL";
    private static final String OUTCOME_VALE = "VALE";
    private static final String OUTCOME_MARLOW = "MARLOW";
    private static final String SIGNED_ACCORD_KEY = "$ora_signedAccord";

    private static final String ORA_PAINTJOB_PREFIX = "ORA_";
    private static final String ORA_HULL_PREFIX = "ora_";
    private static final Logger LOG = Global.getLogger(ORA_PaintjobUtil.class);

    private ORA_PaintjobUtil() {
    }

    /**
     * Checks all 9 ORA progression paintjob conditions (Imperial + 4 combat + 4 diplomatic
     * new paintjob families) and unlocks any earned families idempotently.
     * Returns true once all 9 progression families have been earned and unlocked.
     */
    public static boolean checkAndUnlockProgressionPaintjobs() {
        SectorAPI sector = Global.getSector();
        if (sector == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }

        FactionAPI ora = sector.getFaction(ORA_FACTION_ID);
        FactionAPI indep = sector.getFaction(Factions.INDEPENDENT);
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();

        // Classic diplomatic progression
        boolean earnedImperial = (ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY))
                || ORA_FACTION_ID.equals(Misc.getCommissionFactionId());

        // 4 Combat unlocks
        boolean earnedEquinox = sectorMem.getBoolean(BOUNTY_SHUFFLE_SUCCEEDED_KEY);
        boolean earnedRedFractal = sectorMem.getBoolean(BOUNTY_MALACHITE_SUCCEEDED_KEY);
        boolean earnedCrimson = sectorMem.getBoolean(BOUNTY_ASSEMBLY_SUCCEEDED_KEY);
        boolean earnedDiable = playerMem.getBoolean(UNLOCKED_DIABLE_KEY);

        // 4 Diplomatic unlocks
        FactionAPI scy = getInstalledFaction(sector, SCY_FACTION_ID);
        FactionAPI tritach = sector.getFaction(Factions.TRITACHYON);
        boolean scyActiveInSector = hasLiveMarketForFaction(sector, SCY_FACTION_ID);
        boolean earnedScy = (scy != null && scy.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY))
                || (!scyActiveInSector && tritach != null && tritach.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY));

        boolean earnedVernal = playerMem.getBoolean(SIGNED_ACCORD_KEY)
                || (ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.COOPERATIVE));

        String questOutcome = playerMem.getString(QUEST_OUTCOME_KEY);
        boolean earnedBoreal = OUTCOME_KESTREL.equals(questOutcome)
                || OUTCOME_VALE.equals(questOutcome)
                || OUTCOME_MARLOW.equals(questOutcome);

        boolean earnedSolstice = indep != null && indep.isAtWorst(Factions.PLAYER, RepLevel.FRIENDLY);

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
        if (earnedDiable) {
            unlockOraPaintjobFamily(FAMILY_DIABLE_VANGUARD);
        }
        if (earnedScy) {
            unlockOraPaintjobFamily(FAMILY_SCY_AEGIS);
        }
        if (earnedVernal) {
            unlockOraPaintjobFamily(FAMILY_VERNAL_BLOOM);
        }
        if (earnedBoreal) {
            unlockOraPaintjobFamily(FAMILY_BOREAL_FROST);
        }
        if (earnedSolstice) {
            unlockOraPaintjobFamily(FAMILY_SOLSTICE_AZURE);
        }

        return earnedImperial && earnedEquinox && earnedRedFractal
                && earnedCrimson && earnedDiable && earnedScy
                && earnedVernal && earnedBoreal && earnedSolstice;
    }

    /**
     * Unlocks every non-fighter ORA paintjob belonging to {@code family}.
     * Returns true if at least one paintjob spec was newly unlocked by this call.
     */
    public static boolean unlockOraPaintjobFamily(String family) {
        if (family == null || !MagicPaintjobManager.isEnabled()) {
            return false;
        }
        Set<MagicPaintjobSpec> allSpecs = MagicPaintjobManager.getPaintjobs(false, false, true, false);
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
     * Synchronously unlocks and announces any newly earned ORA MagicBounty combat liveries.
     */
    public static void handleBountyConclusionsAndNotify() {
        SectorAPI sector = Global.getSector();
        if (sector == null || !MagicPaintjobManager.isEnabled()) {
            return;
        }
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        if (sectorMem.getBoolean(BOUNTY_SHUFFLE_SUCCEEDED_KEY)
                && unlockOraPaintjobFamily(FAMILY_EQUINOX_EMBER)) {
            notifyCombatLiveryUnlocked("Equinox Ember",
                    "Recovered Camillian frontier-escort reserve coatings from the Shuffle Station Scavengers.");
        }
        if (sectorMem.getBoolean(BOUNTY_MALACHITE_SUCCEEDED_KEY)
                && unlockOraPaintjobFamily(FAMILY_RED_FRACTAL)) {
            notifyCombatLiveryUnlocked("Red Fractal",
                    "Recovered red-oxide dust-belt splinter dazzle templates from the Omale Dissident Flotilla.");
        }
        if (sectorMem.getBoolean(BOUNTY_ASSEMBLY_SUCCEEDED_KEY)
                && unlockOraPaintjobFamily(FAMILY_CRIMSON_OBSIDIAN)) {
            notifyCombatLiveryUnlocked("Crimson Obsidian",
                    "Recovered pre-Collapse Third Assembly interdictor coating schematics from the Vigil of Diana Maal.");
        }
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

    private static int sumLostFactionFleetPoints(List<CampaignFleetAPI> fleets, String factionId) {
        if (fleets == null || factionId == null) {
            return 0;
        }
        int total = 0;
        for (CampaignFleetAPI fleet : fleets) {
            if (fleet == null || fleet.getFaction() == null) {
                continue;
            }
            if (factionId.equals(fleet.getFaction().getId())) {
                total += sumMembersFleetPoints(Misc.getSnapshotMembersLost(fleet));
            }
        }
        return total;
    }

    private static int sumLostFleetPoints(List<CampaignFleetAPI> fleets) {
        if (fleets == null) {
            return 0;
        }
        int total = 0;
        for (CampaignFleetAPI fleet : fleets) {
            if (fleet != null) {
                total += sumMembersFleetPoints(Misc.getSnapshotMembersLost(fleet));
            }
        }
        return total;
    }

    private static int sumMembersFleetPoints(List<FleetMemberAPI> members) {
        if (members == null) {
            return 0;
        }
        int total = 0;
        for (FleetMemberAPI member : members) {
            if (member != null) {
                total += Math.max(0, member.getFleetPointCost());
            }
        }
        return total;
    }

    private static boolean hasLiveMarketForFaction(SectorAPI sector, String factionId) {
        if (sector == null || sector.getEconomy() == null || factionId == null) {
            return false;
        }
        for (MarketAPI curr : sector.getEconomy().getMarketsCopy()) {
            if (curr != null && curr.isInEconomy() && !curr.isHidden()
                    && !curr.hasCondition(Conditions.DECIVILIZED)
                    && factionId.equals(curr.getFactionId())) {
                return true;
            }
        }
        return false;
    }

    private static void addUniqueMembers(Set<FleetMemberAPI> out, List<FleetMemberAPI> members) {
        if (members == null) {
            return;
        }
        for (FleetMemberAPI member : members) {
            if (member != null) {
                out.add(member);
            }
        }
    }

    private static FactionAPI getInstalledFaction(SectorAPI sector, String factionId) {
        if (sector == null || factionId == null) {
            return null;
        }
        List<FactionAPI> all = sector.getAllFactions();
        if (all != null) {
            for (FactionAPI f : all) {
                if (f != null && factionId.equals(f.getId())) {
                    return f;
                }
            }
        }
        return null;
    }

    private static boolean hasInstalledFaction(SectorAPI sector, String factionId) {
        return getInstalledFaction(sector, factionId) != null;
    }

    private static void evaluateBattleUnlocks(BattleAPI battle, boolean deployedOra,
                                              int trackedLostEnemyFp, int trackedLostDiableFp) {
        SectorAPI sector = Global.getSector();
        if (sector == null || battle == null || !battle.isPlayerInvolved()
                || battle.getPlayerInvolvementFraction() <= 0f) {
            return;
        }
        MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();
        if (playerMem.getBoolean(UNLOCKED_DIABLE_KEY)) {
            return;
        }
        List<CampaignFleetAPI> enemySide = battle.getNonPlayerSideSnapshot();
        int lostEnemyFp = Math.max(sumLostFleetPoints(enemySide), trackedLostEnemyFp);
        int lostDiableFp = Math.max(sumLostFactionFleetPoints(enemySide, DIABLE_FACTION_ID), trackedLostDiableFp);

        // DiableVanguard: defeat 50+ FP of Diable Avionics ships, or (when Diable is absent/eliminated)
        // defeat 100+ FP of hostile ships in a battle where an ORA hull was deployed
        boolean diableActiveInSector = hasLiveMarketForFaction(sector, DIABLE_FACTION_ID);
        boolean earnedFromDiable = lostDiableFp >= DIABLE_MIN_ENEMY_FP;
        boolean earnedFromFallback = !diableActiveInSector
                && deployedOra && lostEnemyFp >= DIABLE_FALLBACK_MIN_ENEMY_FP;
        if (earnedFromDiable || earnedFromFallback) {
            playerMem.set(UNLOCKED_DIABLE_KEY, true);
            unlockOraPaintjobFamily(FAMILY_DIABLE_VANGUARD);
            String reason = earnedFromDiable
                    ? "Recovered oxide-iron trophy coatings from a defeated Diable Avionics force."
                    : "Recovered experimental vanguard oxide-iron coatings after breaking a heavy hostile fleet.";
            notifyCombatLiveryUnlocked("Diable Vanguard", reason);
        }
    }

    /**
     * Transient listener tracking live combat victories for DiableVanguard.
     * Accumulates destroyed/disabled enemy FP across engagement rounds and evaluates
     * unlocks only on battle victory (reportBattleOccurred), never on partial
     * skirmish or retreat rounds.
     */
    public static final class ORA_CombatPaintjobListener extends BaseCampaignEventListener {
        private BattleAPI trackedBattle = null;
        private final Set<FleetMemberAPI> lostEnemyMembers = new HashSet<FleetMemberAPI>();
        private final Set<FleetMemberAPI> lostDiableMembers = new HashSet<FleetMemberAPI>();
        private boolean trackedDeployedOra = false;

        public ORA_CombatPaintjobListener() {
            super(false);
        }

        private void clearTracked() {
            trackedBattle = null;
            lostEnemyMembers.clear();
            lostDiableMembers.clear();
            trackedDeployedOra = false;
        }

        @Override
        public void reportPlayerEngagement(EngagementResultAPI result) {
            if (result == null || result.getBattle() == null || !result.getBattle().isPlayerInvolved()) {
                return;
            }
            BattleAPI battle = result.getBattle();
            if (trackedBattle != battle) {
                clearTracked();
                trackedBattle = battle;
            }

            EngagementResultForFleetAPI winner = result.getWinnerResult();
            EngagementResultForFleetAPI loser = result.getLoserResult();
            EngagementResultForFleetAPI playerRes = null;
            EngagementResultForFleetAPI enemyRes = null;
            if (winner != null && (winner.isPlayer() || battle.isPlayerSide(winner))) {
                playerRes = winner;
                enemyRes = loser;
            } else if (loser != null && (loser.isPlayer() || battle.isPlayerSide(loser))) {
                playerRes = loser;
                enemyRes = winner;
            }

            if (hasDeployedOraHull(playerRes)) {
                trackedDeployedOra = true;
            }

            if (enemyRes != null) {
                Set<FleetMemberAPI> roundLosses = new HashSet<FleetMemberAPI>();
                addUniqueMembers(roundLosses, enemyRes.getDestroyed());
                addUniqueMembers(roundLosses, enemyRes.getDisabled());
                CampaignFleetAPI enemyFleet = enemyRes.getFleet();
                for (FleetMemberAPI member : roundLosses) {
                    lostEnemyMembers.add(member);
                    CampaignFleetAPI src = battle.getSourceFleet(member);
                    if (src == null) {
                        src = enemyFleet;
                    }
                    if (src != null && src.getFaction() != null
                            && DIABLE_FACTION_ID.equals(src.getFaction().getId())) {
                        lostDiableMembers.add(member);
                    }
                }
            }
        }

        @Override
        public void reportBattleOccurred(CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle == null) {
                return;
            }
            boolean sameBattle = trackedBattle == battle;
            int lostEnemyFp = 0;
            int lostDiableFp = 0;
            if (sameBattle) {
                for (FleetMemberAPI m : lostEnemyMembers) {
                    lostEnemyFp += Math.max(0, m.getFleetPointCost());
                }
                for (FleetMemberAPI m : lostDiableMembers) {
                    lostDiableFp += Math.max(0, m.getFleetPointCost());
                }
            }
            boolean deployedOra = sameBattle && trackedDeployedOra;
            if (sameBattle) {
                clearTracked();
            }
            if (!battle.isPlayerInvolved() || primaryWinner == null) {
                return;
            }
            if (!battle.isOnPlayerSide(primaryWinner)) {
                return;
            }
            evaluateBattleUnlocks(battle, deployedOra, lostEnemyFp, lostDiableFp);
        }

        @Override
        public void reportBattleFinished(CampaignFleetAPI primaryWinner, BattleAPI battle) {
            if (battle != null && trackedBattle == battle) {
                clearTracked();
            }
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
        if (variant == null || variant.getHullSpec() == null) {
            return false;
        }
        String baseId = variant.getHullSpec().getBaseHullId();
        if (baseId != null && baseId.startsWith(ORA_HULL_PREFIX)) {
            return true;
        }
        String hullId = variant.getHullSpec().getHullId();
        return hullId != null && hullId.startsWith(ORA_HULL_PREFIX);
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
