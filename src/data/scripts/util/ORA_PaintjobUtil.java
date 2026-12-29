package data.scripts.util;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.util.Misc;
import java.util.Map;
import java.util.Set;
import org.apache.log4j.Logger;
import org.magiclib.paintjobs.MagicPaintjobHullMod;
import org.magiclib.paintjobs.MagicPaintjobManager;
import org.magiclib.paintjobs.MagicPaintjobSpec;

/**
 * ORA MagicPaintjobs utilities: progression-gated livery unlocks and
 * deleted-paintjob cleanup strictly scoped to ORA paintjobs and ORA hulls.
 */
public final class ORA_PaintjobUtil {

    public static final String ORA_FACTION_ID = "ORA";
    public static final String FAMILY_IMPERIAL = "Imperial";
    public static final String FAMILY_EQUINOX_EMBER = "EquinoxEmber";
    public static final String FAMILY_RED_FRACTAL = "RedFractal";
    public static final String FAMILY_CRIMSON_OBSIDIAN = "CrimsonObsidian";
    public static final String FAMILY_BOREAL_FROST = "BorealFrost";
    public static final String FAMILY_VERNAL_BLOOM = "VernalBloom";

    private static final String BOUNTY_SHUFFLE_SUCCEEDED_KEY = "$ora_bounty_shuffle_done_succeeded";
    private static final String BOUNTY_MALACHITE_SUCCEEDED_KEY = "$ora_bounty_malachite_done_succeeded";
    private static final String BOUNTY_ASSEMBLY_SUCCEEDED_KEY = "$ora_bounty_assembly_done_succeeded";
    private static final String QUEST_STAGE_KEY = "$ora_quest_stage";
    private static final String QUEST_STAGE_DONE = "DONE";
    private static final String SIGNED_ACCORD_KEY = "$ora_signedAccord";
    private static final String DEFEATED_EXPEDITION_KEY = "$ora_defeatedExpedition";

    private static final String ORA_PAINTJOB_PREFIX = "ORA_";
    private static final String ORA_HULL_PREFIX = "ora_";
    private static final Logger LOG = Global.getLogger(ORA_PaintjobUtil.class);

    private ORA_PaintjobUtil() {
    }

    /**
     * Checks all 6 ORA progression paintjob conditions and unlocks any earned families
     * (idempotent and safe for retroactive save backfill).
     * Returns true once all 6 progression families have been earned and unlocked.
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
        boolean earnedBoreal = QUEST_STAGE_DONE.equals(playerMem.getString(QUEST_STAGE_KEY));
        boolean earnedVernal = playerMem.getBoolean(SIGNED_ACCORD_KEY)
                || playerMem.getBoolean(DEFEATED_EXPEDITION_KEY)
                || (ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.COOPERATIVE));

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

        return earnedImperial && earnedEquinox && earnedRedFractal
                && earnedCrimson && earnedBoreal && earnedVernal;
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
