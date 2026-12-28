package data.scripts.campaign;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CommDirectoryAPI;
import com.fs.starfarer.api.campaign.PersonImportance;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.CommMessageAPI.MessageClickAction;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.FullName.Gender;
import com.fs.starfarer.api.characters.ImportantPeopleAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.impl.campaign.ids.Sounds;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.ids.Voices;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.econ.ORA_ReconstructionEvacuation;
import data.scripts.campaign.econ.ORA_SporeShipTerraforming;

/**
 * Registers persistent named ORA campaign VIP contacts in ImportantPeople,
 * safely backfills custom ORA market conditions on existing saves,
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

    private ORA_People() {
    }

    public static PersonAPI getPerson(String id) {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getImportantPeople() == null) {
            return null;
        }
        return sector.getImportantPeople().getPerson(id);
    }

    /**
     * Idempotently ensures all named ORA VIP contacts exist in ImportantPeople and their
     * home market comm directories. Safe for both new games, existing saves, and
     * Nexerelin random-sector games (no-ops cleanly if Corvus markets do not exist).
     */
    public static void ensurePeopleCreated() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getEconomy() == null || sector.getImportantPeople() == null) {
            return;
        }
        ImportantPeopleAPI ip = sector.getImportantPeople();

        ensureDirectorKestrel(sector, ip);
        ensureStewardVale(sector, ip);
        ensureSeraMarlow(sector, ip);
    }

    private static void ensureDirectorKestrel(SectorAPI sector, ImportantPeopleAPI ip) {
        MarketAPI market = getLiveMarket(sector, MARKET_POINCARE);
        if (market == null) {
            return;
        }
        PersonAPI person = ip.getPerson(DIRECTOR_KESTREL);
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
            person.setPortraitSprite("graphics/ORA/portraits/ora_female2.png");
            person.addTag(Tags.CONTACT_TRADE);
            person.addTag(Tags.CONTACT_MILITARY);
            person.getStats().setSkillLevel(Skills.INDUSTRIAL_PLANNING, 1);
            person.getStats().setSkillLevel(Skills.HYPERCOGNITION, 1);
            ip.addPerson(person);
        }
        attachToMarketCommDirectory(person, market, 1);
    }

    private static void ensureStewardVale(SectorAPI sector, ImportantPeopleAPI ip) {
        MarketAPI market = getLiveMarket(sector, MARKET_MARBLE);
        if (market == null) {
            return;
        }
        PersonAPI person = ip.getPerson(STEWARD_VALE);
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
            person.setPortraitSprite("graphics/ORA/portraits/ora_male3.png");
            person.addTag(Tags.CONTACT_SCIENCE);
            person.addTag(Tags.CONTACT_MILITARY);
            person.getStats().setSkillLevel(Skills.ELECTRONIC_WARFARE, 1);
            ip.addPerson(person);
        }
        attachToMarketCommDirectory(person, market, 1);
    }

    private static void ensureSeraMarlow(SectorAPI sector, ImportantPeopleAPI ip) {
        MarketAPI market = getLiveMarket(sector, MARKET_SATIATE);
        if (market == null) {
            return;
        }
        PersonAPI person = ip.getPerson(MARLOW_TWINS);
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
        }
        attachToMarketCommDirectory(person, market, 1);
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

    /**
     * Retroactively attaches ORA lore market conditions on existing saves (safe no-op if
     * already present, decivilized, or absent in Nexerelin random-sector games).
     */
    public static void ensureMarketConditionsAttached() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getEconomy() == null) {
            return;
        }

        MarketAPI marble = getLiveMarket(sector, MARKET_MARBLE);
        if (marble != null && !marble.hasCondition(ORA_SporeShipTerraforming.CONDITION_ID)) {
            marble.addCondition(ORA_SporeShipTerraforming.CONDITION_ID);
        }

        MarketAPI camillia = getLiveMarket(sector, MARKET_CAMILLIA);
        if (camillia != null
                && ORA_FACTION_ID.equals(camillia.getFactionId())
                && !camillia.hasCondition(ORA_ReconstructionEvacuation.CONDITION_ID)) {
            camillia.addCondition(ORA_ReconstructionEvacuation.CONDITION_ID);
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
        MemoryAPI sectorMem = sector.getMemoryWithoutUpdate();
        if (sectorMem.getBoolean(BOUNTY_KESTREL_INTRO_KEY)) {
            return true;
        }
        boolean completedShuffle = sectorMem.getBoolean(BOUNTY_SHUFFLE_SUCCEEDED);
        boolean completedMalachite = sectorMem.getBoolean(BOUNTY_MALACHITE_SUCCEEDED);
        if (!completedShuffle && !completedMalachite) {
            return false;
        }

        ensurePeopleCreated();
        PersonAPI kestrel = getPerson(DIRECTOR_KESTREL);
        MarketAPI poincare = getLiveMarket(sector, MARKET_POINCARE);
        if (kestrel == null || poincare == null) {
            sectorMem.set(BOUNTY_KESTREL_INTRO_KEY, true);
            return true;
        }

        sectorMem.set(BOUNTY_KESTREL_INTRO_KEY, true);
        sector.getPlayerMemoryWithoutUpdate().set(KESTREL_BOUNTY_VOUCHED_KEY, true);

        if (!ContactIntel.playerHasIntelItemForContact(kestrel)) {
            // Pass probability > 1f so slight negative rel cannot cause random roll failure
            ContactIntel.addPotentialContact(10f, kestrel, poincare, null);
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
        ensurePeopleCreated();
        PersonAPI person = getPerson(personId);
        if (person == null) {
            return;
        }
        MarketAPI market = person.getMarket() != null ? person.getMarket() : fallbackMarket;
        if (market == null || market.hasCondition(Conditions.DECIVILIZED)) {
            return;
        }
        if (!ContactIntel.playerHasIntelItemForContact(person)) {
            ContactIntel.addPotentialContact(10f, person, market, text);
        }
    }

    public static MarketAPI getLiveMarket(SectorAPI sector, String marketId) {
        if (sector == null || sector.getEconomy() == null || marketId == null) {
            return null;
        }
        MarketAPI market = sector.getEconomy().getMarket(marketId);
        if (market == null || market.hasCondition(Conditions.DECIVILIZED)) {
            return null;
        }
        return market;
    }
}
