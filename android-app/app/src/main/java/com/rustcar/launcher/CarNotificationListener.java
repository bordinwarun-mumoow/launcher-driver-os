package com.rustcar.launcher;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight NotificationListenerService that powers universal MediaSession discovery,
 * background audio/video player notification parsing (including custom non-MediaStyle players,
 * browsers, video players, and PendingIntent transport actions), and album/thumbnail art fallback
 * across ALL Android apps (YouTube, ReVanced, SmartTube, NewPipe, Chrome, Brave, Firefox, VLC,
 * MX Player, Netflix, Bilibili, Twitch, TikTok, Facebook, Spotify, YouTube Music, Apple Music,
 * JOOX, Poweramp, BT AVRCP, and OEM players).
 */
public class CarNotificationListener extends NotificationListenerService {

    public interface ListenerCallback {
        void onMediaSessionsMaybeChanged();
    }

    public interface CallNotifCallback {
        void onCallNotificationStateChanged(boolean callNotifActive);
    }

    public static final class MediaNotificationInfo {
        public final String packageName;
        public final String title;
        public final String artist;
        public final String album;
        public final MediaSession.Token sessionToken;
        public final Bitmap artwork;
        public final boolean ongoing;
        public final int playStateHint; // 1 = playing (Pause btn), 0 = paused (Play btn), -1 = unknown
        public final PendingIntent contentIntent;
        public final PendingIntent playIntent;
        public final PendingIntent pauseIntent;
        public final PendingIntent playPauseIntent;
        public final PendingIntent prevIntent;
        public final PendingIntent nextIntent;
        public final long postTime;
        public final boolean strictMediaStyle;

        public MediaNotificationInfo(
                String packageName,
                String title,
                String artist,
                String album,
                MediaSession.Token sessionToken,
                Bitmap artwork,
                boolean ongoing,
                int playStateHint,
                PendingIntent contentIntent,
                PendingIntent playIntent,
                PendingIntent pauseIntent,
                PendingIntent playPauseIntent,
                PendingIntent prevIntent,
                PendingIntent nextIntent,
                long postTime,
                boolean strictMediaStyle) {
            this.packageName = packageName;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.sessionToken = sessionToken;
            this.artwork = artwork;
            this.ongoing = ongoing;
            this.playStateHint = playStateHint;
            this.contentIntent = contentIntent;
            this.playIntent = playIntent;
            this.pauseIntent = pauseIntent;
            this.playPauseIntent = playPauseIntent;
            this.prevIntent = prevIntent;
            this.nextIntent = nextIntent;
            this.postTime = postTime;
            this.strictMediaStyle = strictMediaStyle;
        }

        public boolean hasTransportControls() {
            return playIntent != null || pauseIntent != null || playPauseIntent != null
                    || prevIntent != null || nextIntent != null;
        }
    }

    public static final class OemBtNotifInfo {
        public final boolean connected;
        public final String deviceName;
        public final int batteryPct;

        public OemBtNotifInfo(boolean connected, String deviceName, int batteryPct) {
            this.connected = connected;
            this.deviceName = deviceName;
            this.batteryPct = batteryPct;
        }
    }

    private static volatile ListenerCallback sCallback;
    private static volatile CallNotifCallback sCallCallback;
    private static volatile boolean sConnected = false;
    private static volatile boolean sLastCallNotifActive = false;
    private static volatile CarNotificationListener sInstance;

    public static void setCallback(ListenerCallback cb) {
        sCallback = cb;
    }

    public static void setCallCallback(CallNotifCallback cb) {
        sCallCallback = cb;
    }

    public static boolean isConnected() {
        return sConnected;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        sConnected = true;
        sInstance = this;
        ListenerCallback cb = sCallback;
        if (cb != null) {
            cb.onMediaSessionsMaybeChanged();
        }
        checkActiveCallNotificationState();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        sConnected = false;
        sLastCallNotifActive = false;
        if (sInstance == this) {
            sInstance = null;
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        ListenerCallback cb = sCallback;
        if (cb != null) {
            cb.onMediaSessionsMaybeChanged();
        }
        checkActiveCallNotificationState();
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        ListenerCallback cb = sCallback;
        if (cb != null) {
            cb.onMediaSessionsMaybeChanged();
        }
        checkActiveCallNotificationState();
    }

    private void checkActiveCallNotificationState() {
        CallNotifCallback callCb = sCallCallback;
        if (callCb == null || !sConnected) return;
        boolean hasCall = false;
        try {
            StatusBarNotification[] list = getActiveNotifications();
            if (list != null) {
                for (StatusBarNotification sbn : list) {
                    if (sbn == null) continue;
                    Notification n = sbn.getNotification();
                    if (n == null) continue;
                    if (Notification.CATEGORY_CALL.equals(n.category)) {
                        hasCall = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (hasCall != sLastCallNotifActive) {
            sLastCallNotifActive = hasCall;
            callCb.onCallNotificationStateChanged(hasCall);
        }
    }

    /**
     * Returns active notification package names (ongoing/media first) so Recent Apps can also
     * surface live background navigation, phone, and streaming apps without UsageStats permission.
     */
    public static java.util.List<String> getActiveNotificationPackages() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return out;
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return out;
            java.util.LinkedHashSet<String> ongoing = new java.util.LinkedHashSet<>();
            java.util.LinkedHashSet<String> normal = new java.util.LinkedHashSet<>();
            for (StatusBarNotification sbn : list) {
                if (sbn == null) continue;
                String pkg = sbn.getPackageName();
                if (pkg == null || pkg.isEmpty() || "android".equals(pkg) || "com.android.systemui".equals(pkg)) {
                    continue;
                }
                if (sbn.isOngoing()) {
                    ongoing.add(pkg);
                } else {
                    normal.add(pkg);
                }
            }
            out.addAll(ongoing);
            for (String pkg : normal) {
                if (!ongoing.contains(pkg)) out.add(pkg);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /**
     * Extracts album artwork from an active notification posted by targetPkg.
     * Used as fallback when MediaMetadata omits raw Bitmap/URI artwork (common in Chrome, YouTube, JOOX, etc.).
     */
    public static Bitmap findNotificationArtwork(Context ctx, String targetPkg) {
        return findNotificationArtwork(ctx, targetPkg, "");
    }

    /**
     * Extracts album artwork / video thumbnail from an active notification posted by targetPkg.
     * When expectedTitle is provided, prefers a notification matching that title so track switches
     * NEVER latch onto the previous song's stale notification cover!
     */
    public static Bitmap findNotificationArtwork(Context ctx, String targetPkg, String expectedTitle) {
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected || targetPkg == null || targetPkg.isEmpty()) {
            return null;
        }
        String want = expectedTitle != null ? expectedTitle.trim() : "";
        String wantLow = want.toLowerCase(Locale.US);
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return null;
            Bitmap titleMatched = null;
            Bitmap mediaFallback = null;
            Bitmap anyFallback = null;
            for (StatusBarNotification sbn : list) {
                if (sbn == null || !targetPkg.equals(sbn.getPackageName())) continue;
                Notification n = sbn.getNotification();
                if (n == null) continue;
                Bitmap art = extractArtworkFromNotification(ctx, targetPkg, n);
                if (art == null) continue;
                boolean isMedia = isMediaNotification(n);
                if (!wantLow.isEmpty() && n.extras != null) {
                    String nTitle = firstNonEmpty(
                            charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TITLE)),
                            charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TITLE_BIG)));
                    if (!nTitle.isEmpty()) {
                        String nLow = nTitle.toLowerCase(Locale.US);
                        if (nLow.equals(wantLow) || nLow.contains(wantLow) || wantLow.contains(nLow)) {
                            titleMatched = art;
                            if (isMedia) return art;
                        } else if (isMedia) {
                            // Explicitly belongs to a different/previous track title — skip stale cover
                            continue;
                        }
                    }
                }
                if (isMedia && mediaFallback == null) {
                    mediaFallback = art;
                } else if (anyFallback == null) {
                    anyFallback = art;
                }
            }
            if (titleMatched != null) return titleMatched;
            if (mediaFallback != null) return mediaFallback;
            return anyFallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Scans ALL active media & background-video notifications (MediaStyle, DecoratedMediaCustomViewStyle,
     * CATEGORY_TRANSPORT, EXTRA_MEDIA_SESSION, AND non-MediaStyle custom player notifications that expose
     * Play/Pause/Prev/Next actions such as MX Player, browsers, IPTV, social & OEM video/audio apps).
     */
    public static List<MediaNotificationInfo> findAllMediaNotifications(Context ctx) {
        ArrayList<MediaNotificationInfo> results = new ArrayList<>();
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return results;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return results;
            for (StatusBarNotification sbn : list) {
                MediaNotificationInfo info = parseMediaNotification(ctx, sbn, selfPkg, false);
                if (info != null) {
                    results.add(info);
                }
            }
        } catch (Throwable ignored) {}
        return results;
    }

    /**
     * Finds the best active media notification for a specific package (for metadata, artwork,
     * PendingIntent transport fallback, and exact video/tab contentIntent launch).
     */
    public static MediaNotificationInfo findMediaNotificationForPackage(Context ctx, String targetPkg) {
        if (targetPkg == null || targetPkg.isEmpty()) return null;
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return null;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return null;
            MediaNotificationInfo best = null;
            int bestScore = Integer.MIN_VALUE;
            for (StatusBarNotification sbn : list) {
                if (sbn == null || !targetPkg.equals(sbn.getPackageName())) continue;
                MediaNotificationInfo info = parseMediaNotification(ctx, sbn, selfPkg, true);
                if (info == null) continue;
                int score = scoreMediaNotification(info);
                if (score > bestScore) {
                    bestScore = score;
                    best = info;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Scans active notifications for the highest-priority background audio/video player notification.
     */
    public static MediaNotificationInfo findActiveMediaNotification(Context ctx) {
        List<MediaNotificationInfo> all = findAllMediaNotifications(ctx);
        MediaNotificationInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < all.size(); i++) {
            MediaNotificationInfo info = all.get(i);
            int score = scoreMediaNotification(info);
            if (score > bestScore && (!info.title.isEmpty() || info.sessionToken != null || info.hasTransportControls())) {
                bestScore = score;
                best = info;
            }
        }
        return best;
    }

    /**
     * Fallback ONLY when Android reports live media/video audio output (AudioPlaybackCallback / isMusicActive)
     * but NO app exposed a MediaSession or media-styled notification (e.g., bare WebView/video/IPTV/radio app
     * running an ongoing foreground playback service). Never matches calls, navigation, VPNs, or system UI.
     */
    public static MediaNotificationInfo findLikelyBackgroundAudioNotification(Context ctx) {
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return null;
        String selfPkg = ctx != null ? ctx.getPackageName() : "";
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return null;
            MediaNotificationInfo best = null;
            int bestScore = Integer.MIN_VALUE;
            for (StatusBarNotification sbn : list) {
                if (sbn == null || !sbn.isOngoing()) continue;
                String pkg = sbn.getPackageName();
                if (isExcludedNonMediaPackage(pkg, selfPkg)) continue;
                Notification n = sbn.getNotification();
                if (n == null || isExcludedNonMediaCategory(n)) continue;
                MediaNotificationInfo info = parseMediaNotification(ctx, sbn, selfPkg, true);
                if (info == null || info.title.isEmpty()) continue;
                int score = 20;
                if (info.hasTransportControls()) score += 120;
                if (info.strictMediaStyle) score += 100;
                if (info.artwork != null) score += 40;
                if (isLikelyMediaOrVideoPackage(pkg)) score += 60;
                if (score > bestScore || (score == bestScore && best != null && info.postTime > best.postTime)) {
                    bestScore = score;
                    best = info;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int scoreMediaNotification(MediaNotificationInfo info) {
        int score = 10;
        if (info.sessionToken != null) score += 60;
        if (info.playStateHint == 1) score += 55; // Pause button visible => actively playing!
        else if (info.playStateHint == 0) score += 15; // Play button visible => paused
        if (info.ongoing) score += 35;
        if (info.strictMediaStyle) score += 25;
        if (info.hasTransportControls()) score += 25;
        if (!info.title.isEmpty()) score += 20;
        if (info.artwork != null) score += 10;
        return score;
    }

    @SuppressWarnings("deprecation")
    private static MediaNotificationInfo parseMediaNotification(
            Context ctx,
            StatusBarNotification sbn,
            String selfPkg,
            boolean allowGenericOngoing) {
        if (sbn == null) return null;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)
                || "android".equals(pkg) || "com.android.systemui".equals(pkg)) {
            return null;
        }
        Notification n = sbn.getNotification();
        if (n == null) return null;

        Bundle ex = n.extras;
        MediaSession.Token token = extractMediaSessionToken(ex);
        boolean strictMedia = isMediaNotification(n);

        // Extract transport PendingIntents from Notification.Action buttons (supports non-MediaStyle
        // background video & music apps like MX Player, browsers, social/video & OEM players!)
        PendingIntent playIntent = null;
        PendingIntent pauseIntent = null;
        PendingIntent playPauseIntent = null;
        PendingIntent prevIntent = null;
        PendingIntent nextIntent = null;
        int playStateHint = -1;

        Notification.Action[] actions = n.actions;
        if (actions != null && actions.length > 0) {
            for (Notification.Action act : actions) {
                if (act == null || act.actionIntent == null) continue;
                String lbl = charSeqToString(act.title).toLowerCase(Locale.US);
                if (lbl.isEmpty()) continue;

                if (matchesPauseLabel(lbl)) {
                    if (pauseIntent == null) pauseIntent = act.actionIntent;
                    if (playPauseIntent == null) playPauseIntent = act.actionIntent;
                    playStateHint = 1; // Pause button shown => currently playing
                } else if (matchesPlayLabel(lbl)) {
                    if (playIntent == null) playIntent = act.actionIntent;
                    if (playPauseIntent == null) playPauseIntent = act.actionIntent;
                    if (playStateHint < 0) playStateHint = 0; // Play button shown => paused
                } else if (matchesPrevLabel(lbl)) {
                    if (prevIntent == null) prevIntent = act.actionIntent;
                } else if (matchesNextLabel(lbl)) {
                    if (nextIntent == null) nextIntent = act.actionIntent;
                }
            }
        }

        boolean hasTransport = (playIntent != null || pauseIntent != null || playPauseIntent != null
                || prevIntent != null || nextIntent != null);

        if (!strictMedia && token == null) {
            if (isExcludedNonMediaCategory(n)) return null;
            if (!hasTransport) {
                if (!allowGenericOngoing) return null;
                if (!sbn.isOngoing() || isExcludedNonMediaPackage(pkg, selfPkg)) return null;
            } else if (isExcludedNonMediaPackage(pkg, selfPkg)) {
                return null;
            }
        }

        String title = "";
        String artist = "";
        String album = "";
        if (ex != null) {
            title = firstNonEmpty(
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_TITLE)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_TITLE_BIG)),
                    charSeqToString(n.tickerText));
            artist = firstNonEmpty(
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_TEXT)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_BIG_TEXT)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_SUB_TEXT)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_INFO_TEXT)));
            if (artist.equalsIgnoreCase(title)) artist = "";
            album = firstNonEmpty(
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_SUB_TEXT)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_INFO_TEXT)),
                    charSeqToString(ex.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)));
            if (album.equalsIgnoreCase(title) || album.equalsIgnoreCase(artist)) album = "";
        } else if (n.tickerText != null) {
            title = charSeqToString(n.tickerText);
        }

        if (title.isEmpty() && token == null && !hasTransport) {
            return null;
        }

        Bitmap art = extractArtworkFromNotification(ctx, pkg, n);
        return new MediaNotificationInfo(
                pkg,
                title,
                artist,
                album,
                token,
                art,
                sbn.isOngoing(),
                playStateHint,
                n.contentIntent,
                playIntent,
                pauseIntent,
                playPauseIntent,
                prevIntent,
                nextIntent,
                sbn.getPostTime(),
                strictMedia);
    }

    @SuppressWarnings("deprecation")
    private static MediaSession.Token extractMediaSessionToken(Bundle ex) {
        if (ex == null) return null;
        try {
            Object obj = ex.getParcelable(Notification.EXTRA_MEDIA_SESSION);
            if (obj instanceof MediaSession.Token) return (MediaSession.Token) obj;
        } catch (Throwable ignored) {}
        try {
            Object obj = ex.get("android.mediaSession");
            if (obj instanceof MediaSession.Token) return (MediaSession.Token) obj;
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("deprecation")
    private static boolean isMediaNotification(Notification n) {
        if (n == null) return false;
        if (Notification.CATEGORY_TRANSPORT.equals(n.category)) return true;
        Bundle ex = n.extras;
        if (ex == null) return false;
        if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION) || ex.containsKey("android.mediaSession")) {
            return true;
        }
        String tpl = ex.getString(Notification.EXTRA_TEMPLATE);
        if (tpl != null) {
            // Covers Notification$MediaStyle, Notification$DecoratedMediaCustomViewStyle, and Media3 styles!
            if (tpl.contains("MediaStyle") || tpl.contains("DecoratedMediaCustomViewStyle") || tpl.contains("$Media")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcludedNonMediaCategory(Notification n) {
        if (n == null || n.category == null) return false;
        return Notification.CATEGORY_CALL.equals(n.category)
                || Notification.CATEGORY_NAVIGATION.equals(n.category)
                || Notification.CATEGORY_ALARM.equals(n.category)
                || Notification.CATEGORY_SYSTEM.equals(n.category)
                || Notification.CATEGORY_ERROR.equals(n.category)
                || Notification.CATEGORY_STOPWATCH.equals(n.category)
                || Notification.CATEGORY_LOCATION_SHARING.equals(n.category);
    }

    private static boolean isExcludedNonMediaPackage(String pkg, String selfPkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) return true;
        if ("android".equals(pkg) || "com.android.systemui".equals(pkg)
                || "com.android.providers.downloads".equals(pkg)
                || "com.android.vending".equals(pkg)
                || "com.google.android.gms".equals(pkg)
                || "com.google.android.apps.maps".equals(pkg)
                || "com.waze".equals(pkg)) {
            return true;
        }
        String lp = pkg.toLowerCase(Locale.US);
        return lp.contains("vpn") || lp.contains("clock") || lp.contains("alarm")
                || lp.contains("dialer") || lp.contains("incallui") || lp.contains("telecom")
                || lp.contains("setting") || lp.contains("download") || lp.contains("updater")
                || lp.contains("bluetooth") || lp.contains("btphone") || lp.contains("gocsdk")
                || lp.equals("com.bt.bc03") || lp.contains("inputmethod") || lp.contains("keyboard")
                || lp.contains("accessibility") || lp.contains("screenrecord");
    }

    private static boolean isLikelyMediaOrVideoPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String lp = pkg.toLowerCase(Locale.US);
        return lp.contains("youtube") || lp.contains("revanced") || lp.contains("smarttube")
                || lp.contains("newpipe") || lp.contains("pipepipe") || lp.contains("libretube")
                || lp.contains("vlc") || lp.contains("mxtech") || lp.contains("video")
                || lp.contains("player") || lp.contains("music") || lp.contains("audio")
                || lp.contains("spotify") || lp.contains("joox") || lp.contains("tidal")
                || lp.contains("soundcloud") || lp.contains("podcast") || lp.contains("radio")
                || lp.contains("bilibili") || lp.contains("netflix") || lp.contains("disney")
                || lp.contains("twitch") || lp.contains("tiktok") || lp.contains("musically")
                || lp.contains("chrome") || lp.contains("browser") || lp.contains("firefox")
                || lp.contains("brave") || lp.contains("opera") || lp.contains("emx")
                || lp.contains("kodi") || lp.contains("plex") || lp.contains("jellyfin")
                || lp.contains("facebook") || lp.contains("katana") || lp.contains("telegram")
                || lp.contains("line") || lp.contains("tv") || lp.contains("stream")
                || lp.contains("mpv") || lp.contains("nova") || lp.contains("poweramp")
                || lp.contains("aimp") || lp.contains("foobar") || lp.contains("audible");
    }

    private static boolean matchesPauseLabel(String lbl) {
        return lbl.equals("pause") || lbl.contains("pause")
                || lbl.contains("หยุดชั่วคราว") || lbl.equals("หยุด")
                || lbl.contains("暂停") || lbl.contains("一時停止")
                || lbl.equals("pausa") || lbl.equals("pausar");
    }

    private static boolean matchesPlayLabel(String lbl) {
        if (lbl.contains("playlist") || lbl.contains("autoplay") || lbl.contains("player")) return false;
        return lbl.equals("play") || lbl.startsWith("play ") || lbl.endsWith(" play")
                || lbl.equals("resume") || lbl.contains("resume")
                || lbl.equals("เล่น") || lbl.contains("เล่นต่อ")
                || lbl.contains("播放") || lbl.contains("再生")
                || lbl.equals("reproducir");
    }

    private static boolean matchesPrevLabel(String lbl) {
        return lbl.contains("prev") || lbl.contains("rewind") || lbl.contains("back 10")
                || lbl.contains("skip back") || lbl.contains("replay 10")
                || lbl.contains("ก่อนหน้า") || lbl.contains("ย้อนกลับ")
                || lbl.contains("上一") || lbl.contains("前へ");
    }

    private static boolean matchesNextLabel(String lbl) {
        return lbl.equals("next") || lbl.contains("next ") || lbl.contains(" next")
                || lbl.contains("skip") || lbl.contains("forward")
                || lbl.contains("ถัดไป") || lbl.contains("ข้าม") || lbl.contains("กรอไปข้างหน้า")
                || lbl.contains("下一") || lbl.contains("次へ");
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    @SuppressWarnings("deprecation")
    private static Bitmap extractArtworkFromNotification(Context ctx, String sourcePkg, Notification n) {
        if (n == null) return null;
        Bundle ex = n.extras;
        if (ex != null) {
            try {
                Object pic = ex.get(Notification.EXTRA_PICTURE);
                if (pic instanceof Bitmap && !((Bitmap) pic).isRecycled()) {
                    return (Bitmap) pic;
                }
            } catch (Throwable ignored) {}
            try {
                Object big = ex.get(Notification.EXTRA_LARGE_ICON_BIG);
                if (big instanceof Bitmap && !((Bitmap) big).isRecycled()) {
                    return (Bitmap) big;
                } else if (big instanceof Icon && ctx != null) {
                    Bitmap b = iconToBitmap(ctx, sourcePkg, (Icon) big);
                    if (b != null) return b;
                }
            } catch (Throwable ignored) {}
            try {
                Object lg = ex.get(Notification.EXTRA_LARGE_ICON);
                if (lg instanceof Bitmap && !((Bitmap) lg).isRecycled()) {
                    return (Bitmap) lg;
                } else if (lg instanceof Icon && ctx != null) {
                    Bitmap b = iconToBitmap(ctx, sourcePkg, (Icon) lg);
                    if (b != null) return b;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Icon icon = n.getLargeIcon();
            if (icon != null && ctx != null) {
                return iconToBitmap(ctx, sourcePkg, icon);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static final String[] KNOWN_OEM_BT_PACKAGES = {
            "com.bt.bc03",
            "com.nwd.android.phone",
            "com.nwd.bt.music",
            "com.nwd.bt",
            "com.syu.bt",
            "com.fyt.bt",
            "com.ts.bt",
            "com.tw.bt",
            "com.xyauto.bt",
            "com.atc.bt",
            "com.autochips.bluetooth",
            "com.goodocom.gocsdk",
            "com.goodocom.gocsdkfinal",
            "com.microntek.bluetooth",
            "com.microntek.bt",
            "com.hct.bt",
            "com.qf.bt",
            "com.car.bt",
            "com.hzbhd.bt",
            "com.szchoiceway.bt",
            "com.forfan.bt",
            "com.jancar.btphone",
            "com.wits.ksw.bt"
    };

    /**
     * Inspects active notifications from the car stereo's OEM Bluetooth Phone / Service app
     * (e.g. com.bt.bc03, com.nwd.android.phone, com.syu.bt, com.ts.bt, com.xyauto.bt, GOCSDK)
     * to surface the real connected phone name when stock Android BT APIs return empty.
     */
    public static OemBtNotifInfo findOemBluetoothNotification(String btPkg) {
        return findOemBluetoothNotification(btPkg, "");
    }

    public static OemBtNotifInfo findOemBluetoothNotification(String btPhonePkg, String btMusicPkg) {
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return null;
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null) return null;
            OemBtNotifInfo fallbackConnected = null;
            for (StatusBarNotification sbn : list) {
                if (sbn == null) continue;
                String pkg = sbn.getPackageName();
                if (!matchesOemBtPackage(pkg, btPhonePkg, btMusicPkg)) continue;
                Notification n = sbn.getNotification();
                if (n == null || n.extras == null) continue;
                String title = charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TITLE));
                String text = charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TEXT));
                String sub = charSeqToString(n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
                String combined = (title + " " + text + " " + sub).toLowerCase(java.util.Locale.US);
                if (combined.contains("disconnect") || combined.contains("not connect")
                        || combined.contains("no device") || combined.contains("no-device")
                        || combined.contains("nobody") || combined.contains("ไม่ได้เชื่อมต่อ")) {
                    continue;
                }
                if (combined.contains("connect") || combined.contains("เชื่อมต่อ")
                        || combined.contains("hfp") || combined.contains("a2dp")
                        || sbn.isOngoing()) {
                    String dev = extractCleanBtNotifName(text);
                    if (dev.isEmpty()) dev = extractCleanBtNotifName(title);
                    if (dev.isEmpty()) dev = extractCleanBtNotifName(sub);
                    int batPct = extractBatteryPercent(title + " " + text + " " + sub);
                    if (!dev.isEmpty()) {
                        return new OemBtNotifInfo(true, dev, batPct);
                    }
                    if (fallbackConnected == null && (combined.contains("connect") || combined.contains("เชื่อมต่อ"))) {
                        fallbackConnected = new OemBtNotifInfo(true, "", batPct);
                    }
                }
            }
            return fallbackConnected;
        } catch (Throwable ignored) {}
        return null;
    }

    public static String dumpOemBtNotificationsSummary() {
        CarNotificationListener inst = sInstance;
        if (inst == null || !sConnected) return "MediaAccess=OFF";
        StringBuilder sb = new StringBuilder("MediaAccess=ON");
        try {
            StatusBarNotification[] list = inst.getActiveNotifications();
            if (list == null || list.length == 0) return "MediaAccess=ON (0 notifs)";
            int shown = 0;
            for (StatusBarNotification sbn : list) {
                if (sbn == null) continue;
                String pkg = sbn.getPackageName();
                if (pkg == null) continue;
                String lp = pkg.toLowerCase(java.util.Locale.US);
                if (!(lp.contains("bt") || lp.contains("blue") || lp.contains("phone")
                        || lp.contains("goc") || lp.contains("nwd"))) continue;
                Notification n = sbn.getNotification();
                String t = (n != null && n.extras != null)
                        ? charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TITLE)) : "";
                String x = (n != null && n.extras != null)
                        ? charSeqToString(n.extras.getCharSequence(Notification.EXTRA_TEXT)) : "";
                sb.append(" | ").append(pkg).append(":[").append(t).append('/').append(x).append(']');
                if (++shown >= 3) break;
            }
            if (shown == 0) sb.append(" (no BT notif)");
        } catch (Throwable e) {
            sb.append(" ERR:").append(e.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static boolean matchesOemBtPackage(String pkg, String primary, String secondary) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(primary) || pkg.equals(secondary)) return true;
        for (String known : KNOWN_OEM_BT_PACKAGES) {
            if (known.equals(pkg)) return true;
        }
        String lp = pkg.toLowerCase(java.util.Locale.US);
        return (lp.endsWith(".bt") || lp.contains(".bt.") || lp.contains("bthf")
                || lp.contains("bluetooth") || lp.contains("gocsdk"))
                && !lp.contains("settings") && !lp.contains("rustcar");
    }

    private static String extractCleanBtNotifName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        String low = s.toLowerCase(java.util.Locale.US);
        String[] prefixes = {
                "connected to:", "connected to ", "connected:", "connected - ", "connected ",
                "bluetooth connected:", "bluetooth connected ", "bluetooth:",
                "เชื่อมต่อกับ:", "เชื่อมต่อกับ ", "เชื่อมต่อ:", "เชื่อมต่อ ",
                "hfp:", "a2dp:", "device:", "phone:"
        };
        for (String p : prefixes) {
            if (low.startsWith(p)) {
                s = s.substring(p.length()).trim();
                low = s.toLowerCase(java.util.Locale.US);
                break;
            }
        }
        // Strip trailing battery suffix like "HONOR 600 Lite (85%)" or "HONOR 600 Lite - 85%"
        int paren = s.lastIndexOf('(');
        if (paren > 1 && s.endsWith("%)")) {
            s = s.substring(0, paren).trim();
            low = s.toLowerCase(java.util.Locale.US);
        }
        if (s.isEmpty() || CarStereoBridge.isPlaceholderBtName(s)) return "";
        if ("connected".equals(low) || "bluetooth".equals(low) || "bluetooth connected".equals(low)
                || "bt connected".equals(low) || "bt phone".equals(low) || "bt music".equals(low)
                || "bluetooth phone".equals(low) || "bluetooth audio".equals(low)
                || "bluetooth music".equals(low) || "audio".equals(low) || "phone".equals(low)
                || "เชื่อมต่อแล้ว".equals(low) || "กำลังเชื่อมต่อ".equals(low) || "บลูทูธ".equals(low)) {
            return "";
        }
        return s;
    }

    private static int extractBatteryPercent(String text) {
        if (text == null || text.isEmpty()) return -1;
        int pctIdx = text.indexOf('%');
        while (pctIdx > 0) {
            int start = pctIdx - 1;
            while (start >= 0 && text.charAt(start) >= '0' && text.charAt(start) <= '9') {
                start--;
            }
            if (start + 1 < pctIdx) {
                try {
                    int val = Integer.parseInt(text.substring(start + 1, pctIdx));
                    if (val >= 0 && val <= 100) return val;
                } catch (Throwable ignored) {}
            }
            pctIdx = text.indexOf('%', pctIdx + 1);
        }
        return -1;
    }

    private static Bitmap iconToBitmap(Context ctx, String sourcePkg, Icon icon) {
        if (ctx == null || icon == null) return null;
        try {
            Drawable d = null;
            try {
                d = icon.loadDrawable(ctx);
            } catch (Throwable ignored) {}
            if (d == null && sourcePkg != null && !sourcePkg.isEmpty()) {
                try {
                    Context pkgCtx = ctx.createPackageContext(sourcePkg, Context.CONTEXT_IGNORE_SECURITY);
                    d = icon.loadDrawable(pkgCtx);
                } catch (Throwable ignored) {}
            }
            if (d == null) return null;
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) return b;
            }
            int w = Math.max(1, Math.min(d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 256, 384));
            int h = Math.max(1, Math.min(d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 256, 384));
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String charSeqToString(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }
}
