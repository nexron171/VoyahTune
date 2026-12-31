package ru.big.town.restoremode.settings.core;

import ru.big.town.restoremode.R;

import java.util.ArrayList;
import java.util.List;

/** Resource descriptors only; no section creates Views before it is selected. */
public final class SettingsSectionLayouts {
    private SettingsSectionLayouts() {}

    private static final Item[] MAIN = {
        layout(R.layout.settings_main_overview),
        layout(R.layout.settings_main_quick_access_heading),
        layout(R.layout.settings_main_passenger_tile),
        layout(R.layout.settings_main_trip_timer_power_hold),
        layout(R.layout.settings_main_wash_mode_auto_light),
        layout(R.layout.settings_main_rear_fog_hotspot),
        layout(R.layout.settings_main_pedestrian_sound_battery_heat),
        layout(R.layout.settings_main_voice_scenarios),
        layout(R.layout.settings_main_forced_ev_suspension_maintenance),
        layout(R.layout.settings_main_energy_automation),
        layout(R.layout.settings_main_launch_apps_suspension),
        layout(R.layout.settings_main_headlights_radio),
        layout(R.layout.settings_main_clock),
        layout(R.layout.settings_main_carplay_heading),
        dynamic(DynamicContent.CARPLAY_WIDGETS),
        layout(R.layout.settings_main_energy_heading),
        layout(R.layout.settings_main_energy_charge_consumption),
        layout(R.layout.settings_main_energy_trip_tire_pressure),
        layout(R.layout.settings_main_odometer),
        layout(R.layout.settings_main_vehicle_parameters_heading),
        layout(R.layout.settings_main_vehicle_parameters),
        layout(R.layout.settings_main_system_heading),
        layout(R.layout.settings_main_cpu_ram),
        layout(R.layout.settings_main_memory_task_manager),
        layout(R.layout.settings_main_android_settings),
        layout(R.layout.settings_main_media),
        layout(R.layout.settings_main_app_widgets_heading),
        dynamic(DynamicContent.APP_WIDGETS),
        layout(R.layout.settings_main_add_app_widget),
        layout(R.layout.settings_main_shortcuts_heading),
        dynamic(DynamicContent.SHORTCUTS),
        layout(R.layout.settings_main_add_shortcut),
        layout(R.layout.settings_main_dial_cards_heading),
        dynamic(DynamicContent.DIAL_CARDS),
        layout(R.layout.settings_main_add_dial_card),
        layout(R.layout.settings_main_trip_history_heading),
        layout(R.layout.settings_main_trip_history),
        layout(R.layout.settings_main_grid_heading),
        layout(R.layout.settings_main_grid),
        layout(R.layout.settings_main_links_heading),
        dynamic(DynamicContent.LINK_SHORTCUTS),
        layout(R.layout.settings_main_add_link)
    };
    private static final Item[] CAN = {
        layout(R.layout.settings_can_intro),
        layout(R.layout.settings_can_warning),
        layout(R.layout.settings_can_editor)
    };
    private static final Item[] VEHICLE = {
        layout(R.layout.settings_vehicle_intro),
        layout(R.layout.settings_vehicle_modes_heading),
        layout(R.layout.settings_vehicle_drive_energy_modes),
        layout(R.layout.settings_vehicle_energy_button_layout),
        layout(R.layout.settings_vehicle_comfort_heading),
        layout(R.layout.settings_vehicle_fragrance),
        layout(R.layout.settings_vehicle_light_sound_heading),
        layout(R.layout.settings_vehicle_light_sound),
        layout(R.layout.settings_vehicle_automation_heading),
        layout(R.layout.settings_vehicle_automation),
        layout(R.layout.settings_vehicle_special_modes_heading),
        layout(R.layout.settings_vehicle_special_modes),
        dynamic(DynamicContent.SCREEN_BRIGHTNESS),
        dynamic(DynamicContent.TURN_SOUND)
    };
    private static final Item[] APPS = {
        layout(R.layout.settings_apps_intro),
        dynamic(DynamicContent.APPLICATION_STARTUP),
        layout(R.layout.settings_apps_cluster_navigation),
        layout(R.layout.settings_apps_navigation_audio_heading),
        layout(R.layout.settings_apps_navigation_audio_description),
        dynamic(DynamicContent.NAVIGATION_AUDIO_APPS),
        layout(R.layout.settings_apps_select_navigation_audio),
        layout(R.layout.settings_apps_split_heading),
        dynamic(DynamicContent.SPLITS),
        layout(R.layout.settings_apps_add_split),
        layout(R.layout.settings_apps_dock_heading),
        layout(R.layout.settings_apps_dock_slots),
        layout(R.layout.settings_apps_passenger_dock_heading),
        layout(R.layout.settings_apps_passenger_dock),
        layout(R.layout.settings_apps_fullscreen_heading),
        layout(R.layout.settings_apps_fullscreen_description),
        dynamic(DynamicContent.FULLSCREEN_APPS),
        layout(R.layout.settings_apps_add_fullscreen_app),
        layout(R.layout.settings_apps_scale_heading),
        dynamic(DynamicContent.APP_SCALE)
    };
    private static final Item[] APOLLO = {
        layout(R.layout.settings_apollo_intro),
        layout(R.layout.settings_apollo_status),
        layout(R.layout.settings_apollo_maneuvers_heading),
        layout(R.layout.settings_apollo_lane_change_assist),
        layout(R.layout.settings_apollo_recognition_heading),
        layout(R.layout.settings_apollo_traffic_recognition),
        layout(R.layout.settings_apollo_speed_heading),
        layout(R.layout.settings_apollo_speed_assistance)
    };
    private static final Item[] OTHER = {
        layout(R.layout.settings_other_intro),
        layout(R.layout.settings_other_version_updates),
        layout(R.layout.settings_other_gps_time),
        layout(R.layout.settings_other_location_heading),
        layout(R.layout.settings_other_location_permission),
        layout(R.layout.settings_other_metrics_heading),
        layout(R.layout.settings_other_metrics),
        layout(R.layout.settings_other_runtime),
        layout(R.layout.settings_other_diagnostics),
        layout(R.layout.settings_other_keyboard_heading),
        layout(R.layout.settings_other_keyboard),
        layout(R.layout.settings_other_appearance_heading),
        layout(R.layout.settings_other_appearance_behavior),
        layout(R.layout.settings_other_maintenance_heading),
        layout(R.layout.settings_other_maintenance_actions),
        layout(R.layout.settings_other_engineering_menu)
    };
    private static final Item[] STEERING = {
        layout(R.layout.settings_steering_intro),
        layout(R.layout.settings_steering_button_actions),
        layout(R.layout.settings_steering_media_player)
    };
    private static final Item[] PASSENGER = passengerLayouts();

    private static Item[] passengerLayouts() {
        List<Item> layouts = new ArrayList<>();
        layouts.add(layout(R.layout.settings_passenger_intro));
        layouts.add(layout(R.layout.settings_passenger_autostart));
        for (Item item : MAIN) {
            if (item.layoutResource != R.layout.settings_main_overview) {
                layouts.add(item);
            }
        }
        return layouts.toArray(new Item[0]);
    }

    public enum DynamicContent {
        CARPLAY_WIDGETS,
        APP_WIDGETS,
        DIAL_CARDS,
        LINK_SHORTCUTS,
        SHORTCUTS,
        FULLSCREEN_APPS,
        NAVIGATION_AUDIO_APPS,
        SPLITS,
        APP_SCALE,
        APPLICATION_STARTUP,
        SCREEN_BRIGHTNESS,
        TURN_SOUND,
        APPEARANCE
    }

    public static final class Item {
        final int layoutResource;
        final DynamicContent dynamicContent;

        private Item(int layoutResource, DynamicContent dynamicContent) {
            this.layoutResource = layoutResource;
            this.dynamicContent = dynamicContent;
        }
    }

    public static Item layout(int resource) {
        return new Item(resource, null);
    }

    public static Item dynamic(DynamicContent content) {
        return new Item(0, content);
    }

    static Item[] forSection(SettingsSection section) {
        switch (section) {
            case MAIN:
                return MAIN;
            case APPEARANCE:
                return new Item[] {dynamic(DynamicContent.APPEARANCE)};
            case VEHICLE:
                return VEHICLE;
            case APPS:
                return APPS;
            case APOLLO:
                return APOLLO;
            case CAN:
                return CAN;
            case STEERING:
                return STEERING;
            case CARPLAY:
                return new Item[] {layout(R.layout.settings_carplay)};
            case OTHER:
                return OTHER;
            case PASSENGER:
                return PASSENGER;
            default:
                throw new IllegalArgumentException("Section has its own controller: " + section);
        }
    }
}
