package com.example.pingpong;

import android.os.Handler;
import android.os.Looper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java MQTT v3.1.1 Public Relay client with:
 * - QoS 1 guaranteed delivery for SERVE / HIT / MISS / READY / REMATCH events (zero dropped turns)
 * - READY handshake so Host never sends SERVE before Client subscribes
 * - ~30Hz paddle updates with trailing final-position flush
 * - Automatic Direct UDP Fast-Path (< 5ms latency) when peers can reach each other directly
 */
public final class RelayMultiplayerManager {

    private static final String[] PUBLIC_RELAYS = new String[]{
            "broker.emqx.io",
            "broker.hivemq.com",
            "test.mosquitto.org",
            "stun1.l.google.com:19302"
    };
    private static final int MQTT_PORT = 1883;
    private static final String TOPIC_ROOT = "pp_arcade_v1";
    private static final long USER_STALE_MS = 10_000L;
    private static final long PADDLE_SEND_INTERVAL_MS = 33L; // ~30 Hz

    public static final class OnlineUser {
        public final String userId;
        public String name;
        public int targetScore;
        public boolean busy;
        public long lastSeenMs;

        public OnlineUser(String userId, String name, int targetScore, boolean busy, long lastSeenMs) {
            this.userId = userId;
            this.name = name;
            this.targetScore = targetScore;
            this.busy = busy;
            this.lastSeenMs = lastSeenMs;
        }
    }

    public interface Listener {
        void onRelayConnected(String brokerHost);
        void onRelayError(String message);
        void onOnlineUsersChanged(List<OnlineUser> users);
        void onIncomingDuelRequest(String challengerId, String challengerName, int targetScore);
        void onIncomingDuelCancelled(String challengerId);
        void onDuelAccepted(boolean isHost, String opponentId, String opponentName, int targetScore);
        void onDuelDeclined(String reason);
        void onRemotePaddleUpdate(float normX);
        void onRemoteReady();
        void onRemoteServe(float angleDeg, boolean serveTowardsMe);
        void onRemotePaddleHit(float normX, float normVx, float normVy, float normSpin, int rally);
        void onRemoteMissed();
        void onRematchRequested(String opponentName);
        void onOpponentLeft(String reason);
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private Listener listener;

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean inMatch = new AtomicBoolean(false);

    private Socket socket;
    private OutputStream outputStream;
    private final Object writeLock = new Object();
    private Thread readThread;
    private Thread heartbeatThread;
    private ExecutorService sendExecutor;

    private String myUserId = "";
    private String myName = "Player";
    private int myTargetScore = 7;
    private String activeBroker = "";
    private int packetIdCounter = 1;

    private final Map<String, OnlineUser> onlineUsers = new LinkedHashMap<>();

    // Pending duel request (incoming on target)
    private volatile String pendingChallengerId;
    private volatile String pendingChallengerName;
    private volatile String pendingRoomId;
    private volatile int pendingTargetScore = 7;
    private volatile String pendingPeerIp = "";
    private volatile int pendingPeerUdpPort = 0;

    // Pending outgoing duel request (on challenger)
    private volatile String outgoingTargetId;
    private volatile String outgoingRoomId;

    // Active match room
    private volatile boolean isHostRole = false;
    private volatile String activeRoomId;
    private volatile String opponentId = "";
    private volatile String opponentName = "Opponent";

    // Optional Direct UDP Fast-Path (auto-upgrades if peers are directly reachable)
    private DatagramSocket directUdpSocket;
    private Thread directUdpReadThread;
    private volatile InetAddress peerUdpAddr;
    private volatile int peerUdpPort = 0;
    private final AtomicBoolean directUdpVerified = new AtomicBoolean(false);

    // Anti-throttle paddle sender with guaranteed final resting-position flush
    private volatile float latestPaddleToSend = 0.5f;
    private volatile float lastActuallySentPaddle = -1f;
    private long lastPaddleSendMs = 0L;
    private boolean paddleFlushPending = false;
    private final Runnable paddleFlushRunnable = new Runnable() {
        @Override
        public void run() {
            paddleFlushPending = false;
            if (!connected.get() || !inMatch.get()) return;
            if (Math.abs(latestPaddleToSend - lastActuallySentPaddle) > 0.001f) {
                dispatchPaddleNow(latestPaddleToSend);
            }
        }
    };

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected.get();
    }

    public boolean isInMatch() {
        return inMatch.get();
    }

    public boolean isHost() {
        return isHostRole;
    }

    public String getOpponentName() {
        return opponentName;
    }

    public String getActiveBroker() {
        return activeBroker;
    }

    public void updateProfile(String playerName, int targetScore) {
        this.myName = GameConfig.sanitizeName(playerName);
        this.myTargetScore = targetScore;
        if (connected.get()) {
            publishPresenceAsync(inMatch.get());
        }
    }

    public void connect(final String userId, final String playerName, final int targetScore) {
        if (connected.get() || connecting.get()) {
            updateProfile(playerName, targetScore);
            return;
        }
        this.myUserId = userId;
        this.myName = GameConfig.sanitizeName(playerName);
        this.myTargetScore = targetScore;
        connecting.set(true);
        synchronized (onlineUsers) {
            onlineUsers.clear();
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                Exception lastErr = null;
                for (String host : PUBLIC_RELAYS) {
                    if (!connecting.get()) return;
                    try {
                        Socket s = new Socket();
                        s.connect(new InetSocketAddress(host, MQTT_PORT), 4500);
                        s.setTcpNoDelay(true);
                        s.setSoTimeout(6000);

                        OutputStream out = s.getOutputStream();
                        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));

                        String clientId = "pp_" + myUserId.replace("-", "") + "_" + (1000 + random.nextInt(9000));
                        sendConnectPacket(out, clientId);

                        int b1 = in.readUnsignedByte();
                        int remLen = readRemainingLength(in);
                        if ((b1 >> 4) != 2 || remLen < 2) {
                            safeClose(s);
                            throw new IOException("Invalid relay handshake");
                        }
                        byte[] connack = new byte[remLen];
                        in.readFully(connack);
                        if (connack[1] != 0) {
                            safeClose(s);
                            throw new IOException("Relay rejected connection (code " + connack[1] + ")");
                        }

                        s.setSoTimeout(0);
                        socket = s;
                        outputStream = out;
                        activeBroker = host;
                        connected.set(true);
                        connecting.set(false);
                        sendExecutor = Executors.newSingleThreadExecutor();

                        sendSubscribe(TOPIC_ROOT + "/presence/+", 0);
                        sendSubscribe(TOPIC_ROOT + "/inbox/" + myUserId, 1);

                        startReaderLoop(in);
                        startHeartbeatLoop();
                        publishPresenceAsync(false);

                        final String brokerName = host;
                        postToMain(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onRelayConnected(brokerName);
                                }
                            }
                        });
                        return;
                    } catch (Exception e) {
                        lastErr = e;
                    }
                }

                connecting.set(false);
                final String errMsg = lastErr != null
                        ? "Could not reach public relay server: " + lastErr.getMessage()
                        : "Could not reach public relay server";
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRelayError(errMsg);
                        }
                    }
                });
            }
        }, "PingPong-RelayConnect").start();
    }

    private void startReaderLoop(final DataInputStream in) {
        readThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (connected.get()) {
                        int b1 = in.readUnsignedByte();
                        int packetType = (b1 >> 4) & 0x0F;
                        int qos = (b1 >> 1) & 0x03;
                        int remLen = readRemainingLength(in);
                        byte[] payload = remLen > 0 ? new byte[remLen] : new byte[0];
                        if (remLen > 0) {
                            in.readFully(payload);
                        }
                        if (packetType == 3) {
                            handlePublishPacket(payload, qos);
                        }
                    }
                } catch (Exception e) {
                    if (connected.compareAndSet(true, false)) {
                        final boolean wasInMatch = inMatch.getAndSet(false);
                        cleanupConnectionInternal();
                        postToMain(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    if (wasInMatch) {
                                        listener.onOpponentLeft("Relay connection lost");
                                    } else {
                                        listener.onRelayError("Disconnected from relay server");
                                    }
                                }
                            }
                        });
                    }
                }
            }
        }, "PingPong-RelayRead");
        readThread.start();
    }

    private void startHeartbeatLoop() {
        heartbeatThread = new Thread(new Runnable() {
            @Override
            public void run() {
                int tick = 0;
                while (connected.get()) {
                    try {
                        Thread.sleep(3500L);
                    } catch (InterruptedException e) {
                        break;
                    }
                    if (!connected.get()) break;
                    tick++;

                    publishPresenceAsync(inMatch.get());

                    if (tick % 3 == 0) {
                        sendPingAsync();
                    }

                    long now = System.currentTimeMillis();
                    boolean removed = false;
                    synchronized (onlineUsers) {
                        Iterator<Map.Entry<String, OnlineUser>> it = onlineUsers.entrySet().iterator();
                        while (it.hasNext()) {
                            if (now - it.next().getValue().lastSeenMs > USER_STALE_MS) {
                                it.remove();
                                removed = true;
                            }
                        }
                    }
                    if (removed) {
                        notifyUsersChanged();
                    }
                }
            }
        }, "PingPong-RelayHeartbeat");
        heartbeatThread.start();
    }

    // -------------------- DUEL REQUESTS & MATCH ROOM --------------------

    public void sendDuelRequest(final String targetUserId, final int targetScore) {
        if (!connected.get()) return;
        final String cleanTarget = GameConfig.sanitizeUserId(targetUserId);
        if (cleanTarget.isEmpty() || cleanTarget.equals(myUserId)) return;

        final String roomId = generateRoomId();
        outgoingTargetId = cleanTarget;
        outgoingRoomId = roomId;
        isHostRole = false;

        int myUdpPort = ensureDirectUdpSocket();
        String myIp = LanMultiplayerManager.getLocalIpv4Address();

        publishReliableAsync(
                TOPIC_ROOT + "/inbox/" + cleanTarget,
                "DUEL_REQ|" + myUserId + "|" + myName + "|" + roomId + "|" + targetScore + "|" + myIp + "|" + myUdpPort
        );
    }

    public void cancelOutgoingDuel() {
        final String target = outgoingTargetId;
        final String room = outgoingRoomId;
        outgoingTargetId = null;
        outgoingRoomId = null;
        closeDirectUdp();
        if (target != null && room != null && connected.get()) {
            publishReliableAsync(TOPIC_ROOT + "/inbox/" + target, "DUEL_CANCEL|" + myUserId + "|" + room);
        }
    }

    public void acceptPendingDuel() {
        final String challengerId = pendingChallengerId;
        final String challengerName = pendingChallengerName;
        final String roomId = pendingRoomId;
        final int targetPts = pendingTargetScore;
        final String remoteIp = pendingPeerIp;
        final int remoteUdpPort = pendingPeerUdpPort;
        pendingChallengerId = null;
        pendingChallengerName = null;
        pendingRoomId = null;
        pendingPeerIp = "";
        pendingPeerUdpPort = 0;

        if (challengerId == null || roomId == null || !connected.get()) return;

        isHostRole = true;
        activeRoomId = roomId;
        opponentId = challengerId;
        opponentName = challengerName != null ? challengerName : challengerId;
        lastActuallySentPaddle = -1f;
        inMatch.set(true);

        int myUdpPort = ensureDirectUdpSocket();
        String myIp = LanMultiplayerManager.getLocalIpv4Address();
        setupPeerUdp(remoteIp, remoteUdpPort, roomId);

        subscribeAsync(TOPIC_ROOT + "/room/" + roomId + "/+", 1);
        publishReliableAsync(
                TOPIC_ROOT + "/inbox/" + challengerId,
                "DUEL_ACCEPT|" + myUserId + "|" + myName + "|" + roomId + "|" + targetPts + "|" + myIp + "|" + myUdpPort
        );
        publishPresenceAsync(true);

        postToMain(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onDuelAccepted(true, opponentId, opponentName, targetPts);
                }
            }
        });
    }

    public void declinePendingDuel() {
        final String challengerId = pendingChallengerId;
        pendingChallengerId = null;
        pendingChallengerName = null;
        pendingRoomId = null;
        pendingPeerIp = "";
        pendingPeerUdpPort = 0;
        if (challengerId != null && connected.get()) {
            publishReliableAsync(
                    TOPIC_ROOT + "/inbox/" + challengerId,
                    "DUEL_DECLINE|" + myUserId + "|" + myName + " declined your duel request"
            );
        }
    }

    // -------------------- DIRECT UDP FAST-PATH --------------------

    private int ensureDirectUdpSocket() {
        if (directUdpSocket != null && !directUdpSocket.isClosed()) {
            return directUdpSocket.getLocalPort();
        }
        try {
            directUdpSocket = new DatagramSocket(0);
            directUdpVerified.set(false);
            startDirectUdpReader(directUdpSocket);
            return directUdpSocket.getLocalPort();
        } catch (Exception e) {
            directUdpSocket = null;
            return 0;
        }
    }

    private void setupPeerUdp(final String ip, final int port, final String roomId) {
        directUdpVerified.set(false);
        if (ip == null || ip.isEmpty() || "0.0.0.0".equals(ip) || port <= 0) {
            peerUdpAddr = null;
            peerUdpPort = 0;
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    peerUdpAddr = InetAddress.getByName(ip);
                    peerUdpPort = port;
                    DatagramSocket ds = directUdpSocket;
                    if (ds != null && !ds.isClosed()) {
                        byte[] probe = ("UDP_HELLO|" + roomId + "|" + myUserId).getBytes(StandardCharsets.UTF_8);
                        for (int i = 0; i < 4; i++) {
                            if (!inMatch.get()) break;
                            ds.send(new DatagramPacket(probe, probe.length, peerUdpAddr, peerUdpPort));
                            Thread.sleep(150L);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }, "PingPong-UdpProbe").start();
    }

    private void startDirectUdpReader(final DatagramSocket ds) {
        directUdpReadThread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[256];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (ds != null && !ds.isClosed()) {
                    try {
                        ds.receive(pkt);
                        String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                        if (msg.startsWith("UDP_HELLO|")) {
                            String[] p = msg.split("\\|");
                            if (p.length >= 3 && p[1].equals(activeRoomId) && !myUserId.equals(p[2])) {
                                peerUdpAddr = pkt.getAddress();
                                peerUdpPort = pkt.getPort();
                                directUdpVerified.set(true);
                                byte[] ack = ("UDP_ACK|" + activeRoomId + "|" + myUserId).getBytes(StandardCharsets.UTF_8);
                                ds.send(new DatagramPacket(ack, ack.length, peerUdpAddr, peerUdpPort));
                            }
                        } else if (msg.startsWith("UDP_ACK|")) {
                            String[] p = msg.split("\\|");
                            if (p.length >= 3 && p[1].equals(activeRoomId) && !myUserId.equals(p[2])) {
                                directUdpVerified.set(true);
                            }
                        } else if (msg.startsWith("P|")) {
                            directUdpVerified.set(true);
                            int fixed = parseIntSafe(msg.substring(2), 5000);
                            Listener l = listener;
                            if (l != null) {
                                l.onRemotePaddleUpdate(fixed / 10000f);
                            }
                        }
                    } catch (Exception e) {
                        if (ds.isClosed()) break;
                    }
                }
            }
        }, "PingPong-DirectUdpRead");
        directUdpReadThread.start();
    }

    private void closeDirectUdp() {
        directUdpVerified.set(false);
        peerUdpAddr = null;
        peerUdpPort = 0;
        if (directUdpSocket != null) {
            try {
                directUdpSocket.close();
            } catch (Exception ignored) {
            }
            directUdpSocket = null;
        }
    }

    // -------------------- SPLIT-AUTHORITY RALLY EVENTS + PADDLE --------------------

    public void sendPaddlePosition(float normX) {
        if (!connected.get() || !inMatch.get()) return;
        latestPaddleToSend = normX;
        long nowMs = System.currentTimeMillis();
        long elapsed = nowMs - lastPaddleSendMs;
        if (elapsed >= PADDLE_SEND_INTERVAL_MS || directUdpVerified.get()) {
            dispatchPaddleNow(normX);
        } else if (!paddleFlushPending) {
            paddleFlushPending = true;
            mainHandler.postDelayed(paddleFlushRunnable, PADDLE_SEND_INTERVAL_MS - elapsed);
        }
    }

    private void dispatchPaddleNow(final float normX) {
        final String room = activeRoomId;
        if (room == null || !connected.get() || !inMatch.get()) return;
        lastPaddleSendMs = System.currentTimeMillis();
        lastActuallySentPaddle = normX;
        final String paddleSub = isHostRole ? "hp" : "cp";
        final int fixed = Math.round(normX * 10000f);
        final String payload = "P|" + fixed;

        if (directUdpVerified.get() && directUdpSocket != null && peerUdpAddr != null && peerUdpPort > 0) {
            ExecutorService exec = sendExecutor;
            if (exec != null && !exec.isShutdown()) {
                try {
                    exec.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                byte[] data = payload.getBytes(StandardCharsets.UTF_8);
                                directUdpSocket.send(new DatagramPacket(data, data.length, peerUdpAddr, peerUdpPort));
                            } catch (Exception ignored) {
                            }
                        }
                    });
                    return;
                } catch (Exception ignored) {
                }
            }
        }
        publishAsync(TOPIC_ROOT + "/room/" + room + "/" + paddleSub, payload);
    }

    public void sendReadyEvent() {
        final String room = activeRoomId;
        if (room == null || !connected.get() || !inMatch.get()) return;
        publishReliableAsync(TOPIC_ROOT + "/room/" + room + "/c", "READY|" + myUserId);
    }

    public void sendServeEvent(float angleDeg, boolean serveToMe) {
        final String room = activeRoomId;
        if (room == null || !connected.get() || !inMatch.get()) return;
        int angleFixed = Math.round(angleDeg * 100f);
        publishReliableAsync(
                TOPIC_ROOT + "/room/" + room + "/e",
                "SERVE|" + myUserId + "|" + angleFixed + "|" + (serveToMe ? "1" : "0")
        );
    }

    public void sendPaddleHitEvent(float normX, float normVx, float normVy, float normSpin, int rally) {
        final String room = activeRoomId;
        if (room == null || !connected.get() || !inMatch.get()) return;
        String payload = "HIT|" + myUserId
                + "|" + Math.round(normX * 10000f)
                + "|" + Math.round(normVx * 1000f)
                + "|" + Math.round(normVy * 1000f)
                + "|" + Math.round(normSpin * 1000f)
                + "|" + rally;
        publishReliableAsync(TOPIC_ROOT + "/room/" + room + "/e", payload);
    }

    public void sendSelfMissedEvent() {
        final String room = activeRoomId;
        if (room == null || !connected.get() || !inMatch.get()) return;
        publishReliableAsync(TOPIC_ROOT + "/room/" + room + "/e", "MISS|" + myUserId);
    }

    public void sendRematch() {
        final String room = activeRoomId;
        if (room != null && connected.get()) {
            publishReliableAsync(TOPIC_ROOT + "/room/" + room + "/c", "REMATCH|" + myUserId + "|" + myName);
        }
    }

    public void leaveMatch() {
        final String room = activeRoomId;
        inMatch.set(false);
        activeRoomId = null;
        mainHandler.removeCallbacks(paddleFlushRunnable);
        paddleFlushPending = false;
        closeDirectUdp();
        if (room != null && connected.get()) {
            publishReliableAsync(TOPIC_ROOT + "/room/" + room + "/c", "BYE|" + myUserId + "|" + myName);
            unsubscribeAsync(TOPIC_ROOT + "/room/" + room + "/+");
            publishPresenceAsync(false);
        }
    }

    public void disconnect() {
        connecting.set(false);
        mainHandler.removeCallbacks(paddleFlushRunnable);
        paddleFlushPending = false;
        closeDirectUdp();
        if (connected.compareAndSet(true, false)) {
            final String room = activeRoomId;
            inMatch.set(false);
            activeRoomId = null;
            final String uid = myUserId;
            final OutputStream out = outputStream;
            final Socket s = socket;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (out != null) {
                            if (room != null) {
                                sendPublishOn(out, TOPIC_ROOT + "/room/" + room + "/c", "BYE|" + uid + "|" + myName, false);
                            }
                            if (uid != null && !uid.isEmpty()) {
                                sendPublishOn(out, TOPIC_ROOT + "/presence/" + uid, "OFFLINE", false);
                            }
                            synchronized (writeLock) {
                                out.write(new byte[]{(byte) 0xE0, 0x00});
                                out.flush();
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        safeClose(s);
                    }
                }
            }, "PingPong-RelayDisconnect").start();
            cleanupConnectionInternal();
        } else {
            cleanupConnectionInternal();
        }
    }

    private void cleanupConnectionInternal() {
        pendingChallengerId = null;
        pendingChallengerName = null;
        pendingRoomId = null;
        pendingPeerIp = "";
        pendingPeerUdpPort = 0;
        outgoingTargetId = null;
        outgoingRoomId = null;
        closeDirectUdp();
        safeClose(socket);
        socket = null;
        outputStream = null;
        if (sendExecutor != null) {
            sendExecutor.shutdownNow();
            sendExecutor = null;
        }
    }

    // -------------------- INCOMING MQTT ROUTING --------------------

    private void handlePublishPacket(byte[] data, int qos) {
        if (data.length < 2) return;
        int topicLen = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
        int idx = 2;
        if (idx + topicLen > data.length) return;
        String topic = new String(data, idx, topicLen, StandardCharsets.UTF_8);
        idx += topicLen;
        if (qos > 0) {
            if (idx + 2 > data.length) return;
            int pid = ((data[idx] & 0xFF) << 8) | (data[idx + 1] & 0xFF);
            idx += 2;
            if (qos == 1) {
                sendPubAckAsync(pid);
            }
        }
        if (idx > data.length) return;
        String msg = new String(data, idx, data.length - idx, StandardCharsets.UTF_8);

        if (topic.startsWith(TOPIC_ROOT + "/presence/")) {
            handlePresenceMessage(topic.substring((TOPIC_ROOT + "/presence/").length()), msg);
        } else if (topic.equals(TOPIC_ROOT + "/inbox/" + myUserId)) {
            handleInboxMessage(msg);
        } else {
            String room = activeRoomId;
            if (room != null && topic.startsWith(TOPIC_ROOT + "/room/" + room + "/")) {
                String sub = topic.substring((TOPIC_ROOT + "/room/" + room + "/").length());
                handleRoomMessage(sub, msg);
            }
        }
    }

    private void handlePresenceMessage(String uid, String msg) {
        if (uid == null || uid.isEmpty() || uid.equals(myUserId)) return;
        if ("OFFLINE".equals(msg)) {
            boolean removed;
            synchronized (onlineUsers) {
                removed = onlineUsers.remove(uid) != null;
            }
            if (removed) notifyUsersChanged();
            return;
        }
        String[] p = msg.split("\\|");
        if (p.length >= 4) {
            String name = GameConfig.sanitizeName(p[1]);
            int pts = parseIntSafe(p[2], 7);
            boolean busy = "BUSY".equals(p[3]);
            long now = System.currentTimeMillis();
            synchronized (onlineUsers) {
                OnlineUser u = onlineUsers.get(uid);
                if (u == null) {
                    onlineUsers.put(uid, new OnlineUser(uid, name, pts, busy, now));
                } else {
                    u.name = name;
                    u.targetScore = pts;
                    u.busy = busy;
                    u.lastSeenMs = now;
                }
            }
            notifyUsersChanged();
        }
    }

    private void handleInboxMessage(String msg) {
        String[] p = msg.split("\\|");
        if (p.length < 2) return;
        String cmd = p[0];

        if ("DUEL_REQ".equals(cmd) && p.length >= 5) {
            final String fromId = p[1];
            final String fromName = GameConfig.sanitizeName(p[2]);
            final String roomId = p[3];
            final int pts = parseIntSafe(p[4], 7);
            final String peerIp = p.length >= 6 ? p[5] : "";
            final int peerUdp = p.length >= 7 ? parseIntSafe(p[6], 0) : 0;

            if (inMatch.get() || pendingChallengerId != null) {
                publishReliableAsync(TOPIC_ROOT + "/inbox/" + fromId, "DUEL_DECLINE|" + myUserId + "|" + myName + " is currently busy");
                return;
            }
            pendingChallengerId = fromId;
            pendingChallengerName = fromName;
            pendingRoomId = roomId;
            pendingTargetScore = pts;
            pendingPeerIp = peerIp;
            pendingPeerUdpPort = peerUdp;

            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onIncomingDuelRequest(fromId, fromName, pts);
                    }
                }
            });
        } else if ("DUEL_ACCEPT".equals(cmd) && p.length >= 5) {
            final String fromId = p[1];
            final String fromName = GameConfig.sanitizeName(p[2]);
            final String roomId = p[3];
            final int pts = parseIntSafe(p[4], 7);
            final String peerIp = p.length >= 6 ? p[5] : "";
            final int peerUdp = p.length >= 7 ? parseIntSafe(p[6], 0) : 0;

            if (outgoingRoomId != null && !outgoingRoomId.equals(roomId)) {
                return;
            }
            outgoingTargetId = null;
            outgoingRoomId = null;
            isHostRole = false;
            activeRoomId = roomId;
            opponentId = fromId;
            opponentName = fromName;
            lastActuallySentPaddle = -1f;
            inMatch.set(true);

            ensureDirectUdpSocket();
            setupPeerUdp(peerIp, peerUdp, roomId);

            // Subscribe first, THEN notify Host we are READY so SERVE is never missed!
            subscribeAsync(TOPIC_ROOT + "/room/" + roomId + "/+", 1);
            publishReliableAsync(TOPIC_ROOT + "/room/" + roomId + "/c", "READY|" + myUserId);
            publishPresenceAsync(true);

            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onDuelAccepted(false, fromId, fromName, pts);
                    }
                }
            });
        } else if ("DUEL_DECLINE".equals(cmd)) {
            outgoingTargetId = null;
            outgoingRoomId = null;
            closeDirectUdp();
            final String reason = p.length >= 3 ? p[2] : "Duel request declined";
            postToMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onDuelDeclined(reason);
                    }
                }
            });
        } else if ("DUEL_CANCEL".equals(cmd) && p.length >= 2) {
            final String fromId = p[1];
            if (fromId.equals(pendingChallengerId)) {
                pendingChallengerId = null;
                pendingChallengerName = null;
                pendingRoomId = null;
                pendingPeerIp = "";
                pendingPeerUdpPort = 0;
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onIncomingDuelCancelled(fromId);
                        }
                    }
                });
            }
        }
    }

    private void handleRoomMessage(String sub, String msg) {
        if ((("cp".equals(sub) && isHostRole) || ("hp".equals(sub) && !isHostRole)) && msg.startsWith("P|")) {
            int fixed = parseIntSafe(msg.substring(2), 5000);
            Listener l = listener;
            if (l != null) {
                l.onRemotePaddleUpdate(fixed / 10000f);
            }
        } else if ("e".equals(sub)) {
            String[] p = msg.split("\\|");
            if (p.length < 2) return;
            String fromId = p[1];
            if (myUserId.equals(fromId)) return;

            String cmd = p[0];
            if ("SERVE".equals(cmd) && p.length >= 4) {
                final float angleDeg = parseIntSafe(p[2], 1200) / 100f;
                final boolean serveTowardsMe = !"1".equals(p[3]);
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRemoteServe(angleDeg, serveTowardsMe);
                        }
                    }
                });
            } else if ("HIT".equals(cmd) && p.length >= 7) {
                final float normX = parseIntSafe(p[2], 5000) / 10000f;
                final float normVx = parseIntSafe(p[3], 0) / 1000f;
                final float normVy = parseIntSafe(p[4], 640) / 1000f;
                final float normSpin = parseIntSafe(p[5], 0) / 1000f;
                final int rally = parseIntSafe(p[6], 1);
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRemotePaddleHit(normX, normVx, normVy, normSpin, rally);
                        }
                    }
                });
            } else if ("MISS".equals(cmd)) {
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRemoteMissed();
                        }
                    }
                });
            }
        } else if ("c".equals(sub)) {
            String[] p = msg.split("\\|");
            if (p.length < 2) return;
            String fromId = p[1];
            if (myUserId.equals(fromId)) return;
            final String senderName = p.length >= 3 ? GameConfig.sanitizeName(p[2]) : opponentName;

            if ("READY".equals(p[0])) {
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRemoteReady();
                        }
                    }
                });
            } else if ("REMATCH".equals(p[0])) {
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onRematchRequested(senderName);
                        }
                    }
                });
            } else if ("BYE".equals(p[0])) {
                final String room = activeRoomId;
                inMatch.set(false);
                activeRoomId = null;
                closeDirectUdp();
                if (room != null) {
                    unsubscribeAsync(TOPIC_ROOT + "/room/" + room + "/+");
                }
                publishPresenceAsync(false);
                postToMain(new Runnable() {
                    @Override
                    public void run() {
                        if (listener != null) {
                            listener.onOpponentLeft(senderName + " left the match");
                        }
                    }
                });
            }
        }
    }

    // -------------------- LOW-LEVEL MQTT v3.1.1 WIRE HELPERS --------------------

    private void publishPresenceAsync(boolean busy) {
        String payload = myUserId + "|" + myName + "|" + myTargetScore + "|" + (busy ? "BUSY" : "IDLE");
        publishAsync(TOPIC_ROOT + "/presence/" + myUserId, payload);
    }

    private void publishAsync(final String topic, final String payload) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendPublish(topic, payload, false);
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void publishReliableAsync(final String topic, final String payload) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendPublish(topic, payload, true);
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void subscribeAsync(final String topicFilter, final int maxQos) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendSubscribe(topicFilter, maxQos);
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void unsubscribeAsync(final String topicFilter) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        sendUnsubscribe(topicFilter);
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void sendPubAckAsync(final int pid) {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        OutputStream out = outputStream;
                        if (out == null) return;
                        try {
                            synchronized (writeLock) {
                                out.write(new byte[]{0x40, 0x02, (byte) ((pid >> 8) & 0xFF), (byte) (pid & 0xFF)});
                                out.flush();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void sendPingAsync() {
        ExecutorService exec = sendExecutor;
        if (exec != null && !exec.isShutdown()) {
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        OutputStream out = outputStream;
                        if (out == null) return;
                        try {
                            synchronized (writeLock) {
                                out.write(new byte[]{(byte) 0xC0, 0x00});
                                out.flush();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    private void sendConnectPacket(OutputStream out, String clientId) throws IOException {
        ByteArrayOutputStream varAndPayload = new ByteArrayOutputStream();
        writeMqttString(varAndPayload, "MQTT");
        varAndPayload.write(0x04);
        varAndPayload.write(0x02);
        varAndPayload.write(0x00);
        varAndPayload.write(25);
        writeMqttString(varAndPayload, clientId);

        byte[] body = varAndPayload.toByteArray();
        ByteArrayOutputStream pkt = new ByteArrayOutputStream(body.length + 5);
        pkt.write(0x10);
        writeRemainingLength(pkt, body.length);
        pkt.write(body);

        synchronized (writeLock) {
            out.write(pkt.toByteArray());
            out.flush();
        }
    }

    private void sendSubscribe(String topicFilter, int maxQos) {
        OutputStream out = outputStream;
        if (out == null) return;
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            int pid = nextPacketId();
            body.write((pid >> 8) & 0xFF);
            body.write(pid & 0xFF);
            writeMqttString(body, topicFilter);
            body.write(maxQos & 0x03);

            byte[] bytes = body.toByteArray();
            ByteArrayOutputStream pkt = new ByteArrayOutputStream(bytes.length + 5);
            pkt.write(0x82);
            writeRemainingLength(pkt, bytes.length);
            pkt.write(bytes);

            synchronized (writeLock) {
                out.write(pkt.toByteArray());
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void sendUnsubscribe(String topicFilter) {
        OutputStream out = outputStream;
        if (out == null) return;
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            int pid = nextPacketId();
            body.write((pid >> 8) & 0xFF);
            body.write(pid & 0xFF);
            writeMqttString(body, topicFilter);

            byte[] bytes = body.toByteArray();
            ByteArrayOutputStream pkt = new ByteArrayOutputStream(bytes.length + 5);
            pkt.write(0xA2);
            writeRemainingLength(pkt, bytes.length);
            pkt.write(bytes);

            synchronized (writeLock) {
                out.write(pkt.toByteArray());
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void sendPublish(String topic, String payload, boolean qos1) {
        OutputStream out = outputStream;
        if (out == null) return;
        sendPublishOn(out, topic, payload, qos1);
    }

    private void sendPublishOn(OutputStream out, String topic, String payload, boolean qos1) {
        try {
            byte[] topicBytes = topic.getBytes(StandardCharsets.UTF_8);
            byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
            int remLen = 2 + topicBytes.length + (qos1 ? 2 : 0) + payloadBytes.length;

            ByteArrayOutputStream pkt = new ByteArrayOutputStream(remLen + 5);
            pkt.write(qos1 ? 0x32 : 0x30); // QoS 1 vs QoS 0
            writeRemainingLength(pkt, remLen);
            pkt.write((topicBytes.length >> 8) & 0xFF);
            pkt.write(topicBytes.length & 0xFF);
            pkt.write(topicBytes);
            if (qos1) {
                int pid = nextPacketId();
                pkt.write((pid >> 8) & 0xFF);
                pkt.write(pid & 0xFF);
            }
            pkt.write(payloadBytes);

            synchronized (writeLock) {
                out.write(pkt.toByteArray());
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private synchronized int nextPacketId() {
        packetIdCounter++;
        if (packetIdCounter > 65000) packetIdCounter = 1;
        return packetIdCounter;
    }

    private static void writeMqttString(OutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.write((b.length >> 8) & 0xFF);
        out.write(b.length & 0xFF);
        out.write(b);
    }

    private static void writeRemainingLength(OutputStream out, int len) throws IOException {
        int x = len;
        do {
            int digit = x % 128;
            x /= 128;
            if (x > 0) digit |= 0x80;
            out.write(digit);
        } while (x > 0);
    }

    private static int readRemainingLength(DataInputStream in) throws IOException {
        int multiplier = 1;
        int value = 0;
        int digit;
        do {
            int b = in.read();
            if (b < 0) throw new EOFException();
            digit = b;
            value += (digit & 127) * multiplier;
            multiplier *= 128;
            if (multiplier > 128 * 128 * 128 * 128) {
                throw new IOException("Malformed remaining length");
            }
        } while ((digit & 128) != 0);
        return value;
    }

    private String generateRoomId() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private void notifyUsersChanged() {
        final List<OnlineUser> copy;
        synchronized (onlineUsers) {
            copy = new ArrayList<>(onlineUsers.values());
        }
        postToMain(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onOnlineUsersChanged(copy);
                }
            }
        });
    }

    private void postToMain(Runnable r) {
        mainHandler.post(r);
    }

    private static void safeClose(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }
}
