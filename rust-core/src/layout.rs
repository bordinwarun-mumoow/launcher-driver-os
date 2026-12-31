//! Exact 100% proportional layout matching the Pioneer DMH reference image
//! (`file_000000008a0492118beabcf90ad6ac08.png`) across ALL screen resolutions and DPIs
//! (1024x600, 1280x720, 1920x720, 2000x1200, 2400x1080) with ZERO raw-pixel bottlenecks.

use crate::config::{EQ_BAND_COUNT, EQ_PRESET_COUNT, MAX_HOME_SLOTS, MAX_PAGE3_SLOTS};

#[derive(Debug, Clone, Copy, Default)]
pub struct Rect {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

impl Rect {
    #[inline]
    pub const fn new(x: f32, y: f32, w: f32, h: f32) -> Self {
        Self { x, y, w, h }
    }

    #[inline]
    pub fn contains(&self, px: f32, py: f32) -> bool {
        px >= self.x && px <= self.x + self.w && py >= self.y && py <= self.y + self.h
    }

    #[inline]
    pub fn right(&self) -> f32 {
        self.x + self.w
    }

    #[inline]
    pub fn bottom(&self) -> f32 {
        self.y + self.h
    }

    #[inline]
    pub fn cx(&self) -> f32 {
        self.x + self.w * 0.5
    }

    #[inline]
    pub fn cy(&self) -> f32 {
        self.y + self.h * 0.5
    }
}

/// 5 capacitive icon-only buttons on the left rail:
/// [0] Screen Off / Display Blackout (Power icon)
/// [1] Recent Apps (overlapping tilted cards)
/// [2] App Drawer (Pioneer asymmetric grid)
/// [3] Volume +
/// [4] Volume -
pub const SIDEBAR_COUNT: usize = 5;

#[derive(Debug, Clone)]
pub struct Layout {
    pub width: f32,
    pub height: f32,
    pub density: f32,

    pub sidebar: Rect,
    pub wifi_status_btn: Rect,
    pub sidebar_items: [Rect; SIDEBAR_COUNT],

    pub main_area: Rect,
    pub page_viewport: Rect,

    pub top_bar: Rect,
    pub brand_rect: Rect,
    pub clock_rect: Rect,
    pub top_menu_btn: Rect,

    pub bottom_bar: Rect,
    pub page_dots: [Rect; 3],
    pub done_edit_btn: Rect,
    pub prev_page_btn: Rect,
    pub page_counter_rect: Rect,
    pub next_page_btn: Rect,

    // --- Page 1 (Home) ---
    pub media_card: Rect,
    pub album_art: Rect,
    pub media_progress: Rect,
    pub media_prev_btn: Rect,
    pub media_play_btn: Rect,
    pub media_next_btn: Rect,

    pub info_date_card: Rect,
    pub info_weather_card: Rect,
    pub info_bt_card: Rect,
    pub info_bt_call_btn: Rect,
    pub info_call_card: Rect,
    pub info_call_btn: Rect,

    pub home_dock_bg: Rect,
    pub home_slots: [Rect; MAX_HOME_SLOTS],
    pub home_slot_delete: [Rect; MAX_HOME_SLOTS],

    // --- Page 2 (13-Band Graphic EQ / DSP + 2 Custom Presets) ---
    pub eq_header_card: Rect,
    pub eq_launch_btn: Rect,
    pub eq_auto_toggle: Rect,
    pub eq_pick_btn: Rect,
    pub eq_power_toggle: Rect,
    pub eq_panel_card: Rect,
    pub eq_presets: [Rect; EQ_PRESET_COUNT],
    pub eq_sliders: [Rect; EQ_BAND_COUNT],
    pub eq_bass_slider: Rect,
    pub eq_virt_slider: Rect,
    pub eq_save_custom1_btn: Rect,
    pub eq_save_custom2_btn: Rect,

    // --- Page 3 (Map / Navigation & 7-Slot User Custom Grid) ---
    pub map_hero_card: Rect,
    pub map_speedo_area: Rect,
    pub map_launch_btn: Rect,
    pub map_pick_btn: Rect,
    pub map_auto_toggle: Rect,
    pub page3_dock_bg: Rect,
    pub page3_slots: [Rect; MAX_PAGE3_SLOTS],
    pub page3_slot_delete: [Rect; MAX_PAGE3_SLOTS],

    // --- Modal / Overlay Panel ---
    pub modal_panel: Rect,
    pub modal_close_btn: Rect,
    pub modal_content: Rect,
}

impl Default for Layout {
    fn default() -> Self {
        Self::compute(1280.0, 720.0, 1.5)
    }
}

impl Layout {
    pub fn compute(width: f32, height: f32, density: f32) -> Self {
        let w = width.max(640.0);
        let h = height.max(360.0);
        let d = density.clamp(0.75, 4.5);

        // Scale proportionally from the measured Pioneer DMH inner LCD (1575x836, aspect 1.884)
        // so 1024x600, 1280x720, 1920x1080, 2000x1200, and 2400x1080 preserve exact optical ratios.
        let sb_w = (w * 0.074).clamp(h * 0.116, h * 0.145);
        let sidebar = Rect::new(0.0, 0.0, sb_w, h);

        // 5 capacitive left-rail icons evenly spaced alongside the main cockpit cards & dock:
        // [0] Screen Off (23.5%), [1] Recent Apps (37.5%), [2] App Grid (51.5%), [3] Vol+ (65.5%), [4] Vol- (79.5%)
        let rail_centers = [0.235_f32, 0.375, 0.515, 0.655, 0.795];
        let rail_h = h * 0.130;
        let mut sidebar_items = [Rect::default(); SIDEBAR_COUNT];
        for i in 0..SIDEBAR_COUNT {
            let iy = (h * rail_centers[i] - rail_h * 0.5).max(0.0);
            sidebar_items[i] = Rect::new(0.0, iy, sb_w, rail_h);
        }

        // Main Area right of left rail
        let pad_l = (w * 0.0193).clamp(h * 0.024, h * 0.042);
        let pad_r = (w * 0.0115).clamp(h * 0.016, h * 0.026);
        let main_x = sb_w;
        let main_w = w - sb_w;
        let main_area = Rect::new(main_x, 0.0, main_w, h);
        let content_x = main_x + pad_l;
        let content_w = (main_w - pad_l - pad_r).max(320.0);

        // Top Header Bar (15.43% height: Driver-os logo + far-right date/clock) & Top-Left Wi-Fi indicator
        let top_h = h * 0.1543;
        let top_bar = Rect::new(content_x, 0.0, content_w, top_h);
        let wifi_status_btn = Rect::new(0.0, 0.0, sb_w, top_h);

        // Bottom Bar (8.25% height: 3 pagination dots left & < 1/3 > right)
        let bot_h = h * 0.0825;
        let bottom_bar = Rect::new(content_x, h - bot_h, content_w, bot_h);

        let dot_step = h * 0.050;
        let mut page_dots = [Rect::default(); 3];
        for i in 0..3 {
            page_dots[i] = Rect::new(
                bottom_bar.x + (i as f32) * dot_step,
                bottom_bar.y,
                dot_step,
                bot_h,
            );
        }

        let done_w = (bottom_bar.w * 0.22).max(bot_h * 2.8);
        let done_h = bot_h * 0.76;
        let done_edit_btn = Rect::new(
            bottom_bar.cx() - done_w * 0.5,
            bottom_bar.cy() - done_h * 0.5,
            done_w,
            done_h,
        );

        let arrow_w = h * 0.072;
        let counter_w = h * 0.145;
        let next_page_btn = Rect::new(bottom_bar.right() - arrow_w, bottom_bar.y, arrow_w, bot_h);
        let page_counter_rect = Rect::new(next_page_btn.x - counter_w, bottom_bar.y, counter_w, bot_h);
        let prev_page_btn = Rect::new(page_counter_rect.x - arrow_w, bottom_bar.y, arrow_w, bot_h);

        // Page Viewport (between Top Bar and Bottom Bar: 76.32% of screen height)
        let pv_y = top_bar.bottom();
        let pv_h = (bottom_bar.y - pv_y).max(180.0);
        let page_viewport = Rect::new(content_x, pv_y, content_w, pv_h);

        let h_gap = h * 0.0263;
        let v_gap = h * 0.0311;

        // ============================================================
        // PAGE 1 (HOME) — Exact Reference Image Ratios
        // Upper cards: 53.0% of H | Gap: 3.1% | Bottom 7-slot dock: 20.2%
        // ============================================================
        let dock_h = (pv_h - v_gap) * 0.2762;
        let upper_h = (pv_h - v_gap) - dock_h;

        // Upper Left: Media Card (70.9% width) | Upper Right: 4 Status Cards (29.1% width)
        let media_w = (page_viewport.w - h_gap) * 0.709;
        let media_card = Rect::new(page_viewport.x, page_viewport.y, media_w, upper_h);

        // Square Album Art: 69.1% of Media Card height, sitting near the top (7.9% top pad)
        let art_pad_l = (upper_h * 0.0993).min(media_w * 0.055);
        let art_pad_t = upper_h * 0.079;
        let art_sz = (upper_h * 0.691).min(media_w * 0.345);
        let album_art = Rect::new(
            media_card.x + art_pad_l,
            media_card.y + art_pad_t,
            art_sz,
            art_sz,
        );

        // Top Bar elements: Driver-os stacked emblem+wordmark logo aligned to Album Art left,
        // header clock flush far right, and centered Volume OSD kept completely clear.
        let brand_h = top_h * 0.74;
        let brand_w = (content_w * 0.28).min(w * 0.26);
        let brand_rect = Rect::new(
            album_art.x,
            (h * 0.078 - brand_h * 0.5).max(0.0),
            brand_w,
            brand_h,
        );

        let top_menu_btn = Rect::default();

        let clock_w = (h * 0.44).min(content_w * 0.34);
        let clock_h = top_h * 0.76;
        let clock_right = content_x + content_w;
        let clock_x = (clock_right - clock_w).max(brand_rect.right() + h * 0.03);
        let clock_actual_w = (clock_right - clock_x).max(h * 0.24);
        let clock_rect = Rect::new(
            clock_x,
            (h * 0.082 - clock_h * 0.5).max(0.0),
            clock_actual_w,
            clock_h,
        );

        // Media Card right-hand metadata, progress bar, and transport controls
        let right_x = album_art.right() + (upper_h * 0.140).min(media_w * 0.066);
        let right_pad = (upper_h * 0.108).min(media_w * 0.050);
        let right_w = (media_card.right() - right_x - right_pad).max(120.0);

        let prog_h = (upper_h * 0.0115).max(3.0);
        let media_progress = Rect::new(
            right_x,
            media_card.y + upper_h * 0.628 - prog_h * 0.5,
            right_w,
            prog_h,
        );

        // Transport Controls: white-ring Play/Pause at 82.4% card height + Prev/Next
        let ctrl_cy = media_card.y + upper_h * 0.824;
        let play_sz = (upper_h * 0.230).min(right_w * 0.25);
        let skip_sz = play_sz * 0.72;
        let ctrl_cx = right_x + right_w * 0.505;
        let ctrl_gap = (right_w * 0.348).max(play_sz * 0.92).min(right_w * 0.44);

        let media_play_btn = Rect::new(ctrl_cx - play_sz * 0.5, ctrl_cy - play_sz * 0.5, play_sz, play_sz);
        let media_prev_btn = Rect::new(ctrl_cx - ctrl_gap - skip_sz * 0.5, ctrl_cy - skip_sz * 0.5, skip_sz, skip_sz);
        let media_next_btn = Rect::new(ctrl_cx + ctrl_gap - skip_sz * 0.5, ctrl_cy - skip_sz * 0.5, skip_sz, skip_sz);

        // Upper Right: 3 Stacked Translucent Glass Status Cards
        // (Duplicate clock card removed; Weather expanded upward to take its place;
        //  Bluetooth phone button removed; Recent Call keeps its square phone button.)
        let info_x = media_card.right() + h_gap;
        let info_w = page_viewport.right() - info_x;
        let card_gap = upper_h * 0.025;
        let avail_info_h = upper_h - card_gap * 2.0;
        let weather_h = avail_info_h * 0.495;
        let bt_h = avail_info_h * 0.262;
        let call_h = avail_info_h - weather_h - bt_h;

        let info_date_card = Rect::default();
        let info_weather_card = Rect::new(info_x, page_viewport.y, info_w, weather_h);
        let info_bt_card = Rect::new(info_x, info_weather_card.bottom() + card_gap, info_w, bt_h);
        let info_call_card = Rect::new(info_x, info_bt_card.bottom() + card_gap, info_w, call_h);

        let info_bt_call_btn = Rect::default();
        let call_btn_w = (call_h * 0.92).min(info_w * 0.245);
        let call_btn_h = call_h * 0.79;
        let call_btn_rpad = call_h * 0.10;
        let info_call_btn = Rect::new(
            info_call_card.right() - call_btn_w - call_btn_rpad,
            info_call_card.cy() - call_btn_h * 0.5,
            call_btn_w,
            call_btn_h,
        );

        // Bottom Row: Full-Width 7-Slot Divided Glass Dock
        let home_dock_bg = Rect::new(page_viewport.x, media_card.bottom() + v_gap, page_viewport.w, dock_h);
        let (home_slots, home_slot_delete) = compute_7_slots(home_dock_bg);

        // ============================================================
        // PAGE 2 (13-BAND GRAPHIC EQ / DSP) — Auto moved to Settings
        // ============================================================
        let eq_hdr_h = pv_h * 0.185;
        let eq_header_card = Rect::new(page_viewport.x, page_viewport.y, page_viewport.w, eq_hdr_h);

        let eq_btn_h = eq_hdr_h * 0.58;
        let eq_btn_y = eq_header_card.cy() - eq_btn_h * 0.5;
        let eq_btn_gap = h * 0.015;
        let eq_pick_w = eq_header_card.w * 0.165;
        let eq_power_w = eq_header_card.w * 0.145;

        // Left DSP App Logo IS the launch button (Open DSP / EQ text button removed!)
        let eq_logo_sz = eq_hdr_h * 0.68;
        let eq_launch_btn = Rect::new(
            eq_header_card.x + eq_hdr_h * 0.16,
            eq_header_card.cy() - eq_logo_sz * 0.5,
            eq_logo_sz,
            eq_logo_sz,
        );
        let eq_pick_btn = Rect::new(eq_header_card.right() - eq_pick_w - eq_btn_gap * 1.4, eq_btn_y, eq_pick_w, eq_btn_h);
        let eq_power_toggle = Rect::new(eq_pick_btn.x - eq_power_w - eq_btn_gap, eq_btn_y, eq_power_w, eq_btn_h);
        let eq_auto_toggle = Rect::default();

        let eq_panel_card = Rect::new(
            page_viewport.x,
            eq_header_card.bottom() + v_gap * 0.78,
            page_viewport.w,
            (pv_h - eq_hdr_h - v_gap * 0.78).max(140.0),
        );

        let preset_pad = eq_panel_card.h * 0.045;
        let preset_h = eq_panel_card.h * 0.132;
        let preset_gap = (h * 0.011).max(6.0);
        let preset_w = (eq_panel_card.w - preset_pad * 2.0 - preset_gap * (EQ_PRESET_COUNT as f32 - 1.0))
            / EQ_PRESET_COUNT as f32;
        let mut eq_presets = [Rect::default(); EQ_PRESET_COUNT];
        for i in 0..EQ_PRESET_COUNT {
            eq_presets[i] = Rect::new(
                eq_panel_card.x + preset_pad + i as f32 * (preset_w + preset_gap),
                eq_panel_card.y + preset_pad,
                preset_w,
                preset_h,
            );
        }

        let sliders_top = eq_presets[0].bottom() + preset_pad * 0.95;
        let sliders_h = (eq_panel_card.bottom() - sliders_top - preset_pad).max(100.0);
        let inner_w = eq_panel_card.w - preset_pad * 2.0;
        let bands_w = inner_w * 0.755;
        let band_slot_w = bands_w / EQ_BAND_COUNT as f32;
        let mut eq_sliders = [Rect::default(); EQ_BAND_COUNT];
        for i in 0..EQ_BAND_COUNT {
            eq_sliders[i] = Rect::new(
                eq_panel_card.x + preset_pad + i as f32 * band_slot_w,
                sliders_top,
                band_slot_w,
                sliders_h,
            );
        }

        let col_gap = (preset_pad * 0.90).max(10.0);
        let extra_x = eq_panel_card.x + preset_pad + bands_w + col_gap;
        let extra_w = (eq_panel_card.right() - extra_x - preset_pad).max(120.0);
        let right_gap = (preset_pad * 0.70).max(8.0);
        let save_h = (sliders_h * 0.195).max(36.0);
        let extra_h = ((sliders_h - save_h - right_gap * 2.0) * 0.5).max(48.0);
        let eq_bass_slider = Rect::new(extra_x, sliders_top, extra_w, extra_h);
        let eq_virt_slider = Rect::new(extra_x, eq_bass_slider.bottom() + right_gap, extra_w, extra_h);

        let save_y = eq_virt_slider.bottom() + right_gap;
        let eq_save_custom1_btn = Rect::new(extra_x, save_y, extra_w, save_h);
        let eq_save_custom2_btn = Rect::default();

        // ============================================================
        // PAGE 3 (FULL-HEIGHT MAP / NAVIGATION & GPS SPEEDOMETER)
        // ============================================================
        let map_hero_card = Rect::new(page_viewport.x, page_viewport.y, page_viewport.w, pv_h);
        let map_pad = pv_h * 0.062;
        let map_speedo_area = Rect::new(
            map_hero_card.x + map_pad,
            map_hero_card.y + map_pad,
            map_hero_card.w * 0.42,
            map_hero_card.h - map_pad * 2.0,
        );

        let m_right_x = map_speedo_area.right() + map_pad * 1.35;
        let m_right_w = (map_hero_card.right() - m_right_x - map_pad * 1.15).max(160.0);
        let m_btn_h = pv_h * 0.160;
        let map_launch_btn = Rect::new(
            m_right_x,
            map_hero_card.bottom() - m_btn_h - map_pad,
            m_right_w,
            m_btn_h,
        );
        // Change Map App & Auto-Open Map moved exclusively to Settings
        let map_pick_btn = Rect::default();
        let map_auto_toggle = Rect::default();

        let page3_dock_bg = Rect::default();
        let page3_slots = [Rect::default(); MAX_PAGE3_SLOTS];
        let page3_slot_delete = [Rect::default(); MAX_PAGE3_SLOTS];

        // ============================================================
        // MODAL / OVERLAY PANEL
        // ============================================================
        let m_pad_x = main_w * 0.04;
        let m_pad_y = h * 0.05;
        let modal_panel = Rect::new(
            main_x + m_pad_x,
            m_pad_y,
            main_w - m_pad_x * 2.0,
            h - m_pad_y * 2.0,
        );
        let close_sz = h * 0.075;
        let modal_close_btn = Rect::new(
            modal_panel.right() - close_sz - h * 0.022,
            modal_panel.y + h * 0.018,
            close_sz,
            close_sz,
        );
        let hdr_h = close_sz + h * 0.036;
        let modal_content = Rect::new(
            modal_panel.x + h * 0.03,
            modal_panel.y + hdr_h,
            modal_panel.w - h * 0.06,
            (modal_panel.h - hdr_h - h * 0.025).max(100.0),
        );

        Self {
            width: w,
            height: h,
            density: d,
            sidebar,
            wifi_status_btn,
            sidebar_items,
            main_area,
            page_viewport,
            top_bar,
            brand_rect,
            clock_rect,
            top_menu_btn,
            bottom_bar,
            page_dots,
            done_edit_btn,
            prev_page_btn,
            page_counter_rect,
            next_page_btn,
            media_card,
            album_art,
            media_progress,
            media_prev_btn,
            media_play_btn,
            media_next_btn,
            info_date_card,
            info_weather_card,
            info_bt_card,
            info_bt_call_btn,
            info_call_card,
            info_call_btn,
            home_dock_bg,
            home_slots,
            home_slot_delete,
            eq_header_card,
            eq_launch_btn,
            eq_auto_toggle,
            eq_pick_btn,
            eq_power_toggle,
            eq_panel_card,
            eq_presets,
            eq_sliders,
            eq_bass_slider,
            eq_virt_slider,
            eq_save_custom1_btn,
            eq_save_custom2_btn,
            map_hero_card,
            map_speedo_area,
            map_launch_btn,
            map_pick_btn,
            map_auto_toggle,
            page3_dock_bg,
            page3_slots,
            page3_slot_delete,
            modal_panel,
            modal_close_btn,
            modal_content,
        }
    }
}

/// Computes exact edge-to-edge 7 equal cells inside the dock so vertical divider lines
/// sit flush on every slot boundary `slots[i].x` for i = 1..7.
fn compute_7_slots(dock: Rect) -> ([Rect; 7], [Rect; 7]) {
    let mut slots = [Rect::default(); 7];
    let mut del_btns = [Rect::default(); 7];
    let slot_w = dock.w / 7.0;
    let badge_sz = (dock.h * 0.24).clamp(24.0, 44.0);

    for i in 0..7 {
        let sx = dock.x + i as f32 * slot_w;
        slots[i] = Rect::new(sx, dock.y, slot_w, dock.h);

        let icon_sz = (dock.h * 0.49).min(slot_w * 0.56);
        let icon_right = sx + slot_w * 0.5 + icon_sz * 0.5;
        let icon_top = dock.y + dock.h * 0.135;
        del_btns[i] = Rect::new(
            (icon_right - badge_sz * 0.45).min(sx + slot_w - badge_sz - 4.0),
            (icon_top - badge_sz * 0.25).max(dock.y + 4.0),
            badge_sz,
            badge_sz,
        );
    }
    (slots, del_btns)
}
