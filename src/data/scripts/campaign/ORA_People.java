package data.scripts.campaign;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CommDirectoryAPI;
import com.fs.starfarer.api.campaign.PersonImportance;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.FullName.Gender;
import com.fs.starfarer.api.characters.ImportantPeopleAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Voices;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel.ContactState;
import com.fs.starfarer.api.util.Misc;
import data.scripts.ORA_NexIntegration;
import data.scripts.campaign.econ.ORA_ReconstructionEvacuation;
import data.scripts.campaign.econ.ORA_SporeShipTerraforming;

/**
 * Registers persistent named ORA campaign VIP contacts in ImportantPeople,
 * safely backfills custom ORA market conditions on existing saves,
 * resolves dynamic markets in both Corvus and Nexerelin Random Sector modes,
 * and handles MagicBounty-to-contact handshakes.
 */
public final class ORA_People {

    public static final String ORA_FACTION_ID = "ORA";

    public static final String DIRECTOR_KESTREL = "ora_director_kestrel";
    public static final String STEWARD_VALE = "ora_steward_soren";
    public static final String MARLOW_TWINS = "ora_marlow_twins";

    public static final String MARKET_POINCARE = "ora_poincare";
    public static final String MARKET_MARBLE = "ora_marble";
    public static final String MARKET_CAMILLIA = "ora_camillia";
    public static final String MARKET_SATIATE = "joy_satiate";
    public static final String MARKET_LUMEN = "ora_lumenStation";
    public static final String MARKET_THREE_BODIES = "ora_3bodies";

    private static final String BOUNTY_SHUFFLE_SUCCEEDED = "$ora_bounty_shuffle_done_succeeded";
    private static final String BOUNTY_MALACHITE_SUCCEEDED = "$ora_bounty_malachite_done_succeeded";
    private static final String BOUNTY_KESTREL_INTRO_KEY = "$ora_bounty_kestrel_intro";
    public static final String KESTREL_BOUNTY_VOUCHED_KEY = "$ora_kestrel_bounty_vouched";
    public static final String STORY_MODE_MEM_KEY = "$ora_story_mode_enabled";
    public static final String HARMONIC_ECHO_COMPLETED_KEY = "$ora_harmonic_echo_completed";

    private ORA_People() {
    }

    /**
     * Returns true when Corvus-anchored ORA story content (VIP contacts, The Harmonic Echo,
     * story MagicBounties, and Corvus-specific bar hooks) should be active.
     * Disabled in Nexerelin Random Sector mode.
     */
    public static boolean isStoryModeAvailable() {
        if (!Global.getSettings().getModManager().isModEnabled("nexerelin")) {
            return true;
        }
        return ORA_NexIntegration.isCorvusMode();
    }

    /**
     * Synchronizes {@link #STORY_MODE_MEM_KEY} on sector memory so MagicBounties can
     * cleanly gate Corvus-only contracts via {@code trigger_memKeys_all}.
     */
    public static void syncStoryModeFlag() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getMemoryWithoutUpdate() == null) {
            return;
        }
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        if (isStoryModeAvailable()) {
            sectorMem.set(STORY_MODE_MEM_KEY, true);
        } else {
            sectorMem.unset(STORY_MODE_MEM_KEY);
        }
    }

    public static PersonAPI getPerson(String id) {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getImportantPeople() == null) {
            return null;
        }
        return sector.getImportantPeople().getPerson(id);
    }

    /**
     * Idempotently ensures all 3 named ORA VIP contacts exist in ImportantPeople and their
     * home market comm directories across both Corvus and Nexerelin Random Sector modes.
     */
    public static void ensurePeopleCreated() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getEconomy() == null || sector.getImportantPeople() == null) {
            return;
        }
        syncStoryModeFlag();
        ImportantPeopleAPI ip = sector.getImportantPeople();
        if (!isStoryModeAvailable()) {
            // Clean up any lingering Corvus VIPs and intel left behind in pre-1.1 Random Sector saves
            detachFromMarket(ip.getPerson(DIRECTOR_KESTREL), true);
            detachFromMarket(ip.getPerson(STEWARD_VALE), true);
            detachFromMarket(ip.getPerson(MARLOW_TWINS), true);
            MemoryAPI playerMem = sector.getPlayerMemoryWithoutUpdate();
            playerMem.unset("$ora_kestrel_market_name");
            playerMem.unset("$ora_vale_market_name");
            playerMem.unset("$ora_marlow_market_name");
            return;
        }

        MarketAPI kestrelMarket = ensureDirectorKestrel(sector, ip);
        ensureStewardVale(sector, ip, kestrelMarket != null ? kestrelMarket.getId() : null);
        ensureSeraMarlow(sector, ip);
        syncVipMarketTokens(sector);
    }

    private static void detachFromMarket(PersonAPI person, boolean removeContactIntel) {
        if (person == null) {
            return;
        }
        MarketAPI currentMarket = person.getMarket();
        if (currentMarket != null) {
            if (currentMarket.getCommDirectory() != null) {
                currentMarket.getCommDirectory().removePerson(person);
            }
            currentMarket.removePerson(person);
            person.setMarket(null);
        }
        if (removeContactIntel) {
            ContactIntel.removeContact(person, null);
        }
    }

    private static MarketAPI ensureDirectorKestrel(SectorAPI sector, ImportantPeopleAPI ip) {
        MarketAPI market = getLiveMarket(sector, MARKET_POINCARE);
        if (market == null || !ORA_FACTION_ID.equals(market.getFactionId())) {
            market = findLargestLiveOraMarket(sector, null);
        }
        PersonAPI person = ip.getPerson(DIRECTOR_KESTREL);
        if (market == null) {
            detachFromMarket(person, false);
            return null;
        }
        if (person == null) {
            person = Global.getFactory().createPerson();
            person.setId(DIRECTOR_KESTREL);
            person.setFaction(ORA_FACTION_ID);
            person.setGender(Gender.FEMALE);
            person.setRankId(Ranks.SPACE_COMMANDER);
            person.setPostId(Ranks.POST_INTELLIGENCE_DIRECTOR);
            person.setImportance(PersonImportance.HIGH);
            person.getName().setFirst("Elaine");
            person.getName().setLast("Kestrel");
            person.setVoice(Voices.OFFICIAL);
            person.setPortraitSprite("graphics/ORA/portraits/ora_female1.png");
            person.addTag(Tags.CONTACT_TRADE);
            person.addTag(Tags.CONTACT_MILITARY);
            person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
            person.getStats().setSkillLevel(Skills.HYPERCOGNITION, 1);
            ip.addPerson(person);
        } else {
            if ("graphics/ORA/portraits/ora_female2.png".equals(person.getPortraitSprite())) {
                person.setPortraitSprite("graphics/ORA/portraits/ora_female1.png");
            }
            if (person.getImportance() != PersonImportance.HIGH) {
                person.setImportance(PersonImportance.HIGH);
            }
            market = relocateIfMarketLost(person, market, ORA_FACTION_ID, PersonImportance.HIGH);
        }
        attachToMarketCommDirectory(person, market, 1);
        return market;
    }

    private static void ensureStewardVale(SectorAPI sector, ImportantPeopleAPI ip, String kestrelMarketId) {
        MarketAPI market = getLiveMarket(sector, MARKET_MARBLE);
        if (market == null || !ORA_FACTION_ID.equals(market.getFactionId())) {
            market = findLargestLiveOraMarket(sector, kestrelMarketId);
            if (market == null) {
                market = findLargestLiveOraMarket(sector, null);
            }
        }
        PersonAPI person = ip.getPerson(STEWARD_VALE);
        if (market == null) {
            detachFromMarket(person, false);
            return;
        }
        if (person == null) {
            person = Global.getFactory().createPerson();
            person.setId(STEWARD_VALE);
            person.setFaction(ORA_FACTION_ID);
            person.setGender(Gender.MALE);
            person.setRankId(Ranks.CITIZEN);
            person.setPostId(Ranks.POST_ACADEMICIAN);
            person.setImportance(PersonImportance.MEDIUM);
            person.getName().setFirst("Soren");
            person.getName().setLast("Vale");
            person.setVoice(Voices.SCIENTIST);
            person.setPortraitSprite("graphics/ORA/portraits/ora_male1.png");
            person.addTag(Tags.CONTACT_SCIENCE);
            person.addTag(Tags.CONTACT_MILITARY);
            person.getStats().setSkillLevel(Skills.ELECTRONIC_WARFARE, 1);
            ip.addPerson(person);
        } else {
            if ("graphics/ORA/portraits/ora_male3.png".equals(person.getPortraitSprite())) {
                person.setPortraitSprite("graphics/ORA/portraits/ora_male1.png");
            }
            if (person.getImportance() != PersonImportance.MEDIUM) {
                person.setImportance(PersonImportance.MEDIUM);
            }
            market = relocateIfMarketLost(person, market, ORA_FACTION_ID, PersonImportance.MEDIUM);
        }
        attachToMarketCommDirectory(person, market, 1);
    }

    private static void ensureSeraMarlow(SectorAPI sector, ImportantPeopleAPI ip) {
        MarketAPI market = getLiveMarket(sector, MARKET_SATIATE);
        if (market == null || !Factions.INDEPENDENT.equals(market.getFactionId())) {
            market = findLargestLiveIndependentMarket(sector);
        }
        PersonAPI person = ip.getPerson(MARLOW_TWINS);
        if (market == null) {
            detachFromMarket(person, false);
            return;
        }
        if (person == null) {
            person = Global.getFactory().createPerson();
            person.setId(MARLOW_TWINS);
            person.setFaction(Factions.INDEPENDENT);
            person.setGender(Gender.FEMALE);
            person.setRankId(Ranks.CITIZEN);
            person.setPostId(Ranks.POST_ENTREPRENEUR);
            person.setImportance(PersonImportance.HIGH);
            person.getName().setFirst("Sera");
            person.getName().setLast("Marlow");
            person.setVoice(Voices.BUSINESS);
            person.setPortraitSprite("graphics/ORA/portraits/ora_female4.png");
            person.addTag(Tags.CONTACT_UNDERWORLD);
            person.addTag(Tags.CONTACT_TRADE);
            person.getStats().setSkillLevel(Skills.BULK_TRANSPORT, 1);
            person.getStats().setSkillLevel(Skills.NAVIGATION, 1);
            ip.addPerson(person);
        } else {
            if (person.getImportance() != PersonImportance.HIGH) {
                person.setImportance(PersonImportance.HIGH);
            }
            market = relocateIfMarketLost(person, market, Factions.INDEPENDENT, PersonImportance.HIGH);
        }
        attachToMarketCommDirectory(person, market, 1);
    }

    private static MarketAPI relocateIfMarketLost(PersonAPI person, MarketAPI fallbackMarket,
                                                  String requiredFactionId,
                                                  PersonImportance canonicalImportance) {
        MarketAPI currentMarket = person.getMarket();
        boolean lost = currentMarket == null
                || currentMarket.isHidden()
                || currentMarket.hasCondition(Conditions.DECIVILIZED)
                || !currentMarket.isInEconomy();
        boolean wrongFaction = !lost
                && requiredFactionId != null
                && !requiredFactionId.equals(currentMarket.getFactionId());
        boolean fallbackMatches = fallbackMarket != null
                && !fallbackMarket.isHidden()
                && !fallbackMarket.hasCondition(Conditions.DECIVILIZED)
                && fallbackMarket.isInEconomy()
                && (requiredFactionId == null || requiredFactionId.equals(fallbackMarket.getFactionId()));

        if (lost || (wrongFaction && fallbackMatches)) {
            if (currentMarket != null) {
                if (currentMarket.getCommDirectory() != null) {
                    currentMarket.getCommDirectory().removePerson(person);
                }
                currentMarket.removePerson(person);
            }
            ContactIntel ci = ContactIntel.getContactIntel(person);
            if (ci != null && !ci.isEnding() && !ci.isEnded() && fallbackMatches) {
                boolean notify = ci.getState() != ContactState.POTENTIAL;
                ci.relocateToMarket(fallbackMarket, notify);
                person.setImportance(canonicalImportance);
            } else {
                person.setMarket(fallbackMarket);
            }
            return fallbackMarket;
        }
        return currentMarket;
    }

    private static void attachToMarketCommDirectory(PersonAPI person, MarketAPI market, int preferredIndex) {
        if (person == null || market == null) {
            return;
        }
        if (person.getMarket() == null) {
            person.setMarket(market);
        }
        if (!market.getPeopleCopy().contains(person)) {
            market.addPerson(person);
        }
        CommDirectoryAPI comm = market.getCommDirectory();
        if (comm != null && comm.getEntryForPerson(person) == null) {
            comm.addPerson(person, preferredIndex);
        }
    }

    public static void syncVipMarketTokens(SectorAPI sector) {
        if (sector == null) {
            return;
        }
        MemoryAPI mem = sector.getPlayerMemoryWithoutUpdate();
        mem.set("$ora_kestrel_market_name", getKestrelMarketDisplayName());
        mem.set("$ora_vale_market_name", getValeMarketDisplayName());
        mem.set("$ora_marlow_market_name", getMarlowMarketDisplayName());
    }

    /**
     * Retroactively attaches ORA lore market conditions on existing saves (safe no-op if
     * already present, decivilized, or absent in Nexerelin random-sector games).
     */
    public static void ensureMarketConditionsAttached() {
        if (!isStoryModeAvailable()) {
            return;
        }
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getEconomy() == null) {
            return;
        }

        MarketAPI marble = getLiveMarket(sector, MARKET_MARBLE);
        if (marble != null && !marble.hasCondition(ORA_SporeShipTerraforming.CONDITION_ID)) {
            marble.addCondition(ORA_SporeShipTerraforming.CONDITION_ID);
            marble.reapplyConditions();
        }

        MarketAPI camillia = getLiveMarket(sector, MARKET_CAMILLIA);
        if (camillia != null
                && ORA_FACTION_ID.equals(camillia.getFactionId())
                && !camillia.hasCondition(ORA_ReconstructionEvacuation.CONDITION_ID)) {
            camillia.addCondition(ORA_ReconstructionEvacuation.CONDITION_ID);
            camillia.reapplyConditions();
            camillia.reapplyIndustries();
        }
    }

    /**
     * Checks whether the player has completed either early ORA MagicBounty and, if so,
     * introduces Director Elaine Kestrel as a potential contact once.
     * Returns true once the bounty handshake has already fired.
     */
    public static boolean checkBountyContactHandshakes() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return false;
        }
        if (!isStoryModeAvailable()) {
            return true;
        }
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        if (sectorMem.getBoolean(BOUNTY_KESTREL_INTRO_KEY)) {
            return true;
        }
        boolean completedShuffle = sectorMem.getBoolean(BOUNTY_SHUFFLE_SUCCEEDED);
        boolean completedMalachite = sectorMem.getBoolean(BOUNTY_MALACHITE_SUCCEEDED);
        if (!completedShuffle && !completedMalachite) {
            return false;
        }

        sector.getPlayerMemoryWithoutUpdate().set(KESTREL_BOUNTY_VOUCHED_KEY, true);
        ensurePeopleCreated();
        PersonAPI kestrel = getPerson(DIRECTOR_KESTREL);
        MarketAPI kestrelMarket = (kestrel != null && isValidVipMarket(kestrel.getMarket(), ORA_FACTION_ID))
                ? kestrel.getMarket()
                : findLargestLiveOraMarket(sector);
        if (kestrel == null || kestrelMarket == null) {
            return false;
        }

        sectorMem.set(BOUNTY_KESTREL_INTRO_KEY, true);

        if (!ContactIntel.playerHasIntelItemForContact(kestrel)) {
            ContactIntel.addPotentialContact(10f, kestrel, kestrelMarket, null);
        } else if (sector.getCampaignUI() != null) {
            MessageIntel msg = new MessageIntel(
                    "Director Elaine Kestrel of the Outer Rim Alliance has noted your recent bounty service.",
                    Misc.getTextColor());
            msg.setIcon(sector.getFaction(ORA_FACTION_ID).getCrest());
            msg.setSound(Sounds.REP_GAIN);
            sector.getCampaignUI().addMessage(msg, MessageClickAction.INTEL_TAB);
        }
        return true;
    }

    public static void ensureContactUnlocked(String personId, MarketAPI fallbackMarket,
                                             com.fs.starfarer.api.campaign.TextPanelAPI text) {
        if (!isStoryModeAvailable()) {
            return;
        }
        ensurePeopleCreated();
        PersonAPI person = getPerson(personId);
        if (person == null) {
            return;
        }
        MarketAPI market = isValidVipMarket(person.getMarket(), null) ? person.getMarket() : fallbackMarket;
        if (!isValidVipMarket(market, null)) {
            return;
        }
        if (!ContactIntel.playerHasIntelItemForContact(person)) {
            ContactIntel.addPotentialContact(10f, person, market, text);
        }
    }

    public static boolean isValidVipMarket(MarketAPI market, String requiredFactionId) {
        if (market == null || !market.isInEconomy() || market.isHidden()
                || market.isPlanetConditionMarketOnly()
                || market.hasCondition(Conditions.DECIVILIZED)) {
            return false;
        }
        return requiredFactionId == null || requiredFactionId.equals(market.getFactionId());
    }

    public static MarketAPI getLiveMarket(SectorAPI sector, String marketId) {
        if (sector == null || sector.getEconomy() == null || marketId == null) {
            return null;
        }
        MarketAPI market = sector.getEconomy().getMarket(marketId);
        if (market == null || !market.isInEconomy() || market.isHidden()
                || market.isPlanetConditionMarketOnly()
                || market.hasCondition(Conditions.DECIVILIZED)) {
            return null;
        }
        return market;
    }

    public static MarketAPI findLargestLiveOraMarket(SectorAPI sector) {
        return findLargestLiveOraMarket(sector, null);
    }

    public static MarketAPI findLargestLiveOraMarket(SectorAPI sector, String excludeMarketId) {
        if (sector == null || sector.getEconomy() == null) {
            return null;
        }
        MarketAPI best = null;
        int bestSize = -1;
        for (MarketAPI curr : sector.getEconomy().getMarketsCopy()) {
            if (curr == null || curr.isHidden()
                    || curr.hasCondition(Conditions.DECIVILIZED)
                    || !ORA_FACTION_ID.equals(curr.getFactionId())) {
                continue;
            }
            if (excludeMarketId != null && excludeMarketId.equals(curr.getId())) {
                continue;
            }
            if (curr.getSize() > bestSize) {
                best = curr;
                bestSize = curr.getSize();
            }
        }
        return best;
    }

    public static MarketAPI findLargestLiveIndependentMarket(SectorAPI sector) {
        if (sector == null || sector.getEconomy() == null) {
            return null;
        }
        MarketAPI bestFreePort = null;
        int bestFreePortSize = -1;
        MarketAPI bestAny = null;
        int bestAnySize = -1;
        for (MarketAPI curr : sector.getEconomy().getMarketsCopy()) {
            if (curr == null || curr.isHidden()
                    || curr.hasCondition(Conditions.DECIVILIZED)
                    || !Factions.INDEPENDENT.equals(curr.getFactionId())) {
                continue;
            }
            if (curr.isFreePort() && curr.getSize() > bestFreePortSize) {
                bestFreePort = curr;
                bestFreePortSize = curr.getSize();
            }
            if (curr.getSize() > bestAnySize) {
                bestAny = curr;
                bestAnySize = curr.getSize();
            }
        }
        return bestFreePort != null ? bestFreePort : bestAny;
    }

    /**
     * Resolves Stage 1 target market for "The Harmonic Echo":
     * Lum'en Factory in Corvus mode, or the smallest live ORA outpost in Random Sector mode.
     */
    public static MarketAPI resolveStage1Market(SectorAPI sector) {
        MarketAPI lumen = getLiveMarket(sector, MARKET_LUMEN);
        if (lumen != null && ORA_FACTION_ID.equals(lumen.getFactionId())) {
            return lumen;
        }
        if (sector == null || sector.getEconomy() == null) {
            return null;
        }
        PersonAPI kestrel = getPerson(DIRECTOR_KESTREL);
        String kestrelMarketId = (kestrel != null && kestrel.getMarket() != null)
                ? kestrel.getMarket().getId()
                : null;

        MarketAPI smallestOther = null;
        int smallestOtherSize = Integer.MAX_VALUE;
        MarketAPI smallestAny = null;
        int smallestAnySize = Integer.MAX_VALUE;

        for (MarketAPI curr : sector.getEconomy().getMarketsCopy()) {
            if (!isValidVipMarket(curr, ORA_FACTION_ID)) {
                continue;
            }
            if (curr.getSize() < smallestAnySize) {
                smallestAny = curr;
                smallestAnySize = curr.getSize();
            }
            if (kestrelMarketId == null || !kestrelMarketId.equals(curr.getId())) {
                if (curr.getSize() < smallestOtherSize) {
                    smallestOther = curr;
                    smallestOtherSize = curr.getSize();
                }
            }
        }
        return smallestOther != null ? smallestOther : smallestAny;
    }

    /**
     * Resolves Stage 2 target market for "The Harmonic Echo":
     * 3 Bodies in Corvus mode, or a ruins/techmining Independent outpost (or any distinct
     * non-ORA Independent / non-hidden market) in Random Sector mode.
     */
    public static MarketAPI resolveStage2Market(SectorAPI sector, String excludeMarketId) {
        MarketAPI threeBodies = getLiveMarket(sector, MARKET_THREE_BODIES);
        if (threeBodies != null && !threeBodies.isInvalidMissionTarget()
                && !Factions.NEUTRAL.equals(threeBodies.getFactionId())
                && !threeBodies.getId().equals(excludeMarketId)) {
            return threeBodies;
        }
        if (sector == null || sector.getEconomy() == null) {
            return null;
        }
        MarketAPI bestRuinsInd = null;
        MarketAPI bestAnyInd = null;
        MarketAPI bestAnyOther = null;

        for (MarketAPI curr : sector.getEconomy().getMarketsCopy()) {
            if (!isValidVipMarket(curr, null) || curr.isInvalidMissionTarget()
                    || Factions.NEUTRAL.equals(curr.getFactionId())
                    || curr.getContainingLocation() == null
                    || curr.getContainingLocation().isHyperspace()
                    || curr.getPlanetEntity() == null) {
                continue;
            }
            if (excludeMarketId != null && excludeMarketId.equals(curr.getId())) {
                continue;
            }
            boolean isInd = Factions.INDEPENDENT.equals(curr.getFactionId());
            boolean hasRuins = curr.hasIndustry(Industries.TECHMINING)
                    || curr.hasCondition(Conditions.RUINS_VAST)
                    || curr.hasCondition(Conditions.RUINS_EXTENSIVE)
                    || curr.hasCondition(Conditions.RUINS_WIDESPREAD)
                    || curr.hasCondition(Conditions.RUINS_SCATTERED);

            if (isInd && hasRuins) {
                if (bestRuinsInd == null || curr.getSize() < bestRuinsInd.getSize()) {
                    bestRuinsInd = curr;
                }
            } else if (isInd) {
                if (bestAnyInd == null || curr.getSize() < bestAnyInd.getSize()) {
                    bestAnyInd = curr;
                }
            } else if (!ORA_FACTION_ID.equals(curr.getFactionId())) {
                if (bestAnyOther == null || curr.getSize() < bestAnyOther.getSize()) {
                    bestAnyOther = curr;
                }
            }
        }
        if (bestRuinsInd != null) {
            return bestRuinsInd;
        }
        if (bestAnyInd != null) {
            return bestAnyInd;
        }
        return bestAnyOther;
    }

    public static String getSystemName(MarketAPI market) {
        if (market == null) {
            return "Outer Rim";
        }
        if (market.getContainingLocation() != null && market.getContainingLocation().isHyperspace()) {
            return "Hyperspace";
        }
        StarSystemAPI sys = market.getStarSystem();
        if (sys != null && sys.getBaseName() != null && !sys.getBaseName().isEmpty()) {
            return sys.getBaseName();
        }
        if (sys != null && sys.getName() != null && !sys.getName().isEmpty()) {
            return sys.getName();
        }
        return "Outer Rim";
    }

    public static String getKestrelMarketDisplayName() {
        SectorAPI sector = Global.getSector();
        PersonAPI kestrel = getPerson(DIRECTOR_KESTREL);
        MarketAPI market = kestrel != null ? kestrel.getMarket() : null;
        if (!isValidVipMarket(market, ORA_FACTION_ID)) {
            market = getLiveMarket(sector, MARKET_POINCARE);
            if (!isValidVipMarket(market, ORA_FACTION_ID)) {
                market = findLargestLiveOraMarket(sector);
            }
        }
        if (market == null) {
            return "an Outer Rim Alliance world";
        }
        if (MARKET_POINCARE.equals(market.getId())) {
            return "Poincaré / Devaney Trade Hub";
        }
        String name = market.getName();
        return (name != null && !name.isEmpty()) ? name : "an Outer Rim Alliance world";
    }

    public static String getValeMarketDisplayName() {
        SectorAPI sector = Global.getSector();
        PersonAPI vale = getPerson(STEWARD_VALE);
        MarketAPI market = vale != null ? vale.getMarket() : null;
        if (!isValidVipMarket(market, ORA_FACTION_ID)) {
            market = getLiveMarket(sector, MARKET_MARBLE);
            if (!isValidVipMarket(market, ORA_FACTION_ID)) {
                market = findLargestLiveOraMarket(sector);
            }
        }
        if (market == null) {
            return "an Outer Rim Alliance archive world";
        }
        if (MARKET_MARBLE.equals(market.getId())) {
            return "Marble / Spore-ship";
        }
        String name = market.getName();
        return (name != null && !name.isEmpty()) ? name : "an Outer Rim Alliance archive world";
    }

    public static String getMarlowMarketDisplayName() {
        SectorAPI sector = Global.getSector();
        PersonAPI marlow = getPerson(MARLOW_TWINS);
        MarketAPI market = marlow != null ? marlow.getMarket() : null;
        if (!isValidVipMarket(market, Factions.INDEPENDENT)) {
            market = getLiveMarket(sector, MARKET_SATIATE);
            if (!isValidVipMarket(market, Factions.INDEPENDENT)) {
                market = findLargestLiveIndependentMarket(sector);
            }
        }
        if (market == null) {
            return "an Independent free port";
        }
        if (MARKET_SATIATE.equals(market.getId())) {
            return "Satiate / Famine Orbital";
        }
        String name = market.getName();
        return (name != null && !name.isEmpty()) ? name : "an Independent free port";
    }
}
