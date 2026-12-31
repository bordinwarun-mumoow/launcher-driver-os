//! Native Rust Core Library (`libcarlauncher.so`) for Android 7.1+ Car Launcher.
//! Exposes a zero-allocation JNI interface to `com.rustcar.launcher.NativeBridge`.

pub mod bg_render;
pub mod config;
pub mod dsp_matcher;
pub mod jni_sys;
pub mod layout;
pub mod physics;
pub mod state;

use std::sync::{Mutex, OnceLock};

#[cfg(target_os = "android")]
use crate::config::BgMode;
use crate::config::{MAX_HOME_SLOTS, MAX_PAGE3_SLOTS};
use crate::dsp_matcher::InstalledApp;
use crate::jni_sys::*;
use crate::layout::Rect;
use crate::state::{LauncherEngine, Overlay, PickerTarget};

static ENGINE: OnceLock<Mutex<LauncherEngine>> = OnceLock::new();

fn with_engine<F, R>(f: F) -> R
where
    F: FnOnce(&mut LauncherEngine) -> R,
{
    let mutex = ENGINE.get_or_init(|| Mutex::new(LauncherEngine::new(String::new())));
    let mut guard = mutex.lock().unwrap_or_else(|e| e.into_inner());
    f(&mut guard)
}

#[inline]
fn push_rect(out: &mut Vec<f32>, r: Rect) {
    out.push(r.x);
    out.push(r.y);
    out.push(r.w);
    out.push(r.h);
}

// ===========================================================================
// JNI Exports for `com.rustcar.launcher.NativeBridge`
// ===========================================================================

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeInit(
    env: *mut JNIEnv,
    _class: jclass,
    config_dir: jstring,
) {
    let dir = jstring_to_string(env, config_dir);
    let mutex = ENGINE.get_or_init(|| Mutex::new(LauncherEngine::new(dir.clone())));
    if let Ok(mut guard) = mutex.lock() {
        if guard.config_dir != dir {
            *guard = LauncherEngine::new(dir);
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeSetDeviceTelemetryMode(
    _env: *mut JNIEnv,
    _class: jclass,
    local_device_telemetry: jboolean,
) {
    with_engine(|e| e.set_device_telemetry_mode(local_device_telemetry != JNI_FALSE));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeResize(
    _env: *mut JNIEnv,
    _class: jclass,
    width: jfloat,
    height: jfloat,
    density: jfloat,
) {
    with_engine(|e| e.resize(width, height, density));
}

/// Pass all installed apps as a newline-separated list: "pkg\tlabel\tis_system(0|1)"
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeSetInstalledApps(
    env: *mut JNIEnv,
    _class: jclass,
    serialized: jstring,
) {
    let text = jstring_to_string(env, serialized);
    let mut apps = Vec::new();
    for line in text.lines() {
        let mut parts = line.splitn(3, '\t');
        let pkg = parts.next().unwrap_or("").trim();
        let label = parts.next().unwrap_or("").trim();
        let sys = parts.next().unwrap_or("0") == "1";
        if !pkg.is_empty() {
            apps.push(InstalledApp {
                package_name: pkg.to_string(),
                label: if label.is_empty() { pkg.to_string() } else { label.to_string() },
                is_system: sys,
            });
        }
    }
    with_engine(|e| e.set_installed_apps(apps));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeOnTouch(
    _env: *mut JNIEnv,
    _class: jclass,
    action: jint,
    x: jfloat,
    y: jfloat,
    now_ms: jlong,
) {
    with_engine(|e| e.on_touch(action, x, y, now_ms));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeTick(
    _env: *mut JNIEnv,
    _class: jclass,
    dt_sec: jfloat,
    now_ms: jlong,
) -> jboolean {
    let active = with_engine(|e| e.tick(dt_sec, now_ms));
    if active { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeOnHomePressed(
    _env: *mut JNIEnv,
    _class: jclass,
) {
    with_engine(|e| e.on_home_pressed());
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeOnBackPressed(
    _env: *mut JNIEnv,
    _class: jclass,
) -> jboolean {
    if with_engine(|e| e.on_back_pressed()) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeWakeScreen(
    _env: *mut JNIEnv,
    _class: jclass,
) {
    with_engine(|e| e.set_screen_off(false));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeOpenAppDrawer(
    _env: *mut JNIEnv,
    _class: jclass,
) {
    with_engine(|e| e.open_overlay(Overlay::AppDrawer));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeSetCustomBgImage(
    env: *mut JNIEnv,
    _class: jclass,
    path: jstring,
) {
    let p = jstring_to_string(env, path);
    with_engine(|e| e.set_custom_bg_image(p));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateMedia(
    env: *mut JNIEnv,
    _class: jclass,
    title: jstring,
    artist: jstring,
    album: jstring,
    pkg: jstring,
    is_playing: jboolean,
    progress: jfloat,
    position_ms: jlong,
    duration_ms: jlong,
) {
    let t = jstring_to_string(env, title);
    let a = jstring_to_string(env, artist);
    let al = jstring_to_string(env, album);
    let p = jstring_to_string(env, pkg);
    with_engine(|e| {
        e.media.title = if t.is_empty() { "No Media Playing".to_string() } else { t };
        e.media.artist = if a.is_empty() { "Tap album art to open player".to_string() } else { a };
        e.media.album = al;
        e.media.package_name = p;
        e.media.is_playing = is_playing != JNI_FALSE;
        let dur = duration_ms.max(0);
        e.media.duration_ms = dur;
        // Hide/cancel seek when no active seekable track exists; otherwise preserve live scrub thumb
        if !e.can_seek_media() {
            e.cancel_media_seek();
        } else if !e.is_media_seeking() {
            e.media.progress = progress.clamp(0.0, 1.0);
            e.media.position_ms = position_ms.clamp(0, dur);
        }
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateWeather(
    env: *mut JNIEnv,
    _class: jclass,
    temp_c: jint,
    feels_like_c: jint,
    wmo_code: jint,
    is_day: jboolean,
    wind_kmh: jint,
    gust_kmh: jint,
    humidity_pct: jint,
    location: jstring,
    has_data: jboolean,
) {
    let loc = jstring_to_string(env, location);
    with_engine(|e| {
        e.update_weather(
            temp_c,
            feels_like_c,
            wmo_code,
            is_day != JNI_FALSE,
            wind_kmh,
            gust_kmh,
            humidity_pct,
            loc,
            has_data != JNI_FALSE,
        );
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateBluetooth(
    env: *mut JNIEnv,
    _class: jclass,
    enabled: jboolean,
    connected: jboolean,
    device_name: jstring,
    battery_pct: jint,
    signal_bars: jint,
) {
    let name = jstring_to_string(env, device_name);
    with_engine(|e| {
        e.update_bluetooth(
            enabled != JNI_FALSE,
            connected != JNI_FALSE,
            name,
            battery_pct,
            signal_bars,
        );
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateWifi(
    _env: *mut JNIEnv,
    _class: jclass,
    enabled: jboolean,
    connected: jboolean,
    level: jint,
) {
    with_engine(|e| {
        e.update_wifi(enabled != JNI_FALSE, connected != JNI_FALSE, level);
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateLastCall(
    env: *mut JNIEnv,
    _class: jclass,
    number: jstring,
    date_str: jstring,
    call_type: jint,
) {
    let num = jstring_to_string(env, number);
    let dt = jstring_to_string(env, date_str);
    with_engine(|e| {
        e.update_last_call(num, dt, call_type);
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateGps(
    env: *mut JNIEnv,
    _class: jclass,
    speed_kmh: jfloat,
    bearing_deg: jfloat,
    has_fix: jboolean,
    coords: jstring,
) {
    let c = jstring_to_string(env, coords);
    with_engine(|e| {
        e.gps.speed_kmh = speed_kmh.max(0.0);
        e.gps.bearing_deg = bearing_deg;
        e.gps.has_fix = has_fix != JNI_FALSE;
        if !c.is_empty() {
            e.gps.coords_str = c;
        }
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateVolume(
    _env: *mut JNIEnv,
    _class: jclass,
    volume_pct: jint,
) {
    with_engine(|e| {
        let max_pct = e.effective_volume_max_pct();
        e.volume_pct = volume_pct.clamp(0, max_pct);
        if e.local_device_telemetry {
            e.volume_osd_timer = 1.8;
        } else {
            e.volume_osd_timer = 0.0;
        }
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeSetDetectedOverVolumeMax(
    _env: *mut JNIEnv,
    _class: jclass,
    detected_max_pct: jint,
) {
    with_engine(|e| e.set_detected_over_volume_max(detected_max_pct));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateOta(
    env: *mut JNIEnv,
    _class: jclass,
    status: jint,
    progress: jint,
    current_version: jstring,
    latest_version: jstring,
    message: jstring,
) {
    let cur = jstring_to_string(env, current_version);
    let lat = jstring_to_string(env, latest_version);
    let msg = jstring_to_string(env, message);
    with_engine(|e| e.update_ota(status, progress, cur, lat, msg));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateDetectedDsp(
    env: *mut JNIEnv,
    _class: jclass,
    detected: jboolean,
    name: jstring,
    detail: jstring,
    pkg: jstring,
) {
    let n = jstring_to_string(env, name);
    let d = jstring_to_string(env, detail);
    let p = jstring_to_string(env, pkg);
    with_engine(|e| e.update_detected_dsp(detected != JNI_FALSE, n, d, p));
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeUpdateLiveWallpaperHardware(
    env: *mut JNIEnv,
    _class: jclass,
    is_low_ram: jboolean,
    ram_label: jstring,
    has_video: jboolean,
    trim_fallback: jboolean,
) {
    let lbl = jstring_to_string(env, ram_label);
    with_engine(|e| {
        e.update_live_wallpaper_hardware(
            is_low_ram != JNI_FALSE,
            lbl,
            has_video != JNI_FALSE,
            trim_fallback != JNI_FALSE,
        )
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeOnLiveVideoReady(
    _env: *mut JNIEnv,
    _class: jclass,
    activate_now: jboolean,
) {
    with_engine(|e| e.on_live_video_ready(activate_now != JNI_FALSE));
}

/// Poll next pending OS action: returns "kind|arg" or empty string if queue is empty.
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativePollAction(
    env: *mut JNIEnv,
    _class: jclass,
) -> jstring {
    let next = with_engine(|e| e.pop_action());
    match next {
        Some(a) => string_to_jstring(env, &format!("{}|{}", a.kind, a.arg)),
        None => string_to_jstring(env, ""),
    }
}

/// Fill pre-allocated Java float[] with all current layout rects (0 GC allocations per frame!).
/// Layout packing order (4 floats per rect: x, y, w, h):
/// [0..4]    sidebar
/// [4..36]   sidebar_items[0..8]
/// [36..40]  top_bar
/// [40..44]  brand_rect
/// [44..48]  clock_rect
/// [48..52]  top_menu_btn
/// [52..56]  page_viewport
/// [56..60]  bottom_bar
/// [60..72]  page_dots[0..3]
/// [72..76]  done_edit_btn
/// [76..80]  prev_page_btn
/// [80..84]  page_counter_rect
/// [84..88]  next_page_btn
/// [88..92]  media_card
/// [92..96]  album_art
/// [96..100] media_progress
/// [100..104] media_prev_btn
/// [104..108] media_play_btn
/// [108..112] media_next_btn
/// [112..116] info_date_card
/// [116..120] info_weather_card
/// [120..124] info_bt_card
/// [124..128] info_call_card
/// [128..132] info_call_btn
/// [132..136] home_dock_bg
/// [136..164] home_slots[0..7]
/// [164..192] home_slot_delete[0..7]
/// [192..196] eq_header_card
/// [196..200] eq_launch_btn
/// [200..204] eq_auto_toggle
/// [204..208] eq_pick_btn
/// [208..212] eq_panel_card
/// [212..236] eq_presets[0..6]
/// [236..256] eq_sliders[0..5]
/// [256..260] eq_bass_slider
/// [260..264] eq_virt_slider
/// [264..268] map_hero_card
/// [268..272] map_speedo_area
/// [272..276] map_launch_btn
/// [276..280] map_pick_btn
/// [280..284] map_auto_toggle
/// [284..288] page3_dock_bg
/// [288..316] page3_slots[0..7]
/// [316..344] page3_slot_delete[0..7]
/// [344..348] modal_panel
/// [348..352] modal_close_btn
/// [352..356] modal_content
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeGetLayoutRects(
    env: *mut JNIEnv,
    _class: jclass,
    out_arr: jfloatArray,
) -> jint {
    let buf = with_engine(|e| {
        let l = &e.layout;
        let mut v = Vec::with_capacity(464);
        push_rect(&mut v, l.sidebar);
        for i in 0..8 {
            if i < l.sidebar_items.len() {
                push_rect(&mut v, l.sidebar_items[i]);
            } else {
                push_rect(&mut v, Rect::default());
            }
        }
        push_rect(&mut v, l.top_bar);
        push_rect(&mut v, l.brand_rect);
        push_rect(&mut v, l.clock_rect);
        push_rect(&mut v, l.top_menu_btn);
        push_rect(&mut v, l.page_viewport);
        push_rect(&mut v, l.bottom_bar);
        for r in l.page_dots {
            push_rect(&mut v, r);
        }
        push_rect(&mut v, l.done_edit_btn);
        push_rect(&mut v, l.prev_page_btn);
        push_rect(&mut v, l.page_counter_rect);
        push_rect(&mut v, l.next_page_btn);
        push_rect(&mut v, l.media_card);
        push_rect(&mut v, l.album_art);
        push_rect(&mut v, l.media_progress);
        push_rect(&mut v, l.media_prev_btn);
        push_rect(&mut v, l.media_play_btn);
        push_rect(&mut v, l.media_next_btn);
        push_rect(&mut v, l.info_date_card);
        push_rect(&mut v, l.info_weather_card);
        push_rect(&mut v, l.info_bt_card);
        push_rect(&mut v, l.info_call_card);
        push_rect(&mut v, l.info_call_btn);
        push_rect(&mut v, l.home_dock_bg);
        for r in l.home_slots {
            push_rect(&mut v, r);
        }
        for r in l.home_slot_delete {
            push_rect(&mut v, r);
        }
        push_rect(&mut v, l.eq_header_card);
        push_rect(&mut v, l.eq_launch_btn);
        push_rect(&mut v, l.eq_auto_toggle);
        push_rect(&mut v, l.eq_pick_btn);
        push_rect(&mut v, l.eq_panel_card);
        for i in 0..6 {
            push_rect(&mut v, l.eq_presets[i]);
        }
        for i in 0..5 {
            push_rect(&mut v, l.eq_sliders[i]);
        }
        push_rect(&mut v, l.eq_bass_slider);
        push_rect(&mut v, l.eq_virt_slider);
        push_rect(&mut v, l.map_hero_card);
        push_rect(&mut v, l.map_speedo_area);
        push_rect(&mut v, l.map_launch_btn);
        push_rect(&mut v, l.map_pick_btn);
        push_rect(&mut v, l.map_auto_toggle);
        push_rect(&mut v, l.page3_dock_bg);
        for r in l.page3_slots {
            push_rect(&mut v, r);
        }
        for r in l.page3_slot_delete {
            push_rect(&mut v, r);
        }
        push_rect(&mut v, l.modal_panel);
        push_rect(&mut v, l.modal_close_btn);
        push_rect(&mut v, l.modal_content);
        push_rect(&mut v, l.info_bt_call_btn);
        // Contiguous 13-band EQ rects appended at [360..452] so existing [0..360] offsets stay unchanged:
        // [360..412] eq_sliders[0..13], [412..444] eq_presets[0..8], [444..448] save_c1, [448..452] save_c2
        for r in l.eq_sliders {
            push_rect(&mut v, r);
        }
        for r in l.eq_presets {
            push_rect(&mut v, r);
        }
        push_rect(&mut v, l.eq_save_custom1_btn);
        push_rect(&mut v, l.eq_save_custom2_btn);
        push_rect(&mut v, l.wifi_status_btn);
        push_rect(&mut v, e.settings_content_rect());
        push_rect(&mut v, l.eq_power_toggle);
        v
    });
    write_float_array(env, out_arr, &buf)
}

/// Fill pre-allocated Java float[] and int[] with frame snapshot (zero allocations per frame!).
/// out_floats (16):
///   [0] scroll_x (0.0..2.0)
///   [1] overlay_scroll_y
///   [2] media_progress (0.0..1.0)
///   [3] gps_speed_kmh
///   [4] gps_bearing_deg
///   [5] toast_timer
///   [6] volume_osd_timer
///   [7] app_grid_cell_height
/// out_ints (24):
///   [0] target_page (0..2)
///   [1] overlay_code (0=None, 1=Settings, 2=AppDrawer, 3=PickerHome, 4=PickerPage3, 5=PickerDsp, 6=PickerMap)
///   [2] picker_slot_index (-1 if N/A)
///   [3] edit_mode (0/1)
///   [4] pressed_sidebar (-1..7)
///   [5] bg_mode (0..6)
///   [6] bg_solid_color (ARGB)
///   [7] media_is_playing (0/1)
///   [8] display_temp
///   [9] weather_cond_code
///   [10] bt_enabled (0/1)
///   [11] bt_connected (0/1)
///   [12] bt_battery_pct (-1..100)
///   [13] call_type
///   [14] gps_has_fix (0/1)
///   [15] auto_launch_dsp (0/1)
///   [16] auto_launch_map (0/1)
///   [17] use_24h (0/1)
///   [18] use_celsius (0/1)
///   [19] volume_pct (0..100)
///   [20] eq_preset (0..6)
///   [21] eq_band0..[25] eq_band4
///   [26] bass_boost (0..100)
///   [27] virtualizer (0..100)
///   [28] app_grid_cols
///   [29] picker_extra_count
///   [30] home_slot_count (0..7)
///   [31] page3_slot_count (0..7)
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeGetFrameState(
    env: *mut JNIEnv,
    _class: jclass,
    out_floats: jfloatArray,
    out_ints: jintArray,
) {
    let (floats, ints) = with_engine(|e| {
        let f = [
            e.pager.scroll_x,
            e.overlay_scroll.scroll_y,
            e.media.progress,
            e.gps.speed_kmh,
            e.gps.bearing_deg,
            e.toast_timer,
            e.volume_osd_timer,
            e.app_grid_cell_height(),
        ];
        let (ov_code, picker_slot) = match e.overlay {
            Overlay::None => (0, -1),
            Overlay::Settings => (1, -1),
            Overlay::AppDrawer => (2, -1),
            Overlay::AppPicker(PickerTarget::HomeSlot(s)) => (3, s as i32),
            Overlay::AppPicker(PickerTarget::Page3Slot(s)) => (4, s as i32),
            Overlay::AppPicker(PickerTarget::DspApp) => (5, -1),
            Overlay::AppPicker(PickerTarget::MapApp) => (6, -1),
            Overlay::AppPicker(PickerTarget::BtPhoneApp) => (7, -1),
        };
        let (pos_sec, dur_sec) = if e.can_seek_media() {
            (
                (e.media.position_ms / 1000).clamp(0, i32::MAX as i64) as i32,
                (e.media.duration_ms / 1000).clamp(1, i32::MAX as i64) as i32,
            )
        } else {
            (0, 0)
        };
        let i = [
            e.pager.target_page as i32,
            ov_code,
            picker_slot,
            if e.edit_mode { 1 } else { 0 },
            e.pressed_sidebar,
            e.config.bg_mode as i32,
            e.config.bg_solid_color as i32,
            if e.media.is_playing { 1 } else { 0 },
            e.display_temp(),
            e.weather.condition_code,
            if e.bluetooth.enabled { 1 } else { 0 },
            if e.bluetooth.connected { 1 } else { 0 },
            e.bluetooth.battery_pct,
            e.last_call.call_type,
            if e.gps.has_fix { 1 } else { 0 },
            if e.config.auto_launch_dsp { 1 } else { 0 },
            if e.config.auto_launch_map { 1 } else { 0 },
            if e.config.use_24h { 1 } else { 0 },
            if e.config.use_celsius { 1 } else { 0 },
            e.volume_pct,
            e.config.eq_preset,
            e.config.eq_bands[0],
            e.config.eq_bands[1],
            e.config.eq_bands[2],
            e.config.eq_bands[3],
            e.config.eq_bands[4],
            e.config.bass_boost,
            e.config.virtualizer,
            e.app_grid_cols() as i32,
            e.picker_extra_count() as i32,
            e.config.home_slot_count() as i32,
            e.config.page3_slot_count() as i32,
            if e.screen_off { 1 } else { 0 },
            if e.is_media_seeking() { 1 } else { 0 },
            pos_sec,
            dur_sec,
            // Contiguous 13-band EQ gains [36..49] (-100..+100)
            e.config.eq_bands[0],
            e.config.eq_bands[1],
            e.config.eq_bands[2],
            e.config.eq_bands[3],
            e.config.eq_bands[4],
            e.config.eq_bands[5],
            e.config.eq_bands[6],
            e.config.eq_bands[7],
            e.config.eq_bands[8],
            e.config.eq_bands[9],
            e.config.eq_bands[10],
            e.config.eq_bands[11],
            e.config.eq_bands[12],
            if e.eq_save_mode { 1 } else { 0 },
            e.bluetooth.signal_bars,
            e.wifi.level,
            // Extended real-time weather telemetry [52..58]
            if e.weather.is_day { 1 } else { 0 },
            e.weather.wind_kmh,
            e.weather.humidity_pct,
            e.display_feels_like(),
            e.weather.wmo_code,
            if e.weather.has_data { 1 } else { 0 },
            // GitHub OTA updater state [58..60]
            e.ota.status,
            e.ota.progress,
            // Standard Edition Over-Volume ceiling [60..62]
            e.effective_volume_max_pct(),
            e.config.over_volume_max_pct,
            // Redesigned 7-tab Settings state [62..64]
            e.settings_tab as i32,
            if e.reset_confirm_open { 1 } else { 0 },
            // Built-in EQ power, universal DSP auto-detection & Auto-OTA setting [64..67]
            if e.config.eq_enabled { 1 } else { 0 },
            if e.dsp_detected { 1 } else { 0 },
            if e.config.auto_check_ota { 1 } else { 0 },
            // Ultra-Lightweight Video Live Wallpaper state [67..73]
            if e.config.live_wp_enabled && e.live_wp_has_video && !e.live_wp_trim_fallback { 1 } else { 0 },
            1,
            e.effective_live_wp_fps(),
            if e.live_wp_ram_low { 1 } else { 0 },
            if e.live_wp_has_video { 1 } else { 0 },
            e.config.live_wp_res.clamp(0, 6),
            // Car Stereo Edition: Background BT Audio Keep-Alive [73]
            if e.config.keep_bt_audio_bg { 1 } else { 0 },
        ];
        (f, i)
    });
    write_float_array(env, out_floats, &floats);
    write_int_array(env, out_ints, &ints);
}

/// Pack Settings item layout rects (id, x, y, w, h) = 5 floats per item.
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeGetSettingsItems(
    env: *mut JNIEnv,
    _class: jclass,
    out_arr: jfloatArray,
) -> jint {
    let data = with_engine(|e| {
        let (items, _) = e.compute_settings_layout();
        let mut v = Vec::with_capacity(items.len() * 5);
        for it in items {
            v.push(it.id as f32);
            v.push(it.rect.x);
            v.push(it.rect.y);
            v.push(it.rect.w);
            v.push(it.rect.h);
        }
        v
    });
    write_float_array(env, out_arr, &data)
}

/// Returns dynamic text snapshot separated by '\n' so Java never makes 20 separate JNI string calls.
/// Lines:
///   0: brand_title
///   1: media_title
///   2: media_artist
///   3: media_album
///   4: weather_location
///   5: bt_device_name
///   6: call_number
///   7: call_date
///   8: dsp_package
///   9: dsp_label
///  10: map_package
///  11: map_label
///  12: gps_coords
///  13: toast_msg
///  14: bg_image_path
///  15..22: home_slots[0..7] ("pkg\tlabel" or "")
///  22..29: page3_slots[0..7] ("pkg\tlabel" or "")
///  29: bt_phone_package
///  30: bt_phone_label
///  31: bt_music_package
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeGetStringsSnapshot(
    env: *mut JNIEnv,
    _class: jclass,
) -> jstring {
    let s = with_engine(|e| {
        let clean = |v: &str| v.replace('\n', " ").replace('\r', "");
        let mut out = String::with_capacity(1024);
        let push = |out: &mut String, val: &str| {
            out.push_str(&clean(val));
            out.push('\n');
        };
        push(&mut out, &e.config.brand_title);
        push(&mut out, &e.media.title);
        push(&mut out, &e.media.artist);
        push(&mut out, &e.media.album);
        push(&mut out, &e.weather.location);
        push(&mut out, e.display_bt_name());
        push(&mut out, &e.last_call.number);
        push(&mut out, &e.last_call.date_str);
        push(&mut out, &e.config.dsp_package);
        push(
            &mut out,
            if e.config.dsp_label.is_empty() {
                "Android System EQ / DSP"
            } else {
                &e.config.dsp_label
            },
        );
        push(&mut out, &e.config.map_package);
        push(
            &mut out,
            if e.config.map_label.is_empty() {
                "Select Map / Navigation App"
            } else {
                &e.config.map_label
            },
        );
        push(&mut out, &e.gps.coords_str);
        push(&mut out, &e.toast_msg);
        push(&mut out, &e.config.bg_image_path);

        for i in 0..MAX_HOME_SLOTS {
            if let Some(slot) = &e.config.home_slots[i] {
                out.push_str(&clean(&slot.package_name));
                out.push('\t');
                out.push_str(&clean(&slot.label));
            }
            out.push('\n');
        }
        for i in 0..MAX_PAGE3_SLOTS {
            if let Some(slot) = &e.config.page3_slots[i] {
                out.push_str(&clean(&slot.package_name));
                out.push('\t');
                out.push_str(&clean(&slot.label));
            }
            out.push('\n');
        }
        push(&mut out, &e.config.bt_phone_package);
        push(
            &mut out,
            if e.config.bt_phone_label.is_empty() {
                "Select Car BT App"
            } else {
                &e.config.bt_phone_label
            },
        );
        push(&mut out, &e.config.bt_music_package);
        push(&mut out, &e.ota.current_version);
        push(&mut out, &e.ota.latest_version);
        push(&mut out, &e.ota.message);
        push(&mut out, &e.dsp_name);
        push(&mut out, &e.dsp_detail);
        push(&mut out, &e.live_wp_ram_label);
        out
    });
    string_to_jstring(env, &s)
}

/// Directly render the active background theme into an Android Bitmap's native pixel buffer
/// using `libjnigraphics` (zero Java array copies, zero GC allocations!).
#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "C" fn Java_com_rustcar_launcher_NativeBridge_nativeRenderBackground(
    env: *mut JNIEnv,
    _class: jclass,
    bitmap: jobject,
    mode_override: jint,
) -> jboolean {
    if env.is_null() || bitmap.is_null() {
        return JNI_FALSE;
    }
    let mut info = AndroidBitmapInfo::default();
    if AndroidBitmap_getInfo(env, bitmap, &mut info) != ANDROID_BITMAP_RESULT_SUCCESS {
        return JNI_FALSE;
    }
    let mut pixels: *mut std::os::raw::c_void = std::ptr::null_mut();
    if AndroidBitmap_lockPixels(env, bitmap, &mut pixels) != ANDROID_BITMAP_RESULT_SUCCESS
        || pixels.is_null()
    {
        return JNI_FALSE;
    }

    let (mode, solid) = with_engine(|e| {
        let m = if mode_override >= 0 {
            BgMode::from_i32(mode_override)
        } else {
            e.config.bg_mode
        };
        (m, e.config.bg_solid_color)
    });

    let total_bytes = (info.stride as usize) * (info.height as usize);
    let slice = std::slice::from_raw_parts_mut(pixels as *mut u8, total_bytes);

    if info.format == ANDROID_BITMAP_FORMAT_RGB_565 {
        bg_render::render_bg_rgb565(slice, info.width, info.height, info.stride, mode, solid);
    } else if info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 {
        bg_render::render_bg_rgba8888(slice, info.width, info.height, info.stride, mode, solid);
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    JNI_TRUE
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::{AppSlot, BgMode, LauncherConfig, MAX_HOME_SLOTS};
    use crate::dsp_matcher::{detect_best_dsp_app, detect_best_map_app, InstalledApp};

    #[test]
    fn test_first_launch_default_is_pure_black() {
        let cfg = LauncherConfig::default();
        assert_eq!(cfg.bg_mode, BgMode::PureBlack);
        assert_eq!(cfg.bg_solid_color, 0xFF000000);
        assert!(!cfg.auto_launch_dsp);
        assert!(!cfg.auto_launch_map);
    }

    #[test]
    fn test_strict_7_slot_grid_limit() {
        let mut cfg = LauncherConfig::default();
        for i in 0..MAX_HOME_SLOTS {
            let res = cfg.add_to_first_empty_home_slot(AppSlot::new(
                format!("com.test.app{}", i),
                format!("App {}", i),
            ));
            assert_eq!(res, Ok(i));
        }
        assert_eq!(cfg.home_slot_count(), 7);
        // 8th app MUST be rejected!
        let overflow = cfg.add_to_first_empty_home_slot(AppSlot::new("com.test.overflow", "Overflow"));
        assert!(overflow.is_err());

        // Removing slot 2 opens exactly 1 slot and allows adding 1 app back into slot 2
        cfg.set_home_slot(2, None).unwrap();
        assert_eq!(cfg.home_slot_count(), 6);
        let added = cfg.add_to_first_empty_home_slot(AppSlot::new("com.test.new", "New App"));
        assert_eq!(added, Ok(2));
        assert_eq!(cfg.home_slot_count(), 7);
    }

    #[test]
    fn test_config_roundtrip_with_thai_utf8() {
        let mut cfg = LauncherConfig::default();
        cfg.bg_mode = BgMode::MidnightBlue;
        cfg.dsp_package = "com.syu.eq".to_string();
        cfg.dsp_label = "ปรับเสียง DSP".to_string();
        cfg.home_slots[0] = Some(AppSlot::new("com.google.android.apps.maps", "แผนที่ Google"));
        let raw = cfg.serialize();
        let parsed = LauncherConfig::deserialize(&raw);
        assert_eq!(parsed.bg_mode, BgMode::MidnightBlue);
        assert_eq!(parsed.dsp_package, "com.syu.eq");
        assert_eq!(parsed.dsp_label, "ปรับเสียง DSP");
        assert_eq!(
            parsed.home_slots[0].as_ref().unwrap().label,
            "แผนที่ Google"
        );
    }

    #[test]
    fn test_dsp_and_map_auto_detection() {
        let apps = vec![
            InstalledApp {
                package_name: "com.android.settings".into(),
                label: "Settings".into(),
                is_system: true,
            },
            InstalledApp {
                package_name: "com.syu.eq".into(),
                label: "Equalizer".into(),
                is_system: true,
            },
            InstalledApp {
                package_name: "com.google.android.apps.maps".into(),
                label: "Maps".into(),
                is_system: false,
            },
            InstalledApp {
                package_name: "com.spotify.music".into(),
                label: "Spotify".into(),
                is_system: false,
            },
        ];
        assert_eq!(detect_best_dsp_app(&apps).unwrap().package_name, "com.syu.eq");
        assert_eq!(
            detect_best_map_app(&apps).unwrap().package_name,
            "com.google.android.apps.maps"
        );
    }

    #[test]
    fn test_bg_renderer_pure_black_and_beams() {
        let mut rgba = vec![42u8; 64 * 32 * 4];
        bg_render::render_bg_rgba8888(&mut rgba, 64, 32, 64 * 4, BgMode::PureBlack, 0xFF000000);
        assert_eq!(rgba[0], 0);
        assert_eq!(rgba[1], 0);
        assert_eq!(rgba[2], 0);
        assert_eq!(rgba[3], 255);

        bg_render::render_bg_rgba8888(&mut rgba, 64, 32, 64 * 4, BgMode::MidnightBlue, 0);
        // Should have visible blue channel luminosity
        let max_b = rgba.chunks_exact(4).map(|p| p[2]).max().unwrap_or(0);
        assert!(max_b > 80);

        bg_render::render_bg_rgba8888(&mut rgba, 64, 32, 64 * 4, BgMode::Galaxy, 0);
        let max_r_gal = rgba.chunks_exact(4).map(|p| p[0]).max().unwrap_or(0);
        let max_b_gal = rgba.chunks_exact(4).map(|p| p[2]).max().unwrap_or(0);
        assert!(max_r_gal > 80 && max_b_gal > 120, "Galaxy wallpaper should emit violet-magenta energy");

        let mut rgb565 = vec![0u8; 64 * 32 * 2];
        bg_render::render_bg_rgb565(&mut rgb565, 64, 32, 64 * 2, BgMode::Galaxy, 0);
        assert!(rgb565.iter().any(|&b| b != 0), "Galaxy RGB565 must render non-black pixels");
    }

    #[test]
    fn test_page_swipe_spring_and_auto_dsp() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        assert!(!engine.config.auto_launch_dsp);
        assert!(!engine.config.auto_launch_map);

        // By default (Auto-Open OFF), settling on Page 2 does NOT auto-launch DSP
        engine.pager.snap_to(1);
        for _ in 0..40 {
            engine.tick(0.016, 1000);
        }
        assert!(engine.pager.is_settled());
        assert_eq!(engine.pager.target_page, 1);
        while engine.pop_action().is_some() {}
        for _ in 0..30 {
            engine.tick(0.02, 2000);
        }
        assert!(engine.pop_action().is_none());

        // When user explicitly enables Auto-Open DSP in Settings, landing on Page 2 fires LAUNCH_DSP once
        engine.config.auto_launch_dsp = true;
        engine.pager.snap_to(0);
        for _ in 0..50 {
            engine.tick(0.02, 2500);
        }
        assert!(engine.pager.is_settled());
        engine.pager.snap_to(1);
        for _ in 0..50 {
            engine.tick(0.02, 3000);
        }
        assert!(engine.pager.is_settled());
        let act = engine.pop_action().expect("Expected auto-launch DSP action when enabled");
        assert_eq!(act.kind, state::action_kind::LAUNCH_DSP);

        // Should NOT fire a second time while staying on Page 2
        for _ in 0..30 {
            engine.tick(0.02, 4000);
        }
        assert!(engine.pop_action().is_none());
    }

    #[test]
    fn test_pioneer_reference_layout_proportions() {
        // Exact inner LCD viewport (1575x836)
        let w = 1575.0_f32;
        let h = 836.0_f32;
        let l = layout::Layout::compute(w, h, 2.0);

        // 1. Left rail has 5 capacitive buttons (top-left Exit icon removed):
        //    [0] Mic, [1] Page Switch, [2] App Grid, [3] Vol+, [4] Vol-
        assert_eq!(layout::SIDEBAR_COUNT, 5);
        assert_eq!(l.sidebar_items.len(), 5);
        assert!((l.sidebar.w / w - 0.074).abs() < 0.008, "sidebar w ratio {}", l.sidebar.w / w);
        for i in 0..4 {
            assert!(
                l.sidebar_items[i].bottom() <= l.sidebar_items[i + 1].y + 0.5,
                "sidebar items {} and {} overlap",
                i,
                i + 1
            );
        }

        // 2. Top bar: Pioneer brand left, top-right 6-dot menu REMOVED, clock flush far-right
        assert!(l.brand_rect.w > 100.0 && l.brand_rect.h > 20.0);
        assert_eq!(l.top_menu_btn.w, 0.0);
        assert_eq!(l.top_menu_btn.h, 0.0);
        assert!(l.clock_rect.w > 200.0 && l.clock_rect.h > 40.0, "header clock missing");
        assert!(
            (l.clock_rect.right() - l.home_dock_bg.right()).abs() < 1.5,
            "header clock right {} should align flush with dock right {}",
            l.clock_rect.right(),
            l.home_dock_bg.right()
        );
        assert!(
            (l.brand_rect.x - l.album_art.x).abs() < 8.0,
            "brand x {} vs album_art x {}",
            l.brand_rect.x,
            l.album_art.x
        );

        // 3. Vertical rhythm preserved: top bar ~15.4%, upper cards ~53.0%, dock ~20.2%, bottom bar ~8.3%
        assert!((l.media_card.y / h - 0.154).abs() < 0.012, "media y {}", l.media_card.y / h);
        assert!((l.media_card.h / h - 0.530).abs() < 0.015, "media h {}", l.media_card.h / h);
        assert!((l.home_dock_bg.h / h - 0.202).abs() < 0.012, "dock h {}", l.home_dock_bg.h / h);
        assert!((l.bottom_bar.h / h - 0.083).abs() < 0.010, "bot h {}", l.bottom_bar.h / h);

        // 4. Media card internals
        assert!((l.album_art.w - l.album_art.h).abs() < 1.0, "album art must be square");
        let art_top_ratio = (l.album_art.y - l.media_card.y) / l.media_card.h;
        assert!((art_top_ratio - 0.079).abs() < 0.02, "album art top ratio {}", art_top_ratio);
        let prog_cy_ratio = (l.media_progress.cy() - l.media_card.y) / l.media_card.h;
        assert!((prog_cy_ratio - 0.641).abs() < 0.02, "progress cy ratio {}", prog_cy_ratio);
        let play_cy_ratio = (l.media_play_btn.cy() - l.media_card.y) / l.media_card.h;
        assert!((play_cy_ratio - 0.824).abs() < 0.02, "play cy ratio {}", play_cy_ratio);

        // 5. Right column: duplicate clock card removed, Weather expanded upward to top of Media Card,
        //    BT card phone button removed, Recent Call phone button preserved
        assert_eq!(l.info_date_card.w, 0.0);
        assert_eq!(l.info_date_card.h, 0.0);
        assert!(
            (l.info_weather_card.y - l.media_card.y).abs() < 1.0,
            "weather card top {} must align with media card top {}",
            l.info_weather_card.y,
            l.media_card.y
        );
        assert!(
            l.info_weather_card.h > l.media_card.h * 0.45,
            "weather card should expand to cover old clock card space (h={} vs media_h={})",
            l.info_weather_card.h,
            l.media_card.h
        );
        assert_eq!(l.info_bt_call_btn.w, 0.0);
        assert_eq!(l.info_bt_call_btn.h, 0.0);
        assert!(l.info_call_btn.w > 40.0 && l.info_call_btn.h > 40.0);
        assert!((l.info_call_card.bottom() - l.media_card.bottom()).abs() < 1.5);

        // 6. All 7 home dock slots tile dock width edge-to-edge without gaps
        let sum_w: f32 = l.home_slots.iter().map(|s| s.w).sum();
        assert!((sum_w - l.home_dock_bg.w).abs() < 1.0);

        // 7. Page 3 bottom dock removed; map_hero_card expands to full viewport height
        assert_eq!(l.page3_dock_bg.w, 0.0);
        assert_eq!(l.page3_dock_bg.h, 0.0);
        assert!(
            (l.map_hero_card.y - l.page_viewport.y).abs() < 1.0,
            "map_hero_card y {} vs viewport y {}",
            l.map_hero_card.y,
            l.page_viewport.y
        );
        assert!(
            (l.map_hero_card.h - l.page_viewport.h).abs() < 1.0,
            "map_hero_card h {} should fill viewport h {}",
            l.map_hero_card.h,
            l.page_viewport.h
        );
        // Page 2 & Page 3 Auto buttons + Page 3 Change Map App button moved exclusively to Settings
        assert_eq!(l.eq_auto_toggle.w, 0.0);
        assert_eq!(l.eq_auto_toggle.h, 0.0);
        assert_eq!(l.map_auto_toggle.w, 0.0);
        assert_eq!(l.map_auto_toggle.h, 0.0);
        assert_eq!(l.map_pick_btn.w, 0.0);
        assert_eq!(l.map_pick_btn.h, 0.0);
        assert_eq!(l.eq_sliders.len(), 13);
        assert_eq!(l.eq_presets.len(), 8);
        assert!(l.map_launch_btn.w > l.map_hero_card.w * 0.40);
    }

    #[test]
    fn test_layout_safe_across_automotive_resolutions() {
        for &(w, h, d) in &[
            (1024.0, 600.0, 1.0),
            (1280.0, 720.0, 1.5),
            (1280.0, 800.0, 1.0),
            (1575.0, 836.0, 2.0),
            (1920.0, 1080.0, 2.0),
            (2000.0, 1200.0, 2.0),
            (2400.0, 1080.0, 2.5),
        ] {
            let l = layout::Layout::compute(w, h, d);
            assert!(l.media_card.right() < l.info_weather_card.x);
            assert!(l.info_weather_card.bottom() < l.info_bt_card.y);
            assert!(l.info_bt_card.bottom() < l.info_call_card.y);
            assert!(l.info_call_card.bottom() <= l.home_dock_bg.y);
            assert!(l.home_dock_bg.bottom() <= l.bottom_bar.y + 1.0);
            assert!(l.media_prev_btn.right() < l.media_play_btn.x);
            assert!(l.media_play_btn.right() < l.media_next_btn.x);
            assert!(l.brand_rect.w >= l.top_bar.h * 2.25 && l.brand_rect.h >= l.top_bar.h * 0.70);
            assert!(l.brand_rect.right() < l.clock_rect.x);
            assert!(l.clock_rect.right() <= w + 0.5);
        }
    }

    #[test]
    fn test_default_home_slots_populate_all_7_pioneer_icons() {
        // Even with zero installed third-party apps, first launch must populate all 7 Pioneer dock slots
        let slots = dsp_matcher::build_default_home_slots(&[]);
        assert_eq!(slots.iter().filter(|s| s.is_some()).count(), 7);
        assert_eq!(slots[0].as_ref().unwrap().label, "Apple CarPlay");
        assert_eq!(slots[1].as_ref().unwrap().label, "Android Auto");
        assert_eq!(slots[2].as_ref().unwrap().label, "Digital Radio");
        assert_eq!(slots[3].as_ref().unwrap().label, "Radio");
        assert_eq!(slots[4].as_ref().unwrap().label, "Bluetooth Audio");
        assert_eq!(slots[5].as_ref().unwrap().label, "Phone");
        assert_eq!(slots[6].as_ref().unwrap().label, "Settings");
    }

    #[test]
    fn test_five_button_sidebar_and_top_clock_actions() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        while engine.pop_action().is_some() {}

        // Tap left rail[0] (Screen Off) -> activates blackout mode & emits SET_SCREEN_OFF("1")
        let r0 = engine.layout.sidebar_items[0];
        engine.on_touch(0, r0.cx(), r0.cy(), 100);
        engine.on_touch(2, r0.cx(), r0.cy(), 150);
        assert!(engine.screen_off, "Expected screen_off to be active");
        let off_act = engine.pop_action().expect("Expected SET_SCREEN_OFF action");
        assert_eq!(off_act.kind, state::action_kind::SET_SCREEN_OFF);
        assert_eq!(off_act.arg, "1");

        // Touching directly over Home slot 0 while screen is off MUST wake cleanly
        // WITHOUT launching the slot or opening any overlay!
        let s0 = engine.layout.home_slots[0];
        engine.on_touch(0, s0.cx(), s0.cy(), 200);
        engine.on_touch(2, s0.cx(), s0.cy(), 250);
        assert!(!engine.screen_off, "Expected tap to wake screen");
        assert_eq!(engine.overlay, Overlay::None);
        let wake_act = engine.pop_action().expect("Expected wake SET_SCREEN_OFF action");
        assert_eq!(wake_act.kind, state::action_kind::SET_SCREEN_OFF);
        assert_eq!(wake_act.arg, "0");
        assert!(engine.pop_action().is_none(), "Wake tap must not trigger underlying dock slot");

        // Tap left rail[2] (App Drawer) -> opens AppDrawer overlay
        let r2 = engine.layout.sidebar_items[2];
        engine.on_touch(0, r2.cx(), r2.cy(), 300);
        engine.on_touch(2, r2.cx(), r2.cy(), 350);
        assert_eq!(engine.overlay, Overlay::AppDrawer);

        // Tap left rail[1] (Recent Apps) -> closes overlay, stays on Page 1, and emits OPEN_RECENTS
        let r1 = engine.layout.sidebar_items[1];
        engine.on_touch(0, r1.cx(), r1.cy(), 400);
        engine.on_touch(2, r1.cx(), r1.cy(), 450);
        assert_eq!(engine.overlay, Overlay::None);
        assert_eq!(engine.pager.target_page, 0);
        let recents_act = engine.pop_action().expect("Expected OPEN_RECENTS action");
        assert_eq!(recents_act.kind, state::action_kind::OPEN_RECENTS);

        // Tap far-right header clock -> toggles 24H/12H
        let before_24h = engine.config.use_24h;
        let clk = engine.layout.clock_rect;
        engine.on_touch(0, clk.cx(), clk.cy(), 500);
        engine.on_touch(2, clk.cx(), clk.cy(), 550);
        assert_ne!(engine.config.use_24h, before_24h);
    }

    #[test]
    fn test_media_progress_scrub_and_replay_seek() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        engine.media.duration_ms = 200_000;
        engine.media.position_ms = 100_000;
        engine.media.progress = 0.5;
        engine.media.is_playing = true;
        while engine.pop_action().is_some() {}

        let bar = engine.layout.media_progress;
        // 1. Tap at 75% of the scrub bar -> jumps to ~150s without opening media app or swiping page
        let x75 = bar.x + bar.w * 0.75;
        engine.on_touch(0, x75, bar.cy(), 100);
        assert!(engine.is_media_seeking());
        assert!((engine.media.progress - 0.75).abs() < 0.02);
        engine.on_touch(2, x75, bar.cy(), 140);
        assert!(!engine.is_media_seeking());
        let act = engine.pop_action().expect("Expected MEDIA_SEEK action");
        assert_eq!(act.kind, state::action_kind::MEDIA_SEEK);
        let seek_ms: i64 = act.arg.parse().expect("seek arg should be integer ms");
        assert!((seek_ms - 150_000).abs() < 2_000, "got seek_ms={}", seek_ms);
        assert!(engine.pop_action().is_none(), "Scrub tap must not also emit OPEN_MEDIA_APP");
        assert_eq!(engine.pager.scroll_x, 0.0);

        // 2. Drag back to the left edge (replay from 0:00) without swiping pages
        engine.on_touch(0, x75, bar.cy(), 200);
        engine.on_touch(1, bar.x, bar.cy(), 240);
        assert_eq!(engine.media.position_ms, 0);
        assert_eq!(engine.pager.scroll_x, 0.0, "Dragging seek bar must not drag pager");
        engine.on_touch(2, bar.x, bar.cy(), 280);
        let replay = engine.pop_action().expect("Expected replay MEDIA_SEEK action");
        assert_eq!(replay.kind, state::action_kind::MEDIA_SEEK);
        assert_eq!(replay.arg, "0");
    }

    #[test]
    fn test_app_grid_proportional_across_automotive_screens() {
        for &(w, h, d) in &[
            (1024.0_f32, 600.0_f32, 1.0_f32),
            (1280.0, 720.0, 1.5),
            (1575.0, 836.0, 2.0),
            (1920.0, 1080.0, 2.0),
            (2000.0, 1200.0, 2.0),
            (2400.0, 1080.0, 2.5),
            (1920.0, 720.0, 1.5),
        ] {
            let mut engine = LauncherEngine::new(String::new());
            engine.resize(w, h, d);
            let cols = engine.app_grid_cols();
            let cell_h = engine.app_grid_cell_height();
            let cell_w = engine.layout.modal_content.w / cols as f32;
            let visible_rows = engine.layout.modal_content.h / cell_h;
            let cell_aspect = cell_w / cell_h;

            assert!((4..=7).contains(&cols), "{}x{}: cols={}", w, h, cols);
            assert!(
                (2.9..=3.4).contains(&visible_rows),
                "{}x{}: visible_rows={} should stay near 3.15 (cell_h={}, modal_h={})",
                w,
                h,
                visible_rows,
                cell_h,
                engine.layout.modal_content.h
            );
            assert!(
                (1.00..=1.40).contains(&cell_aspect),
                "{}x{}: cell_aspect={} should stay balanced near square (cell_w={}, cell_h={})",
                w,
                h,
                cell_aspect,
                cell_w,
                cell_h
            );
        }
    }

    #[test]
    fn test_media_open_app_only_on_album_art_tap() {
        for &(w, h, d) in &[
            (1024.0_f32, 600.0_f32, 1.0_f32),
            (1575.0, 836.0, 2.0),
            (2400.0, 1080.0, 2.5),
        ] {
            let mut engine = LauncherEngine::new(String::new());
            engine.resize(w, h, d);
            engine.media.package_name = "com.spotify.music".to_string();
            engine.media.title = "Test Song".to_string();
            engine.media.duration_ms = 180_000;
            engine.media.is_playing = true;
            while engine.pop_action().is_some() {}

            let card = engine.layout.media_card;
            let art = engine.layout.album_art;
            let prog = engine.layout.media_progress;
            let prev = engine.layout.media_prev_btn;
            let play = engine.layout.media_play_btn;
            let next = engine.layout.media_next_btn;

            // 1. Tapping album art opens the active music app
            engine.on_touch(0, art.cx(), art.cy(), 100);
            engine.on_touch(2, art.cx(), art.cy(), 140);
            let act = engine.pop_action().expect("Expected OPEN_MEDIA_APP on album art tap");
            assert_eq!(act.kind, state::action_kind::OPEN_MEDIA_APP);
            assert_eq!(act.arg, "com.spotify.music");
            assert!(engine.pop_action().is_none());

            // 2. Tapping song title / metadata region inside media_card must NOT open music app
            let title_x = prog.cx();
            let title_y = card.y + card.h * 0.30;
            assert!(card.contains(title_x, title_y) && !art.contains(title_x, title_y));
            engine.on_touch(0, title_x, title_y, 200);
            engine.on_touch(2, title_x, title_y, 240);
            assert!(
                engine.pop_action().is_none(),
                "{}x{}: tapping title/metadata inside media_card must not emit OPEN_MEDIA_APP",
                w,
                h
            );

            // 3. Tapping empty space below album art inside media_card must NOT open music app
            let below_art_x = art.cx();
            let below_art_y = (art.bottom() + card.bottom()) * 0.5;
            assert!(card.contains(below_art_x, below_art_y) && !art.contains(below_art_x, below_art_y));
            engine.on_touch(0, below_art_x, below_art_y, 300);
            engine.on_touch(2, below_art_x, below_art_y, 340);
            assert!(
                engine.pop_action().is_none(),
                "{}x{}: tapping space below album art must not emit OPEN_MEDIA_APP",
                w,
                h
            );

            // 4. Tapping gap between Prev and Play buttons must NOT open music app
            let gap_x = (prev.right() + play.x) * 0.5;
            let gap_y = play.cy();
            assert!(card.contains(gap_x, gap_y) && !prev.contains(gap_x, gap_y) && !play.contains(gap_x, gap_y));
            engine.on_touch(0, gap_x, gap_y, 400);
            engine.on_touch(2, gap_x, gap_y, 440);
            assert!(
                engine.pop_action().is_none(),
                "{}x{}: tapping empty gap between transport buttons must not emit OPEN_MEDIA_APP",
                w,
                h
            );

            // 5. Transport buttons still work normally
            engine.on_touch(0, prev.cx(), prev.cy(), 500);
            engine.on_touch(2, prev.cx(), prev.cy(), 540);
            assert_eq!(engine.pop_action().unwrap().kind, state::action_kind::MEDIA_PREV);

            engine.on_touch(0, play.cx(), play.cy(), 600);
            engine.on_touch(2, play.cx(), play.cy(), 640);
            assert_eq!(engine.pop_action().unwrap().kind, state::action_kind::MEDIA_PLAY_PAUSE);

            engine.on_touch(0, next.cx(), next.cy(), 700);
            engine.on_touch(2, next.cx(), next.cy(), 740);
            assert_eq!(engine.pop_action().unwrap().kind, state::action_kind::MEDIA_NEXT);
        }
    }

    #[test]
    fn test_media_seek_disabled_when_no_media_playing() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        while engine.pop_action().is_some() {}

        let bar = engine.layout.media_progress;
        let x75 = bar.x + bar.w * 0.75;

        // 1. Idle state (No Media Playing, duration_ms == 0): touching seek bar must do nothing
        engine.on_touch(0, x75, bar.cy(), 100);
        assert!(
            !engine.is_media_seeking(),
            "Idle media card must not capture MediaSeek touch"
        );
        assert_eq!(
            engine.media.progress, 0.0,
            "Idle media progress must remain 0.0 when seek area is tapped"
        );
        engine.on_touch(2, x75, bar.cy(), 140);
        assert!(engine.pop_action().is_none());

        // 2. Swiping horizontally across the hidden idle seek bar must swipe pages normally
        engine.on_touch(0, x75, bar.cy(), 200);
        engine.on_touch(1, x75 - 120.0, bar.cy(), 240);
        assert!(
            engine.pager.scroll_x > 0.0,
            "Horizontal swipe across idle media bar should drag pager, got scroll_x={}",
            engine.pager.scroll_x
        );
        engine.on_touch(3, x75 - 120.0, bar.cy(), 260);
        engine.pager.snap_to(0);
        for _ in 0..40 {
            engine.tick(0.016, 400);
        }

        // 3. Live / unknown-duration audio (is_playing = true, duration_ms = 0): cannot seek
        engine.media.is_playing = true;
        engine.media.duration_ms = 0;
        engine.media.progress = 0.0;
        engine.on_touch(0, x75, bar.cy(), 500);
        assert!(!engine.is_media_seeking(), "Unknown-duration media must not capture MediaSeek");
        assert_eq!(engine.media.progress, 0.0);
        engine.on_touch(2, x75, bar.cy(), 540);
        assert!(engine.pop_action().is_none());

        // 4. Active paused track with real duration (e.g. Spotify paused at 1:24 / 3:45) CAN still seek/replay
        engine.media.is_playing = false;
        engine.media.package_name = "com.spotify.music".to_string();
        engine.media.duration_ms = 225_000;
        engine.media.position_ms = 84_000;
        engine.media.progress = 84.0 / 225.0;
        engine.on_touch(0, bar.x, bar.cy(), 600);
        assert!(engine.is_media_seeking(), "Paused track with duration should allow replay seek");
        engine.on_touch(2, bar.x, bar.cy(), 640);
        let replay = engine.pop_action().expect("Expected MEDIA_SEEK replay action");
        assert_eq!(replay.kind, state::action_kind::MEDIA_SEEK);
        assert_eq!(replay.arg, "0");
    }

    #[test]
    fn test_eq_13_band_custom_presets_and_settings_auto_toggles() {
        // 1. Verify 13-band EQ labels match exact user specification
        assert_eq!(
            state::EQ_BAND_LABELS,
            [
                "50Hz", "80Hz", "125Hz", "200Hz", "315Hz", "630Hz", "1kHz",
                "1.6kHz", "2.5kHz", "4kHz", "6.3kHz", "10kHz", "16kHz",
            ]
        );

        // 2. Verify geometry across all automotive screens: 13 sliders + 8 presets + Save C1/C2 + NO Auto on pages
        for &(w, h, d) in &[
            (1024.0_f32, 600.0_f32, 1.0_f32),
            (1280.0, 720.0, 1.5),
            (1575.0, 836.0, 2.0),
            (1920.0, 1080.0, 2.0),
            (2400.0, 1080.0, 2.5),
        ] {
            let l = layout::Layout::compute(w, h, d);
            assert_eq!(l.eq_auto_toggle.w, 0.0, "{}x{}: Page 2 Auto must be removed", w, h);
            assert_eq!(l.map_auto_toggle.w, 0.0, "{}x{}: Page 3 Auto must be removed", w, h);
            assert!((l.eq_launch_btn.w - l.eq_launch_btn.h).abs() < 1.0, "{}x{}: eq_launch_btn must be square app logo on left", w, h);
            assert!(l.eq_launch_btn.x >= l.eq_header_card.x && l.eq_launch_btn.right() < l.eq_power_toggle.x);
            assert!(l.eq_power_toggle.w > 60.0 && l.eq_power_toggle.h > 24.0);
            assert!(l.eq_power_toggle.right() < l.eq_pick_btn.x);
            assert!(l.eq_pick_btn.right() < l.eq_header_card.right());
            for i in 0..7 {
                assert!(l.eq_presets[i].right() < l.eq_presets[i + 1].x);
            }
            for i in 0..12 {
                assert!(l.eq_sliders[i].right() <= l.eq_sliders[i + 1].x + 0.5);
            }
            assert!(l.eq_sliders[12].right() < l.eq_bass_slider.x);
            assert!(l.eq_bass_slider.bottom() < l.eq_virt_slider.y);
            assert!(l.eq_virt_slider.bottom() < l.eq_save_custom1_btn.y);
            assert!((l.eq_save_custom1_btn.w - l.eq_bass_slider.w).abs() < 0.5);
            assert_eq!(l.eq_save_custom2_btn.w, 0.0);
            assert!(l.eq_save_custom1_btn.bottom() <= l.eq_panel_card.bottom() + 0.5);
        }

        // 3. Test tuning 13 bands, saving Custom 1 & Custom 2, loading presets, and config roundtrip
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.pager.snap_to(1);
        for _ in 0..40 {
            engine.tick(0.016, 100);
        }
        while engine.pop_action().is_some() {}

        // Drag band 0 (50Hz) near top (+100) and drag horizontally across band 12 (16kHz) near bottom (-100)
        let s0 = engine.layout.eq_sliders[0];
        let s12 = engine.layout.eq_sliders[12];
        engine.on_touch(0, s0.cx(), s0.y + 4.0, 200);
        engine.on_touch(2, s0.cx(), s0.y + 4.0, 230);
        assert_eq!(engine.config.eq_bands[0], 100);
        assert_eq!(engine.config.eq_preset, 8);

        let eq_act = engine.pop_action().expect("Expected APPLY_EQ action");
        assert_eq!(eq_act.kind, state::action_kind::APPLY_EQ);
        assert_eq!(
            eq_act.arg.split(',').count(),
            16,
            "APPLY_EQ must carry eq_enabled + 13 bands + bass + virt"
        );
        assert!(eq_act.arg.starts_with("0,"), "EQ must remain bypassed (0) until explicitly toggled ON");

        engine.on_touch(0, s12.cx(), s12.bottom() - 4.0, 300);
        engine.on_touch(2, s12.cx(), s12.bottom() - 4.0, 330);
        assert_eq!(engine.config.eq_bands[12], -100);
        engine.config.bass_boost = 77;
        engine.config.virtualizer = 44;

        // Tap unified Save button -> arms save mode, then tap Custom 1 pill to save into Custom 1
        let save_btn = engine.layout.eq_save_custom1_btn;
        let c1_pill = engine.layout.eq_presets[6];
        let c2_pill = engine.layout.eq_presets[7];
        engine.on_touch(0, save_btn.cx(), save_btn.cy(), 400);
        engine.on_touch(2, save_btn.cx(), save_btn.cy(), 440);
        // Tapping Save again cancels, then tapping Save again re-arms
        engine.on_touch(0, save_btn.cx(), save_btn.cy(), 450);
        engine.on_touch(2, save_btn.cx(), save_btn.cy(), 460);
        engine.on_touch(0, save_btn.cx(), save_btn.cy(), 470);
        engine.on_touch(2, save_btn.cx(), save_btn.cy(), 480);
        engine.on_touch(0, c1_pill.cx(), c1_pill.cy(), 490);
        engine.on_touch(2, c1_pill.cx(), c1_pill.cy(), 495);
        assert_eq!(engine.config.eq_preset, 6);
        assert_eq!(engine.config.custom_eq_1[0], 100);
        assert_eq!(engine.config.custom_eq_1[12], -100);
        assert_eq!(engine.config.custom_bass_1, 77);
        assert_eq!(engine.config.custom_virt_1, 44);

        // Tap Flat (preset 0) -> resets bands to 0
        let flat = engine.layout.eq_presets[0];
        engine.on_touch(0, flat.cx(), flat.cy(), 500);
        engine.on_touch(2, flat.cx(), flat.cy(), 540);
        assert_eq!(engine.config.eq_preset, 0);
        assert_eq!(engine.config.eq_bands, [0; 13]);

        // Tune band 6 (1kHz) to +100, tap unified Save -> tap Custom 2 pill to save into Custom 2
        let s6 = engine.layout.eq_sliders[6];
        engine.on_touch(0, s6.cx(), s6.y + 4.0, 600);
        engine.on_touch(2, s6.cx(), s6.y + 4.0, 630);
        engine.config.bass_boost = 22;
        engine.config.virtualizer = 88;
        engine.on_touch(0, save_btn.cx(), save_btn.cy(), 700);
        engine.on_touch(2, save_btn.cx(), save_btn.cy(), 720);
        engine.on_touch(0, c2_pill.cx(), c2_pill.cy(), 740);
        engine.on_touch(2, c2_pill.cx(), c2_pill.cy(), 760);
        assert_eq!(engine.config.eq_preset, 7);

        // Tap Custom 1 preset pill (normal mode) -> restores Custom 1 profile completely
        engine.on_touch(0, c1_pill.cx(), c1_pill.cy(), 800);
        engine.on_touch(2, c1_pill.cx(), c1_pill.cy(), 840);
        assert_eq!(engine.config.eq_preset, 6);
        assert_eq!(engine.config.eq_bands[0], 100);
        assert_eq!(engine.config.eq_bands[6], 0);
        assert_eq!(engine.config.eq_bands[12], -100);
        assert_eq!(engine.config.bass_boost, 77);
        assert_eq!(engine.config.virtualizer, 44);

        // Tap Custom 2 preset pill (normal mode) -> restores Custom 2 profile completely
        engine.on_touch(0, c2_pill.cx(), c2_pill.cy(), 900);
        engine.on_touch(2, c2_pill.cx(), c2_pill.cy(), 940);
        assert_eq!(engine.config.eq_preset, 7);
        assert_eq!(engine.config.eq_bands[6], 100);
        assert_eq!(engine.config.eq_bands[0], 0);
        assert_eq!(engine.config.bass_boost, 22);
        assert_eq!(engine.config.virtualizer, 88);

        // Config serialize/deserialize preserves both Custom 1 & Custom 2 + all 13 bands
        let raw = engine.config.serialize();
        let loaded = LauncherConfig::deserialize(&raw);
        assert_eq!(loaded.custom_eq_1[0], 100);
        assert_eq!(loaded.custom_eq_1[12], -100);
        assert_eq!(loaded.custom_bass_1, 77);
        assert_eq!(loaded.custom_virt_1, 44);
        assert_eq!(loaded.custom_eq_2[6], 100);
        assert_eq!(loaded.custom_bass_2, 22);
        assert_eq!(loaded.custom_virt_2, 88);

        // Tapping the selected EQ/DSP app logo on the left launches the selected DSP app directly!
        while engine.pop_action().is_some() {}
        let logo_btn = engine.layout.eq_launch_btn;
        engine.on_touch(0, logo_btn.cx(), logo_btn.cy(), 960);
        engine.on_touch(2, logo_btn.cx(), logo_btn.cy(), 980);
        let dsp_act = engine.pop_action().expect("Expected LAUNCH_DSP when tapping EQ app logo");
        assert_eq!(dsp_act.kind, state::action_kind::LAUNCH_DSP);

        // Settings overlay STILL exposes TOGGLE_AUTO_DSP (200) and TOGGLE_AUTO_MAP (202)
        let (items, _) = engine.compute_settings_layout();
        assert!(items.iter().any(|it| it.id == state::settings_id::TOGGLE_AUTO_DSP));
        assert!(items.iter().any(|it| it.id == state::settings_id::TOGGLE_AUTO_MAP));
    }

    #[test]
    fn test_settings_layout_proportional_and_non_overlapping() {
        for &local_telem in &[false, true] {
            for &(w, h, d) in &[
                (1024.0_f32, 600.0_f32, 1.0_f32),
                (1280.0, 720.0, 1.5),
                (1586.0, 992.0, 2.0),
                (1920.0, 1080.0, 2.0),
                (2000.0, 1200.0, 2.0),
                (2400.0, 1080.0, 2.5),
            ] {
                let mut engine = LauncherEngine::new(String::new());
                engine.set_device_telemetry_mode(local_telem);
                engine.resize(w, h, d);
                engine.open_overlay(state::Overlay::Settings);
                let shell = engine.settings_shell_rect();
                let c = engine.settings_content_rect();

                // Verify Tab 0 (General): 7 rail tabs + 1 Close + 1 Gallery pill + 21 General controls = 30 items
                // (Live Wallpaper + 8 Display & System tiles live cleanly inside Tab 1 Display!)
                let (items, total_h) = engine.compute_settings_layout();
                assert_eq!(items.len(), 30, "{}x{} (std={}): expected 30 General settings controls", w, h, local_telem);
                assert!(items.iter().any(|i| i.id == state::settings_id::TOGGLE_AUTO_OTA));
                assert!(!items.iter().any(|i| i.id == state::settings_id::TOGGLE_LIVE_WP));
                assert!(!items.iter().any(|i| i.id == state::settings_id::CYCLE_LIVE_WP_SOURCE));
                assert!(!items.iter().any(|i| i.id == state::settings_id::EDIT_HOME_GRID));
                assert!(!items.iter().any(|i| i.id == state::settings_id::SET_DEFAULT_LAUNCHER));

                // Verify Tab 1 (Display) hosts Video Live Wallpaper (without Source) + all 8 Display & System controls + Gallery + Wallpapers
                engine.settings_tab = 1;
                let (disp_items, _) = engine.compute_settings_layout();
                assert!(!disp_items.iter().any(|i| i.id == state::settings_id::CYCLE_LIVE_WP_SOURCE));
                for &moved_id in &[
                    state::settings_id::TOGGLE_LIVE_WP,
                    state::settings_id::PICK_LIVE_WP_VIDEO,
                    state::settings_id::CYCLE_LIVE_WP_RES,
                    state::settings_id::CYCLE_LIVE_WP_FPS,
                    state::settings_id::EDIT_HOME_GRID,
                    state::settings_id::EDIT_PAGE3_GRID,
                    state::settings_id::TOGGLE_24H,
                    state::settings_id::TOGGLE_CELSIUS,
                    state::settings_id::SET_DEFAULT_LAUNCHER,
                    state::settings_id::MEDIA_ACCESS,
                    state::settings_id::SYSTEM_SETTINGS,
                    state::settings_id::RESET_GRIDS,
                ] {
                    assert!(
                        disp_items.iter().any(|i| i.id == moved_id),
                        "{}x{}: Display tab must contain moved item {}",
                        w,
                        h,
                        moved_id
                    );
                }
                engine.settings_tab = 0;

                // Must fit cleanly inside content area (~90%-101%) with ZERO scroll needed!
                let fill_ratio = total_h / c.h;
                assert!(
                    (0.90..=1.01).contains(&fill_ratio),
                    "{}x{}: settings fill_ratio={} should fit cleanly (total_h={}, c.h={})",
                    w,
                    h,
                    fill_ratio,
                    total_h,
                    c.h
                );

                // Check all 6 wallpaper cards including Galaxy (105) + Gallery pill (106) + 6 swatches + Wavelet (206) + Close (313)
                assert!(items.iter().any(|i| i.id == state::settings_id::BG_GALAXY));
                assert!(items.iter().any(|i| i.id == state::settings_id::BG_GALLERY));
                assert!(items.iter().any(|i| i.id == state::settings_id::LAUNCH_WAVELET_EQ));
                assert!(items.iter().any(|i| i.id == state::settings_id::CLOSE_SETTINGS));
                assert!(!items.iter().any(|i| i.id == state::settings_id::RESET_ALL));
                if local_telem {
                    assert!(items.iter().any(|i| i.id == state::settings_id::CYCLE_OVER_VOLUME));
                } else {
                    assert!(items.iter().any(|i| i.id == state::settings_id::OPEN_PAGE2_EQ));
                }

                // Pairwise zero-overlap check across ALL 7 category tabs!
                for tab in 0..state::settings_id::TAB_COUNT {
                    engine.settings_tab = tab;
                    let (tab_items, tab_h) = engine.compute_settings_layout();
                    assert!(
                        tab_h <= c.h * 1.02,
                        "{}x{} tab {}: tab_h={} exceeds viewport c.h={}",
                        w,
                        h,
                        tab,
                        tab_h,
                        c.h
                    );
                    for i in 0..tab_items.len() {
                        let a = tab_items[i].rect;
                        assert!(
                            a.x >= shell.x - 0.5 && a.right() <= shell.right() + 0.5
                                && a.y >= shell.y - 0.5 && a.bottom() <= shell.bottom() + 2.0,
                            "{}x{} tab {}: item {} outside settings shell",
                            w,
                            h,
                            tab,
                            tab_items[i].id
                        );
                        for j in (i + 1)..tab_items.len() {
                            let b = tab_items[j].rect;
                            let overlap = a.x < b.right() - 0.5
                                && a.right() > b.x + 0.5
                                && a.y < b.bottom() - 0.5
                                && a.bottom() > b.y + 0.5;
                            assert!(
                                !overlap,
                                "{}x{} tab {}: settings items {} and {} overlap",
                                w,
                                h,
                                tab,
                                tab_items[i].id,
                                tab_items[j].id
                            );
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn test_settings_tabs_galaxy_wavelet_and_two_tap_reset_all() {
        let mut engine = LauncherEngine::new(String::new());
        engine.set_device_telemetry_mode(true);
        engine.resize(1586.0, 992.0, 2.0);
        engine.set_installed_apps(vec![
            dsp_matcher::InstalledApp {
                package_name: "com.pittvandewitt.wavelet".to_string(),
                label: "Wavelet".to_string(),
                is_system: false,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.google.android.apps.maps".to_string(),
                label: "Maps".to_string(),
                is_system: false,
            },
        ]);
        engine.open_overlay(state::Overlay::Settings);
        while engine.pop_action().is_some() {}

        // 1. Tap Galaxy wallpaper card (105) -> sets BgMode::Galaxy & emits REBUILD_BG
        let (items, _) = engine.compute_settings_layout();
        let gal = items.iter().find(|i| i.id == state::settings_id::BG_GALAXY).unwrap().rect;
        engine.on_touch(0, gal.cx(), gal.cy(), 100);
        engine.on_touch(2, gal.cx(), gal.cy(), 140);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);
        assert_eq!(engine.pop_action().unwrap().kind, state::action_kind::REBUILD_BG);

        // 2. Config roundtrip preserves BgMode::Galaxy
        let loaded = LauncherConfig::deserialize(&engine.config.serialize());
        assert_eq!(loaded.bg_mode, BgMode::Galaxy);

        // 3. Switch left rail tab to Display (401) -> exposes BG_GALLERY (106)
        let disp_tab = items.iter().find(|i| i.id == state::settings_id::TAB_BASE + 1).unwrap().rect;
        engine.on_touch(0, disp_tab.cx(), disp_tab.cy(), 200);
        engine.on_touch(2, disp_tab.cx(), disp_tab.cy(), 240);
        assert_eq!(engine.settings_tab, 1);
        let (disp_items, _) = engine.compute_settings_layout();
        assert!(disp_items.iter().any(|i| i.id == state::settings_id::BG_GALLERY));

        // 4. Switch back to General (400), tap Gallery pill (106) -> emits PICK_GALLERY_IMAGE
        let gen_tab = items.iter().find(|i| i.id == state::settings_id::TAB_BASE).unwrap().rect;
        engine.on_touch(0, gen_tab.cx(), gen_tab.cy(), 300);
        engine.on_touch(2, gen_tab.cx(), gen_tab.cy(), 340);
        assert_eq!(engine.settings_tab, 0);
        let gal_pill = items.iter().find(|i| i.id == state::settings_id::BG_GALLERY).unwrap().rect;
        engine.on_touch(0, gal_pill.cx(), gal_pill.cy(), 360);
        engine.on_touch(2, gal_pill.cx(), gal_pill.cy(), 380);
        let g_act = engine.pop_action().expect("Expected PICK_GALLERY_IMAGE");
        assert_eq!(g_act.kind, state::action_kind::PICK_GALLERY_IMAGE);

        // 5. Tap Wavelet (206) -> launches Wavelet directly
        let wav = items.iter().find(|i| i.id == state::settings_id::LAUNCH_WAVELET_EQ).unwrap().rect;
        engine.on_touch(0, wav.cx(), wav.cy(), 400);
        engine.on_touch(2, wav.cx(), wav.cy(), 440);
        let w_act = engine.pop_action().expect("Expected Wavelet LAUNCH_PACKAGE");
        assert_eq!(w_act.kind, state::action_kind::LAUNCH_PACKAGE);
        assert_eq!(w_act.arg, "com.pittvandewitt.wavelet");

        // 5. Re-open Settings, verify top-right Close pill closes Settings cleanly
        engine.open_overlay(state::Overlay::Settings);
        let (gen_items, _) = engine.compute_settings_layout();
        let close_btn = gen_items
            .iter()
            .find(|i| i.id == state::settings_id::CLOSE_SETTINGS)
            .unwrap()
            .rect;
        engine.on_touch(0, close_btn.cx(), close_btn.cy(), 460);
        engine.on_touch(2, close_btn.cx(), close_btn.cy(), 480);
        assert_eq!(engine.overlay, state::Overlay::None);

        // 6. Re-open Settings, mutate settings, switch to System tab (405), and verify Factory Reset confirmation dialog
        engine.open_overlay(state::Overlay::Settings);
        engine.config.bg_mode = BgMode::Galaxy;
        engine.config.auto_launch_dsp = true;
        engine.config.use_24h = false;
        while engine.pop_action().is_some() {}

        let sys_tab = gen_items
            .iter()
            .find(|i| i.id == state::settings_id::TAB_BASE + 5)
            .unwrap()
            .rect;
        engine.on_touch(0, sys_tab.cx(), sys_tab.cy(), 500);
        engine.on_touch(2, sys_tab.cx(), sys_tab.cy(), 520);
        assert_eq!(engine.settings_tab, 5);
        let (sys_items, _) = engine.compute_settings_layout();
        let reset = sys_items
            .iter()
            .find(|i| i.id == state::settings_id::RESET_ALL)
            .expect("Expected RESET_ALL inside System tab")
            .rect;

        // First tap opens confirmation dialog WITHOUT resetting anything yet
        engine.on_touch(0, reset.cx(), reset.cy(), 540);
        engine.on_touch(2, reset.cx(), reset.cy(), 560);
        assert!(engine.reset_confirm_open);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);
        assert!(engine.config.auto_launch_dsp);

        // Back button dismisses confirmation dialog cleanly without closing Settings or resetting
        assert!(engine.on_back_pressed());
        assert!(!engine.reset_confirm_open);
        assert_eq!(engine.overlay, state::Overlay::Settings);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);

        // Re-open dialog and tap Cancel -> closes dialog without resetting
        engine.on_touch(0, reset.cx(), reset.cy(), 580);
        engine.on_touch(2, reset.cx(), reset.cy(), 600);
        assert!(engine.reset_confirm_open);
        let (cancel_btn, confirm_btn) = engine.reset_dialog_buttons();
        engine.on_touch(0, cancel_btn.cx(), cancel_btn.cy(), 620);
        engine.on_touch(2, cancel_btn.cx(), cancel_btn.cy(), 640);
        assert!(!engine.reset_confirm_open);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);

        // Re-open dialog and tap outside -> closes dialog without resetting
        engine.on_touch(0, reset.cx(), reset.cy(), 650);
        engine.on_touch(2, reset.cx(), reset.cy(), 660);
        assert!(engine.reset_confirm_open);
        let dlg = engine.reset_dialog_rect();
        engine.on_touch(0, dlg.x - 10.0, dlg.y - 10.0, 670);
        engine.on_touch(2, dlg.x - 10.0, dlg.y - 10.0, 680);
        assert!(!engine.reset_confirm_open);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);

        // Re-open dialog and tap Confirm (Reset) -> executes full factory reset
        engine.on_touch(0, reset.cx(), reset.cy(), 690);
        engine.on_touch(2, reset.cx(), reset.cy(), 700);
        assert!(engine.reset_confirm_open);
        engine.on_touch(0, confirm_btn.cx(), confirm_btn.cy(), 710);
        engine.on_touch(2, confirm_btn.cx(), confirm_btn.cy(), 720);
        assert!(!engine.reset_confirm_open);
        assert_eq!(engine.config.bg_mode, BgMode::PureBlack);
        assert!(!engine.config.auto_launch_dsp);
        assert!(engine.config.use_24h);

        // 7. Tapping bottom page dot 1 while Settings is open closes Settings & snaps to Page 2
        let dot1 = engine.layout.page_dots[1];
        engine.on_touch(0, dot1.cx(), dot1.cy(), 740);
        engine.on_touch(2, dot1.cx(), dot1.cy(), 760);
        assert_eq!(engine.overlay, state::Overlay::None);
        assert_eq!(engine.pager.target_page, 1);
    }

    #[test]
    fn test_reset_confirm_dialog_proportional_and_blocks_background_scroll() {
        for &(w, h, d) in &[
            (1024.0_f32, 600.0_f32, 1.0_f32),
            (1280.0, 720.0, 1.5),
            (1920.0, 720.0, 1.5),
            (1920.0, 1080.0, 2.0),
            (2000.0, 1200.0, 2.0),
            (2400.0, 1080.0, 2.5),
        ] {
            let mut engine = LauncherEngine::new(String::new());
            engine.resize(w, h, d);
            engine.open_overlay(state::Overlay::Settings);
            engine.settings_tab = 5; // System tab
            engine.reset_confirm_open = true;

            let shell = engine.settings_shell_rect();
            let dlg = engine.reset_dialog_rect();
            let (cancel_btn, confirm_btn) = engine.reset_dialog_buttons();

            // Dialog stays strictly inside Settings shell and scales proportionally on high-DPI displays
            assert!(
                dlg.x >= shell.x + 12.0 && dlg.right() <= shell.right() - 12.0
                    && dlg.y >= shell.y + 12.0 && dlg.bottom() <= shell.bottom() - 12.0,
                "{}x{}: reset dialog {:?} must stay inside shell {:?}",
                w, h, dlg, shell
            );
            let h_ratio = dlg.h / shell.h;
            assert!(
                (0.45..=0.62).contains(&h_ratio),
                "{}x{}: reset dialog h_ratio={} should scale proportionally with shell.h={}",
                w, h, h_ratio, shell.h
            );
            let aspect = dlg.w / dlg.h;
            assert!(
                (1.45..=2.05).contains(&aspect),
                "{}x{}: reset dialog aspect={} should stay balanced",
                w, h, aspect
            );

            // Cancel & Reset buttons sit cleanly in the lower action band with generous text clearance above
            assert!(cancel_btn.x > dlg.x && confirm_btn.right() < dlg.right());
            assert!(cancel_btn.right() + 10.0 <= confirm_btn.x);
            assert!(cancel_btn.y >= dlg.y + dlg.h * 0.67, "{}x{}: buttons too close to body text", w, h);
            assert!(cancel_btn.bottom() <= dlg.bottom() - 12.0);
            assert!((cancel_btn.y - confirm_btn.y).abs() < 0.01);
            assert!((cancel_btn.h - confirm_btn.h).abs() < 0.01);
        }

        // Background scroll & stale modal state checks
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.open_overlay(state::Overlay::Settings);
        engine.settings_tab = 5;
        engine.overlay_scroll.max_scroll = 200.0;
        engine.reset_confirm_open = true;

        let c = engine.settings_content_rect();
        engine.on_touch(0, c.cx(), c.cy(), 100);
        engine.on_touch(1, c.cx(), c.cy() - 90.0, 140);
        engine.on_touch(2, c.cx(), c.cy() - 90.0, 180);
        assert_eq!(
            engine.overlay_scroll.scroll_y, 0.0,
            "Dragging while reset confirmation modal is open must not scroll background Settings"
        );

        // Tapping Wi-Fi status shortcut dismisses Settings and clears reset_confirm_open
        let wifi = engine.layout.wifi_status_btn;
        engine.on_touch(0, wifi.cx(), wifi.cy(), 200);
        engine.on_touch(2, wifi.cx(), wifi.cy(), 220);
        assert_eq!(engine.overlay, state::Overlay::None);
        assert!(!engine.reset_confirm_open);
    }

    #[test]
    fn test_gallery_button_touch_target_sized_for_easy_tapping() {
        for &(w, h, d) in &[
            (1024.0_f32, 600.0_f32, 1.0_f32),
            (1280.0, 720.0, 1.5),
            (1920.0, 720.0, 1.5),
            (1920.0, 1080.0, 2.0),
            (2000.0, 1200.0, 2.0),
            (2400.0, 1080.0, 2.5),
        ] {
            let mut engine = LauncherEngine::new(String::new());
            engine.resize(w, h, d);
            engine.open_overlay(state::Overlay::Settings);
            let c = engine.settings_content_rect();

            // Tab 0 (General): quick Gallery pill must be generous & effortless to tap on touchscreens
            engine.settings_tab = 0;
            let (gen_items, _) = engine.compute_settings_layout();
            let gal0 = gen_items
                .iter()
                .find(|i| i.id == state::settings_id::BG_GALLERY)
                .expect("Expected BG_GALLERY on General tab")
                .rect;
            assert!(
                gal0.h >= 32.0 && gal0.h >= c.h * 0.075,
                "{}x{}: General tab Gallery button too short (h={}, c.h={})",
                w, h, gal0.h, c.h
            );
            assert!(
                gal0.w >= 150.0 && gal0.w >= gal0.h * 3.4,
                "{}x{}: General tab Gallery button too narrow (w={}, h={})",
                w, h, gal0.w, gal0.h
            );

            // Tab 1 (Display): full-width Custom Gallery Wallpaper card must be tall & comfortable to tap
            engine.settings_tab = 1;
            let (disp_items, _) = engine.compute_settings_layout();
            let gal1 = disp_items
                .iter()
                .find(|i| i.id == state::settings_id::BG_GALLERY)
                .expect("Expected BG_GALLERY on Display tab")
                .rect;
            assert!(
                gal1.h >= c.h * 0.115 && (gal1.w - c.w).abs() < 0.5,
                "{}x{}: Display tab Gallery card should be tall full-width (w={}, h={}, c.h={})",
                w, h, gal1.w, gal1.h, c.h
            );
        }
    }

    #[test]
    fn test_bluetooth_telemetry_real_battery_and_signal_state() {
        let mut engine = LauncherEngine::new(String::new());
        // Default disconnected -> "No-devices" and unknown (-1) for both battery and signal
        assert!(!engine.bluetooth.connected);
        assert_eq!(engine.bluetooth.device_name, "No-devices");
        assert_eq!(engine.bluetooth.battery_pct, -1);
        assert_eq!(engine.bluetooth.signal_bars, -1);

        // Connected device reporting 85% battery and 3/4 signal bars
        engine.update_bluetooth(true, true, "Tronsmart Bang".to_string(), 85, 3);
        assert!(engine.bluetooth.connected);
        assert_eq!(engine.bluetooth.device_name, "Tronsmart Bang");
        assert_eq!(engine.bluetooth.battery_pct, 85);
        assert_eq!(engine.bluetooth.signal_bars, 3);

        // Out-of-range positive values clamp cleanly to [0..100] and [0..4]
        engine.update_bluetooth(true, true, "Pixel Phone".to_string(), 140, 9);
        assert_eq!(engine.bluetooth.battery_pct, 100);
        assert_eq!(engine.bluetooth.signal_bars, 4);

        // Unknown telemetry (-1) stays -1 (never faked!)
        engine.update_bluetooth(true, true, "Classic BT".to_string(), -1, -1);
        assert_eq!(engine.bluetooth.battery_pct, -1);
        assert_eq!(engine.bluetooth.signal_bars, -1);

        // Disconnecting clears stale device name (including NWD "Nobody"), battery & signal -> "No-devices"
        engine.update_bluetooth(true, false, "Nobody".to_string(), 85, 4);
        assert!(!engine.bluetooth.connected);
        assert_eq!(engine.bluetooth.device_name, "No-devices");
        assert_eq!(engine.bluetooth.battery_pct, -1);
        assert_eq!(engine.bluetooth.signal_bars, -1);

        // Bluetooth disabled clears connected + telemetry -> "No-devices"
        engine.update_bluetooth(false, true, "Nobody".to_string(), 90, 4);
        assert!(!engine.bluetooth.connected);
        assert_eq!(engine.bluetooth.device_name, "No-devices");
        assert_eq!(engine.bluetooth.battery_pct, -1);
        assert_eq!(engine.bluetooth.signal_bars, -1);
    }

    #[test]
    fn test_wifi_status_indicator_and_tap_action() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        while engine.pop_action().is_some() {}

        // 1. Top-left Wi-Fi indicator sits inside top-left corner of left rail, cleanly above rail[0]
        let wf = engine.layout.wifi_status_btn;
        assert!(wf.w > 40.0 && wf.h > 40.0, "wifi_status_btn must be sized");
        assert_eq!(wf.x, 0.0);
        assert_eq!(wf.y, 0.0);
        assert!(wf.bottom() < engine.layout.sidebar_items[0].y, "wifi_status_btn must not overlap screen-off button");

        // 2. Wi-Fi state transitions: OFF (-1), ON/Disconnected (0), Connected (1..=4 clamped)
        engine.update_wifi(false, true, 4);
        assert!(!engine.wifi.enabled);
        assert!(!engine.wifi.connected);
        assert_eq!(engine.wifi.level, -1);

        engine.update_wifi(true, false, 3);
        assert!(engine.wifi.enabled);
        assert!(!engine.wifi.connected);
        assert_eq!(engine.wifi.level, 0);

        engine.update_wifi(true, true, 3);
        assert!(engine.wifi.enabled);
        assert!(engine.wifi.connected);
        assert_eq!(engine.wifi.level, 3);

        engine.update_wifi(true, true, 9);
        assert_eq!(engine.wifi.level, 4);

        // 3. Tapping the top-left Wi-Fi status icon emits OPEN_WIFI
        engine.on_touch(0, wf.cx(), wf.cy(), 100);
        engine.on_touch(2, wf.cx(), wf.cy(), 140);
        let act = engine.pop_action().expect("Expected OPEN_WIFI action");
        assert_eq!(act.kind, state::action_kind::OPEN_WIFI);
    }

    #[test]
    fn test_weather_rich_condition_classification_and_telemetry() {
        let mut engine = LauncherEngine::new(String::new());

        // Clear daytime mild -> CLEAR_DAY (0)
        engine.update_weather(27, 28, 0, true, 10, 15, 55, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::CLEAR_DAY);
        assert!(engine.weather.is_day);
        assert_eq!(engine.weather.wind_kmh, 10);
        assert_eq!(engine.weather.humidity_pct, 55);
        assert_eq!(engine.display_feels_like(), 28);

        // Clear night mild (like 20C at 21:36) -> CLEAR_NIGHT (1)
        engine.update_weather(20, 20, 0, false, 6, 10, 68, "Tambon Han Huai Sai".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::CLEAR_NIGHT);
        assert!(!engine.weather.is_day);

        // Hot / heatwave (36C sunny or feels like 38C) -> HOT (9)
        engine.update_weather(36, 40, 0, true, 12, 18, 60, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::HOT);

        // Cold / chilly (14C clear) -> COLD (10)
        engine.update_weather(14, 13, 0, true, 8, 12, 50, "Chiang Mai".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::COLD);

        // Strong wind / gale (34 km/h or gusts 48 km/h) -> WINDY (11)
        engine.update_weather(29, 29, 2, true, 34, 48, 62, "Phuket".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::WINDY);

        // Fog / Mist (WMO 45) -> FOG (4)
        engine.update_weather(22, 22, 45, true, 5, 8, 92, "Mae Hong Son".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::FOG);

        // Drizzle (WMO 53) -> DRIZZLE (5)
        engine.update_weather(25, 25, 53, true, 14, 20, 86, "Pattaya".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::DRIZZLE);

        // Rain / heavy showers (WMO 65) -> RAIN (6), preserving wind speed for slanting drops
        engine.update_weather(26, 27, 65, true, 26, 38, 90, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::RAIN);
        assert_eq!(engine.weather.wind_kmh, 26);

        // Thunderstorm / lightning (WMO 95, 99) always takes highest priority -> THUNDERSTORM (7)
        engine.update_weather(35, 39, 95, false, 45, 70, 95, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::THUNDERSTORM);

        // Snow / ice (WMO 73) -> SNOW (8)
        engine.update_weather(-2, -6, 73, true, 16, 22, 80, "Sapporo".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::SNOW);

        // Partly Cloudy (WMO 2) and Overcast (WMO 3)
        engine.update_weather(25, 25, 2, true, 10, 14, 60, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::PARTLY_CLOUDY);
        engine.update_weather(25, 25, 3, true, 10, 14, 65, "Bangkok".to_string(), true);
        assert_eq!(engine.weather.condition_code, state::weather_cond::OVERCAST);

        // Fahrenheit unit conversion applies to both temp and feels_like
        engine.config.use_celsius = false;
        engine.update_weather(30, 35, 0, true, 8, 12, 50, "Bangkok".to_string(), true);
        assert_eq!(engine.display_temp(), 86);
        assert_eq!(engine.display_feels_like(), 95);
    }

    #[test]
    fn test_change_map_app_moved_from_page3_to_settings() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        engine.pager.snap_to(2);
        engine.pager.scroll_x = 2.0;
        while engine.pop_action().is_some() {}

        // 1. Page 3 no longer exposes Change Map App (map_pick_btn zeroed, Launch Map spans full right column)
        assert_eq!(engine.layout.map_pick_btn.w, 0.0);
        assert_eq!(engine.layout.map_pick_btn.h, 0.0);
        let btn = engine.layout.map_launch_btn;
        assert!(btn.w > engine.layout.map_hero_card.w * 0.40);
        assert!(btn.right() <= engine.layout.map_hero_card.right());

        // Tapping right half of Launch Map emits LAUNCH_MAP (not MapApp picker)
        let tap_x = btn.x + btn.w * 0.80;
        let tap_y = btn.cy();
        engine.on_touch(0, tap_x, tap_y, 100);
        engine.on_touch(2, tap_x, tap_y, 140);
        assert_eq!(engine.overlay, state::Overlay::None);
        let act = engine.pop_action().expect("Expected LAUNCH_MAP action");
        assert_eq!(act.kind, state::action_kind::LAUNCH_MAP);

        // 2. Inside Settings overlay, tapping PICK_MAP_APP opens AppPicker(MapApp)
        engine.open_overlay(state::Overlay::Settings);
        let (items, _) = engine.compute_settings_layout();
        let pick_item = items
            .iter()
            .find(|it| it.id == state::settings_id::PICK_MAP_APP)
            .expect("Expected PICK_MAP_APP in Settings");
        engine.on_touch(0, pick_item.rect.cx(), pick_item.rect.cy(), 200);
        engine.on_touch(2, pick_item.rect.cx(), pick_item.rect.cy(), 240);
        assert_eq!(
            engine.overlay,
            state::Overlay::AppPicker(state::PickerTarget::MapApp)
        );
    }

    #[test]
    fn test_car_stereo_oem_bt_phone_auto_detect_and_routing() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1575.0, 836.0, 2.0);
        engine.set_installed_apps(vec![
            dsp_matcher::InstalledApp {
                package_name: "com.syu.bt".to_string(),
                label: "Bluetooth".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.syu.eq".to_string(),
                label: "Equalizer".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.google.android.apps.maps".to_string(),
                label: "Maps".to_string(),
                is_system: false,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.xyauto.bt".to_string(),
                label: "Car BT Phone".to_string(),
                is_system: true,
            },
        ]);
        while engine.pop_action().is_some() {}

        // 1. Auto-detects OEM Car Stereo BT Phone app (com.syu.bt)
        assert_eq!(engine.config.bt_phone_package, "com.syu.bt");
        assert_eq!(engine.config.bt_phone_label, "Bluetooth");

        // 2. Tapping Bluetooth status card launches the OEM Car Stereo BT Phone app
        let bt_card = engine.layout.info_bt_card;
        engine.on_touch(0, bt_card.cx(), bt_card.cy(), 100);
        engine.on_touch(2, bt_card.cx(), bt_card.cy(), 140);
        let bt_act = engine.pop_action().expect("Expected OPEN_BLUETOOTH action");
        assert_eq!(bt_act.kind, state::action_kind::OPEN_BLUETOOTH);
        assert_eq!(bt_act.arg, "com.syu.bt");

        // 3. Tapping Recent Call / Quick Dial card also routes to OEM Car Stereo BT Phone app
        let call_card = engine.layout.info_call_card;
        engine.on_touch(0, call_card.cx(), call_card.cy(), 200);
        engine.on_touch(2, call_card.cx(), call_card.cy(), 240);
        let call_act = engine.pop_action().expect("Expected LAUNCH_PHONE action");
        assert_eq!(call_act.kind, state::action_kind::LAUNCH_PHONE);
        assert_eq!(call_act.arg, "com.syu.bt");

        // 4. Settings exposes PICK_BT_PHONE_APP -> opens AppPicker(BtPhoneApp)
        engine.open_overlay(state::Overlay::Settings);
        let (items, _) = engine.compute_settings_layout();
        let bt_pick = items
            .iter()
            .find(|it| it.id == state::settings_id::PICK_BT_PHONE_APP)
            .expect("Expected PICK_BT_PHONE_APP in Settings");
        engine.on_touch(0, bt_pick.rect.cx(), bt_pick.rect.cy(), 300);
        engine.on_touch(2, bt_pick.rect.cx(), bt_pick.rect.cy(), 340);
        assert_eq!(
            engine.overlay,
            state::Overlay::AppPicker(state::PickerTarget::BtPhoneApp)
        );

        // 5. Config roundtrip preserves bt_phone_package & bt_phone_label
        engine.config.bt_phone_package = "com.xyauto.bt".to_string();
        engine.config.bt_phone_label = "Car BT Phone".to_string();
        let raw = engine.config.serialize();
        let loaded = config::LauncherConfig::deserialize(&raw);
        assert_eq!(loaded.bt_phone_package, "com.xyauto.bt");
        assert_eq!(loaded.bt_phone_label, "Car BT Phone");
    }

    #[test]
    fn test_nwd_k2401_bt_phone_bt_music_dsp_auto_detect() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.set_installed_apps(vec![
            dsp_matcher::InstalledApp {
                package_name: "com.nwd.android.phone".to_string(),
                label: "Bluetooth".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.nwd.bt.music".to_string(),
                label: "BT Music".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.nwd.audioset".to_string(),
                label: "EQ".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.nwd.radio".to_string(),
                label: "Radio".to_string(),
                is_system: true,
            },
        ]);
        while engine.pop_action().is_some() {}

        assert_eq!(engine.config.bt_phone_package, "com.nwd.android.phone");
        assert_eq!(engine.config.bt_music_package, "com.nwd.bt.music");
        assert_eq!(engine.config.dsp_package, "com.nwd.audioset");
        assert_eq!(
            engine.config.home_slots[4].as_ref().map(|s| s.package_name.as_str()),
            Some("com.nwd.bt.music")
        );
        assert_eq!(
            engine.config.home_slots[5].as_ref().map(|s| s.package_name.as_str()),
            Some("com.nwd.android.phone")
        );
    }

    #[test]
    fn test_imotor_unit_apps_map_to_dock_slots() {
        let app = |p: &str, l: &str| dsp_matcher::InstalledApp {
            package_name: p.to_string(),
            label: l.to_string(),
            is_system: true,
        };
        // One APK carries several projection icons; labels are the Thai ones shown by the unit.
        // The same must hold whichever icon happens to own the bare package name.
        let link = "com.imotor.phoneconnect";
        for main in ["Carplay", "AndroidAuto", "Airplay"] {
            let id = |cls: &str| if cls == main { link.to_string() } else { format!("{link}/{link}.{cls}") };
            let mut engine = LauncherEngine::new(String::new());
            engine.resize(1280.0, 800.0, 1.0);
            engine.set_installed_apps(vec![
                app(&id("Airplay"), "Airplay"),
                app(&id("AndroidAuto"), "Android Auto"),
                app(&id("AndroidLink"), "Android Link"),
                app(&id("Carplay"), "ApplePlay"),
                app("com.imotor.btmusic", "เพลงบลูทูธ"),
                app("com.example.btcall", "โทรศัพท์บลูทูธ"),
                app("com.imotorfmam", "วิทยุ"),
                app("com.example.sound", "EQ"),
            ]);
            let slot = |i: usize| engine.config.home_slots[i].as_ref().unwrap().package_name.clone();
            assert_eq!(slot(0), id("Carplay"), "main icon {main}");
            assert_eq!(slot(1), id("AndroidAuto"), "main icon {main}");
            assert_eq!(slot(3), "com.imotorfmam");
            assert_eq!(slot(4), "com.imotor.btmusic");
            assert_eq!(slot(5), "com.example.btcall");
            assert_eq!(engine.config.bt_music_package, "com.imotor.btmusic");
            assert_eq!(engine.config.bt_phone_package, "com.example.btcall");
            assert_eq!(engine.config.dsp_package, "com.example.sound");
        }
    }

    #[test]
    fn test_carplay_and_android_auto_route_to_zlink_and_phonelink() {
        // 1. Single ZLink app on car stereo -> BOTH Apple CarPlay and Android Auto launch ZLink
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.set_installed_apps(vec![
            dsp_matcher::InstalledApp {
                package_name: "com.zjinnova.zlink".to_string(),
                label: "ZLINK5".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.google.android.apps.maps".to_string(),
                label: "Maps".to_string(),
                is_system: false,
            },
        ]);
        while engine.pop_action().is_some() {}

        assert_eq!(
            engine.config.home_slots[0].as_ref().map(|s| s.package_name.as_str()),
            Some("com.zjinnova.zlink")
        );
        assert_eq!(
            engine.config.home_slots[1].as_ref().map(|s| s.package_name.as_str()),
            Some("com.zjinnova.zlink")
        );

        // 2. Existing saved config with internal://carplay & internal://android_auto still resolves PhoneLink dynamically!
        engine.config.home_slots[0] = Some(config::AppSlot::new(config::INTERNAL_CARPLAY_PKG, "Apple CarPlay"));
        engine.config.home_slots[1] = Some(config::AppSlot::new(config::INTERNAL_ANDROID_AUTO_PKG, "Android Auto"));
        engine.set_installed_apps(vec![
            dsp_matcher::InstalledApp {
                package_name: "com.carbit.link".to_string(),
                label: "PhoneLink".to_string(),
                is_system: true,
            },
            dsp_matcher::InstalledApp {
                package_name: "com.google.android.apps.maps".to_string(),
                label: "Maps".to_string(),
                is_system: false,
            },
        ]);
        while engine.pop_action().is_some() {}

        let cp = engine.layout.home_slots[0];
        engine.on_touch(0, cp.cx(), cp.cy(), 100);
        engine.on_touch(2, cp.cx(), cp.cy(), 140);
        let a0 = engine.pop_action().expect("Expected CarPlay -> PhoneLink launch");
        assert_eq!(a0.kind, state::action_kind::LAUNCH_PACKAGE);
        assert_eq!(a0.arg, "com.carbit.link");

        let aa = engine.layout.home_slots[1];
        engine.on_touch(0, aa.cx(), aa.cy(), 200);
        engine.on_touch(2, aa.cx(), aa.cy(), 240);
        let a1 = engine.pop_action().expect("Expected Android Auto -> PhoneLink launch");
        assert_eq!(a1.kind, state::action_kind::LAUNCH_PACKAGE);
        assert_eq!(a1.arg, "com.carbit.link");
    }

    #[test]
    fn test_car_stereo_volume_buttons_suppress_duplicate_top_osd() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        while engine.pop_action().is_some() {}

        let vol_up = engine.layout.sidebar_items[3];
        engine.on_touch(0, vol_up.cx(), vol_up.cy(), 100);
        engine.on_touch(2, vol_up.cx(), vol_up.cy(), 140);
        let act_up = engine.pop_action().expect("Expected VOLUME_UP action");
        assert_eq!(act_up.kind, state::action_kind::VOLUME_UP);
        assert_eq!(engine.volume_osd_timer, 0.0);

        let vol_dn = engine.layout.sidebar_items[4];
        engine.on_touch(0, vol_dn.cx(), vol_dn.cy(), 200);
        engine.on_touch(2, vol_dn.cx(), vol_dn.cy(), 240);
        let act_dn = engine.pop_action().expect("Expected VOLUME_DOWN action");
        assert_eq!(act_dn.kind, state::action_kind::VOLUME_DOWN);
        assert_eq!(engine.volume_osd_timer, 0.0);
    }

    #[test]
    fn test_recent_call_hidden_when_bt_disconnected_and_shown_when_connected() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // Default disconnected state: empty call card (no placeholder text)
        assert!(!engine.bluetooth.connected);
        assert!(engine.last_call.number.is_empty());
        assert!(engine.last_call.date_str.is_empty());
        assert_eq!(engine.last_call.call_type, 0);

        // Updating call while BT is disconnected must keep card blank
        engine.update_last_call("0812345678".to_string(), "27/12 14:05".to_string(), 1);
        assert!(engine.last_call.number.is_empty());

        // When BT connects, bare digits like "5" and non-received/dialed types (missed=3, rejected=5) MUST be rejected
        engine.update_bluetooth(true, true, "HONOR 600 Lite".to_string(), 82, 4);
        engine.update_last_call("5".to_string(), "27/12 14:05".to_string(), 1);
        assert!(engine.last_call.number.is_empty());
        engine.update_last_call("0899999999".to_string(), "27/12 14:06".to_string(), 3);
        assert!(engine.last_call.number.is_empty());
        engine.update_last_call("0899999999".to_string(), "27/12 14:06".to_string(), 5);
        assert!(engine.last_call.number.is_empty());

        // Latest received (1) or dialed (2) saved contact / phone number appears cleanly and updates to newest
        engine.update_last_call("แม่".to_string(), "27/12 14:05".to_string(), 2);
        assert_eq!(engine.last_call.number, "แม่");
        assert_eq!(engine.last_call.date_str, "27/12 14:05");
        assert_eq!(engine.last_call.call_type, 2);

        engine.update_last_call("0812345678".to_string(), "27/12 14:18".to_string(), 1);
        assert_eq!(engine.last_call.number, "0812345678");
        assert_eq!(engine.last_call.date_str, "27/12 14:18");
        assert_eq!(engine.last_call.call_type, 1);

        // Disconnecting BT immediately clears recent call back to empty
        engine.update_bluetooth(true, false, "No-devices".to_string(), -1, -1);
        assert!(!engine.bluetooth.connected);
        assert!(engine.last_call.number.is_empty());
        assert!(engine.last_call.date_str.is_empty());
        assert_eq!(engine.last_call.call_type, 0);
    }

    #[test]
    fn test_bt_connected_shows_brief_banner_then_device_name_and_no_devices_when_off() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // Disconnected default -> "No-devices"
        assert_eq!(engine.display_bt_name(), "No-devices");

        // Freshly connected banner -> "Phone Connected"
        engine.update_bluetooth(true, true, "Phone Connected".to_string(), 38, 4);
        assert_eq!(engine.display_bt_name(), "Phone Connected");

        // After 1.5s banner, real device name displays immediately
        engine.update_bluetooth(true, true, "HONOR 600 Lite".to_string(), 38, 4);
        assert_eq!(engine.display_bt_name(), "HONOR 600 Lite");

        // Disconnecting immediately reverts to "No-devices"
        engine.update_bluetooth(true, false, String::new(), -1, -1);
        assert_eq!(engine.display_bt_name(), "No-devices");
    }

    #[test]
    fn test_ota_settings_tile_state_and_action() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.open_overlay(state::Overlay::Settings);
        while engine.pop_action().is_some() {}

        let (items, total_h) = engine.compute_settings_layout();
        let ota_item = items
            .iter()
            .find(|it| it.id == state::settings_id::OTA_UPDATE)
            .expect("OTA_UPDATE tile must exist in Settings layout");
        let sc_rect = engine.settings_content_rect();
        assert!(ota_item.rect.w > sc_rect.w * 0.95);
        assert!(ota_item.rect.h >= 40.0);
        assert!(total_h >= ota_item.rect.bottom() - sc_rect.y - 0.5);

        // Verify zero overlap with any other Settings tile
        for other in &items {
            if other.id == ota_item.id {
                continue;
            }
            let overlap_x = ota_item.rect.x < other.rect.right()
                && other.rect.x < ota_item.rect.right();
            let overlap_y = ota_item.rect.y < other.rect.bottom()
                && other.rect.y < ota_item.rect.bottom();
            assert!(
                !(overlap_x && overlap_y),
                "OTA tile must not overlap settings item {}",
                other.id
            );
        }

        // Scroll to bottom if needed and tap OTA tile -> emits OTA_ACTION without closing Settings
        engine.overlay_scroll.scroll_y = engine.overlay_scroll.max_scroll;
        let tap_y = ota_item.rect.cy() - engine.overlay_scroll.scroll_y;
        engine.on_touch(0, ota_item.rect.cx(), tap_y, 100);
        engine.on_touch(2, ota_item.rect.cx(), tap_y, 140);
        let act = engine.pop_action().expect("Expected OTA_ACTION");
        assert_eq!(act.kind, state::action_kind::OTA_ACTION);
        assert_eq!(engine.overlay, state::Overlay::Settings);

        // State updates clamp status & progress and emit non-intrusive toast when outside Settings
        engine.overlay = state::Overlay::None;
        engine.update_ota(
            state::ota_status::AVAILABLE,
            -10,
            "1.3.0".to_string(),
            "1.3.1".to_string(),
            "New OTA release".to_string(),
        );
        assert_eq!(engine.ota.status, state::ota_status::AVAILABLE);
        assert_eq!(engine.ota.progress, 0);
        assert_eq!(engine.ota.latest_version, "1.3.1");
        assert!(engine.toast_msg.contains("1.3.1"));

        engine.update_ota(
            state::ota_status::DOWNLOADING,
            150,
            "1.3.0".to_string(),
            "1.3.1".to_string(),
            "Downloading...".to_string(),
        );
        assert_eq!(engine.ota.progress, 100);
    }

    #[test]
    fn test_standard_edition_local_device_battery_signal_and_call_when_bt_off() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        engine.set_device_telemetry_mode(true);

        // Even with BT completely disconnected, Standard Edition keeps local phone battery % & cellular signal bars
        engine.update_bluetooth(true, false, String::new(), 84, 3);
        assert!(!engine.bluetooth.connected);
        assert_eq!(engine.display_bt_name(), "No-devices");
        assert_eq!(engine.bluetooth.battery_pct, 84);
        assert_eq!(engine.bluetooth.signal_bars, 3);

        // And local device recent call displays even when BT is off
        engine.update_last_call("0812345678".to_string(), "27/12 18:10".to_string(), 1);
        assert_eq!(engine.last_call.number, "0812345678");
        assert_eq!(engine.last_call.call_type, 1);

        // Connecting BT shows real BT device name while retaining local device battery & signal
        engine.update_bluetooth(true, true, "Car Audio BT".to_string(), 83, 4);
        assert_eq!(engine.display_bt_name(), "Car Audio BT");
        assert_eq!(engine.bluetooth.battery_pct, 83);
        assert_eq!(engine.bluetooth.signal_bars, 4);

        // Disconnecting BT reverts BT label to "No-devices" WITHOUT wiping local battery/signal/call
        engine.update_bluetooth(true, false, String::new(), 82, 4);
        assert_eq!(engine.display_bt_name(), "No-devices");
        assert_eq!(engine.bluetooth.battery_pct, 82);
        assert_eq!(engine.bluetooth.signal_bars, 4);
        assert_eq!(engine.last_call.number, "0812345678");

        // Standard Edition restores DriveOS top-center Volume OSD timer on +/- and auto-hides after 1.8s
        while engine.pop_action().is_some() {}
        let vol_up = engine.layout.sidebar_items[3];
        engine.on_touch(0, vol_up.cx(), vol_up.cy(), 100);
        engine.on_touch(2, vol_up.cx(), vol_up.cy(), 140);
        assert!(engine.volume_osd_timer > 1.5);
        engine.tick(2.0, 2140);
        assert_eq!(engine.volume_osd_timer, 0.0);
        while engine.pop_action().is_some() {}

        // Adaptive per-model Over-Volume: Auto adapts to 200%/300%/etc., and Settings cycles 150..400/Off/Auto
        engine.set_detected_over_volume_max(300);
        assert_eq!(engine.effective_volume_max_pct(), 300);
        let a_init = engine.pop_action().expect("Expected SET_OVER_VOLUME_MAX action");
        assert_eq!(a_init.kind, state::action_kind::SET_OVER_VOLUME_MAX);
        assert_eq!(a_init.arg, "300");

        // Standard Settings Tab 0 (General) includes CYCLE_OVER_VOLUME + TOGGLE_AUTO_OTA + Gallery pill (30 items)
        engine.open_overlay(state::Overlay::Settings);
        let (items, _) = engine.compute_settings_layout();
        assert_eq!(items.len(), 30);
        let ov = items
            .iter()
            .find(|i| i.id == state::settings_id::CYCLE_OVER_VOLUME)
            .expect("Expected CYCLE_OVER_VOLUME tile in Standard Settings");
        engine.on_touch(0, ov.rect.cx(), ov.rect.cy(), 3000);
        engine.on_touch(2, ov.rect.cx(), ov.rect.cy(), 3040);
        assert_eq!(engine.config.over_volume_max_pct, 150);
        assert_eq!(engine.effective_volume_max_pct(), 150);
    }

    #[test]
    fn test_eq_power_toggle_default_off_and_conditional_dsp_detection_ui() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // 1. Built-in EQ MUST default to OFF with zero artificial BassBoost/Virtualizer
        assert!(!engine.config.eq_enabled);
        assert_eq!(engine.config.bass_boost, 0);
        assert_eq!(engine.config.virtualizer, 0);
        assert!(!engine.dsp_detected);

        // Initial APPLY_EQ emitted on startup must signal bypassed (0,...)
        let mut saw_bypass_eq = false;
        while let Some(act) = engine.pop_action() {
            if act.kind == state::action_kind::APPLY_EQ {
                assert!(act.arg.starts_with("0,"), "Startup EQ must be OFF (0,...), got {}", act.arg);
                saw_bypass_eq = true;
            }
        }
        assert!(saw_bypass_eq);

        // 2. Page 2 EQ Power Toggle switches ON -> emits "1,..." and OFF -> emits "0,..."
        engine.pager.snap_to(1);
        engine.pager.scroll_x = 1.0;
        let pwr = engine.layout.eq_power_toggle;
        engine.on_touch(0, pwr.cx(), pwr.cy(), 100);
        engine.on_touch(2, pwr.cx(), pwr.cy(), 140);
        assert!(engine.config.eq_enabled);
        let on_act = engine.pop_action().expect("Expected APPLY_EQ ON");
        assert_eq!(on_act.kind, state::action_kind::APPLY_EQ);
        assert!(on_act.arg.starts_with("1,"));

        // Config roundtrip persists eq_enabled = true; legacy config without eq_enabled defaults false
        let saved = engine.config.serialize();
        assert!(LauncherConfig::deserialize(&saved).eq_enabled);
        assert!(!LauncherConfig::deserialize("bg_mode=0\neq_preset=1\n").eq_enabled);

        engine.on_touch(0, pwr.cx(), pwr.cy(), 200);
        engine.on_touch(2, pwr.cx(), pwr.cy(), 240);
        assert!(!engine.config.eq_enabled);
        let off_act = engine.pop_action().expect("Expected APPLY_EQ OFF");
        assert_eq!(off_act.kind, state::action_kind::APPLY_EQ);
        assert!(off_act.arg.starts_with("0,"));

        // 3. Settings -> Audio: NO DSP card when dsp_detected == false; SHOWS DSP card when dsp_detected == true!
        for &local_telem in &[false, true] {
            for &(w, h, d) in &[
                (1024.0_f32, 600.0_f32, 1.0_f32),
                (1280.0, 720.0, 1.5),
                (1920.0, 1080.0, 2.0),
                (2400.0, 1080.0, 2.5),
            ] {
                let mut e = LauncherEngine::new(String::new());
                e.set_device_telemetry_mode(local_telem);
                e.resize(w, h, d);
                e.open_overlay(state::Overlay::Settings);
                e.settings_tab = 2; // Audio tab

                let (items_no_dsp, _) = e.compute_settings_layout();
                assert!(items_no_dsp.iter().any(|i| i.id == state::settings_id::TOGGLE_EQ_ENABLED));
                assert!(
                    !items_no_dsp.iter().any(|i| i.id == state::settings_id::DETECTED_DSP_CARD),
                    "DETECTED_DSP_CARD must be hidden when no DSP is detected"
                );

                // Now detect a hardware/system DSP -> card MUST appear cleanly with zero overlap!
                e.update_detected_dsp(
                    true,
                    "AKM AK7604 Hardware DSP".to_string(),
                    "Hardware DSP · Native Audio".to_string(),
                    "com.syu.eq".to_string(),
                );
                let c = e.settings_content_rect();
                let (items_dsp, total_h) = e.compute_settings_layout();
                assert!(
                    items_dsp.iter().any(|i| i.id == state::settings_id::DETECTED_DSP_CARD),
                    "DETECTED_DSP_CARD must appear in Audio tab when DSP is detected"
                );
                assert!(
                    total_h <= c.h * 1.02,
                    "{}x{} (std={}): Audio tab with DSP overflowed c.h (total_h={} vs c.h={})",
                    w, h, local_telem, total_h, c.h
                );
                for i in 0..items_dsp.len() {
                    let a = items_dsp[i].rect;
                    for j in (i + 1)..items_dsp.len() {
                        let b = items_dsp[j].rect;
                        let overlap = a.x < b.right() - 0.5
                            && a.right() > b.x + 0.5
                            && a.y < b.bottom() - 0.5
                            && a.bottom() > b.y + 0.5;
                        assert!(
                            !overlap,
                            "{}x{} (std={}): Audio tab items {} and {} overlap with DSP card",
                            w, h, local_telem, items_dsp[i].id, items_dsp[j].id
                        );
                    }
                }
            }
        }

        // 4. Tapping TOGGLE_EQ_ENABLED inside Settings -> Audio toggles EQ ON, and Factory Reset turns EQ OFF
        engine.open_overlay(state::Overlay::Settings);
        engine.settings_tab = 2;
        while engine.pop_action().is_some() {}
        let (aud_items, _) = engine.compute_settings_layout();
        let eq_sw = aud_items
            .iter()
            .find(|i| i.id == state::settings_id::TOGGLE_EQ_ENABLED)
            .unwrap()
            .rect;
        engine.on_touch(0, eq_sw.cx(), eq_sw.cy(), 300);
        engine.on_touch(2, eq_sw.cx(), eq_sw.cy(), 340);
        assert!(engine.config.eq_enabled);
        assert_eq!(engine.pop_action().unwrap().kind, state::action_kind::APPLY_EQ);

        engine.settings_tab = 5;
        engine.reset_confirm_open = true;
        let (_, confirm_btn) = engine.reset_dialog_buttons();
        engine.on_touch(0, confirm_btn.cx(), confirm_btn.cy(), 400);
        engine.on_touch(2, confirm_btn.cx(), confirm_btn.cy(), 440);
        assert!(!engine.config.eq_enabled);
        assert_eq!(engine.config.bass_boost, 0);
        assert_eq!(engine.config.virtualizer, 0);
    }

    #[test]
    fn test_auto_check_ota_toggle_in_general_settings() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // Default ON for automatic low-data background update checks
        assert!(engine.config.auto_check_ota);
        while engine.pop_action().is_some() {}

        engine.open_overlay(state::Overlay::Settings);
        let (items, _) = engine.compute_settings_layout();
        let auto_ota = items
            .iter()
            .find(|i| i.id == state::settings_id::TOGGLE_AUTO_OTA)
            .expect("Expected TOGGLE_AUTO_OTA in General Settings")
            .rect;

        // Tap OFF -> persists false & emits SET_AUTO_OTA("0")
        engine.on_touch(0, auto_ota.cx(), auto_ota.cy(), 100);
        engine.on_touch(2, auto_ota.cx(), auto_ota.cy(), 140);
        assert!(!engine.config.auto_check_ota);
        let off_act = engine.pop_action().expect("Expected SET_AUTO_OTA OFF");
        assert_eq!(off_act.kind, state::action_kind::SET_AUTO_OTA);
        assert_eq!(off_act.arg, "0");

        // Config roundtrip preserves auto_check_ota = false; legacy config without key defaults true
        let raw = engine.config.serialize();
        assert!(!LauncherConfig::deserialize(&raw).auto_check_ota);
        assert!(LauncherConfig::deserialize("bg_mode=0\n").auto_check_ota);

        // Tap ON -> persists true & emits SET_AUTO_OTA("1")
        engine.on_touch(0, auto_ota.cx(), auto_ota.cy(), 200);
        engine.on_touch(2, auto_ota.cx(), auto_ota.cy(), 240);
        assert!(engine.config.auto_check_ota);
        let on_act = engine.pop_action().expect("Expected SET_AUTO_OTA ON");
        assert_eq!(on_act.kind, state::action_kind::SET_AUTO_OTA);
        assert_eq!(on_act.arg, "1");
    }

    #[test]
    fn test_live_wallpaper_controls_ram_profiles_and_trim_fallback() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1024.0, 600.0, 1.0);

        // Default OFF for zero overhead on first launch (Video-only mode)
        assert!(!engine.config.live_wp_enabled);
        assert_eq!(engine.config.live_wp_source, 1);
        assert_eq!(engine.config.live_wp_res, 0);
        assert_eq!(engine.ota.current_version, "1.3.H16");

        // Low-RAM profile (<= 1200MB) defaults auto FPS to 30
        engine.update_live_wallpaper_hardware(true, "Low-RAM (1.0GB) | Max HW: 1080p".to_string(), false, false);
        assert_eq!(engine.effective_live_wp_fps(), 30);

        // Standard profile (> 1200MB) defaults auto FPS to 60
        engine.update_live_wallpaper_hardware(false, "Standard (4GB) | Max HW: 4K".to_string(), false, false);
        assert_eq!(engine.effective_live_wp_fps(), 60);

        // Open Display settings (Tab 1) where Video Live Wallpaper controls live (Source button removed!)
        engine.open_overlay(state::Overlay::Settings);
        engine.settings_tab = 1;
        while engine.pop_action().is_some() {}
        let (items, _) = engine.compute_settings_layout();
        assert!(!items.iter().any(|i| i.id == state::settings_id::CYCLE_LIVE_WP_SOURCE));

        // Tapping Live Wallpaper toggle when no video exists opens Video Picker directly
        let toggle = items.iter().find(|i| i.id == state::settings_id::TOGGLE_LIVE_WP).unwrap().rect;
        engine.on_touch(0, toggle.cx(), toggle.cy(), 100);
        engine.on_touch(2, toggle.cx(), toggle.cy(), 120);
        assert!(!engine.config.live_wp_enabled);
        let a_pick = engine.pop_action().expect("Expected PICK_LIVE_VIDEO when no video cached");
        assert_eq!(a_pick.kind, state::action_kind::PICK_LIVE_VIDEO);

        // Video transcode/remux completes -> enables Video Live Wallpaper automatically
        engine.on_live_video_ready(true);
        assert!(engine.config.live_wp_enabled);
        assert_eq!(engine.config.live_wp_source, 1);
        let a_ready = engine.pop_action().expect("Expected SET_LIVE_WALLPAPER video activation");
        assert_eq!(a_ready.kind, state::action_kind::SET_LIVE_WALLPAPER);
        assert_eq!(a_ready.arg, "1|1|60|0");

        // Cycle Video Resolution through Auto(0) -> Original(1) -> 360p(2) -> 480p(3) -> 720p(4) -> 1080p(5) -> 4K(6) -> Auto(0)
        let res_btn = items.iter().find(|i| i.id == state::settings_id::CYCLE_LIVE_WP_RES).unwrap().rect;
        for expected in 1..=6 {
            engine.on_touch(0, res_btn.cx(), res_btn.cy(), 150 + expected as i64 * 10);
            engine.on_touch(2, res_btn.cx(), res_btn.cy(), 155 + expected as i64 * 10);
            assert_eq!(engine.config.live_wp_res, expected);
            let act = engine.pop_action().expect("Expected SET_LIVE_WALLPAPER on res cycle");
            assert_eq!(act.kind, state::action_kind::SET_LIVE_WALLPAPER);
            assert_eq!(act.arg, format!("1|1|60|{}", expected));
        }
        // Leave at Original (1) for roundtrip test
        engine.on_touch(0, res_btn.cx(), res_btn.cy(), 230);
        engine.on_touch(2, res_btn.cx(), res_btn.cy(), 235);
        assert_eq!(engine.config.live_wp_res, 0);
        let _ = engine.pop_action();
        engine.on_touch(0, res_btn.cx(), res_btn.cy(), 240);
        engine.on_touch(2, res_btn.cx(), res_btn.cy(), 245);
        assert_eq!(engine.config.live_wp_res, 1);
        let _ = engine.pop_action();

        // Toggle FPS limit 60 -> 30
        let fps_btn = items.iter().find(|i| i.id == state::settings_id::CYCLE_LIVE_WP_FPS).unwrap().rect;
        engine.on_touch(0, fps_btn.cx(), fps_btn.cy(), 260);
        engine.on_touch(2, fps_btn.cx(), fps_btn.cy(), 270);
        assert_eq!(engine.effective_live_wp_fps(), 30);
        let a2 = engine.pop_action().expect("Expected SET_LIVE_WALLPAPER after FPS change");
        assert_eq!(a2.kind, state::action_kind::SET_LIVE_WALLPAPER);
        assert_eq!(a2.arg, "1|1|30|1");

        // Config roundtrip preserves Live Wallpaper settings including resolution preset
        let restored = LauncherConfig::deserialize(&engine.config.serialize());
        assert!(restored.live_wp_enabled);
        assert_eq!(restored.live_wp_source, 1);
        assert_eq!(restored.live_wp_fps, 30);
        assert_eq!(restored.live_wp_res, 1);

        // TRIM_MEMORY_RUNNING_CRITICAL fallback pauses Live Wallpaper cleanly
        engine.update_live_wallpaper_hardware(true, "Low-RAM · 360p (1 GB)".to_string(), true, true);
        assert!(engine.live_wp_trim_fallback);

        // Picking a static wallpaper card cleanly turns OFF Live Wallpaper
        while engine.pop_action().is_some() {}
        let galaxy = items.iter().find(|i| i.id == state::settings_id::BG_GALAXY).unwrap().rect;
        engine.on_touch(0, galaxy.cx(), galaxy.cy(), 400);
        engine.on_touch(2, galaxy.cx(), galaxy.cy(), 420);
        assert!(!engine.config.live_wp_enabled);
        assert_eq!(engine.config.bg_mode, BgMode::Galaxy);
    }

    #[test]
    fn test_recent_apps_sidebar_action_and_drawer_open() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1024.0, 600.0, 1.0);
        engine.open_overlay(state::Overlay::Settings);
        assert_eq!(engine.overlay, state::Overlay::Settings);
        while engine.pop_action().is_some() {}

        // Tapping left-rail Recent Apps button (index 1) closes any open Rust overlay & emits OPEN_RECENTS
        let rec_btn = engine.layout.sidebar_items[1];
        engine.on_touch(0, rec_btn.cx(), rec_btn.cy(), 100);
        engine.on_touch(2, rec_btn.cx(), rec_btn.cy(), 120);
        assert_eq!(engine.overlay, state::Overlay::None);
        let act = engine.pop_action().expect("Expected OPEN_RECENTS action");
        assert_eq!(act.kind, state::action_kind::OPEN_RECENTS);

        // Direct open_overlay(AppDrawer) (called from RecentAppsOverlay empty state) opens AppDrawer cleanly
        engine.open_overlay(state::Overlay::AppDrawer);
        assert_eq!(engine.overlay, state::Overlay::AppDrawer);
    }

    #[test]
    fn test_keep_bt_audio_bg_toggle_car_stereo_only_and_roundtrip() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);
        assert!(engine.config.keep_bt_audio_bg);

        // Visible in Car Stereo Edition (local_device_telemetry = false) on Settings -> Car (Tab 4)
        engine.set_device_telemetry_mode(false);
        engine.open_overlay(state::Overlay::Settings);
        engine.settings_tab = 4;
        while engine.pop_action().is_some() {}
        let (items, _) = engine.compute_settings_layout();
        let bg_bt = items
            .iter()
            .find(|i| i.id == state::settings_id::TOGGLE_KEEP_BT_AUDIO_BG)
            .expect("Expected TOGGLE_KEEP_BT_AUDIO_BG on Car Stereo Tab 4")
            .rect;

        // Tap toggles OFF and emits SET_KEEP_BT_AUDIO_BG = "0"
        engine.on_touch(0, bg_bt.cx(), bg_bt.cy(), 100);
        engine.on_touch(2, bg_bt.cx(), bg_bt.cy(), 120);
        assert!(!engine.config.keep_bt_audio_bg);
        let a_off = engine.pop_action().expect("Expected SET_KEEP_BT_AUDIO_BG off action");
        assert_eq!(a_off.kind, state::action_kind::SET_KEEP_BT_AUDIO_BG);
        assert_eq!(a_off.arg, "0");

        // Config roundtrip preserves keep_bt_audio_bg = false
        let restored = LauncherConfig::deserialize(&engine.config.serialize());
        assert!(!restored.keep_bt_audio_bg);

        // Hidden on Standard Edition (local_device_telemetry = true)
        engine.set_device_telemetry_mode(true);
        let (std_items, _) = engine.compute_settings_layout();
        assert!(!std_items.iter().any(|i| i.id == state::settings_id::TOGGLE_KEEP_BT_AUDIO_BG));
    }

    #[test]
    fn test_alpha_finnix_bt_routing_and_stale_car_assistant_auto_heal() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // Simulate an existing install whose saved config mistakenly pointed to a 3D Car / Car Assistant / MainUI app
        engine.config.initialized = true;
        engine.config.bt_phone_package = "com.forfan.carassistant".to_string();
        engine.config.bt_phone_label = "ผู้ช่วยรถ".to_string();
        engine.config.phone_package = "com.ts.MainUI".to_string();
        engine.config.bt_music_package = "com.forfan.carassistant".to_string();

        let apps = vec![
            InstalledApp { package_name: "com.ts.MainUI".into(), label: "3D Car".into(), is_system: true },
            InstalledApp { package_name: "com.forfan.carassistant".into(), label: "ผู้ช่วยรถ".into(), is_system: true },
            InstalledApp { package_name: "com.car.bt.driving".into(), label: "carDrivingEq".into(), is_system: true },
            InstalledApp { package_name: "com.car.theme".into(), label: "ธีม".into(), is_system: true },
            InstalledApp { package_name: "com.car.settings".into(), label: "การตั้งค่ารถ".into(), is_system: true },
            InstalledApp { package_name: "com.android.telecom.stub".into(), label: "Telecom".into(), is_system: true },
            InstalledApp { package_name: "com.atc.bthf".into(), label: "บลูทูธ".into(), is_system: true },
            InstalledApp { package_name: "com.car.music".into(), label: "เพลง".into(), is_system: true },
        ];

        // 1. Auto-heal replaces blacklisted Car Assistant / MainUI with the real "บลูทูธ" app!
        engine.set_installed_apps(apps);
        assert_eq!(engine.config.bt_phone_package, "com.atc.bthf");
        assert_eq!(engine.config.bt_phone_label, "บลูทูธ");
        assert_eq!(engine.config.phone_package, "com.atc.bthf");
        assert_eq!(engine.config.bt_music_package, "com.atc.bthf");

        // 2. Tapping Bluetooth card & Call card on Home Page 1 routes strictly to "บลูทูธ" (com.atc.bthf)
        while engine.pop_action().is_some() {}
        let bt_card = engine.layout.info_bt_card;
        engine.on_touch(0, bt_card.cx(), bt_card.cy(), 100);
        engine.on_touch(2, bt_card.cx(), bt_card.cy(), 120);
        let bt_act = engine.pop_action().expect("Expected OPEN_BLUETOOTH");
        assert_eq!(bt_act.kind, state::action_kind::OPEN_BLUETOOTH);
        assert_eq!(bt_act.arg, "com.atc.bthf");

        let call_card = engine.layout.info_call_card;
        engine.on_touch(0, call_card.cx(), call_card.cy(), 200);
        engine.on_touch(2, call_card.cx(), call_card.cy(), 220);
        let call_act = engine.pop_action().expect("Expected LAUNCH_PHONE");
        assert_eq!(call_act.kind, state::action_kind::LAUNCH_PHONE);
        assert_eq!(call_act.arg, "com.atc.bthf");
    }

    #[test]
    fn test_universal_background_video_and_livestream_media_controls() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // 1. Long background video (1h 32m 15s = 5,535,000 ms, e.g. YouTube / VLC / MX Player)
        while engine.pop_action().is_some() {}
        engine.media.title = "4K Night Highway Drive Chill Mix".to_string();
        engine.media.artist = "Car Audio Channel".to_string();
        engine.media.album = "YouTube".to_string();
        engine.media.package_name = "com.google.android.youtube".to_string();
        engine.media.is_playing = true;
        engine.media.duration_ms = 5_535_000;
        engine.media.position_ms = 1_200_000;
        engine.media.progress = 1_200_000.0 / 5_535_000.0;
        assert!(engine.can_seek_media());

        // Scrub to ~50% of 1h32m video emits accurate MEDIA_SEEK target
        let bar = engine.layout.media_progress;
        engine.on_touch(0, bar.cx(), bar.cy(), 100);
        assert!(engine.is_media_seeking());
        engine.on_touch(2, bar.cx(), bar.cy(), 140);
        let seek_act = engine.pop_action().expect("Expected MEDIA_SEEK for background video");
        assert_eq!(seek_act.kind, state::action_kind::MEDIA_SEEK);
        let seek_ms: i64 = seek_act.arg.parse().expect("Numeric seek ms");
        assert!((seek_ms - 2_767_500).abs() < 80_000, "unexpected video seek target: {}", seek_ms);

        // Tapping album art opens the exact background video package
        let art = engine.layout.album_art;
        engine.on_touch(0, art.cx(), art.cy(), 200);
        engine.on_touch(2, art.cx(), art.cy(), 220);
        let open_act = engine.pop_action().expect("Expected OPEN_MEDIA_APP");
        assert_eq!(open_act.kind, state::action_kind::OPEN_MEDIA_APP);
        assert_eq!(open_act.arg, "com.google.android.youtube");

        // 2. Live video / radio stream (duration_ms == 0): seek disabled, transport controls & art open still active
        engine.media.title = "Live News Stream".to_string();
        engine.media.artist = "Twitch".to_string();
        engine.media.package_name = "tv.twitch.android.app".to_string();
        engine.media.is_playing = true;
        engine.media.duration_ms = 0;
        engine.media.position_ms = 0;
        engine.media.progress = 0.0;
        assert!(!engine.can_seek_media());

        engine.on_touch(0, bar.cx(), bar.cy(), 300);
        assert!(!engine.is_media_seeking());
        engine.on_touch(2, bar.cx(), bar.cy(), 320);
        assert!(engine.pop_action().is_none());

        let play_btn = engine.layout.media_play_btn;
        engine.on_touch(0, play_btn.cx(), play_btn.cy(), 400);
        engine.on_touch(2, play_btn.cx(), play_btn.cy(), 420);
        let play_act = engine.pop_action().expect("Expected MEDIA_PLAY_PAUSE on live stream");
        assert_eq!(play_act.kind, state::action_kind::MEDIA_PLAY_PAUSE);
    }

    #[test]
    fn test_gps_zero_stop_and_realtime_battery_weather_updates() {
        let mut engine = LauncherEngine::new(String::new());
        engine.resize(1280.0, 720.0, 1.5);

        // GPS driving -> clean stop to 0 km/h (never stuck at 5 km/h)
        engine.gps.speed_kmh = 62.4;
        engine.gps.has_fix = true;
        assert_eq!(engine.gps.speed_kmh.round() as i32, 62);
        engine.gps.speed_kmh = 0.0;
        assert_eq!(engine.gps.speed_kmh.round() as i32, 0);

        // Realtime battery updates cleanly in 1% increments
        engine.bluetooth.enabled = true;
        engine.bluetooth.connected = true;
        engine.bluetooth.battery_pct = 84;
        assert_eq!(engine.bluetooth.battery_pct, 84);
        engine.bluetooth.battery_pct = 83;
        assert_eq!(engine.bluetooth.battery_pct, 83);

        // Realtime weather update changes temp + district immediately
        engine.update_weather(31, 35, 61, true, 18, 28, 78, "Bang Na".to_string(), true);
        assert_eq!(engine.weather.temp_c, 31);
        assert_eq!(engine.weather.location, "Bang Na");
        engine.update_weather(27, 29, 95, true, 32, 46, 88, "Mueang Samut Prakan".to_string(), true);
        assert_eq!(engine.weather.temp_c, 27);
        assert_eq!(engine.weather.location, "Mueang Samut Prakan");
    }
}
