package com.rustcar.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Zero-dependency Pioneer / Kenwood smoked-glass Recent Apps Switcher Overlay.
 *
 * Activated automatically whenever Android's native SystemUI/Quickstep Recents is missing,
 * stripped, or ignores GLOBAL_ACTION_RECENTS (e.g. Jancar JCRK01 / RK3326 Android 11 head units).
 *
 * Zero per-frame heap allocations in onDraw(); remains View.GONE (0% CPU/GPU) when closed.
 */
public final class RecentAppsOverlay extends View {

    public interface HostCallback {
        void onSwitchToApp(String packageName);
        void onCloseApp(String packageName);
        void onClearAllApps(List<String> packageNames);
        void onOpenAppDrawer();
        void onOpenAccessibilitySettings();
        void onDismissed();
    }

    private static final int MAX_VISIBLE_CARDS = 16;

    private final SystemBridge bridge;
    private final HostCallback host;
    private final List<SystemBridge.RecentAppItem> items = new ArrayList<>();

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface tfRegular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);

    private final RectF panelRect = new RectF();
    private final RectF headerRect = new RectF();
    private final RectF gridRect = new RectF();
    private final RectF closeBtnRect = new RectF();
    private final RectF clearBtnRect = new RectF();
    private final RectF a11yBtnRect = new RectF();
    private final RectF emptyDrawerBtnRect = new RectF();
    private final RectF emptyA11yBtnRect = new RectF();
    private final RectF tmpRect = new RectF();
    private final RectF tmpIconRect = new RectF();
    private final RectF tmpDismissRect = new RectF();
    private final Path clipPath = new Path();

    private final RectF[] cardRects = new RectF[MAX_VISIBLE_CARDS];
    private final RectF[] dismissRects = new RectF[MAX_VISIBLE_CARDS];

    private LinearGradient panelBgGrad;
    private LinearGradient cardBgGrad;
    private LinearGradient playingCardBgGrad;

    private float sidebarWidth = 96f;
    private float scrollY = 0f;
    private float maxScrollY = 0f;
    private float downX = 0f;
    private float downY = 0f;
    private float lastY = 0f;
    private boolean dragging = false;
    private int pressedCard = -1;
    private int pressedDismiss = -1;
    private int pressedHeaderBtn = 0; // 1=close, 2=clear, 3=a11y, 4=emptyDrawer, 5=emptyA11y

    public RecentAppsOverlay(Context context, SystemBridge bridge, HostCallback host) {
        super(context);
        this.bridge = bridge;
        this.host = host;
        for (int i = 0; i < MAX_VISIBLE_CARDS; i++) {
            cardRects[i] = new RectF();
            dismissRects[i] = new RectF();
        }
        strokePaint.setStyle(Paint.Style.STROKE);
        setVisibility(GONE);
        setClickable(false);
    }

    public boolean isOpen() {
        return getVisibility() == VISIBLE;
    }

    public void show() {
        refreshItems();
        scrollY = 0f;
        pressedCard = -1;
        pressedDismiss = -1;
        pressedHeaderBtn = 0;
        setVisibility(VISIBLE);
        setClickable(true);
        bringToFront();
        invalidate();
    }

    public void hide(boolean notifyHost) {
        if (getVisibility() != VISIBLE) return;
        setVisibility(GONE);
        setClickable(false);
        pressedCard = -1;
        pressedDismiss = -1;
        pressedHeaderBtn = 0;
        if (notifyHost && host != null) {
            host.onDismissed();
        }
    }

    public void refreshItems() {
        items.clear();
        List<SystemBridge.RecentAppItem> fresh = bridge.queryRecentApps();
        int lim = Math.min(fresh.size(), MAX_VISIBLE_CARDS);
        String[] pkgs = new String[lim];
        for (int i = 0; i < lim; i++) {
            SystemBridge.RecentAppItem it = fresh.get(i);
            items.add(it);
            pkgs[i] = it.packageName;
        }
        bridge.prewarmIcons(pkgs);
        recomputeLayout(getWidth(), getHeight());
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        recomputeLayout(w, h);
    }

    private void recomputeLayout(int w, int h) {
        if (w <= 0 || h <= 0) return;
        float wf = w;
        float hf = h;

        // Exact proportional bounds matching rust-core/src/layout.rs
        sidebarWidth = clamp(wf * 0.074f, hf * 0.116f, hf * 0.145f);
        float padL = clamp(wf * 0.0193f, hf * 0.024f, hf * 0.042f);
        float padR = clamp(wf * 0.0115f, hf * 0.016f, hf * 0.026f);
        float topH = hf * 0.1543f;
        float botH = hf * 0.0825f;

        panelRect.set(sidebarWidth + padL, topH, wf - padR, hf - botH);

        float headerH = clamp(panelRect.height() * 0.155f, 52f, 78f);
        headerRect.set(panelRect.left, panelRect.top, panelRect.right, panelRect.top + headerH);

        float padX = Math.max(18f, panelRect.width() * 0.024f);
        float padB = Math.max(14f, panelRect.height() * 0.032f);
        gridRect.set(panelRect.left + padX, headerRect.bottom + 8f, panelRect.right - padX, panelRect.bottom - padB);

        // Header right-side pill buttons
        float btnH = clamp(headerH * 0.58f, 34f, 46f);
        float btnY = headerRect.centerY() - btnH * 0.5f;
        float btnGap = Math.max(10f, panelRect.width() * 0.011f);

        float closeW = clamp(panelRect.width() * 0.105f, 82f, 122f);
        closeBtnRect.set(panelRect.right - padX - closeW, btnY, panelRect.right - padX, btnY + btnH);

        float rightEdge = closeBtnRect.left - btnGap;
        if (!items.isEmpty()) {
            float clearW = clamp(panelRect.width() * 0.125f, 96f, 144f);
            clearBtnRect.set(rightEdge - clearW, btnY, rightEdge, btnY + btnH);
            rightEdge = clearBtnRect.left - btnGap;
        } else {
            clearBtnRect.setEmpty();
        }

        if (!CarAccessibilityService.isConnected()) {
            float a11yW = clamp(panelRect.width() * 0.155f, 118f, 178f);
            a11yBtnRect.set(rightEdge - a11yW, btnY, rightEdge, btnY + btnH);
        } else {
            a11yBtnRect.setEmpty();
        }

        // Empty-state action buttons
        float eBtnH = clamp(panelRect.height() * 0.115f, 44f, 58f);
        float eBtnW = clamp(panelRect.width() * 0.24f, 168f, 240f);
        float eBtnY = gridRect.centerY() + Math.max(32f, gridRect.height() * 0.12f);
        boolean showA11y = !CarAccessibilityService.isConnected();
        if (showA11y) {
            float totalW = eBtnW * 2f + 18f;
            float sx = gridRect.centerX() - totalW * 0.5f;
            emptyDrawerBtnRect.set(sx, eBtnY, sx + eBtnW, eBtnY + eBtnH);
            emptyA11yBtnRect.set(sx + eBtnW + 18f, eBtnY, sx + totalW, eBtnY + eBtnH);
        } else {
            emptyDrawerBtnRect.set(gridRect.centerX() - eBtnW * 0.5f, eBtnY, gridRect.centerX() + eBtnW * 0.5f, eBtnY + eBtnH);
            emptyA11yBtnRect.setEmpty();
        }

        // Card grid (4 columns on standard/wide car screens, 3 columns on compact screens)
        int cols = (gridRect.width() >= 680f) ? 4 : 3;
        float gapX = Math.max(12f, gridRect.width() * 0.018f);
        float gapY = Math.max(12f, gridRect.height() * 0.036f);
        float cardW = (gridRect.width() - gapX * (cols - 1)) / cols;
        float cardH = (gridRect.height() - gapY) * 0.5f;
        cardH = clamp(cardH, 118f, 210f);

        int count = items.size();
        int rows = (count + cols - 1) / cols;
        float totalContentH = rows > 0 ? (rows * cardH + Math.max(0, rows - 1) * gapY) : 0f;
        maxScrollY = Math.max(0f, totalContentH - gridRect.height());
        if (scrollY > maxScrollY) scrollY = maxScrollY;

        float dismissSz = clamp(cardH * 0.24f, 30f, 40f);
        float dismissPad = Math.max(8f, cardW * 0.042f);

        for (int i = 0; i < MAX_VISIBLE_CARDS; i++) {
            if (i < count) {
                int r = i / cols;
                int c = i % cols;
                float cx = gridRect.left + c * (cardW + gapX);
                float cy = gridRect.top + r * (cardH + gapY);
                cardRects[i].set(cx, cy, cx + cardW, cy + cardH);
                dismissRects[i].set(
                        cx + cardW - dismissPad - dismissSz,
                        cy + dismissPad,
                        cx + cardW - dismissPad,
                        cy + dismissPad + dismissSz);
            } else {
                cardRects[i].setEmpty();
                dismissRects[i].setEmpty();
            }
        }

        panelBgGrad = new LinearGradient(
                panelRect.left, panelRect.top, panelRect.left, panelRect.bottom,
                new int[]{0xF00E1624, 0xF0090F19, 0xF4060A12},
                new float[]{0f, 0.52f, 1f},
                Shader.TileMode.CLAMP);

        cardBgGrad = new LinearGradient(
                0f, 0f, 0f, cardH,
                new int[]{0xDD162032, 0xDD0F1724},
                null,
                Shader.TileMode.CLAMP);

        playingCardBgGrad = new LinearGradient(
                0f, 0f, 0f, cardH,
                new int[]{0xE0132A45, 0xE00C1A2E},
                null,
                Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (getVisibility() != VISIBLE || panelRect.isEmpty()) return;
        int w = getWidth();
        int h = getHeight();

        // Dark cockpit scrim to the right of left sidebar (leaves left rail bright & live!)
        fillPaint.setShader(null);
        fillPaint.setColor(0xB403060C);
        c.drawRect(sidebarWidth, 0f, w, h, fillPaint);

        // Smoked-glass Pioneer / Kenwood modal shell
        float panelR = clamp(panelRect.height() * 0.036f, 14f, 22f);
        fillPaint.setShader(panelBgGrad);
        c.drawRoundRect(panelRect, panelR, panelR, fillPaint);
        fillPaint.setShader(null);

        // Crisp subtle top brushed highlight & metallic hairline border
        strokePaint.setShader(null);
        strokePaint.setColor(0x4EC8DCFA);
        strokePaint.setStrokeWidth(Math.max(1.2f, getResources().getDisplayMetrics().density * 1.0f));
        c.drawRoundRect(panelRect, panelR, panelR, strokePaint);

        // Header divider line
        strokePaint.setColor(0x26C8DCFA);
        strokePaint.setStrokeWidth(1.2f);
        c.drawLine(panelRect.left + 16f, headerRect.bottom, panelRect.right - 16f, headerRect.bottom, strokePaint);

        drawHeader(c);

        if (items.isEmpty()) {
            drawEmptyState(c);
        } else {
            drawRecentGrid(c);
        }
    }

    private void drawHeader(Canvas c) {
        float padX = Math.max(18f, panelRect.width() * 0.024f);
        float titleSz = clamp(headerRect.height() * 0.37f, 18f, 28f);
        float cy = headerRect.centerY();
        float x = panelRect.left + padX;

        // Signature Pioneer/DriveOS '//' instrument-blue slash accent
        textPaint.setTypeface(tfBold);
        textPaint.setTextAlign(Paint.Align.LEFT);
        textPaint.setTextSize(titleSz);
        textPaint.setColor(0xFF1DA4FF);
        float slashW = textPaint.measureText("// ");
        drawCenteredBaseline(c, "// ", x, cy);

        textPaint.setColor(0xFFF3F7FC);
        String title = "Recent Apps";
        float titleW = textPaint.measureText(title);
        drawCenteredBaseline(c, title, x + slashW, cy);

        // App count badge pill
        String badge = items.size() + (items.size() == 1 ? " APP" : " APPS");
        textPaint.setTypeface(tfMedium);
        textPaint.setTextSize(clamp(titleSz * 0.56f, 11f, 15f));
        float bw = textPaint.measureText(badge) + 22f;
        float bh = clamp(headerRect.height() * 0.42f, 22f, 30f);
        float bx = x + slashW + titleW + 14f;
        tmpRect.set(bx, cy - bh * 0.5f, bx + bw, cy + bh * 0.5f);
        fillPaint.setColor(0x282E9BFF);
        c.drawRoundRect(tmpRect, bh * 0.5f, bh * 0.5f, fillPaint);
        strokePaint.setColor(0x6638B6FF);
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(tmpRect, bh * 0.5f, bh * 0.5f, strokePaint);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xFF8FD3FF);
        drawCenteredBaseline(c, badge, tmpRect.centerX(), tmpRect.centerY());

        // Header action pills
        if (!a11yBtnRect.isEmpty()) {
            drawPillButton(c, a11yBtnRect, "Accessibility",
                    pressedHeaderBtn == 3 ? 0xFF1E2D42 : 0xCC131C2B,
                    0x558AA8CC, 0xFFD5E3F5);
        }
        if (!clearBtnRect.isEmpty()) {
            drawPillButton(c, clearBtnRect, "Clear All",
                    pressedHeaderBtn == 2 ? 0xFF4D1A1E : 0x663A1216,
                    0x88FF5555, 0xFFFFB2B2);
        }
        drawPillButton(c, closeBtnRect, "Close",
                pressedHeaderBtn == 1 ? 0xFF233349 : 0xCC152030,
                0x66C8DCFA, 0xFFF3F7FC);
    }

    private void drawRecentGrid(Canvas c) {
        c.save();
        c.clipRect(gridRect.left - 4f, gridRect.top - 4f, gridRect.right + 4f, gridRect.bottom + 4f);

        long nowMs = System.currentTimeMillis();
        int count = items.size();
        for (int i = 0; i < count; i++) {
            RectF base = cardRects[i];
            float top = base.top - scrollY;
            float bot = base.bottom - scrollY;
            if (bot < gridRect.top - 8f || top > gridRect.bottom + 8f) continue;

            SystemBridge.RecentAppItem item = items.get(i);
            tmpRect.set(base.left, top, base.right, bot);
            float cardR = clamp(tmpRect.height() * 0.11f, 12f, 18f);

            // Card fill
            c.save();
            c.translate(tmpRect.left, tmpRect.top);
            if (pressedCard == i) {
                fillPaint.setShader(null);
                fillPaint.setColor(0xEE1C2D46);
            } else {
                fillPaint.setShader(item.isPlaying ? playingCardBgGrad : cardBgGrad);
            }
            tmpIconRect.set(0f, 0f, tmpRect.width(), tmpRect.height());
            c.drawRoundRect(tmpIconRect, cardR, cardR, fillPaint);
            fillPaint.setShader(null);
            c.restore();

            // Card metallic bezel
            strokePaint.setColor(item.isPlaying ? 0xB821A6FF : (pressedCard == i ? 0x99C8DCFA : 0x42C8DCFA));
            strokePaint.setStrokeWidth(item.isPlaying ? 1.8f : 1.15f);
            c.drawRoundRect(tmpRect, cardR, cardR, strokePaint);

            // Top-right circular dismiss 'X' button
            RectF dBase = dismissRects[i];
            tmpDismissRect.set(dBase.left, dBase.top - scrollY, dBase.right, dBase.bottom - scrollY);
            fillPaint.setColor(pressedDismiss == i ? 0xCCFF453A : 0x48101824);
            c.drawCircle(tmpDismissRect.centerX(), tmpDismissRect.centerY(), tmpDismissRect.width() * 0.44f, fillPaint);
            strokePaint.setColor(pressedDismiss == i ? 0xFFFF8A80 : 0x55B8CBE0);
            strokePaint.setStrokeWidth(1.1f);
            c.drawCircle(tmpDismissRect.centerX(), tmpDismissRect.centerY(), tmpDismissRect.width() * 0.44f, strokePaint);

            float xr = tmpDismissRect.width() * 0.17f;
            float dcx = tmpDismissRect.centerX();
            float dcy = tmpDismissRect.centerY();
            strokePaint.setColor(0xFFE6EFFA);
            strokePaint.setStrokeWidth(Math.max(1.8f, tmpDismissRect.width() * 0.065f));
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(dcx - xr, dcy - xr, dcx + xr, dcy + xr, strokePaint);
            c.drawLine(dcx + xr, dcy - xr, dcx - xr, dcy + xr, strokePaint);

            // App icon centered in upper portion of card
            float iconSz = clamp(Math.min(tmpRect.width() * 0.38f, tmpRect.height() * 0.42f), 44f, 76f);
            float iconCx = tmpRect.centerX();
            float iconCy = tmpRect.top + tmpRect.height() * 0.39f;
            tmpIconRect.set(iconCx - iconSz * 0.5f, iconCy - iconSz * 0.5f, iconCx + iconSz * 0.5f, iconCy + iconSz * 0.5f);

            Bitmap bmp = bridge.getAppIcon(item.packageName);
            if (bmp != null && !bmp.isRecycled()) {
                c.drawBitmap(bmp, null, tmpIconRect, bmpPaint);
            } else {
                // Crisp fallback monogram tile while bitmap decodes asynchronously
                float ir = iconSz * 0.24f;
                fillPaint.setColor(0xFF1A2940);
                c.drawRoundRect(tmpIconRect, ir, ir, fillPaint);
                strokePaint.setColor(0x554894D8);
                strokePaint.setStrokeWidth(1.2f);
                c.drawRoundRect(tmpIconRect, ir, ir, strokePaint);
                textPaint.setTypeface(tfBold);
                textPaint.setTextAlign(Paint.Align.CENTER);
                textPaint.setTextSize(iconSz * 0.42f);
                textPaint.setColor(0xFFDCEBFF);
                String initial = item.label.isEmpty() ? "A" : item.label.substring(0, 1).toUpperCase();
                drawCenteredBaseline(c, initial, iconCx, iconCy);
            }

            // App label (single-line ellipsized)
            float textMaxW = tmpRect.width() - 20f;
            float labelSz = clamp(tmpRect.height() * 0.115f, 13f, 18f);
            textPaint.setTypeface(tfMedium);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(labelSz);
            textPaint.setColor(0xFFF3F7FC);
            CharSequence ellip = TextUtils.ellipsize(item.label, textPaint, textMaxW, TextUtils.TruncateAt.END);
            float labelY = tmpRect.bottom - tmpRect.height() * 0.245f;
            drawCenteredBaseline(c, ellip, iconCx, labelY);

            // Status / Recency subtitle
            String sub;
            int subColor;
            if (item.isPlaying) {
                sub = "Playing";
                subColor = 0xFF42B8FF;
            } else if (item.isRunning) {
                sub = "Active";
                subColor = 0xFF6AD9A2;
            } else {
                sub = formatAgeLabel(nowMs, item.lastUsedMs);
                subColor = 0xFF8CA2BC;
            }
            textPaint.setTypeface(tfRegular);
            textPaint.setTextSize(clamp(labelSz * 0.78f, 10.5f, 14f));
            textPaint.setColor(subColor);
            float subY = tmpRect.bottom - tmpRect.height() * 0.105f;
            drawCenteredBaseline(c, sub, iconCx, subY);
        }

        // Subtle right-edge scroll indicator when scrollable
        if (maxScrollY > 1f) {
            float trackTop = gridRect.top + 4f;
            float trackBot = gridRect.bottom - 4f;
            float trackH = trackBot - trackTop;
            float thumbH = Math.max(28f, trackH * (gridRect.height() / (gridRect.height() + maxScrollY)));
            float frac = scrollY / maxScrollY;
            float thumbY = trackTop + frac * (trackH - thumbH);
            fillPaint.setColor(0x5584A8CC);
            tmpRect.set(gridRect.right - 3.5f, thumbY, gridRect.right, thumbY + thumbH);
            c.drawRoundRect(tmpRect, 2f, 2f, fillPaint);
        }

        c.restore();
    }

    private void drawEmptyState(Canvas c) {
        float cx = gridRect.centerX();
        float iconY = gridRect.centerY() - Math.max(54f, gridRect.height() * 0.18f);
        float sz = clamp(gridRect.height() * 0.15f, 36f, 54f);

        // Minimal dual-card vector mark matching left sidebar Recent Apps icon
        strokePaint.setColor(0x7098B4D4);
        strokePaint.setStrokeWidth(2.2f);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        tmpRect.set(cx - sz * 0.56f, iconY - sz * 0.42f, cx + sz * 0.18f, iconY + sz * 0.36f);
        c.drawRoundRect(tmpRect, 7f, 7f, strokePaint);
        fillPaint.setColor(0xFF0C1420);
        tmpRect.set(cx - sz * 0.18f, iconY - sz * 0.24f, cx + sz * 0.56f, iconY + sz * 0.54f);
        c.drawRoundRect(tmpRect, 7f, 7f, fillPaint);
        strokePaint.setColor(0xAA42B8FF);
        c.drawRoundRect(tmpRect, 7f, 7f, strokePaint);

        textPaint.setTypeface(tfMedium);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(clamp(gridRect.height() * 0.062f, 16f, 22f));
        textPaint.setColor(0xFFEAF2FC);
        drawCenteredBaseline(c, "No recent apps yet", cx, iconY + sz * 0.96f);

        textPaint.setTypeface(tfRegular);
        textPaint.setTextSize(clamp(gridRect.height() * 0.044f, 12.5f, 16f));
        textPaint.setColor(0xFF8EA5C0);
        drawCenteredBaseline(c, "Apps you launch will appear here for instant switching", cx, iconY + sz * 1.46f);

        drawPillButton(c, emptyDrawerBtnRect, "Open App Drawer",
                pressedHeaderBtn == 4 ? 0xFF1A4A7C : 0xCC10345A,
                0x9938B6FF, 0xFFF3F8FF);
        if (!emptyA11yBtnRect.isEmpty()) {
            drawPillButton(c, emptyA11yBtnRect, "System Accessibility",
                    pressedHeaderBtn == 5 ? 0xFF213148 : 0xCC141E2E,
                    0x5594B2D4, 0xFFD9E6F6);
        }
    }

    private void drawPillButton(Canvas c, RectF r, String label, int bgColor, int borderColor, int txtColor) {
        if (r.isEmpty()) return;
        float rad = r.height() * 0.46f;
        fillPaint.setShader(null);
        fillPaint.setColor(bgColor);
        c.drawRoundRect(r, rad, rad, fillPaint);
        strokePaint.setColor(borderColor);
        strokePaint.setStrokeWidth(1.2f);
        c.drawRoundRect(r, rad, rad, strokePaint);

        textPaint.setTypeface(tfMedium);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(clamp(r.height() * 0.39f, 12f, 16f));
        textPaint.setColor(txtColor);
        drawCenteredBaseline(c, label, r.centerX(), r.centerY());
    }

    private void drawCenteredBaseline(Canvas c, CharSequence text, float x, float centerY) {
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = centerY - (fm.ascent + fm.descent) * 0.5f;
        c.drawText(text, 0, text.length(), x, baseline, textPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (getVisibility() != VISIBLE) return false;
        float x = event.getX();
        float y = event.getY();

        // Pass Left Sidebar touches straight through so Vol +/- / Recent Apps toggle / Drawer remain live!
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && x < sidebarWidth) {
            float hf = Math.max(1f, (float) getHeight());
            // Auto-hide if user taps Wi-Fi, Screen Off, or App Drawer on the left rail
            // (Recent Apps button zone 0.31..0.44 toggles via ACTION_OPEN_RECENTS; Vol +/- >= 0.58 keeps open)
            if (y < hf * 0.31f || (y > hf * 0.44f && y < hf * 0.58f)) {
                hide(false);
            }
            return false;
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = x;
                downY = y;
                lastY = y;
                dragging = false;
                pressedCard = -1;
                pressedDismiss = -1;
                pressedHeaderBtn = 0;

                if (closeBtnRect.contains(x, y)) {
                    pressedHeaderBtn = 1;
                } else if (!clearBtnRect.isEmpty() && clearBtnRect.contains(x, y)) {
                    pressedHeaderBtn = 2;
                } else if (!a11yBtnRect.isEmpty() && a11yBtnRect.contains(x, y)) {
                    pressedHeaderBtn = 3;
                } else if (items.isEmpty() && emptyDrawerBtnRect.contains(x, y)) {
                    pressedHeaderBtn = 4;
                } else if (items.isEmpty() && !emptyA11yBtnRect.isEmpty() && emptyA11yBtnRect.contains(x, y)) {
                    pressedHeaderBtn = 5;
                } else if (gridRect.contains(x, y)) {
                    int hitD = hitDismiss(x, y);
                    if (hitD >= 0) {
                        pressedDismiss = hitD;
                    } else {
                        pressedCard = hitCard(x, y);
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float dy = y - lastY;
                float totalDy = Math.abs(y - downY);
                float totalDx = Math.abs(x - downX);
                if (!dragging && maxScrollY > 1f && totalDy > 14f && totalDy > totalDx && gridRect.contains(downX, downY)) {
                    dragging = true;
                    pressedCard = -1;
                    pressedDismiss = -1;
                }
                if (dragging) {
                    scrollY = clamp(scrollY - dy, 0f, maxScrollY);
                    invalidate();
                }
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                boolean wasDragging = dragging;
                int pHeader = pressedHeaderBtn;
                int pDismiss = pressedDismiss;
                int pCard = pressedCard;
                dragging = false;
                pressedHeaderBtn = 0;
                pressedDismiss = -1;
                pressedCard = -1;
                invalidate();

                if (wasDragging) return true;

                // Tapping scrim outside modal closes overlay cleanly
                if (!panelRect.contains(x, y)) {
                    hide(true);
                    return true;
                }

                if (pHeader == 1 && closeBtnRect.contains(x, y)) {
                    hide(true);
                } else if (pHeader == 2 && !clearBtnRect.isEmpty() && clearBtnRect.contains(x, y)) {
                    List<String> pkgs = new ArrayList<>(items.size());
                    for (SystemBridge.RecentAppItem it : items) pkgs.add(it.packageName);
                    items.clear();
                    recomputeLayout(getWidth(), getHeight());
                    invalidate();
                    if (host != null) host.onClearAllApps(pkgs);
                } else if (pHeader == 3 && !a11yBtnRect.isEmpty() && a11yBtnRect.contains(x, y)) {
                    hide(false);
                    if (host != null) host.onOpenAccessibilitySettings();
                } else if (pHeader == 4 && emptyDrawerBtnRect.contains(x, y)) {
                    hide(false);
                    if (host != null) host.onOpenAppDrawer();
                } else if (pHeader == 5 && !emptyA11yBtnRect.isEmpty() && emptyA11yBtnRect.contains(x, y)) {
                    hide(false);
                    if (host != null) host.onOpenAccessibilitySettings();
                } else if (pDismiss >= 0 && pDismiss < items.size() && hitDismiss(x, y) == pDismiss) {
                    String pkg = items.get(pDismiss).packageName;
                    items.remove(pDismiss);
                    recomputeLayout(getWidth(), getHeight());
                    invalidate();
                    if (host != null) host.onCloseApp(pkg);
                } else if (pCard >= 0 && pCard < items.size() && hitCard(x, y) == pCard) {
                    String pkg = items.get(pCard).packageName;
                    hide(false);
                    if (host != null) host.onSwitchToApp(pkg);
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                dragging = false;
                pressedHeaderBtn = 0;
                pressedDismiss = -1;
                pressedCard = -1;
                invalidate();
                return true;
            }
            default:
                return true;
        }
    }

    private int hitDismiss(float x, float y) {
        int n = items.size();
        for (int i = 0; i < n; i++) {
            RectF d = dismissRects[i];
            float pad = 6f;
            if (x >= d.left - pad && x <= d.right + pad
                    && y >= d.top - scrollY - pad && y <= d.bottom - scrollY + pad) {
                return i;
            }
        }
        return -1;
    }

    private int hitCard(float x, float y) {
        int n = items.size();
        for (int i = 0; i < n; i++) {
            RectF r = cardRects[i];
            if (x >= r.left && x <= r.right && y >= r.top - scrollY && y <= r.bottom - scrollY) {
                return i;
            }
        }
        return -1;
    }

    private static String formatAgeLabel(long nowMs, long tsMs) {
        if (tsMs <= 0L) return "Recent";
        long diffSec = Math.max(0L, (nowMs - tsMs) / 1000L);
        if (diffSec < 45L) return "Just now";
        long min = diffSec / 60L;
        if (min < 60L) return min + "m ago";
        long hrs = min / 60L;
        if (hrs < 24L) return hrs + "h ago";
        return "Recent";
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
