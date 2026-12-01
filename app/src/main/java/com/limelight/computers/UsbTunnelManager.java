package com.limelight.computers;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;

import com.limelight.LimeLog;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages hybrid USB connectivity:
 * 1. Prefers direct UDP over an active USB Tethering interface (usb0, rndis0, ncm0).
 * 2. Falls back to probing an ADB reverse tunnel on 127.0.0.1:47989 and running a
 *    local UDP<->TCP multiplexed bridge on 127.0.0.1:48015.
 */
public class UsbTunnelManager {
    public static final String USB_HOST_DISPLAY_NAME = "PC via Cabo USB";
    public static final String LOOPBACK_HOST = "127.0.0.1";
    public static final int HTTP_PORT = 47989;
    public static final int HTTPS_PORT = 47984;
    public static final int RTSP_PORT = 48010;
    public static final int TUNNEL_BRIDGE_PORT = 48015;

    public static final int CHANNEL_VIDEO = 47998;
    public static final int CHANNEL_CONTROL = 47999;
    public static final int CHANNEL_AUDIO = 48000;

    private static final int[] UDP_CHANNELS = {CHANNEL_VIDEO, CHANNEL_CONTROL, CHANNEL_AUDIO};
    private static final int MONITOR_INTERVAL_MS = 3000;
    private static final int PROBE_TIMEOUT_MS = 300;
    private static final int MAX_UDP_PAYLOAD = 65507;

    public enum TransportMode {
        NONE,
        USB_TETHERING,
        ADB_TUNNEL
    }

    public static class UdpFrame {
        public final int channelId;
        public final byte[] payload;

        public UdpFrame(int channelId, byte[] payload) {
            this.channelId = channelId;
            this.payload = payload;
        }
    }

    public interface UsbHostListener {
        boolean onUsbHostAvailable(String displayName, String host, int port, TransportMode mode);
        void onUsbHostUnavailable();
    }

    private static final long STREAM_LAUNCH_GRACE_NS = TimeUnit.SECONDS.toNanos(5);
    private static final AtomicInteger streamLeaseCount = new AtomicInteger(0);
    private static volatile long streamLaunchingUntilNs = 0L;

    private final Context context;
    private final UsbHostListener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean bridgeActive = new AtomicBoolean(false);
    private volatile TransportMode activeMode = TransportMode.NONE;

    private Thread monitorThread;
    private Thread tcpReaderThread;
    private final Thread[] udpReaderThreads = new Thread[UDP_CHANNELS.length];
    private final DatagramSocket[] udpSockets = new DatagramSocket[UDP_CHANNELS.length];
    private final ConcurrentHashMap<Integer, SocketAddress> clientReturnAddresses = new ConcurrentHashMap<>();
    private final Object tcpWriteLock = new Object();
    private Socket bridgeTcpSocket;

    public UsbTunnelManager(UsbHostListener listener) {
        this(null, listener);
    }

    public UsbTunnelManager(Context context, UsbHostListener listener) {
        this.context = context != null ? context.getApplicationContext() : null;
        this.listener = listener;
    }

    public static void markStreamLaunching() {
        streamLaunchingUntilNs = System.nanoTime() + STREAM_LAUNCH_GRACE_NS;
    }

    public static void acquireStreamLease() {
        streamLeaseCount.incrementAndGet();
        streamLaunchingUntilNs = 0L;
    }

    public static void releaseStreamLease() {
        int prev;
        do {
            prev = streamLeaseCount.get();
            if (prev <= 0) {
                return;
            }
        } while (!streamLeaseCount.compareAndSet(prev, prev - 1));
    }

    public static boolean hasActiveStreamOrLaunchLease() {
        if (streamLeaseCount.get() > 0) {
            return true;
        }
        long until = streamLaunchingUntilNs;
        return until != 0L && (until - System.nanoTime()) > 0L;
    }

    public static byte[] encodeUdpFrame(int channelId, byte[] payload, int offset, int length) {
        if (payload == null || length < 0 || length > 0xFFFF || offset < 0 || offset + length > payload.length) {
            throw new IllegalArgumentException("Invalid UDP frame payload bounds");
        }
        byte[] frame = new byte[4 + length];
        frame[0] = (byte) ((channelId >>> 8) & 0xFF);
        frame[1] = (byte) (channelId & 0xFF);
        frame[2] = (byte) ((length >>> 8) & 0xFF);
        frame[3] = (byte) (length & 0xFF);
        if (length > 0) {
            System.arraycopy(payload, offset, frame, 4, length);
        }
        return frame;
    }

    public static UdpFrame decodeUdpFrame(byte[] frame) {
        if (frame == null || frame.length < 4) {
            return null;
        }
        int channelId = ((frame[0] & 0xFF) << 8) | (frame[1] & 0xFF);
        int length = ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
        if (frame.length < 4 + length) {
            return null;
        }
        byte[] payload = Arrays.copyOfRange(frame, 4, 4 + length);
        return new UdpFrame(channelId, payload);
    }

    public static boolean isUsbTetheringInterfaceName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.US);
        return lower.startsWith("usb") || lower.startsWith("rndis") || lower.startsWith("ncm");
    }

    public static String findActiveUsbTetheringInterface() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return null;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface nif = interfaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || !isUsbTetheringInterfaceName(nif.getName())) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    if (addrs.nextElement() instanceof Inet4Address) {
                        return nif.getName();
                    }
                }
            }
        } catch (SocketException ignored) {
            // Fall through to ADB probe
        }
        return null;
    }

    private static boolean probeTcpEndpoint(String host, int port, int timeoutMs) {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String resolveUsbTetheringHost(String ifaceName) {
        if (context == null || ifaceName == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return null;
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return null;
        }
        Set<String> candidates = new LinkedHashSet<>();
        Network[] networks = cm.getAllNetworks();
        if (networks != null) {
            for (Network network : networks) {
                LinkProperties lp = cm.getLinkProperties(network);
                if (lp == null || !ifaceName.equals(lp.getInterfaceName())) {
                    continue;
                }
                for (RouteInfo route : lp.getRoutes()) {
                    if (route.hasGateway() && route.getGateway() instanceof Inet4Address) {
                        String gw = route.getGateway().getHostAddress();
                        if (gw != null && !gw.startsWith("127.")) {
                            candidates.add(gw);
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    InetAddress dhcp = lp.getDhcpServerAddress();
                    if (dhcp instanceof Inet4Address) {
                        String addr = dhcp.getHostAddress();
                        if (addr != null && !addr.startsWith("127.")) {
                            candidates.add(addr);
                        }
                    }
                }
            }
        }
        for (String candidate : candidates) {
            if (probeTcpEndpoint(candidate, HTTP_PORT, PROBE_TIMEOUT_MS)) {
                return candidate;
            }
        }
        return null;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        monitorThread = new Thread(this::monitorLoop, "UsbTunnelMonitor");
        monitorThread.setDaemon(true);
        monitorThread.start();
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (monitorThread != null) {
            monitorThread.interrupt();
            monitorThread = null;
        }
        stopBridge();
        activeMode = TransportMode.NONE;
    }

    public TransportMode getActiveMode() {
        return activeMode;
    }

    public boolean isBridgeActive() {
        return bridgeActive.get();
    }

    private void monitorLoop() {
        TransportMode previousMode = TransportMode.NONE;
        String previousHost = null;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                String tetheringIface = findActiveUsbTetheringInterface();
                String tetheringHost = tetheringIface != null ? resolveUsbTetheringHost(tetheringIface) : null;
                if (tetheringHost != null) {
                    // Direct UDP via USB Tethering takes precedence over ADB TCP bridge
                    if (bridgeActive.get()) {
                        stopBridge();
                    }
                    activeMode = TransportMode.USB_TETHERING;
                    if (previousMode != TransportMode.USB_TETHERING || !tetheringHost.equals(previousHost)) {
                        LimeLog.info("USB Tethering active on interface " + tetheringIface + " (host " + tetheringHost + "); using direct UDP");
                        boolean registered = listener == null ||
                                listener.onUsbHostAvailable(USB_HOST_DISPLAY_NAME, tetheringHost, HTTP_PORT, TransportMode.USB_TETHERING);
                        if (registered) {
                            previousMode = TransportMode.USB_TETHERING;
                            previousHost = tetheringHost;
                        }
                    }
                } else if (probeTcpEndpoint(LOOPBACK_HOST, HTTP_PORT, PROBE_TIMEOUT_MS)) {
                    if (!bridgeActive.get()) {
                        startBridge();
                    }
                    activeMode = TransportMode.ADB_TUNNEL;
                    if (previousMode != TransportMode.ADB_TUNNEL || !LOOPBACK_HOST.equals(previousHost)) {
                        LimeLog.info("ADB reverse tunnel detected on 127.0.0.1:" + HTTP_PORT);
                        boolean registered = listener == null ||
                                listener.onUsbHostAvailable(USB_HOST_DISPLAY_NAME, LOOPBACK_HOST, HTTP_PORT, TransportMode.ADB_TUNNEL);
                        if (registered) {
                            previousMode = TransportMode.ADB_TUNNEL;
                            previousHost = LOOPBACK_HOST;
                        }
                    }
                } else {
                    if (bridgeActive.get()) {
                        stopBridge();
                    }
                    activeMode = TransportMode.NONE;
                    if (previousMode != TransportMode.NONE) {
                        previousMode = TransportMode.NONE;
                        previousHost = null;
                        if (listener != null) {
                            listener.onUsbHostUnavailable();
                        }
                    }
                }

                Thread.sleep(MONITOR_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private synchronized void startBridge() {
        if (bridgeActive.get()) {
            return;
        }
        try {
            InetAddress loopback = InetAddress.getByName(LOOPBACK_HOST);
            Socket tcpSocket = new Socket();
            tcpSocket.connect(new InetSocketAddress(loopback, TUNNEL_BRIDGE_PORT), PROBE_TIMEOUT_MS);
            tcpSocket.setTcpNoDelay(true);
            bridgeTcpSocket = tcpSocket;

            for (int i = 0; i < UDP_CHANNELS.length; i++) {
                DatagramSocket udp = new DatagramSocket(null);
                udp.setReuseAddress(true);
                udp.bind(new InetSocketAddress(loopback, UDP_CHANNELS[i]));
                udpSockets[i] = udp;
            }

            bridgeActive.set(true);

            tcpReaderThread = new Thread(this::tcpToUdpLoop, "UsbTunnelTcpReader");
            tcpReaderThread.setDaemon(true);
            tcpReaderThread.start();

            for (int i = 0; i < UDP_CHANNELS.length; i++) {
                final int idx = i;
                final int channelId = UDP_CHANNELS[i];
                Thread t = new Thread(() -> udpToTcpLoop(idx, channelId), "UsbTunnelUdpReader-" + channelId);
                t.setDaemon(true);
                udpReaderThreads[i] = t;
                t.start();
            }

            LimeLog.info("USB ADB UDP<->TCP bridge started on 127.0.0.1:" + TUNNEL_BRIDGE_PORT);
        } catch (IOException e) {
            LimeLog.warning("Failed to start USB ADB bridge on 127.0.0.1:" + TUNNEL_BRIDGE_PORT + ": " + e.getMessage());
            stopBridge();
        }
    }

    private synchronized void stopBridge() {
        bridgeActive.set(false);
        clientReturnAddresses.clear();

        if (bridgeTcpSocket != null) {
            try {
                bridgeTcpSocket.close();
            } catch (IOException ignored) {
            }
            bridgeTcpSocket = null;
        }

        for (int i = 0; i < udpSockets.length; i++) {
            if (udpSockets[i] != null) {
                udpSockets[i].close();
                udpSockets[i] = null;
            }
        }

        if (tcpReaderThread != null) {
            tcpReaderThread.interrupt();
            tcpReaderThread = null;
        }

        for (int i = 0; i < udpReaderThreads.length; i++) {
            if (udpReaderThreads[i] != null) {
                udpReaderThreads[i].interrupt();
                udpReaderThreads[i] = null;
            }
        }
    }

    private void udpToTcpLoop(int socketIndex, int channelId) {
        byte[] buffer = new byte[MAX_UDP_PAYLOAD];
        DatagramSocket udp = udpSockets[socketIndex];
        try {
            while (bridgeActive.get() && udp != null && !udp.isClosed()) {
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    udp.receive(packet);
                    if (packet.getSocketAddress() != null) {
                        clientReturnAddresses.put(channelId, packet.getSocketAddress());
                    }
                    byte[] framed = encodeUdpFrame(channelId, packet.getData(), packet.getOffset(), packet.getLength());
                    synchronized (tcpWriteLock) {
                        Socket tcp = bridgeTcpSocket;
                        if (tcp == null || tcp.isClosed()) {
                            break;
                        }
                        OutputStream out = tcp.getOutputStream();
                        out.write(framed);
                        out.flush();
                    }
                } catch (IOException e) {
                    if (bridgeActive.get()) {
                        LimeLog.warning("USB tunnel UDP->TCP error on channel " + channelId + ": " + e.getMessage());
                    }
                    break;
                }
            }
        } finally {
            stopBridge();
        }
    }

    private void tcpToUdpLoop() {
        Socket tcp = bridgeTcpSocket;
        if (tcp == null) {
            return;
        }
        try (DataInputStream in = new DataInputStream(tcp.getInputStream())) {
            while (bridgeActive.get() && !tcp.isClosed()) {
                int channelId = in.readUnsignedShort();
                int length = in.readUnsignedShort();
                byte[] payload = new byte[length];
                in.readFully(payload);

                int idx = channelIndex(channelId);
                if (idx >= 0) {
                    DatagramSocket udp = udpSockets[idx];
                    SocketAddress returnAddr = clientReturnAddresses.get(channelId);
                    if (udp != null && !udp.isClosed() && returnAddr != null) {
                        DatagramPacket packet = new DatagramPacket(payload, payload.length, returnAddr);
                        udp.send(packet);
                    }
                }
            }
        } catch (EOFException ignored) {
            // Normal close when USB cable is unplugged or Sunshine stops
        } catch (IOException e) {
            if (bridgeActive.get()) {
                LimeLog.warning("USB tunnel TCP->UDP error: " + e.getMessage());
            }
        } finally {
            stopBridge();
        }
    }

    private static int channelIndex(int channelId) {
        for (int i = 0; i < UDP_CHANNELS.length; i++) {
            if (UDP_CHANNELS[i] == channelId) {
                return i;
            }
        }
        return -1;
    }
}
