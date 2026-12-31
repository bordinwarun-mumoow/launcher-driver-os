package com.rustcar.launcher;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

/**
 * Receives live phone telemetry (exact Battery %, real 4G/5G Cellular Signal bars, Device Name)
 * from the DriveOS Phone Bridge companion app over:
 *   1. Wi-Fi / Phone Hotspot LAN UDP (Port 45917 RX, Port 45918 Gateway Discovery Ping)
 *   2. Bluetooth SPP (NWD BTFeature SppDataCallBack passthrough + Standard Android RFCOMM client)
 *
 * Wire format (single UTF-8 line, <= 256 bytes):
 *   DRV1|<battery_pct:-1..100>|<signal_bars:-1..4>|<charging:0|1>|<device_name>\n
 */
public final class PhoneBridgeReceiver {

    public static final int UDP_RX_PORT = 45917;
    public static final int UDP_PING_PORT = 45918;
    public static final String PROTO_PREFIX = "DRV1|";
    public static final String PING_PAYLOAD = "DRV1|PING\n";
    public static final String BYE_PREFIX = "DRV1|BYE";
    public static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private static final long TELEMETRY_TTL_MS = 60_000L;
    private static final long PING_INTERVAL_IDLE_MS = 6_000L;
    private static final long PING_INTERVAL_ACTIVE_MS = 12_000L;
    private static final long STD_SPP_COOLDOWN_MS = 45_000L;
    private static final int MAX_LINE_BYTES = 384;

    public interface Listener {
        void onPhoneBridgeUpdated();
    }

    public static final class Snapshot {
        public final boolean fresh;
        public final int batteryPct;
        public final int signalBars;
        public final boolean charging;
        public final String deviceName;
        public final String transport;
        public final String callDisplay;
        public final String callDate;
        public final int callType;

        Snapshot(
                boolean fresh,
                int batteryPct,
                int signalBars,
                boolean charging,
                String deviceName,
                String transport,
                String callDisplay,
                String callDate,
                int callType) {
            this.fresh = fresh;
            this.batteryPct = batteryPct;
            this.signalBars = signalBars;
            this.charging = charging;
            this.deviceName = deviceName;
            this.transport = transport;
            this.callDisplay = callDisplay;
            this.callDate = callDate;
            this.callType = callType;
        }
    }

    private final Context appCtx;
    private final WifiManager wifiManager;
    private final ExecutorService bgExec;
    private final Handler mainHandler;
    private final Listener listener;

    private volatile boolean started = false;
    private volatile boolean paused = false;
    private volatile DatagramSocket udpSocket;
    private volatile Thread udpThread;

    // Live validated telemetry from companion app
    private volatile int bridgeBatteryPct = -1;
    private volatile int bridgeSignalBars = -1;
    private volatile boolean bridgeCharging = false;
    private volatile String bridgeDeviceName = "";
    private volatile String bridgeTransport = "";
    private volatile String bridgeCallDisplay = "";
    private volatile String bridgeCallDate = "";
    private volatile int bridgeCallType = 0;
    private volatile long lastRxElapsedMs = 0L;

    // SPP line reassembly buffer (synchronized on sppBuf)
    private final ByteArrayOutputStream sppBuf = new ByteArrayOutputStream(128);

    // Optional standard Android RFCOMM client (for non-NWD head units when UDP is absent)
    private volatile long lastStdSppAttemptMs = 0L;
    private volatile BluetoothSocket activeStdSppSocket;
    private volatile Thread stdSppThread;

    private final Runnable expiryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isFresh()) {
                listener.onPhoneBridgeUpdated();
            }
        }
    };

    private final Runnable periodicPingRunnable = new Runnable() {
        @Override
        public void run() {
            if (!started || paused) return;
            triggerDiscoveryPingAsync();
            long nextMs = isFresh() ? PING_INTERVAL_ACTIVE_MS : PING_INTERVAL_IDLE_MS;
            mainHandler.postDelayed(this, nextMs);
        }
    };

    public PhoneBridgeReceiver(
            Context context,
            ExecutorService bgExec,
            Handler mainHandler,
            Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.wifiManager = (WifiManager) this.appCtx.getSystemService(Context.WIFI_SERVICE);
        this.bgExec = bgExec;
        this.mainHandler = mainHandler;
        this.listener = listener;
    }

    public synchronized void start() {
        if (started) return;
        started = true;
        paused = false;
        Thread t = new Thread(this::runUdpLoop, "DriveOS-BridgeUDP");
        t.setDaemon(true);
        udpThread = t;
        t.start();
        schedulePeriodicPing(600L);
    }

    public void pause() {
        paused = true;
        mainHandler.removeCallbacks(periodicPingRunnable);
    }

    public void resume() {
        if (!started) {
            start();
            return;
        }
        paused = false;
        schedulePeriodicPing(300L);
    }

    public void onNetworkOrBtChanged() {
        if (!started || paused) return;
        triggerDiscoveryPingAsync();
    }

    public synchronized void destroy() {
        started = false;
        paused = true;
        mainHandler.removeCallbacks(periodicPingRunnable);
        mainHandler.removeCallbacks(expiryRunnable);
        DatagramSocket s = udpSocket;
        udpSocket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        closeStdSppSocket();
    }

    public boolean isFresh() {
        long rx = lastRxElapsedMs;
        return rx > 0L && (SystemClock.elapsedRealtime() - rx) <= TELEMETRY_TTL_MS;
    }

    public Snapshot getSnapshot() {
        if (!isFresh()) {
            return new Snapshot(false, -1, -1, false, "", "", "", "", 0);
        }
        return new Snapshot(
                true,
                bridgeBatteryPct,
                bridgeSignalBars,
                bridgeCharging,
                bridgeDeviceName,
                bridgeTransport,
                bridgeCallDisplay,
                bridgeCallDate,
                bridgeCallType);
    }

    public void triggerDiscoveryPingAsync() {
        if (!started || paused) return;
        bgExec.execute(this::sendDiscoveryPings);
    }

    /**
     * Feeds raw bytes received from NWD BTFeature SppDataCallBack (or standard Android SPP).
     */
    public void feedSppBytes(byte[] data, int len) {
        if (data == null || len <= 0) return;
        int n = Math.min(len, data.length);
        synchronized (sppBuf) {
            for (int i = 0; i < n; i++) {
                byte b = data[i];
                if (b == '\n' || b == '\r') {
                    if (sppBuf.size() > 0) {
                        String line = new String(sppBuf.toByteArray(), StandardCharsets.UTF_8);
                        sppBuf.reset();
                        parseTelemetryLine(line, "BT SPP");
                    }
                } else if (sppBuf.size() < MAX_LINE_BYTES) {
                    sppBuf.write(b);
                } else {
                    // Oversized malformed stream -> drop until next newline
                    sppBuf.reset();
                }
            }
        }
    }

    /**
     * Optional standard Android Bluetooth RFCOMM SPP client fallback for non-NWD head units
     * when UDP Hotspot telemetry is not active.
     */
    @SuppressLint("MissingPermission")
    public void tryStandardBtSppIfNeeded(final BluetoothDevice dev) {
        if (!started || paused || dev == null || isFresh()) return;
        if (stdSppThread != null && stdSppThread.isAlive()) return;
        long now = SystemClock.elapsedRealtime();
        if ((now - lastStdSppAttemptMs) < STD_SPP_COOLDOWN_MS) return;
        lastStdSppAttemptMs = now;

        Thread t = new Thread(() -> {
            BluetoothSocket sock = null;
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter == null || !adapter.isEnabled()) return;
                sock = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                activeStdSppSocket = sock;
                sock.connect();
                InputStream is = sock.getInputStream();
                byte[] buf = new byte[256];
                while (started && !paused) {
                    int r = is.read(buf);
                    if (r <= 0) break;
                    feedSppBytes(buf, r);
                }
            } catch (Throwable ignored) {
            } finally {
                if (activeStdSppSocket == sock) {
                    activeStdSppSocket = null;
                }
                if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }, "DriveOS-StdSPP");
        t.setDaemon(true);
        stdSppThread = t;
        t.start();
    }

    private void closeStdSppSocket() {
        BluetoothSocket s = activeStdSppSocket;
        activeStdSppSocket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void schedulePeriodicPing(long delayMs) {
        mainHandler.removeCallbacks(periodicPingRunnable);
        if (started && !paused) {
            mainHandler.postDelayed(periodicPingRunnable, delayMs);
        }
    }

    private void runUdpLoop() {
        byte[] buf = new byte[512];
        while (started) {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.setBroadcast(true);
                sock.setSoTimeout(3000);
                sock.bind(new java.net.InetSocketAddress(UDP_RX_PORT));
                udpSocket = sock;

                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (started) {
                    try {
                        pkt.setLength(buf.length);
                        sock.receive(pkt);
                        if (pkt.getLength() <= 0 || pkt.getLength() > 512) continue;
                        String raw = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8);
                        int nl = raw.indexOf('\n');
                        String line = (nl >= 0) ? raw.substring(0, nl) : raw;
                        parseTelemetryLine(line, "Wi-Fi");
                    } catch (SocketTimeoutException ignored) {
                        // Normal wake cycle to check `started` flag cleanly
                    }
                }
            } catch (Throwable ignored) {
                if (started) {
                    SystemClock.sleep(2500L);
                }
            } finally {
                if (udpSocket == sock) {
                    udpSocket = null;
                }
                if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void sendDiscoveryPings() {
        DatagramSocket sock = null;
        try {
            byte[] payload = PING_PAYLOAD.getBytes(StandardCharsets.UTF_8);
            sock = new DatagramSocket();
            sock.setBroadcast(true);

            // 1. Direct unicast ping to Wi-Fi DHCP Gateway (the exact IP of the phone's Hotspot!)
            if (wifiManager != null) {
                try {
                    DhcpInfo dhcp = wifiManager.getDhcpInfo();
                    if (dhcp != null && dhcp.gateway != 0) {
                        byte[] gwBytes = new byte[]{
                                (byte) (dhcp.gateway & 0xFF),
                                (byte) ((dhcp.gateway >> 8) & 0xFF),
                                (byte) ((dhcp.gateway >> 16) & 0xFF),
                                (byte) ((dhcp.gateway >> 24) & 0xFF)
                        };
                        InetAddress gwAddr = InetAddress.getByAddress(gwBytes);
                        sock.send(new DatagramPacket(payload, payload.length, gwAddr, UDP_PING_PORT));
                    }
                } catch (Throwable ignored) {}
            }

            // 2. Subnet broadcast on all active non-loopback IPv4 interfaces (same-Wi-Fi router / USB tethering)
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null) {
                        try {
                            sock.send(new DatagramPacket(payload, payload.length, bcast, UDP_PING_PORT));
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void parseTelemetryLine(String rawLine, String transport) {
        if (rawLine == null) return;
        String line = rawLine.trim();
        if (line.startsWith(BYE_PREFIX)) {
            boolean wasFresh = isFresh();
            bridgeBatteryPct = -1;
            bridgeSignalBars = -1;
            bridgeCharging = false;
            bridgeDeviceName = "";
            bridgeTransport = "";
            bridgeCallDisplay = "";
            bridgeCallDate = "";
            bridgeCallType = 0;
            lastRxElapsedMs = 0L;
            mainHandler.removeCallbacks(expiryRunnable);
            if (wasFresh) {
                listener.onPhoneBridgeUpdated();
            }
            return;
        }
        if (line.length() < 9 || line.length() > MAX_LINE_BYTES || !line.startsWith(PROTO_PREFIX)) {
            return;
        }
        String[] parts = line.split("\\|", 8);
        if (parts.length < 5) return;

        int bat = parseBoundedInt(parts[1], -1, 100);
        int sig = parseBoundedInt(parts[2], -1, 4);
        int chg = parseBoundedInt(parts[3], 0, 1);
        if (bat == Integer.MIN_VALUE || sig == Integer.MIN_VALUE || chg == Integer.MIN_VALUE) {
            return;
        }
        String name = sanitizeDeviceName(parts[4]);
        String callDisp = "";
        String callDt = "";
        int callTp = 0;
        if (parts.length >= 8) {
            String rawCall = sanitizeDeviceName(parts[5]);
            int parsedTp = parseBoundedInt(parts[7], 1, 2);
            if ((parsedTp == 1 || parsedTp == 2) && CarStereoBridge.isValidCallDisplay(rawCall)) {
                callDisp = rawCall;
                callDt = sanitizeDeviceName(parts[6]);
                callTp = parsedTp;
            }
        }

        boolean changed = !isFresh()
                || bat != bridgeBatteryPct
                || sig != bridgeSignalBars
                || (chg == 1) != bridgeCharging
                || !name.equals(bridgeDeviceName)
                || !callDisp.equals(bridgeCallDisplay)
                || !callDt.equals(bridgeCallDate)
                || callTp != bridgeCallType;

        bridgeBatteryPct = bat;
        bridgeSignalBars = sig;
        bridgeCharging = (chg == 1);
        if (!CarStereoBridge.isPlaceholderBtName(name)) {
            bridgeDeviceName = name;
        }
        bridgeTransport = transport;
        if (parts.length >= 8) {
            bridgeCallDisplay = callDisp;
            bridgeCallDate = callDt;
            bridgeCallType = callTp;
        }
        lastRxElapsedMs = SystemClock.elapsedRealtime();

        mainHandler.removeCallbacks(expiryRunnable);
        mainHandler.postDelayed(expiryRunnable, TELEMETRY_TTL_MS + 1000L);

        if (changed) {
            listener.onPhoneBridgeUpdated();
        }
    }

    private static int parseBoundedInt(String s, int min, int max) {
        if (s == null || s.isEmpty()) return Integer.MIN_VALUE;
        try {
            int v = Integer.parseInt(s.trim());
            return (v >= min && v <= max) ? v : Integer.MIN_VALUE;
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }

    private static String sanitizeDeviceName(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 48));
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != '|' && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }
}
