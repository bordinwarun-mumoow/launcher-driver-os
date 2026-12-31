//! Intelligent Android Car Head-Unit App Matcher in Rust.
//! Auto-detects factory DSP / Equalizer APKs (FYT/SYU, Topway TS7/TS10/TS18,
//! Microntek/HCT/PX5/PX6, Allwinner T3/T5, MTK AC8227L, XYAuto, NWD, Jancar,
//! AOSP MusicFX, Dolby, Viper4Android, Wavelet, JamesDSP), Navigation/Map apps,
//! CarPlay/Android Auto bridge apps, Radio/DAB, Bluetooth Music, and Phone apps.

use crate::config::{
    AppSlot, INTERNAL_ANDROID_AUTO_PKG, INTERNAL_BT_AUDIO_PKG, INTERNAL_CARPLAY_PKG,
    INTERNAL_DAB_PKG, INTERNAL_PHONE_PKG, INTERNAL_RADIO_PKG, INTERNAL_SETTINGS_PKG,
    MAX_HOME_SLOTS, MAX_PAGE3_SLOTS,
};

#[derive(Debug, Clone)]
pub struct InstalledApp {
    pub package_name: String,
    pub label: String,
    pub is_system: bool,
}

/// Score an installed app for how likely it is to be the head unit's DSP / Equalizer app.
pub fn score_dsp_app(app: &InstalledApp) -> i32 {
    let pkg = app.package_name.to_ascii_lowercase();
    let lbl = app.label.to_ascii_lowercase();
    let mut score = 0;

    // Known Chinese/OEM Android Car Head Unit factory DSP & EQ packages
    const EXACT_KNOWN_DSP: &[&str] = &[
        "com.syu.eq",
        "com.tw.eq",
        "com.microntek.eq",
        "com.hct.eq",
        "com.xyauto.eq",
        "com.nwd.audioset",
        "com.nwd.eq",
        "com.jancar.eq",
        "com.qf.eq",
        "com.autochips.eq",
        "com.ts.eq",
        "com.car.eq",
        "com.fyt.eq",
        "com.wt.eq",
        "com.zx.eq",
        "com.android.musicfx",
        "com.sec.android.app.soundalive",
        "com.motorola.dolby.dolbyui",
        "com.dolby.daxappui",
        "com.pittvandewitt.viperfx",
        "com.pittvandewitt.wavelet",
        "me.timschneeberger.rootlessjamesdsp",
        "com.maxmpz.equalizer",
        "com.jazibkhan.equalizer",
        "com.goodev.volume.booster",
    ];
    for &known in EXACT_KNOWN_DSP {
        if pkg == known {
            score += 120;
        }
    }

    // Substring heuristics on package name
    if pkg.contains(".dsp") || pkg.ends_with("dsp") || pkg.contains("dsp.") {
        score += 95;
    }
    if pkg.contains(".eq") || pkg.ends_with("eq") || pkg.contains("equalizer") {
        score += 90;
    }
    if pkg.contains("soundeffect") || pkg.contains("audiofx") || pkg.contains("musicfx") {
        score += 85;
    }
    if pkg.contains("amplifier") || pkg.contains("soundfield") || pkg.contains("dolby") {
        score += 75;
    }

    // Label heuristics (English + Thai!)
    if lbl == "dsp" || lbl == "eq" || lbl == "equalizer" || lbl == "อีควอไลเซอร์" {
        score += 110;
    } else if lbl.contains("dsp") || lbl.contains("equalizer") || lbl.contains("eq ") || lbl.ends_with(" eq") {
        score += 85;
    } else if lbl.contains("sound") || lbl.contains("audio") || lbl.contains("เสียง") || lbl.contains("ปรับเสียง") {
        score += 40;
    }

    // Factory head unit DSP apps are usually system apps
    if score > 0 && app.is_system {
        score += 15;
    }

    // Avoid matching unrelated apps (e.g. Android System Settings or Launcher itself)
    if pkg.contains("rustcar.launcher") || pkg == "com.android.settings" {
        return 0;
    }

    score
}

/// Find the best DSP/EQ app from the installed app list.
pub fn detect_best_dsp_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    apps.iter()
        .map(|a| (score_dsp_app(a), a))
        .filter(|(s, _)| *s >= 40)
        .max_by_key(|(s, _)| *s)
        .map(|(_, a)| a)
}

/// Score an installed app for Navigation / Map suitability (Page 3 & Navi sidebar).
pub fn score_map_app(app: &InstalledApp) -> i32 {
    let pkg = app.package_name.to_ascii_lowercase();
    let lbl = app.label.to_ascii_lowercase();
    let mut score = 0;

    if pkg == "com.google.android.apps.maps" {
        score += 120;
    } else if pkg == "com.waze" {
        score += 115;
    } else if pkg.contains("sygic") || pkg.contains("here.app.maps") || pkg.contains("tomtom") {
        score += 100;
    } else if pkg.contains("osmand") || pkg.contains("mapsme") || pkg.contains("mapswithme") || pkg.contains("igo") || pkg.contains("navitel") {
        score += 95;
    } else if pkg.contains("navi") || pkg.contains(".maps") || pkg.ends_with("maps") {
        score += 70;
    }

    if lbl == "maps" || lbl == "waze" || lbl == "google maps" || lbl == "แผนที่" || lbl.contains("นำทาง") {
        score += 80;
    } else if lbl.contains("map") || lbl.contains("navi") || lbl.contains("gps") {
        score += 45;
    }

    if pkg.contains("rustcar.launcher") {
        return 0;
    }
    score
}

pub fn detect_best_map_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    apps.iter()
        .map(|a| (score_map_app(a), a))
        .filter(|(s, _)| *s >= 45)
        .max_by_key(|(s, _)| *s)
        .map(|(_, a)| a)
}

fn find_best_matching<'a>(apps: &'a [InstalledApp], patterns: &[&str], label_patterns: &[&str]) -> Option<&'a InstalledApp> {
    let mut best: Option<(i32, &'a InstalledApp)> = None;
    for app in apps {
        let pkg = app.package_name.to_ascii_lowercase();
        let lbl = app.label.to_ascii_lowercase();
        if pkg.contains("rustcar.launcher") {
            continue;
        }
        let mut score = 0;
        for (idx, pat) in patterns.iter().enumerate() {
            if pkg.contains(pat) {
                score += 100 - (idx as i32 * 5).min(60);
            }
        }
        for pat in label_patterns {
            if lbl == *pat {
                score += 70;
            } else if lbl.contains(pat) {
                score += 40;
            }
        }
        if score > 0 {
            if best.map_or(true, |(bs, _)| score > bs) {
                best = Some((score, app));
            }
        }
    }
    best.map(|(_, a)| a)
}

/// Populate the initial 7-slot Home Dock Grid on first launch, closely mirroring the
/// 7 iconic car head unit slots from the reference image:
/// [0] CarPlay / ZLink / CarLink
/// [1] Android Auto / Maps
/// [2] Digital Radio / Spotify / YouTube Music
/// [3] Radio / FM
/// [4] Bluetooth Audio / Music
/// [5] Phone / BT Dialer
/// [6] Settings (always mapped to Launcher Settings by default)
pub fn build_default_home_slots(apps: &[InstalledApp]) -> [Option<AppSlot>; MAX_HOME_SLOTS] {
    let mut slots: [Option<AppSlot>; MAX_HOME_SLOTS] = [None, None, None, None, None, None, None];
    let mut used: Vec<String> = Vec::new();

    let pick = |apps: &[InstalledApp], used: &mut Vec<String>, pkgs: &[&str], lbls: &[&str]| -> Option<AppSlot> {
        let filtered: Vec<&InstalledApp> = apps
            .iter()
            .filter(|a| !used.contains(&a.package_name))
            .collect();
        let mut best: Option<(i32, &InstalledApp)> = None;
        for app in filtered {
            let pkg = app.package_name.to_ascii_lowercase();
            let lbl = app.label.to_ascii_lowercase();
            if pkg.contains("rustcar.launcher") {
                continue;
            }
            let mut score = 0;
            for (idx, p) in pkgs.iter().enumerate() {
                if pkg.contains(p) {
                    score += 100 - (idx as i32 * 4).min(60);
                }
            }
            for l in lbls {
                if lbl == *l {
                    score += 75;
                } else if lbl.contains(l) {
                    score += 40;
                }
            }
            if score > 0 && best.map_or(true, |(bs, _)| score > bs) {
                best = Some((score, app));
            }
        }
        best.map(|(_, a)| {
            used.push(a.package_name.clone());
            AppSlot::new(a.package_name.clone(), a.label.clone())
        })
    };

    // Slot 0: Apple CarPlay (binds ZLink / TLink / CarLink / PhoneLink / AutoKit bridge or internal slot)
    slots[0] = detect_best_carplay_bridge_app(apps)
        .map(|a| AppSlot::new(a.package_name.clone(), "Apple CarPlay"))
        .or_else(|| Some(AppSlot::new(INTERNAL_CARPLAY_PKG, "Apple CarPlay")));

    // Slot 1: Android Auto (binds Headunit Reloaded / Android Auto or shares ZLink / PhoneLink bridge!)
    slots[1] = detect_best_android_auto_bridge_app(apps)
        .map(|a| AppSlot::new(a.package_name.clone(), "Android Auto"))
        .or_else(|| Some(AppSlot::new(INTERNAL_ANDROID_AUTO_PKG, "Android Auto")));

    // Slot 2: Digital Radio / DAB+
    slots[2] = pick(
        apps,
        &mut used,
        &["dab", "digitalradio", "tunein"],
        &["dab", "dab+", "digital radio"],
    )
    .map(|s| AppSlot::new(s.package_name, "Digital Radio"))
    .or_else(|| Some(AppSlot::new(INTERNAL_DAB_PKG, "Digital Radio")));

    // Slot 3: Radio / FM
    slots[3] = pick(
        apps,
        &mut used,
        &[".radio", "com.nwd.radio", "fmradio", "syu.radio", "tw.radio", "microntek.radio", "ts.radio", "xyauto.radio"],
        &["radio", "fm", "วิทยุ"],
    )
    .map(|s| AppSlot::new(s.package_name, "Radio"))
    .or_else(|| Some(AppSlot::new(INTERNAL_RADIO_PKG, "Radio")));

    // Slot 4: Bluetooth Audio (prefers OEM Car Stereo BT Music app, falls back to BT Phone app or internal slot)
    slots[4] = pick(
        apps,
        &mut used,
        &[
            "com.nwd.bt.music", "com.xyauto.btmusic", "com.ts.btmusic", "com.syu.btmusic",
            "com.jancar.btmusic", "com.qf.btmusic", "com.car.btmusic", "com.tw.btmusic",
            "com.microntek.btmusic", "com.hct.btmusic", "bt.music", "bt_music", "btmusic",
            "btav", "bluetoothmusic", "bluetooth.music", "btaudio", "bt_audio", "a2dp", "com.syu.music",
        ],
        &["bt music", "bluetooth audio", "bluetooth music", "bt audio", "เพลงบลูทูธ", "เสียงบลูทูธ"],
    )
    .map(|s| AppSlot::new(s.package_name, "Bluetooth Audio"))
    .or_else(|| Some(AppSlot::new(INTERNAL_BT_AUDIO_PKG, "Bluetooth Audio")));

    // Slot 5: Phone / OEM Car Stereo Bluetooth Phone Dialer
    slots[5] = pick(
        apps,
        &mut used,
        &[
            "com.nwd.android.phone", "com.nwd.bt", "com.syu.bt", "com.ts.bt", "com.tw.bt",
            "com.xyauto.bt", "com.autochips.bluetooth", "com.atc.bt", "com.microntek.bluetooth",
            "com.microntek.bt", "com.hct.bt", "com.goodocom.gocsdk", "com.jancar.bt",
            "com.qf.bt", "com.car.bt", "com.wits.ksw.bt", "btphone", "dialer", "telecom", "phone",
        ],
        &["bt phone", "car bluetooth", "bluetooth", "phone", "dialer", "โทรศัพท์", "บลูทูธ"],
    )
    .map(|s| AppSlot::new(s.package_name, "Phone"))
    .or_else(|| Some(AppSlot::new(INTERNAL_PHONE_PKG, "Phone")));

    // Slot 6: Launcher Settings (always works out of the box!)
    slots[6] = Some(AppSlot::new(INTERNAL_SETTINGS_PKG, "Settings"));

    slots
}

/// Populate Page 3 user custom app grid with useful navigation/driving apps initially,
/// leaving remaining slots open for user customization.
pub fn build_default_page3_slots(apps: &[InstalledApp], primary_map_pkg: &str) -> [Option<AppSlot>; MAX_PAGE3_SLOTS] {
    let mut slots: [Option<AppSlot>; MAX_PAGE3_SLOTS] = [None, None, None, None, None, None, None];
    let mut idx = 0;

    // Put secondary map / travel / music / camera / OBD apps onto Page 3 initially
    let keywords = [
        "maps", "waze", "sygic", "here", "osmand", "spotify", "youtube", "dvr", "torque", "obd", "chrome",
    ];
    for app in apps {
        if idx >= 4 {
            // Leave slots 4..7 empty so user immediately sees they can add their own apps!
            break;
        }
        if app.package_name == primary_map_pkg || app.package_name.contains("rustcar.launcher") {
            continue;
        }
        let pkg = app.package_name.to_ascii_lowercase();
        if keywords.iter().any(|k| pkg.contains(k)) {
            slots[idx] = Some(AppSlot::new(app.package_name.clone(), app.label.clone()));
            idx += 1;
        }
    }
    slots
}

/// Rejects non-Bluetooth car utilities (3D Car launcher/screensaver, Car Assistant, Driving/Theme,
/// Car Settings, System Monitor, Assistive Ball, EQ/DSP, AUX, Radio, CarPlay/Android Auto bridge)
/// so they can NEVER hijack the Bluetooth / Phone card on head units like Alpha Finnix T7 2K!
pub fn is_blacklisted_non_bt_app(pkg: &str, lbl: &str) -> bool {
    let p = pkg.to_ascii_lowercase();
    let l = lbl.trim().to_ascii_lowercase();
    if p.contains("rustcar.launcher") || p == "com.android.settings" {
        return true;
    }
    // Never blacklist an app explicitly titled "Bluetooth" / "บลูทูธ" / "BT Phone"
    if l == "bluetooth"
        || l == "bt phone"
        || l == "car bluetooth"
        || l == "บลูทูธ"
        || l == "โทรศัพท์บลูทูธ"
    {
        return false;
    }

    const BLOCKED_PKG_TOKENS: &[&str] = &[
        "carassistant",
        "assistant",
        "cardriving",
        "driving",
        "carmodel",
        "screensaver",
        "dream",
        "theme",
        "launcher",
        "carinfo",
        "carset",
        "carsetting",
        "dashboard",
        "speedo",
        "monitor",
        "floatball",
        "assistivetouch",
        "carlife",
        "zlink",
        "tlink",
        "carlink",
        "carbit",
        "easyconn",
        "mirror",
        "dvr",
        "camera",
        "avin",
        ".aux",
        ".radio",
        "fmradio",
        ".dsp",
        "equalizer",
        "musicfx",
        "video",
        "gallery",
        "weather",
        "navi",
        ".maps",
        "mainui",
        "3dcar",
        ".3d.",
    ];
    if BLOCKED_PKG_TOKENS.iter().any(|t| p.contains(t)) {
        return true;
    }

    const BLOCKED_LABEL_TOKENS: &[&str] = &[
        "ผู้ช่วยรถ",
        "ปุ่มผู้ช่วย",
        "การตั้งค่ารถ",
        "ตั้งค่ารถ",
        "ติดตามระบบ",
        "ธีม",
        "การฉายจอภาพ",
        "การนำทาง",
        "วิทยุ",
        "วิดีโอ",
        "แกลเลอรี",
        "car assistant",
        "3d car",
        "cardriving",
        "driving",
        "screensaver",
        "theme",
        "launcher",
        "car settings",
        "car info",
        "dashboard",
        "dsp",
        "carplay",
        "android auto",
    ];
    if l == "aux" || l == "radio" || BLOCKED_LABEL_TOKENS.iter().any(|t| l.contains(t)) {
        return true;
    }
    false
}

/// Score an installed app for being the Android Car Stereo's native OEM Bluetooth / Phone app.
/// Strongly prioritizes real car head-unit BT suites (FYT/SYU, Topway TS10/TS18, XYAuto/8227L,
/// AutoChips, Goodocom GOCSDK, Microntek/HCT, NWD, Jancar, KSW, QF, Alpha Finnix) over stock dialers,
/// while strictly rejecting 3D Car / Car Assistant / Theme / Launcher / MainUI apps.
pub fn score_bt_phone_app(app: &InstalledApp) -> i32 {
    let pkg = app.package_name.to_ascii_lowercase();
    let lbl = app.label.trim().to_ascii_lowercase();
    if is_blacklisted_non_bt_app(&pkg, &lbl) {
        return 0;
    }

    const EXACT_OEM_BT: &[&str] = &[
        "com.syu.bt",
        "com.fyt.bt",
        "com.ts.bt",
        "com.tw.bt",
        "com.xyauto.bt",
        "com.autochips.bluetooth",
        "com.atc.bt",
        "com.goodocom.gocsdk",
        "com.goodocom.gocsdkfinal",
        "com.goodocom.bt",
        "com.microntek.bluetooth",
        "com.microntek.bt",
        "com.hct.bt",
        "com.hct.bluetooth",
        "com.nwd.android.phone",
        "com.nwd.bt",
        "com.jancar.bt",
        "com.jancar.btphone",
        "com.qf.bt",
        "com.car.bt",
        "com.ecar.bt",
        "com.wits.ksw.bt",
        "com.szchoiceway.bt",
        "com.tinnos.bt",
        "com.hzbhd.bt",
        "com.roadrover.bt",
        "com.zx.bt",
        "com.wt.bt",
        "com.car.btphone",
    ];
    let mut score = 0;
    for (idx, &known) in EXACT_OEM_BT.iter().enumerate() {
        if pkg == known {
            score += 180 - (idx as i32 * 2).min(30);
        }
    }

    if pkg.contains("btphone")
        || pkg.contains("bt_phone")
        || pkg.contains("bt.phone")
        || pkg.contains("carbt")
        || pkg.contains("car.bt")
        || pkg.contains("bthf")
        || pkg.contains("bt_hf")
        || pkg.contains("bt.hf")
        || pkg.contains("btcall")
        || pkg.contains("gocsdk")
    {
        score += 135;
    } else if pkg.ends_with(".bt")
        || pkg.contains(".bt.")
        || pkg.contains("bluetooth")
        || pkg.contains("btapp")
    {
        score += 115;
    } else if pkg.contains("dialer") || pkg.contains("android.phone") || pkg.contains("telecom") {
        score += 55;
    }

    // Exact Bluetooth app titles (Thai + English) receive top priority so the real "บลูทูธ" / "Bluetooth"
    // app ALWAYS wins over generic dialer/car apps regardless of OEM package naming!
    if lbl == "bluetooth"
        || lbl == "bt phone"
        || lbl == "car bluetooth"
        || lbl == "บลูทูธ"
        || lbl == "โทรศัพท์บลูทูธ"
    {
        score += 220;
    } else if lbl.contains("bluetooth") || lbl.contains("bt phone") || lbl.contains("บลูทูธ") {
        score += 140;
    } else if lbl == "phone" || lbl == "โทรศัพท์" || lbl.contains("dialer") {
        score += 45;
    }

    // Avoid matching standalone BT Music player when a dedicated BT Phone app exists
    if pkg.contains("btmusic")
        || pkg.contains("bt.music")
        || pkg.contains("bt_music")
        || pkg.contains("bluetoothmusic")
        || lbl.contains("bt music")
        || lbl.contains("bluetooth music")
        || lbl.contains("bluetooth audio")
        || lbl.contains("เพลงบลูทูธ")
        || lbl.contains("เสียงบลูทูธ")
    {
        score -= 180;
    }
    if score > 0 && app.is_system {
        score += 20;
    }
    score
}

pub fn detect_best_bt_phone_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    apps.iter()
        .map(|a| (score_bt_phone_app(a), a))
        .filter(|(s, _)| *s >= 45)
        .max_by_key(|(s, _)| *s)
        .map(|(_, a)| a)
}

pub fn detect_best_bt_music_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    let candidates: Vec<InstalledApp> = apps
        .iter()
        .filter(|a| !is_blacklisted_non_bt_app(&a.package_name, &a.label))
        .cloned()
        .collect();
    let best_pkg = find_best_matching(
        &candidates,
        &[
            "com.nwd.bt.music", "com.xyauto.btmusic", "com.syu.btmusic", "com.syu.btav",
            "com.ts.btmusic", "com.jancar.btmusic", "com.qf.btmusic", "com.car.btmusic",
            "com.tw.btmusic", "com.microntek.btmusic", "com.hct.btmusic", "com.bt.btapp",
            "bt.music", "bt_music", "btmusic", "btav", "bluetoothmusic", "bluetooth.music",
            "btaudio", "bt_audio", "a2dp", "com.syu.music",
        ],
        &["bt music", "bluetooth music", "bluetooth audio", "bt audio", "เพลงบลูทูธ", "เสียงบลูทูธ"],
    )
    .map(|a| a.package_name.clone())?;
    apps.iter().find(|a| a.package_name == best_pkg)
}

pub fn detect_best_phone_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    detect_best_bt_phone_app(apps).or_else(|| {
        find_best_matching(
            apps,
            &["btphone", "syu.bt", "tw.bt", "microntek.bt", "dialer", "android.phone", "telecom"],
            &["bt phone", "bluetooth", "phone", "dialer", "โทรศัพท์"],
        )
    })
}

pub fn detect_best_voice_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    find_best_matching(
        apps,
        &["googlequicksearchbox", "assistant", "voicecommand", "speech"],
        &["assistant", "voice", "google"],
    )
}

/// Score an installed app for being a CarPlay / Android Auto / PhoneLink bridge on Android car stereos
/// (ZLink / ZLink5, TLink / TLink5, CarLink / CarLink 2.0, PhoneLink, CarbitLink, AutoKit / Carlinkit,
/// SpeedPlay, CarLetter, EasyConnection, Headunit Reloaded, etc.).
fn score_phone_link_bridge(app: &InstalledApp, prefer_android_auto: bool) -> i32 {
    let pkg = app.package_name.to_ascii_lowercase();
    let lbl = app.label.to_ascii_lowercase();
    if pkg.contains("rustcar.launcher") || pkg == "com.android.settings" {
        return 0;
    }

    let mut score = 0;

    // Dedicated Android Auto receiver apps (prioritized when tapping Android Auto if installed alongside ZLink)
    let is_dedicated_aa = pkg == "gb.xxy.hr"
        || pkg == "gb.xxy.trial"
        || pkg.contains("headunit")
        || pkg.contains("projection.gearhead")
        || pkg.contains("androidauto")
        || lbl == "android auto"
        || lbl.contains("headunit reloaded");
    if is_dedicated_aa {
        score += if prefer_android_auto { 220 } else { 85 };
    }

    // Universal CarPlay + Android Auto bridge apps preinstalled on Chinese Android Car Stereos
    const BRIDGE_PKG_PATTERNS: &[(&str, i32)] = &[
        ("com.zjinnova.zlink", 200),
        ("zjinnova", 185),
        ("zlink", 180),
        ("tlink", 175),
        ("carlink", 175),
        ("phonelink", 170),
        ("phone.link", 170),
        ("carbit", 165),
        ("easyconn", 160),
        ("easyconnection", 160),
        ("phonemirror", 160),
        ("manstep", 160),
        ("autokit", 160),
        ("carlinkit", 160),
        ("speedplay", 160),
        ("suding.speedplay", 165),
        ("carletter", 160),
        ("carplay", 155),
        ("autolink", 150),
        ("mobilelink", 145),
        ("smartlink", 145),
        ("screenlink", 140),
        ("slink", 135),
        ("klink", 135),
        ("clink", 135),
        ("qlink", 135),
        ("cp_aa", 145),
        ("hicar", 130),
    ];
    for &(pat, pts) in BRIDGE_PKG_PATTERNS {
        if pkg.contains(pat) {
            score = score.max(pts);
        }
    }

    const BRIDGE_LABEL_PATTERNS: &[(&str, i32)] = &[
        ("zlink", 180),
        ("tlink", 175),
        ("carlink", 175),
        ("phonelink", 170),
        ("phone link", 170),
        ("carbitlink", 165),
        ("carbit", 160),
        ("autokit", 160),
        ("speedplay", 160),
        ("carletter", 160),
        ("easyconnection", 155),
        ("autolink", 150),
        ("carplay", 150),
        ("appleplay", 150), // iMotor's name for its CarPlay icon
        ("เชื่อมมือถือ", 145),
        ("เชื่อมต่อมือถือ", 145),
    ];
    for &(pat, pts) in BRIDGE_LABEL_PATTERNS {
        if lbl == pat {
            score = score.max(pts + 15);
        } else if lbl.contains(pat) {
            score = score.max(pts);
        }
    }

    if score > 0 && app.is_system {
        score += 10;
    }
    score
}

pub fn detect_best_carplay_bridge_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    apps.iter()
        .map(|a| (score_phone_link_bridge(a, false), a))
        .filter(|(s, _)| *s >= 100)
        .max_by_key(|(s, _)| *s)
        .map(|(_, a)| a)
}

pub fn detect_best_android_auto_bridge_app(apps: &[InstalledApp]) -> Option<&InstalledApp> {
    apps.iter()
        .map(|a| (score_phone_link_bridge(a, true), a))
        .filter(|(s, _)| *s >= 100)
        .max_by_key(|(s, _)| *s)
        .map(|(_, a)| a)
}
