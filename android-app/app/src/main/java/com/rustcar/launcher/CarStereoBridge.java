package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import com.bt.BTDevice;

/**
 * Universal Android Car Stereo Hardware Bridge supporting:
 *   - NWD (K2401 / K4811 / K2501 / K2001): SettingService Binder + MCU 9-byte key frame + BTFeature Binder
 *   - FYT / SYU (UIS7862 / UIS8581 / Mekede / Joying / Teyes)
 *   - Topway (TS7 / TS10 / TS18 / Forfan)
 *   - XYAuto (AC8227L / YT9216 / AutoChips / Goodocom GOCSDK)
 *   - Microntek (MTCD / MTCE / HCT), Qianfeng (QF), KSW, and AOSP Automotive / Generic Android
 *
 * Bridges:
 *   1. Real MCU + AudioManager Volume Control (zero double-stepping, live knob/SWC sync)
 *   2. Native Car Stereo Bluetooth Audio (A2DP/AVRCP ID3 + progress + Play/Pause/Prev/Next + MCU audio source claim)
 *   3. Native Car Stereo Bluetooth Phone telemetry, connected phone name & OEM call history
 */
public final class CarStereoBridge {

    public enum Platform {
        NWD,
        FYT_SYU,
        TOPWAY_TS,
        XYAUTO,
        MICRONTEK,
        QF,
        KSW,
        IMOTOR,
        GENERIC_CAR
    }

    public interface Callback {
        void onCarVolumeChanged(int volumePct);
        void onCarBtTelemetryUpdated();
        void onCarOemMediaUpdated(
                String title,
                String artist,
                String album,
                String pkg,
                boolean playing,
                long positionMs,
                long durationMs);
        void onCarOemCallUpdated(String display, String dateStr, int callType);
    }

    public static final class BtSnapshot {
        public boolean connected;
        public String deviceName = "";
        public String deviceAddress = "";
        public int batteryPct = -1;
        public int signalBars = -1;
        public BluetoothDevice device;
    }

    public static final class BtAudioSnapshot {
        public boolean available;
        public boolean playing;
        public String title = "";
        public String artist = "";
        public String album = "";
        public String deviceName = "";
        public String packageName = "";
        public long positionMs = 0L;
        public long durationMs = 0L;
        public long updateElapsedMs = 0L;
    }

    // Hidden AOSP Car Head-Unit BluetoothProfile constants (Android 7.1 -> 16)
    public static final int PROFILE_A2DP_SINK = 11;
    public static final int PROFILE_AVRCP_CONTROLLER = 12;
    public static final int PROFILE_HEADSET_CLIENT = 16;

    // NWD K2401/K4811 SettingService (MCU volume) raw AIDL constants (zero external SDK dependency)
    private static final String NWD_SETTING_PKG = "com.nwd.setting.service";
    private static final String NWD_SETTING_CLS = "com.nwd.setting.service.SettingService";
    private static final String DESC_NWD_SETTING = "com.nwd.setting.service.SettingFeature";
    private static final String DESC_NWD_AUDIO_CB = "com.nwd.setting.service.AudioSettingCallback";
    private static final int TX_NWD_SET_AUDIO_PARAM = IBinder.FIRST_CALL_TRANSACTION + 5;     // #6
    private static final int TX_NWD_GET_AUDIO_PARAM = IBinder.FIRST_CALL_TRANSACTION + 6;     // #7
    private static final int TX_NWD_REG_AUDIO_CB = IBinder.FIRST_CALL_TRANSACTION + 23;       // #24
    private static final int TX_NWD_UNREG_AUDIO_CB = IBinder.FIRST_CALL_TRANSACTION + 24;     // #25
    private static final int NWD_AUDIO_VOLUME = 14;
    private static final String NWD_SETTING_MCU_VOL = "mcu_system_volume";
    private static final String NWD_SETTING_MCU_MAX_VOL = "mcu_max_volume";
    // iMotor platform: Bluetooth player commands and media broadcasts
    private static final String IMOTOR_BT_MUSIC_PKG = "com.imotor.btmusic";
    private static final String ACTION_IMOTOR_BT_COMMAND = "com.imotor.btmusic.ACTION_MEDIA_COMMAND";
    private static final String ACTION_IMOTOR_MEDIA_UPDATE = "com.imotor.intent.MEDIA_UPDATE";
    private static final String ACTION_IMOTOR_MEDIA_INFO = "com.imotor.intent.MEDIA_INFO";
    private static final String ACTION_IMOTOR_MEDIA_STATE = "com.imotor.intent.MEDIA_PLAY_STATE";
    private static final String ACTION_IMOTOR_MEDIA_TIME = "com.imotor.intent.MEDIA_PLAY_TIME_INFO";
    private static final int IMOTOR_MEDIA_TYPE_BT = 3;
    private static final int IMOTOR_CMD_PLAY = 1;
    private static final int IMOTOR_CMD_PAUSE = 2;
    private static final int IMOTOR_CMD_NEXT = 4;
    private static final int IMOTOR_CMD_PREV = 5;

    private static final String ACTION_NWD_EMU_MCU = "com.nwd.action.EMU_RECEIVER_MCU_PROTOCAL";
    private static final String ACTION_NWD_VOL_CHANGED = "com.nwd.action.VOLUME_CHANGED";
    private static final String ACTION_NWD_APP_IN_OUT = "com.nwd.action.ACTION_APP_IN_OUT";
    private static final byte NWD_MCU_KEY_VOL_UP = 14;
    private static final byte NWD_MCU_KEY_VOL_DOWN = 15;
    private static final int NWD_APP_ID_BT_MUSIC = 15;

    // NWD K2401/K4811 Bluetooth Service (com.bt.BTFeature) raw AIDL constants
    private static final String ACTION_NWD_BT_SERVICE = "com.bt.ACTION_START_SERVICE";
    private static final String NWD_BT_PKG = "com.bt.bc03";
    private static final String NWD_BT_CLS = "com.bt.bc03.BTService";
    private static final String DESC_BT_FEATURE = "com.bt.BTFeature";
    private static final String DESC_BT_PIM_CB = "com.bt.BTPIMCallback";
    private static final String DESC_BT_SPP_CB = "com.bt.SppDataCallBack";
    private static final int TX_BT_IS_CONNECT_DEVICE = IBinder.FIRST_CALL_TRANSACTION + 5;    // #6
    private static final int TX_BT_GET_LOCAL_NAME = IBinder.FIRST_CALL_TRANSACTION + 9;       // #10
    private static final int TX_BT_GET_REMOTE_NAME = IBinder.FIRST_CALL_TRANSACTION + 15;     // #16
    private static final int TX_BT_PLAY_CONTROL = IBinder.FIRST_CALL_TRANSACTION + 22;        // #23
    private static final int TX_BT_IS_MUSIC_PLAYING = IBinder.FIRST_CALL_TRANSACTION + 23;    // #24
    private static final int TX_BT_GET_CONTACT = IBinder.FIRST_CALL_TRANSACTION + 24;         // #25
    private static final int TX_BT_GET_CALL_LOG = IBinder.FIRST_CALL_TRANSACTION + 25;        // #26
    private static final int TX_BT_GET_PAIR_RECORDS = IBinder.FIRST_CALL_TRANSACTION + 30;    // #31
    private static final int TX_BT_REG_PIM_CB = IBinder.FIRST_CALL_TRANSACTION + 32;          // #33
    private static final int TX_BT_UNREG_PIM_CB = IBinder.FIRST_CALL_TRANSACTION + 33;        // #34
    private static final int TX_BT_IS_CONNECT_HFP = IBinder.FIRST_CALL_TRANSACTION + 34;      // #35
    private static final int TX_BT_IS_CONNECT_A2DP = IBinder.FIRST_CALL_TRANSACTION + 35;     // #36
    private static final int TX_BT_GET_CONNECT_DEV = IBinder.FIRST_CALL_TRANSACTION + 37;     // #38
    private static final int TX_BT_SET_MUSIC_MUTE = IBinder.FIRST_CALL_TRANSACTION + 38;      // #39
    private static final int TX_BT_REG_SPP_CB = IBinder.FIRST_CALL_TRANSACTION + 39;          // #40
    private static final int TX_BT_UNREG_SPP_CB = IBinder.FIRST_CALL_TRANSACTION + 40;        // #41
    private static final int TX_BT_SPP_CONNECT = IBinder.FIRST_CALL_TRANSACTION + 46;         // #47
    private static final int TX_BT_IS_SPP_CONNECT = IBinder.FIRST_CALL_TRANSACTION + 49;      // #50
    private static final int TX_BT_QUERY_A2DP_ID3 = IBinder.FIRST_CALL_TRANSACTION + 59;      // #60
    private static final int NWD_BT_CMD_PLAY = 0;
    private static final int NWD_BT_CMD_PAUSE = 1;
    private static final int NWD_BT_CMD_NEXT = 2;
    private static final int NWD_BT_CMD_PREV = 3;
    private static final int NWD_BT_CMD_FORCE_PLAY = 4;

    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String ACTION_HFP_CLIENT_CONN =
            "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_HFP_CLIENT_AG =
            "android.bluetooth.headsetclient.profile.action.AG_EVENT";
    private static final String ACTION_A2DP_SINK_CONN =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_AVRCP_CTRL_TRACK =
            "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT";
    private static final String ACTION_AVRCP_CTRL_STATE =
            "android.bluetooth.avrcp-controller.profile.action.PLAYBACK_STATE_CHANGED";

    private static final String[] OEM_BT_AND_MEDIA_ACTIONS = {
            ACTION_VOLUME_CHANGED,
            ACTION_NWD_VOL_CHANGED,
            ACTION_HFP_CLIENT_CONN,
            ACTION_HFP_CLIENT_AG,
            ACTION_A2DP_SINK_CONN,
            ACTION_AVRCP_CTRL_TRACK,
            ACTION_AVRCP_CTRL_STATE,
            // NWD (K2401 / K4811 / K2501 / K2001) Bluetooth Audio & Phone broadcasts (verified BTDefine)
            "com.bt.ACTION_BT_CONNECTION_CHANGE",
            "com.bt.ACTION_BT_CONNECTING",
            "com.bt.ACTION_BT_STATE_CHANGE",
            "com.bt.ACTION_GET_PAIR_DEVICE_RECORD",
            "com.bt.ACTION_BT_DEVICE_FOUND",
            "com.bt.ACTION_SET_BT_DEVICE",
            "com.bt.ACTION_BT_NAME_CHANGE",
            "com.bt.ACTION_BT_HFP_ESTABLISHED",
            "com.bt.ACTION_BT_HFP_RELEASE",
            "com.bt.ACTION_HFP_ESTABLISHED",
            "com.bt.ACTION_HFP_RELEASE",
            "com.bt.ACTION_A2DP_ESTABLISHED",
            "com.bt.ACTION_A2DP_RELEASE",
            "com.bt.ACTION_AVRCP_ESTABLISHED",
            "com.bt.ACTION_AVRCP_RELEASE",
            "com.bt.ACTION_BT_MUSIC_CONNECTING",
            "com.bt.ACTION_BT_MUSIC_PLAY",
            "com.bt.ACTION_BT_MUSIC_PAUSE",
            "com.bt.ACTION_AVRCP_MUSIC_ID3",
            "com.bt.ACTION_BT_INCOMING_NUMBER",
            "com.bt.ACTION_BT_OUTGOING_NUMBER",
            "com.bt.ACTION_BT_INCOMING_NAME",
            "com.bt.ACTION_BT_OUTGOING_NAME",
            "com.bt.ACTION_BT_BEGIN_CALL_ONLINE",
            "com.bt.ACTION_BT_BATTERY",
            "com.bt.ACTION_BT_SIGNAL",
            "com.bt.ACTION_HFP_BATTERY",
            "com.bt.ACTION_HFP_SIGNAL",
            "com.nwd.ACTION_HFP_INFO_SINK",
            "com.nwd.ACTION_A2DP_INFO_SINK",
            "com.nwd.ACTION_HFP_STATE_SINK",
            "com.nwd.ACTION_A2DP_STATE_SINK",
            "com.nwd.ACTION_BT_SEARCH_DEVICE_SIGNAL",
            "com.nwd.ACTION_SEND_PHONEINFO_TO_CANBUS",
            "com.nwd.ACTION_BT_BATTERY",
            "com.nwd.ACTION_BT_SIGNAL",
            "com.nwd.bt.state",
            "com.nwd.bt.music",
            // FYT / SYU (UIS7862 / UIS8581 / FYT 8227L)
            "com.syu.bt.state",
            "com.syu.bt.connect",
            "com.syu.bt.info",
            "com.syu.bt.phone",
            "com.syu.bt.music",
            "com.syu.bt.battery",
            "com.syu.bt.signal",
            "com.syu.music.info",
            "com.syu.ms.bt",
            "com.syu.ms.volume",
            "com.fyt.bt.state",
            // Topway / TS10 / TS18 / Forfan
            "com.ts.bt.state",
            "com.ts.bt.connect",
            "com.ts.bt.info",
            "com.ts.bt.music",
            "com.ts.MainUI.music",
            "com.ts.MainUI.volume",
            "com.tw.bt.state",
            "com.tw.music.info",
            "com.forfan.carassistant.bt",
            // XYAuto / 8227L / AutoChips / Goodocom GOCSDK
            "com.xyauto.bt.state",
            "com.xyauto.bt.connect",
            "com.xyauto.bt.music",
            "com.xyauto.bt.battery",
            "com.xyauto.bt.signal",
            "com.xyauto.music.info",
            "com.xyauto.volume",
            "com.atc.bt.state",
            "com.atc.bt.music",
            "com.autochips.bluetooth.hf.BluetoothHfUtility.action.callStateChange",
            "com.goodocom.gocsdk.btstate",
            "com.goodocom.gocsdk.battery",
            "com.goodocom.gocsdk.signal",
            "com.goodocom.gocsdk.musicinfo",
            // Microntek / MTC / HCT / QF / KSW
            "com.microntek.bt.report",
            "com.microntek.btmusic.report",
            "com.microntek.music.report",
            "com.microntek.volume",
            "com.hct.bt.state",
            "com.hct.bt.connect",
            "com.hct.bt.music",
            "com.qf.action.VOLUME_CHANGED",
            "com.qf.bt.state",
            "com.qf.bt.music",
            "com.wits.ksw.bt.state",
            "com.car.bt.state",
            "com.car.bt.music",
            // iMotor (com.imotor.*, Rockchip RK3326 "auto_rk_t10" / "auto_rk_t20")
            ACTION_IMOTOR_MEDIA_INFO,
            ACTION_IMOTOR_MEDIA_STATE,
            ACTION_IMOTOR_MEDIA_TIME
    };

    private static final String[] OEM_CALLLOG_URIS = {
            "content://com.syu.bt/calllog",
            "content://com.syu.bt.provider/calllog",
            "content://com.xyauto.bt/calllog",
            "content://com.ts.bt/calllog",
            "content://com.microntek.bt/calllog",
            "content://com.goodocom.gocsdk/calllog"
    };

    private static final String[] OEM_BT_DEVICE_URIS = {
            "content://com.bt.bc03/device",
            "content://com.nwd.android.phone/device",
            "content://com.syu.bt/device",
            "content://com.syu.bt.provider/device",
            "content://com.ts.bt/device",
            "content://com.xyauto.bt/device",
            "content://com.goodocom.gocsdk/device",
            "content://com.microntek.bt/device"
    };

    private final Context appCtx;
    private final AudioManager audioManager;
    private final ExecutorService bgExec;
    private final Handler mainHandler;
    private final Callback callback;
    private final Platform platform;
    private final PhoneBridgeReceiver phoneBridge;
    private volatile long lastNwdSppAttemptMs = 0L;

    // Live Car Sink profile proxies (HEADSET_CLIENT=16, A2DP_SINK=11)
    private volatile BluetoothProfile hfpClientProxy;
    private volatile BluetoothProfile a2dpSinkProxy;

    // NWD SettingService (MCU Volume) live state
    private volatile IBinder nwdSettingBinder;
    private volatile boolean nwdSettingBound = false;
    private volatile int nwdVol = -1;
    private volatile int nwdMaxVol = 40;

    // NWD BTFeature (Bluetooth Audio & Phone) live state
    private volatile IBinder nwdBtBinder;
    private volatile boolean nwdBtBound = false;
    private volatile boolean nwdBtDevConnected = false;
    private volatile boolean nwdBtA2dpConnected = false;
    private volatile boolean nwdBtHfpConnected = false;
    private volatile boolean nwdCallLogCaptured = false;
    private volatile long nwdLatestCallEpochMs = 0L;
    private final ConcurrentHashMap<String, String> nwdContactsByDigits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> nwdPairedNamesByMac = new ConcurrentHashMap<>();
    private volatile String nwdLocalBtName = "";
    private volatile String nwdBtBroadcastName = "";
    private volatile String nwdPendingCallNum = "";
    private volatile String nwdPendingCallName = "";
    private volatile long lastNwdPairReqMs = 0L;
    private volatile long lastNwdQueryTriggerMs = 0L;
    private volatile long lastOemProviderProbeMs = 0L;
    private volatile int nwdNameRetryCount = 0;

    private final Runnable nwdNameRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            if ((oemBtConnected || nwdBtDevConnected || nwdBtA2dpConnected || nwdBtHfpConnected)
                    && isPlaceholderBtName(oemBtDeviceName)) {
                refreshNwdStateAsync();
            }
        }
    };

    // Live cached OEM Car Stereo Bluetooth state
    private volatile boolean oemBtKnown = false;
    private volatile boolean oemBtConnected = false;
    private volatile String oemBtDeviceName = "";
    private volatile String oemBtDeviceAddr = "";
    private volatile int oemBtBatteryPct = -1;
    private volatile int oemBtSignalBars = -1;
    private volatile String activeBtPhonePkg = "";
    private volatile String activeBtMusicPkg = "";

    // Cached OEM / Car Stereo BT music fields
    private volatile String oemMediaTitle = "";
    private volatile String oemMediaArtist = "";
    private volatile String oemMediaAlbum = "";
    private volatile boolean oemMediaPlaying = false;
    private volatile long oemMediaDurationMs = 0L;
    private volatile long oemMediaPositionMs = 0L;
    private volatile long oemMediaUpdateElapsedMs = 0L;

    private volatile boolean destroyed = false;
    private volatile boolean receiversRegistered = false;
    private volatile boolean volumeObserverRegistered = false;
    private volatile int lastObservedMusicVol = -1;
    private volatile int lastObservedNwdVol = -1;

    private final Runnable reconnectNwdServicesRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            if (!nwdSettingBound && nwdSettingBinder == null && shouldTryNwdServices()) {
                bindNwdSettingService();
            }
            if (!nwdBtBound && nwdBtBinder == null) {
                bindNwdBtService();
            }
        }
    };

    private final Binder nwdAudioCallbackBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESC_NWD_AUDIO_CB);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                data.enforceInterface(DESC_NWD_AUDIO_CB);
                int type = data.readInt();
                int value = data.readInt();
                reply.writeNoException();
                if (type == NWD_AUDIO_VOLUME && value >= 0) {
                    if (value > nwdMaxVol) nwdMaxVol = value;
                    nwdVol = value;
                    lastObservedNwdVol = value;
                    callback.onCarVolumeChanged(toVolumePct(value, nwdMaxVol));
                }
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION + 1 || code == IBinder.FIRST_CALL_TRANSACTION + 2) {
                data.enforceInterface(DESC_NWD_AUDIO_CB);
                data.readInt();
                data.readInt();
                reply.writeNoException();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final Binder nwdBtPimCallbackBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESC_BT_PIM_CB);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                // onGetContact(String name, String number)
                data.enforceInterface(DESC_BT_PIM_CB);
                String cName = safeStr(data.readString());
                String cNum = safeStr(data.readString());
                reply.writeNoException();
                if (nwdContactsByDigits.size() < 1500
                        && !isPlaceholderBtName(cName)
                        && isValidCallDisplay(cName)) {
                    String key = digitsKey(cNum);
                    if (!key.isEmpty()) {
                        nwdContactsByDigits.put(key, cName);
                    }
                }
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION + 1) {
                // onGetCallLog(int type, String name, String number, String extra)
                data.enforceInterface(DESC_BT_PIM_CB);
                int type = data.readInt();
                String name = safeStr(data.readString());
                String number = safeStr(data.readString());
                String extra = safeStr(data.readString());
                reply.writeNoException();

                if (!(oemBtConnected || nwdBtHfpConnected || nwdBtA2dpConnected)) {
                    return true;
                }
                // Strictly ONLY received (0 -> 1) or dialed (1 -> 2) calls; ignore missed (2) and all other types!
                if (type != 0 && type != 1) {
                    return true;
                }
                String rawNum = number;
                String rawExtra = extra;
                if (rawNum.isEmpty() && isValidCallDisplay(rawExtra) && parsePbapEpochMs(rawExtra) <= 0L) {
                    rawNum = rawExtra;
                    rawExtra = "";
                }
                String display = resolveContactOrNumber(name, rawNum);
                if (!isValidCallDisplay(display)) {
                    return true;
                }
                long parsedTs = parsePbapEpochMs(rawExtra);
                if (parsedTs > 0L) {
                    if (parsedTs < nwdLatestCallEpochMs) {
                        return true;
                    }
                    nwdLatestCallEpochMs = parsedTs;
                } else if (nwdLatestCallEpochMs > 0L) {
                    // Do not overwrite a newer timestamped call with an untimestamped row
                    return true;
                }
                nwdCallLogCaptured = true;
                int mappedType = (type == 0) ? 1 : 2;
                String dt = formatCallDateExtra(rawExtra, parsedTs);
                callback.onCarOemCallUpdated(display, dt, mappedType);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION + 2) {
                // onGetSMS(String address, String body, int type)
                data.enforceInterface(DESC_BT_PIM_CB);
                data.readString();
                data.readString();
                data.readInt();
                reply.writeNoException();
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION + 3) {
                // onGetA2dpProgress(int position, int duration)
                data.enforceInterface(DESC_BT_PIM_CB);
                int pos = data.readInt();
                int dur = data.readInt();
                reply.writeNoException();
                if (dur > 0) {
                    long durMs = (dur < 10000) ? dur * 1000L : dur;
                    long posMs = (pos >= 0 && pos < 10000 && pos * 1000L <= durMs) ? pos * 1000L : Math.max(0L, pos);
                    oemMediaDurationMs = durMs;
                    oemMediaPositionMs = Math.min(posMs, durMs);
                    oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();
                    pushOemBtMediaUpdate();
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final Binder nwdBtSppCallbackBinder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(DESC_BT_SPP_CB);
                return true;
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                data.enforceInterface(DESC_BT_SPP_CB);
                byte[] arr = data.createByteArray();
                int len = (arr != null) ? arr.length : 0;
                if (data.dataAvail() >= 4) {
                    int explicitLen = data.readInt();
                    if (explicitLen >= 0 && explicitLen <= len) {
                        len = explicitLen;
                    }
                }
                reply.writeNoException();
                if (arr != null && len > 0) {
                    phoneBridge.feedSppBytes(arr, len);
                }
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private final ServiceConnection nwdSettingConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            nwdSettingBinder = service;
            bgExec.execute(() -> {
                nwdSettingRegisterCallback(service, true);
                int v = nwdSettingGetAudioParam(service, NWD_AUDIO_VOLUME);
                if (v >= 0) {
                    if (v > nwdMaxVol) nwdMaxVol = v;
                    nwdVol = v;
                    lastObservedNwdVol = v;
                    callback.onCarVolumeChanged(toVolumePct(v, nwdMaxVol));
                }
            });
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            nwdSettingBinder = null;
            nwdSettingBound = false;
            if (!destroyed) {
                mainHandler.postDelayed(reconnectNwdServicesRunnable, 12000L);
            }
        }
    };

    private final ServiceConnection nwdBtConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            nwdBtBinder = service;
            refreshNwdStateAsync();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            nwdBtBinder = null;
            nwdBtBound = false;
            if (!destroyed) {
                mainHandler.postDelayed(reconnectNwdServicesRunnable, 12000L);
            }
        }
    };

    private final BluetoothProfile.ServiceListener sinkProfileListener =
            new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == PROFILE_HEADSET_CLIENT) {
                        hfpClientProxy = proxy;
                        callback.onCarBtTelemetryUpdated();
                    } else if (profile == PROFILE_A2DP_SINK) {
                        a2dpSinkProxy = proxy;
                        callback.onCarBtTelemetryUpdated();
                        pushOemBtMediaUpdate();
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == PROFILE_HEADSET_CLIENT) {
                        hfpClientProxy = null;
                    } else if (profile == PROFILE_A2DP_SINK) {
                        a2dpSinkProxy = null;
                    }
                }
            };

    private final ContentObserver systemVolumeObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            // Check NWD real MCU volume first!
            int mcuV = readNwdMcuVolumeSetting();
            if (mcuV >= 0) {
                if (mcuV > nwdMaxVol) nwdMaxVol = mcuV;
                nwdVol = mcuV;
                if (mcuV != lastObservedNwdVol) {
                    lastObservedNwdVol = mcuV;
                    callback.onCarVolumeChanged(toVolumePct(mcuV, nwdMaxVol));
                }
                return;
            }
            if (audioManager == null) return;
            try {
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                if (cur != lastObservedMusicVol) {
                    lastObservedMusicVol = cur;
                    callback.onCarVolumeChanged(Math.round((cur * 100f) / max));
                }
            } catch (Throwable ignored) {}
        }
    };

    private final BroadcastReceiver carStereoReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            try {
                intent.setExtrasClassLoader(BTDevice.class.getClassLoader());
            } catch (Throwable ignored) {}
            String act = intent.getAction();
            String low = act.toLowerCase(Locale.US);

            if (ACTION_VOLUME_CHANGED.equals(act) || ACTION_NWD_VOL_CHANGED.equals(act) || low.contains("volume")) {
                int mcuV = readNwdMcuVolumeSetting();
                if (mcuV >= 0) {
                    if (mcuV > nwdMaxVol) nwdMaxVol = mcuV;
                    nwdVol = mcuV;
                    lastObservedNwdVol = mcuV;
                    callback.onCarVolumeChanged(toVolumePct(mcuV, nwdMaxVol));
                    return;
                }
                if (audioManager != null) {
                    try {
                        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                        lastObservedMusicVol = cur;
                        callback.onCarVolumeChanged(Math.round((cur * 100f) / max));
                    } catch (Throwable ignored) {}
                }
                return;
            }

            // NWD K2401 / K4811 / K2501 Bluetooth Audio & Phone real-time broadcasts (BTDefine)
            if ("com.bt.ACTION_GET_PAIR_DEVICE_RECORD".equals(act)
                    || "com.bt.ACTION_BT_DEVICE_FOUND".equals(act)) {
                String[] info = extractNwdIntentDeviceInfo(intent);
                String da = info[0];
                String dn = info[1];
                if (!da.isEmpty() && isUsableRemoteBtName(dn)) {
                    nwdPairedNamesByMac.put(da, dn);
                    if (oemBtConnected && (da.equals(oemBtDeviceAddr)
                            || (isPlaceholderBtName(oemBtDeviceName) && nwdPairedNamesByMac.size() == 1))) {
                        nwdBtBroadcastName = dn;
                        oemBtDeviceName = dn;
                        callback.onCarBtTelemetryUpdated();
                        pushOemBtMediaUpdate();
                    }
                }
                return;
            }
            if ("com.bt.ACTION_BT_CONNECTING".equals(act)
                    || "com.bt.ACTION_SET_BT_DEVICE".equals(act)
                    || "com.bt.ACTION_BT_MUSIC_CONNECTING".equals(act)) {
                String[] info = extractNwdIntentDeviceInfo(intent);
                String da = info[0];
                String dn = info[1];
                if (!da.isEmpty() && isUsableRemoteBtName(dn)) {
                    nwdPairedNamesByMac.put(da, dn);
                }
                if (isUsableRemoteBtName(dn)) {
                    nwdBtBroadcastName = dn;
                    if (oemBtConnected) {
                        oemBtDeviceName = dn;
                        callback.onCarBtTelemetryUpdated();
                    }
                }
                if (!da.isEmpty() && oemBtConnected) {
                    oemBtDeviceAddr = da;
                }
                return;
            }
            if ("com.bt.ACTION_BT_NAME_CHANGE".equals(act)) {
                String[] info = extractNwdIntentDeviceInfo(intent);
                String da = info[0];
                String dn = info[1];
                // Only treat as remote phone name when paired with a remote MAC (never local adapter rename)
                if (!da.isEmpty() && isUsableRemoteBtName(dn)) {
                    nwdPairedNamesByMac.put(da, dn);
                    if (oemBtConnected && (oemBtDeviceAddr.isEmpty() || da.equals(oemBtDeviceAddr))) {
                        nwdBtBroadcastName = dn;
                        oemBtDeviceName = dn;
                        callback.onCarBtTelemetryUpdated();
                        pushOemBtMediaUpdate();
                    }
                }
                return;
            }
            if ("com.bt.ACTION_BT_CONNECTION_CHANGE".equals(act)) {
                int ev = intent.getIntExtra("extra_bt_connection_event", -1);
                if (ev == 0) {
                    nwdBtDevConnected = false;
                    nwdBtA2dpConnected = false;
                    nwdBtHfpConnected = false;
                    oemBtKnown = true;
                    clearOemBtDisconnectedState();
                    clearOemMediaState();
                    callback.onCarBtTelemetryUpdated();
                    pushOemBtMediaUpdate();
                } else if (ev == 1) {
                    nwdBtDevConnected = true;
                    oemBtKnown = true;
                    oemBtConnected = true;
                    nwdNameRetryCount = 0;
                    applyNwdIntentDeviceHints(intent);
                    callback.onCarBtTelemetryUpdated();
                    refreshNwdStateAsync();
                } else {
                    applyNwdIntentDeviceHints(intent);
                    refreshNwdStateAsync();
                }
                return;
            }
            if ("com.bt.ACTION_BT_STATE_CHANGE".equals(act)) {
                int btSt = intent.getIntExtra("extra_bt_state", -1);
                if (btSt == 0 || btSt == 1) {
                    nwdBtDevConnected = false;
                    nwdBtA2dpConnected = false;
                    nwdBtHfpConnected = false;
                    oemBtKnown = true;
                    clearOemBtDisconnectedState();
                    clearOemMediaState();
                    callback.onCarBtTelemetryUpdated();
                    pushOemBtMediaUpdate();
                } else {
                    refreshNwdStateAsync();
                }
                return;
            }
            if ("com.bt.ACTION_A2DP_ESTABLISHED".equals(act)) {
                nwdBtA2dpConnected = true;
                nwdBtDevConnected = true;
                oemBtKnown = true;
                oemBtConnected = true;
                nwdNameRetryCount = 0;
                applyNwdIntentDeviceHints(intent);
                callback.onCarBtTelemetryUpdated();
                refreshNwdStateAsync();
                return;
            }
            if ("com.bt.ACTION_A2DP_RELEASE".equals(act)) {
                nwdBtA2dpConnected = false;
                clearOemMediaState();
                if (!nwdBtHfpConnected) {
                    nwdBtDevConnected = false;
                    clearOemBtDisconnectedState();
                }
                callback.onCarBtTelemetryUpdated();
                pushOemBtMediaUpdate();
                refreshNwdStateAsync();
                return;
            }
            if ("com.bt.ACTION_BT_HFP_ESTABLISHED".equals(act) || "com.bt.ACTION_HFP_ESTABLISHED".equals(act)) {
                nwdBtHfpConnected = true;
                nwdBtDevConnected = true;
                oemBtKnown = true;
                oemBtConnected = true;
                nwdNameRetryCount = 0;
                applyNwdIntentDeviceHints(intent);
                callback.onCarBtTelemetryUpdated();
                refreshNwdStateAsync();
                return;
            }
            if ("com.bt.ACTION_BT_HFP_RELEASE".equals(act) || "com.bt.ACTION_HFP_RELEASE".equals(act)) {
                nwdBtHfpConnected = false;
                if (!nwdBtA2dpConnected) {
                    nwdBtDevConnected = false;
                    clearOemBtDisconnectedState();
                }
                callback.onCarBtTelemetryUpdated();
                refreshNwdStateAsync();
                return;
            }
            if ("com.bt.ACTION_AVRCP_RELEASE".equals(act)) {
                clearOemMediaState();
                pushOemBtMediaUpdate();
                return;
            }
            if ("com.nwd.ACTION_HFP_INFO_SINK".equals(act) || "com.nwd.ACTION_A2DP_INFO_SINK".equals(act)) {
                applyNwdIntentDeviceHints(intent);
                callback.onCarBtTelemetryUpdated();
                return;
            }
            if ("com.nwd.ACTION_HFP_STATE_SINK".equals(act) || "com.nwd.ACTION_A2DP_STATE_SINK".equals(act)) {
                applyNwdIntentDeviceHints(intent);
                refreshNwdStateAsync();
                return;
            }
            if ("com.nwd.ACTION_SEND_PHONEINFO_TO_CANBUS".equals(act)) {
                applyNwdIntentDeviceHints(intent);
                if (oemBtConnected) {
                    callback.onCarBtTelemetryUpdated();
                }
                return;
            }
            if ("com.nwd.ACTION_BT_SEARCH_DEVICE_SIGNAL".equals(act)) {
                if (oemBtConnected || nwdBtA2dpConnected || nwdBtHfpConnected || nwdBtDevConnected) {
                    Bundle sigEx = intent.getExtras();
                    if (sigEx != null) {
                        int sig = firstIntExtra(sigEx, Integer.MIN_VALUE, "extra_bt_device_signal", "signal", "rssi");
                        int bars = parseSignalToBars(sig);
                        if (bars >= 0) {
                            oemBtSignalBars = bars;
                            callback.onCarBtTelemetryUpdated();
                        }
                    }
                }
                return;
            }
            if (ACTION_IMOTOR_MEDIA_INFO.equals(act) || ACTION_IMOTOR_MEDIA_STATE.equals(act)
                    || ACTION_IMOTOR_MEDIA_TIME.equals(act)) {
                handleImotorMedia(act, intent);
                return;
            }
            if ("com.bt.ACTION_BT_MUSIC_PLAY".equals(act)) {
                nwdBtA2dpConnected = true;
                nwdBtDevConnected = true;
                oemBtKnown = true;
                oemBtConnected = true;
                oemMediaPlaying = true;
                oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();
                nwdBtQueryId3Async();
                pushOemBtMediaUpdate();
                return;
            }
            if ("com.bt.ACTION_BT_MUSIC_PAUSE".equals(act)) {
                oemMediaPlaying = false;
                pushOemBtMediaUpdate();
                return;
            }
            if ("com.bt.ACTION_AVRCP_ESTABLISHED".equals(act)) {
                nwdBtA2dpConnected = true;
                nwdBtDevConnected = true;
                oemBtKnown = true;
                oemBtConnected = true;
                nwdBtQueryId3Async();
                callback.onCarBtTelemetryUpdated();
                return;
            }
            if ("com.bt.ACTION_AVRCP_MUSIC_ID3".equals(act)) {
                nwdBtA2dpConnected = true;
                nwdBtDevConnected = true;
                oemBtKnown = true;
                oemBtConnected = true;
                String t = safeStr(intent.getStringExtra("extra_avrcp_id3_title"));
                String a = safeStr(intent.getStringExtra("extra_avrcp_id3_artist"));
                String al = safeStr(intent.getStringExtra("extra_avrcp_id3_album"));
                if (!t.isEmpty() && !isPlaceholderBtName(t)) oemMediaTitle = t;
                if (!a.isEmpty() && !isPlaceholderBtName(a)) oemMediaArtist = a;
                if (!al.isEmpty() && !isPlaceholderBtName(al)) oemMediaAlbum = al;
                oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();
                pushOemBtMediaUpdate();
                return;
            }
            if ("com.bt.ACTION_BT_INCOMING_NUMBER".equals(act)) {
                String n = safeStr(intent.getStringExtra("extra_phone_number"));
                if (isValidCallDisplay(n)) {
                    if (!n.equals(nwdPendingCallNum)) {
                        nwdPendingCallName = "";
                    }
                    nwdPendingCallNum = n;
                }
                return;
            }
            if ("com.bt.ACTION_BT_INCOMING_NAME".equals(act)) {
                String nm = safeStr(intent.getStringExtra("extra_phone_name"));
                if (!isPlaceholderBtName(nm) && isValidCallDisplay(nm)) {
                    nwdPendingCallName = nm;
                }
                return;
            }
            if ("com.bt.ACTION_BT_BEGIN_CALL_ONLINE".equals(act)) {
                // User answered an incoming (or connected an outgoing) call -> commit as latest received/dialed!
                String display = resolveContactOrNumber(nwdPendingCallName, nwdPendingCallNum);
                if (isValidCallDisplay(display)) {
                    long nowMs = System.currentTimeMillis();
                    nwdLatestCallEpochMs = nowMs;
                    String dt = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(nowMs));
                    callback.onCarOemCallUpdated(display, dt, 1);
                }
                return;
            }
            if ("com.bt.ACTION_BT_OUTGOING_NUMBER".equals(act)) {
                String n = safeStr(intent.getStringExtra("extra_phone_number"));
                if (isValidCallDisplay(n)) {
                    if (!n.equals(nwdPendingCallNum)) {
                        nwdPendingCallName = "";
                    }
                    nwdPendingCallNum = n;
                    String display = resolveContactOrNumber(nwdPendingCallName, nwdPendingCallNum);
                    if (isValidCallDisplay(display)) {
                        long nowMs = System.currentTimeMillis();
                        nwdLatestCallEpochMs = nowMs;
                        String dt = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(nowMs));
                        callback.onCarOemCallUpdated(display, dt, 2);
                    }
                }
                return;
            }
            if ("com.bt.ACTION_BT_OUTGOING_NAME".equals(act)) {
                String nm = safeStr(intent.getStringExtra("extra_phone_name"));
                if (!isPlaceholderBtName(nm) && isValidCallDisplay(nm)) {
                    nwdPendingCallName = nm;
                    long nowMs = System.currentTimeMillis();
                    nwdLatestCallEpochMs = nowMs;
                    String dt = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(nowMs));
                    callback.onCarOemCallUpdated(nm, dt, 2);
                }
                return;
            }

            if (ACTION_HFP_CLIENT_CONN.equals(act) || ACTION_A2DP_SINK_CONN.equals(act)) {
                int st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (st == BluetoothProfile.STATE_CONNECTED) {
                    oemBtKnown = true;
                    oemBtConnected = true;
                    if (dev != null) {
                        String n = safeDevName(dev);
                        if (!isPlaceholderBtName(n)) oemBtDeviceName = n;
                        String ma = normalizeMac(dev.getAddress());
                        if (!ma.isEmpty()) oemBtDeviceAddr = ma;
                    }
                } else if (st == BluetoothProfile.STATE_DISCONNECTED) {
                    clearOemBtDisconnectedState();
                }
                callback.onCarBtTelemetryUpdated();
                pushOemBtMediaUpdate();
                return;
            }

            if (ACTION_HFP_CLIENT_AG.equals(act)) {
                int bat = intent.getIntExtra("android.bluetooth.headsetclient.extra.BATTERY_LEVEL", -1);
                if (bat >= 0 && bat <= 5) {
                    oemBtBatteryPct = Math.min(100, bat * 20);
                } else if (bat > 5 && bat <= 100) {
                    oemBtBatteryPct = bat;
                }
                int netSt = intent.getIntExtra("android.bluetooth.headsetclient.extra.NETWORK_STATUS", -1);
                if (netSt == 0) {
                    oemBtSignalBars = 0;
                }
                int sig = intent.getIntExtra("android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH", -1);
                if (sig >= 0 && sig <= 5) {
                    oemBtSignalBars = mapFiveScaleToFourBars(sig);
                }
                BluetoothDevice agDev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (agDev != null) {
                    String ma = normalizeMac(agDev.getAddress());
                    if (!ma.isEmpty()) oemBtDeviceAddr = ma;
                    String nm = safeDevName(agDev);
                    if (oemBtDeviceName.isEmpty() && !isPlaceholderBtName(nm)) oemBtDeviceName = nm;
                }
                oemBtKnown = true;
                oemBtConnected = true;
                callback.onCarBtTelemetryUpdated();
                return;
            }

            Bundle ex = intent.getExtras();
            if (ex == null) return;

            boolean isMusicIntent = low.contains("music") || low.contains("avrcp") || low.contains("track");
            boolean isBtIntent = low.contains(".bt") || low.contains("bluetooth") || low.contains("gocsdk");
            boolean isCallIntent = low.contains("call")
                    || low.contains("incoming")
                    || low.contains("outgoing")
                    || low.contains("dial")
                    || low.contains("ring");

            if (isMusicIntent) {
                parseOemMusicExtras(ex);
            }
            if (isBtIntent) {
                parseOemBtExtras(ex);
                if (isCallIntent) {
                    parseOemCallExtras(ex);
                }
            }
        }
    };

    public CarStereoBridge(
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
        this.platform = detectPlatform(this.appCtx);
        this.phoneBridge = new PhoneBridgeReceiver(
                this.appCtx,
                this.bgExec,
                this.mainHandler,
                this.callback::onCarBtTelemetryUpdated);
    }

    public Platform getPlatform() {
        return platform;
    }

    public boolean isNwdPlatform() {
        return platform == Platform.NWD
                || nwdSettingBinder != null
                || nwdBtBinder != null
                || readNwdMcuVolumeSetting() >= 0;
    }

    /** Sends NWD's native hardware HOME key broadcast (extra_key_value = 20) via com.nwd.kernel. */
    public void sendNwdHomeKey() {
        try {
            Intent i = new Intent("com.nwd.action.ACTION_KEY_VALUE");
            i.putExtra("extra_key_value", (byte) 20);
            i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            appCtx.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    public void setKnownBtPackages(String btPhonePkg, String btMusicPkg) {
        // Ids may be "package/activity" for apps with several icons; broadcasts and lookups need the package
        if (btPhonePkg != null && !btPhonePkg.isEmpty()) {
            this.activeBtPhonePkg = packageOf(btPhonePkg);
        }
        if (btMusicPkg != null && !btMusicPkg.isEmpty()) {
            this.activeBtMusicPkg = packageOf(btMusicPkg);
        }
    }

    private static String packageOf(String appId) {
        int slash = appId.indexOf('/');
        return slash > 0 ? appId.substring(0, slash) : appId;
    }

    /** iMotor media broadcasts cover every source; only Bluetooth ones belong to the BT player. */
    private void handleImotorMedia(String act, Intent intent) {
        if (intent.getIntExtra("Media_Type", 0) != IMOTOR_MEDIA_TYPE_BT) return;
        if (ACTION_IMOTOR_MEDIA_INFO.equals(act)) {
            String title = safeStr(intent.getStringExtra("Media_Title"));
            if (!title.equals(oemMediaTitle)) {
                oemMediaPositionMs = 0L;
                oemMediaDurationMs = 0L;
            }
            oemMediaTitle = title;
            oemMediaArtist = safeStr(intent.getStringExtra("Media_Artist"));
            oemMediaAlbum = safeStr(intent.getStringExtra("Media_Album"));
        } else if (ACTION_IMOTOR_MEDIA_STATE.equals(act)) {
            oemMediaPlaying = intent.getIntExtra("Play_State", -1) == 1;
        } else {
            // Both times are in seconds
            oemMediaPositionMs = Math.max(0, intent.getIntExtra("Media_Current_Time", 0)) * 1000L;
            int total = intent.getIntExtra("Media_Total_Time", 0);
            if (total > 0) oemMediaDurationMs = total * 1000L;
        }
        oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();
        pushOemBtMediaUpdate();
    }

    private void sendImotorBtCommand(int cmd) {
        try {
            Intent i = new Intent(ACTION_IMOTOR_BT_COMMAND);
            i.setPackage(IMOTOR_BT_MUSIC_PKG);
            i.putExtra("CMD_NAME", cmd);
            appCtx.sendBroadcast(i);
        } catch (Throwable ignored) {}
        mainHandler.postDelayed(this::requestImotorMediaUpdate, 350L);
    }

    /** Asks the iMotor Bluetooth player to broadcast its current track and play state again. */
    private void requestImotorMediaUpdate() {
        if (destroyed || platform != Platform.IMOTOR) return;
        try {
            Intent i = new Intent(ACTION_IMOTOR_MEDIA_UPDATE);
            i.setPackage(IMOTOR_BT_MUSIC_PKG);
            appCtx.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    public String getActiveBtPhonePackage() {
        return activeBtPhonePkg;
    }

    public String getActiveBtMusicPackage() {
        return !activeBtMusicPkg.isEmpty() ? activeBtMusicPkg : activeBtPhonePkg;
    }

    public void start() {
        destroyed = false;
        int maxMcu = readIntSetting(NWD_SETTING_MCU_MAX_VOL, -1);
        if (maxMcu >= 10 && maxMcu <= 100) {
            nwdMaxVol = maxMcu;
        }
        int curMcu = readNwdMcuVolumeSetting();
        if (curMcu >= 0) {
            if (curMcu > nwdMaxVol) nwdMaxVol = curMcu;
            nwdVol = curMcu;
            lastObservedNwdVol = curMcu;
        }
        if (audioManager != null) {
            try {
                lastObservedMusicVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            } catch (Throwable ignored) {}
        }
        registerReceivers();
        initCarSinkProfiles();
        phoneBridge.start();
        if (shouldTryNwdServices()) {
            bindNwdSettingService();
        }
        bindNwdBtService();
    }

    public void onLauncherResume() {
        phoneBridge.resume();
        refreshNwdStateAsync();
        requestImotorMediaUpdate();
    }

    public void onLauncherPause() {
        phoneBridge.pause();
    }

    public void onWifiConnected() {
        phoneBridge.onNetworkOrBtChanged();
    }

    public PhoneBridgeReceiver.Snapshot getPhoneBridgeSnapshot() {
        return phoneBridge.getSnapshot();
    }

    public void tryPhoneBridgeStandardSpp(BluetoothDevice dev) {
        if (nwdBtBinder == null && dev != null) {
            phoneBridge.tryStandardBtSppIfNeeded(dev);
        }
    }

    public void destroy() {
        destroyed = true;
        mainHandler.removeCallbacks(reconnectNwdServicesRunnable);
        mainHandler.removeCallbacks(nwdNameRetryRunnable);
        phoneBridge.destroy();
        unregisterReceivers();
        closeCarSinkProfiles();
        unbindNwdSettingService();
        unbindNwdBtService();
    }

    public int getCurrentVolumePct() {
        int mcuV = (nwdVol >= 0) ? nwdVol : readNwdMcuVolumeSetting();
        if (mcuV >= 0) {
            if (mcuV > nwdMaxVol) nwdMaxVol = mcuV;
            return toVolumePct(mcuV, nwdMaxVol);
        }
        if (audioManager != null) {
            try {
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                return Math.round((cur * 100f) / max);
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    // -------------------------------------------------------------------------
    // 1. Universal Car Stereo Volume Engine (NWD MCU + All OEMs + AudioManager)
    // -------------------------------------------------------------------------

    public int adjustVolume(boolean up) {
        int delta = up ? 1 : -1;

        // Path A: NWD K2401 / K4811 / K2501 / K2001 real MCU volume!
        // Android STREAM_MUSIC is locked at max on NWD; real volume lives in SettingService (param 14) / mcu_system_volume.
        int mcuBefore = readNwdMcuVolumeSetting();
        if (mcuBefore >= 0) {
            if (mcuBefore > nwdMaxVol) nwdMaxVol = mcuBefore;
            nwdVol = mcuBefore;
        }
        if (nwdSettingBinder != null || platform == Platform.NWD || mcuBefore >= 0) {
            int baseVol = (nwdVol >= 0) ? nwdVol : (mcuBefore >= 0 ? mcuBefore : Math.max(1, nwdMaxVol / 2));
            final int targetVol = Math.max(0, Math.min(nwdMaxVol, baseVol + delta));
            final IBinder binder = nwdSettingBinder;

            if (binder != null) {
                nwdVol = targetVol;
                lastObservedNwdVol = targetVol;
                bgExec.execute(() -> {
                    boolean ok = nwdSettingSetAudioParam(binder, NWD_AUDIO_VOLUME, targetVol);
                    if (!ok) {
                        sendNwdMcuVolumeKey(up);
                    }
                });
                // Verify MCU volume actually moved; if SettingService ignored our UID, auto-fallback to MCU frame!
                if (mcuBefore >= 0 && targetVol != mcuBefore) {
                    final int expectedBefore = mcuBefore;
                    mainHandler.postDelayed(() -> {
                        int check = readNwdMcuVolumeSetting();
                        if (check == expectedBefore) {
                            sendNwdMcuVolumeKey(up);
                            dispatchMediaKeyVolume(up);
                        } else if (check >= 0) {
                            nwdVol = check;
                            lastObservedNwdVol = check;
                            callback.onCarVolumeChanged(toVolumePct(check, nwdMaxVol));
                        }
                    }, 220L);
                }
                return toVolumePct(targetVol, nwdMaxVol);
            } else {
                // Not bound to SettingService: send stock NWD 9-byte MCU frame (same as com.nwd.statusbarbottom!)
                sendNwdMcuVolumeKey(up);
                bindNwdSettingService();
                final int expectedBefore = mcuBefore;
                mainHandler.postDelayed(() -> {
                    int after = readNwdMcuVolumeSetting();
                    if (after >= 0 && after != expectedBefore) {
                        if (after > nwdMaxVol) nwdMaxVol = after;
                        nwdVol = after;
                        lastObservedNwdVol = after;
                        callback.onCarVolumeChanged(toVolumePct(after, nwdMaxVol));
                    } else {
                        // Fallback for NWD builds that only accept AudioManager volume keys
                        dispatchMediaKeyVolume(up);
                        if (audioManager != null) {
                            try {
                                audioManager.adjustStreamVolume(
                                        AudioManager.STREAM_MUSIC,
                                        up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                                        0);
                            } catch (Throwable ignored) {}
                        }
                        mainHandler.postDelayed(() -> {
                            int after2 = readNwdMcuVolumeSetting();
                            if (after2 >= 0) {
                                nwdVol = after2;
                                lastObservedNwdVol = after2;
                                callback.onCarVolumeChanged(toVolumePct(after2, nwdMaxVol));
                            }
                        }, 180L);
                    }
                }, 220L);
                return toVolumePct(targetVol, nwdMaxVol);
            }
        }

        // Path B: All other Android Car Stereos (FYT/SYU, Topway TS, XYAuto, Microntek, QF, KSW, Generic)
        int dir = up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
        int beforeMusic = -1;
        int maxMusic = 15;
        int afterMusic = -1;
        boolean fixedVolume = false;

        if (audioManager != null) {
            try {
                fixedVolume = audioManager.isVolumeFixed();
                maxMusic = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                beforeMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);

                if (!fixedVolume) {
                    audioManager.adjustSuggestedStreamVolume(
                            dir,
                            AudioManager.USE_DEFAULT_STREAM_TYPE,
                            0);
                    afterMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);

                    int desired = Math.max(0, Math.min(maxMusic, beforeMusic + delta));
                    if (afterMusic == beforeMusic) {
                        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
                        afterMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    }
                    if (afterMusic == beforeMusic && desired != beforeMusic) {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, desired, 0);
                        afterMusic = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    }
                } else {
                    afterMusic = beforeMusic;
                }
            } catch (Throwable ignored) {}
        }

        boolean androidStreamMoved = (!fixedVolume && beforeMusic >= 0 && afterMusic >= 0 && afterMusic != beforeMusic);
        boolean atBoundary = (beforeMusic >= 0 && ((up && beforeMusic >= maxMusic) || (!up && beforeMusic <= 0)));

        // If Android STREAM_MUSIC is locked/fixed (common on MCU-master car stereos), dispatch via
        // AudioManager media key + platform-specific OEM MCU volume broadcast!
        if (!androidStreamMoved && (fixedVolume || !atBoundary || platform != Platform.GENERIC_CAR)) {
            dispatchMediaKeyVolume(up);
            dispatchCarStereoMcuVolumeAsync(up);
        }

        if (afterMusic >= 0) {
            lastObservedMusicVol = afterMusic;
            return Math.round((afterMusic * 100f) / Math.max(1, maxMusic));
        }
        return -1;
    }

    private void dispatchMediaKeyVolume(boolean up) {
        if (audioManager == null) return;
        try {
            int code = up ? KeyEvent.KEYCODE_VOLUME_UP : KeyEvent.KEYCODE_VOLUME_DOWN;
            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
        } catch (Throwable ignored) {}
    }

    private void sendNwdMcuVolumeKey(boolean up) {
        try {
            byte key = up ? NWD_MCU_KEY_VOL_UP : NWD_MCU_KEY_VOL_DOWN;
            byte[] frame = {(byte) 0xF0, 6, 1, 1, 0, 0, 0, key, 0};
            byte sum = 0;
            for (int i = 1; i < frame.length - 1; i++) sum += frame[i];
            frame[frame.length - 1] = sum;
            Intent intent = new Intent(ACTION_NWD_EMU_MCU);
            intent.putExtra("protocal", frame);
            appCtx.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

    private void dispatchCarStereoMcuVolumeAsync(final boolean up) {
        bgExec.execute(() -> {
            try {
                switch (platform) {
                    case NWD: {
                        sendNwdMcuVolumeKey(up);
                        break;
                    }
                    case MICRONTEK: {
                        Intent i = new Intent("com.microntek.irkeyDown");
                        i.putExtra("keyCode", up ? 273 : 281);
                        appCtx.sendBroadcast(i);
                        break;
                    }
                    case XYAUTO: {
                        appCtx.sendBroadcast(new Intent(up
                                ? "com.xyauto.broadcast.VOLUME_UP"
                                : "com.xyauto.broadcast.VOLUME_DOWN"));
                        break;
                    }
                    case FYT_SYU: {
                        appCtx.sendBroadcast(new Intent(up
                                ? "com.syu.ms.action.VOLUME_UP"
                                : "com.syu.ms.action.VOLUME_DOWN"));
                        break;
                    }
                    case TOPWAY_TS: {
                        appCtx.sendBroadcast(new Intent(up
                                ? "com.ts.MainUI.VOLUME_UP"
                                : "com.ts.MainUI.VOLUME_DOWN"));
                        break;
                    }
                    case QF: {
                        appCtx.sendBroadcast(new Intent(up
                                ? "com.qf.action.VOLUME_UP"
                                : "com.qf.action.VOLUME_DOWN"));
                        break;
                    }
                    case KSW: {
                        appCtx.sendBroadcast(new Intent(up
                                ? "com.wits.ksw.VOLUME_UP"
                                : "com.wits.ksw.VOLUME_DOWN"));
                        break;
                    }
                    case IMOTOR:
                        // Volume follows Android's STREAM_MUSIC; there is no vendor volume broadcast
                        break;
                    default: {
                        // Also try NWD MCU frame harmlessly on unidentified Chinese stereos (ignored if no NWD kernel)
                        sendNwdMcuVolumeKey(up);
                        appCtx.sendBroadcast(new Intent(up
                                ? "android.intent.action.VOLUME_UP"
                                : "android.intent.action.VOLUME_DOWN"));
                        break;
                    }
                }
            } catch (Throwable ignored) {}

            mainHandler.postDelayed(() -> {
                int pct = getCurrentVolumePct();
                if (pct >= 0) {
                    callback.onCarVolumeChanged(pct);
                }
            }, 160L);
        });
    }

    // -------------------------------------------------------------------------
    // 2. Native Car Stereo Bluetooth Audio (NWD BTFeature + A2DP Sink + OEM BT)
    // -------------------------------------------------------------------------

    public void refreshNwdStateAsync() {
        if (nwdSettingBinder == null && shouldTryNwdServices()) {
            bindNwdSettingService();
        }
        final IBinder bt = nwdBtBinder;
        if (bt == null || !bt.isBinderAlive()) {
            if (bt != null) {
                nwdBtBinder = null;
                nwdBtBound = false;
            }
            bindNwdBtService();
            return;
        }
        bgExec.execute(() -> {
            nwdBtRegisterPimCallback(bt, true);
            nwdBtRegisterSppCallback(bt, true);
            if (nwdLocalBtName.isEmpty()) {
                String localNm = sanitizeOemStr(nwdBtCallString(bt, TX_BT_GET_LOCAL_NAME));
                if (!localNm.isEmpty()) {
                    nwdLocalBtName = localNm;
                }
            }
            boolean devConn = nwdBtCallBool(bt, TX_BT_IS_CONNECT_DEVICE);
            boolean a2dp = nwdBtCallBool(bt, TX_BT_IS_CONNECT_A2DP);
            boolean hfp = nwdBtCallBool(bt, TX_BT_IS_CONNECT_HFP);
            boolean playing = nwdBtCallBool(bt, TX_BT_IS_MUSIC_PLAYING);
            String[] devInfo = nwdBtGetConnectedDevice(bt);
            String rawAddr = devInfo[0];
            String normAddr = normalizeMac(rawAddr);
            String rawName = devInfo[1];

            boolean anyLink = a2dp || hfp || devConn;
            if (!a2dp && !hfp && isPlaceholderBtName(rawName) && normAddr.isEmpty()) {
                anyLink = false;
            }

            if (!anyLink) {
                nwdBtDevConnected = false;
                nwdBtA2dpConnected = false;
                nwdBtHfpConnected = false;
                oemBtKnown = true;
                clearOemBtDisconnectedState();
                clearOemMediaState();
                callback.onCarBtTelemetryUpdated();
                pushOemBtMediaUpdate();
                return;
            }

            nwdBtDevConnected = devConn;
            nwdBtA2dpConnected = a2dp;
            nwdBtHfpConnected = hfp;
            oemBtKnown = true;
            oemBtConnected = true;
            if (!normAddr.isEmpty()) {
                oemBtDeviceAddr = normAddr;
            }
            String effectiveAddr = !normAddr.isEmpty() ? normAddr : oemBtDeviceAddr;

            // Direct head-unit BT name resolution waterfall (zero dependency on Phone Bridge):
            // 1. BTFeature.getConnectDevice() (#38)
            String resolvedName = isUsableRemoteBtName(rawName) ? rawName : "";
            // 2. BTFeature.getRemoteDeviceName() (#16) trying rawAddr, 12-hex gocsdk format, and colon MAC
            if (resolvedName.isEmpty() && (!rawAddr.isEmpty() || !effectiveAddr.isEmpty())) {
                String remoteName = "";
                if (!rawAddr.isEmpty()) {
                    remoteName = sanitizeOemStr(nwdBtGetRemoteDeviceName(bt, rawAddr));
                }
                if (!isUsableRemoteBtName(remoteName) && !effectiveAddr.isEmpty()) {
                    String flatMac = stripMacColons(effectiveAddr);
                    if (!flatMac.isEmpty() && !flatMac.equals(rawAddr)) {
                        remoteName = sanitizeOemStr(nwdBtGetRemoteDeviceName(bt, flatMac));
                    }
                }
                if (!isUsableRemoteBtName(remoteName) && !effectiveAddr.isEmpty() && !effectiveAddr.equals(rawAddr)) {
                    remoteName = sanitizeOemStr(nwdBtGetRemoteDeviceName(bt, effectiveAddr));
                }
                if (isUsableRemoteBtName(remoteName)) {
                    resolvedName = remoteName;
                }
            }
            // 3. Cached head-unit paired/discovered device table (from ACTION_GET_PAIR_DEVICE_RECORD #31)
            if (resolvedName.isEmpty() && !effectiveAddr.isEmpty()) {
                String pairedNm = nwdPairedNamesByMac.get(effectiveAddr);
                if (isUsableRemoteBtName(pairedNm)) {
                    resolvedName = pairedNm;
                }
            }
            // 4. Live OEM broadcast name or previously captured valid name (never wipe valid name with "")
            if (resolvedName.isEmpty() && isUsableRemoteBtName(nwdBtBroadcastName)) {
                resolvedName = nwdBtBroadcastName;
            }
            if (resolvedName.isEmpty() && isUsableRemoteBtName(oemBtDeviceName)) {
                resolvedName = oemBtDeviceName;
            }

            if (!resolvedName.isEmpty()) {
                oemBtDeviceName = resolvedName;
                nwdNameRetryCount = 0;
                mainHandler.removeCallbacks(nwdNameRetryRunnable);
                if (!effectiveAddr.isEmpty()) {
                    nwdPairedNamesByMac.put(effectiveAddr, resolvedName);
                }
            } else {
                // Ask com.bt.bc03 to emit paired device records (MAC -> real phone name) & schedule delayed retries
                // because BC03 UART modules frequently finish AT+NAME sync 400..2500ms after link up.
                long nowMono = SystemClock.elapsedRealtime();
                if ((nowMono - lastNwdPairReqMs) >= 6_000L) {
                    lastNwdPairReqMs = nowMono;
                    nwdBtCallBool(bt, TX_BT_GET_PAIR_RECORDS);
                }
                int attempt = nwdNameRetryCount;
                if (attempt < 3) {
                    nwdNameRetryCount = attempt + 1;
                    long delayMs = (attempt == 0) ? 500L : (attempt == 1 ? 1800L : 4000L);
                    mainHandler.removeCallbacks(nwdNameRetryRunnable);
                    mainHandler.postDelayed(nwdNameRetryRunnable, delayMs);
                }
            }

            if (a2dp) {
                oemMediaPlaying = playing;
                nwdBtCallVoid(bt, TX_BT_QUERY_A2DP_ID3);
            } else {
                oemMediaPlaying = false;
            }
            if (hfp && !nwdCallLogCaptured) {
                if (nwdContactsByDigits.isEmpty()) {
                    nwdBtCallBool(bt, TX_BT_GET_CONTACT);
                }
                nwdBtCallBool(bt, TX_BT_GET_CALL_LOG);
            }
            phoneBridge.onNetworkOrBtChanged();
            maybeConnectNwdSppIfNeeded(bt, rawAddr, normAddr);
            callback.onCarBtTelemetryUpdated();
            pushOemBtMediaUpdate();
        });
    }

    private void maybeConnectNwdSppIfNeeded(IBinder bt, String rawAddr, String normAddr) {
        if (bt == null || phoneBridge.isFresh()) return;
        String targetAddr = !rawAddr.isEmpty() ? rawAddr : normAddr;
        if (targetAddr.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        if ((now - lastNwdSppAttemptMs) < 45_000L) return;
        lastNwdSppAttemptMs = now;
        if (!nwdBtCallBool(bt, TX_BT_IS_SPP_CONNECT)) {
            nwdBtSppConnect(bt, targetAddr);
        }
    }

    private void clearOemBtDisconnectedState() {
        mainHandler.removeCallbacks(nwdNameRetryRunnable);
        nwdNameRetryCount = 0;
        oemBtConnected = false;
        oemBtDeviceName = "";
        oemBtDeviceAddr = "";
        nwdBtBroadcastName = "";
        oemBtBatteryPct = -1;
        oemBtSignalBars = -1;
        nwdCallLogCaptured = false;
        nwdLatestCallEpochMs = 0L;
        nwdPendingCallNum = "";
        nwdPendingCallName = "";
        nwdContactsByDigits.clear();
        callback.onCarOemCallUpdated("", "", 0);
    }

    private void clearOemMediaState() {
        oemMediaPlaying = false;
        oemMediaTitle = "";
        oemMediaArtist = "";
        oemMediaAlbum = "";
        oemMediaDurationMs = 0L;
        oemMediaPositionMs = 0L;
    }

    private void nwdBtQueryId3Async() {
        final IBinder bt = nwdBtBinder;
        if (bt == null) return;
        bgExec.execute(() -> nwdBtCallVoid(bt, TX_BT_QUERY_A2DP_ID3));
    }

    @SuppressLint("MissingPermission")
    public boolean isBtAudioAvailable() {
        if (nwdBtA2dpConnected) return true;
        if (oemMediaPlaying || !oemMediaTitle.isEmpty()) return true;
        if (hasBluetoothPermission() && a2dpSinkProxy != null) {
            try {
                List<BluetoothDevice> devs = a2dpSinkProxy.getConnectedDevices();
                if (devs != null && !devs.isEmpty()) return true;
            } catch (Throwable ignored) {}
        }
        return oemBtConnected && !getActiveBtMusicPackage().isEmpty();
    }

    @SuppressLint("MissingPermission")
    public BtAudioSnapshot getBtAudioSnapshot() {
        BtAudioSnapshot s = new BtAudioSnapshot();
        boolean a2dpSinkConn = false;
        String sinkDevName = "";
        if (hasBluetoothPermission() && a2dpSinkProxy != null) {
            try {
                List<BluetoothDevice> devs = a2dpSinkProxy.getConnectedDevices();
                if (devs != null && !devs.isEmpty()) {
                    a2dpSinkConn = true;
                    sinkDevName = safeDevName(devs.get(0));
                }
            } catch (Throwable ignored) {}
        }

        s.available = nwdBtA2dpConnected || a2dpSinkConn || oemMediaPlaying || !oemMediaTitle.isEmpty()
                || (oemBtConnected && !getActiveBtMusicPackage().isEmpty());
        if (!s.available) return s;

        s.playing = oemMediaPlaying;
        String cleanOemName = !isPlaceholderBtName(oemBtDeviceName) ? oemBtDeviceName : "";
        String cleanSinkName = !isPlaceholderBtName(sinkDevName) ? sinkDevName : "";
        PhoneBridgeReceiver.Snapshot brSnap = phoneBridge.getSnapshot();
        String cleanBridgeName = (brSnap.fresh && !isPlaceholderBtName(brSnap.deviceName)) ? brSnap.deviceName : "";
        s.deviceName = !cleanOemName.isEmpty()
                ? cleanOemName
                : (!cleanSinkName.isEmpty() ? cleanSinkName : cleanBridgeName);
        s.title = !oemMediaTitle.isEmpty() ? oemMediaTitle : "Bluetooth Audio";
        if (!oemMediaArtist.isEmpty()) {
            s.artist = oemMediaArtist;
        } else if (!s.deviceName.isEmpty()) {
            s.artist = s.playing ? s.deviceName : (s.deviceName + " - Tap Play");
        } else {
            s.artist = s.playing ? "Connected Phone" : "Tap Play to start Bluetooth music";
        }
        s.album = !oemMediaAlbum.isEmpty() ? oemMediaAlbum : "Bluetooth Audio";
        s.packageName = getActiveBtMusicPackage();
        s.positionMs = oemMediaPositionMs;
        s.durationMs = oemMediaDurationMs;
        s.updateElapsedMs = oemMediaUpdateElapsedMs;
        return s;
    }

    /**
     * Controls Bluetooth Audio directly from DriveOS's Media Player (Play / Pause / Next / Prev).
     * On NWD K2401/K4811: claims MCU BT Music audio source (APP_ID_BT_MUSIC=15), unmutes BT audio,
     * sends BTFeature.playControl, and requests live ID3 metadata.
     * Returns true if handled via native Car Stereo BT Binder (no duplicate media key needed).
     */
    public boolean controlBluetoothAudio(final int action) {
        final IBinder bt = nwdBtBinder;
        if (bt != null) {
            final int cmd;
            if (action == NativeBridge.ACTION_MEDIA_PREV) {
                cmd = NWD_BT_CMD_PREV;
            } else if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                cmd = NWD_BT_CMD_NEXT;
            } else {
                cmd = oemMediaPlaying ? NWD_BT_CMD_PAUSE : NWD_BT_CMD_PLAY;
            }

            if (cmd == NWD_BT_CMD_PLAY || cmd == NWD_BT_CMD_FORCE_PLAY) {
                oemMediaPlaying = true;
            } else if (cmd == NWD_BT_CMD_PAUSE) {
                oemMediaPlaying = false;
            }
            oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();

            bgExec.execute(() -> {
                if (cmd != NWD_BT_CMD_PAUSE) {
                    claimNwdBtMusicSource();
                    nwdBtSetMusicMute(bt, false);
                }
                nwdBtPlayControl(bt, cmd);
                nwdBtCallVoid(bt, TX_BT_QUERY_A2DP_ID3);
            });
            pushOemBtMediaUpdate();
            return true;
        }

        if (platform == Platform.IMOTOR) {
            // Handled here in full: a media key on top of the explicit command would toggle playback twice
            if (action == NativeBridge.ACTION_MEDIA_PREV) {
                sendImotorBtCommand(IMOTOR_CMD_PREV);
            } else if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                sendImotorBtCommand(IMOTOR_CMD_NEXT);
            } else {
                boolean play = !oemMediaPlaying;
                sendImotorBtCommand(play ? IMOTOR_CMD_PLAY : IMOTOR_CMD_PAUSE);
                oemMediaPlaying = play;
                oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();
                pushOemBtMediaUpdate();
            }
            return true;
        }

        // Non-NWD Car Stereos (FYT/SYU, Topway TS, XYAuto, Microntek, AOSP Car):
        sendOemMediaControl(action);
        return false;
    }

    private void claimNwdBtMusicSource() {
        try {
            Intent in = new Intent(ACTION_NWD_APP_IN_OUT);
            in.putExtra("extra_app_id", NWD_APP_ID_BT_MUSIC);
            in.putExtra("extra_app_operation", 1);
            in.putExtra("extra_app_event", 0);
            appCtx.sendBroadcast(in);
        } catch (Throwable ignored) {}
    }

    private void pushOemBtMediaUpdate() {
        BtAudioSnapshot s = getBtAudioSnapshot();
        if (s.available) {
            callback.onCarOemMediaUpdated(
                    s.title,
                    s.artist,
                    s.album,
                    s.packageName,
                    s.playing,
                    s.positionMs,
                    s.durationMs);
        } else {
            callback.onCarOemMediaUpdated("", "", "", "", false, 0L, 0L);
        }
    }

    // -------------------------------------------------------------------------
    // 3. Car Stereo Bluetooth Sink Profiles (HEADSET_CLIENT=16, A2DP_SINK=11) + OEM State
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    public void initCarSinkProfiles() {
        if (!hasBluetoothPermission()) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            if (hfpClientProxy == null) {
                adapter.getProfileProxy(appCtx, sinkProfileListener, PROFILE_HEADSET_CLIENT);
            }
            if (a2dpSinkProxy == null) {
                adapter.getProfileProxy(appCtx, sinkProfileListener, PROFILE_A2DP_SINK);
            }
        } catch (Throwable ignored) {}
    }

    private void closeCarSinkProfiles() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                if (hfpClientProxy != null) {
                    adapter.closeProfileProxy(PROFILE_HEADSET_CLIENT, hfpClientProxy);
                    hfpClientProxy = null;
                }
                if (a2dpSinkProxy != null) {
                    adapter.closeProfileProxy(PROFILE_A2DP_SINK, a2dpSinkProxy);
                    a2dpSinkProxy = null;
                }
            }
        } catch (Throwable ignored) {}
    }

    @SuppressLint("MissingPermission")
    public BtSnapshot queryCarStereoBluetooth() {
        BtSnapshot out = new BtSnapshot();

        // Ensure head-unit NWD BT service stays bound and re-queried when name is still pending
        long nowMono = SystemClock.elapsedRealtime();
        if (nwdBtBinder == null && shouldTryNwdBtService() && (nowMono - lastNwdQueryTriggerMs) >= 8_000L) {
            lastNwdQueryTriggerMs = nowMono;
            bindNwdBtService();
        }

        // 0. Live NWD BTFeature hardware service (K2401 / K4811 / K2501 / K2001)
        if (nwdBtA2dpConnected || nwdBtHfpConnected || nwdBtDevConnected) {
            out.connected = true;
            if (isUsableRemoteBtName(oemBtDeviceName)) {
                out.deviceName = oemBtDeviceName;
            }
            if (!oemBtDeviceAddr.isEmpty()) {
                out.deviceAddress = oemBtDeviceAddr;
            }
            if (out.deviceName.isEmpty() && !out.deviceAddress.isEmpty()) {
                String pairedNm = nwdPairedNamesByMac.get(out.deviceAddress);
                if (isUsableRemoteBtName(pairedNm)) {
                    out.deviceName = pairedNm;
                }
            }
            if (out.deviceName.isEmpty() && nwdBtBinder != null && (nowMono - lastNwdQueryTriggerMs) >= 4_000L) {
                lastNwdQueryTriggerMs = nowMono;
                refreshNwdStateAsync();
            }
        }

        // 1. Official Android Car HEADSET_CLIENT (16) -> connected phone + real HFP battery & cellular signal!
        if (hasBluetoothPermission() && hfpClientProxy != null) {
            try {
                List<BluetoothDevice> devs = hfpClientProxy.getConnectedDevices();
                if (devs != null && !devs.isEmpty()) {
                    BluetoothDevice d = devs.get(0);
                    out.device = d;
                    out.connected = true;
                    String ma = normalizeMac(d.getAddress());
                    if (!ma.isEmpty()) out.deviceAddress = ma;
                    if (out.deviceName.isEmpty()) {
                        String n = safeDevName(d);
                        if (isUsableRemoteBtName(n)) out.deviceName = n;
                    }
                    readHfpClientAgEvents(hfpClientProxy, d, out);
                }
            } catch (Throwable ignored) {}
        }

        // 2. Official Android Car A2DP_SINK (11) -> connected phone streaming Bluetooth audio!
        if (out.device == null && hasBluetoothPermission() && a2dpSinkProxy != null) {
            try {
                List<BluetoothDevice> devs = a2dpSinkProxy.getConnectedDevices();
                if (devs != null && !devs.isEmpty()) {
                    BluetoothDevice d = devs.get(0);
                    out.device = d;
                    out.connected = true;
                    String ma = normalizeMac(d.getAddress());
                    if (!ma.isEmpty()) out.deviceAddress = ma;
                    if (out.deviceName.isEmpty()) {
                        String n = safeDevName(d);
                        if (isUsableRemoteBtName(n)) out.deviceName = n;
                    }
                    if (hfpClientProxy != null) {
                        readHfpClientAgEvents(hfpClientProxy, d, out);
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 3. Merge live OEM Car Stereo Bluetooth broadcast cache & paired MAC->name table
        if (oemBtKnown && oemBtConnected) {
            out.connected = true;
            if (out.deviceName.isEmpty() && isUsableRemoteBtName(oemBtDeviceName)) {
                out.deviceName = oemBtDeviceName;
            }
            if (out.deviceAddress.isEmpty() && !oemBtDeviceAddr.isEmpty()) {
                out.deviceAddress = oemBtDeviceAddr;
            }
            if (out.deviceName.isEmpty() && !out.deviceAddress.isEmpty()) {
                String pairedNm = nwdPairedNamesByMac.get(out.deviceAddress);
                if (isUsableRemoteBtName(pairedNm)) {
                    out.deviceName = pairedNm;
                }
            }
            if (out.deviceName.isEmpty() && isUsableRemoteBtName(nwdBtBroadcastName)) {
                out.deviceName = nwdBtBroadcastName;
            }
            if (out.batteryPct < 0 && oemBtBatteryPct >= 0) {
                out.batteryPct = oemBtBatteryPct;
            }
            if (out.signalBars < 0 && oemBtSignalBars >= 0) {
                out.signalBars = oemBtSignalBars;
            }
        }

        // 3.5 Bridge NWD/OEM MAC address to Android BluetoothDevice for name, HFP AG events & hidden battery
        if (out.connected && out.device == null && !out.deviceAddress.isEmpty() && hasBluetoothPermission()) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null) {
                    BluetoothDevice remote = adapter.getRemoteDevice(out.deviceAddress);
                    if (remote != null) {
                        out.device = remote;
                        if (hfpClientProxy != null) {
                            readHfpClientAgEvents(hfpClientProxy, remote, out);
                        }
                        if (out.batteryPct < 0) {
                            int b = readHiddenDeviceBatteryLevel(remote);
                            if (b >= 0) out.batteryPct = b;
                        }
                        if (out.deviceName.isEmpty()) {
                            String n = safeDevName(remote);
                            if (isUsableRemoteBtName(n)) out.deviceName = n;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 4. Probe read-only OEM SystemProperties & Settings.System/Global/Secure
        //    (never override an authoritative live disconnect from NWD BTFeature / OEM broadcast!)
        if (!(oemBtKnown && !oemBtConnected && !out.connected)) {
            probeOemSettingsAndProps(out);
        }

        // 4.5 Probe read-only OEM Bluetooth App ContentProviders if connected & name still missing
        if (out.connected && out.deviceName.isEmpty() && (nowMono - lastOemProviderProbeMs) >= 10_000L) {
            lastOemProviderProbeMs = nowMono;
            probeOemBtDeviceProviders(out);
        }

        // 5. Fallback: inspect ongoing notification posted by the car stereo's OEM Bluetooth Phone / Service app
        if (!(oemBtKnown && !oemBtConnected && !out.connected)) {
            CarNotificationListener.OemBtNotifInfo info =
                    CarNotificationListener.findOemBluetoothNotification(activeBtPhonePkg, activeBtMusicPkg);
            if (info != null && info.connected) {
                if (!out.connected) {
                    out.connected = true;
                }
                if (out.deviceName.isEmpty() && isUsableRemoteBtName(info.deviceName)) {
                    out.deviceName = info.deviceName;
                }
                if (out.batteryPct < 0 && info.batteryPct >= 0) {
                    out.batteryPct = info.batteryPct;
                }
            }
        }

        // 6. Optional DriveOS Phone Bridge telemetry (strictly optional — head-unit BT app name always wins!)
        PhoneBridgeReceiver.Snapshot br = phoneBridge.getSnapshot();
        if (br.fresh && (out.connected || (!oemBtKnown && "BT SPP".equals(br.transport)))) {
            out.connected = true;
            if (br.batteryPct >= 0) {
                out.batteryPct = br.batteryPct;
            }
            if (br.signalBars >= 0) {
                out.signalBars = br.signalBars;
            }
            if ((out.deviceName.isEmpty() || !isUsableRemoteBtName(out.deviceName))
                    && isUsableRemoteBtName(br.deviceName)) {
                out.deviceName = br.deviceName;
            }
        } else if (out.connected && out.device != null && nwdBtBinder == null) {
            phoneBridge.tryStandardBtSppIfNeeded(out.device);
        }

        if (!out.connected) {
            out.deviceName = "";
            out.deviceAddress = "";
            out.batteryPct = -1;
            out.signalBars = -1;
        }

        return out;
    }

    private void readHfpClientAgEvents(BluetoothProfile proxy, BluetoothDevice dev, BtSnapshot out) {
        try {
            Method m = proxy.getClass().getMethod("getCurrentAgEvents", BluetoothDevice.class);
            Object res = m.invoke(proxy, dev);
            if (res instanceof Bundle) {
                Bundle b = (Bundle) res;
                int bat = b.getInt("android.bluetooth.headsetclient.extra.BATTERY_LEVEL", -1);
                if (bat >= 0 && bat <= 5) {
                    out.batteryPct = Math.min(100, bat * 20);
                } else if (bat > 5 && bat <= 100) {
                    out.batteryPct = bat;
                }
                int netSt = b.getInt("android.bluetooth.headsetclient.extra.NETWORK_STATUS", -1);
                if (netSt == 0 && out.signalBars < 0) {
                    out.signalBars = 0;
                }
                int sig = b.getInt("android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH", -1);
                if (sig >= 0 && sig <= 5) {
                    out.signalBars = mapFiveScaleToFourBars(sig);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void probeOemSettingsAndProps(BtSnapshot out) {
        // NOTE: Never include "bt_state" here — on NWD/OEM ROMs it is BT adapter power state (0..3), NOT connected phone!
        String[] connKeys = {
                "bt_connect_state", "syu_bt_connect", "ts_bt_connect", "xy_bt_connect",
                "nwd_bt_connect", "goc_bt_connect", "hct_bt_connect", "ksw_bt_connect"
        };
        String[] nameKeys = {
                "bt_device_name", "bt_phone_name", "bt_connect_name", "bt_connect_device_name",
                "bt_remote_name", "bt_last_connect_name", "bt_hfp_name", "bt_a2dp_name",
                "nwd_bt_name", "nwd_bt_device_name",
                "syu_bt_name", "syu_bt_phone_name", "fyt_bt_name",
                "ts_bt_name", "tw_bt_name", "bt_conn_name",
                "xy_bt_name", "xyauto_bt_name", "atc_bt_name",
                "goc_bt_name", "hct_bt_name", "mtc_bt_name", "ksw_bt_name"
        };
        String[] addrKeys = {
                "bt_device_addr", "bt_connect_addr", "bt_phone_addr",
                "syu_bt_addr", "ts_bt_addr", "xy_bt_addr", "nwd_bt_addr"
        };
        String[] propNameKeys = {
                "sys.bt.name", "sys.bt.connect.name", "sys.bt.device.name",
                "persist.syu.bt.name", "sys.syu.bt.name", "sys.fyt.bt.name",
                "persist.ts.bt.name", "sys.ts.bt.name", "sys.xy.bt.name",
                "sys.goc.bt.name", "sys.hct.bt.name", "sys.nwd.bt.name"
        };
        String[] batKeys = {"bt_battery", "bt_battery_level", "phone_battery", "nwd_bt_battery", "bt_phone_battery", "syu_bt_battery"};
        String[] sigKeys = {"bt_signal", "bt_signal_level", "phone_signal", "nwd_bt_signal", "bt_phone_signal", "syu_bt_signal"};

        if (!out.connected) {
            for (String k : connKeys) {
                int v = readIntSetting(k, -1);
                if (v == 1 || v == 2) {
                    out.connected = true;
                    break;
                }
            }
        }
        if (!out.connected) {
            String pConn = getSystemProperty("sys.bt.connect");
            if (pConn.isEmpty()) pConn = getSystemProperty("persist.syu.bt.connect");
            if ("1".equals(pConn) || "true".equalsIgnoreCase(pConn)) {
                out.connected = true;
            }
        }
        // Only enrich device name, battery & signal when an active connection is confirmed!
        // Never allow a stale/placeholder Settings string (e.g. "Nobody") to fabricate connected = true.
        if (out.connected && out.deviceAddress.isEmpty()) {
            for (String k : addrKeys) {
                String a = normalizeMac(readStringSetting(k));
                if (!a.isEmpty()) {
                    out.deviceAddress = a;
                    break;
                }
            }
        }
        if (out.connected && out.deviceName.isEmpty() && !out.deviceAddress.isEmpty()) {
            String pairedNm = nwdPairedNamesByMac.get(out.deviceAddress);
            if (isUsableRemoteBtName(pairedNm)) {
                out.deviceName = pairedNm;
            }
        }
        if (out.connected && out.deviceName.isEmpty()) {
            for (String k : nameKeys) {
                String s = sanitizeOemStr(readStringSetting(k));
                if (isUsableRemoteBtName(s)) {
                    out.deviceName = s;
                    break;
                }
            }
        }
        if (out.connected && out.deviceName.isEmpty()) {
            for (String pk : propNameKeys) {
                String pName = sanitizeOemStr(getSystemProperty(pk));
                if (isUsableRemoteBtName(pName)) {
                    out.deviceName = pName;
                    break;
                }
            }
        }
        if (out.connected && out.batteryPct < 0) {
            for (String k : batKeys) {
                int v = readIntSetting(k, -1);
                int pct = parseBatteryToPct(v);
                if (pct >= 0) {
                    out.batteryPct = pct;
                    break;
                }
            }
            if (out.batteryPct < 0) {
                int pb = parseIntOrDefault(getSystemProperty("sys.bt.battery"), -1);
                int pct = parseBatteryToPct(pb);
                if (pct >= 0) out.batteryPct = pct;
            }
        }
        if (out.connected && out.signalBars < 0) {
            for (String k : sigKeys) {
                int v = readIntSetting(k, Integer.MIN_VALUE);
                int bars = parseSignalToBars(v);
                if (bars >= 0) {
                    out.signalBars = bars;
                    break;
                }
            }
            if (out.signalBars < 0) {
                int ps = parseIntOrDefault(getSystemProperty("sys.bt.signal"), Integer.MIN_VALUE);
                int bars = parseSignalToBars(ps);
                if (bars >= 0) out.signalBars = bars;
            }
        }
    }

    private void probeOemBtDeviceProviders(BtSnapshot out) {
        if (!out.connected || !out.deviceName.isEmpty()) return;
        for (String uriStr : OEM_BT_DEVICE_URIS) {
            Cursor c = null;
            try {
                c = appCtx.getContentResolver().query(Uri.parse(uriStr), null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    String fallbackName = "";
                    int scanned = 0;
                    do {
                        scanned++;
                        String nm = sanitizeOemStr(firstNonEmptyColumn(c,
                                "name", "device_name", "bt_name", "phone_name", "remote_name", "dev_name"));
                        String addr = normalizeMac(firstNonEmptyColumn(c,
                                "address", "addr", "mac", "device_address", "bt_addr"));
                        int conn = (int) readLongColumn(c, "connected", "is_connected", "connect_state", "state", "status");
                        if (!addr.isEmpty() && isUsableRemoteBtName(nm)) {
                            nwdPairedNamesByMac.put(addr, nm);
                        }
                        if (isUsableRemoteBtName(nm)) {
                            if ((!out.deviceAddress.isEmpty() && out.deviceAddress.equals(addr)) || conn == 1 || conn == 2) {
                                out.deviceName = nm;
                                if (out.deviceAddress.isEmpty() && !addr.isEmpty()) {
                                    out.deviceAddress = addr;
                                }
                                return;
                            }
                            if (fallbackName.isEmpty()) {
                                fallbackName = nm;
                            }
                        }
                    } while (scanned < 24 && c.moveToNext());
                    if (out.deviceName.isEmpty() && scanned == 1 && !fallbackName.isEmpty()) {
                        out.deviceName = fallbackName;
                        return;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
    }

    public boolean queryOemLastCallFallback() {
        if (!(oemBtConnected || nwdBtHfpConnected || nwdBtA2dpConnected)) {
            return false;
        }
        // Trigger NWD BTFeature contacts + call-log callback if bound
        final IBinder bt = nwdBtBinder;
        if (bt != null && (nwdBtHfpConnected || nwdBtA2dpConnected)) {
            nwdCallLogCaptured = false;
            bgExec.execute(() -> {
                if (nwdContactsByDigits.isEmpty()) {
                    nwdBtCallBool(bt, TX_BT_GET_CONTACT);
                }
                nwdBtCallBool(bt, TX_BT_GET_CALL_LOG);
            });
        }

        for (String uriStr : OEM_CALLLOG_URIS) {
            Cursor c = null;
            try {
                c = appCtx.getContentResolver().query(Uri.parse(uriStr), null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int scanned = 0;
                    do {
                        scanned++;
                        int type = (int) readLongColumn(c, "type", "call_type", "state");
                        // Only received (1) or dialed (2) calls
                        if (type != 1 && type != 2) continue;
                        String num = firstNonEmptyColumn(c, "number", "phone", "phone_number", "call_number", "tel");
                        String name = firstNonEmptyColumn(c, "name", "cached_name", "contact_name", "caller_name");
                        String display = resolveContactOrNumber(name, num);
                        if (isValidCallDisplay(display)) {
                            String dateStr = firstNonEmptyColumn(c, "date_str", "time_str", "call_time");
                            if (dateStr.isEmpty()) {
                                long ms = readLongColumn(c, "date", "time", "timestamp");
                                dateStr = (ms > 0L)
                                        ? new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(ms))
                                        : "";
                            }
                            callback.onCarOemCallUpdated(display, dateStr, type);
                            return true;
                        }
                    } while (scanned < 20 && c.moveToNext());
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
        return false;
    }

    public void sendOemMediaControl(int action) {
        // iMotor follows the standard media key that the caller also dispatches
        if (platform == Platform.IMOTOR) return;
        try {
            int keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            if (action == NativeBridge.ACTION_MEDIA_PREV) keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            else if (action == NativeBridge.ACTION_MEDIA_NEXT) keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;

            switch (platform) {
                case MICRONTEK: {
                    int mtcCode = (action == NativeBridge.ACTION_MEDIA_PREV) ? 298
                            : (action == NativeBridge.ACTION_MEDIA_NEXT ? 299 : 301);
                    Intent i = new Intent("com.microntek.irkeyDown");
                    i.putExtra("keyCode", mtcCode);
                    appCtx.sendBroadcast(i);
                    break;
                }
                case FYT_SYU: {
                    String act = (action == NativeBridge.ACTION_MEDIA_PREV) ? "com.syu.bt.music.prev"
                            : (action == NativeBridge.ACTION_MEDIA_NEXT ? "com.syu.bt.music.next" : "com.syu.bt.music.pp");
                    appCtx.sendBroadcast(new Intent(act));
                    break;
                }
                case TOPWAY_TS: {
                    String act = (action == NativeBridge.ACTION_MEDIA_PREV) ? "com.ts.bt.music.prev"
                            : (action == NativeBridge.ACTION_MEDIA_NEXT ? "com.ts.bt.music.next" : "com.ts.bt.music.playpause");
                    appCtx.sendBroadcast(new Intent(act));
                    break;
                }
                case XYAUTO: {
                    String act = (action == NativeBridge.ACTION_MEDIA_PREV) ? "com.xyauto.bt.music.prev"
                            : (action == NativeBridge.ACTION_MEDIA_NEXT ? "com.xyauto.bt.music.next" : "com.xyauto.bt.music.playpause");
                    appCtx.sendBroadcast(new Intent(act));
                    break;
                }
                default:
                    break;
            }

            String btMusic = getActiveBtMusicPackage();
            if (!btMusic.isEmpty()) {
                long now = SystemClock.uptimeMillis();
                Intent down = new Intent(Intent.ACTION_MEDIA_BUTTON);
                down.setPackage(btMusic);
                down.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
                appCtx.sendBroadcast(down);

                Intent up = new Intent(Intent.ACTION_MEDIA_BUTTON);
                up.setPackage(btMusic);
                up.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
                appCtx.sendBroadcast(up);
            }
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // 4. Raw Binder Clients for NWD SettingService & NWD BTFeature (Zero External JARs)
    // -------------------------------------------------------------------------

    private boolean shouldTryNwdServices() {
        return platform == Platform.NWD
                || readNwdMcuVolumeSetting() >= 0
                || isPkgInstalled(appCtx.getPackageManager(), NWD_SETTING_PKG);
    }

    private void bindNwdSettingService() {
        if (destroyed || nwdSettingBound || nwdSettingBinder != null) return;
        try {
            Intent intent = new Intent();
            intent.setClassName(NWD_SETTING_PKG, NWD_SETTING_CLS);
            try { appCtx.startService(intent); } catch (Throwable ignored) {}
            nwdSettingBound = appCtx.bindService(intent, nwdSettingConn, Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) {
            nwdSettingBound = false;
        }
    }

    private void unbindNwdSettingService() {
        IBinder b = nwdSettingBinder;
        nwdSettingBinder = null;
        if (b != null) {
            nwdSettingRegisterCallback(b, false);
        }
        if (nwdSettingBound) {
            try { appCtx.unbindService(nwdSettingConn); } catch (Throwable ignored) {}
            nwdSettingBound = false;
        }
    }

    private boolean shouldTryNwdBtService() {
        return platform == Platform.NWD
                || isPkgInstalled(appCtx.getPackageManager(), NWD_BT_PKG)
                || isPkgInstalled(appCtx.getPackageManager(), "com.nwd.android.phone")
                || isPkgInstalled(appCtx.getPackageManager(), "com.nwd.bt.music");
    }

    private void bindNwdBtService() {
        if (destroyed || nwdBtBound || nwdBtBinder != null) return;
        boolean ok = false;
        try {
            // 1. Implicit resolution via com.bt.ACTION_START_SERVICE (preferring com.bt.bc03)
            Intent implicit = new Intent(ACTION_NWD_BT_SERVICE);
            List<ResolveInfo> list = appCtx.getPackageManager().queryIntentServices(implicit, 0);
            if (list != null && !list.isEmpty()) {
                ServiceInfo best = null;
                for (ResolveInfo ri : list) {
                    if (ri == null || ri.serviceInfo == null) continue;
                    if (best == null) best = ri.serviceInfo;
                    if (NWD_BT_PKG.equals(ri.serviceInfo.packageName)) {
                        best = ri.serviceInfo;
                        break;
                    }
                }
                if (best != null) {
                    Intent explicit = new Intent(ACTION_NWD_BT_SERVICE);
                    explicit.setComponent(new ComponentName(best.packageName, best.name));
                    try { appCtx.startService(explicit); } catch (Throwable ignored) {}
                    ok = appCtx.bindService(explicit, nwdBtConn, Context.BIND_AUTO_CREATE);
                }
            }
        } catch (Throwable ignored) {}

        // 2. Direct explicit fallback to com.bt.bc03/.BTService (handles ROMs where queryIntentServices omits it)
        if (!ok && shouldTryNwdBtService()) {
            try {
                Intent direct = new Intent(ACTION_NWD_BT_SERVICE);
                direct.setComponent(new ComponentName(NWD_BT_PKG, NWD_BT_CLS));
                try { appCtx.startService(direct); } catch (Throwable ignored) {}
                ok = appCtx.bindService(direct, nwdBtConn, Context.BIND_AUTO_CREATE);
            } catch (Throwable ignored) {}
        }

        // 3. Package-scoped fallback to com.bt.bc03
        if (!ok && shouldTryNwdBtService()) {
            try {
                Intent pkgScoped = new Intent(ACTION_NWD_BT_SERVICE);
                pkgScoped.setPackage(NWD_BT_PKG);
                try { appCtx.startService(pkgScoped); } catch (Throwable ignored) {}
                ok = appCtx.bindService(pkgScoped, nwdBtConn, Context.BIND_AUTO_CREATE);
            } catch (Throwable ignored) {}
        }

        nwdBtBound = ok;
        if (!ok && !destroyed && shouldTryNwdBtService()) {
            mainHandler.removeCallbacks(reconnectNwdServicesRunnable);
            mainHandler.postDelayed(reconnectNwdServicesRunnable, 8_000L);
        }
    }

    private void unbindNwdBtService() {
        IBinder b = nwdBtBinder;
        nwdBtBinder = null;
        if (b != null) {
            nwdBtRegisterPimCallback(b, false);
            nwdBtRegisterSppCallback(b, false);
        }
        if (nwdBtBound) {
            try { appCtx.unbindService(nwdBtConn); } catch (Throwable ignored) {}
            nwdBtBound = false;
        }
    }

    private boolean nwdSettingSetAudioParam(IBinder binder, int type, int value) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_NWD_SETTING);
            data.writeInt(type);
            data.writeInt(value);
            if (binder.transact(TX_NWD_SET_AUDIO_PARAM, data, reply, 0)) {
                reply.readException();
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    private int nwdSettingGetAudioParam(IBinder binder, int type) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_NWD_SETTING);
            data.writeInt(type);
            if (binder.transact(TX_NWD_GET_AUDIO_PARAM, data, reply, 0)) {
                reply.readException();
                return reply.readInt();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return -1;
    }

    private void nwdSettingRegisterCallback(IBinder binder, boolean register) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_NWD_SETTING);
            data.writeStrongBinder(nwdAudioCallbackBinder);
            binder.transact(register ? TX_NWD_REG_AUDIO_CB : TX_NWD_UNREG_AUDIO_CB, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void nwdBtRegisterPimCallback(IBinder binder, boolean register) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeStrongBinder(nwdBtPimCallbackBinder);
            binder.transact(register ? TX_BT_REG_PIM_CB : TX_BT_UNREG_PIM_CB, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void nwdBtRegisterSppCallback(IBinder binder, boolean register) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeStrongBinder(nwdBtSppCallbackBinder);
            binder.transact(register ? TX_BT_REG_SPP_CB : TX_BT_UNREG_SPP_CB, data, reply, 0);
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void nwdBtSppConnect(IBinder binder, String address) {
        if (binder == null || address == null || address.isEmpty()) return;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeString(address);
            if (binder.transact(TX_BT_SPP_CONNECT, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private boolean nwdBtCallBool(IBinder binder, int txCode) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            if (binder.transact(txCode, data, reply, 0)) {
                reply.readException();
                return reply.readInt() != 0;
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }

    private void nwdBtCallVoid(IBinder binder, int txCode) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            if (binder.transact(txCode, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void nwdBtPlayControl(IBinder binder, int cmd) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeInt(cmd);
            if (binder.transact(TX_BT_PLAY_CONTROL, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void nwdBtSetMusicMute(IBinder binder, boolean mute) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeInt(mute ? 1 : 0);
            if (binder.transact(TX_BT_SET_MUSIC_MUTE, data, reply, 0)) {
                reply.readException();
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private String nwdBtCallString(IBinder binder, int txCode) {
        if (binder == null) return "";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            if (binder.transact(txCode, data, reply, 0)) {
                reply.readException();
                return sanitizeOemStr(reply.readString());
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return "";
    }

    private String[] nwdBtGetConnectedDevice(IBinder binder) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            if (binder.transact(TX_BT_GET_CONNECT_DEV, data, reply, 0)) {
                reply.readException();
                if (reply.readInt() != 0) {
                    String first = sanitizeOemStr(reply.readString());
                    String second = sanitizeOemStr(reply.readString());
                    // Handle both (address, name) and swapped (name, address) Parcelable orders on NWD variants
                    if (normalizeMac(first).isEmpty() && !normalizeMac(second).isEmpty()) {
                        return new String[]{second, first};
                    }
                    return new String[]{first, second};
                }
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return new String[]{"", ""};
    }

    private String nwdBtGetRemoteDeviceName(IBinder binder, String address) {
        if (binder == null || address == null || address.isEmpty()) return "";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESC_BT_FEATURE);
            data.writeString(address);
            if (binder.transact(TX_BT_GET_REMOTE_NAME, data, reply, 0)) {
                reply.readException();
                return sanitizeOemStr(reply.readString());
            }
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
        return "";
    }

    private String[] extractNwdIntentDeviceInfo(Intent intent) {
        String addr = "";
        String name = "";
        if (intent == null) return new String[]{"", ""};
        try {
            String[] parcelKeys = {"extra_pair_device", "extra_bt_device", "device"};
            for (String pk : parcelKeys) {
                Object obj = null;
                try { obj = intent.getParcelableExtra(pk); } catch (Throwable ignored) {}
                if (obj instanceof BTDevice) {
                    BTDevice bd = (BTDevice) obj;
                    String a = sanitizeOemStr(bd.address);
                    String n = sanitizeOemStr(bd.name);
                    if (normalizeMac(a).isEmpty() && !normalizeMac(n).isEmpty()) {
                        String tmp = a; a = n; n = tmp;
                    }
                    String ma = normalizeMac(a);
                    if (!ma.isEmpty() && addr.isEmpty()) addr = ma;
                    if (isUsableRemoteBtName(n) && name.isEmpty()) name = n;
                } else if (obj instanceof BluetoothDevice) {
                    BluetoothDevice bd = (BluetoothDevice) obj;
                    String ma = normalizeMac(bd.getAddress());
                    if (!ma.isEmpty() && addr.isEmpty()) addr = ma;
                    String n = sanitizeOemStr(safeDevName(bd));
                    if (isUsableRemoteBtName(n) && name.isEmpty()) name = n;
                }
            }
            BluetoothDevice sysDev = null;
            try { sysDev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE); } catch (Throwable ignored) {}
            if (sysDev != null) {
                String ma = normalizeMac(sysDev.getAddress());
                if (!ma.isEmpty() && addr.isEmpty()) addr = ma;
                String n = sanitizeOemStr(safeDevName(sysDev));
                if (isUsableRemoteBtName(n) && name.isEmpty()) name = n;
            }
            Bundle ex = intent.getExtras();
            if (ex != null) {
                if (addr.isEmpty()) {
                    addr = normalizeMac(firstStringExtra(ex,
                            "extra_bt_device_address", "extra_bt_addr",
                            "key_hfp_info_addr", "key_a2dp_info_addr",
                            "device_address", "bt_addr", "address", "mac"));
                }
                if (name.isEmpty()) {
                    String cand = sanitizeOemStr(firstStringExtra(ex,
                            "extra_bt_device_name", "extra_bt_name",
                            "key_hfp_info_name", "key_a2dp_info_name",
                            "extra_conn_devicename", "device_name", "bt_name",
                            "dev_name", "phone_name", "remote_name", "name"));
                    if (isUsableRemoteBtName(cand)) {
                        name = cand;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return new String[]{addr, name};
    }

    private void applyNwdIntentDeviceHints(Intent intent) {
        String[] info = extractNwdIntentDeviceInfo(intent);
        String da = info[0];
        String dn = info[1];
        if (!da.isEmpty() && isUsableRemoteBtName(dn)) {
            nwdPairedNamesByMac.put(da, dn);
        }
        if (isUsableRemoteBtName(dn)) {
            nwdBtBroadcastName = dn;
            if (oemBtConnected) {
                oemBtDeviceName = dn;
            }
        }
        if (!da.isEmpty() && oemBtConnected) {
            oemBtDeviceAddr = da;
            if (isPlaceholderBtName(oemBtDeviceName)) {
                String pairedNm = nwdPairedNamesByMac.get(da);
                if (isUsableRemoteBtName(pairedNm)) {
                    oemBtDeviceName = pairedNm;
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal Broadcast Parsing & Platform Detection Helpers
    // -------------------------------------------------------------------------

    private void parseOemBtExtras(Bundle ex) {
        boolean changed = false;
        String name = firstStringExtra(ex, "extra_bt_device_name", "device_name", "bt_name", "dev_name", "phone_name", "remote_name", "name");
        if (!isPlaceholderBtName(name)) {
            oemBtDeviceName = name;
            changed = true;
        }
        String addr = normalizeMac(firstStringExtra(ex, "extra_bt_device_address", "device_address", "bt_addr", "address", "mac"));
        if (!addr.isEmpty()) {
            oemBtDeviceAddr = addr;
        }

        if (ex.containsKey("connected") || ex.containsKey("bt_connected") || ex.containsKey("is_connected")) {
            boolean c = ex.getBoolean("connected",
                    ex.getBoolean("bt_connected", ex.getBoolean("is_connected", oemBtConnected)));
            oemBtKnown = true;
            if (!c) {
                clearOemBtDisconnectedState();
            } else {
                oemBtConnected = true;
            }
            changed = true;
        } else {
            int st = firstIntExtra(ex, -1, "connect_state", "bt_state", "state", "status");
            if (st >= 0) {
                oemBtKnown = true;
                if (st < 1) {
                    clearOemBtDisconnectedState();
                } else {
                    oemBtConnected = true;
                }
                changed = true;
            }
        }

        int bat = firstIntExtra(ex, -1,
                "extra_bt_battery", "extra_battery", "battery", "battery_level", "bat", "batt", "battchg", "bt_battery", "phone_battery");
        int batPct = parseBatteryToPct(bat);
        if (batPct >= 0) {
            oemBtBatteryPct = batPct;
            oemBtKnown = true;
            oemBtConnected = true;
            changed = true;
        }

        int sig = firstIntExtra(ex, Integer.MIN_VALUE,
                "extra_bt_signal", "extra_signal", "extra_bt_device_signal",
                "signal", "signal_level", "sig_level", "sig", "signal_strength", "network_signal",
                "bt_signal", "phone_signal", "rssi");
        int sigBars = parseSignalToBars(sig);
        if (sigBars >= 0) {
            oemBtSignalBars = sigBars;
            oemBtKnown = true;
            oemBtConnected = true;
            changed = true;
        }

        if (changed) {
            callback.onCarBtTelemetryUpdated();
        }
    }

    private void parseOemMusicExtras(Bundle ex) {
        String title = firstStringExtra(ex, "extra_avrcp_id3_title", "title", "track", "song", "music_title", "bt_title", "name");
        String artist = firstStringExtra(ex, "extra_avrcp_id3_artist", "artist", "singer", "music_artist", "bt_artist");
        String album = firstStringExtra(ex, "extra_avrcp_id3_album", "album", "music_album", "bt_album");

        boolean hasPlayField = ex.containsKey("playing") || ex.containsKey("is_playing")
                || ex.containsKey("play_state") || ex.containsKey("state");
        boolean playing = oemMediaPlaying;
        if (ex.containsKey("playing")) {
            playing = ex.getBoolean("playing", playing);
        } else if (ex.containsKey("is_playing")) {
            playing = ex.getBoolean("is_playing", playing);
        } else {
            int ps = firstIntExtra(ex, -1, "play_state", "state");
            if (ps >= 0) playing = (ps == 1 || ps == 3);
        }

        long dur = firstLongExtra(ex, -1L, "duration", "total_time", "total");
        long pos = firstLongExtra(ex, -1L, "position", "cur_time", "current");

        // Unpack AOSP Car AVRCP-Controller MediaMetadata & PlaybackState parcelables safely
        try {
            Object metaObj = ex.get("android.bluetooth.avrcp-controller.profile.extra.METADATA");
            if (!(metaObj instanceof MediaMetadata)) {
                metaObj = ex.get("metadata");
            }
            if (metaObj instanceof MediaMetadata) {
                MediaMetadata mm = (MediaMetadata) metaObj;
                String mt = mm.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (mt != null && !mt.trim().isEmpty()) title = mt.trim();
                String ma = mm.getString(MediaMetadata.METADATA_KEY_ARTIST);
                if (ma != null && !ma.trim().isEmpty()) artist = ma.trim();
                String mal = mm.getString(MediaMetadata.METADATA_KEY_ALBUM);
                if (mal != null && !mal.trim().isEmpty()) album = mal.trim();
                long md = mm.getLong(MediaMetadata.METADATA_KEY_DURATION);
                if (md > 0L) dur = md;
            }
            Object pbObj = ex.get("android.bluetooth.avrcp-controller.profile.extra.PLAYBACK");
            if (!(pbObj instanceof PlaybackState)) {
                pbObj = ex.get("playback_state");
            }
            if (pbObj instanceof PlaybackState) {
                PlaybackState pb = (PlaybackState) pbObj;
                hasPlayField = true;
                int st = pb.getState();
                playing = (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING);
                if (pb.getPosition() >= 0L) pos = pb.getPosition();
            }
        } catch (Throwable ignored) {}

        if (title.isEmpty() && artist.isEmpty() && !hasPlayField && dur < 0L) {
            return;
        }
        if (!title.isEmpty()) oemMediaTitle = title;
        if (!artist.isEmpty()) oemMediaArtist = artist;
        if (!album.isEmpty()) oemMediaAlbum = album;
        oemMediaPlaying = playing;
        if (dur > 0L) oemMediaDurationMs = (dur < 10000L) ? dur * 1000L : dur;
        if (pos >= 0L) oemMediaPositionMs = (oemMediaDurationMs > 0L && pos < 10000L && pos * 1000L <= oemMediaDurationMs) ? pos * 1000L : pos;
        oemMediaUpdateElapsedMs = SystemClock.elapsedRealtime();

        pushOemBtMediaUpdate();
    }

    private void parseOemCallExtras(Bundle ex) {
        if (!(oemBtConnected || nwdBtHfpConnected || nwdBtA2dpConnected)) return;
        int type = firstIntExtra(ex, 1, "call_type", "direction");
        if (type != 1 && type != 2) return;
        String num = firstStringExtra(ex, "extra_phone_number", "phone_number", "call_number", "tel");
        String cname = firstStringExtra(ex, "extra_phone_name", "caller_name", "call_name", "contact_name");
        String display = resolveContactOrNumber(cname, num);
        if (!isValidCallDisplay(display)) return;
        long nowMs = System.currentTimeMillis();
        nwdLatestCallEpochMs = nowMs;
        String dateStr = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(nowMs));
        callback.onCarOemCallUpdated(display, dateStr, type);
    }

    private void registerReceivers() {
        if (!receiversRegistered) {
            try {
                IntentFilter f = new IntentFilter();
                for (String act : OEM_BT_AND_MEDIA_ACTIONS) {
                    f.addAction(act);
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(carStereoReceiver, f, Context.RECEIVER_EXPORTED);
                } else {
                    appCtx.registerReceiver(carStereoReceiver, f);
                }
                receiversRegistered = true;
            } catch (Throwable ignored) {}
        }
        if (!volumeObserverRegistered) {
            try {
                appCtx.getContentResolver().registerContentObserver(
                        Settings.System.CONTENT_URI, true, systemVolumeObserver);
                volumeObserverRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterReceivers() {
        if (receiversRegistered) {
            try {
                appCtx.unregisterReceiver(carStereoReceiver);
            } catch (Throwable ignored) {}
            receiversRegistered = false;
        }
        if (volumeObserverRegistered) {
            try {
                appCtx.getContentResolver().unregisterContentObserver(systemVolumeObserver);
            } catch (Throwable ignored) {}
            volumeObserverRegistered = false;
        }
    }

    private int readNwdMcuVolumeSetting() {
        try {
            return Settings.System.getInt(appCtx.getContentResolver(), NWD_SETTING_MCU_VOL, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int toVolumePct(int cur, int max) {
        int m = Math.max(1, max);
        return Math.max(0, Math.min(100, Math.round((cur * 100f) / m)));
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < 31
                || appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private String safeDevName(BluetoothDevice d) {
        if (d == null) return "";
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                String alias = sanitizeOemStr(d.getAlias());
                if (isUsableRemoteBtName(alias)) return alias;
            } catch (Throwable ignored) {}
        }
        try {
            String n = sanitizeOemStr(d.getName());
            if (!n.isEmpty()) return n;
            String a = d.getAddress();
            return a == null ? "" : a;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private int readIntSetting(String key, int fallback) {
        try {
            int v = Settings.System.getInt(appCtx.getContentResolver(), key, Integer.MIN_VALUE);
            if (v != Integer.MIN_VALUE) return v;
        } catch (Throwable ignored) {}
        try {
            int v = Settings.Global.getInt(appCtx.getContentResolver(), key, Integer.MIN_VALUE);
            if (v != Integer.MIN_VALUE) return v;
        } catch (Throwable ignored) {}
        try {
            int v = Settings.Secure.getInt(appCtx.getContentResolver(), key, Integer.MIN_VALUE);
            if (v != Integer.MIN_VALUE) return v;
        } catch (Throwable ignored) {}
        return fallback;
    }

    private String readStringSetting(String key) {
        try {
            String s = Settings.System.getString(appCtx.getContentResolver(), key);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        } catch (Throwable ignored) {}
        try {
            String s = Settings.Global.getString(appCtx.getContentResolver(), key);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        } catch (Throwable ignored) {}
        try {
            String s = Settings.Secure.getString(appCtx.getContentResolver(), key);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        } catch (Throwable ignored) {}
        return "";
    }

    public boolean isLocalHeadUnitBtName(String candidate) {
        String c = sanitizeOemStr(candidate);
        if (c.isEmpty()) return false;
        String local = nwdLocalBtName;
        if (!local.isEmpty() && c.equalsIgnoreCase(local)) return true;
        try {
            BluetoothAdapter adapter = hasBluetoothPermission() ? BluetoothAdapter.getDefaultAdapter() : null;
            if (adapter != null) {
                String adapterName = sanitizeOemStr(adapter.getName());
                if (!adapterName.isEmpty() && c.equalsIgnoreCase(adapterName)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean isUsableRemoteBtName(String raw) {
        String s = sanitizeOemStr(raw);
        return !isPlaceholderBtName(s) && !isLocalHeadUnitBtName(s);
    }

    public static String stripMacColons(String mac) {
        String norm = normalizeMac(mac);
        return norm.isEmpty() ? "" : norm.replace(":", "");
    }

    public static String sanitizeOemStr(String raw) {
        if (raw == null) return "";
        int nul = raw.indexOf('\0');
        String s = (nul >= 0) ? raw.substring(0, nul) : raw;
        return s.trim();
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            return val != null ? val.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Platform detectPlatform(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        try {
            if (Settings.System.getInt(ctx.getContentResolver(), NWD_SETTING_MCU_VOL, -1) >= 0) {
                return Platform.NWD;
            }
        } catch (Throwable ignored) {}
        if (isPkgInstalled(pm, NWD_SETTING_PKG)
                || isPkgInstalled(pm, "com.nwd.android.phone")
                || isPkgInstalled(pm, "com.nwd.bt.music")
                || isPkgInstalled(pm, "com.nwd.radio")
                || isPkgInstalled(pm, "com.nwd.bt")
                || isPkgInstalled(pm, "com.nwd.statusbarbottom")
                || isPkgInstalled(pm, "nwd.launcher.default")) {
            return Platform.NWD;
        }
        if (isPkgInstalled(pm, IMOTOR_BT_MUSIC_PKG) || isPkgInstalled(pm, "com.imotor.ams")
                || isPkgInstalled(pm, "com.imotor.phoneconnect")) {
            return Platform.IMOTOR;
        }
        if (isPkgInstalled(pm, "com.syu.ms") || isPkgInstalled(pm, "com.syu.bt")
                || isPkgInstalled(pm, "com.fyt.bt") || isPkgInstalled(pm, "com.syu.canbus")) {
            return Platform.FYT_SYU;
        }
        if (isPkgInstalled(pm, "com.ts.MainUI") || isPkgInstalled(pm, "com.ts.bt")
                || isPkgInstalled(pm, "com.tw.bt") || isPkgInstalled(pm, "com.tw.service")
                || isPkgInstalled(pm, "com.forfan.carassistant")) {
            return Platform.TOPWAY_TS;
        }
        if (isPkgInstalled(pm, "com.xyauto.bt") || isPkgInstalled(pm, "com.xyauto.Settings")
                || isPkgInstalled(pm, "com.atc.bt") || isPkgInstalled(pm, "com.autochips.bluetooth")
                || isPkgInstalled(pm, "com.goodocom.gocsdk")) {
            return Platform.XYAUTO;
        }
        if (isPkgInstalled(pm, "com.microntek.bluetooth") || isPkgInstalled(pm, "com.microntek.bt")
                || isPkgInstalled(pm, "com.hct.bt") || isPkgInstalled(pm, "android.microntek.service")) {
            return Platform.MICRONTEK;
        }
        if (isPkgInstalled(pm, "com.qf.bt") || isPkgInstalled(pm, "com.qf.eq")
                || isPkgInstalled(pm, "com.qf.framework")) {
            return Platform.QF;
        }
        if (isPkgInstalled(pm, "com.wits.ksw") || isPkgInstalled(pm, "com.wits.pms")) {
            return Platform.KSW;
        }
        return Platform.GENERIC_CAR;
    }

    private static boolean isPkgInstalled(PackageManager pm, String pkg) {
        try {
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isValidCallDisplay(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.isEmpty() || isPlaceholderBtName(s)) return false;
        String low = s.toLowerCase(Locale.US);
        if ("private".equals(low) || "private number".equals(low)
                || "withheld".equals(low) || "blocked".equals(low)
                || "anonymous".equals(low) || "quick dial".equals(low)
                || "tap to call".equals(low) || "-1".equals(low)
                || "-2".equals(low) || "-3".equals(low)) {
            return false;
        }
        int letters = 0;
        int digits = 0;
        boolean hasDialSymbol = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
            } else if (c >= '0' && c <= '9') {
                digits++;
            } else if (c == '*' || c == '#') {
                hasDialSymbol = true;
            }
        }
        // Valid saved contact name (any Thai/Latin/Unicode letters) OR valid >=3-digit phone number (rejects bare "5"/"0"/"1")
        return letters >= 1 || digits >= 3 || (hasDialSymbol && digits >= 1);
    }

    private String resolveContactOrNumber(String name, String number) {
        String cleanName = safeStr(name);
        if (!isPlaceholderBtName(cleanName) && isValidCallDisplay(cleanName)) {
            return cleanName;
        }
        String cleanNum = safeStr(number);
        String key = digitsKey(cleanNum);
        if (!key.isEmpty()) {
            String mapped = nwdContactsByDigits.get(key);
            if (mapped != null && !mapped.isEmpty()) {
                return mapped;
            }
        }
        return isValidCallDisplay(cleanNum) ? cleanNum : "";
    }

    private static String digitsKey(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        if (sb.length() < 6) return "";
        return (sb.length() > 9) ? sb.substring(sb.length() - 9) : sb.toString();
    }

    private static long parsePbapEpochMs(String raw) {
        if (raw == null) return 0L;
        String s = raw.trim();
        if (s.length() < 8) return 0L;
        String[] patterns = {
                "yyyyMMdd'T'HHmmss",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy/MM/dd HH:mm:ss",
                "yyyy-MM-dd HH:mm",
                "yyyy/MM/dd HH:mm",
                "yyyyMMddHHmmss"
        };
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setLenient(false);
                Date d = f.parse(s);
                if (d != null && d.getTime() > 946684800000L) {
                    return d.getTime();
                }
            } catch (Throwable ignored) {}
        }
        return 0L;
    }

    private static String formatCallDateExtra(String rawExtra, long parsedTs) {
        if (parsedTs > 0L) {
            return new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(parsedTs));
        }
        if (rawExtra != null && rawExtra.contains(":")) {
            String s = rawExtra.trim();
            if (s.length() <= 20) return s;
        }
        return "";
    }

    public static boolean isPlaceholderBtName(String raw) {
        if (raw == null) return true;
        String s = raw.trim();
        if (s.isEmpty()) return true;
        String low = s.toLowerCase(Locale.US);
        return "nobody".equals(low)
                || "not provided".equals(low)
                || "null".equals(low)
                || "none".equals(low)
                || "unknown".equals(low)
                || "<unknown>".equals(low)
                || "no device".equals(low)
                || "no-device".equals(low)
                || "no devices".equals(low)
                || "no-devices".equals(low)
                || "phone connected".equals(low)
                || "not connected".equals(low)
                || "disconnected".equals(low)
                || "00:00:00:00:00:00".equals(low)
                || "ff:ff:ff:ff:ff:ff".equals(low)
                || "000000000000".equals(low)
                || "ffffffffffff".equals(low)
                || !normalizeMac(s).isEmpty();
    }

    public static String normalizeMac(String raw) {
        if (raw == null) return "";
        StringBuilder hex = new StringBuilder(12);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f')) {
                hex.append(Character.toUpperCase(c));
            } else if (c != ':' && c != '-' && c != ' ') {
                return "";
            }
        }
        if (hex.length() != 12) return "";
        String flat = hex.toString();
        if ("000000000000".equals(flat) || "FFFFFFFFFFFF".equals(flat)) return "";
        return flat.substring(0, 2) + ":" + flat.substring(2, 4) + ":" + flat.substring(4, 6) + ":"
                + flat.substring(6, 8) + ":" + flat.substring(8, 10) + ":" + flat.substring(10, 12);
    }

    public static int readHiddenDeviceBatteryLevel(BluetoothDevice dev) {
        if (dev == null) return -1;
        try {
            Method m = dev.getClass().getMethod("getBatteryLevel");
            Object res = m.invoke(dev);
            if (res instanceof Integer) {
                int v = (Integer) res;
                if (v >= 0 && v <= 100) return v;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int parseBatteryToPct(int v) {
        if (v >= 0 && v <= 5) return Math.min(100, v * 20);
        if (v > 5 && v <= 100) return v;
        return -1;
    }

    private static int parseSignalToBars(int v) {
        if (v >= 0 && v <= 5) return mapFiveScaleToFourBars(v);
        if (v < 0 && v > -120) {
            return (v >= -60) ? 4 : (v >= -72 ? 3 : (v >= -84 ? 2 : (v >= -96 ? 1 : 0)));
        }
        return -1;
    }

    private static int parseIntOrDefault(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int mapFiveScaleToFourBars(int level0to5) {
        if (level0to5 <= 0) return 0;
        if (level0to5 == 1) return 1;
        if (level0to5 == 2) return 2;
        if (level0to5 == 3) return 3;
        return 4;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstStringExtra(Bundle b, String... keys) {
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

    private static int firstIntExtra(Bundle b, int fallback, String... keys) {
        for (String k : keys) {
            if (!b.containsKey(k)) continue;
            Object o = b.get(k);
            if (o instanceof Number) return ((Number) o).intValue();
            if (o != null) {
                try {
                    return Integer.parseInt(o.toString().trim());
                } catch (Throwable ignored) {}
            }
        }
        return fallback;
    }

    private static long firstLongExtra(Bundle b, long fallback, String... keys) {
        for (String k : keys) {
            if (!b.containsKey(k)) continue;
            Object o = b.get(k);
            if (o instanceof Number) return ((Number) o).longValue();
            if (o != null) {
                try {
                    return Long.parseLong(o.toString().trim());
                } catch (Throwable ignored) {}
            }
        }
        return fallback;
    }

    private static String firstNonEmptyColumn(Cursor c, String... cols) {
        for (String name : cols) {
            int idx = c.getColumnIndex(name);
            if (idx >= 0) {
                String v = c.getString(idx);
                if (v != null && !v.trim().isEmpty()) return v.trim();
            }
        }
        return "";
    }

    private static long readLongColumn(Cursor c, String... cols) {
        for (String name : cols) {
            int idx = c.getColumnIndex(name);
            if (idx >= 0) {
                try {
                    return c.getLong(idx);
                } catch (Throwable ignored) {}
            }
        }
        return 0L;
    }
}
