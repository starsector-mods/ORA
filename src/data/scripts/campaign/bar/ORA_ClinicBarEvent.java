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
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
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
 * Atmospheric ORA bar event: an Alliance neural-clinic technician offers a quiet glimpse
 * behind the Directorate's "warmth" outreach program, displaced evacuees, and the legacy
 * of Master Diana Maal's Third Assembly monitoring hardware.
 */
public class ORA_ClinicBarEvent extends BaseBarEventWithPerson {

    private static final String ORA_FACTION_ID = "ORA";
    private static final int MIN_MARKET_SIZE = 4;
    private static final int SUPPLY_DONATION = 25;
    private static final int CREDIT_DONATION = 10000;
    private static final int VOLUNTEER_CREW_REWARD = 18;
    private static final int LEDGER_CREDITS_REWARD = 6500;
    private static final String LEDGER_SOLD_MEM_KEY = "$ora_clinic_maal_ledger_sold";

    public enum OptionId {
        INIT,
        DONATE_SUPPLIES,
        DONATE_CREDITS,
        PROBE_IMPLANTS,
        PRESS_MAAL,
        LEAVE
    }

    public static class Creator extends BaseBarEventCreator {
        @Override
        public PortsideBarEvent createBarEvent() {
            return new ORA_ClinicBarEvent();
        }

        @Override
        public String getBarEventId() {
            return "ora_clinic_bar_event";
        }

        @Override
        public float getBarEventFrequencyWeight() {
            return 8f;
        }

        @Override
        public float getBarEventActiveDuration() {
            return 25f + (float) Math.random() * 10f;
        }

        @Override
        public float getBarEventTimeoutDuration() {
            return 35f + (float) Math.random() * 15f;
        }

        @Override
        public float getBarEventAcceptedTimeoutDuration() {
            return 90f + (float) Math.random() * 30f;
        }
    }

    public ORA_ClinicBarEvent() {
        super();
    }

    @Override
    public String getBarEventId() {
        return "ora_clinic_bar_event";
    }

    @Override
    public boolean shouldShowAtMarket(MarketAPI market) {
        if (!super.shouldShowAtMarket(market)) {
            return false;
        }
        if (!ORA_People.isStoryModeAvailable()) {
            return false;
        }
        if (market == null || market.isHidden() || market.isPlayerOwned()) {
            return false;
        }
        FactionAPI ora = Global.getSector() != null ? Global.getSector().getFaction(ORA_FACTION_ID) : null;
        if (ora != null && !ora.isAtWorst(com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER, RepLevel.NEUTRAL)) {
            return false;
        }
        return ORA_FACTION_ID.equals(market.getFactionId()) && market.getSize() >= MIN_MARKET_SIZE;
    }

    @Override
    protected String getPersonFaction() {
        return ORA_FACTION_ID;
    }

    @Override
    protected String getPersonRank() {
        return Ranks.CITIZEN;
    }

    @Override
    protected String getPersonPost() {
        return Ranks.POST_MEDICAL_SUPPLIER;
    }

    @Override
    public void addPromptAndOption(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.addPromptAndOption(dialog, memoryMap);
        regen(dialog.getInteractionTarget().getMarket());

        TextPanelAPI text = dialog.getTextPanel();
        text.addPara("In a quiet booth beneath a humming botanical lamp, a tired " + getManOrWoman()
                + " wearing the pale-teal lapel pin of an Alliance Reconstruction Clinic is sorting "
                + "sealed neural-calibration wafers beside a half-cold cup of herbal infusion.");

        dialog.getOptionPanel().addOption(
                "Sit across from the Alliance clinic technician and strike up a conversation",
                this
        );
    }

    @Override
    public void init(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.init(dialog, memoryMap);
        done = false;
        noContinue = false;
        regen(dialog.getInteractionTarget().getMarket());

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

        switch (option) {
            case INIT: {
                text.addPara("The technician glances up and neatly stacks the diagnostic wafers into a slate case. "
                        + "\"Captain. Forgive the clutter—another transport of Camillian and outer-belt evacuees "
                        + "docked two shifts ago, and our outreach clinics on " + market.getName()
                        + " are running thin on sterile consumables.\"");

                text.addPara(Misc.ucFirst(getHeOrShe()) + " lowers " + getHisOrHer() + " voice slightly. "
                        + "\"The Directorate's 'Warmth' resettlement brochures look tidy from orbit, "
                        + "but down in the intake wards we patch real frostbite, rad-sickness, and—when "
                        + "the intake officers insist—baseline neural-stabilizer fittings. If your hold has "
                        + "spare supplies or credits for the refugee wards, I can vouch for your fleet with "
                        + "port administration—and half a dozen displaced dockhands are looking for honest berths.\"");

                String supLabel = "Donate " + SUPPLY_DONATION + " supplies to the refugee outreach clinic";
                options.addOption(supLabel, OptionId.DONATE_SUPPLIES);
                if (cargo == null || cargo.getSupplies() < SUPPLY_DONATION) {
                    options.setEnabled(OptionId.DONATE_SUPPLIES, false);
                    options.setTooltip(OptionId.DONATE_SUPPLIES,
                            "Requires at least " + SUPPLY_DONATION + " supplies in your fleet cargo.");
                }

                String credLabel = "Contribute " + Misc.getDGSCredits(CREDIT_DONATION)
                        + " toward clinic consumables";
                options.addOption(credLabel, OptionId.DONATE_CREDITS);
                if (cargo == null || cargo.getCredits().get() < CREDIT_DONATION) {
                    options.setEnabled(OptionId.DONATE_CREDITS, false);
                    options.setTooltip(OptionId.DONATE_CREDITS,
                            "Requires at least " + Misc.getDGSCredits(CREDIT_DONATION) + ".");
                }

                options.addOption("Ask quietly about those 'baseline neural-stabilizer' implants",
                        OptionId.PROBE_IMPLANTS);
                options.addOption("Wish " + getHimOrHer() + " luck with the intake shifts and leave",
                        OptionId.LEAVE);
                break;
            }
            case DONATE_SUPPLIES: {
                if (cargo != null && cargo.getSupplies() >= SUPPLY_DONATION) {
                    cargo.removeSupplies(SUPPLY_DONATION);
                    AddRemoveCommodity.addCommodityLossText(Commodities.SUPPLIES, SUPPLY_DONATION, text);
                    cargo.addCrew(VOLUNTEER_CREW_REWARD);
                    AddRemoveCommodity.addCommodityGainText(Commodities.CREW, VOLUNTEER_CREW_REWARD, text);
                    Misc.adjustRep(0.05f, RepLevel.COOPERATIVE, ORA_FACTION_ID,
                            0.10f, RepLevel.COOPERATIVE, person, text);
                }

                text.addPara("Relief crosses the technician's face as your quartermaster clears the transfer "
                        + "manifest. \"Clean sterile packs and field-grade filters—the ward supervisors will "
                        + "actually get an hour of sleep tonight. I've logged your contribution with the "
                        + "Reconstruction Directorate, and sent " + VOLUNTEER_CREW_REWARD
                        + " vetted evacuee technicians over to your gantry.\"", hl,
                        String.valueOf(VOLUNTEER_CREW_REWARD));

                BarEventManager.getInstance().notifyWasInteractedWith(this);
                options.addOption("Return to the bar", OptionId.LEAVE);
                break;
            }
            case DONATE_CREDITS: {
                if (cargo != null && cargo.getCredits().get() >= CREDIT_DONATION) {
                    cargo.getCredits().subtract(CREDIT_DONATION);
                    AddRemoveCommodity.addCreditsLossText(CREDIT_DONATION, text);
                    cargo.addCrew(VOLUNTEER_CREW_REWARD);
                    AddRemoveCommodity.addCommodityGainText(Commodities.CREW, VOLUNTEER_CREW_REWARD, text);
                    Misc.adjustRep(0.05f, RepLevel.COOPERATIVE, ORA_FACTION_ID,
                            0.10f, RepLevel.COOPERATIVE, person, text);
                }

                text.addPara("The technician taps the credit-chit transfer into a clinic requisition slate "
                        + "and bows " + getHisOrHer() + " head. \"More than enough to cover three bays' worth "
                        + "of clean water recyclers and trauma kits. I've filed a commendation with the local "
                        + "Council liaison, and " + VOLUNTEER_CREW_REWARD + " grateful evacuees have already "
                        + "signed onto your roster.\"", hl, String.valueOf(VOLUNTEER_CREW_REWARD));

                BarEventManager.getInstance().notifyWasInteractedWith(this);
                options.addOption("Return to the bar", OptionId.LEAVE);
                break;
            }
            case PROBE_IMPLANTS: {
                if (Global.getSector() != null) {
                    Global.getSector().getPlayerMemoryWithoutUpdate().set("$ora_heard_maal_rumors", true);
                }
                text.addPara("The technician pauses, eyes flicking toward the bar's security chime before "
                        + "returning to the matte-grey wafers on the table. \"Officially? Anti-trauma and "
                        + "spatial-orientation aids—adapted straight from the Third Assembly's old Haven Fleet "
                        + "bridge hardware.\"");

                text.addPara("\"Unofficially,\" " + getHeOrShe() + " murmurs, \"every command console on the "
                        + "original Enlightenment carried a behavior-monitoring chip built to keep Toban crews "
                        + "clear-headed against whatever they called the Great Enemy. The Council swears Master "
                        + "Diana Maal's stasis chamber is sealed and silent. Yet half our senior clinic nurses "
                        + "quietly log identical auditory harmonics during firmware resets—same steady cadence, "
                        + "telling frightened refugees to endure and rebuild.\"");

                text.addPara("\"If anyone outside the clinics asks uncomfortable questions about it, it's "
                        + "Director Elaine Kestrel at " + ORA_People.getKestrelMarketDisplayName()
                        + " on the administrative side—or Archivist Soren Vale over on "
                        + ORA_People.getValeMarketDisplayName() + " if you want someone who actually remembers "
                        + "what the Third Assembly originally swore to.\"");

                boolean alreadySold = Global.getSector() != null
                        && Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(LEDGER_SOLD_MEM_KEY);
                if (!alreadySold) {
                    options.addOption("Buy " + getHimOrHer() + " a fresh drink and ask if any unredacted salvage "
                            + "logs survived the Haven archives", OptionId.PRESS_MAAL);
                }
                options.addOption("Thank " + getHimOrHer() + " for the candor and step away", OptionId.LEAVE);
                break;
            }
            case PRESS_MAAL: {
                boolean alreadySold = Global.getSector() != null
                        && Global.getSector().getPlayerMemoryWithoutUpdate().getBoolean(LEDGER_SOLD_MEM_KEY);
                if (!alreadySold) {
                    if (Global.getSector() != null) {
                        Global.getSector().getPlayerMemoryWithoutUpdate().set(LEDGER_SOLD_MEM_KEY, true);
                    }
                    if (cargo != null) {
                        int drinkCost = Math.min(100, Math.max(0, (int) cargo.getCredits().get()));
                        if (drinkCost > 0) {
                            cargo.getCredits().subtract(drinkCost);
                            AddRemoveCommodity.addCreditsLossText(drinkCost, text);
                        }
                        cargo.getCredits().add(LEDGER_CREDITS_REWARD);
                        AddRemoveCommodity.addCreditsGainText(LEDGER_CREDITS_REWARD, text);
                    }
                    Misc.adjustRep(-0.01f, RepLevel.HOSTILE, ORA_FACTION_ID,
                            0.05f, RepLevel.COOPERATIVE, person, text);
                }

                text.addPara("A dry smile touches the technician's lips. \"You ask dangerous questions cleanly, "
                        + "Captain. The Directorate flags anyone poking around Third Assembly telemetry, so "
                        + "don't expect the harbor master to applaud—but Sera Marlow's Casaba Syndicate "
                        + "brokers out of " + ORA_People.getMarlowMarketDisplayName()
                        + " pay absurdly well for unredacted diagnostic keys from our decommissioned "
                        + "monitoring rigs.\"");

                text.addPara(Misc.ucFirst(getHeOrShe()) + " slides a scrubbed data-shard across the table. "
                        + "By the time you leave the bar, a local collector has already wired "
                        + Misc.getDGSCredits(LEDGER_CREDITS_REWARD) + " for the calibration tables.",
                        hl, Misc.getDGSCredits(LEDGER_CREDITS_REWARD));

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
}
