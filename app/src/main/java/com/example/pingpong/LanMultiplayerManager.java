package com.example.pingpong;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LanMultiplayerManager {

    public static final int DEFAULT_TCP_PORT = 45455;
    public static final int DISCOVERY_UDP_PORT = 45456;

    public static final int EVENT_PADDLE_HIT = 1;
    public static final int EVENT_WALL_BOUNCE = 2;
    public static final int EVENT_HOST_SCORED = 4;
    public static final int EVENT_CLIENT_SCORED = 8;
    public static final int EVENT_SERVE_LAUNCH = 16;

    private static final String BEACON_PREFIX = "PP_HOST";
    private static final long HOST_STALE_MS = 4500L;
    private static final long REALTIME_SEND_INTERVAL_NS = 16_000_000L; // ~60 Hz cap

    public static final class HostInfo {
        public final String ip;
        public final int port;
        public String hostName;
        public int targetScore;
        public long lastSeenMs;

        public HostInfo(String ip, int port, String hostName, int targetScore, long lastSeenMs) {
            this.ip = ip;
            this.port = port;
            this.hostName = hostName;
            this.targetScore = targetScore;
            this.lastSeenMs = lastSeenMs;
        }
    }

    public static final class StateSnapshot {
        public int seq;
        public float ballX;
        public float ballY;
        public float ballVx;
        public float ballVy;
        public float ballSpin;
        public float hostPaddleX;
        public float clientPaddleX;
        public int hostScore;
        public int clientScore;
        public int rally;
        public int longestRally;
        public int totalHits;
        public int stateCode; // 0=SERVING, 1=PLAYING, 2=PAUSED, 3=GAME_OVER
        public float serveTimer;
        public boolean serveToHost;
        public int eventFlags;

        public void copyFrom(StateSnapshot o) {
            this.seq = o.seq;
            this.ballX = o.ballX;
            this.ballY = o.ballY;
            this.ballVx = o.ballVx;
            this.ballVy = o.ballVy;
            this.ballSpin = o.ballSpin;
            this.hostPaddleX = o.hostPaddleX;
            this.clientPaddleX = o.clientPaddleX;
            this.hostScore = o.hostScore;
            this.clientScore = o.clientScore;
            this.rally = o.rally;
            this.longestRally = o.longestRally;
            this.totalHits = o.totalHits;
            this.stateCode = o.stateCode;
            this.serveTimer = o.serveTimer;
            this.serveToHost = o.serveToHost;
            this.eventFlags = o.eventFlags;
        }
    }

    public interface Listener {
        void onServerStarted(String localIp, int port);
        void onServerError(String message);
        void onNearbyHostsChanged(List<HostInfo> hosts);
        void onIncomingDuelRequest(String challengerName, String challengerIp);
        void onDuelAccepted(boolean isHost, String opponentName, int targetScore);
        void onDuelDeclined(String reason);
        void onRemotePaddleUpdate(float normX);
        void onRemoteStateUpdate(StateSnapshot snapshot);
        void onRematchRequested(String opponentName);
        void onDisconnected(String reason);
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;

    private WifiManager.MulticastLock multicastLock;

    // Host server state
    private final AtomicBoolean serverRunning = new AtomicBoolean(false);
    private ServerSocket serverSocket;
    private Thread beaconThread;
    private Thread acceptThread;
    private String hostName = "Host";
    private int hostTargetScore = 7;
    private int activeTcpPort = DEFAULT_TCP_PORT;

    // Pending duel request on Host
    private final Object pendingLock = new Object();
    private Socket pendingSocket;
    private BufferedReader pendingReader;
    private BufferedWriter pendingWriter;
    private String pendingChallengerName;
    private int pendingClientUdpPort;

    // Pending outgoing client socket (so Cancel closes it immediately)
    private volatile Socket connectingClientSocket;

    // Discovery (Client) state
    private final AtomicBoolean discoveryRunning = new AtomicBoolean(false);
    private DatagramSocket discoverySocket;
    private Thread discoveryThread;
    private final Map<String, HostInfo> discoveredHosts = new LinkedHashMap<>();

    // Active match connection (TCP for reliable control + UDP for zero-lag realtime frames)
    private final AtomicBoolean matchConnected = new AtomicBoolean(false);
    private boolean isHostRole = false;
    private String opponentName = "Opponent";
    private Socket matchSocket;
    private BufferedReader matchReader;
    private BufferedWriter matchWriter;
    private Thread matchReadThread;
    private ExecutorService sendExecutor;

    private DatagramSocket realtimeUdpSocket;
    private Thread realtimeUdpReadThread;
    private InetAddress peerAddress;
    private int peerUdpPort = 0;

    // Lock-free coalescing state for background UDP sending (zero UI thread formatting!)
    private final Object stateSendLock = new Object();
    private final StateSnapshot latestStateToSend = new StateSnapshot();
    private final StateSnapshot sendWorkerScratch = new StateSnapshot();
    private final StringBuilder sendBuilder = new StringBuilder(128);
    private final AtomicBoolean stateSendScheduled = new AtomicBoolean(false);
    private int outgoingSeq = 0;
    private int lastReceivedSeq = -1;
    private long lastStateSendNanos = 0L;

    private volatile float latestPaddleToSend = 0.5f;
    private final AtomicBoolean paddleSendScheduled = new AtomicBoolean(false);
    private long lastPaddleSendNanos = 0L;

    public LanMultiplayerManager(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isHost() {
        return isHostRole;
    }

    public boolean isConnected() {
        return matchConnected.get();
    }

    public boolean isServerRunning() {
        return serverRunning.get();
    }

    public String getOpponentName() {
        return opponentName;
    }

    // -------------------- HOST (SERVER) --------------------

    public void startHosting(String playerName, int targetScore) {
        stopAll();
        this.hostName = GameConfig.sanitizeName(playerName);
        this.hostTargetScore = targetScore;
        this.isHostRole = true;
        serverRunning.set(true);

        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServerSocket ss;
                    try {
                        ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(new InetSocketAddress(DEFAULT_TCP_PORT));
                    } catch (Exception bindErr) {
                        ss = new ServerSocket(0);
                    }
                    serverSocket = ss;
                    activeTcpPort = ss.getLocalPort();
                    final String ip = getLocalIpv4Address();
                    postToMain(new Runnable() {
                        @Override
                        public void run() {
                            if (listener != null) {
                                listener.onServerStarted(ip, activeTcpPort);
                            }
                        }
                    });

                    startBeaconBroadcaster();

                    while (serverRunning.get()) {
                        Socket client = ss.accept();
                        handleIncomingClient(client);
                    }
                } catch (final Exception e) {
                    if (serverRunning.get()) {
                        postToMain(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onServerError("Server error: " + e.getMessage());
                                }
                            }
                        });
                    }
                }
            }
        }, "PingPong-HostAccept");
        acceptThread.start();
    }

    private void startBeaconBroadcaster() {
        beaconThread = new Thread(new Runnable() {
            @Override
            public void run() {
                DatagramSocket ds = null;
                try {
                    ds = new DatagramSocket();
                    ds.setBroadcast(true);
                    while (serverRunning.get()) {
                        if (!matchConnected.get()) {
                            String payload = BEACON_PREFIX + "|" + hostName + "|" + activeTcpPort + "|" + hostTargetScore;
                            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
                            List<InetAddress> targets = getBroadcastAddresses();
                            for (InetAddress addr : targets) {
                                try {
                                    DatagramPacket packet = new DatagramPacket(data, data.length, addr, DISCOVERY_UDP_PORT);
                                    ds.send(packet);
                                } catch (Exception ignored) {
                                }
                            }
                        }
                        Thread.sleep(900L);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (ds != null) {
                        try {
                            ds.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }, "PingPong-HostBeacon");
        beaconThread.start();
    }

    private void handleIncomingClient(Socket client) {
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(8000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8));

            String line = reader.readLine();
            if (line == null || !line.startsWith("DUEL_REQ|")) {
                safeClose(client);
                return;
            }
            String[] parts = line.split("\\|");
            final String challenger = parts.length > 1 ? GameConfig.sanitizeName(parts[1]) : "Player";
            final int clientUdp = parts.length > 2 ? parseIntSafe(parts[2], 0) : 0;
            final String challengerIp = client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "";

            synchronized (pendingLock) {
                if (matchConnected.get() || pendingSocket != null) {
                    writeLineImmediate(writer, "DUEL_DECLINE|Host is busy in another request or match");
                    safeClose(client);
                    return;
                }
                client.setSoTimeout(0);
                pendingSocket = client;
                pendingReader = reader;
                pendingWriter = writer;
                pendingChallengerName = challenger;
                pendingClientUdpPort = clientUdp;
            }

            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onIncomingDuelRequest(challenger, challengerIp);
                    }
                }
            });
        } catch (Exception e) {
            safeClose(client);
        }
    }

    public void acceptPendingDuel() {
        final Socket sock;
        final BufferedReader reader;
        final BufferedWriter writer;
        final String challenger;
        final int clientUdp;
        synchronized (pendingLock) {
            sock = pendingSocket;
            reader = pendingReader;
            writer = pendingWriter;
            challenger = pendingChallengerName;
            clientUdp = pendingClientUdpPort;
            pendingSocket = null;
            pendingReader = null;
            pendingWriter = null;
            pendingChallengerName = null;
            pendingClientUdpPort = 0;
        }
        if (sock == null || writer == null || reader == null) return;

        isHostRole = true;
        opponentName = challenger != null ? challenger : "Player";
        int localUdpPort = startMatchSession(sock, reader, writer, sock.getInetAddress(), clientUdp);

        sendControlLine("DUEL_ACCEPT|" + hostName + "|" + hostTargetScore + "|" + localUdpPort);
        postToMain(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onDuelAccepted(true, opponentName, hostTargetScore);
                }
            }
        });
    }

    public void declinePendingDuel() {
        final Socket sock;
        final BufferedWriter writer;
        synchronized (pendingLock) {
            sock = pendingSocket;
            writer = pendingWriter;
            pendingSocket = null;
            pendingReader = null;
            pendingWriter = null;
            pendingChallengerName = null;
            pendingClientUdpPort = 0;
        }
        if (sock == null) return;

        new Thread(new Runnable() {
            @Override
            public void run() {
                writeLineImmediate(writer, "DUEL_DECLINE|Host declined your duel request");
                safeClose(sock);
            }
        }, "PingPong-Decline").start();
    }

    // -------------------- CLIENT (JOIN NEARBY) --------------------

    public void startDiscovery() {
        stopDiscovery();
        discoveryRunning.set(true);
        synchronized (discoveredHosts) {
            discoveredHosts.clear();
        }
        acquireMulticastLock();

        discoveryThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    discoverySocket = new DatagramSocket(null);
                    discoverySocket.setReuseAddress(true);
                    discoverySocket.setBroadcast(true);
                    discoverySocket.bind(new InetSocketAddress(DISCOVERY_UDP_PORT));
                    discoverySocket.setSoTimeout(1000);

                    byte[] buf = new byte[512];
                    String myIp = getLocalIpv4Address();

                    while (discoveryRunning.get()) {
                        try {
                            DatagramPacket packet = new DatagramPacket(buf, buf.length);
                            discoverySocket.receive(packet);
                            String msg = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8).trim();
                            String senderIp = packet.getAddress() != null ? packet.getAddress().getHostAddress() : "";
                            if (senderIp != null && !senderIp.equals(myIp) && msg.startsWith(BEACON_PREFIX + "|")) {
                                String[] parts = msg.split("\\|");
                                if (parts.length >= 4) {
                                    String name = GameConfig.sanitizeName(parts[1]);
                                    int port = parseIntSafe(parts[2], DEFAULT_TCP_PORT);
                                    int pts = parseIntSafe(parts[3], 7);
                                    long now = System.currentTimeMillis();
                                    String key = senderIp + ":" + port;
                                    synchronized (discoveredHosts) {
                                        HostInfo existing = discoveredHosts.get(key);
                                        if (existing == null) {
                                            discoveredHosts.put(key, new HostInfo(senderIp, port, name, pts, now));
                                        } else {
                                            existing.hostName = name;
                                            existing.targetScore = pts;
                                            existing.lastSeenMs = now;
                                        }
                                    }
                                    notifyHostsChanged();
                                }
                            }
                        } catch (SocketTimeoutException ignored) {
                        }

                        long now = System.currentTimeMillis();
                        boolean removed = false;
                        synchronized (discoveredHosts) {
                            Iterator<Map.Entry<String, HostInfo>> it = discoveredHosts.entrySet().iterator();
                            while (it.hasNext()) {
                                if (now - it.next().getValue().lastSeenMs > HOST_STALE_MS) {
                                    it.remove();
                                    removed = true;
                                }
                            }
                        }
                        if (removed) {
                            notifyHostsChanged();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (discoverySocket != null) {
                        try {
                            discoverySocket.close();
                        } catch (Exception ignored) {
                        }
                        discoverySocket = null;
                    }
                    releaseMulticastLock();
                }
            }
        }, "PingPong-Discovery");
        discoveryThread.start();
    }

    public void stopDiscovery() {
        discoveryRunning.set(false);
        if (discoverySocket != null) {
            try {
                discoverySocket.close();
            } catch (Exception ignored) {
            }
            discoverySocket = null;
        }
        releaseMulticastLock();
    }

    private void notifyHostsChanged() {
        final List<HostInfo> copy;
        synchronized (discoveredHosts) {
            copy = new ArrayList<>(discoveredHosts.values());
        }
        postToMain(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onNearbyHostsChanged(copy);
                }
            }
        });
    }

    public void sendDuelRequest(final String hostIp, final int port, final String myName) {
        closeMatchSession(false, null);
        cancelOutgoingDuelRequest();
        isHostRole = false;
        final String safeName = GameConfig.sanitizeName(myName);

        new Thread(new Runnable() {
            @Override
            public void run() {
                Socket sock = null;
                DatagramSocket localUdp = null;
                try {
                    localUdp = new DatagramSocket(0);
                    int myUdpPort = localUdp.getLocalPort();

                    sock = new Socket();
                    connectingClientSocket = sock;
                    sock.connect(new InetSocketAddress(hostIp.trim(), port), 5000);
                    sock.setTcpNoDelay(true);
                    sock.setSoTimeout(30000);

                    BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));

                    writeLineImmediate(writer, "DUEL_REQ|" + safeName + "|" + myUdpPort);

                    String reply = reader.readLine();
                    connectingClientSocket = null;
                    if (reply == null) {
                        safeClose(sock);
                        safeCloseUdp(localUdp);
                        notifyDeclined("Host closed the connection");
                        return;
                    }
                    if (reply.startsWith("DUEL_ACCEPT|")) {
                        String[] parts = reply.split("\\|");
                        final String remoteHostName = parts.length > 1 ? GameConfig.sanitizeName(parts[1]) : "Host";
                        final int targetPts = parts.length > 2 ? parseIntSafe(parts[2], 7) : 7;
                        final int hostUdpPort = parts.length > 3 ? parseIntSafe(parts[3], 0) : 0;

                        sock.setSoTimeout(0);
                        stopDiscovery();
                        opponentName = remoteHostName;
                        realtimeUdpSocket = localUdp;
                        startMatchSessionWithExistingUdp(sock, reader, writer, sock.getInetAddress(), hostUdpPort);

                        postToMain(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onDuelAccepted(false, remoteHostName, targetPts);
                                }
                            }
                        });
                    } else if (reply.startsWith("DUEL_DECLINE|")) {
                        String[] parts = reply.split("\\|", 2);
                        String reason = parts.length > 1 ? parts[1] : "Duel request declined";
                        safeClose(sock);
                        safeCloseUdp(localUdp);
                        notifyDeclined(reason);
                    } else {
                        safeClose(sock);
                        safeCloseUdp(localUdp);
                        notifyDeclined("Unexpected response from host");
                    }
                } catch (Exception e) {
                    connectingClientSocket = null;
                    safeClose(sock);
                    safeCloseUdp(localUdp);
                    notifyDeclined("Could not connect: " + e.getMessage());
                }
            }
        }, "PingPong-DuelClient").start();
    }

    public void cancelOutgoingDuelRequest() {
        Socket s = connectingClientSocket;
        connectingClientSocket = null;
        safeClose(s);
    }

    private void notifyDeclined(final String reason) {
        postToMain(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onDuelDeclined(reason);
                }
            }
        });
    }

    // -------------------- REALTIME MATCH SESSION --------------------

    private int startMatchSession(Socket sock, BufferedReader reader, BufferedWriter writer,
                                  InetAddress peerAddr, int remoteUdpPort) {
        try {
            realtimeUdpSocket = new DatagramSocket(0);
        } catch (Exception e) {
            realtimeUdpSocket = null;
        }
        int localPort = realtimeUdpSocket != null ? realtimeUdpSocket.getLocalPort() : 0;
        startMatchSessionWithExistingUdp(sock, reader, writer, peerAddr, remoteUdpPort);
        return localPort;
    }

    private void startMatchSessionWithExistingUdp(Socket sock, BufferedReader reader, BufferedWriter writer,
                                                  InetAddress peerAddr, int remoteUdpPort) {
        matchSocket = sock;
        matchReader = reader;
        matchWriter = writer;
        peerAddress = peerAddr;
        peerUdpPort = remoteUdpPort;
        outgoingSeq = 0;
        lastReceivedSeq = -1;
        lastStateSendNanos = 0L;
        lastPaddleSendNanos = 0L;
        matchConnected.set(true);
        sendExecutor = Executors.newSingleThreadExecutor();

        // Reliable TCP reader thread (control + discrete events + disconnect detection)
        matchReadThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String line;
                    while (matchConnected.get() && (line = matchReader.readLine()) != null) {
                        handleMatchMessage(line);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (matchConnected.compareAndSet(true, false)) {
                        closeMatchSession(true, "Opponent disconnected");
                    }
                }
            }
        }, "PingPong-MatchTcpRead");
        matchReadThread.start();

        // Low-latency UDP reader thread (60Hz ball & paddle updates without TCP head-of-line blocking)
        final DatagramSocket udpSock = realtimeUdpSocket;
        if (udpSock != null) {
            realtimeUdpReadThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[256];
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    while (matchConnected.get()) {
                        try {
                            udpSock.receive(pkt);
                            String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                            handleMatchMessage(msg);
                        } catch (Exception e) {
                            if (!matchConnected.get()) break;
                        }
                    }
                }
            }, "PingPong-MatchUdpRead");
            realtimeUdpReadThread.start();
        }
    }

    private void handleMatchMessage(String line) {
        if (line == null || line.length() < 2) return;
        char type = line.charAt(0);
        if (type == 'P' && line.charAt(1) == '|') {
            int normFixed = parseIntSafe(line.substring(2), 5000);
            float normX = normFixed / 10000f;
            Listener l = listener;
            if (l != null) {
                l.onRemotePaddleUpdate(normX);
            }
        } else if (type == 'S' && line.charAt(1) == '|') {
            String[] p = line.split("\\|");
            if (p.length >= 18) {
                int seq = parseIntSafe(p[1], 0);
                int evFlags = parseIntSafe(p[17], 0);
                // Drop out-of-order stale UDP frames unless they carry discrete events
                if (evFlags == 0 && seq <= lastReceivedSeq) {
                    return;
                }
                if (seq > lastReceivedSeq) {
                    lastReceivedSeq = seq;
                }
                StateSnapshot snap = new StateSnapshot();
                snap.seq = seq;
                snap.ballX = parseIntSafe(p[2], 5000) / 10000f;
                snap.ballY = parseIntSafe(p[3], 5000) / 10000f;
                snap.ballVx = parseIntSafe(p[4], 0) / 1000f;
                snap.ballVy = parseIntSafe(p[5], 0) / 1000f;
                snap.ballSpin = parseIntSafe(p[6], 0) / 1000f;
                snap.hostPaddleX = parseIntSafe(p[7], 5000) / 10000f;
                snap.clientPaddleX = parseIntSafe(p[8], 5000) / 10000f;
                snap.hostScore = parseIntSafe(p[9], 0);
                snap.clientScore = parseIntSafe(p[10], 0);
                snap.rally = parseIntSafe(p[11], 0);
                snap.longestRally = parseIntSafe(p[12], 0);
                snap.totalHits = parseIntSafe(p[13], 0);
                snap.stateCode = parseIntSafe(p[14], 1);
                snap.serveTimer = parseIntSafe(p[15], 0) / 1000f;
                snap.serveToHost = "1".equals(p[16]);
                snap.eventFlags = evFlags;
                Listener l = listener;
                if (l != null) {
                    l.onRemoteStateUpdate(snap);
                }
            }
        } else if (line.equals("REMATCH")) {
            lastReceivedSeq = -1;
            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onRematchRequested(opponentName);
                    }
                }
            });
        } else if (line.equals("BYE")) {
            if (matchConnected.compareAndSet(true, false)) {
                closeMatchSession(true, opponentName + " left the match");
            }
        }
    }

    public void sendPaddlePosition(float normX) {
        if (!matchConnected.get()) return;
        long now = System.nanoTime();
        latestPaddleToSend = normX;
        if (now - lastPaddleSendNanos < REALTIME_SEND_INTERVAL_NS) {
            return;
        }
        lastPaddleSendNanos = now;
        if (paddleSendScheduled.compareAndSet(false, true)) {
            ExecutorService exec = sendExecutor;
            if (exec != null && !exec.isShutdown()) {
                try {
                    exec.execute(new Runnable() {
                        @Override
                        public void run() {
                            paddleSendScheduled.set(false);
                            if (!matchConnected.get()) return;
                            int fixed = Math.round(latestPaddleToSend * 10000f);
                            String msg = "P|" + fixed;
                            sendRealtimeDatagramOrTcp(msg);
                        }
                    });
                } catch (Exception ignored) {
                    paddleSendScheduled.set(false);
                }
            } else {
                paddleSendScheduled.set(false);
            }
        }
    }

    public void sendGameState(StateSnapshot s) {
        if (!matchConnected.get()) return;
        boolean hasDiscreteEvent = (s.eventFlags != 0 || s.stateCode == 3);
        long now = System.nanoTime();
        if (!hasDiscreteEvent && (now - lastStateSendNanos < REALTIME_SEND_INTERVAL_NS)) {
            return;
        }
        lastStateSendNanos = now;

        // Copy primitives quickly under tiny lock — zero String formatting on UI thread!
        synchronized (stateSendLock) {
            int mergedEvents = latestStateToSend.eventFlags | s.eventFlags;
            latestStateToSend.copyFrom(s);
            latestStateToSend.eventFlags = mergedEvents;
        }

        if (stateSendScheduled.compareAndSet(false, true)) {
            ExecutorService exec = sendExecutor;
            if (exec != null && !exec.isShutdown()) {
                try {
                    exec.execute(new Runnable() {
                        @Override
                        public void run() {
                            stateSendScheduled.set(false);
                            if (!matchConnected.get()) return;
                            boolean reliable;
                            synchronized (stateSendLock) {
                                sendWorkerScratch.copyFrom(latestStateToSend);
                                latestStateToSend.eventFlags = 0;
                                reliable = (sendWorkerScratch.eventFlags != 0 || sendWorkerScratch.stateCode == 3);
                            }
                            outgoingSeq++;
                            String line = formatSnapshotFast(sendWorkerScratch, outgoingSeq);
                            if (reliable) {
                                // Send discrete events (hits/goals/game over) over TCP so they are never dropped
                                writeLineImmediate(matchWriter, line);
                            } else {
                                sendRealtimeDatagramOrTcp(line);
                            }
                        }
                    });
                } catch (Exception ignored) {
                    stateSendScheduled.set(false);
                }
            } else {
                stateSendScheduled.set(false);
            }
        }
    }

    private String formatSnapshotFast(StateSnapshot s, int seq) {
        sendBuilder.setLength(0);
        sendBuilder.append("S|").append(seq)
                .append('|').append(Math.round(s.ballX * 10000f))
                .append('|').append(Math.round(s.ballY * 10000f))
                .append('|').append(Math.round(s.ballVx * 1000f))
                .append('|').append(Math.round(s.ballVy * 1000f))
                .append('|').append(Math.round(s.ballSpin * 1000f))
                .append('|').append(Math.round(s.hostPaddleX * 10000f))
                .append('|').append(Math.round(s.clientPaddleX * 10000f))
                .append('|').append(s.hostScore)
                .append('|').append(s.clientScore)
                .append('|').append(s.rally)
                .append('|').append(s.longestRally)
                .append('|').append(s.totalHits)
                .append('|').append(s.stateCode)
                .append('|').append(Math.round(s.serveTimer * 1000f))
                .append('|').append(s.serveToHost ? '1' : '0')
                .append('|').append(s.eventFlags);
        return sendBuilder.toString();
    }

    private void sendRealtimeDatagramOrTcp(String msg) {
        DatagramSocket ds = realtimeUdpSocket;
        InetAddress addr = peerAddress;
        int port = peerUdpPort;
        if (ds != null && addr != null && port > 0) {
            try {
                byte[] data = msg.getBytes(StandardCharsets.UTF_8);
                ds.send(new DatagramPacket(data, data.length, addr, port));
                return;
            } catch (Exception ignored) {
            }
        }
        writeLineImmediate(matchWriter, msg);
    }

    public void sendRematch() {
        lastReceivedSeq = -1;
        sendControlLine("REMATCH");
    }

    public void leaveMatch() {
        cancelOutgoingDuelRequest();
        if (matchConnected.get()) {
            sendControlLine("BYE");
        }
        closeMatchSession(false, null);
    }

    private void sendControlLine(final String line) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        writeLineImmediate(matchWriter, line);
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void closeMatchSession(boolean notifyListener, final String reason) {
        matchConnected.set(false);
        stateSendScheduled.set(false);
        paddleSendScheduled.set(false);
        safeClose(matchSocket);
        safeCloseUdp(realtimeUdpSocket);
        matchSocket = null;
        matchReader = null;
        matchWriter = null;
        realtimeUdpSocket = null;
        peerAddress = null;
        peerUdpPort = 0;
        if (sendExecutor != null) {
            sendExecutor.shutdownNow();
            sendExecutor = null;
        }
        if (notifyListener) {
            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onDisconnected(reason != null ? reason : "Disconnected");
                    }
                }
            });
        }
    }

    public void stopAll() {
        serverRunning.set(false);
        stopDiscovery();
        cancelOutgoingDuelRequest();
        closeMatchSession(false, null);

        synchronized (pendingLock) {
            safeClose(pendingSocket);
            pendingSocket = null;
            pendingReader = null;
            pendingWriter = null;
            pendingChallengerName = null;
            pendingClientUdpPort = 0;
        }

        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {
            }
            serverSocket = null;
        }
    }

    // -------------------- NETWORK HELPERS --------------------

    public static String getLocalIpv4Address() {
        try {
            String fallback = null;
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) continue;
                String name = iface.getName().toLowerCase(Locale.US);
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String hostAddr = addr.getHostAddress();
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return hostAddr;
                        }
                        if (fallback == null) {
                            fallback = hostAddr;
                        }
                    }
                }
            }
            if (fallback != null) return fallback;
        } catch (Exception ignored) {
        }
        return "0.0.0.0";
    }

    private static List<InetAddress> getBroadcastAddresses() {
        List<InetAddress> list = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null && !list.contains(bcast)) {
                        list.add(bcast);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            InetAddress global = InetAddress.getByName("255.255.255.255");
            if (!list.contains(global)) {
                list.add(global);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("PingPongLanDiscovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        if (multicastLock != null) {
            try {
                if (multicastLock.isHeld()) {
                    multicastLock.release();
                }
            } catch (Exception ignored) {
            }
            multicastLock = null;
        }
    }

    private static void writeLineImmediate(BufferedWriter writer, String line) {
        if (writer == null || line == null) return;
        try {
            synchronized (writer) {
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private static void safeClose(Socket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void safeCloseUdp(DatagramSocket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void postToMain(Runnable r) {
        mainHandler.post(r);
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }
}
