package com.rustcar.phonebridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ultra-low-power, always-on background foreground service on the phone that syncs live
 * Battery %, 4G/5G Cellular Signal bars, Device Name, and Latest Received/Dialed Call
 * to DriveOS Launcher on the Android Car Stereo.
 *
 * Power architecture:
 *   - Away from car (Standby): 0 timers, 0 periodic heartbeats, 0 UDP broadcasts, 0 SQLite queries.
 *     Only passive kernel-blocking waits on UDP port 45918 (soTimeout=0) and BT RFCOMM accept().
 *   - In car (Active, triggered instantly by DriveOS ping, BT SPP accept, BT ACL, or Hotspot up):
 *     Event-driven push on real telemetry changes + gentle 25s lightweight unicast keepalive
 *     (no CallLog polling, no broadcast storms).
 *   - Survives OEM task-kill / Recents swipe via START_STICKY + onTaskRemoved AlarmManager revive.
 */
public final class BridgeService extends Service {

    public static final String ACTION_START = "com.rustcar.phonebridge.START";
    public static final String ACTION_STOP = "com.rustcar.phonebridge.STOP";
    public static final String ACTION_SEND_NOW = "com.rustcar.phonebridge.SEND_NOW";
    public static final String ACTION_REVIVE = "com.rustcar.phonebridge.REVIVE";

    private static final String CHANNEL_ID = "driveos_bridge_channel";
    private static final int NOTIF_ID = 45917;
    private static final long ACTIVE_KEEPALIVE_MS = 12_000L;
    private static final long CAR_PEER_TTL_MS = 60_000L;

    public interface UiListener {
        void onBridgeStateUpdated();
    }

    public static final class Status {
        public final boolean running;
        public final int batteryPct;
        public final int signalBars;
        public final boolean charging;
        public final String deviceName;
        public final String transportLabel;
        public final String peerLabel;
        public final String latestCallDisplay;
        public final String latestCallDate;
        public final long lastSendWallMs;

        Status(
                boolean running,
                int batteryPct,
                int signalBars,
                boolean charging,
                String deviceName,
                String transportLabel,
                String peerLabel,
                String latestCallDisplay,
                String latestCallDate,
                long lastSendWallMs) {
            this.running = running;
            this.batteryPct = batteryPct;
            this.signalBars = signalBars;
            this.charging = charging;
            this.deviceName = deviceName;
            this.transportLabel = transportLabel;
            this.peerLabel = peerLabel;
            this.latestCallDisplay = latestCallDisplay;
            this.latestCallDate = latestCallDate;
            this.lastSendWallMs = lastSendWallMs;
        }
    }

    private static volatile boolean sRunning = false;
    private static volatile int sBatPct = -1;
    private static volatile int sSigBars = -1;
    private static volatile boolean sCharging = false;
    private static volatile String sDeviceName = "";
    private static volatile String sTransportLabel = "Stopped";
    private static volatile String sPeerLabel = "";
    private static volatile String sCallDisplay = "";
    private static volatile String sCallDate = "";
    private static volatile int sCallType = 0;
    private static volatile long sLastSendWallMs = 0L;
    private static volatile UiListener sUiListener;

    public static void setUiListener(UiListener l) {
        sUiListener = l;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static Status getStatus() {
        return new Status(
                sRunning,
                sBatPct,
                sSigBars,
                sCharging,
                sDeviceName,
                sTransportLabel,
                sPeerLabel,
                sCallDisplay,
                sCallDate,
                sLastSendWallMs);
    }

    public static void startCompat(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), BridgeService.class);
        i.setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.getApplicationContext().startForegroundService(i);
            } else {
                ctx.getApplicationContext().startService(i);
            }
        } catch (Throwable ignored) {}
    }

    public static void stopCompat(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), BridgeService.class);
        i.setAction(ACTION_STOP);
        try {
            ctx.getApplicationContext().startService(i);
        } catch (Throwable ignored) {}
    }

    public static void sendNowCompat(Context ctx) {
        if (!sRunning) return;
        Intent i = new Intent(ctx.getApplicationContext(), BridgeService.class);
        i.setAction(ACTION_SEND_NOW);
        try {
            ctx.getApplicationContext().startService(i);
        } catch (Throwable ignored) {}
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private final Object btWakeLock = new Object();
    private TelemetryReader telemetry;
    private ConnectivityManager connectivityManager;

    private volatile boolean active = false;
    private volatile boolean linkReceiversRegistered = false;
    private volatile boolean netCallbackRegistered = false;
    private volatile DatagramSocket pingSocket;
    private volatile InetAddress lastCarIp;
    private volatile long lastCarPingElapsedMs = 0L;

    private volatile BluetoothServerSocket btServerSocket;
    private volatile BluetoothSocket activeSppClient;
    private volatile OutputStream activeSppOut;
    private volatile String activeSppPeerName = "";
    private String lastNotifContent = "";

    private final BroadcastReceiver linkEventsReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!active || intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(act)) {
                int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (st == BluetoothAdapter.STATE_ON) {
                    wakeBtServerWaiter();
                } else if (st == BluetoothAdapter.STATE_OFF || st == BluetoothAdapter.STATE_TURNING_OFF) {
                    closeActiveSppClient();
                    updateTransportLabels();
                    notifyUiAndNotificationIfChanged();
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(act)) {
                wakeBtServerWaiter();
                // Single quick handshake push when car Bluetooth connects
                ioExec.execute(() -> {
                    if (telemetry != null) telemetry.refreshAllNow();
                    transmitCurrentTelemetry(true);
                });
            } else if ("android.net.wifi.WIFI_AP_STATE_CHANGED".equals(act)) {
                int apState = intent.getIntExtra("wifi_state", 0);
                // 13 = WIFI_AP_STATE_ENABLED -> Hotspot just turned on; do 1 handshake broadcast
                if (apState == 13) {
                    mainHandler.postDelayed(() -> {
                        if (!active) return;
                        ioExec.execute(() -> {
                            if (telemetry != null) telemetry.refreshLightweightNow();
                            transmitCurrentTelemetry(true);
                        });
                    }, 1200L);
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            if (!active) return;
            // One lightweight handshake when joining car Wi-Fi / Hotspot
            ioExec.execute(() -> {
                if (telemetry != null) telemetry.refreshLightweightNow();
                transmitCurrentTelemetry(true);
            });
        }
    };

    private final Runnable debouncedPushRunnable = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            syncStaticTelemetryFields();
            if (isCarActive()) {
                ioExec.execute(() -> transmitCurrentTelemetry(false));
            } else {
                // Standby mode: update UI only without waking network radios
                notifyUiOnly();
            }
        }
    };

    private final Runnable activeKeepaliveRunnable = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            if (!isCarActive()) {
                // Car disconnected / left range -> enter 0% idle standby automatically!
                updateTransportLabels();
                notifyUiAndNotificationIfChanged();
                return;
            }
            ioExec.execute(() -> {
                if (telemetry != null) {
                    telemetry.refreshLightweightNow();
                }
                transmitCurrentTelemetry(false);
            });
            scheduleActiveKeepalive();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        ensureNotificationChannel();
        telemetry = new TelemetryReader(this, () -> {
            mainHandler.removeCallbacks(debouncedPushRunnable);
            mainHandler.postDelayed(debouncedPushRunnable, 150L);
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = (intent != null) ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(act)) {
            BridgeProtocol.setBridgeEnabled(this, false);
            stopBridgeInternal();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!active) {
            BridgeProtocol.setBridgeEnabled(this, true);
            startForegroundSafe();
            startBridgeInternal();
        } else if (ACTION_SEND_NOW.equals(act)) {
            wakeBtServerWaiter();
            ioExec.execute(() -> {
                if (telemetry != null) telemetry.refreshAllNow();
                transmitCurrentTelemetry(true);
            });
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // On HONOR MagicOS / Xiaomi / Oppo, swiping app from Recents can kill the service;
        // schedule a lightweight 1.5s AlarmManager revive when Bridge is still enabled.
        if (BridgeProtocol.isBridgeEnabled(this)) {
            try {
                Intent revive = new Intent(getApplicationContext(), BootAndBtReceiver.class);
                revive.setAction(ACTION_REVIVE);
                int piFlags = PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    piFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pi = PendingIntent.getBroadcast(getApplicationContext(), 45918, revive, piFlags);
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500L, pi);
                }
            } catch (Throwable ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopBridgeInternal();
        ioExec.shutdownNow();
        super.onDestroy();
    }

    private boolean isCarActive() {
        long now = SystemClock.elapsedRealtime();
        boolean hasWifiPeer = (lastCarIp != null && (now - lastCarPingElapsedMs) <= CAR_PEER_TTL_MS);
        return hasWifiPeer || activeSppOut != null;
    }

    private void scheduleActiveKeepalive() {
        mainHandler.removeCallbacks(activeKeepaliveRunnable);
        if (active && isCarActive()) {
            mainHandler.postDelayed(activeKeepaliveRunnable, ACTIVE_KEEPALIVE_MS);
        }
    }

    private void wakeBtServerWaiter() {
        synchronized (btWakeLock) {
            btWakeLock.notifyAll();
        }
    }

    private void startBridgeInternal() {
        active = true;
        sRunning = true;
        telemetry.start(ioExec);
        syncStaticTelemetryFields();
        registerLinkWatchers();

        Thread udpResponder = new Thread(this::runUdpPingResponderLoop, "DriveOS-PhoneUDP");
        udpResponder.setDaemon(true);
        udpResponder.start();

        Thread sppServer = new Thread(this::runBtSppServerLoop, "DriveOS-PhoneSPP");
        sppServer.setDaemon(true);
        sppServer.start();

        // Single initial handshake on start; then drops to 0% idle standby until car pings or connects!
        ioExec.execute(() -> transmitCurrentTelemetry(true));
        updateTransportLabels();
        notifyUiAndNotificationIfChanged();
    }

    private void stopBridgeInternal() {
        active = false;
        sRunning = false;
        sTransportLabel = "Stopped";
        sPeerLabel = "";
        lastNotifContent = "";
        mainHandler.removeCallbacks(debouncedPushRunnable);
        mainHandler.removeCallbacks(activeKeepaliveRunnable);
        unregisterLinkWatchers();
        wakeBtServerWaiter();
        if (telemetry != null) {
            telemetry.stop();
        }
        DatagramSocket ps = pingSocket;
        pingSocket = null;
        if (ps != null) {
            try { ps.close(); } catch (Throwable ignored) {}
        }
        final InetAddress peerToNotify = lastCarIp;
        final BluetoothSocket sppClientToClose = activeSppClient;
        final OutputStream sppOutToNotify = activeSppOut;
        lastCarIp = null;
        lastCarPingElapsedMs = 0L;
        activeSppOut = null;
        activeSppPeerName = "";
        activeSppClient = null;
        if (peerToNotify != null || sppOutToNotify != null) {
            Thread byeThread = new Thread(() -> sendByePacket(peerToNotify, sppOutToNotify, sppClientToClose), "DriveOS-Bye");
            byeThread.setDaemon(true);
            byeThread.start();
        } else if (sppClientToClose != null) {
            try { sppClientToClose.close(); } catch (Throwable ignored) {}
        }
        BluetoothServerSocket ss = btServerSocket;
        btServerSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {}
        notifyUiOnly();
    }

    private void registerLinkWatchers() {
        if (!linkReceiversRegistered) {
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
                f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
                f.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(linkEventsReceiver, f, Context.RECEIVER_EXPORTED);
                } else {
                    registerReceiver(linkEventsReceiver, f);
                }
                linkReceiversRegistered = true;
            } catch (Throwable ignored) {}
        }
        if (!netCallbackRegistered && connectivityManager != null && Build.VERSION.SDK_INT >= 24) {
            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback);
                netCallbackRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterLinkWatchers() {
        if (linkReceiversRegistered) {
            try { unregisterReceiver(linkEventsReceiver); } catch (Throwable ignored) {}
            linkReceiversRegistered = false;
        }
        if (netCallbackRegistered && connectivityManager != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Throwable ignored) {}
            netCallbackRegistered = false;
        }
    }

    private void runUdpPingResponderLoop() {
        byte[] buf = new byte[128];
        while (active) {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.setBroadcast(true);
                // Blocking wait (soTimeout = 0): 0.0% idle CPU while away from car!
                sock.setSoTimeout(0);
                sock.bind(new InetSocketAddress(BridgeProtocol.UDP_PHONE_PING_PORT));
                pingSocket = sock;

                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (active) {
                    pkt.setLength(buf.length);
                    sock.receive(pkt);
                    if (pkt.getLength() <= 0) continue;
                    String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                    if (msg.startsWith(BridgeProtocol.PING_PREFIX)) {
                        boolean newlyConnected = !isCarActive();
                        lastCarIp = pkt.getAddress();
                        lastCarPingElapsedMs = SystemClock.elapsedRealtime();
                        ioExec.execute(() -> {
                            if (telemetry != null) {
                                if (newlyConnected) telemetry.refreshAllNow();
                                else telemetry.refreshLightweightNow();
                            }
                            transmitCurrentTelemetry(false);
                        });
                        mainHandler.post(this::scheduleActiveKeepalive);
                    }
                }
            } catch (Throwable ignored) {
                if (active) SystemClock.sleep(5000L);
            } finally {
                if (pingSocket == sock) pingSocket = null;
                if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void runBtSppServerLoop() {
        while (active) {
            BluetoothServerSocket server = null;
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (!hasBluetoothConnectPermission() || adapter == null || !adapter.isEnabled()) {
                    // Event-driven sleep: 0% CPU until BT turns ON or permission is granted!
                    synchronized (btWakeLock) {
                        try { btWakeLock.wait(60_000L); } catch (InterruptedException ignored) {}
                    }
                    continue;
                }
                server = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        BridgeProtocol.SPP_SERVICE_NAME,
                        BridgeProtocol.SPP_UUID);
                btServerSocket = server;

                while (active) {
                    // Kernel-level blocking accept(): 0% CPU until car head unit connects SPP!
                    BluetoothSocket client = server.accept();
                    if (client == null) continue;
                    closeActiveSppClient();
                    activeSppClient = client;
                    activeSppOut = client.getOutputStream();
                    try {
                        String remote = (client.getRemoteDevice() != null && client.getRemoteDevice().getName() != null)
                                ? client.getRemoteDevice().getName().trim()
                                : "Car Stereo";
                        activeSppPeerName = remote.isEmpty() ? "Car Stereo" : remote;
                    } catch (Throwable ignored) {
                        activeSppPeerName = "Car Stereo";
                    }

                    // Immediately push fresh telemetry + activate keepalive over BT SPP
                    ioExec.execute(() -> {
                        if (telemetry != null) telemetry.refreshAllNow();
                        transmitCurrentTelemetry(false);
                    });
                    mainHandler.post(this::scheduleActiveKeepalive);

                    // Blocking read loop until car stereo closes SPP link (0% idle CPU)
                    try {
                        InputStream in = client.getInputStream();
                        byte[] drain = new byte[64];
                        while (active && in.read(drain) >= 0) {
                            // Ignore incoming keepalive bytes
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        closeActiveSppClient();
                        updateTransportLabels();
                        notifyUiAndNotificationIfChanged();
                    }
                }
            } catch (Throwable ignored) {
                if (active) {
                    synchronized (btWakeLock) {
                        try { btWakeLock.wait(15_000L); } catch (InterruptedException ignored2) {}
                    }
                }
            } finally {
                if (btServerSocket == server) btServerSocket = null;
                if (server != null) {
                    try { server.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void sendByePacket(InetAddress peer, OutputStream sppOut, BluetoothSocket sppClient) {
        byte[] payload = BridgeProtocol.BYE_PAYLOAD.getBytes(StandardCharsets.UTF_8);
        DatagramSocket udp = null;
        try {
            udp = new DatagramSocket();
            udp.setBroadcast(true);
            if (peer != null) {
                try {
                    udp.send(new DatagramPacket(payload, payload.length, peer, BridgeProtocol.UDP_CAR_RX_PORT));
                } catch (Throwable ignored) {}
            } else {
                sendSubnetBroadcasts(udp, payload);
            }
        } catch (Throwable ignored) {
        } finally {
            if (udp != null) {
                try { udp.close(); } catch (Throwable ignored) {}
            }
        }
        if (sppOut != null) {
            try {
                sppOut.write(payload);
                sppOut.flush();
            } catch (Throwable ignored) {}
        }
        if (sppClient != null) {
            try { sppClient.close(); } catch (Throwable ignored) {}
        }
    }

    private void closeActiveSppClient() {
        activeSppOut = null;
        activeSppPeerName = "";
        BluetoothSocket c = activeSppClient;
        activeSppClient = null;
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private void transmitCurrentTelemetry(boolean allowBroadcastHandshake) {
        if (!active || telemetry == null) return;
        syncStaticTelemetryFields();

        long now = SystemClock.elapsedRealtime();
        InetAddress peer = lastCarIp;
        boolean hasFreshPeer = (peer != null && (now - lastCarPingElapsedMs) <= CAR_PEER_TTL_MS);
        OutputStream spp = activeSppOut;

        // Zero network wakeups in standby unless this is an explicit handshake / manual Sync Now
        if (!hasFreshPeer && spp == null && !allowBroadcastHandshake) {
            updateTransportLabels();
            notifyUiAndNotificationIfChanged();
            return;
        }

        String line = BridgeProtocol.formatTelemetryLine(
                sBatPct,
                sSigBars,
                sCharging,
                sDeviceName,
                sCallDisplay,
                sCallDate,
                sCallType);
        byte[] payload = line.getBytes(StandardCharsets.UTF_8);

        boolean sentAny = false;

        // 1. Direct unicast to known car IP (or one-shot subnet broadcast ONLY when discovering car)
        if (hasFreshPeer || allowBroadcastHandshake) {
            DatagramSocket udp = null;
            try {
                udp = new DatagramSocket();
                if (hasFreshPeer) {
                    try {
                        udp.send(new DatagramPacket(payload, payload.length, peer, BridgeProtocol.UDP_CAR_RX_PORT));
                        sentAny = true;
                    } catch (Throwable ignored) {}
                }
                if (allowBroadcastHandshake && !hasFreshPeer) {
                    udp.setBroadcast(true);
                    if (sendSubnetBroadcasts(udp, payload)) {
                        sentAny = true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (udp != null) {
                    try { udp.close(); } catch (Throwable ignored) {}
                }
            }
        }

        // 2. Active Bluetooth SPP link (works even when Hotspot is OFF)
        if (spp != null) {
            try {
                spp.write(payload);
                spp.flush();
                sentAny = true;
            } catch (Throwable ignored) {
                closeActiveSppClient();
            }
        }

        if (sentAny) {
            sLastSendWallMs = System.currentTimeMillis();
        }
        updateTransportLabels();
        notifyUiAndNotificationIfChanged();
    }

    private boolean sendSubnetBroadcasts(DatagramSocket udp, byte[] payload) {
        boolean sent = false;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null) {
                        try {
                            udp.send(new DatagramPacket(payload, payload.length, bcast, BridgeProtocol.UDP_CAR_RX_PORT));
                            sent = true;
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
        return sent;
    }

    private void syncStaticTelemetryFields() {
        if (telemetry == null) return;
        sBatPct = telemetry.getBatteryPct();
        sSigBars = telemetry.getSignalBars();
        sCharging = telemetry.isCharging();
        sDeviceName = telemetry.getDeviceName();
        sCallDisplay = telemetry.getLatestCallDisplay();
        sCallDate = telemetry.getLatestCallDate();
        sCallType = telemetry.getLatestCallType();
    }

    private void updateTransportLabels() {
        long now = SystemClock.elapsedRealtime();
        boolean hasWifiPeer = (lastCarIp != null && (now - lastCarPingElapsedMs) <= CAR_PEER_TTL_MS);
        boolean hasSpp = (activeSppOut != null);
        if (hasWifiPeer && hasSpp) {
            sTransportLabel = "Connected (Wi-Fi + BT SPP)";
            sPeerLabel = lastCarIp.getHostAddress();
        } else if (hasWifiPeer) {
            sTransportLabel = "Connected (Wi-Fi)";
            sPeerLabel = lastCarIp.getHostAddress();
        } else if (hasSpp) {
            sTransportLabel = "Connected (BT SPP)";
            sPeerLabel = activeSppPeerName;
        } else {
            sTransportLabel = "Standby (Low Power)";
            sPeerLabel = "0% idle wait · auto-syncs with car";
        }
    }

    private boolean hasBluetoothConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID,
                            "DriveOS Bridge",
                            NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    ch.setSound(null, null);
                    ch.enableVibration(false);
                    nm.createNotificationChannel(ch);
                }
            } catch (Throwable ignored) {}
        }
    }

    private String formatNotificationContent() {
        if (!isCarActive()) {
            return "Standby (Low Power)  |  Auto-syncs when car connects";
        }
        String batText = (sBatPct >= 0) ? (sBatPct + "%" + (sCharging ? " (Charging)" : "")) : "--%";
        String sigText = (sSigBars >= 0) ? (sSigBars + "/4 bars") : "--";
        return batText + "  |  Signal " + sigText + "  |  " + sTransportLabel;
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String content) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle("DriveOS Bridge")
                .setContentText(content)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        return b.build();
    }

    private void startForegroundSafe() {
        String content = formatNotificationContent();
        lastNotifContent = content;
        Notification n = buildNotification(content);
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                return;
            } catch (SecurityException ignored) {
                try {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                    return;
                } catch (Throwable ignored2) {}
            }
        }
        try {
            startForeground(NOTIF_ID, n);
        } catch (Throwable ignored) {}
    }

    private void notifyUiAndNotificationIfChanged() {
        mainHandler.post(() -> {
            if (active) {
                String content = formatNotificationContent();
                if (!content.equals(lastNotifContent)) {
                    lastNotifContent = content;
                    try {
                        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                        if (nm != null) {
                            nm.notify(NOTIF_ID, buildNotification(content));
                        }
                    } catch (Throwable ignored) {}
                }
            }
            UiListener l = sUiListener;
            if (l != null) l.onBridgeStateUpdated();
        });
    }

    private void notifyUiOnly() {
        mainHandler.post(() -> {
            UiListener l = sUiListener;
            if (l != null) l.onBridgeStateUpdated();
        });
    }
}
