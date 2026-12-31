package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.webkit.GeolocationPermissions;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Google Maps website shown on Page 3 beside the speedometer, so opening the map does not leave the launcher.
 * Android does not let an ordinary app embed another app's screen, hence the website. It has no voice guidance:
 * the site's own links to the app (Open app, Start) hand over to the full app when tapped.
 * On each load the site asks whether to open its app or stay on the web; its automatic jump to the app is blocked
 * because it comes without a tap.
 * The WebView exists only while the panel is open, and is paused whenever the panel is hidden.
 */
@SuppressLint("ViewConstructor")
public final class InlineMapPanel extends FrameLayout {

    public static final String GOOGLE_MAPS_PKG = "com.google.android.apps.maps";

    public interface Host {
        /** Opens the full map app; uri is a link to pass on, or null. */
        void openMapApp(Uri uri);

        /** Brings back the map app's window that belongs over this panel. */
        void showMapWindow();

        /** The person closed the panel, so the window should not come back by itself. */
        void onMapWindowClosed();
    }

    private final Host host;
    private final TextView message;
    private final TextView closeBtn;
    private WebView web;
    private boolean open;
    private boolean behindWindow;
    private boolean pageVisible;
    private boolean hostResumed = true;
    private boolean webRunning;
    private String startUrl = "";

    public InlineMapPanel(Context context, Host host) {
        super(context);
        this.host = host;
        setVisibility(GONE);
        setClickable(true); // touches on the panel must not reach the launcher underneath
        setBackgroundColor(0xFF14181E);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), v.getHeight() * 0.036f);
            }
        });

        message = new TextView(context);
        message.setTextColor(0xFFD2DCE6);
        message.setGravity(Gravity.CENTER);
        int pad = Math.round(24 * context.getResources().getDisplayMetrics().density);
        message.setPadding(pad, pad, pad, pad);
        message.setVisibility(GONE);
        message.setOnClickListener(v -> {
            if (behindWindow) host.showMapWindow(); else reload();
        });
        addView(message, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        closeBtn = chip(context, "\u2715");
        closeBtn.setContentDescription("Close map");
        closeBtn.setOnClickListener(v -> {
            boolean window = behindWindow;
            close();
            if (window) host.onMapWindowClosed();
        });
        addView(closeBtn);
    }

    private static TextView chip(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        return t;
    }

    /** Places the panel on Page 3 and its close button in the site's header. */
    public void setBounds(int left, int top, int width, int height) {
        if (width <= 0 || height <= 0) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
        if (lp == null || (lp.leftMargin == left && lp.topMargin == top && lp.width == width && lp.height == height)) {
            return;
        }
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.width = width;
        lp.height = height;
        setLayoutParams(lp);

        // The site's 45dp header is free between its logo and its own "Open app" button; the rest of the page is in use
        float dp = getResources().getDisplayMetrics().density;
        place(closeBtn, Math.round(56 * dp), Math.round(39 * dp), Math.round(114 * dp), Math.round(3 * dp));
        message.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, height * 0.045f);
        invalidateOutline();
    }

    private static void place(TextView v, int w, int h, int right, int top) {
        LayoutParams lp = new LayoutParams(w, h, Gravity.TOP | Gravity.RIGHT);
        lp.rightMargin = right;
        lp.topMargin = top;
        v.setLayoutParams(lp);
        v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, h * 0.36f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE014181E);
        bg.setCornerRadius(h * 0.28f);
        bg.setStroke(Math.max(1, h / 48), 0x50FFFFFF);
        v.setBackground(bg);
    }

    /** Returns false when this device has no usable WebView, so the caller can open the map app instead. */
    public boolean open(double lat, double lon, boolean hasPosition) {
        if (!open) {
            startUrl = hasPosition
                    ? String.format(Locale.US, "https://www.google.com/maps/@%.5f,%.5f,16z", lat, lon)
                    : "https://www.google.com/maps";
            if (!createWebView()) return false;
            open = true;
            web.loadUrl(startUrl);
        }
        apply();
        return true;
    }

    /** Plain background behind the map app's window, so the page's own controls don't show around it. */
    public void showBehindWindow() {
        close();
        behindWindow = true;
        message.setText("Tap to show the map");
        message.setVisibility(VISIBLE);
        apply();
    }

    public void close() {
        open = false;
        behindWindow = false;
        destroyWebView();
        message.setVisibility(GONE);
        apply();
    }

    /** Back steps through the site's own pages first, then closes the map. Returns false if not showing. */
    public boolean handleBack() {
        if (!open || getVisibility() != VISIBLE) return false;
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            close();
        }
        return true;
    }

    /** Page 3 is settled with nothing on top of it. */
    public void setPageVisible(boolean visible) {
        if (pageVisible == visible) return;
        pageVisible = visible;
        apply();
    }

    public void onHostResume() {
        hostResumed = true;
        apply();
    }

    public void onHostPause() {
        hostResumed = false;
        apply();
    }

    /** Frees the page's memory when the map is not on screen; it has to be opened again. */
    public void onLowMemory() {
        if (open && !(pageVisible && hostResumed)) close();
    }

    public void onHostDestroy() {
        open = false;
        destroyWebView();
    }

    private void apply() {
        boolean show = (open || behindWindow) && pageVisible;
        setVisibility(show ? VISIBLE : GONE);
        boolean run = show && hostResumed;
        if (web != null && run != webRunning) {
            webRunning = run;
            if (run) web.onResume(); else web.onPause();
        }
    }

    private void reload() {
        message.setVisibility(GONE);
        if (web == null && !createWebView()) return;
        web.setVisibility(VISIBLE);
        web.loadUrl(startUrl);
        apply();
    }

    private void showMessage(String text) {
        if (web != null) web.setVisibility(INVISIBLE);
        message.setText(text);
        message.setVisibility(VISIBLE);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private boolean createWebView() {
        if (web != null) return true;
        try {
            web = new WebView(getContext());
        } catch (Throwable t) { // WebView provider missing, disabled or being updated
            web = null;
            return false;
        }
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setGeolocationEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        web.setBackgroundColor(0xFF14181E);
        web.setWebViewClient(new MapClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                boolean granted = getContext().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
                cb.invoke(origin, granted && isGoogle(Uri.parse(origin)), false);
            }
        });
        addView(web, 0, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webRunning = true;
        return true;
    }

    private void destroyWebView() {
        WebView w = web;
        web = null;
        webRunning = false;
        if (w == null) return;
        removeView(w);
        w.stopLoading();
        w.destroy();
    }

    /** https on google.com or a Google country domain such as google.co.th, including subdomains. */
    static boolean isGoogle(Uri u) {
        if (u == null || !"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null) return false;
        return u.getHost().toLowerCase(Locale.US)
                .matches("([a-z0-9-]+\\.)*google\\.(com|[a-z]{2}|com?\\.[a-z]{2})");
    }

    private final class MapClient extends WebViewClient {
        private boolean failed;

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (!req.isForMainFrame() || isGoogle(u)) return false;
            // The site's links to the app. The host sends them to Google Maps only, never to another app.
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
            if (req.hasGesture()) {
                if ("intent".equals(scheme)) {
                    host.openMapApp(dataOfIntentLink(u));
                } else if ("geo".equals(scheme) || "google.navigation".equals(scheme)) {
                    host.openMapApp(u);
                }
            }
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            failed = false;
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
            if (!req.isForMainFrame()) return;
            failed = true;
            showMessage("Map could not load. Check the internet connection, then tap here to retry.");
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (!failed && view == web) {
                message.setVisibility(GONE);
                view.setVisibility(VISIBLE);
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // Without this the whole launcher would be killed when a low-memory unit drops the page
            if (view == web) {
                destroyWebView();
                showMessage("The map was closed to free memory. Tap here to load it again.");
            }
            return true;
        }
    }

    /** Only the data link is taken from an intent: URL; its package, component and extras are ignored. */
    private static Uri dataOfIntentLink(Uri u) {
        try {
            Uri data = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME).getData();
            if (data == null) return null;
            String s = data.getScheme();
            return isGoogle(data) || "geo".equals(s) || "google.navigation".equals(s) ? data : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
