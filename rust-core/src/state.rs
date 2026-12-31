//! Complete Launcher State Machine, Gesture Routing, Settings Layout, and Action Queue.
//! Runs entirely in native Rust for deterministic low-latency response on Android 7.1+.

use std::collections::VecDeque;

use crate::config::{
    AppSlot, BgMode, LauncherConfig, EQ_BAND_COUNT, EQ_PRESET_COUNT, INTERNAL_ANDROID_AUTO_PKG,
    INTERNAL_BT_AUDIO_PKG, INTERNAL_CARPLAY_PKG, INTERNAL_DAB_PKG, INTERNAL_PHONE_PKG,
    INTERNAL_RADIO_PKG, INTERNAL_SETTINGS_PKG, MAX_HOME_SLOTS,
};
use crate::dsp_matcher::{
    build_default_home_slots, build_default_page3_slots, detect_best_android_auto_bridge_app,
    detect_best_bt_music_app, detect_best_bt_phone_app, detect_best_carplay_bridge_app,
    detect_best_dsp_app, detect_best_map_app, detect_best_phone_app, detect_best_voice_app,
    is_blacklisted_non_bt_app, score_bt_phone_app, InstalledApp,
};
use crate::layout::{Layout, Rect};
use crate::physics::{ListScroller, PagerPhysics};

pub const EQ_BAND_LABELS: [&str; EQ_BAND_COUNT] = [
    "50Hz", "80Hz", "125Hz", "200Hz", "315Hz", "630Hz", "1kHz",
    "1.6kHz", "2.5kHz", "4kHz", "6.3kHz", "10kHz", "16kHz",
];
pub const EQ_PRESET_NAMES: [&str; EQ_PRESET_COUNT] = [
    "Flat", "Bass", "Rock", "Pop", "Jazz", "Vocal", "Custom 1", "Custom 2",
];
pub const EQ_PRESET_VALUES: [[i32; EQ_BAND_COUNT]; 6] = [
    [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0],                    // Flat
    [85, 75, 55, 30, 10, 0, 0, 5, 10, 15, 20, 25, 20],          // Bass
    [55, 45, 30, 10, -10, -20, -15, 0, 20, 35, 45, 55, 50],     // Rock
    [-15, -5, 15, 30, 40, 45, 35, 25, 15, 10, 0, -10, -15],     // Pop
    [35, 25, 15, 0, -15, -20, -10, 10, 25, 35, 45, 40, 30],     // Jazz
    [-25, -20, -10, 10, 30, 55, 65, 60, 45, 25, 10, 0, -10],    // Vocal
];

pub const SOLID_COLOR_SWATCHES: [u32; 6] = [
    0xFF000000, // Pure Black
    0xFF061224, // Deep Midnight Navy
    0xFF14161A, // Dark Gunmetal
    0xFF1E080E, // Dark Burgundy
    0xFF061B17, // Deep Forest Teal
    0xFF120B24, // Deep Royal Indigo
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PickerTarget {
    HomeSlot(usize),
    Page3Slot(usize),
    DspApp,
    MapApp,
    BtPhoneApp,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Overlay {
    None,
    Settings,
    AppDrawer,
    AppPicker(PickerTarget),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Action {
    pub kind: i32,
    pub arg: String,
}

pub mod action_kind {
    pub const NONE: i32 = 0;
    pub const LAUNCH_PACKAGE: i32 = 1;
    pub const LAUNCH_DSP: i32 = 2;
    pub const LAUNCH_MAP: i32 = 3;
    pub const LAUNCH_VOICE: i32 = 4;
    pub const LAUNCH_PHONE: i32 = 5;
    pub const VOLUME_UP: i32 = 6;
    pub const VOLUME_DOWN: i32 = 7;
    pub const MEDIA_PREV: i32 = 8;
    pub const MEDIA_PLAY_PAUSE: i32 = 9;
    pub const MEDIA_NEXT: i32 = 10;
    pub const OPEN_MEDIA_APP: i32 = 11;
    pub const OPEN_BLUETOOTH: i32 = 12;
    pub const REFRESH_WEATHER: i32 = 13;
    pub const PICK_GALLERY_IMAGE: i32 = 14;
    pub const OPEN_HOME_SETTINGS: i32 = 15;
    pub const OPEN_NOTIFICATION_ACCESS: i32 = 16;
    pub const REQUEST_PERMISSIONS: i32 = 17;
    pub const APPLY_EQ: i32 = 18;
    pub const REBUILD_BG: i32 = 19;
    pub const OPEN_SYSTEM_SETTINGS: i32 = 20;
    pub const SET_SCREEN_OFF: i32 = 21;
    pub const MEDIA_SEEK: i32 = 22;
    pub const OPEN_RECENTS: i32 = 23;
    pub const OPEN_WIFI: i32 = 24;
    pub const OTA_ACTION: i32 = 25;
    pub const SET_OVER_VOLUME_MAX: i32 = 26;
    pub const SET_AUTO_OTA: i32 = 27;
    pub const SET_LIVE_WALLPAPER: i32 = 28;
    pub const PICK_LIVE_VIDEO: i32 = 29;
    pub const SET_KEEP_BT_AUDIO_BG: i32 = 30;
}

pub mod ota_status {
    pub const IDLE: i32 = 0;
    pub const CHECKING: i32 = 1;
    pub const UP_TO_DATE: i32 = 2;
    pub const AVAILABLE: i32 = 3;
    pub const DOWNLOADING: i32 = 4;
    pub const READY_TO_INSTALL: i32 = 5;
    pub const ERROR: i32 = 6;
}

#[derive(Debug, Clone)]
pub struct OtaState {
    pub status: i32,
    pub progress: i32, // 0..=100
    pub current_version: String,
    pub latest_version: String,
    pub message: String,
}

impl Default for OtaState {
    fn default() -> Self {
        Self {
            status: ota_status::IDLE,
            progress: 0,
            current_version: "1.3.H16".to_string(),
            latest_version: String::new(),
            message: "GitHub OTA · Tap to check".to_string(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct MediaState {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub package_name: String,
    pub is_playing: bool,
    pub progress: f32,    // 0.0 ..= 1.0
    pub position_ms: i64, // current elapsed position in ms
    pub duration_ms: i64, // total track duration in ms (0 if unknown/live)
}

impl Default for MediaState {
    fn default() -> Self {
        Self {
            title: "No Media Playing".to_string(),
            artist: "Tap album art to open player".to_string(),
            album: "Ready".to_string(),
            package_name: String::new(),
            is_playing: false,
            progress: 0.0,
            position_ms: 0,
            duration_ms: 0,
        }
    }
}

pub mod weather_cond {
    pub const CLEAR_DAY: i32 = 0;
    pub const CLEAR_NIGHT: i32 = 1;
    pub const PARTLY_CLOUDY: i32 = 2;
    pub const OVERCAST: i32 = 3;
    pub const FOG: i32 = 4;
    pub const DRIZZLE: i32 = 5;
    pub const RAIN: i32 = 6;
    pub const THUNDERSTORM: i32 = 7;
    pub const SNOW: i32 = 8;
    pub const HOT: i32 = 9;
    pub const COLD: i32 = 10;
    pub const WINDY: i32 = 11;
}

#[derive(Debug, Clone)]
pub struct WeatherState {
    pub temp_c: i32,
    pub feels_like_c: i32,
    pub wmo_code: i32,
    pub is_day: bool,
    pub wind_kmh: i32,
    pub gust_kmh: i32,
    pub humidity_pct: i32, // -1 if unknown, 0..=100
    pub has_data: bool,
    pub condition_code: i32, // weather_cond::0..=11
    pub location: String,
}

impl Default for WeatherState {
    fn default() -> Self {
        Self {
            temp_c: 28,
            feels_like_c: 28,
            wmo_code: 0,
            is_day: true,
            wind_kmh: 0,
            gust_kmh: 0,
            humidity_pct: -1,
            has_data: false,
            condition_code: weather_cond::CLEAR_DAY,
            location: "Tap to update".to_string(),
        }
    }
}

impl WeatherState {
    pub fn classify_condition(
        temp_c: i32,
        feels_like_c: i32,
        wmo_code: i32,
        is_day: bool,
        wind_kmh: i32,
        gust_kmh: i32,
    ) -> i32 {
        match wmo_code {
            // Thunderstorms & Lightning (highest priority)
            95 | 96 | 99 => weather_cond::THUNDERSTORM,
            // Snow, Ice Grains & Snow Showers
            71 | 73 | 75 | 77 | 85 | 86 => weather_cond::SNOW,
            // Rain, Freezing Rain & Rain Showers
            61 | 63 | 65 | 66 | 67 | 80 | 81 | 82 => weather_cond::RAIN,
            // Drizzle & Freezing Drizzle
            51 | 53 | 55 | 56 | 57 => weather_cond::DRIZZLE,
            // Fog & Depositing Rime Fog
            45 | 48 => weather_cond::FOG,
            // Dry sky conditions: check Strong Wind, Hot, Cold, then sky cover
            _ => {
                if wind_kmh >= 28 || gust_kmh >= 42 {
                    weather_cond::WINDY
                } else if temp_c >= 34 || feels_like_c >= 37 {
                    weather_cond::HOT
                } else if temp_c <= 18 || feels_like_c <= 17 {
                    weather_cond::COLD
                } else if wmo_code >= 3 {
                    weather_cond::OVERCAST
                } else if wmo_code == 1 || wmo_code == 2 {
                    weather_cond::PARTLY_CLOUDY
                } else if is_day {
                    weather_cond::CLEAR_DAY
                } else {
                    weather_cond::CLEAR_NIGHT
                }
            }
        }
    }
}

#[derive(Debug, Clone)]
pub struct BluetoothState {
    pub enabled: bool,
    pub connected: bool,
    pub device_name: String,
    pub battery_pct: i32, // -1 if unknown, 0..=100 real connected device battery
    pub signal_bars: i32, // -1 if unknown, 0..=4 real connected device signal
}

impl Default for BluetoothState {
    fn default() -> Self {
        Self {
            enabled: true,
            connected: false,
            device_name: "No-devices".to_string(),
            battery_pct: -1,
            signal_bars: -1,
        }
    }
}

#[derive(Debug, Clone)]
pub struct WifiState {
    pub enabled: bool,
    pub connected: bool,
    pub level: i32, // -1 = off, 0 = on/disconnected, 1..=4 = connected signal strength
}

impl Default for WifiState {
    fn default() -> Self {
        Self {
            enabled: false,
            connected: false,
            level: -1,
        }
    }
}

#[derive(Debug, Clone)]
pub struct CallState {
    pub number: String,
    pub date_str: String,
    pub call_type: i32, // 1=incoming, 2=outgoing, 3=missed, 0=none
}

impl Default for CallState {
    fn default() -> Self {
        Self {
            number: String::new(),
            date_str: String::new(),
            call_type: 0,
        }
    }
}

#[derive(Debug, Clone)]
pub struct GpsState {
    pub speed_kmh: f32,
    pub bearing_deg: f32,
    pub has_fix: bool,
    pub coords_str: String,
}

impl Default for GpsState {
    fn default() -> Self {
        Self {
            speed_kmh: 0.0,
            bearing_deg: 0.0,
            has_fix: false,
            coords_str: "Waiting for GPS...".to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DragMode {
    None,
    Pending,
    HorizontalPage,
    VerticalOverlay,
    MediaSeek,
    EqBand(usize),
    EqBass,
    EqVirt,
}

#[derive(Debug, Clone)]
pub struct SettingsHitItem {
    pub id: i32,
    pub rect: Rect,
}

pub mod settings_id {
    pub const BG_BLACK: i32 = 100;
    pub const BG_MIDNIGHT: i32 = 101;
    pub const BG_CARBON: i32 = 102;
    pub const BG_CRIMSON: i32 = 103;
    pub const BG_EMERALD: i32 = 104;
    pub const BG_GALAXY: i32 = 105;
    pub const BG_GALLERY: i32 = 106;
    pub const SWATCH_BASE: i32 = 120; // 120..125

    pub const TOGGLE_AUTO_DSP: i32 = 200;
    pub const PICK_DSP_APP: i32 = 201;
    pub const TOGGLE_AUTO_MAP: i32 = 202;
    pub const PICK_MAP_APP: i32 = 203;
    pub const PICK_BT_PHONE_APP: i32 = 204;
    pub const CYCLE_OVER_VOLUME: i32 = 205;
    pub const LAUNCH_WAVELET_EQ: i32 = 206;
    pub const TOGGLE_EQ_ENABLED: i32 = 207;
    pub const DETECTED_DSP_CARD: i32 = 208;
    pub const TOGGLE_AUTO_OTA: i32 = 209;
    pub const TOGGLE_LIVE_WP: i32 = 210;
    pub const CYCLE_LIVE_WP_SOURCE: i32 = 211;
    pub const PICK_LIVE_WP_VIDEO: i32 = 212;
    pub const CYCLE_LIVE_WP_FPS: i32 = 213;
    pub const CYCLE_LIVE_WP_RES: i32 = 214;
    pub const TOGGLE_KEEP_BT_AUDIO_BG: i32 = 215;

    pub const EDIT_HOME_GRID: i32 = 300;
    pub const EDIT_PAGE3_GRID: i32 = 301;
    pub const TOGGLE_24H: i32 = 302;
    pub const TOGGLE_CELSIUS: i32 = 303;
    pub const SET_DEFAULT_LAUNCHER: i32 = 304;
    pub const MEDIA_ACCESS: i32 = 305;
    pub const SYSTEM_SETTINGS: i32 = 306;
    pub const RESET_GRIDS: i32 = 307;
    pub const OTA_UPDATE: i32 = 308;
    pub const OPEN_BLUETOOTH_SYS: i32 = 309;
    pub const OPEN_WIFI_SYS: i32 = 310;
    pub const OPEN_PAGE2_EQ: i32 = 311;
    pub const RESET_ALL: i32 = 312;
    pub const CLOSE_SETTINGS: i32 = 313;
    pub const RESET_CONFIRM_YES: i32 = 314;
    pub const RESET_CONFIRM_CANCEL: i32 = 315;

    pub const TAB_BASE: i32 = 400; // 400..406: General, Display, Audio, Bluetooth, Car, System, About
    pub const TAB_COUNT: usize = 7;
}

pub struct LauncherEngine {
    pub config_dir: String,
    pub config: LauncherConfig,
    pub layout: Layout,
    pub pager: PagerPhysics,
    pub overlay_scroll: ListScroller,
    pub overlay: Overlay,
    pub settings_tab: usize,
    pub reset_confirm_open: bool,
    pub edit_mode: bool,
    pub eq_save_mode: bool,
    pub screen_off: bool,
    swallow_wake_gesture: bool,

    pub installed_apps: Vec<InstalledApp>,
    pub media: MediaState,
    pub weather: WeatherState,
    pub bluetooth: BluetoothState,
    pub wifi: WifiState,
    pub last_call: CallState,
    pub gps: GpsState,
    pub ota: OtaState,
    pub local_device_telemetry: bool,
    pub dsp_detected: bool,
    pub dsp_name: String,
    pub dsp_detail: String,
    pub dsp_detected_pkg: String,
    pub live_wp_ram_low: bool,
    pub live_wp_ram_label: String,
    pub live_wp_has_video: bool,
    pub live_wp_trim_fallback: bool,

    pub volume_pct: i32,
    pub detected_over_volume_max_pct: i32,
    pub volume_osd_timer: f32,
    pub toast_msg: String,
    pub toast_timer: f32,

    // Page 2 DSP / Page 3 Map smart auto-launch settle timers
    dsp_visit_armed: bool,
    dsp_settle_timer: f32,
    map_visit_armed: bool,
    map_settle_timer: f32,
    last_settled_page: usize,

    // Touch gesture tracking
    drag_mode: DragMode,
    down_x: f32,
    down_y: f32,
    last_x: f32,
    last_y: f32,
    down_time_ms: i64,
    last_time_ms: i64,
    long_press_fired: bool,
    pub pressed_sidebar: i32,

    pub actions: VecDeque<Action>,
}

impl LauncherEngine {
    pub fn new(config_dir: String) -> Self {
        let config = LauncherConfig::load_from_dir(&config_dir);
        let mut engine = Self {
            config_dir,
            config,
            layout: Layout::default(),
            pager: PagerPhysics::default(),
            overlay_scroll: ListScroller::default(),
            overlay: Overlay::None,
            settings_tab: 0,
            reset_confirm_open: false,
            edit_mode: false,
            eq_save_mode: false,
            screen_off: false,
            swallow_wake_gesture: false,
            installed_apps: Vec::new(),
            media: MediaState::default(),
            weather: WeatherState::default(),
            bluetooth: BluetoothState::default(),
            wifi: WifiState::default(),
            last_call: CallState::default(),
            gps: GpsState::default(),
            ota: OtaState::default(),
            local_device_telemetry: false,
            dsp_detected: false,
            dsp_name: String::new(),
            dsp_detail: String::new(),
            dsp_detected_pkg: String::new(),
            live_wp_ram_low: false,
            live_wp_ram_label: "Auto-Optimize Ready".to_string(),
            live_wp_has_video: false,
            live_wp_trim_fallback: false,
            volume_pct: 50,
            detected_over_volume_max_pct: 200,
            volume_osd_timer: 0.0,
            toast_msg: String::new(),
            toast_timer: 0.0,
            dsp_visit_armed: true,
            dsp_settle_timer: 0.0,
            map_visit_armed: true,
            map_settle_timer: 0.0,
            last_settled_page: 0,
            drag_mode: DragMode::None,
            down_x: 0.0,
            down_y: 0.0,
            last_x: 0.0,
            last_y: 0.0,
            down_time_ms: 0,
            last_time_ms: 0,
            long_press_fired: false,
            pressed_sidebar: -1,
            actions: VecDeque::with_capacity(8),
        };
        // Trigger initial background build (Pure Black #000000 on first launch!), EQ state, and Auto-OTA setting
        engine.push_action(action_kind::REBUILD_BG, String::new());
        engine.emit_apply_eq();
        engine.push_action(
            action_kind::SET_AUTO_OTA,
            if engine.config.auto_check_ota { "1".to_string() } else { "0".to_string() },
        );
        engine.push_action(
            action_kind::SET_KEEP_BT_AUDIO_BG,
            if engine.config.keep_bt_audio_bg { "1".to_string() } else { "0".to_string() },
        );
        engine.emit_live_wallpaper_state();
        engine
    }

    pub fn resize(&mut self, width: f32, height: f32, density: f32) {
        self.layout = Layout::compute(width, height, density);
        self.update_overlay_max_scroll();
    }

    pub fn set_installed_apps(&mut self, apps: Vec<InstalledApp>) {
        self.installed_apps = apps;

        // Auto-detect DSP/EQ app if not configured yet
        if self.config.dsp_package.is_empty() {
            if let Some(dsp) = detect_best_dsp_app(&self.installed_apps) {
                self.config.dsp_package = dsp.package_name.clone();
                self.config.dsp_label = dsp.label.clone();
            }
        }
        // Auto-detect Map/Navigation app if not configured yet
        if self.config.map_package.is_empty() {
            if let Some(map) = detect_best_map_app(&self.installed_apps) {
                self.config.map_package = map.package_name.clone();
                self.config.map_label = map.label.clone();
            }
        }
        // Auto-detect & auto-heal OEM Android Car Stereo Bluetooth Phone & BT Music apps
        // (If an older install saved a blacklisted 3D Car / Car Assistant / MainUI / uninstalled package,
        // heal it automatically after OTA without requiring a factory reset!)
        let mut bt_config_healed = false;
        let old_bt_phone = self.config.bt_phone_package.clone();
        let bt_phone_valid = !old_bt_phone.is_empty()
            && self.installed_apps.iter().any(|a| {
                a.package_name == old_bt_phone && score_bt_phone_app(a) >= 45
            });
        if !bt_phone_valid {
            if let Some(bt) = detect_best_bt_phone_app(&self.installed_apps) {
                if self.config.bt_phone_package != bt.package_name {
                    bt_config_healed = true;
                }
                self.config.bt_phone_package = bt.package_name.clone();
                self.config.bt_phone_label = bt.label.clone();
            } else if !old_bt_phone.is_empty() {
                self.config.bt_phone_package.clear();
                self.config.bt_phone_label.clear();
                bt_config_healed = true;
            }
        }
        let bt_music_valid = !self.config.bt_music_package.is_empty()
            && self.config.bt_music_package != old_bt_phone
            && self.installed_apps.iter().any(|a| {
                a.package_name == self.config.bt_music_package
                    && !is_blacklisted_non_bt_app(&a.package_name, &a.label)
            })
            || (!self.config.bt_music_package.is_empty()
                && self.config.bt_music_package == self.config.bt_phone_package
                && bt_phone_valid);
        if !bt_music_valid {
            if let Some(btm) = detect_best_bt_music_app(&self.installed_apps) {
                if self.config.bt_music_package != btm.package_name {
                    bt_config_healed = true;
                }
                self.config.bt_music_package = btm.package_name.clone();
            } else if !self.config.bt_phone_package.is_empty() {
                if self.config.bt_music_package != self.config.bt_phone_package {
                    bt_config_healed = true;
                }
                self.config.bt_music_package = self.config.bt_phone_package.clone();
            } else if !self.config.bt_music_package.is_empty() {
                self.config.bt_music_package.clear();
                bt_config_healed = true;
            }
        }
        let phone_pkg_valid = !self.config.phone_package.is_empty()
            && self.installed_apps.iter().any(|a| {
                a.package_name == self.config.phone_package && score_bt_phone_app(a) >= 45
            });
        if !phone_pkg_valid {
            if !self.config.bt_phone_package.is_empty() {
                if self.config.phone_package != self.config.bt_phone_package {
                    bt_config_healed = true;
                }
                self.config.phone_package = self.config.bt_phone_package.clone();
            } else if let Some(ph) = detect_best_phone_app(&self.installed_apps) {
                if self.config.phone_package != ph.package_name {
                    bt_config_healed = true;
                }
                self.config.phone_package = ph.package_name.clone();
            }
        }
        if self.config.voice_package.is_empty() {
            if let Some(v) = detect_best_voice_app(&self.installed_apps) {
                self.config.voice_package = v.package_name.clone();
            }
        }

        // First launch initialization: populate default 7-slot grids while keeping bg_mode = PureBlack!
        if !self.config.initialized {
            self.config.home_slots = build_default_home_slots(&self.installed_apps);
            self.config.page3_slots =
                build_default_page3_slots(&self.installed_apps, &self.config.map_package);
            self.config.bg_mode = BgMode::PureBlack;
            self.config.initialized = true;
            self.save_config();
        } else if bt_config_healed {
            self.save_config();
        }
        self.update_overlay_max_scroll();
    }

    pub fn save_config(&self) {
        let _ = self.config.save_to_dir(&self.config_dir);
    }

    pub fn push_action(&mut self, kind: i32, arg: String) {
        self.actions.push_back(Action { kind, arg });
    }

    pub fn pop_action(&mut self) -> Option<Action> {
        self.actions.pop_front()
    }

    pub fn show_toast(&mut self, msg: impl Into<String>) {
        self.toast_msg = msg.into();
        self.toast_timer = 2.6;
    }

    pub fn set_custom_bg_image(&mut self, path: String) {
        if !path.is_empty() {
            self.config.bg_image_path = path;
            self.config.bg_mode = BgMode::CustomImage;
            let was_live = self.config.live_wp_enabled;
            self.config.live_wp_enabled = false;
            self.save_config();
            self.push_action(action_kind::REBUILD_BG, String::new());
            if was_live {
                self.emit_live_wallpaper_state();
            }
            self.show_toast("Wallpaper updated");
        }
    }

    pub fn set_screen_off(&mut self, off: bool) {
        if self.screen_off != off {
            self.screen_off = off;
            self.pressed_sidebar = -1;
            self.drag_mode = DragMode::None;
            self.push_action(
                action_kind::SET_SCREEN_OFF,
                if off { "1".to_string() } else { "0".to_string() },
            );
        }
    }

    pub fn on_home_pressed(&mut self) {
        if self.screen_off {
            self.set_screen_off(false);
        }
        self.reset_confirm_open = false;
        self.overlay = Overlay::None;
        self.edit_mode = false;
        self.eq_save_mode = false;
        self.pager.snap_to(0);
    }

    pub fn on_back_pressed(&mut self) -> bool {
        if self.screen_off {
            self.set_screen_off(false);
            return true;
        }
        if self.overlay == Overlay::Settings && self.reset_confirm_open {
            self.reset_confirm_open = false;
            return true;
        }
        if self.overlay != Overlay::None {
            self.overlay = Overlay::None;
            return true;
        }
        if self.eq_save_mode {
            self.eq_save_mode = false;
            return true;
        }
        if self.edit_mode {
            self.edit_mode = false;
            return true;
        }
        if self.pager.target_page != 0 {
            self.pager.snap_to(0);
            return true;
        }
        // Launcher consumes back on home page (standard Android launcher behavior)
        true
    }

    /// Advance animation & timers by `dt` seconds. Returns `true` if another frame should be rendered.
    /// Returns `false` when completely idle (0% CPU!).
    pub fn tick(&mut self, dt: f32, now_ms: i64) -> bool {
        if self.screen_off {
            self.dsp_settle_timer = 0.0;
            self.map_settle_timer = 0.0;
            return false;
        }
        let mut active = false;

        if self.pager.tick(dt) {
            active = true;
        }
        if self.overlay_scroll.tick(dt) {
            active = true;
        }

        if self.toast_timer > 0.0 {
            self.toast_timer = (self.toast_timer - dt).max(0.0);
            active = true;
        }
        if self.volume_osd_timer > 0.0 {
            self.volume_osd_timer = (self.volume_osd_timer - dt).max(0.0);
            active = true;
        }

        // Check long-press while finger is still down & stationary
        if self.drag_mode == DragMode::Pending && !self.long_press_fired {
            if now_ms - self.down_time_ms >= 520 {
                self.long_press_fired = true;
                self.handle_long_press(self.down_x, self.down_y);
                active = true;
            } else {
                // Keep ticking softly while touch is held pending long-press
                active = true;
            }
        }

        if self.pager.target_page != 1 {
            self.eq_save_mode = false;
        }

        // Smart Page 2 DSP / Page 3 Map Auto-Launch settle logic:
        // Wait 0.40s after settling on Page 2 before launching DSP app so fast swiping 1 -> 2 -> 3
        // is NEVER hijacked by the external activity!
        if self.overlay == Overlay::None && !self.edit_mode && self.pager.is_settled() {
            let page = self.pager.target_page;
            if page != self.last_settled_page {
                if page != 1 {
                    self.dsp_visit_armed = true;
                    self.dsp_settle_timer = 0.0;
                }
                if page != 2 {
                    self.map_visit_armed = true;
                    self.map_settle_timer = 0.0;
                }
                self.last_settled_page = page;
            }

            if page == 1 && self.config.auto_launch_dsp && self.dsp_visit_armed {
                self.dsp_settle_timer += dt;
                active = true;
                if self.dsp_settle_timer >= 0.40 {
                    self.dsp_visit_armed = false;
                    self.dsp_settle_timer = 0.0;
                    self.show_toast("Opening DSP / EQ...");
                    self.push_action(action_kind::LAUNCH_DSP, self.config.dsp_package.clone());
                }
            } else if page == 2 && self.config.auto_launch_map && self.map_visit_armed {
                self.map_settle_timer += dt;
                active = true;
                if self.map_settle_timer >= 0.40 {
                    self.map_visit_armed = false;
                    self.map_settle_timer = 0.0;
                    self.show_toast("Opening Navigation...");
                    self.push_action(action_kind::LAUNCH_MAP, self.config.map_package.clone());
                }
            }
        } else {
            self.dsp_settle_timer = 0.0;
            self.map_settle_timer = 0.0;
        }

        active
    }

    pub fn is_media_seeking(&self) -> bool {
        self.drag_mode == DragMode::MediaSeek
    }

    pub fn can_seek_media(&self) -> bool {
        self.media.duration_ms > 0
            && (self.media.is_playing || !self.media.package_name.is_empty())
    }

    pub fn cancel_media_seek(&mut self) {
        if self.drag_mode == DragMode::MediaSeek {
            self.drag_mode = DragMode::None;
        }
        self.media.progress = 0.0;
        self.media.position_ms = 0;
    }

    fn media_seek_hit_rect(&self) -> Rect {
        let bar = self.layout.media_progress;
        let pad_x = (14.0 * self.layout.density).max(14.0);
        let half_h = (self.layout.media_card.h * 0.068).max(22.0);
        let top = (bar.cy() - half_h).max(self.layout.media_card.y);
        let max_bot = (self.layout.media_play_btn.y - 4.0).max(bar.bottom() + 8.0);
        let bot = (bar.cy() + half_h).min(max_bot);
        Rect::new(bar.x - pad_x, top, bar.w + pad_x * 2.0, (bot - top).max(20.0))
    }

    fn update_media_seek_from_x(&mut self, x: f32) {
        let bar = self.layout.media_progress;
        let ratio = ((x - bar.x) / bar.w.max(1.0)).clamp(0.0, 1.0);
        self.media.progress = ratio;
        if self.media.duration_ms > 0 {
            self.media.position_ms = (ratio * self.media.duration_ms as f32).round() as i64;
        }
    }

    /// Touch event entry point: action 0=DOWN, 1=MOVE, 2=UP, 3=CANCEL.
    pub fn on_touch(&mut self, action: i32, x: f32, y: f32, now_ms: i64) {
        // Any touch while Display Blackout is active wakes the screen cleanly
        // and swallows the entire gesture so underlying buttons are never triggered accidentally.
        if self.screen_off {
            if action == 0 {
                self.swallow_wake_gesture = true;
                self.set_screen_off(false);
            }
            return;
        }
        if self.swallow_wake_gesture {
            if action == 2 || action == 3 {
                self.swallow_wake_gesture = false;
            }
            return;
        }

        let slop = (12.0 * self.layout.density).max(12.0);
        match action {
            0 => {
                // DOWN
                self.down_x = x;
                self.down_y = y;
                self.last_x = x;
                self.last_y = y;
                self.down_time_ms = now_ms;
                self.last_time_ms = now_ms;
                self.long_press_fired = false;
                self.drag_mode = DragMode::Pending;
                self.pressed_sidebar = self.hit_sidebar(x, y);

                // Immediate Media Progress Bar scrub/tap capture on Page 1 (only when active seekable media exists)
                if self.overlay == Overlay::None
                    && self.pager.is_settled()
                    && self.pager.target_page == 0
                    && self.can_seek_media()
                    && self.media_seek_hit_rect().contains(x, y)
                {
                    self.drag_mode = DragMode::MediaSeek;
                    self.pressed_sidebar = -1;
                    self.update_media_seek_from_x(x);
                    return;
                }

                // Immediate 13-band EQ slider capture if touching an EQ slider on Page 2
                if self.overlay == Overlay::None && self.pager.is_settled() && self.pager.target_page == 1 {
                    let page_dx = (1.0 - self.pager.scroll_x) * self.layout.page_viewport.w;
                    let lx = x - page_dx;
                    for i in 0..EQ_BAND_COUNT {
                        if self.layout.eq_sliders[i].contains(lx, y) {
                            self.drag_mode = DragMode::EqBand(i);
                            self.update_eq_band_from_y(i, y);
                            return;
                        }
                    }
                    if self.layout.eq_bass_slider.contains(lx, y) {
                        self.drag_mode = DragMode::EqBass;
                        self.update_bass_from_x(lx);
                        return;
                    }
                    if self.layout.eq_virt_slider.contains(lx, y) {
                        self.drag_mode = DragMode::EqVirt;
                        self.update_virt_from_x(lx);
                        return;
                    }
                }
            }
            1 => {
                // MOVE
                let dt = ((now_ms - self.last_time_ms).max(1) as f32) / 1000.0;
                let dx = x - self.last_x;
                let dy = y - self.last_y;
                let total_dx = x - self.down_x;
                let total_dy = y - self.down_y;

                match self.drag_mode {
                    DragMode::Pending => {
                        if self.overlay != Overlay::None {
                            if !(self.overlay == Overlay::Settings && self.reset_confirm_open) {
                                let scroll_area = if self.overlay == Overlay::Settings {
                                    self.settings_content_rect()
                                } else {
                                    self.layout.modal_content
                                };
                                if total_dy.abs() > slop && scroll_area.contains(self.down_x, self.down_y) {
                                    self.drag_mode = DragMode::VerticalOverlay;
                                    self.pressed_sidebar = -1;
                                    self.overlay_scroll.drag(dy, dt);
                                }
                            }
                        } else if !self.layout.sidebar.contains(self.down_x, self.down_y) {
                            if total_dx.abs() > slop && total_dx.abs() > total_dy.abs() * 1.15 {
                                self.drag_mode = DragMode::HorizontalPage;
                                self.pressed_sidebar = -1;
                                let page_w = self.layout.page_viewport.w.max(1.0);
                                self.pager.drag_delta(-dx / page_w, dt);
                            }
                        }
                    }
                    DragMode::HorizontalPage => {
                        let page_w = self.layout.page_viewport.w.max(1.0);
                        self.pager.drag_delta(-dx / page_w, dt);
                    }
                    DragMode::VerticalOverlay => {
                        self.overlay_scroll.drag(dy, dt);
                    }
                    DragMode::MediaSeek => {
                        self.update_media_seek_from_x(x);
                    }
                    DragMode::EqBand(i) => {
                        // Allow smooth single-finger curve drawing across all 13 bands
                        let mut target_band = i;
                        for j in 0..EQ_BAND_COUNT {
                            let s = self.layout.eq_sliders[j];
                            if x >= s.x && x <= s.right() {
                                target_band = j;
                                break;
                            }
                        }
                        self.drag_mode = DragMode::EqBand(target_band);
                        self.update_eq_band_from_y(target_band, y);
                    }
                    DragMode::EqBass => {
                        self.update_bass_from_x(x);
                    }
                    DragMode::EqVirt => {
                        self.update_virt_from_x(x);
                    }
                    DragMode::None => {}
                }

                self.last_x = x;
                self.last_y = y;
                self.last_time_ms = now_ms;
            }
            2 => {
                // UP
                self.pressed_sidebar = -1;
                match self.drag_mode {
                    DragMode::Pending => {
                        if !self.long_press_fired {
                            self.handle_tap(x, y);
                        }
                    }
                    DragMode::HorizontalPage => {
                        self.pager.release_drag();
                    }
                    DragMode::VerticalOverlay => {
                        self.overlay_scroll.release();
                    }
                    DragMode::MediaSeek => {
                        if self.can_seek_media() {
                            self.update_media_seek_from_x(x);
                            let target_ms = self.media.position_ms.clamp(0, self.media.duration_ms);
                            self.push_action(action_kind::MEDIA_SEEK, target_ms.to_string());
                        }
                    }
                    DragMode::EqBand(_) | DragMode::EqBass | DragMode::EqVirt => {
                        self.save_config();
                    }
                    DragMode::None => {}
                }
                self.drag_mode = DragMode::None;
            }
            _ => {
                // CANCEL
                self.pressed_sidebar = -1;
                if self.drag_mode == DragMode::HorizontalPage {
                    self.pager.release_drag();
                } else if self.drag_mode == DragMode::VerticalOverlay {
                    self.overlay_scroll.release();
                }
                self.drag_mode = DragMode::None;
            }
        }
    }

    fn hit_sidebar(&self, x: f32, y: f32) -> i32 {
        if !self.layout.sidebar.contains(x, y) {
            return -1;
        }
        for i in 0..self.layout.sidebar_items.len() {
            if self.layout.sidebar_items[i].contains(x, y) {
                return i as i32;
            }
        }
        -1
    }

    fn handle_long_press(&mut self, x: f32, y: f32) {
        // Long press inside App Drawer pins app to the Home 7-slot grid!
        if self.overlay == Overlay::AppDrawer {
            if let Some(app_idx) = self.hit_app_grid_item(x, y) {
                if let Some(app) = self.installed_apps.get(app_idx).cloned() {
                    let slot = AppSlot::new(app.package_name, app.label.clone());
                    let res = self.config.add_to_first_empty_home_slot(slot);
                    match res {
                        Ok(idx) => {
                            self.save_config();
                            self.show_toast(format!("Pinned {} to slot {}/7", app.label, idx + 1));
                        }
                        Err(msg) => {
                            self.show_toast(msg);
                        }
                    }
                }
            }
            return;
        }

        if self.overlay != Overlay::None {
            return;
        }

        // Long press on Page 1 Home Dock toggles Edit Mode; on Page 2 Custom 1/2 saves active preset!
        let page = self.pager.target_page;
        if page == 0 && self.layout.home_dock_bg.contains(x, y) {
            self.edit_mode = !self.edit_mode;
            self.show_toast(if self.edit_mode {
                "Edit Mode: Tap X to remove or + to add (Max 7)"
            } else {
                "Edit Mode finished"
            });
        } else if page == 1 && self.layout.eq_presets[6].contains(x, y) {
            self.save_custom_eq_slot(1);
        } else if page == 1 && self.layout.eq_presets[7].contains(x, y) {
            self.save_custom_eq_slot(2);
        } else if self.layout.clock_rect.contains(x, y) || self.layout.brand_rect.contains(x, y) {
            self.open_overlay(Overlay::Settings);
        }
    }

    fn handle_tap(&mut self, x: f32, y: f32) {
        // 0. Top-left Wi-Fi indicator shortcut -> opens Android Wi-Fi settings
        if self.layout.wifi_status_btn.contains(x, y) {
            self.reset_confirm_open = false;
            self.overlay = Overlay::None;
            self.edit_mode = false;
            self.eq_save_mode = false;
            self.push_action(action_kind::OPEN_WIFI, String::new());
            return;
        }

        // 1. Always allow Left Sidebar taps even when an overlay is open!
        let sb = self.hit_sidebar(x, y);
        if sb >= 0 {
            self.handle_sidebar_tap(sb as usize);
            return;
        }

        // 2. If an overlay is open, route tap exclusively to the overlay
        if self.overlay != Overlay::None {
            self.handle_overlay_tap(x, y);
            return;
        }

        // 3. Top Header Bar controls (Clock -> 24H/12H toggle)
        if self.layout.clock_rect.w > 0.0 && self.layout.clock_rect.contains(x, y) {
            self.config.use_24h = !self.config.use_24h;
            self.save_config();
            self.show_toast(if self.config.use_24h {
                "Clock: 24-Hour"
            } else {
                "Clock: 12-Hour"
            });
            return;
        }

        // 4. Bottom Navigation Bar controls
        if self.edit_mode && self.layout.done_edit_btn.contains(x, y) {
            self.edit_mode = false;
            self.show_toast("Grid saved");
            return;
        }
        for i in 0..3 {
            if self.layout.page_dots[i].contains(x, y) {
                self.pager.snap_to(i);
                return;
            }
        }
        if self.layout.prev_page_btn.contains(x, y) {
            if self.pager.target_page > 0 {
                self.pager.snap_to(self.pager.target_page - 1);
            }
            return;
        }
        if self.layout.next_page_btn.contains(x, y) {
            if self.pager.target_page < 2 {
                self.pager.snap_to(self.pager.target_page + 1);
            }
            return;
        }

        // 5. Active Page content taps
        match self.pager.target_page {
            0 => self.handle_page1_tap(x, y),
            1 => self.handle_page2_tap(x, y),
            2 => self.handle_page3_tap(x, y),
            _ => {}
        }
    }

    fn handle_sidebar_tap(&mut self, index: usize) {
        match index {
            0 => {
                // Screen Off / Display Blackout button (tap anywhere to wake)
                self.reset_confirm_open = false;
                self.overlay = Overlay::None;
                self.edit_mode = false;
                self.set_screen_off(true);
            }
            1 => {
                // Recent Apps (overlapping tilted cards icon) -> triggers Android Recent Apps
                self.reset_confirm_open = false;
                self.overlay = Overlay::None;
                self.edit_mode = false;
                self.push_action(action_kind::OPEN_RECENTS, String::new());
            }
            2 => {
                // App Drawer (Pioneer asymmetric grid icon)
                if self.overlay == Overlay::AppDrawer {
                    self.overlay = Overlay::None;
                } else {
                    self.open_overlay(Overlay::AppDrawer);
                }
            }
            3 => {
                // Volume + (DriveOS top-center OSD on Standard Edition; suppressed on Car Stereo)
                self.push_action(action_kind::VOLUME_UP, String::new());
                if self.local_device_telemetry {
                    self.volume_osd_timer = 1.8;
                }
            }
            4 => {
                // Volume - (DriveOS top-center OSD on Standard Edition; suppressed on Car Stereo)
                self.push_action(action_kind::VOLUME_DOWN, String::new());
                if self.local_device_telemetry {
                    self.volume_osd_timer = 1.8;
                }
            }
            _ => {}
        }
    }

    fn launch_dock_slot(&mut self, pkg: &str, label: &str, target: PickerTarget) {
        match pkg {
            INTERNAL_SETTINGS_PKG => {
                self.open_overlay(Overlay::Settings);
            }
            INTERNAL_PHONE_PKG => {
                let target_phone = if !self.config.bt_phone_package.is_empty() {
                    self.config.bt_phone_package.clone()
                } else {
                    self.config.phone_package.clone()
                };
                self.push_action(action_kind::LAUNCH_PHONE, target_phone);
            }
            INTERNAL_BT_AUDIO_PKG => {
                if !self.config.bt_music_package.is_empty() {
                    self.push_action(action_kind::LAUNCH_PACKAGE, self.config.bt_music_package.clone());
                } else if !self.media.package_name.is_empty() {
                    self.push_action(action_kind::OPEN_MEDIA_APP, self.media.package_name.clone());
                } else {
                    self.push_action(action_kind::OPEN_BLUETOOTH, self.config.bt_phone_package.clone());
                }
            }
            INTERNAL_CARPLAY_PKG => {
                if let Some(app) = detect_best_carplay_bridge_app(&self.installed_apps) {
                    self.push_action(action_kind::LAUNCH_PACKAGE, app.package_name.clone());
                } else {
                    self.show_toast("Select ZLink / CarPlay / PhoneLink app");
                    self.open_overlay(Overlay::AppPicker(target));
                }
            }
            INTERNAL_ANDROID_AUTO_PKG => {
                if let Some(app) = detect_best_android_auto_bridge_app(&self.installed_apps) {
                    self.push_action(action_kind::LAUNCH_PACKAGE, app.package_name.clone());
                } else {
                    self.show_toast("Select ZLink / Android Auto / PhoneLink app");
                    self.open_overlay(Overlay::AppPicker(target));
                }
            }
            INTERNAL_DAB_PKG | INTERNAL_RADIO_PKG => {
                self.show_toast(format!("Assign app to {} slot", label));
                self.open_overlay(Overlay::AppPicker(target));
            }
            _ => {
                self.push_action(action_kind::LAUNCH_PACKAGE, pkg.to_string());
            }
        }
    }

    fn handle_page1_tap(&mut self, x: f32, y: f32) {
        // Media controls
        if self.layout.media_prev_btn.contains(x, y) {
            self.push_action(action_kind::MEDIA_PREV, String::new());
            return;
        }
        if self.layout.media_play_btn.contains(x, y) {
            self.push_action(action_kind::MEDIA_PLAY_PAUSE, String::new());
            return;
        }
        if self.layout.media_next_btn.contains(x, y) {
            self.push_action(action_kind::MEDIA_NEXT, String::new());
            return;
        }
        if self.layout.album_art.contains(x, y) {
            self.push_action(action_kind::OPEN_MEDIA_APP, self.media.package_name.clone());
            return;
        }

        // Right Status Cards (Expanded Weather, Bluetooth, Recent Call)
        if self.layout.info_weather_card.contains(x, y) {
            self.show_toast("Refreshing weather...");
            self.push_action(action_kind::REFRESH_WEATHER, String::new());
            return;
        }
        if self.layout.info_bt_card.contains(x, y) {
            self.push_action(action_kind::OPEN_BLUETOOTH, self.config.bt_phone_package.clone());
            return;
        }
        if self.layout.info_call_card.contains(x, y) || self.layout.info_call_btn.contains(x, y) {
            let target_phone = if !self.config.bt_phone_package.is_empty() {
                self.config.bt_phone_package.clone()
            } else {
                self.config.phone_package.clone()
            };
            self.push_action(action_kind::LAUNCH_PHONE, target_phone);
            return;
        }

        // Fixed 7-Slot Home Dock
        for i in 0..MAX_HOME_SLOTS {
            if self.edit_mode
                && self.config.home_slots[i].is_some()
                && self.layout.home_slot_delete[i].contains(x, y)
            {
                self.config.home_slots[i] = None;
                self.save_config();
                self.show_toast(format!(
                    "Removed slot {} ({}/7 used)",
                    i + 1,
                    self.config.home_slot_count()
                ));
                return;
            }
            if self.layout.home_slots[i].contains(x, y) {
                if self.edit_mode {
                    self.open_overlay(Overlay::AppPicker(PickerTarget::HomeSlot(i)));
                    return;
                }
                match self.config.home_slots[i].clone() {
                    Some(slot) => {
                        self.launch_dock_slot(
                            &slot.package_name,
                            &slot.label,
                            PickerTarget::HomeSlot(i),
                        );
                    }
                    None => {
                        // Empty slot -> let user add an app into this exact grid slot!
                        self.open_overlay(Overlay::AppPicker(PickerTarget::HomeSlot(i)));
                    }
                }
                return;
            }
        }
    }

    fn save_custom_eq_slot(&mut self, slot: usize) {
        self.eq_save_mode = false;
        if slot == 1 {
            self.config.custom_eq_1 = self.config.eq_bands;
            self.config.custom_bass_1 = self.config.bass_boost;
            self.config.custom_virt_1 = self.config.virtualizer;
            self.config.eq_preset = 6;
            self.save_config();
            self.show_toast("Saved EQ to Custom 1");
        } else {
            self.config.custom_eq_2 = self.config.eq_bands;
            self.config.custom_bass_2 = self.config.bass_boost;
            self.config.custom_virt_2 = self.config.virtualizer;
            self.config.eq_preset = 7;
            self.save_config();
            self.show_toast("Saved EQ to Custom 2");
        }
    }

    fn toggle_eq_enabled(&mut self) {
        self.config.eq_enabled = !self.config.eq_enabled;
        self.save_config();
        self.emit_apply_eq();
        if self.config.eq_enabled {
            if self.dsp_detected {
                self.show_toast("Equalizer ON · Clip-Safe Headroom (External DSP Active)");
            } else {
                self.show_toast("Equalizer ON (13-Band Clip-Safe)");
            }
        } else {
            self.show_toast("Equalizer OFF · Native DSP Passthrough");
        }
    }

    fn handle_page2_tap(&mut self, x: f32, y: f32) {
        if self.layout.eq_power_toggle.contains(x, y) {
            self.eq_save_mode = false;
            self.toggle_eq_enabled();
            return;
        }
        if self.layout.eq_launch_btn.contains(x, y) {
            self.eq_save_mode = false;
            self.show_toast("Launching System DSP / EQ...");
            self.push_action(action_kind::LAUNCH_DSP, self.config.dsp_package.clone());
            return;
        }
        if self.layout.eq_pick_btn.contains(x, y) {
            self.eq_save_mode = false;
            self.open_overlay(Overlay::AppPicker(PickerTarget::DspApp));
            return;
        }
        if self.layout.eq_save_custom1_btn.contains(x, y) {
            self.eq_save_mode = !self.eq_save_mode;
            self.show_toast(if self.eq_save_mode {
                "Tap Custom 1 or Custom 2 to save"
            } else {
                "Save cancelled"
            });
            return;
        }
        for i in 0..EQ_PRESET_COUNT {
            if self.layout.eq_presets[i].contains(x, y) {
                if self.eq_save_mode && i == 6 {
                    self.save_custom_eq_slot(1);
                    return;
                }
                if self.eq_save_mode && i == 7 {
                    self.save_custom_eq_slot(2);
                    return;
                }
                self.eq_save_mode = false;
                self.config.eq_preset = i as i32;
                if i < 6 {
                    self.config.eq_bands = EQ_PRESET_VALUES[i];
                    self.show_toast(format!("EQ Preset: {}", EQ_PRESET_NAMES[i]));
                } else if i == 6 {
                    self.config.eq_bands = self.config.custom_eq_1;
                    self.config.bass_boost = self.config.custom_bass_1;
                    self.config.virtualizer = self.config.custom_virt_1;
                    self.show_toast("Loaded Custom 1");
                } else {
                    self.config.eq_bands = self.config.custom_eq_2;
                    self.config.bass_boost = self.config.custom_bass_2;
                    self.config.virtualizer = self.config.custom_virt_2;
                    self.show_toast("Loaded Custom 2");
                }
                self.save_config();
                self.emit_apply_eq();
                if !self.config.eq_enabled {
                    self.show_toast("Preset saved · Tap EQ: OFF to enable");
                }
                return;
            }
        }
    }

    fn handle_page3_tap(&mut self, x: f32, y: f32) {
        if self.layout.map_launch_btn.contains(x, y) {
            self.push_action(action_kind::LAUNCH_MAP, self.config.map_package.clone());
            return;
        }
    }

    pub fn open_overlay(&mut self, ov: Overlay) {
        self.eq_save_mode = false;
        self.reset_confirm_open = false;
        if ov == Overlay::Settings {
            self.settings_tab = 0;
        }
        self.overlay = ov;
        self.overlay_scroll.reset();
        self.update_overlay_max_scroll();
    }

    pub fn app_grid_cell_height(&self) -> f32 {
        // Fit ~3.15 comfortable automotive rows vertically on ANY resolution (600p to 2K/Ultrawide)
        // so icons stay consistent (~12% of screen height) and row 4 peeks cleanly to hint scrolling.
        (self.layout.modal_content.h / 3.15).max(88.0)
    }

    pub fn app_grid_cols(&self) -> usize {
        // Keep every tile balanced near-square (width/height ~1.12..1.32) across 16:9, 16:10, and 21:9 screens
        let cell_h = self.app_grid_cell_height();
        let ideal_cell_w = cell_h * 1.18;
        ((self.layout.modal_content.w / ideal_cell_w).round() as usize).clamp(4, 7)
    }

    /// Total picker entries = installed apps + (optionally Clear Slot + Launcher Settings)
    pub fn picker_extra_count(&self) -> usize {
        match self.overlay {
            Overlay::AppPicker(PickerTarget::HomeSlot(_))
            | Overlay::AppPicker(PickerTarget::Page3Slot(_)) => 2, // [0]=Clear Slot, [1]=Launcher Settings
            _ => 0,
        }
    }

    pub fn settings_shell_rect(&self) -> Rect {
        self.layout.page_viewport
    }

    pub fn settings_rail_width(&self) -> f32 {
        let shell = self.settings_shell_rect();
        (shell.w * 0.1723).clamp(shell.h * 0.24, shell.w * 0.22)
    }

    pub fn settings_content_rect(&self) -> Rect {
        let shell = self.settings_shell_rect();
        let rail_w = self.settings_rail_width();
        let pane_x = shell.x + rail_w;
        let pane_w = (shell.w - rail_w).max(240.0);
        let pad_l = (pane_w * 0.026).max(12.0);
        let pad_r = (pane_w * 0.024).max(12.0);
        let pad_t = (shell.h * 0.017).max(8.0);
        let pad_b = (shell.h * 0.021).max(8.0);
        let hdr_h = (shell.h * 0.072).max(34.0);
        let top = shell.y + pad_t + hdr_h + shell.h * 0.008;
        Rect::new(
            pane_x + pad_l,
            top,
            (pane_w - pad_l - pad_r).max(200.0),
            (shell.bottom() - pad_b - top).max(180.0),
        )
    }

    pub fn update_overlay_max_scroll(&mut self) {
        let (content_h, viewport_h) = match self.overlay {
            Overlay::None => (0.0, 0.0),
            Overlay::Settings => (self.compute_settings_layout().1, self.settings_content_rect().h),
            Overlay::AppDrawer => {
                let cols = self.app_grid_cols();
                let cell_h = self.app_grid_cell_height();
                let rows = (self.installed_apps.len() + cols - 1) / cols.max(1);
                (rows as f32 * cell_h + cell_h * 0.14, self.layout.modal_content.h)
            }
            Overlay::AppPicker(_) => {
                let total = self.installed_apps.len() + self.picker_extra_count();
                let cols = self.app_grid_cols();
                let cell_h = self.app_grid_cell_height();
                let rows = (total + cols - 1) / cols.max(1);
                (rows as f32 * cell_h + cell_h * 0.14, self.layout.modal_content.h)
            }
        };
        self.overlay_scroll.max_scroll = (content_h - viewport_h).max(0.0);
        self.overlay_scroll.scroll_y = self
            .overlay_scroll
            .scroll_y
            .clamp(0.0, self.overlay_scroll.max_scroll);
    }

    pub fn reset_dialog_rect(&self) -> Rect {
        let shell = self.settings_shell_rect();
        let max_w = (shell.w - 28.0).max(240.0);
        let max_h = (shell.h - 28.0).max(180.0);
        let dh = (shell.h * 0.52).max(210.0).min(max_h);
        let dw = (dh * 1.82).min(shell.w * 0.58).max(320.0).min(max_w);
        Rect::new(shell.cx() - dw * 0.5, shell.cy() - dh * 0.5, dw, dh)
    }

    pub fn reset_dialog_buttons(&self) -> (Rect, Rect) {
        let d = self.reset_dialog_rect();
        let pad_x = (d.w * 0.065).max(16.0);
        let pad_b = (d.h * 0.088).max(14.0);
        let gap = (d.w * 0.045).max(12.0);
        let btn_h = (d.h * 0.195).max(38.0).min(d.h * 0.23);
        let btn_w = ((d.w - pad_x * 2.0 - gap) * 0.5).max(80.0);
        let btn_y = d.bottom() - pad_b - btn_h;
        let cancel_btn = Rect::new(d.x + pad_x, btn_y, btn_w, btn_h);
        let confirm_btn = Rect::new(cancel_btn.right() + gap, btn_y, btn_w, btn_h);
        (cancel_btn, confirm_btn)
    }

    /// Compute touch rectangles for the redesigned Smoked-Glass Settings cockpit inside `page_viewport`.
    /// Fixed chrome items: 7 Left Category Tabs (400..406) + Top-Right Close pill (313).
    /// Tab content items: laid out inside `settings_content_rect()` with exact 1:1 visual proportions.
    /// Returns (all_items, total_content_height).
    pub fn compute_settings_layout(&self) -> (Vec<SettingsHitItem>, f32) {
        let shell = self.settings_shell_rect();
        let rail_w = self.settings_rail_width();
        let c = self.settings_content_rect();
        let h = c.h.max(240.0);

        let mut items = Vec::with_capacity(40);

        // 1. Fixed Left Category Rail (7 items: General, Display, Audio, Bluetooth, Car, System, About)
        let rail_pad_l = (rail_w * 0.065).max(8.0);
        let rail_pad_r = (rail_w * 0.057).max(7.0);
        let rail_pad_t = (shell.h * 0.043).max(14.0);
        let tab_h = shell.h * 0.104;
        let tab_gap = shell.h * 0.011;
        let tab_w = (rail_w - rail_pad_l - rail_pad_r).max(60.0);
        for t in 0..settings_id::TAB_COUNT {
            let ty = shell.y + rail_pad_t + t as f32 * (tab_h + tab_gap);
            items.push(SettingsHitItem {
                id: settings_id::TAB_BASE + t as i32,
                rect: Rect::new(shell.x + rail_pad_l, ty, tab_w, tab_h),
            });
        }

        // 2. Fixed Top-Right Close Pill Button inside right pane header
        let hdr_top = shell.y + (shell.h * 0.017).max(8.0);
        let hdr_h = (shell.h * 0.072).max(34.0);
        let close_h = (hdr_h * 0.80).clamp(26.0, 52.0);
        let close_w = (c.w * 0.140).clamp(close_h * 2.5, c.w * 0.22);
        items.push(SettingsHitItem {
            id: settings_id::CLOSE_SETTINGS,
            rect: Rect::new(
                c.right() - close_w,
                hdr_top + (hdr_h - close_h) * 0.42,
                close_w,
                close_h,
            ),
        });

        // 3. Active Category Content Area
        let gap_x = (c.w * 0.0115).max(7.0);
        let gap_y = (h * 0.015).max(5.0);
        let sec1_hdr = h * 0.050;
        let sec_hdr = h * 0.044;
        let sec_gap = h * 0.027;
        let row_h = h * 0.088;
        let ota_h = h * 0.118;

        let mut y = c.y;

        match self.settings_tab {
            0 => {
                // === TAB 0: GENERAL (Appearance & Wallpaper + Automation & Apps + GitHub OTA) ===
                let sec1_hdr_0 = (h * 0.098).max(38.0).min(h * 0.118);
                let gal_gap = (h * 0.012).max(5.0);
                let gal_h = (sec1_hdr_0 - gal_gap).max(32.0).min(sec1_hdr_0 - 2.0);
                let gal_w_min = (gal_h * 3.6).min(c.w * 0.34);
                let gal_w_max = (gal_h * 5.2).min(c.w * 0.34).max(gal_w_min);
                let gal_w = (c.w * 0.25).max(gal_w_min).min(gal_w_max);
                let gal_y = y + ((sec1_hdr_0 - gal_h - gal_gap * 0.6).max(0.0) * 0.5);
                let wp_h_0 = h * 0.228;
                let sw_h_0 = h * 0.082;
                let gap_y_0 = (h * 0.020).max(6.0);
                let sec_gap_0 = h * 0.036;
                let sec_hdr_0 = h * 0.050;
                let row_h_0 = h * 0.116;
                let ota_gap_0 = h * 0.040;
                let ota_h_0 = h * 0.146;

                items.push(SettingsHitItem {
                    id: settings_id::BG_GALLERY,
                    rect: Rect::new(
                        c.right() - gal_w,
                        gal_y,
                        gal_w,
                        gal_h,
                    ),
                });
                y += sec1_hdr_0;

                // Section 1: 6 Wallpaper Preview Cards (Pure Black, Pioneer Glass, Carbon, Crimson, Emerald, Galaxy)
                let card_w = (c.w - gap_x * 5.0) / 6.0;
                let bg_ids = [
                    settings_id::BG_BLACK,
                    settings_id::BG_MIDNIGHT,
                    settings_id::BG_CARBON,
                    settings_id::BG_CRIMSON,
                    settings_id::BG_EMERALD,
                    settings_id::BG_GALAXY,
                ];
                for (i, &id) in bg_ids.iter().enumerate() {
                    items.push(SettingsHitItem {
                        id,
                        rect: Rect::new(c.x + i as f32 * (card_w + gap_x), y, card_w, wp_h_0),
                    });
                }
                y += wp_h_0 + gap_y_0;

                // 6 Tint Swatch Pills directly aligned beneath wallpaper cards
                for i in 0..6 {
                    items.push(SettingsHitItem {
                        id: settings_id::SWATCH_BASE + i as i32,
                        rect: Rect::new(c.x + i as f32 * (card_w + gap_x), y, card_w, sw_h_0),
                    });
                }
                y += sw_h_0 + sec_gap_0 + sec_hdr_0;

                // Section 2: Automation & Apps
                // Row 1: 3 equal-width switch cards (Auto-Open DSP, Auto-Open Map, Auto Check Update)
                let auto_gap = (c.w * 0.014).max(8.0);
                let third_w = (c.w - auto_gap * 2.0) / 3.0;
                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_DSP,
                    rect: Rect::new(c.x, y, third_w, row_h_0),
                });
                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_MAP,
                    rect: Rect::new(c.x + third_w + auto_gap, y, third_w, row_h_0),
                });
                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_OTA,
                    rect: Rect::new(
                        c.x + (third_w + auto_gap) * 2.0,
                        y,
                        (c.right() - (c.x + (third_w + auto_gap) * 2.0)).max(80.0),
                        row_h_0,
                    ),
                });
                y += row_h_0 + gap_y_0;

                // Row 2: 5 asymmetric cards matching exact preview ratios
                // [DSP / EQ] [Wavelet] [Map App] [Phone App] [Over Vol / 13-Band EQ (wider amber highlight)]
                let r2_gap = (c.w * 0.0124).max(7.0);
                let r2_avail = c.w - r2_gap * 4.0;
                let r2_weights = [0.163_f32, 0.157, 0.168, 0.185, 0.327];
                let r2_ids = [
                    settings_id::PICK_DSP_APP,
                    settings_id::LAUNCH_WAVELET_EQ,
                    settings_id::PICK_MAP_APP,
                    settings_id::PICK_BT_PHONE_APP,
                    if self.local_device_telemetry {
                        settings_id::CYCLE_OVER_VOLUME
                    } else {
                        settings_id::OPEN_PAGE2_EQ
                    },
                ];
                let mut rx = c.x;
                for i in 0..5 {
                    let w_i = if i == 4 {
                        (c.right() - rx).max(80.0)
                    } else {
                        r2_avail * r2_weights[i]
                    };
                    items.push(SettingsHitItem {
                        id: r2_ids[i],
                        rect: Rect::new(rx, y, w_i, row_h_0),
                    });
                    rx += w_i + r2_gap;
                }
                y += row_h_0 + ota_gap_0;

                // Full-width GitHub OTA Software Update bar
                items.push(SettingsHitItem {
                    id: settings_id::OTA_UPDATE,
                    rect: Rect::new(c.x, y, c.w, ota_h_0),
                });
                y += ota_h_0;
            }
            1 => {
                // === TAB 1: DISPLAY (Appearance & Wallpaper + Custom Gallery + Video Live Wallpaper + 2x4 Display & System) ===
                let wp_h_1 = h * 0.158;
                let sw_h_1 = h * 0.058;
                let gap_y_1 = (h * 0.015).max(5.0);
                let gal_h_1 = h * 0.118;
                let sec_gap_1 = h * 0.024;
                let sec_hdr_1 = h * 0.042;
                let lw_h_1 = h * 0.108;
                let row_h_1 = h * 0.105;

                y += sec1_hdr;
                let card_w = (c.w - gap_x * 5.0) / 6.0;
                let bg_ids = [
                    settings_id::BG_BLACK,
                    settings_id::BG_MIDNIGHT,
                    settings_id::BG_CARBON,
                    settings_id::BG_CRIMSON,
                    settings_id::BG_EMERALD,
                    settings_id::BG_GALAXY,
                ];
                for (i, &id) in bg_ids.iter().enumerate() {
                    items.push(SettingsHitItem {
                        id,
                        rect: Rect::new(c.x + i as f32 * (card_w + gap_x), y, card_w, wp_h_1),
                    });
                }
                y += wp_h_1 + gap_y_1;

                for i in 0..6 {
                    items.push(SettingsHitItem {
                        id: settings_id::SWATCH_BASE + i as i32,
                        rect: Rect::new(c.x + i as f32 * (card_w + gap_x), y, card_w, sw_h_1),
                    });
                }
                y += sw_h_1 + gap_y_1;

                // Custom Gallery Image Wallpaper Picker (tall, easy-to-tap full-width card)
                items.push(SettingsHitItem {
                    id: settings_id::BG_GALLERY,
                    rect: Rect::new(c.x, y, c.w, gal_h_1),
                });
                y += gal_h_1 + sec_gap_1 + sec_hdr_1;

                // Section 2: Video Live Wallpaper (Master Toggle, Video Picker, Resolution Auto..4K, FPS 30/60)
                let lw_gap = (c.w * 0.012).max(7.0);
                let lw_avail = c.w - lw_gap * 3.0;
                let lw_weights = [0.34_f32, 0.24, 0.22, 0.20];
                let lw_ids = [
                    settings_id::TOGGLE_LIVE_WP,
                    settings_id::PICK_LIVE_WP_VIDEO,
                    settings_id::CYCLE_LIVE_WP_RES,
                    settings_id::CYCLE_LIVE_WP_FPS,
                ];
                let mut lwx = c.x;
                for i in 0..4 {
                    let w_i = if i == 3 {
                        (c.right() - lwx).max(72.0)
                    } else {
                        lw_avail * lw_weights[i]
                    };
                    items.push(SettingsHitItem {
                        id: lw_ids[i],
                        rect: Rect::new(lwx, y, w_i, lw_h_1),
                    });
                    lwx += w_i + lw_gap;
                }
                y += lw_h_1 + sec_gap_1 + sec_hdr_1;

                // Section 3: Display & System (2 rows x 4 proportional columns)
                let d_gap = (c.w * 0.0116).max(7.0);
                let d_avail = c.w - d_gap * 3.0;
                let d_weights = [0.276_f32, 0.244, 0.238, 0.242];
                let sys_rows = [
                    [
                        settings_id::EDIT_HOME_GRID,
                        settings_id::EDIT_PAGE3_GRID,
                        settings_id::TOGGLE_24H,
                        settings_id::TOGGLE_CELSIUS,
                    ],
                    [
                        settings_id::SET_DEFAULT_LAUNCHER,
                        settings_id::MEDIA_ACCESS,
                        settings_id::SYSTEM_SETTINGS,
                        settings_id::RESET_GRIDS,
                    ],
                ];
                for row_ids in &sys_rows {
                    let mut dx = c.x;
                    for col in 0..4 {
                        let w_c = if col == 3 {
                            (c.right() - dx).max(80.0)
                        } else {
                            d_avail * d_weights[col]
                        };
                        items.push(SettingsHitItem {
                            id: row_ids[col],
                            rect: Rect::new(dx, y, w_c, row_h_1),
                        });
                        dx += w_c + d_gap;
                    }
                    y += row_h_1 + gap_y_1;
                }
                y -= gap_y_1;
            }
            2 => {
                // === TAB 2: AUDIO (EQ ON/OFF, Auto-Open DSP, DSP Picker, Wavelet, 13-Band EQ, Conditional Detected DSP, Over-Volume) ===
                y += sec1_hdr;
                let half_w = (c.w - gap_x * 1.4) * 0.5;
                let r_big = if self.dsp_detected { row_h * 1.04 } else { row_h * 1.12 };
                let g_y = if self.dsp_detected { gap_y * 1.05 } else { gap_y * 1.35 };
                let s_gap = if self.dsp_detected { sec_gap * 0.72 } else { sec_gap };
                let s_hdr = if self.dsp_detected { sec_hdr * 0.90 } else { sec_hdr };

                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_EQ_ENABLED,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_DSP,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + g_y;

                items.push(SettingsHitItem {
                    id: settings_id::PICK_DSP_APP,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::LAUNCH_WAVELET_EQ,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + g_y;

                items.push(SettingsHitItem {
                    id: settings_id::OPEN_PAGE2_EQ,
                    rect: Rect::new(c.x, y, c.w, r_big),
                });
                y += r_big + s_gap + s_hdr;

                // Strictly conditional: ONLY show Detected Hardware / System DSP card when a real DSP is detected!
                if self.dsp_detected {
                    let dsp_h = r_big * 1.08;
                    items.push(SettingsHitItem {
                        id: settings_id::DETECTED_DSP_CARD,
                        rect: Rect::new(c.x, y, c.w, dsp_h),
                    });
                    y += dsp_h + s_gap + s_hdr;
                }

                if self.local_device_telemetry {
                    items.push(SettingsHitItem {
                        id: settings_id::CYCLE_OVER_VOLUME,
                        rect: Rect::new(c.x, y, c.w, r_big * 1.04),
                    });
                    y += r_big * 1.04;
                } else {
                    items.push(SettingsHitItem {
                        id: settings_id::SYSTEM_SETTINGS,
                        rect: Rect::new(c.x, y, c.w, r_big),
                    });
                    y += r_big;
                }
            }
            3 => {
                // === TAB 3: BLUETOOTH & CONNECTIVITY ===
                y += sec1_hdr;
                let half_w = (c.w - gap_x * 1.4) * 0.5;
                let r_big = row_h * 1.18;

                items.push(SettingsHitItem {
                    id: settings_id::OPEN_BLUETOOTH_SYS,
                    rect: Rect::new(c.x, y, c.w, r_big * 1.08),
                });
                y += r_big * 1.08 + gap_y * 1.4;

                items.push(SettingsHitItem {
                    id: settings_id::PICK_BT_PHONE_APP,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::OPEN_WIFI_SYS,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + gap_y * 1.4;

                items.push(SettingsHitItem {
                    id: settings_id::MEDIA_ACCESS,
                    rect: Rect::new(c.x, y, c.w, r_big),
                });
                y += r_big;
            }
            4 => {
                // === TAB 4: CAR & DRIVING AUTOMATION ===
                y += sec1_hdr;
                let half_w = (c.w - gap_x * 1.4) * 0.5;
                let r_big = row_h * 1.16;

                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_DSP,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::TOGGLE_AUTO_MAP,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + gap_y * 1.4;

                items.push(SettingsHitItem {
                    id: settings_id::PICK_MAP_APP,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::PICK_BT_PHONE_APP,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + sec_gap + sec_hdr;

                items.push(SettingsHitItem {
                    id: settings_id::EDIT_HOME_GRID,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::SET_DEFAULT_LAUNCHER,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + gap_y * 1.4;

                items.push(SettingsHitItem {
                    id: settings_id::RESET_GRIDS,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                if !self.local_device_telemetry {
                    items.push(SettingsHitItem {
                        id: settings_id::TOGGLE_KEEP_BT_AUDIO_BG,
                        rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                    });
                }
                y += r_big;
            }
            5 => {
                // === TAB 5: SYSTEM & UPDATES ===
                y += sec1_hdr;
                let half_w = (c.w - gap_x * 1.4) * 0.5;
                let r_big = row_h * 1.16;

                items.push(SettingsHitItem {
                    id: settings_id::OTA_UPDATE,
                    rect: Rect::new(c.x, y, c.w, ota_h * 1.15),
                });
                y += ota_h * 1.15 + sec_gap + sec_hdr;

                items.push(SettingsHitItem {
                    id: settings_id::SET_DEFAULT_LAUNCHER,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::MEDIA_ACCESS,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + gap_y * 1.4;

                items.push(SettingsHitItem {
                    id: settings_id::SYSTEM_SETTINGS,
                    rect: Rect::new(c.x, y, half_w, r_big),
                });
                items.push(SettingsHitItem {
                    id: settings_id::RESET_GRIDS,
                    rect: Rect::new(c.x + half_w + gap_x * 1.4, y, half_w, r_big),
                });
                y += r_big + gap_y * 1.8;

                // Full-width Factory Reset (Reset All) danger card with confirmation modal
                items.push(SettingsHitItem {
                    id: settings_id::RESET_ALL,
                    rect: Rect::new(c.x, y, c.w, r_big),
                });
                y += r_big;
            }
            _ => {
                // === TAB 6: ABOUT DRIVER-OS ===
                // Hero info card drawn by LauncherView in upper 70%, live OTA check card anchored at bottom
                let ota_y = c.bottom() - ota_h * 1.12;
                items.push(SettingsHitItem {
                    id: settings_id::OTA_UPDATE,
                    rect: Rect::new(c.x, ota_y, c.w, ota_h * 1.12),
                });
                y = ota_y + ota_h * 1.12;
            }
        }

        (items, (y - c.y).max(0.0))
    }

    fn hit_app_grid_item(&self, x: f32, y: f32) -> Option<usize> {
        let c = self.layout.modal_content;
        if !c.contains(x, y) {
            return None;
        }
        let cols = self.app_grid_cols();
        let cell_w = c.w / cols as f32;
        let cell_h = self.app_grid_cell_height();
        let rel_x = x - c.x;
        let rel_y = (y - c.y) + self.overlay_scroll.scroll_y;
        if rel_x < 0.0 || rel_y < 0.0 {
            return None;
        }
        let col = (rel_x / cell_w) as usize;
        let row = (rel_y / cell_h) as usize;
        if col >= cols {
            return None;
        }
        let idx = row * cols + col;
        let total = self.installed_apps.len() + self.picker_extra_count();
        if idx < total {
            Some(idx)
        } else {
            None
        }
    }

    fn handle_overlay_tap(&mut self, x: f32, y: f32) {
        if self.overlay == Overlay::Settings {
            // Factory Reset confirmation dialog captures all taps while open
            if self.reset_confirm_open {
                let dlg = self.reset_dialog_rect();
                let (cancel_btn, confirm_btn) = self.reset_dialog_buttons();
                if confirm_btn.contains(x, y) {
                    self.handle_settings_item(settings_id::RESET_CONFIRM_YES);
                } else if cancel_btn.contains(x, y) || !dlg.contains(x, y) {
                    self.handle_settings_item(settings_id::RESET_CONFIRM_CANCEL);
                }
                return;
            }

            // Top bar clock stays live even while Settings is open
            if self.layout.clock_rect.w > 0.0 && self.layout.clock_rect.contains(x, y) {
                self.config.use_24h = !self.config.use_24h;
                self.save_config();
                self.show_toast(if self.config.use_24h {
                    "Clock: 24-Hour"
                } else {
                    "Clock: 12-Hour"
                });
                return;
            }
            // Bottom pagination dots & < 1/3 > close Settings and navigate cleanly
            for i in 0..3 {
                if self.layout.page_dots[i].contains(x, y) {
                    self.overlay = Overlay::None;
                    self.pager.snap_to(i);
                    return;
                }
            }
            if self.layout.prev_page_btn.contains(x, y) {
                self.overlay = Overlay::None;
                if self.pager.target_page > 0 {
                    self.pager.snap_to(self.pager.target_page - 1);
                }
                return;
            }
            if self.layout.next_page_btn.contains(x, y) {
                self.overlay = Overlay::None;
                if self.pager.target_page < 2 {
                    self.pager.snap_to(self.pager.target_page + 1);
                }
                return;
            }
            // Tap outside Settings cockpit container (e.g., brand logo / empty top/bottom chrome) closes Settings
            if !self.settings_shell_rect().contains(x, y) {
                self.overlay = Overlay::None;
                return;
            }

            let (items, _) = self.compute_settings_layout();
            // 1. Fixed chrome items (7 left tabs + Close pill) do NOT scroll
            for item in &items {
                let is_fixed = (settings_id::TAB_BASE
                    ..settings_id::TAB_BASE + settings_id::TAB_COUNT as i32)
                    .contains(&item.id)
                    || item.id == settings_id::CLOSE_SETTINGS;
                if is_fixed && item.rect.contains(x, y) {
                    self.handle_settings_item(item.id);
                    return;
                }
            }
            // 2. Active tab content items
            let sy = y + self.overlay_scroll.scroll_y;
            for item in &items {
                let is_fixed = (settings_id::TAB_BASE
                    ..settings_id::TAB_BASE + settings_id::TAB_COUNT as i32)
                    .contains(&item.id)
                    || item.id == settings_id::CLOSE_SETTINGS;
                if !is_fixed && item.rect.contains(x, sy) {
                    self.handle_settings_item(item.id);
                    return;
                }
            }
            return;
        }

        // AppDrawer / AppPicker: Close button or tap outside modal closes overlay
        if self.layout.modal_close_btn.contains(x, y) || !self.layout.modal_panel.contains(x, y) {
            self.overlay = Overlay::None;
            return;
        }

        match self.overlay {
            Overlay::AppDrawer => {
                if let Some(idx) = self.hit_app_grid_item(x, y) {
                    if let Some(app) = self.installed_apps.get(idx).cloned() {
                        self.overlay = Overlay::None;
                        self.push_action(action_kind::LAUNCH_PACKAGE, app.package_name);
                    }
                }
            }
            Overlay::AppPicker(target) => {
                if let Some(idx) = self.hit_app_grid_item(x, y) {
                    self.handle_picker_selection(target, idx);
                }
            }
            Overlay::Settings | Overlay::None => {}
        }
    }

    fn handle_picker_selection(&mut self, target: PickerTarget, grid_idx: usize) {
        let extra = self.picker_extra_count();
        match target {
            PickerTarget::HomeSlot(slot_idx) => {
                if grid_idx == 0 {
                    let _ = self.config.set_home_slot(slot_idx, None);
                    self.save_config();
                    self.show_toast(format!("Cleared Home slot {}", slot_idx + 1));
                } else if grid_idx == 1 {
                    let _ = self.config.set_home_slot(
                        slot_idx,
                        Some(AppSlot::new(INTERNAL_SETTINGS_PKG, "Settings")),
                    );
                    self.save_config();
                    self.show_toast(format!("Added Settings to slot {}", slot_idx + 1));
                } else if let Some(app) = self.installed_apps.get(grid_idx - extra).cloned() {
                    let _ = self.config.set_home_slot(
                        slot_idx,
                        Some(AppSlot::new(app.package_name, app.label.clone())),
                    );
                    self.save_config();
                    self.show_toast(format!("Added {} to slot {}/7", app.label, slot_idx + 1));
                }
                self.overlay = Overlay::None;
            }
            PickerTarget::Page3Slot(slot_idx) => {
                if grid_idx == 0 {
                    let _ = self.config.set_page3_slot(slot_idx, None);
                    self.save_config();
                    self.show_toast(format!("Cleared Page 3 slot {}", slot_idx + 1));
                } else if grid_idx == 1 {
                    let _ = self.config.set_page3_slot(
                        slot_idx,
                        Some(AppSlot::new(INTERNAL_SETTINGS_PKG, "Settings")),
                    );
                    self.save_config();
                    self.show_toast(format!("Added Settings to slot {}", slot_idx + 1));
                } else if let Some(app) = self.installed_apps.get(grid_idx - extra).cloned() {
                    let _ = self.config.set_page3_slot(
                        slot_idx,
                        Some(AppSlot::new(app.package_name, app.label.clone())),
                    );
                    self.save_config();
                    self.show_toast(format!("Added {} to Page 3 slot {}/7", app.label, slot_idx + 1));
                }
                self.overlay = Overlay::None;
            }
            PickerTarget::DspApp => {
                if let Some(app) = self.installed_apps.get(grid_idx).cloned() {
                    self.config.dsp_package = app.package_name;
                    self.config.dsp_label = app.label.clone();
                    self.save_config();
                    self.show_toast(format!("Page 2 DSP/EQ set to {}", app.label));
                }
                self.overlay = Overlay::None;
            }
            PickerTarget::MapApp => {
                if let Some(app) = self.installed_apps.get(grid_idx).cloned() {
                    self.config.map_package = app.package_name;
                    self.config.map_label = app.label.clone();
                    self.save_config();
                    self.show_toast(format!("Page 3 Map App set to {}", app.label));
                }
                self.overlay = Overlay::None;
            }
            PickerTarget::BtPhoneApp => {
                if let Some(app) = self.installed_apps.get(grid_idx).cloned() {
                    self.config.bt_phone_package = app.package_name.clone();
                    self.config.bt_phone_label = app.label.clone();
                    self.config.phone_package = app.package_name;
                    self.save_config();
                    self.show_toast(format!("Car BT / Phone App set to {}", app.label));
                }
                self.overlay = Overlay::None;
            }
        }
    }

    fn disable_live_wp_if_active(&mut self) {
        if self.config.live_wp_enabled {
            self.config.live_wp_enabled = false;
            self.live_wp_trim_fallback = false;
            self.emit_live_wallpaper_state();
        }
    }

    fn handle_settings_item(&mut self, id: i32) {
        match id {
            settings_id::BG_BLACK => {
                self.config.bg_mode = BgMode::PureBlack;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Pure Black");
            }
            settings_id::BG_MIDNIGHT => {
                self.config.bg_mode = BgMode::MidnightBlue;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Midnight Blue");
            }
            settings_id::BG_CARBON => {
                self.config.bg_mode = BgMode::CarbonFiber;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Carbon Fiber");
            }
            settings_id::BG_CRIMSON => {
                self.config.bg_mode = BgMode::CrimsonSport;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Crimson Sport");
            }
            settings_id::BG_EMERALD => {
                self.config.bg_mode = BgMode::EmeraldNight;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Emerald");
            }
            settings_id::BG_GALAXY => {
                self.config.bg_mode = BgMode::Galaxy;
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background: Galaxy");
            }
            settings_id::BG_GALLERY => {
                self.push_action(action_kind::PICK_GALLERY_IMAGE, String::new());
            }
            id if (settings_id::SWATCH_BASE..settings_id::SWATCH_BASE + 6).contains(&id) => {
                let idx = (id - settings_id::SWATCH_BASE) as usize;
                let color = SOLID_COLOR_SWATCHES[idx];
                self.config.bg_solid_color = color;
                self.config.bg_mode = if color == 0xFF000000 {
                    BgMode::PureBlack
                } else {
                    BgMode::SolidColor
                };
                self.disable_live_wp_if_active();
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.show_toast("Background color updated");
            }
            settings_id::TOGGLE_LIVE_WP => {
                self.live_wp_trim_fallback = false;
                if !self.config.live_wp_enabled && !self.live_wp_has_video {
                    // Video-only mode: open video picker directly if no video has been selected yet
                    self.push_action(action_kind::PICK_LIVE_VIDEO, String::new());
                    self.show_toast("Select a video for Live Wallpaper...");
                } else {
                    self.config.live_wp_enabled = !self.config.live_wp_enabled;
                    self.config.live_wp_source = 1;
                    self.save_config();
                    self.emit_live_wallpaper_state();
                    if self.config.live_wp_enabled {
                        self.show_toast(format!(
                            "Live Wallpaper: ON (Video · {} FPS)",
                            self.effective_live_wp_fps()
                        ));
                    } else {
                        self.show_toast("Live Wallpaper: OFF (Static Wallpaper)");
                    }
                }
            }
            settings_id::PICK_LIVE_WP_VIDEO => {
                self.push_action(action_kind::PICK_LIVE_VIDEO, String::new());
            }
            settings_id::CYCLE_LIVE_WP_FPS => {
                let next_fps = if self.effective_live_wp_fps() <= 30 { 60 } else { 30 };
                self.config.live_wp_fps = next_fps;
                self.save_config();
                self.emit_live_wallpaper_state();
                self.show_toast(format!("Live Wallpaper FPS: {} FPS", next_fps));
            }
            settings_id::CYCLE_LIVE_WP_RES => {
                let next_res = (self.config.live_wp_res + 1) % 7;
                self.config.live_wp_res = next_res;
                self.save_config();
                self.emit_live_wallpaper_state();
                let desc = match next_res {
                    0 => "Auto (Recommended)",
                    1 => "Original (Source Quality)",
                    2 => "360p (640x360 · Ultra-Light)",
                    3 => "480p (854x480)",
                    4 => "720p (1280x720)",
                    5 => "1080p (1920x1080 Full HD)",
                    _ => "4K (3840x2160 Ultra HD)",
                };
                self.show_toast(format!("Video Resolution: {}", desc));
            }
            settings_id::TOGGLE_AUTO_DSP => {
                self.config.auto_launch_dsp = !self.config.auto_launch_dsp;
                self.save_config();
            }
            settings_id::TOGGLE_EQ_ENABLED => {
                self.toggle_eq_enabled();
            }
            settings_id::DETECTED_DSP_CARD => {
                self.overlay = Overlay::None;
                if !self.dsp_detected_pkg.is_empty() {
                    self.push_action(action_kind::LAUNCH_PACKAGE, self.dsp_detected_pkg.clone());
                } else if !self.config.dsp_package.is_empty() {
                    self.push_action(action_kind::LAUNCH_DSP, self.config.dsp_package.clone());
                } else {
                    self.push_action(action_kind::OPEN_SYSTEM_SETTINGS, String::new());
                }
            }
            settings_id::PICK_DSP_APP => {
                self.open_overlay(Overlay::AppPicker(PickerTarget::DspApp));
            }
            settings_id::TOGGLE_AUTO_MAP => {
                self.config.auto_launch_map = !self.config.auto_launch_map;
                self.save_config();
            }
            settings_id::TOGGLE_AUTO_OTA => {
                self.config.auto_check_ota = !self.config.auto_check_ota;
                self.save_config();
                self.push_action(
                    action_kind::SET_AUTO_OTA,
                    if self.config.auto_check_ota { "1".to_string() } else { "0".to_string() },
                );
                self.show_toast(if self.config.auto_check_ota {
                    "Auto Check Update: ON (Every 60s · Low Data)"
                } else {
                    "Auto Check Update: OFF"
                });
            }
            settings_id::TOGGLE_KEEP_BT_AUDIO_BG => {
                self.config.keep_bt_audio_bg = !self.config.keep_bt_audio_bg;
                self.save_config();
                self.push_action(
                    action_kind::SET_KEEP_BT_AUDIO_BG,
                    if self.config.keep_bt_audio_bg { "1".to_string() } else { "0".to_string() },
                );
                self.show_toast(if self.config.keep_bt_audio_bg {
                    "BT Audio Background Keep-Alive: ON"
                } else {
                    "BT Audio Background Keep-Alive: OFF"
                });
            }
            settings_id::PICK_MAP_APP => {
                self.open_overlay(Overlay::AppPicker(PickerTarget::MapApp));
            }
            settings_id::PICK_BT_PHONE_APP => {
                self.open_overlay(Overlay::AppPicker(PickerTarget::BtPhoneApp));
            }
            settings_id::LAUNCH_WAVELET_EQ => {
                if let Some(w) = self
                    .installed_apps
                    .iter()
                    .find(|a| a.package_name.to_ascii_lowercase().contains("wavelet"))
                    .cloned()
                {
                    self.overlay = Overlay::None;
                    self.push_action(action_kind::LAUNCH_PACKAGE, w.package_name);
                } else if !self.config.dsp_package.is_empty() {
                    self.overlay = Overlay::None;
                    self.push_action(action_kind::LAUNCH_DSP, self.config.dsp_package.clone());
                } else {
                    self.overlay = Overlay::None;
                    self.pager.snap_to(1);
                    self.show_toast("Opened Built-in 13-Band EQ");
                }
            }
            settings_id::CYCLE_OVER_VOLUME => {
                let next = match self.config.over_volume_max_pct {
                    0 => 150,
                    150 => 200,
                    200 => 250,
                    250 => 300,
                    300 => 400,
                    400 => 100,
                    _ => 0,
                };
                self.config.over_volume_max_pct = next;
                let eff = self.effective_volume_max_pct();
                if self.volume_pct > eff {
                    self.volume_pct = eff;
                }
                self.save_config();
                self.push_action(action_kind::SET_OVER_VOLUME_MAX, eff.to_string());
                let msg = if next == 0 {
                    format!("Over Volume: Auto ({}%)", eff)
                } else if next == 100 {
                    "Over Volume: Off (100%)".to_string()
                } else {
                    format!("Over Volume Max: {}%", eff)
                };
                self.show_toast(msg);
            }
            settings_id::EDIT_HOME_GRID => {
                self.overlay = Overlay::None;
                self.pager.snap_to(0);
                self.edit_mode = true;
                self.show_toast("Edit Home Grid (Max 7 slots)");
            }
            settings_id::EDIT_PAGE3_GRID => {
                self.overlay = Overlay::None;
                self.show_toast("Refreshing weather...");
                self.push_action(action_kind::REFRESH_WEATHER, String::new());
            }
            settings_id::TOGGLE_24H => {
                self.config.use_24h = !self.config.use_24h;
                self.save_config();
            }
            settings_id::TOGGLE_CELSIUS => {
                self.config.use_celsius = !self.config.use_celsius;
                self.save_config();
            }
            settings_id::SET_DEFAULT_LAUNCHER => {
                self.overlay = Overlay::None;
                self.push_action(action_kind::OPEN_HOME_SETTINGS, String::new());
            }
            settings_id::MEDIA_ACCESS => {
                self.overlay = Overlay::None;
                self.push_action(action_kind::OPEN_NOTIFICATION_ACCESS, String::new());
            }
            settings_id::SYSTEM_SETTINGS => {
                self.overlay = Overlay::None;
                self.push_action(action_kind::OPEN_SYSTEM_SETTINGS, String::new());
            }
            settings_id::RESET_GRIDS => {
                self.config.home_slots = build_default_home_slots(&self.installed_apps);
                self.config.page3_slots =
                    build_default_page3_slots(&self.installed_apps, &self.config.map_package);
                self.save_config();
                self.show_toast("Default 7-slot grids restored");
            }
            settings_id::OTA_UPDATE => {
                self.push_action(action_kind::OTA_ACTION, String::new());
            }
            settings_id::OPEN_BLUETOOTH_SYS => {
                self.overlay = Overlay::None;
                self.push_action(action_kind::OPEN_BLUETOOTH, self.config.bt_phone_package.clone());
            }
            settings_id::OPEN_WIFI_SYS => {
                self.overlay = Overlay::None;
                self.push_action(action_kind::OPEN_WIFI, String::new());
            }
            settings_id::OPEN_PAGE2_EQ => {
                self.overlay = Overlay::None;
                self.pager.snap_to(1);
            }
            settings_id::CLOSE_SETTINGS => {
                self.reset_confirm_open = false;
                self.overlay = Overlay::None;
            }
            settings_id::RESET_ALL => {
                self.reset_confirm_open = true;
            }
            settings_id::RESET_CONFIRM_CANCEL => {
                self.reset_confirm_open = false;
            }
            settings_id::RESET_CONFIRM_YES => {
                self.reset_confirm_open = false;
                self.config.bg_mode = BgMode::PureBlack;
                self.config.bg_solid_color = 0xFF000000;
                self.config.bg_image_path.clear();
                self.config.auto_launch_dsp = false;
                self.config.auto_launch_map = false;
                self.config.auto_check_ota = true;
                self.config.keep_bt_audio_bg = true;
                self.config.live_wp_enabled = false;
                self.config.live_wp_source = 1;
                self.config.live_wp_fps = 0;
                self.config.live_wp_res = 0;
                self.live_wp_trim_fallback = false;
                self.config.use_24h = true;
                self.config.use_celsius = true;
                self.config.over_volume_max_pct = 0;
                self.config.eq_enabled = false;
                self.config.eq_preset = 0;
                self.config.eq_bands = [0; EQ_BAND_COUNT];
                self.config.bass_boost = 0;
                self.config.virtualizer = 0;
                self.config.home_slots = build_default_home_slots(&self.installed_apps);
                self.config.page3_slots =
                    build_default_page3_slots(&self.installed_apps, &self.config.map_package);
                let eff = self.effective_volume_max_pct();
                if self.volume_pct > eff {
                    self.volume_pct = eff;
                }
                self.save_config();
                self.push_action(action_kind::REBUILD_BG, String::new());
                self.emit_apply_eq();
                self.push_action(action_kind::SET_AUTO_OTA, "1".to_string());
                self.push_action(action_kind::SET_KEEP_BT_AUDIO_BG, "1".to_string());
                self.emit_live_wallpaper_state();
                if self.local_device_telemetry {
                    self.push_action(action_kind::SET_OVER_VOLUME_MAX, eff.to_string());
                }
                self.show_toast("All settings reset to defaults");
            }
            id if (settings_id::TAB_BASE..settings_id::TAB_BASE + settings_id::TAB_COUNT as i32)
                .contains(&id) =>
            {
                let next_tab = (id - settings_id::TAB_BASE) as usize;
                if self.settings_tab != next_tab {
                    self.settings_tab = next_tab;
                    self.overlay_scroll.reset();
                    self.update_overlay_max_scroll();
                }
            }
            _ => {}
        }
    }

    fn update_eq_band_from_y(&mut self, band: usize, y: f32) {
        let r = self.layout.eq_sliders[band];
        let top = r.y + r.h * 0.10;
        let bot = r.bottom() - r.h * 0.115;
        let span = (bot - top).max(1.0);
        let norm = (1.0 - ((y - top) / span)).clamp(0.0, 1.0);
        let val = ((norm * 200.0) - 100.0).round() as i32;
        if self.config.eq_bands[band] != val {
            self.config.eq_bands[band] = val;
            self.config.eq_preset = 8; // Unsaved Custom
            self.emit_apply_eq();
        }
    }

    fn update_bass_from_x(&mut self, x: f32) {
        let r = self.layout.eq_bass_slider;
        let pad = r.h * 0.18;
        let left = r.x + pad;
        let right = r.right() - pad;
        let norm = ((x - left) / (right - left).max(1.0)).clamp(0.0, 1.0);
        let val = (norm * 100.0).round() as i32;
        if self.config.bass_boost != val {
            self.config.bass_boost = val;
            self.emit_apply_eq();
        }
    }

    fn update_virt_from_x(&mut self, x: f32) {
        let r = self.layout.eq_virt_slider;
        let pad = r.h * 0.18;
        let left = r.x + pad;
        let right = r.right() - pad;
        let norm = ((x - left) / (right - left).max(1.0)).clamp(0.0, 1.0);
        let val = (norm * 100.0).round() as i32;
        if self.config.virtualizer != val {
            self.config.virtualizer = val;
            self.emit_apply_eq();
        }
    }

    fn emit_apply_eq(&mut self) {
        let mut arg = String::with_capacity(72);
        arg.push_str(if self.config.eq_enabled { "1," } else { "0," });
        for i in 0..EQ_BAND_COUNT {
            arg.push_str(&self.config.eq_bands[i].to_string());
            arg.push(',');
        }
        arg.push_str(&self.config.bass_boost.to_string());
        arg.push(',');
        arg.push_str(&self.config.virtualizer.to_string());
        self.push_action(action_kind::APPLY_EQ, arg);
    }

    pub fn effective_live_wp_fps(&self) -> i32 {
        if self.config.live_wp_fps == 30 || self.config.live_wp_fps == 60 {
            self.config.live_wp_fps
        } else if self.live_wp_ram_low {
            30
        } else {
            60
        }
    }

    pub fn emit_live_wallpaper_state(&mut self) {
        let active = self.config.live_wp_enabled && self.live_wp_has_video && !self.live_wp_trim_fallback;
        let payload = format!(
            "{}|1|{}|{}",
            if active { 1 } else { 0 },
            self.effective_live_wp_fps(),
            self.config.live_wp_res.clamp(0, 6)
        );
        self.push_action(action_kind::SET_LIVE_WALLPAPER, payload);
    }

    pub fn update_live_wallpaper_hardware(
        &mut self,
        is_low_ram: bool,
        ram_label: String,
        has_video: bool,
        trim_fallback: bool,
    ) {
        self.live_wp_ram_low = is_low_ram;
        if !ram_label.trim().is_empty() {
            self.live_wp_ram_label = ram_label.trim().to_string();
        }
        self.live_wp_has_video = has_video;
        self.live_wp_trim_fallback = trim_fallback;
        if self.config.live_wp_enabled && !has_video {
            self.config.live_wp_enabled = false;
        }
        if trim_fallback && self.config.live_wp_enabled {
            self.show_toast("Low RAM: Live Wallpaper paused (Static fallback)");
        }
    }

    pub fn on_live_video_ready(&mut self, activate_now: bool) {
        self.live_wp_has_video = true;
        self.live_wp_trim_fallback = false;
        if activate_now {
            self.config.live_wp_source = 1;
            self.config.live_wp_enabled = true;
            self.save_config();
            self.emit_live_wallpaper_state();
            self.show_toast(format!(
                "Video Wallpaper ready ({})",
                if self.live_wp_ram_low { "360p Low-RAM" } else { "720p Standard" }
            ));
        }
    }

    pub fn update_detected_dsp(&mut self, detected: bool, name: String, detail: String, pkg: String) {
        let clean_name = name.trim().to_string();
        self.dsp_detected = detected && !clean_name.is_empty();
        if self.dsp_detected {
            self.dsp_name = clean_name;
            self.dsp_detail = detail.trim().to_string();
            self.dsp_detected_pkg = pkg.trim().to_string();
        } else {
            self.dsp_name.clear();
            self.dsp_detail.clear();
            self.dsp_detected_pkg.clear();
        }
        self.update_overlay_max_scroll();
    }

    pub fn set_device_telemetry_mode(&mut self, local_device: bool) {
        self.local_device_telemetry = local_device;
    }

    pub fn effective_volume_max_pct(&self) -> i32 {
        if !self.local_device_telemetry {
            return 100;
        }
        if self.config.over_volume_max_pct <= 0 {
            self.detected_over_volume_max_pct.clamp(100, 400)
        } else {
            self.config.over_volume_max_pct.clamp(100, 400)
        }
    }

    pub fn set_detected_over_volume_max(&mut self, detected_max_pct: i32) {
        self.detected_over_volume_max_pct = detected_max_pct.clamp(100, 400);
        let eff = self.effective_volume_max_pct();
        if self.volume_pct > eff {
            self.volume_pct = eff;
        }
        if self.local_device_telemetry {
            self.push_action(action_kind::SET_OVER_VOLUME_MAX, eff.to_string());
        }
    }

    pub fn display_bt_name(&self) -> &str {
        if !self.bluetooth.connected {
            return "No-devices";
        }
        if self.bluetooth.device_name.is_empty() {
            return "Phone Connected";
        }
        &self.bluetooth.device_name
    }

    pub fn update_bluetooth(
        &mut self,
        enabled: bool,
        connected: bool,
        device_name: String,
        battery_pct: i32,
        signal_bars: i32,
    ) {
        self.bluetooth.enabled = enabled;
        self.bluetooth.connected = enabled && connected;
        if self.bluetooth.connected {
            let trimmed = device_name.trim();
            let low = trimmed.to_ascii_lowercase();
            let is_junk = trimmed.is_empty()
                || low == "nobody"
                || low == "not provided"
                || low == "null"
                || low == "none"
                || low == "unknown"
                || low == "no-devices"
                || low == "no devices"
                || low == "no device"
                || low == "disconnected";
            self.bluetooth.device_name = if is_junk {
                "Phone Connected".to_string()
            } else {
                trimmed.to_string()
            };
            self.bluetooth.battery_pct = if battery_pct < 0 {
                -1
            } else {
                battery_pct.clamp(0, 100)
            };
            self.bluetooth.signal_bars = if signal_bars < 0 {
                -1
            } else {
                signal_bars.clamp(0, 4)
            };
        } else {
            self.bluetooth.device_name = "No-devices".to_string();
            if self.local_device_telemetry {
                // Standard Android Edition: Battery % & Cellular Signal come directly from this device even when BT is off
                self.bluetooth.battery_pct = if battery_pct < 0 {
                    -1
                } else {
                    battery_pct.clamp(0, 100)
                };
                self.bluetooth.signal_bars = if signal_bars < 0 {
                    -1
                } else {
                    signal_bars.clamp(0, 4)
                };
            } else {
                self.bluetooth.battery_pct = -1;
                self.bluetooth.signal_bars = -1;
                self.last_call = CallState::default();
            }
        }
    }

    pub fn is_valid_call_display(raw: &str) -> bool {
        let s = raw.trim();
        if s.is_empty() {
            return false;
        }
        let low = s.to_ascii_lowercase();
        if matches!(
            low.as_str(),
            "nobody"
                | "not provided"
                | "null"
                | "none"
                | "unknown"
                | "<unknown>"
                | "no device"
                | "no-device"
                | "no devices"
                | "no-devices"
                | "not connected"
                | "disconnected"
                | "private"
                | "private number"
                | "withheld"
                | "blocked"
                | "anonymous"
                | "quick dial"
                | "tap to call"
                | "-1"
                | "-2"
                | "-3"
        ) {
            return false;
        }
        let mut letters = 0usize;
        let mut digits = 0usize;
        let mut has_dial_sym = false;
        for ch in s.chars() {
            if ch.is_alphabetic() {
                letters += 1;
            } else if ch.is_ascii_digit() {
                digits += 1;
            } else if ch == '*' || ch == '#' {
                has_dial_sym = true;
            }
        }
        letters >= 1 || digits >= 3 || (has_dial_sym && digits >= 1)
    }

    pub fn update_last_call(&mut self, number: String, date_str: String, call_type: i32) {
        let trimmed = number.trim();
        if (!self.local_device_telemetry && !self.bluetooth.connected) || trimmed.is_empty() {
            self.last_call = CallState::default();
            return;
        }
        // Strictly accept ONLY received (1) or dialed (2) calls with a valid saved contact name or >=3-digit phone number
        if (call_type != 1 && call_type != 2) || !Self::is_valid_call_display(trimmed) {
            return;
        }
        self.last_call.number = trimmed.to_string();
        self.last_call.date_str = date_str.trim().to_string();
        self.last_call.call_type = call_type;
    }

    pub fn update_wifi(&mut self, enabled: bool, connected: bool, level: i32) {
        self.wifi.enabled = enabled;
        self.wifi.connected = enabled && connected;
        self.wifi.level = if !enabled {
            -1
        } else if !self.wifi.connected {
            0
        } else {
            level.clamp(1, 4)
        };
    }

    pub fn update_weather(
        &mut self,
        temp_c: i32,
        feels_like_c: i32,
        wmo_code: i32,
        is_day: bool,
        wind_kmh: i32,
        gust_kmh: i32,
        humidity_pct: i32,
        location: String,
        has_data: bool,
    ) {
        self.weather.temp_c = temp_c.clamp(-60, 65);
        self.weather.feels_like_c = feels_like_c.clamp(-70, 75);
        self.weather.wmo_code = wmo_code.clamp(0, 99);
        self.weather.is_day = is_day;
        self.weather.wind_kmh = wind_kmh.clamp(0, 250);
        self.weather.gust_kmh = gust_kmh.clamp(0, 300);
        self.weather.humidity_pct = if humidity_pct < 0 {
            -1
        } else {
            humidity_pct.clamp(0, 100)
        };
        self.weather.condition_code = WeatherState::classify_condition(
            self.weather.temp_c,
            self.weather.feels_like_c,
            self.weather.wmo_code,
            self.weather.is_day,
            self.weather.wind_kmh,
            self.weather.gust_kmh,
        );
        if !location.is_empty() {
            self.weather.location = location;
        }
        self.weather.has_data = has_data;
    }

    pub fn display_temp(&self) -> i32 {
        if self.config.use_celsius {
            self.weather.temp_c
        } else {
            ((self.weather.temp_c as f32 * 9.0 / 5.0) + 32.0).round() as i32
        }
    }

    pub fn display_feels_like(&self) -> i32 {
        if self.config.use_celsius {
            self.weather.feels_like_c
        } else {
            ((self.weather.feels_like_c as f32 * 9.0 / 5.0) + 32.0).round() as i32
        }
    }

    pub fn update_ota(
        &mut self,
        status: i32,
        progress: i32,
        current_version: String,
        latest_version: String,
        message: String,
    ) {
        let prev_status = self.ota.status;
        let next_status = status.clamp(ota_status::IDLE, ota_status::ERROR);
        self.ota.status = next_status;
        self.ota.progress = progress.clamp(0, 100);
        let cur = current_version.trim();
        if !cur.is_empty() {
            self.ota.current_version = cur.to_string();
        }
        self.ota.latest_version = latest_version.trim().to_string();
        self.ota.message = message.trim().to_string();
        if next_status == ota_status::AVAILABLE
            && prev_status != ota_status::AVAILABLE
            && !self.ota.latest_version.is_empty()
            && self.overlay != Overlay::Settings
        {
            self.show_toast(format!(
                "Update v{} available in Settings",
                self.ota.latest_version
            ));
        }
    }

    pub fn temp_unit(&self) -> &'static str {
        if self.config.use_celsius {
            "°C"
        } else {
            "°F"
        }
    }
}
