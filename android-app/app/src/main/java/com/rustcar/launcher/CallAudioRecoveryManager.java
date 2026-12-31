package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Universal Post-Call Audio & DSP Recovery Engine for ALL Android Car Head Units & Android Devices
 * (API 25 / Android 7.1 -> API 36 / Android 16, pure Java 8, zero AndroidX).
 *
 * Solves the pervasive aftermarket Android car stereo bug where music becomes permanently quiet
 * (stuck ducked at ~20%) or completely silent after an incoming or outgoing phone call ends,
 * previously forcing the user to switch back to the factory launcher and reboot the head unit.
 *
 * Root causes eliminated simultaneously across ALL platforms (MediaTek / Alpha Finnix T7 2K,
 * Topway TS7/TS10/TS18, FYT/SYU, XYAuto/AC8257/AutoChips, Goodocom GOCSDK, NWD K2401/K4811,
 * Jancar JCRK01/JCAC, Microntek/HCT, QF, KSW, and Standard Android):
 *   1. Session-0 AudioEffect (DynamicsProcessing / Equalizer / BassBoost / Virtualizer) desync:
 *      cleanly releases session-0 effects the instant a call begins, then rebuilds fresh handles
 *      after AudioFlinger returns to MODE_NORMAL.
 *   2. Stuck AudioManager call routing: clears stuck Bluetooth SCO, API 31+ communication device,
 *      MODE_IN_CALL / MODE_IN_COMMUNICATION / MODE_RINGTONE -> MODE_NORMAL, STREAM_MUSIC mute,
 *      and zeroed STREAM_MUSIC volume.
 *   3. Stuck AudioFocus ducking (20% attenuation): performs a clean 150ms transient AudioFocus
 *      request + abandon jolt so Android's MediaFocusControl lifts ducking and delivers fresh
 *      AUDIOFOCUS_GAIN to Spotify / YouTube Music / SmartTube / local players / BT Music.
 *   4. Hardware Car Stereo MCU/DSP mute & source lock: restores NWD BTFeature unmute + MCU vol,
 *      Jancar IAudio unmute + IMedia A2DP, and headless A2DP channel acquire for FYT/Topway/
 *      XYAuto/GOCSDK/QF without ever launching a dialer Activity or floating call overlay!
 *   5. 6 independent call-lifecycle detectors (Telephony, HFP Client, AudioPlaybackCallback API 26+,
 *      OnModeChangedListener API 31+, SCO + OEM BT Call broadcasts, Call Notifications, and
 *      onResume/Play stuck-state self-heal) with 3-pass staged verification (+450ms/+1350ms/+2600ms).
 */
public final class CallAudioRecoveryManager {

    public interface Callback {
        boolean isLocalMediaPlaying();
        boolean isCarBtMusicPlaying();
        boolean isPhoneLinkForeground();
        boolean isNwdCarStereo();
        boolean isCarHardwareCallActive();
        boolean isCarHardwareAudioStuck(boolean expectBtMusic);
        void onCallStartedSuspendAudioEffects();
        void onCallEndedRestoreAudioEffects();
        void onCallEndedRecoverCarHardware(boolean preCallLocalMediaPlaying, boolean preCallBtMusicPlaying, boolean phoneLinkFg, int passIndex);
        void onCallEndedResumePlaybackIfStillPaused(boolean preCallLocalMediaPlaying, boolean preCallBtMusicPlaying);
        void onPostCallSyncVolume();
    }

    // Active call detector bitmask (multi-source so a single missed broadcast never strands recovery)
    private static final int SRC_TELEPHONY = 1;
    private static final int SRC_HFP_CALL = 1 << 1;
    private static final int SRC_HFP_AUDIO = 1 << 2;
    private static final int SRC_HFP_AG = 1 << 3;
    private static final int SRC_SCO = 1 << 4;
    private static final int SRC_PLAYBACK = 1 << 5;
    private static final int SRC_MODE = 1 << 6;
    private static final int SRC_OEM_BT = 1 << 7;
    private static final int SRC_NOTIF = 1 << 8;

    private static final String ACTION_HFP_CLIENT_CALL_CHANGED =
            "android.bluetooth.headsetclient.profile.action.CALL_CHANGED";
    private static final String ACTION_HFP_CLIENT_AUDIO_STATE =
            "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED";
    private static final String ACTION_HFP_CLIENT_AG_EVENT =
            "android.bluetooth.headsetclient.profile.action.AG_EVENT";

    private static final String[] CALL_LIFECYCLE_ACTIONS = {
            TelephonyManager.ACTION_PHONE_STATE_CHANGED,
            AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED,
            ACTION_HFP_CLIENT_CALL_CHANGED,
            ACTION_HFP_CLIENT_AUDIO_STATE,
            ACTION_HFP_CLIENT_AG_EVENT,
            // NWD (K2401 / K4811 / K2501 / K2001) BT Call start & hangup
            "com.bt.ACTION_BT_INCOMING_NUMBER",
            "com.bt.ACTION_BT_OUTGOING_NUMBER",
            "com.bt.ACTION_BT_INCOMING_CALL",
            "com.bt.ACTION_BT_OUTGOING_CALL",
            "com.bt.ACTION_BT_BEGIN_CALL_ONLINE",
            "com.bt.ACTION_BT_END_CALL",
            "com.bt.ACTION_BT_HANGUP",
            "com.bt.ACTION_BT_CALL_END",
            "com.bt.ACTION_BT_CALL_IDLE",
            "com.bt.ACTION_BT_CALL_OFF",
            "com.bt.ACTION_CALL_END",
            "com.bt.ACTION_HANGUP",
            "com.bt.ACTION_CALL_STATE_CHANGE",
            "com.bt.ACTION_BT_CALL_STATE_CHANGE",
            "com.bt.ACTION_BT_HFP_RELEASE",
            "com.bt.ACTION_HFP_RELEASE",
            "com.bt.ACTION_SOUND_CHANNEL_CHANGE",
            "com.nwd.ACTION_BT_VOICE_AT_CAR",
            "com.nwd.ACTION_BT_VOICE_AT_PHONE",
            "com.nwd.ACTION_HFP_STATE_SINK",
            // FYT / SYU
            "com.syu.bt.call",
            "com.syu.bt.phone",
            "com.fyt.bt.call",
            // Topway TS / TW
            "com.ts.bt.call",
            "com.ts.bt.ACTION_CALL_STATE",
            "com.ts.bt.ACTION_CALL_END",
            "com.tw.bt.call",
            // XYAuto / AutoChips / Goodocom GOCSDK (Alpha Finnix T7 2K & MTK head units)
            "com.xyauto.bt.call",
            "com.xyauto.bt.hfp.state",
            "com.autochips.bluetooth.hf.BluetoothHfUtility.action.callStateChange",
            "com.goodocom.gocsdk.ACTION_HFP_STATUS",
            "com.goodocom.gocsdk.ACTION_CALL_STATE",
            "com.goodocom.gocsdk.ACTION_HANGUP",
            "com.goodocom.gocsdk.ACTION_CALL_END",
            // Jancar / Microntek / HCT / QF / CarBT / HZBHD
            "com.jancar.bt.call",
            "com.jancar.action.BT_CALL_STATE",
            "com.microntek.bt.report",
            "com.hct.bt.call",
            "com.qf.bt.call",
            "com.car.bt.call",
            "com.hzbhd.bt.call"
    };

    private static final long PASS1_DELAY_MS = 550L;
    private static final long PASS2_DELAY_MS = 1550L;
    private static final long PASS3_DELAY_MS = 3100L;
    private static final long FOCUS_JOLT_HOLD_MS = 150L;
    private static final long LEGACY_MODE_POLL_MS = 1500L;
    private static final long CALL_STALE_EXPIRY_MS = 180_000L; // 3 min fallback guard for missed OEM end events
    private static final long RECENT_CALL_PLAY_GUARD_MS = 30_000L;

    private final Context appCtx;
    private final AudioManager audioManager;
    private final ExecutorService bgExec;
    private final Handler mainHandler;
    private final Callback callback;

    private volatile boolean started = false;
    private volatile boolean destroyed = false;
    private volatile boolean receiverRegistered = false;
    private volatile Object api26PlaybackCallback;
    private volatile Object api31ModeListener;
    private volatile int lastPolledAudioMode = AudioManager.MODE_NORMAL;
    private volatile boolean lastPolledHwCallActive = false;
    private volatile long lastCallEndedElapsedMs = 0L;

    // Lightweight mode & hardware-call transition watcher (API 25-30 AudioManager mode + ALL APIs Car Stereo
    // hardware BT call state such as NWD K4811 BC03 UART BTFeature.getCallState(), zero CPU when screen OFF!)
    private final Runnable legacyModePollRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !started || audioManager == null) return;
            boolean needModePoll = (Build.VERSION.SDK_INT < 31);
            boolean needHwCallPoll = EditionConfig.IS_CAR_STEREO;
            if (!needModePoll && !needHwCallPoll) return;
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm == null || pm.isInteractive()) {
                    if (needModePoll) {
                        int mode = audioManager.getMode();
                        if (mode != lastPolledAudioMode) {
                            lastPolledAudioMode = mode;
                            onAudioModeChanged(mode);
                        }
                    }
                    if (needHwCallPoll && callback.isNwdCarStereo()) {
                        bgExec.execute(() -> {
                            if (destroyed || !started) return;
                            boolean hwCall = false;
                            try { hwCall = callback.isCarHardwareCallActive(); } catch (Throwable ignored) {}
                            if (hwCall != lastPolledHwCallActive) {
                                lastPolledHwCallActive = hwCall;
                                if (hwCall) {
                                    markCallSourceActive(SRC_OEM_BT);
                                } else {
                                    markCallSourceEnded(SRC_OEM_BT, true);
                                }
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {}
            if (!destroyed && started) {
                mainHandler.removeCallbacks(this);
                mainHandler.postDelayed(this, LEGACY_MODE_POLL_MS);
            }
        }
    };

    // Protected by stateLock
    private final Object stateLock = new Object();
    private int activeCallMask = 0;
    private long lastCallActiveElapsedMs = 0L;
    private boolean callSessionOpen = false;
    private boolean preCallMusicWasActive = false;
    private boolean preCallLocalMediaPlaying = false;
    private boolean preCallBtMusicPlaying = false;
    private boolean preCallWasStreamMuted = false;
    private int preCallMusicVol = -1;
    private int recoverySeq = 0;
    private long lastJoltElapsedMs = 0L;

    private final AudioManager.OnAudioFocusChangeListener dummyFocusListener = focusChange -> {};

    private final BroadcastReceiver callReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (destroyed || intent == null || intent.getAction() == null) return;
            handleCallBroadcast(intent);
        }
    };

    public CallAudioRecoveryManager(
            Context context,
            AudioManager audioManager,
            ExecutorService bgExec,
            Handler mainHandler,
            Callback callback) {
        this.appCtx = context.getApplicationContext();
        this.audioManager = audioManager;
        this.bgExec = bgExec;
        this.mainHandler = mainHandler;
        this.callback = callback;
    }

    public void start() {
        if (started) return;
        destroyed = false;
        started = true;
        registerCallReceiver();
        if (Build.VERSION.SDK_INT >= 26 && audioManager != null) {
            api26PlaybackCallback = Api26AudioHelper.registerPlaybackCallback(
                    audioManager, mainHandler, this::onPlaybackCallAudioChanged);
        }
        if (Build.VERSION.SDK_INT >= 31 && audioManager != null) {
            api31ModeListener = Api31AudioHelper.registerModeListener(
                    audioManager, bgExec, this::onAudioModeChanged);
        }
        if (audioManager != null && (Build.VERSION.SDK_INT < 31 || EditionConfig.IS_CAR_STEREO)) {
            try { lastPolledAudioMode = audioManager.getMode(); } catch (Throwable ignored) {}
            mainHandler.removeCallbacks(legacyModePollRunnable);
            mainHandler.postDelayed(legacyModePollRunnable, LEGACY_MODE_POLL_MS);
        }
    }

    public void destroy() {
        destroyed = true;
        started = false;
        mainHandler.removeCallbacks(legacyModePollRunnable);
        synchronized (stateLock) {
            recoverySeq++;
            activeCallMask = 0;
            callSessionOpen = false;
        }
        unregisterCallReceiver();
        if (Build.VERSION.SDK_INT >= 26 && audioManager != null && api26PlaybackCallback != null) {
            Api26AudioHelper.unregisterPlaybackCallback(audioManager, api26PlaybackCallback);
            api26PlaybackCallback = null;
        }
        if (Build.VERSION.SDK_INT >= 31 && audioManager != null && api31ModeListener != null) {
            Api31AudioHelper.unregisterModeListener(audioManager, api31ModeListener);
            api31ModeListener = null;
        }
    }

    /** Called by CarNotificationListener when a CATEGORY_CALL notification posts or clears. */
    public void onCallNotifStateChanged(boolean callNotifActive) {
        if (destroyed) return;
        if (callNotifActive) {
            markCallSourceActive(SRC_NOTIF);
        } else {
            markCallSourceEnded(SRC_NOTIF);
        }
    }

    /**
     * Called when DriveOS Home resumes: catches closed-source OEM BT dialers that terminated a call
     * and returned to DriveOS without emitting any call-end broadcast, leaving AudioManager stuck
     * in MODE_IN_CALL / MODE_IN_COMMUNICATION / SCO ON / STREAM_MUSIC muted!
     */
    public void onLauncherResumed(final boolean phoneLinkFg) {
        if (destroyed || audioManager == null) return;
        bgExec.execute(() -> {
            if (destroyed || isLiveTelephonyCallActive() || isHardwareCallActiveSafe()) return;
            boolean stuckAudio = isAudioManagerStuckInCallOrMuted()
                    || isCarHardwareAudioStuckSafe(callback.isCarBtMusicPlaying());
            boolean inCallAudioModeOrSco = false;
            try {
                inCallAudioModeOrSco = isCallAudioMode(audioManager.getMode()) || audioManager.isBluetoothScoOn();
            } catch (Throwable ignored) {}

            boolean pendingSession = false;
            synchronized (stateLock) {
                long age = SystemClock.elapsedRealtime() - lastCallActiveElapsedMs;
                boolean hardCallAlive = (activeCallMask & (SRC_TELEPHONY | SRC_HFP_CALL | SRC_HFP_AUDIO
                        | SRC_PLAYBACK | SRC_NOTIF)) != 0;
                // Protect an active OEM BT call while user glances at Home/Maps:
                // ONLY treat OEM BT call as finished on resume if Android audio mode & SCO already normalized
                // AND hardware BT call state is idle OR call tracking expired!
                if (callSessionOpen && !hardCallAlive) {
                    boolean oemCallStillLive = (activeCallMask & SRC_OEM_BT) != 0
                            && inCallAudioModeOrSco
                            && age < CALL_STALE_EXPIRY_MS;
                    if (!oemCallStillLive) {
                        activeCallMask = 0;
                        pendingSession = true;
                    }
                }
            }
            if (pendingSession || (stuckAudio && !isAnyKnownCallSourceActive())) {
                schedulePostCallRecovery(phoneLinkFg);
            }
        });
    }

    /**
     * Called right when user taps Play on DriveOS Media Player: if the head unit's audio path or
     * K4811 hardware speaker amp/DSP is stuck muted/asleep after a call, heals it immediately!
     */
    public void ensureAudioPathHealthyBeforePlay(final boolean phoneLinkFg) {
        if (destroyed || audioManager == null) return;
        bgExec.execute(() -> {
            if (destroyed || isAnyRealCallStillActive()) return;
            boolean needEqRestore;
            synchronized (stateLock) {
                needEqRestore = callSessionOpen && (activeCallMask & (SRC_TELEPHONY | SRC_HFP_CALL | SRC_PLAYBACK | SRC_NOTIF)) == 0;
                if (needEqRestore) {
                    activeCallMask = 0;
                    callSessionOpen = false;
                }
            }
            boolean localPlaying = callback.isLocalMediaPlaying();
            boolean btPlaying = callback.isCarBtMusicPlaying();
            boolean recentCallOnNwd = callback.isNwdCarStereo()
                    && lastCallEndedElapsedMs > 0L
                    && (SystemClock.elapsedRealtime() - lastCallEndedElapsedMs) < RECENT_CALL_PLAY_GUARD_MS;
            if (needEqRestore
                    || isAudioManagerStuckInCallOrMuted()
                    || isCarHardwareAudioStuckSafe(btPlaying)
                    || recentCallOnNwd) {
                runAndroidAudioUnblockPass(true, phoneLinkFg, localPlaying, btPlaying, 1);
                mainHandler.post(callback::onCallEndedRestoreAudioEffects);
            }
        });
    }

    public boolean isCallCurrentlyActive() {
        synchronized (stateLock) {
            return callSessionOpen && activeCallMask != 0;
        }
    }

    // -------------------------------------------------------------------------
    // Signal Ingestion (6 Parallel Call Detectors)
    // -------------------------------------------------------------------------

    private void onPlaybackCallAudioChanged(boolean hasVoiceOrRingPlayback) {
        if (destroyed) return;
        if (hasVoiceOrRingPlayback) {
            markCallSourceActive(SRC_PLAYBACK);
        } else {
            markCallSourceEnded(SRC_PLAYBACK);
        }
    }

    private void onAudioModeChanged(int mode) {
        if (destroyed) return;
        if (isCallAudioMode(mode)) {
            markCallSourceActive(SRC_MODE);
        } else if (mode == AudioManager.MODE_NORMAL) {
            markCallSourceEnded(SRC_MODE);
        }
    }

    private void handleCallBroadcast(Intent intent) {
        String act = intent.getAction();
        if (act == null) return;

        // 1. Standard Android Telephony
        if (TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(act)) {
            String st = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
            if (TelephonyManager.EXTRA_STATE_RINGING.equals(st)
                    || TelephonyManager.EXTRA_STATE_OFFHOOK.equals(st)) {
                markCallSourceActive(SRC_TELEPHONY);
            } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(st)) {
                markCallSourceEnded(SRC_TELEPHONY);
            }
            return;
        }

        // 2. Universal Bluetooth SCO Audio link
        if (AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED.equals(act)) {
            int st = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1);
            if (st == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                markCallSourceActive(SRC_SCO);
            } else if (st == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                markCallSourceEnded(SRC_SCO);
            }
            return;
        }

        // 3. Official Android Car HFP Client (HEADSET_CLIENT = 16)
        if (ACTION_HFP_CLIENT_CALL_CHANGED.equals(act)) {
            try {
                Object callObj = intent.getParcelableExtra("android.bluetooth.headsetclient.extra.CALL");
                if (callObj != null) {
                    Method getState = callObj.getClass().getMethod("getState");
                    Object res = getState.invoke(callObj);
                    if (res instanceof Integer) {
                        int st = (Integer) res;
                        // 0=ACTIVE, 1=HELD, 2=DIALING, 3=ALERTING, 4=INCOMING, 5=WAITING; 7=TERMINATED
                        if (st >= 0 && st <= 5) {
                            markCallSourceActive(SRC_HFP_CALL);
                        } else if (st == 7) {
                            markCallSourceEnded(SRC_HFP_CALL, true);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return;
        }

        if (ACTION_HFP_CLIENT_AUDIO_STATE.equals(act)) {
            int st = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1);
            if (st == 2) { // STATE_AUDIO_CONNECTED
                markCallSourceActive(SRC_HFP_AUDIO);
            } else if (st == 0) { // STATE_AUDIO_DISCONNECTED
                markCallSourceEnded(SRC_HFP_AUDIO);
            }
            return;
        }

        if (ACTION_HFP_CLIENT_AG_EVENT.equals(act)) {
            int call = intent.getIntExtra("android.bluetooth.headsetclient.extra.CALL", -1);
            int setup = intent.getIntExtra("android.bluetooth.headsetclient.extra.CALLSETUP", -1);
            int held = intent.getIntExtra("android.bluetooth.headsetclient.extra.CALLHELD", -1);
            if (call > 0 || setup > 0 || held > 0) {
                markCallSourceActive(SRC_HFP_AG);
            } else if (call == 0 || setup == 0) {
                markCallSourceEnded(SRC_HFP_AG);
            }
            return;
        }

        // 4. Explicit NWD / Goodocom / Topway Call-Start & Call-End actions
        if ("com.bt.ACTION_BT_INCOMING_NUMBER".equals(act)
                || "com.bt.ACTION_BT_OUTGOING_NUMBER".equals(act)
                || "com.bt.ACTION_BT_INCOMING_CALL".equals(act)
                || "com.bt.ACTION_BT_OUTGOING_CALL".equals(act)
                || "com.bt.ACTION_BT_BEGIN_CALL_ONLINE".equals(act)) {
            markCallSourceActive(SRC_OEM_BT);
            return;
        }
        if ("com.bt.ACTION_BT_END_CALL".equals(act)
                || "com.bt.ACTION_BT_HANGUP".equals(act)
                || "com.bt.ACTION_BT_CALL_END".equals(act)
                || "com.bt.ACTION_BT_CALL_IDLE".equals(act)
                || "com.bt.ACTION_BT_CALL_OFF".equals(act)
                || "com.bt.ACTION_CALL_END".equals(act)
                || "com.bt.ACTION_HANGUP".equals(act)
                || "com.ts.bt.ACTION_CALL_END".equals(act)
                || "com.goodocom.gocsdk.ACTION_HANGUP".equals(act)
                || "com.goodocom.gocsdk.ACTION_CALL_END".equals(act)) {
            markCallSourceEnded(SRC_OEM_BT, true);
            return;
        }
        if ("com.bt.ACTION_BT_HFP_RELEASE".equals(act) || "com.bt.ACTION_HFP_RELEASE".equals(act)) {
            // If BT disconnected mid-call, cleanly terminate call tracking and recover speaker audio
            markCallSourceEnded(SRC_OEM_BT, false);
            return;
        }
        if ("com.nwd.ACTION_BT_VOICE_AT_CAR".equals(act)
                || "com.nwd.ACTION_BT_VOICE_AT_PHONE".equals(act)
                || "com.bt.ACTION_SOUND_CHANNEL_CHANGE".equals(act)) {
            // Voice-channel handoff during an active NWD call ensures callSessionOpen is tracked (off UI thread)
            bgExec.execute(() -> {
                if (!destroyed && isHardwareCallActiveSafe()) {
                    markCallSourceActive(SRC_OEM_BT);
                }
            });
            return;
        }

        // 5. Generic OEM BT Call / HFP State broadcasts (FYT/SYU, Topway, XYAuto, AutoChips, GOCSDK, Jancar, MTC, QF)
        Bundle ex = intent.getExtras();
        if (ex == null) return;
        String lowAct = act.toLowerCase(Locale.US);

        // Goodocom GOCSDK HFP status uses 0..3 = idle/connected-no-call, 4=outgoing, 5=incoming, 6=talking
        if ("com.goodocom.gocsdk.ACTION_HFP_STATUS".equals(act)) {
            int st = firstInt(ex, -1, "status", "hfp_status", "state", "extra_state");
            if (st == 4 || st == 5 || st == 6) {
                markCallSourceActive(SRC_OEM_BT);
            } else if (st >= 0 && st <= 3) {
                markCallSourceEnded(SRC_OEM_BT);
            }
            return;
        }

        // Microntek bt.report uses connect_state / call_state
        if ("com.microntek.bt.report".equals(act)) {
            int cs = firstInt(ex, -1, "call_state", "phone_state", "bt_call_state");
            if (cs >= 1 && cs <= 6) {
                markCallSourceActive(SRC_OEM_BT);
            } else if (cs == 0) {
                markCallSourceEnded(SRC_OEM_BT);
            }
            return;
        }

        // All other OEM call-state broadcasts (call_state / phone_state / state / status / extra_call_state)
        int cs = firstInt(ex, -1,
                "call_state", "extra_call_state", "bt_call_state", "phone_state", "hfp_call_state",
                "state", "status", "extra_state");
        if (cs >= 0) {
            // Note: on AutoChips / XYAuto / Topway / FYT / Jancar / QF:
            //   0 = IDLE/HANGUP (or 1..3 on HFP state = connected no call when action is hfp.state!)
            boolean isHfpGeneric = lowAct.contains("hfp");
            if (isHfpGeneric) {
                if (cs == 4 || cs == 5 || cs == 6) {
                    markCallSourceActive(SRC_OEM_BT);
                } else if (cs >= 0 && cs <= 3) {
                    markCallSourceEnded(SRC_OEM_BT);
                }
            } else {
                if (cs >= 1 && cs <= 6) {
                    markCallSourceActive(SRC_OEM_BT);
                } else if (cs == 0 || cs == 7) {
                    markCallSourceEnded(SRC_OEM_BT);
                }
            }
            return;
        }

        String sVal = firstString(ex, "call_state", "phone_state", "state", "event").toLowerCase(Locale.US);
        if (!sVal.isEmpty()) {
            if (sVal.contains("ring") || sVal.contains("offhook") || sVal.contains("dial")
                    || sVal.contains("talk") || sVal.contains("incom") || sVal.contains("outgo")
                    || sVal.contains("active")) {
                markCallSourceActive(SRC_OEM_BT);
            } else if (sVal.contains("idle") || sVal.contains("hang") || sVal.contains("end")
                    || sVal.contains("term") || sVal.contains("finish") || sVal.contains("none")) {
                markCallSourceEnded(SRC_OEM_BT);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Call Session State Machine
    // -------------------------------------------------------------------------

    private void markCallSourceActive(int sourceBit) {
        boolean newlyEnteredCall = false;
        synchronized (stateLock) {
            boolean wasOpen = callSessionOpen;
            activeCallMask |= sourceBit;
            lastCallActiveElapsedMs = SystemClock.elapsedRealtime();
            // Cancel any in-flight recovery pass immediately when a new call arrives!
            recoverySeq++;
            if (!wasOpen) {
                callSessionOpen = true;
                newlyEnteredCall = true;
                snapshotPreCallStateLocked();
            }
        }
        if (newlyEnteredCall) {
            // Suspend session-0 AudioEffects (DynamicsProcessing / Equalizer / BassBoost / Virtualizer)
            // BEFORE Android switches AudioFlinger into HFP/VOICE_CALL routing!
            mainHandler.post(callback::onCallStartedSuspendAudioEffects);
        }
    }

    private void markCallSourceEnded(int sourceBit) {
        markCallSourceEnded(sourceBit, false);
    }

    private void markCallSourceEnded(int sourceBit, boolean explicitCallEndEvent) {
        boolean shouldRecover = false;
        boolean checkHwStuckAsync = false;
        synchronized (stateLock) {
            boolean wasBitSet = (activeCallMask & sourceBit) != 0;
            activeCallMask &= ~sourceBit;

            // Authoritative end signals (Telephony IDLE, HFP TERMINATED, OEM HANGUP) also clear
            // paired secondary flags (e.g. stuck SRC_MODE / SRC_SCO!) so recovery ALWAYS runs!
            if (sourceBit == SRC_TELEPHONY || sourceBit == SRC_HFP_CALL || sourceBit == SRC_OEM_BT) {
                activeCallMask &= ~(SRC_MODE | SRC_SCO | SRC_HFP_AUDIO | SRC_HFP_AG);
            }

            if (callSessionOpen && activeCallMask == 0) {
                shouldRecover = true;
            } else if (!callSessionOpen && wasBitSet) {
                shouldRecover = true;
            } else if (!callSessionOpen && explicitCallEndEvent && EditionConfig.IS_CAR_STEREO) {
                // Explicit one-shot hangup (e.g. NWD ACTION_BT_END_CALL) ALWAYS runs hardware recovery on Car Stereo
                // even if call-start broadcast was missed (because AudioManager mode stays MODE_NORMAL on NWD K4811!)
                shouldRecover = true;
            } else if (!callSessionOpen
                    && (sourceBit == SRC_TELEPHONY || sourceBit == SRC_HFP_CALL || sourceBit == SRC_OEM_BT)) {
                if (isAudioManagerStuckInCallOrMuted()) {
                    shouldRecover = true;
                } else if (EditionConfig.IS_CAR_STEREO) {
                    checkHwStuckAsync = true;
                }
            }
        }
        if (shouldRecover) {
            lastCallEndedElapsedMs = SystemClock.elapsedRealtime();
            schedulePostCallRecovery(callback.isPhoneLinkForeground());
        } else if (checkHwStuckAsync) {
            bgExec.execute(() -> {
                if (destroyed || isAnyRealCallStillActive()) return;
                if (isCarHardwareAudioStuckSafe(callback.isCarBtMusicPlaying())) {
                    lastCallEndedElapsedMs = SystemClock.elapsedRealtime();
                    schedulePostCallRecovery(callback.isPhoneLinkForeground());
                }
            });
        }
    }

    private void snapshotPreCallStateLocked() {
        preCallLocalMediaPlaying = callback.isLocalMediaPlaying();
        preCallBtMusicPlaying = callback.isCarBtMusicPlaying();
        boolean amActive = false;
        preCallWasStreamMuted = false;
        preCallMusicVol = -1;
        if (audioManager != null) {
            try {
                amActive = audioManager.isMusicActive();
                preCallWasStreamMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC);
                int v = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (v > 0) preCallMusicVol = v;
            } catch (Throwable ignored) {}
        }
        preCallMusicWasActive = preCallLocalMediaPlaying || preCallBtMusicPlaying || amActive;
    }

    // -------------------------------------------------------------------------
    // 3-Pass Staged Post-Call Audio Recovery Pipeline
    // -------------------------------------------------------------------------

    private void schedulePostCallRecovery(final boolean phoneLinkFg) {
        final int seq;
        final boolean wasPlaying;
        final boolean wasLocalPlaying;
        final boolean wasBtPlaying;
        synchronized (stateLock) {
            seq = ++recoverySeq;
            wasPlaying = preCallMusicWasActive;
            wasLocalPlaying = preCallLocalMediaPlaying;
            wasBtPlaying = preCallBtMusicPlaying;
            callSessionOpen = false;
        }

        // Pass 1 (+550ms): Clear stuck SCO / AudioMode / Mute + Hardware MCU/Amp/DSP restore + Focus jolt
        mainHandler.postDelayed(() -> {
            if (destroyed || !isSeqCurrent(seq)) return;
            bgExec.execute(() -> {
                if (destroyed || !isSeqCurrent(seq) || isAnyRealCallStillActive()) return;
                runAndroidAudioUnblockPass(true, phoneLinkFg, wasLocalPlaying, wasBtPlaying, 1);
            });
        }, PASS1_DELAY_MS);

        // Pass 2 (+1550ms): Re-verify mode/mute, ALWAYS re-assert Car Stereo MCU/Amp/DSP after slow HFP teardown
        // (crucial on NWD K4811 where MCU teardown finishes at 700-1400ms while AudioManager stays MODE_NORMAL!),
        // rebuild clean session-0 EQ, and resume music if it was playing.
        mainHandler.postDelayed(() -> {
            if (destroyed || !isSeqCurrent(seq)) return;
            bgExec.execute(() -> {
                if (destroyed || !isSeqCurrent(seq) || isAnyRealCallStillActive()) return;
                if (isAudioManagerStuckInCallOrMuted() || isCarHardwareAudioStuckSafe(wasBtPlaying)) {
                    runAndroidAudioUnblockPass(true, phoneLinkFg, wasLocalPlaying, wasBtPlaying, 2);
                } else if (EditionConfig.IS_CAR_STEREO) {
                    try {
                        callback.onCallEndedRecoverCarHardware(wasLocalPlaying, wasBtPlaying, phoneLinkFg, 2);
                    } catch (Throwable ignored) {}
                }
                mainHandler.post(() -> {
                    if (destroyed || !isSeqCurrent(seq)) return;
                    callback.onCallEndedRestoreAudioEffects();
                    if (wasPlaying && audioManager != null) {
                        boolean alreadyPlaying = false;
                        try { alreadyPlaying = audioManager.isMusicActive(); } catch (Throwable ignored) {}
                        if (!alreadyPlaying && !callback.isLocalMediaPlaying()) {
                            callback.onCallEndedResumePlaybackIfStillPaused(wasLocalPlaying, wasBtPlaying);
                        }
                    }
                    callback.onPostCallSyncVolume();
                });
            });
        }, PASS2_DELAY_MS);

        // Pass 3 (+3100ms): Final safety verification for slow OEM MCUs / K4811 AK7604 DSP post-call settle
        mainHandler.postDelayed(() -> {
            if (destroyed || !isSeqCurrent(seq)) return;
            bgExec.execute(() -> {
                if (destroyed || !isSeqCurrent(seq) || isAnyRealCallStillActive()) return;
                boolean stuck = isAudioManagerStuckInCallOrMuted() || isCarHardwareAudioStuckSafe(wasBtPlaying);
                if (stuck) {
                    runAndroidAudioUnblockPass(true, phoneLinkFg, wasLocalPlaying, wasBtPlaying, 3);
                    mainHandler.post(() -> {
                        if (!destroyed && isSeqCurrent(seq)) {
                            callback.onCallEndedRestoreAudioEffects();
                            callback.onPostCallSyncVolume();
                        }
                    });
                } else {
                    if (callback.isNwdCarStereo()) {
                        try {
                            callback.onCallEndedRecoverCarHardware(wasLocalPlaying, wasBtPlaying, phoneLinkFg, 3);
                        } catch (Throwable ignored) {}
                    }
                    mainHandler.post(() -> {
                        if (!destroyed && isSeqCurrent(seq)) {
                            callback.onPostCallSyncVolume();
                        }
                    });
                }
            });
        }, PASS3_DELAY_MS);
    }

    private void runAndroidAudioUnblockPass(
            boolean doFocusJolt,
            boolean phoneLinkFg,
            boolean preCallLocalPlaying,
            boolean preCallBtPlaying,
            int passIndex) {
        if (audioManager == null) return;
        final boolean userPreMuted;
        final int savedVol;
        synchronized (stateLock) {
            userPreMuted = preCallWasStreamMuted;
            savedVol = preCallMusicVol;
        }
        final boolean isNwd = callback.isNwdCarStereo();

        // 1. Tear down stuck Bluetooth SCO narrowband voice pipe & stuck speakerphone mono routing
        try {
            if (audioManager.isBluetoothScoOn()) {
                audioManager.stopBluetoothSco();
                audioManager.setBluetoothScoOn(false);
            }
            if (Build.VERSION.SDK_INT < 31 && audioManager.isSpeakerphoneOn()) {
                audioManager.setSpeakerphoneOn(false);
            }
        } catch (Throwable ignored) {}

        // 2. Clear stuck API 31+ communication device when mode or SCO was pinned
        try {
            int curMode = audioManager.getMode();
            if (Build.VERSION.SDK_INT >= 31 && isCallAudioMode(curMode)) {
                Api31AudioHelper.clearCommunicationDevice(audioManager);
            }
        } catch (Throwable ignored) {}

        // 3. Reset AudioManager routing mode back from MODE_IN_CALL / MODE_IN_COMMUNICATION / MODE_RINGTONE -> MODE_NORMAL
        try {
            if (audioManager.getMode() != AudioManager.MODE_NORMAL) {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Throwable ignored) {}

        // 4. Unmute STREAM_MUSIC & clear stuck mic mute (respecting pre-call user mute)
        try {
            if (!userPreMuted && audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            }
            if (audioManager.isMicrophoneMute()) {
                audioManager.setMicrophoneMute(false);
            }
        } catch (Throwable ignored) {}

        // 5. Restore STREAM_MUSIC volume if an OEM call-duck bug zeroed or severely attenuated it
        //    (On NWD K4811, STREAM_MUSIC must stay at its pre-call ceiling because MCU controls master volume!)
        try {
            if (!userPreMuted && savedVol > 0 && !audioManager.isVolumeFixed()) {
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                boolean severelyDucked = (cur == 0)
                        || (isNwd && cur < savedVol)
                        || (EditionConfig.IS_CAR_STEREO && cur < savedVol && cur <= Math.max(2, savedVol / 3));
                if (severelyDucked) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, savedVol), 0);
                }
            }
        } catch (Throwable ignored) {}

        // 6. Transient AudioFocus Jolt (150ms request -> abandon) lifts stuck 20% ducking for local Android players.
        //    CRITICAL NWD K4811 RULE: NwdAudioService intercepts non-NWD requestAudioFocus() and fires ACTION_A2DP_MUTE!
        //    Therefore SKIP focus jolt on NWD when BT Music (not local Spotify/YT) was active, and ALWAYS run hardware
        //    recovery AFTER focus jolt so NwdAudioService can never re-mute our speakers!
        if (doFocusJolt && (!isNwd || preCallLocalPlaying)) {
            performAudioFocusDuckReleaseJolt();
        }

        // 7. Hardware Car Stereo MCU / Power Amp / DSP audio unmute & channel restore (NWD K4811 / Jancar / FYT / Topway / XYAuto / GOCSDK / QF)
        try {
            callback.onCallEndedRecoverCarHardware(preCallLocalPlaying, preCallBtPlaying, phoneLinkFg, passIndex);
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void performAudioFocusDuckReleaseJolt() {
        if (audioManager == null) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (stateLock) {
            if ((now - lastJoltElapsedMs) < 700L) return;
            lastJoltElapsedMs = now;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                final Object reqObj = Api26AudioHelper.requestTransientMediaFocus(audioManager, dummyFocusListener);
                if (reqObj != null) {
                    mainHandler.postDelayed(() -> {
                        if (audioManager != null) {
                            Api26AudioHelper.abandonFocusRequest(audioManager, reqObj);
                        }
                    }, FOCUS_JOLT_HOLD_MS);
                }
            } else {
                int res = audioManager.requestAudioFocus(
                        dummyFocusListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    mainHandler.postDelayed(() -> {
                        try {
                            audioManager.abandonAudioFocus(dummyFocusListener);
                        } catch (Throwable ignored) {}
                    }, FOCUS_JOLT_HOLD_MS);
                }
            }
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Safety Guards (NEVER interrupt an active call!)
    // -------------------------------------------------------------------------

    private boolean isSeqCurrent(int seq) {
        synchronized (stateLock) {
            return recoverySeq == seq;
        }
    }

    private boolean isAnyKnownCallSourceActive() {
        synchronized (stateLock) {
            return (activeCallMask & (SRC_TELEPHONY | SRC_HFP_CALL | SRC_HFP_AUDIO
                    | SRC_HFP_AG | SRC_PLAYBACK | SRC_NOTIF | SRC_OEM_BT)) != 0;
        }
    }

    private boolean isAnyRealCallStillActive() {
        if (isLiveTelephonyCallActive() || isHardwareCallActiveSafe()) return true;
        synchronized (stateLock) {
            // Only hard real-call signals block recovery (NOT stale SRC_MODE / SRC_SCO which we are healing!)
            return (activeCallMask & (SRC_TELEPHONY | SRC_HFP_CALL | SRC_PLAYBACK | SRC_NOTIF)) != 0;
        }
    }

    private boolean isHardwareCallActiveSafe() {
        try {
            return callback.isCarHardwareCallActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isCarHardwareAudioStuckSafe(boolean expectBtMusic) {
        try {
            return callback.isCarHardwareAudioStuck(expectBtMusic);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private boolean isLiveTelephonyCallActive() {
        try {
            if (Build.VERSION.SDK_INT >= 23
                    && appCtx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            TelephonyManager tm = (TelephonyManager) appCtx.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return false;
            int st = tm.getCallState();
            return st == TelephonyManager.CALL_STATE_RINGING || st == TelephonyManager.CALL_STATE_OFFHOOK;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isAudioManagerStuckInCallOrMuted() {
        if (audioManager == null) return false;
        try {
            if (isCallAudioMode(audioManager.getMode())) return true;
            if (audioManager.isBluetoothScoOn()) return true;
            synchronized (stateLock) {
                if (!preCallWasStreamMuted && audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isCallAudioMode(int mode) {
        return mode == AudioManager.MODE_RINGTONE
                || mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    private void registerCallReceiver() {
        if (receiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            for (String act : CALL_LIFECYCLE_ACTIONS) {
                f.addAction(act);
            }
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(callReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(callReceiver, f);
            }
            receiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterCallReceiver() {
        if (!receiverRegistered) return;
        try {
            appCtx.unregisterReceiver(callReceiver);
        } catch (Throwable ignored) {}
        receiverRegistered = false;
    }

    private static int firstInt(Bundle b, int fallback, String... keys) {
        for (String k : keys) {
            if (!b.containsKey(k)) continue;
            Object o = b.get(k);
            if (o instanceof Number) return ((Number) o).intValue();
            if (o != null) {
                try { return Integer.parseInt(o.toString().trim()); } catch (Throwable ignored) {}
            }
        }
        return fallback;
    }

    private static String firstString(Bundle b, String... keys) {
        for (String k : keys) {
            if (!b.containsKey(k)) continue;
            Object o = b.get(k);
            if (o != null) {
                String s = o.toString().trim();
                if (!s.isEmpty()) return s;
            }
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // Isolated API 26+ & API 31+ Helpers (100% safe on Android 7.1 / API 25 ART)
    // -------------------------------------------------------------------------

    @TargetApi(26)
    private static final class Api26AudioHelper {
        interface PlaybackStateConsumer {
            void onCallPlaybackChanged(boolean active);
        }

        static Object registerPlaybackCallback(
                AudioManager am,
                Handler handler,
                final PlaybackStateConsumer consumer) {
            try {
                AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
                    private boolean lastActive = false;

                    @Override
                    public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                        boolean active = false;
                        if (configs != null) {
                            for (AudioPlaybackConfiguration cfg : configs) {
                                if (cfg == null) continue;
                                AudioAttributes aa = cfg.getAudioAttributes();
                                if (aa == null) continue;
                                int usage = aa.getUsage();
                                if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                                        || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                                        || usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE) {
                                    active = true;
                                    break;
                                }
                            }
                        }
                        if (active != lastActive) {
                            lastActive = active;
                            consumer.onCallPlaybackChanged(active);
                        }
                    }
                };
                am.registerAudioPlaybackCallback(cb, handler);
                return cb;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void unregisterPlaybackCallback(AudioManager am, Object cbObj) {
            try {
                if (cbObj instanceof AudioManager.AudioPlaybackCallback) {
                    am.unregisterAudioPlaybackCallback((AudioManager.AudioPlaybackCallback) cbObj);
                }
            } catch (Throwable ignored) {}
        }

        static Object requestTransientMediaFocus(
                AudioManager am,
                AudioManager.OnAudioFocusChangeListener listener) {
            try {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(listener)
                        .build();
                int res = am.requestAudioFocus(req);
                return (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) ? req : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void abandonFocusRequest(AudioManager am, Object reqObj) {
            try {
                if (reqObj instanceof AudioFocusRequest) {
                    am.abandonAudioFocusRequest((AudioFocusRequest) reqObj);
                }
            } catch (Throwable ignored) {}
        }
    }

    @TargetApi(31)
    private static final class Api31AudioHelper {
        interface ModeConsumer {
            void onModeChanged(int mode);
        }

        static Object registerModeListener(
                AudioManager am,
                ExecutorService exec,
                final ModeConsumer consumer) {
            try {
                AudioManager.OnModeChangedListener listener = consumer::onModeChanged;
                am.addOnModeChangedListener(exec, listener);
                return listener;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void unregisterModeListener(AudioManager am, Object listenerObj) {
            try {
                if (listenerObj instanceof AudioManager.OnModeChangedListener) {
                    am.removeOnModeChangedListener((AudioManager.OnModeChangedListener) listenerObj);
                }
            } catch (Throwable ignored) {}
        }

        static void clearCommunicationDevice(AudioManager am) {
            try {
                am.clearCommunicationDevice();
            } catch (Throwable ignored) {}
        }
    }
}
