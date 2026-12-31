//! Ultra-lightweight persistent configuration for the Rust Car Launcher.
//! Enforces strict grid slot limits (7 slots on Page 1 Home Dock, 7 slots on Page 3 Custom Grid)
//! and defaults to Pure Black (#000000) background on first launch.

use std::fs;
use std::path::Path;

/// Exact grid capacity matching the 7-slot horizontal dock in the reference design.
pub const MAX_HOME_SLOTS: usize = 7;

/// Fixed 7-slot user custom app grid on Page 3.
pub const MAX_PAGE3_SLOTS: usize = 7;

/// Pioneer-grade 13-band graphic EQ (50Hz .. 16kHz).
pub const EQ_BAND_COUNT: usize = 13;

/// 6 built-in presets (Flat, Bass, Rock, Pop, Jazz, Vocal) + 2 user-saveable Custom presets.
pub const EQ_PRESET_COUNT: usize = 8;

/// Internal package identifiers for the 7 default Pioneer automotive dock slots.
pub const INTERNAL_CARPLAY_PKG: &str = "internal://carplay";
pub const INTERNAL_ANDROID_AUTO_PKG: &str = "internal://android_auto";
pub const INTERNAL_DAB_PKG: &str = "internal://dab";
pub const INTERNAL_RADIO_PKG: &str = "internal://radio";
pub const INTERNAL_BT_AUDIO_PKG: &str = "internal://bt_audio";
pub const INTERNAL_PHONE_PKG: &str = "internal://phone";
pub const INTERNAL_SETTINGS_PKG: &str = "internal://settings";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum BgMode {
    /// First-launch default: pure pitch black (#000000) — minimum GPU/RAM/power.
    PureBlack = 0,
    /// Reference photo style: midnight sapphire diagonal light beams.
    MidnightBlue = 1,
    /// Automotive dark carbon fiber weave.
    CarbonFiber = 2,
    /// Deep sport crimson ambient lighting.
    CrimsonSport = 3,
    /// Deep emerald-teal night ambient lighting.
    EmeraldNight = 4,
    /// User-selected custom solid color.
    SolidColor = 5,
    /// User-selected image from device storage (downsampled to screen size).
    CustomImage = 6,
    /// Deep cosmic violet-magenta diagonal nebula light beams.
    Galaxy = 7,
}

impl BgMode {
    pub fn from_i32(v: i32) -> Self {
        match v {
            0 => BgMode::PureBlack,
            1 => BgMode::MidnightBlue,
            2 => BgMode::CarbonFiber,
            3 => BgMode::CrimsonSport,
            4 => BgMode::EmeraldNight,
            5 => BgMode::SolidColor,
            6 => BgMode::CustomImage,
            7 => BgMode::Galaxy,
            _ => BgMode::PureBlack,
        }
    }

    pub fn label(&self) -> &'static str {
        match self {
            BgMode::PureBlack => "Pure Black",
            BgMode::MidnightBlue => "Pioneer Glass",
            BgMode::CarbonFiber => "Carbon",
            BgMode::CrimsonSport => "Crimson",
            BgMode::EmeraldNight => "Emerald",
            BgMode::SolidColor => "Custom Color",
            BgMode::CustomImage => "Gallery Image",
            BgMode::Galaxy => "Galaxy",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppSlot {
    pub package_name: String,
    pub label: String,
}

impl AppSlot {
    pub fn new(package_name: impl Into<String>, label: impl Into<String>) -> Self {
        Self {
            package_name: package_name.into(),
            label: label.into(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct LauncherConfig {
    pub initialized: bool,
    pub bg_mode: BgMode,
    pub bg_solid_color: u32,
    pub bg_image_path: String,
    pub home_slots: [Option<AppSlot>; MAX_HOME_SLOTS],
    pub page3_slots: [Option<AppSlot>; MAX_PAGE3_SLOTS],
    pub dsp_package: String,
    pub dsp_label: String,
    pub auto_launch_dsp: bool,
    pub map_package: String,
    pub map_label: String,
    pub auto_launch_map: bool,
    pub auto_check_ota: bool,
    /// Car Stereo Edition: keep the head unit's native Bluetooth Audio app/service alive in background
    /// across Cold Boot / Restart and ACC OFF -> ACC ON (fixes silent BT A2DP on Alpha Finnix T7 2K / MTK / TS / FYT / XYAuto).
    pub keep_bt_audio_bg: bool,
    pub bt_phone_package: String,
    pub bt_phone_label: String,
    pub bt_music_package: String,
    pub phone_package: String,
    pub voice_package: String,
    pub brand_title: String,
    pub use_24h: bool,
    pub use_celsius: bool,
    pub eq_enabled: bool,
    pub eq_preset: i32,
    pub eq_bands: [i32; EQ_BAND_COUNT], // -100 to +100 (-12dB..+12dB)
    pub bass_boost: i32,                // 0 to 100
    pub virtualizer: i32,               // 0 to 100
    pub custom_eq_1: [i32; EQ_BAND_COUNT],
    pub custom_bass_1: i32,
    pub custom_virt_1: i32,
    pub custom_eq_2: [i32; EQ_BAND_COUNT],
    pub custom_bass_2: i32,
    pub custom_virt_2: i32,
    /// Standard Edition Over-Volume ceiling: 0 = Auto (per-device), 100 = Off, or 150/200/250/300/400.
    pub over_volume_max_pct: i32,
    /// Ultra-Lightweight Video Live Wallpaper (HL8): default OFF (0 overhead), video-only,
    /// fps 0=Auto / 30 / 60, res 0=Auto / 1=Original / 2=360p / 3=480p / 4=720p / 5=1080p / 6=4K.
    pub live_wp_enabled: bool,
    pub live_wp_source: i32,
    pub live_wp_fps: i32,
    pub live_wp_res: i32,
}

impl Default for LauncherConfig {
    fn default() -> Self {
        Self {
            initialized: false,
            // Explicitly pure black (#000000) on first launch!
            bg_mode: BgMode::PureBlack,
            bg_solid_color: 0xFF000000,
            bg_image_path: String::new(),
            home_slots: [None, None, None, None, None, None, None],
            page3_slots: [None, None, None, None, None, None, None],
            dsp_package: String::new(),
            dsp_label: String::new(),
            // Auto-open disabled by default; user can enable in Settings
            auto_launch_dsp: false,
            map_package: String::new(),
            map_label: String::new(),
            auto_launch_map: false,
            // Lightweight zero-body HEAD auto update check enabled by default (toggleable in Settings -> General)
            auto_check_ota: true,
            // Car Stereo Edition: keep OEM BT Audio service/app alive in background across Boot & ACC cycles
            keep_bt_audio_bg: true,
            bt_phone_package: String::new(),
            bt_phone_label: String::new(),
            bt_music_package: String::new(),
            phone_package: String::new(),
            voice_package: String::new(),
            brand_title: "Driver-os".to_string(),
            use_24h: true,
            use_celsius: true,
            // Built-in EQ defaults to OFF so native hardware/software DSP curves are NEVER dropped or over-driven on launch!
            eq_enabled: false,
            eq_preset: 0,
            eq_bands: [0; EQ_BAND_COUNT],
            bass_boost: 0,
            virtualizer: 0,
            custom_eq_1: [0; EQ_BAND_COUNT],
            custom_bass_1: 0,
            custom_virt_1: 0,
            custom_eq_2: [0; EQ_BAND_COUNT],
            custom_bass_2: 0,
            custom_virt_2: 0,
            over_volume_max_pct: 0, // Auto per-model ceiling
            live_wp_enabled: false,
            live_wp_source: 1, // Video-only Live Wallpaper
            live_wp_fps: 0,    // 0 = Auto from RAM profile (30 Low-RAM / 60 Standard), 30, or 60
            live_wp_res: 0,    // 0=Auto, 1=Original, 2=360p, 3=480p, 4=720p, 5=1080p, 6=4K
        }
    }
}

impl LauncherConfig {
    /// Returns number of occupied slots in the Page 1 Home Dock (0..=7).
    pub fn home_slot_count(&self) -> usize {
        self.home_slots.iter().filter(|s| s.is_some()).count()
    }

    /// Returns number of occupied slots in the Page 3 User Grid (0..=7).
    pub fn page3_slot_count(&self) -> usize {
        self.page3_slots.iter().filter(|s| s.is_some()).count()
    }

    /// Strictly adds an app to the first empty slot in Page 1 Home Grid.
    /// Returns Ok(slot_index) if placed, or Err("Grid full (7/7)") if full.
    pub fn add_to_first_empty_home_slot(&mut self, slot: AppSlot) -> Result<usize, &'static str> {
        for i in 0..MAX_HOME_SLOTS {
            if self.home_slots[i].is_none() {
                self.home_slots[i] = Some(slot);
                return Ok(i);
            }
        }
        Err("Home grid is full (7/7). Remove an app first.")
    }

    /// Strictly sets a specific slot (0..7) in Page 1 Home Grid.
    pub fn set_home_slot(&mut self, index: usize, slot: Option<AppSlot>) -> Result<(), &'static str> {
        if index >= MAX_HOME_SLOTS {
            return Err("Slot index out of bounds (max 7 slots)");
        }
        self.home_slots[index] = slot;
        Ok(())
    }

    /// Strictly adds an app to the first empty slot in Page 3 Grid.
    pub fn add_to_first_empty_page3_slot(&mut self, slot: AppSlot) -> Result<usize, &'static str> {
        for i in 0..MAX_PAGE3_SLOTS {
            if self.page3_slots[i].is_none() {
                self.page3_slots[i] = Some(slot);
                return Ok(i);
            }
        }
        Err("Page 3 grid is full (7/7). Remove an app first.")
    }

    /// Strictly sets a specific slot (0..7) in Page 3 Grid.
    pub fn set_page3_slot(&mut self, index: usize, slot: Option<AppSlot>) -> Result<(), &'static str> {
        if index >= MAX_PAGE3_SLOTS {
            return Err("Slot index out of bounds (max 7 slots)");
        }
        self.page3_slots[index] = slot;
        Ok(())
    }

    /// Serialize config into a compact, UTF-8 safe key=value format (zero external deps).
    pub fn serialize(&self) -> String {
        let mut out = String::with_capacity(1024);
        out.push_str(&format!("initialized={}\n", if self.initialized { 1 } else { 0 }));
        out.push_str(&format!("bg_mode={}\n", self.bg_mode as i32));
        out.push_str(&format!("bg_solid_color={:08X}\n", self.bg_solid_color));
        out.push_str(&format!("bg_image_path={}\n", escape(&self.bg_image_path)));
        out.push_str(&format!("dsp_package={}\n", escape(&self.dsp_package)));
        out.push_str(&format!("dsp_label={}\n", escape(&self.dsp_label)));
        out.push_str(&format!("auto_launch_dsp={}\n", if self.auto_launch_dsp { 1 } else { 0 }));
        out.push_str(&format!("map_package={}\n", escape(&self.map_package)));
        out.push_str(&format!("map_label={}\n", escape(&self.map_label)));
        out.push_str(&format!("auto_launch_map={}\n", if self.auto_launch_map { 1 } else { 0 }));
        out.push_str(&format!("auto_check_ota={}\n", if self.auto_check_ota { 1 } else { 0 }));
        out.push_str(&format!("keep_bt_audio_bg={}\n", if self.keep_bt_audio_bg { 1 } else { 0 }));
        out.push_str(&format!("bt_phone_package={}\n", escape(&self.bt_phone_package)));
        out.push_str(&format!("bt_phone_label={}\n", escape(&self.bt_phone_label)));
        out.push_str(&format!("bt_music_package={}\n", escape(&self.bt_music_package)));
        out.push_str(&format!("phone_package={}\n", escape(&self.phone_package)));
        out.push_str(&format!("voice_package={}\n", escape(&self.voice_package)));
        out.push_str(&format!("brand_title={}\n", escape(&self.brand_title)));
        out.push_str(&format!("use_24h={}\n", if self.use_24h { 1 } else { 0 }));
        out.push_str(&format!("use_celsius={}\n", if self.use_celsius { 1 } else { 0 }));
        out.push_str(&format!("eq_enabled={}\n", if self.eq_enabled { 1 } else { 0 }));
        out.push_str(&format!("eq_preset={}\n", self.eq_preset));
        out.push_str(&format!("eq_bands={}\n", format_eq_bands(&self.eq_bands)));
        out.push_str(&format!("bass_boost={}\n", self.bass_boost));
        out.push_str(&format!("virtualizer={}\n", self.virtualizer));
        out.push_str(&format!("custom_eq_1={}\n", format_eq_bands(&self.custom_eq_1)));
        out.push_str(&format!("custom_bass_1={}\n", self.custom_bass_1));
        out.push_str(&format!("custom_virt_1={}\n", self.custom_virt_1));
        out.push_str(&format!("custom_eq_2={}\n", format_eq_bands(&self.custom_eq_2)));
        out.push_str(&format!("custom_bass_2={}\n", self.custom_bass_2));
        out.push_str(&format!("custom_virt_2={}\n", self.custom_virt_2));
        out.push_str(&format!("over_volume_max_pct={}\n", self.over_volume_max_pct));
        out.push_str(&format!("live_wp_enabled={}\n", if self.live_wp_enabled { 1 } else { 0 }));
        out.push_str(&format!("live_wp_source={}\n", self.live_wp_source.clamp(0, 1)));
        out.push_str(&format!("live_wp_fps={}\n", self.live_wp_fps));
        out.push_str(&format!("live_wp_res={}\n", self.live_wp_res.clamp(0, 6)));

        for (i, slot) in self.home_slots.iter().enumerate() {
            if let Some(s) = slot {
                out.push_str(&format!(
                    "home_{}={}||{}\n",
                    i,
                    escape(&s.package_name),
                    escape(&s.label)
                ));
            } else {
                out.push_str(&format!("home_{}=\n", i));
            }
        }
        for (i, slot) in self.page3_slots.iter().enumerate() {
            if let Some(s) = slot {
                out.push_str(&format!(
                    "page3_{}={}||{}\n",
                    i,
                    escape(&s.package_name),
                    escape(&s.label)
                ));
            } else {
                out.push_str(&format!("page3_{}=\n", i));
            }
        }
        out
    }

    pub fn deserialize(input: &str) -> Self {
        let mut cfg = LauncherConfig::default();
        for line in input.lines() {
            let Some((k, v)) = line.split_once('=') else {
                continue;
            };
            match k {
                "initialized" => cfg.initialized = v == "1",
                "bg_mode" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.bg_mode = BgMode::from_i32(n);
                    }
                }
                "bg_solid_color" => {
                    if let Ok(c) = u32::from_str_radix(v, 16) {
                        cfg.bg_solid_color = c;
                    }
                }
                "bg_image_path" => cfg.bg_image_path = unescape(v),
                "dsp_package" => cfg.dsp_package = unescape(v),
                "dsp_label" => cfg.dsp_label = unescape(v),
                "auto_launch_dsp" => cfg.auto_launch_dsp = v == "1",
                "map_package" => cfg.map_package = unescape(v),
                "map_label" => cfg.map_label = unescape(v),
                "auto_launch_map" => cfg.auto_launch_map = v == "1",
                "auto_check_ota" => cfg.auto_check_ota = v == "1",
                "keep_bt_audio_bg" => cfg.keep_bt_audio_bg = v == "1",
                "bt_phone_package" => cfg.bt_phone_package = unescape(v),
                "bt_phone_label" => cfg.bt_phone_label = unescape(v),
                "bt_music_package" => cfg.bt_music_package = unescape(v),
                "phone_package" => cfg.phone_package = unescape(v),
                "voice_package" => cfg.voice_package = unescape(v),
                "brand_title" => {
                    let s = unescape(v);
                    if !s.is_empty() {
                        cfg.brand_title = if s == "DRIVE OS" || s == "Pioneer" {
                            "Driver-os".to_string()
                        } else {
                            s
                        };
                    }
                }
                "use_24h" => cfg.use_24h = v == "1",
                "use_celsius" => cfg.use_celsius = v == "1",
                "eq_enabled" => cfg.eq_enabled = v == "1",
                "eq_preset" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.eq_preset = n.clamp(0, 8);
                    }
                }
                "eq_bands" => {
                    if let Some(parsed) = parse_eq_bands(v) {
                        cfg.eq_bands = parsed;
                    }
                }
                "bass_boost" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.bass_boost = n.clamp(0, 100);
                    }
                }
                "virtualizer" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.virtualizer = n.clamp(0, 100);
                    }
                }
                "custom_eq_1" => {
                    if let Some(parsed) = parse_eq_bands(v) {
                        cfg.custom_eq_1 = parsed;
                    }
                }
                "custom_bass_1" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.custom_bass_1 = n.clamp(0, 100);
                    }
                }
                "custom_virt_1" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.custom_virt_1 = n.clamp(0, 100);
                    }
                }
                "custom_eq_2" => {
                    if let Some(parsed) = parse_eq_bands(v) {
                        cfg.custom_eq_2 = parsed;
                    }
                }
                "custom_bass_2" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.custom_bass_2 = n.clamp(0, 100);
                    }
                }
                "custom_virt_2" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.custom_virt_2 = n.clamp(0, 100);
                    }
                }
                "over_volume_max_pct" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.over_volume_max_pct = if n <= 0 { 0 } else { n.clamp(100, 400) };
                    }
                }
                "live_wp_enabled" => cfg.live_wp_enabled = v == "1",
                "live_wp_source" => {
                    // Video-only mode in HL8+
                    let _ = v;
                    cfg.live_wp_source = 1;
                }
                "live_wp_fps" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.live_wp_fps = if n == 30 || n == 60 { n } else { 0 };
                    }
                }
                "live_wp_res" => {
                    if let Ok(n) = v.parse::<i32>() {
                        cfg.live_wp_res = n.clamp(0, 6);
                    }
                }
                _ => {
                    if let Some(idx_str) = k.strip_prefix("home_") {
                        if let Ok(idx) = idx_str.parse::<usize>() {
                            if idx < MAX_HOME_SLOTS {
                                cfg.home_slots[idx] = parse_slot(v);
                            }
                        }
                    } else if let Some(idx_str) = k.strip_prefix("page3_") {
                        if let Ok(idx) = idx_str.parse::<usize>() {
                            if idx < MAX_PAGE3_SLOTS {
                                cfg.page3_slots[idx] = parse_slot(v);
                            }
                        }
                    }
                }
            }
        }
        cfg
    }

    pub fn load_from_dir(dir: &str) -> Self {
        let path = Path::new(dir).join("car_launcher.cfg");
        match fs::read_to_string(&path) {
            Ok(content) => Self::deserialize(&content),
            Err(_) => Self::default(),
        }
    }

    /// Atomic write (write temp file then rename) to prevent corruption when car ignition cuts off!
    pub fn save_to_dir(&self, dir: &str) -> Result<(), std::io::Error> {
        if dir.is_empty() {
            return Ok(());
        }
        let dir_path = Path::new(dir);
        let _ = fs::create_dir_all(dir_path);
        let tmp_path = dir_path.join("car_launcher.cfg.tmp");
        let final_path = dir_path.join("car_launcher.cfg");
        fs::write(&tmp_path, self.serialize())?;
        fs::rename(&tmp_path, &final_path)?;
        Ok(())
    }
}

fn format_eq_bands(bands: &[i32; EQ_BAND_COUNT]) -> String {
    let mut s = String::with_capacity(64);
    for (i, &val) in bands.iter().enumerate() {
        if i > 0 {
            s.push(',');
        }
        s.push_str(&val.to_string());
    }
    s
}

fn parse_eq_bands(v: &str) -> Option<[i32; EQ_BAND_COUNT]> {
    let parts: Vec<&str> = v.split(',').collect();
    if parts.len() == EQ_BAND_COUNT {
        let mut out = [0; EQ_BAND_COUNT];
        for i in 0..EQ_BAND_COUNT {
            if let Ok(n) = parts[i].trim().parse::<i32>() {
                out[i] = n.clamp(-100, 100);
            }
        }
        return Some(out);
    }
    // Smoothly migrate legacy 5-band configs (60, 230, 910, 3.6k, 14k) onto 13 bands
    if parts.len() == 5 {
        let mut old = [0_f32; 5];
        for i in 0..5 {
            if let Ok(n) = parts[i].trim().parse::<i32>() {
                old[i] = n.clamp(-100, 100) as f32;
            }
        }
        let mut out = [0; EQ_BAND_COUNT];
        for i in 0..EQ_BAND_COUNT {
            let pos = (i as f32) * 4.0 / ((EQ_BAND_COUNT - 1) as f32);
            let lo = (pos.floor() as usize).min(4);
            let hi = (lo + 1).min(4);
            let frac = pos - lo as f32;
            out[i] = (old[lo] + (old[hi] - old[lo]) * frac).round().clamp(-100.0, 100.0) as i32;
        }
        return Some(out);
    }
    None
}

fn parse_slot(v: &str) -> Option<AppSlot> {
    if v.is_empty() {
        return None;
    }
    let (pkg, label) = v.split_once("||")?;
    let pkg = unescape(pkg);
    if pkg.is_empty() {
        return None;
    }
    Some(AppSlot::new(pkg, unescape(label)))
}

fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '|' => out.push_str("\\p"),
            _ => out.push(c),
        }
    }
    out
}

fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut chars = s.chars();
    while let Some(c) = chars.next() {
        if c == '\\' {
            match chars.next() {
                Some('\\') => out.push('\\'),
                Some('n') => out.push('\n'),
                Some('r') => out.push('\r'),
                Some('p') => out.push('|'),
                Some(other) => {
                    out.push('\\');
                    out.push(other);
                }
                None => out.push('\\'),
            }
        } else {
            out.push(c);
        }
    }
    out
}
