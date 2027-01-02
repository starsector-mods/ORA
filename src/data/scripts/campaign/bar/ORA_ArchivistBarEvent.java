package data.scripts.campaign.bar;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarEvent;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.BarEventManager;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.BaseBarEventCreator;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.BaseBarEventWithPerson;
import com.fs.starfarer.api.impl.campaign.rulecmd.AddRemoveCommodity;
import com.fs.starfarer.api.util.Misc;
import data.scripts.campaign.ORA_People;
import java.awt.Color;
import java.util.Map;

/**
 * Atmospheric ORA bar event: an Alliance quartermaster/archivist rotating from Devaney Station's
 * ordnance vaults offers a discounted crate of refurbished ORA weapons or fighter LPCs,
 * scaling its price with player standing and reinforcing ORA's conservation ethos.
 */
public class ORA_ArchivistBarEvent extends BaseBarEventWithPerson {

    private static final String ORA_FACTION_ID = "ORA";

    private static final String[] OFFER_IDS = {
        "ora_eschewal",
        "ora_litany",
        "ora_prayer",
        "ora_wisdom_wing"
    };
    private static final String[] OFFER_NAMES = {
        "Eschewal Projectors",
        "Litany Throwers",
        "Prayer Senders",
        "Wisdom Interceptor LPCs"
    };
    private static final int[] OFFER_COUNTS = { 2, 3, 2, 2 };
    private static final int[] OFFER_BASE_PRICES = { 14000, 10500, 13000, 12000 };
    private static final boolean[] OFFER_IS_WING = { false, false, false, true };

    private int offerIndex = 0;
    private int finalPrice = 12000;
    private boolean askedArchive = false;

    public enum OptionId {
        INIT,
        ASK_ARCHIVE,
        BUY,
        LEAVE
    }

    public static class Creator extends BaseBarEventCreator {
        @Override
        public PortsideBarEvent createBarEvent() {
            return new ORA_ArchivistBarEvent();
        }

        @Override
        public String getBarEventId() {
            return "ora_archivist_bar_event";
        }

        @Override
        public float getBarEventFrequencyWeight() {
            return 9f;
        }

        @Override
        public float getBarEventActiveDuration() {
            return 25f + (float) Math.random() * 10f;
        }

        @Override
        public float getBarEventTimeoutDuration() {
            return 30f + (float) Math.random() * 15f;
        }

        @Override
        public float getBarEventAcceptedTimeoutDuration() {
            return 75f + (float) Math.random() * 30f;
        }
    }

    public ORA_ArchivistBarEvent() {
        super();
    }

    @Override
    public String getBarEventId() {
        return "ora_archivist_bar_event";
    }

    @Override
    public boolean shouldShowAtMarket(MarketAPI market) {
        if (!super.shouldShowAtMarket(market)) {
            return false;
        }
        if (market == null || market.isHidden() || market.isPlayerOwned()) {
            return false;
        }
        if (!ORA_FACTION_ID.equals(market.getFactionId())) {
            return false;
        }
        FactionAPI ora = Global.getSector().getFaction(ORA_FACTION_ID);
        return ora != null && ora.isAtWorst(Factions.PLAYER, RepLevel.NEUTRAL);
    }

    @Override
    protected String getPersonFaction() {
        return ORA_FACTION_ID;
    }

    @Override
    protected String getPersonRank() {
        return Ranks.SPACE_LIEUTENANT;
    }

    @Override
    protected String getPersonPost() {
        return Ranks.POST_SUPPLY_OFFICER;
    }

    @Override
    protected void regen(MarketAPI market) {
        if (this.market == market) {
            return;
        }
        super.regen(market);
        offerIndex = random.nextInt(OFFER_IDS.length);
        finalPrice = computeDiscountedPrice(OFFER_BASE_PRICES[offerIndex]);
    }

    private static int computeDiscountedPrice(int basePrice) {
        FactionAPI ora = Global.getSector().getFaction(ORA_FACTION_ID);
        float mult = 0.95f;
        if (ora != null) {
            RepLevel level = ora.getRelationshipLevel(Factions.PLAYER);
            if (level == RepLevel.COOPERATIVE) {
                mult = 0.70f;
            } else if (level == RepLevel.FRIENDLY) {
                mult = 0.78f;
            } else if (level == RepLevel.WELCOMING) {
                mult = 0.85f;
            } else if (level == RepLevel.FAVORABLE) {
                mult = 0.90f;
            }
        }
        int raw = Math.round(basePrice * mult);
        return Math.max(1000, ((raw + 250) / 500) * 500);
    }

    @Override
    public void addPromptAndOption(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.addPromptAndOption(dialog, memoryMap);
        regen(dialog.getInteractionTarget().getMarket());

        TextPanelAPI text = dialog.getTextPanel();
        String hubBadge = ORA_People.isStoryModeAvailable() ? "Devaney Station" : "Alliance Directorate";
        String optLabel = ORA_People.isStoryModeAvailable()
                ? "Ask the Devaney ordnance archivist about the surplus manifest"
                : "Ask the Alliance ordnance archivist about the surplus manifest";
        text.addPara("Near the cargo-bay viewing glass, a brisk Alliance quartermaster wearing a "
                + hubBadge + " archive badge is checking seal codes on a heavy crate manifest.");

        dialog.getOptionPanel().addOption(optLabel, this);
    }

    @Override
    public void init(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.init(dialog, memoryMap);
        done = false;
        noContinue = false;
        askedArchive = false;
        regen(dialog.getInteractionTarget().getMarket());
        finalPrice = computeDiscountedPrice(OFFER_BASE_PRICES[offerIndex]);

        dialog.getVisualPanel().showPersonInfo(person, true);
        optionSelected(null, OptionId.INIT);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (!(optionData instanceof OptionId)) {
            return;
        }
        OptionId option = (OptionId) optionData;

        OptionPanelAPI options = dialog.getOptionPanel();
        TextPanelAPI text = dialog.getTextPanel();
        options.clearOptions();

        CargoAPI cargo = Global.getSector().getPlayerFleet() != null
                ? Global.getSector().getPlayerFleet().getCargo()
                : null;
        Color hl = Misc.getHighlightColor();

        String itemId = OFFER_IDS[offerIndex];
        String itemName = OFFER_NAMES[offerIndex];
        int count = OFFER_COUNTS[offerIndex];
        boolean isWing = OFFER_IS_WING[offerIndex];

        switch (option) {
            case INIT: {
                String vaultName = ORA_People.isStoryModeAvailable()
                        ? "Devaney Trade Hub's conservation vaults"
                        : "the Alliance's conservation vaults";
                text.addPara("The officer taps " + getHisOrHer() + " slate and offers a crisp nod. "
                        + "\"Captain. Rotating out from " + vaultName + " with an "
                        + "over-quota lot. Nothing in the Alliance gets scrapped while its containment coils "
                        + "still hold spec—we rebuild, re-certify, and rotate surplus ordnance to captains "
                        + "who keep the Outer Rim lanes clear.\"");

                text.addPara("\"Right now I have a sealed locker of " + count + " refurbished " + itemName
                        + " cleared for release at " + Misc.getDGSCredits(finalPrice)
                        + "—scaled for your standing with the Alliance. Interested?\"",
                        hl, count + " refurbished " + itemName, Misc.getDGSCredits(finalPrice));

                addMainOptions(options, cargo, count, itemName);
                break;
            }
            case ASK_ARCHIVE: {
                askedArchive = true;
                if (ORA_People.isStoryModeAvailable()) {
                    text.addPara("\"When the Haven Fleet anchored over Poincaré, half our foundries were "
                            + "radiation-scarred relics,\" the archivist explains with quiet pride. \"We learned "
                            + "conservation before expansion. Every Third Assembly pattern—blasters, missile pods, "
                            + "interceptor frames—is stripped, logged, and re-machined at Devaney so nothing useful "
                            + "is ever lost to another Collapse. Moving surplus crates to dependable captains "
                            + "keeps the vaults turning and the pirates honest.\"");
                } else {
                    text.addPara("\"Half the foundries our ancestors inherited after the Collapse were "
                            + "radiation-scarred relics,\" the archivist explains with quiet pride. \"We learned "
                            + "conservation before expansion. Every Third Assembly pattern—blasters, missile pods, "
                            + "interceptor frames—is stripped, logged, and re-machined in our sector vaults so "
                            + "nothing useful is ever lost to another dark age. Moving surplus crates to dependable "
                            + "captains keeps the lines turning and the pirates honest.\"");
                }

                addMainOptions(options, cargo, count, itemName);
                break;
            }
            case BUY: {
                if (cargo != null && cargo.getCredits().get() >= finalPrice) {
                    cargo.getCredits().subtract(finalPrice);
                    AddRemoveCommodity.addCreditsLossText(finalPrice, text);
                    if (isWing) {
                        cargo.addFighters(itemId, count);
                        AddRemoveCommodity.addFighterGainText(itemId, count, text);
                    } else {
                        cargo.addWeapons(itemId, count);
                        AddRemoveCommodity.addWeaponGainText(itemId, count, text);
                    }
                    Misc.adjustRep(0.02f, RepLevel.COOPERATIVE, ORA_FACTION_ID,
                            0.05f, RepLevel.COOPERATIVE, person, text);
                }

                String specSource = ORA_People.isStoryModeAvailable() ? "Devaney" : "Alliance";
                text.addPara("The quartermaster thumbs the release seal and dispatches a loader drone "
                        + "toward your berth. \"Tested to " + specSource + " tolerances and signed off. Put those "
                        + itemName + " to steadier use than a vault shelf ever could, Captain.\"");

                BarEventManager.getInstance().notifyWasInteractedWith(this);
                options.addOption("Return to the bar", OptionId.LEAVE);
                break;
            }
            case LEAVE: {
                noContinue = true;
                done = true;
                break;
            }
        }
    }

    private void addMainOptions(OptionPanelAPI options, CargoAPI cargo, int count, String itemName) {
        options.addOption("Purchase the crate (" + count + "x " + itemName + ") for "
                + Misc.getDGSCredits(finalPrice), OptionId.BUY);
        if (cargo == null || cargo.getCredits().get() < finalPrice) {
            options.setEnabled(OptionId.BUY, false);
            options.setTooltip(OptionId.BUY, "Requires " + Misc.getDGSCredits(finalPrice) + ".");
        }
        if (!askedArchive) {
            String archivePrompt = ORA_People.isStoryModeAvailable()
                    ? "Ask about Devaney Station's conservation vaults"
                    : "Ask about the Alliance's conservation vaults";
            options.addOption(archivePrompt, OptionId.ASK_ARCHIVE);
        }
        options.addOption("Decline politely and return to the bar", OptionId.LEAVE);
    }
}
