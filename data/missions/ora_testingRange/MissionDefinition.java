package data.missions.ora_testingRange;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Personalities;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import com.fs.starfarer.api.mission.FleetSide;
import com.fs.starfarer.api.mission.MissionDefinitionAPI;
import com.fs.starfarer.api.mission.MissionDefinitionPlugin;

public class MissionDefinition implements MissionDefinitionPlugin {

    private static final String PLAYER_FLAGSHIP = "ora_enlightenment_artillery";

    private static final String[] PLAYER_CAPITALS = {
        "ora_discernment_combat"
    };

    private static final String[] PLAYER_CRUISERS = {
        "ora_beatitude_artillery",
        "ora_revelation_artillery",
        "ora_revelation_pulse",
        "ora_revelation_miner",
        "ora_elevation_blaster",
        "ora_felicity_support"
    };

    private static final String[] PLAYER_DESTROYERS = {
        "ora_harmony_blaster",
        "ora_grace_pulse",
        "ora_sanctuary_blaster",
        "ora_sanctuary_support",
        "ora_communion_support"
    };

    private static final String[] PLAYER_FRIGATES = {
        "ora_ascension_combat",
        "ora_mirth_blaster",
        "ora_bliss_pulse"
    };

    private static final String[] ENEMY_SPARRING_FLEET = {
        "onslaught_Standard",
        "dominator_Assault",
        "eagle_Balanced",
        "eagle_Assault",
        "hammerhead_Balanced",
        "enforcer_Assault",
        "condor_Support",
        "condor_Support",
        "omen_PD",
        "lasher_CS"
    };

    @Override
    public void defineMission(MissionDefinitionAPI api) {
        api.initFleet(FleetSide.PLAYER, "ANS", FleetGoal.ATTACK, false);
        api.initFleet(FleetSide.ENEMY, "HSS", FleetGoal.ATTACK, true);

        api.setFleetTagline(FleetSide.PLAYER, "Testing grounds");
        api.setFleetTagline(FleetSide.ENEMY, "Targets");

        api.addBriefingItem("Evaluate ORA ship systems, weapon loadouts, and broadside handling.");
        api.addBriefingItem("Full playable Alliance Navy hull roster available for deployment.");

        addShip(api, FleetSide.PLAYER, PLAYER_FLAGSHIP, true);
        addShipList(api, FleetSide.PLAYER, PLAYER_CAPITALS);
        addShipList(api, FleetSide.PLAYER, PLAYER_CRUISERS);
        addShipList(api, FleetSide.PLAYER, PLAYER_DESTROYERS);
        addShipList(api, FleetSide.PLAYER, PLAYER_FRIGATES);

        addShipList(api, FleetSide.ENEMY, ENEMY_SPARRING_FLEET);

        float width = 15000f;
        float height = 11000f;
        api.initMap(-width / 2f, width / 2f, -height / 2f, height / 2f);

        float minX = -width / 2f;
        float minY = -height / 2f;

        float[][] nebulae = {
            {-4200f,  2600f, 520f},
            {-1800f, -2900f, 440f},
            {  600f,  3100f, 380f},
            { 2900f, -2400f, 560f},
            { 4800f,  1900f, 420f},
            {-5100f, -1500f, 360f},
            {  200f, -3800f, 480f}
        };
        for (float[] neb : nebulae) {
            api.addNebula(neb[0], neb[1], neb[2]);
        }

        api.addObjective(minX + width * 0.7f, minY + height * 0.25f, "sensor_array");
        api.addObjective(minX + width * 0.8f, minY + height * 0.75f, "nav_buoy");
        api.addObjective(minX + width * 0.2f, minY + height * 0.25f, "nav_buoy");
    }

    private static void addShip(MissionDefinitionAPI api, FleetSide side, String variantId, boolean isFlagship) {
        if (variantId == null || Global.getSettings().getVariant(variantId) == null) {
            return;
        }
        FleetMemberAPI member = api.addToFleet(side, variantId, FleetMemberType.SHIP, isFlagship);
        assignTestingOfficer(side, variantId, member);
    }

    private static void addShipList(MissionDefinitionAPI api, FleetSide side, String[] variantIds) {
        if (variantIds == null) {
            return;
        }
        for (int i = 0; i < variantIds.length; i++) {
            addShip(api, side, variantIds[i], false);
        }
    }

    private static void assignTestingOfficer(FleetSide side, String variantId, FleetMemberAPI member) {
        if (member == null || variantId == null) {
            return;
        }
        PersonAPI officer = null;
        if (side == FleetSide.PLAYER) {
            if ("ora_enlightenment_artillery".equals(variantId)) {
                officer = createOfficer(
                    "Sera", "Vane", FullName.Gender.FEMALE,
                    "graphics/ORA/portraits/ora_female1.png",
                    Personalities.STEADY, 6,
                    new String[] {
                        Skills.HELMSMANSHIP,
                        Skills.ORDNANCE_EXPERTISE,
                        Skills.FIELD_MODULATION,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.GUNNERY_IMPLANTS,
                        Skills.TARGET_ANALYSIS
                    },
                    new int[] {2, 2, 1, 1, 1, 1}
                );
            } else if ("ora_discernment_combat".equals(variantId)) {
                officer = createOfficer(
                    "Orin", "Kael", FullName.Gender.MALE,
                    "graphics/ORA/portraits/ora_male1.png",
                    Personalities.STEADY, 5,
                    new String[] {
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.FIELD_MODULATION,
                        Skills.HELMSMANSHIP,
                        Skills.POINT_DEFENSE,
                        Skills.MISSILE_SPECIALIZATION
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("ora_beatitude_artillery".equals(variantId)) {
                officer = createOfficer(
                    "Lyra", "Dorn", FullName.Gender.FEMALE,
                    "graphics/ORA/portraits/ora_female2.png",
                    Personalities.STEADY, 5,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.HELMSMANSHIP,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.ORDNANCE_EXPERTISE,
                        Skills.GUNNERY_IMPLANTS
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("ora_revelation_artillery".equals(variantId)) {
                officer = createOfficer(
                    "Taren", "Mire", FullName.Gender.MALE,
                    "graphics/ORA/portraits/ora_male2.png",
                    Personalities.STEADY, 5,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.ORDNANCE_EXPERTISE,
                        Skills.HELMSMANSHIP,
                        Skills.GUNNERY_IMPLANTS
                    },
                    new int[] {1, 2, 1, 1, 1}
                );
            } else if ("ora_revelation_pulse".equals(variantId)) {
                officer = createOfficer(
                    "Nadia", "Kestrel", FullName.Gender.FEMALE,
                    "graphics/ORA/portraits/ora_female3.png",
                    Personalities.AGGRESSIVE, 5,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.ENERGY_WEAPON_MASTERY,
                        Skills.HELMSMANSHIP,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {1, 1, 2, 1, 1}
                );
            } else if ("ora_harmony_blaster".equals(variantId)) {
                officer = createOfficer(
                    "Darian", "Sol", FullName.Gender.MALE,
                    "graphics/ORA/portraits/ora_male3.png",
                    Personalities.AGGRESSIVE, 4,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.ENERGY_WEAPON_MASTERY,
                        Skills.HELMSMANSHIP
                    },
                    new int[] {1, 1, 2, 1}
                );
            } else if ("ora_sanctuary_blaster".equals(variantId)) {
                officer = createOfficer(
                    "Elara", "Senn", FullName.Gender.FEMALE,
                    "graphics/ORA/portraits/ora_female4.png",
                    Personalities.STEADY, 4,
                    new String[] {
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.FIELD_MODULATION,
                        Skills.GUNNERY_IMPLANTS,
                        Skills.POINT_DEFENSE
                    },
                    new int[] {2, 1, 1, 1}
                );
            } else if ("ora_mirth_blaster".equals(variantId)) {
                officer = createOfficer(
                    "Kellen", "Voss", FullName.Gender.MALE,
                    "graphics/ORA/portraits/ora_male4.png",
                    Personalities.RECKLESS, 4,
                    new String[] {
                        Skills.HELMSMANSHIP,
                        Skills.ENERGY_WEAPON_MASTERY,
                        Skills.SYSTEMS_EXPERTISE,
                        Skills.COMBAT_ENDURANCE
                    },
                    new int[] {2, 1, 1, 1}
                );
            }
        } else if (side == FleetSide.ENEMY) {
            if ("onslaught_Standard".equals(variantId)) {
                officer = createOfficer(
                    "Marcus", "Harrow", FullName.Gender.MALE,
                    "graphics/portraits/portrait_hegemony01.png",
                    Personalities.STEADY, 6,
                    new String[] {
                        Skills.BALLISTIC_MASTERY,
                        Skills.IMPACT_MITIGATION,
                        Skills.POLARIZED_ARMOR,
                        Skills.HELMSMANSHIP,
                        Skills.TARGET_ANALYSIS,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 2, 1, 1, 1, 1}
                );
            } else if ("dominator_Assault".equals(variantId)) {
                officer = createOfficer(
                    "Garrick", "Stahl", FullName.Gender.MALE,
                    "graphics/portraits/portrait_hegemony02.png",
                    Personalities.AGGRESSIVE, 5,
                    new String[] {
                        Skills.BALLISTIC_MASTERY,
                        Skills.IMPACT_MITIGATION,
                        Skills.POLARIZED_ARMOR,
                        Skills.HELMSMANSHIP,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("eagle_Balanced".equals(variantId)) {
                officer = createOfficer(
                    "Helena", "Vargas", FullName.Gender.FEMALE,
                    "graphics/portraits/portrait_hegemony03.png",
                    Personalities.STEADY, 5,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.HELMSMANSHIP,
                        Skills.BALLISTIC_MASTERY,
                        Skills.TARGET_ANALYSIS,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("eagle_Assault".equals(variantId)) {
                officer = createOfficer(
                    "Victor", "Korr", FullName.Gender.MALE,
                    "graphics/portraits/portrait_hegemony05.png",
                    Personalities.AGGRESSIVE, 5,
                    new String[] {
                        Skills.BALLISTIC_MASTERY,
                        Skills.FIELD_MODULATION,
                        Skills.HELMSMANSHIP,
                        Skills.IMPACT_MITIGATION,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("hammerhead_Balanced".equals(variantId)) {
                officer = createOfficer(
                    "Clara", "Brenner", FullName.Gender.FEMALE,
                    "graphics/portraits/portrait_hegemony04.png",
                    Personalities.AGGRESSIVE, 5,
                    new String[] {
                        Skills.HELMSMANSHIP,
                        Skills.BALLISTIC_MASTERY,
                        Skills.FIELD_MODULATION,
                        Skills.TARGET_ANALYSIS,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("enforcer_Assault".equals(variantId)) {
                officer = createOfficer(
                    "Dante", "Mercer", FullName.Gender.MALE,
                    "graphics/portraits/portrait_hegemony07.png",
                    Personalities.AGGRESSIVE, 5,
                    new String[] {
                        Skills.IMPACT_MITIGATION,
                        Skills.POLARIZED_ARMOR,
                        Skills.BALLISTIC_MASTERY,
                        Skills.HELMSMANSHIP,
                        Skills.ORDNANCE_EXPERTISE
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            } else if ("omen_PD".equals(variantId)) {
                officer = createOfficer(
                    "Mira", "Tolan", FullName.Gender.FEMALE,
                    "graphics/portraits/portrait_hegemony08.png",
                    Personalities.STEADY, 5,
                    new String[] {
                        Skills.FIELD_MODULATION,
                        Skills.POINT_DEFENSE,
                        Skills.HELMSMANSHIP,
                        Skills.ORDNANCE_EXPERTISE,
                        Skills.TARGET_ANALYSIS
                    },
                    new int[] {2, 1, 1, 1, 1}
                );
            }
        }
        if (officer != null) {
            member.setCaptain(officer);
        }
    }

    private static PersonAPI createOfficer(
            String firstName,
            String lastName,
            FullName.Gender gender,
            String portrait,
            String personality,
            int level,
            String[] skillIds,
            int[] skillRanks) {
        PersonAPI officer = Global.getFactory().createPerson();
        officer.setName(new FullName(firstName, lastName, gender));
        officer.setPortraitSprite(portrait);
        officer.setPersonality(personality);
        officer.getStats().setLevel(level);
        for (int i = 0; i < skillIds.length; i++) {
            officer.getStats().setSkillLevel(skillIds[i], skillRanks[i]);
        }
        return officer;
    }
}
