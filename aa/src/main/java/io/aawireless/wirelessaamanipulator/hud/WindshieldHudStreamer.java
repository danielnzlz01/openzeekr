package io.aawireless.wirelessaamanipulator.hud;

import android.content.Context;
import android.net.Network;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.aawireless.wirelessaamanipulator.helpers.AAMessage;
import io.aawireless.wirelessaamanipulator.helpers.interfaces.ServiceThreadPair;
import io.aawireless.wirelessaamanipulator.proto.MediaMessageId;
import io.aawireless.wirelessaamanipulator.proto.Start;
import io.aawireless.wirelessaamanipulator.status.AaDiagLog;

/**
 * Non-blocking local 5 GHz AA Wi-Fi streamer sending tapped Waze H.264 video (preferring clean
 * cluster channel {@code svc#21} when available, otherwise {@code DISPLAY_TYPE_MAIN}) plus live
 * Arrival SoC / ETA / Mexico Fotocívicas &amp; Police telemetry and live HUD config to
 * {@code zeekr-shortcut-car}'s {@code HudNavServer} on port {@value #PORT}.
 *
 * <p>Never blocks {@code CarSimulator}: video frames are copied into a bounded queue that drops
 * non-keyframe P-frames under congestion while always preserving SPS/PPS and IDR keyframes.
 * Live config updates coalesce in an {@link AtomicReference} so rapid slider drags never flood
 * or evict video frames.</p>
 */
public final class WindshieldHudStreamer {

    private static final String TAG = "WindshieldHudStreamer";

    public static final int PORT = 19783;
    private static final byte[] MAGIC = new byte[]{'O', 'Z', 'H', 'D'};
    private static final byte VERSION = 1;

    private static final byte TYPE_AUTH = 1;
    private static final byte TYPE_VIDEO_CONFIG = 2;
    private static final byte TYPE_VIDEO_FRAME = 3;
    private static final byte TYPE_TELEMETRY = 4;
    public static final byte TYPE_CONFIG = 5;
    public static final byte TYPE_STATUS = 6;
    /** Clean stop packet sent right before closing the socket so Display 3 detaches immediately. */
    public static final byte TYPE_STOP = 7;
    /** Lightweight health/RTT probe packet replied to with TYPE_STATUS("pong:..."). */
    public static final byte TYPE_PING = 8;
    private static final int MAX_STATUS_BYTES = 16 * 1024;

    private static final int QUEUE_CAPACITY = 24;
    private static final long TELEMETRY_INTERVAL_MS = 500L;
    /** Stop sending TYPE_TELEMETRY heartbeats if no video frame has been tapped for 3 s. */
    static final long VIDEO_ACTIVE_WINDOW_MS = 3_000L;

    /** Live status codes exposed to OpenZeekr's Android Auto tab. */
    public static final String STATUS_OFF = "off";
    public static final String STATUS_NO_TOKEN = "no_token";
    public static final String STATUS_WAITING_AA = "waiting_aa";
    public static final String STATUS_CONNECTING = "connecting";
    public static final String STATUS_STREAMING = "streaming";

    /** Live Radxa / AA HUD streamer diagnostics snapshot exposed to OpenZeekr's AA tab & Self-Test. */
    public static final class DiagnosticsSnapshot {
        public final String statusCode;
        public final String statusSource;
        public final String targetHost;
        public final int port;
        public final int liveFps;
        public final int liveBitrateKbps;
        public final long droppedFrames;
        public final long totalFramesSent;
        public final String lastCarStatus;

        public DiagnosticsSnapshot(
                String statusCode,
                String statusSource,
                String targetHost,
                int port,
                int liveFps,
                int liveBitrateKbps,
                long droppedFrames,
                long totalFramesSent,
                String lastCarStatus
        ) {
            this.statusCode = statusCode == null ? STATUS_OFF : statusCode;
            this.statusSource = statusSource == null ? "" : statusSource;
            this.targetHost = targetHost == null ? "" : targetHost;
            this.port = port;
            this.liveFps = Math.max(0, liveFps);
            this.liveBitrateKbps = Math.max(0, liveBitrateKbps);
            this.droppedFrames = Math.max(0L, droppedFrames);
            this.totalFramesSent = Math.max(0L, totalFramesSent);
            this.lastCarStatus = lastCarStatus == null ? "" : lastCarStatus;
        }
    }

    /** Result of a 1-tap non-disruptive TCP HUD link probe to {@code HudNavServer}. */
    public static final class ProbeResult {
        public final boolean ok;
        public final String host;
        public final long rttMs;
        public final String carReply;
        public final String error;

        public ProbeResult(boolean ok, String host, long rttMs, String carReply, String error) {
            this.ok = ok;
            this.host = host == null ? "" : host;
            this.rttMs = Math.max(0L, rttMs);
            this.carReply = carReply == null ? "" : carReply;
            this.error = error == null ? "" : error;
        }
    }

    private static final class OutPacket {
        final byte type;
        final byte[] payload;
        final boolean keyframe;

        OutPacket(byte type, byte[] payload, boolean keyframe) {
            this.type = type;
            this.payload = payload;
            this.keyframe = keyframe;
        }
    }

    /** Pure summary of the nearest forward camera/police alert for the windshield pill. */
    public static final class ForwardAlert {
        public final String kind;
        public final int speed;
        public final int distM;
        public final boolean overspeed;

        public ForwardAlert(String kind, int speed, int distM, boolean overspeed) {
            this.kind = kind;
            this.speed = speed;
            this.distM = distM;
            this.overspeed = overspeed;
        }
    }

    /** Listener notified when the car HUD receiver emits a status line over TCP. */
    public interface CarStatusListener {
        void onCarStatus(String msg);
    }

    private static volatile WindshieldHudStreamer activeInstance;
    private static volatile CarStatusListener carStatusListener;
    private static volatile String statusCode = STATUS_OFF;
    private static volatile String statusSource = "";
    private static volatile String lastCarStatus = "";
    private static volatile String lastKnownCarIp = "";
    private static volatile int liveFps;
    private static volatile int liveBitrateKbps;
    private static volatile long droppedFramesTotal;
    private static volatile long sentFramesTotal;

    public static void setCarStatusListener(CarStatusListener listener) {
        carStatusListener = listener;
    }

    public static DiagnosticsSnapshot getDiagnostics() {
        WindshieldHudStreamer inst = activeInstance;
        String host = (inst != null && inst.carIp != null && !inst.carIp.isEmpty())
                ? inst.carIp
                : lastKnownCarIp;
        return new DiagnosticsSnapshot(
                statusCode,
                statusSource,
                host,
                PORT,
                liveFps,
                liveBitrateKbps,
                droppedFramesTotal,
                sentFramesTotal,
                lastCarStatus
        );
    }

    /**
     * Performs a non-disruptive TCP probe ({@code TYPE_AUTH} with {@code "probe": true}) against
     * {@code zeekr-shortcut-car}'s {@code HudNavServer} on port {@value #PORT}, measuring RTT and
     * verifying Display 3 + auth token without interrupting an active HUD stream or Mirror.
     */
    public static ProbeResult probeHudLink(Context ctx, String token) {
        if (ctx == null) {
            return new ProbeResult(false, "", 0L, "", "Context unavailable");
        }
        if (token == null || token.trim().isEmpty()) {
            return new ProbeResult(false, "", 0L, "", "HUD auth token not paired (set ntfy topic first)");
        }
        WindshieldHudStreamer inst = activeInstance;
        Network carNet = (inst != null && inst.service != null) ? inst.service.getCarNetwork() : null;
        String host = (inst != null && inst.carIp != null && !inst.carIp.isEmpty())
                ? inst.carIp
                : lastKnownCarIp;
        if (host == null || host.isEmpty() || carNet == null) {
            return new ProbeResult(false, host == null ? "" : host, 0L, "",
                    "Waiting for Radxa / AA Wi-Fi link");
        }
        long startMs = android.os.SystemClock.elapsedRealtime();
        Socket s = null;
        try {
            s = inst.openSocketOverCarWifi(host, PORT, carNet);
            s.setSoTimeout(3000);
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 2048));
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 2048));
            out.write(MAGIC);
            out.writeByte(VERSION);
            byte[] authJson = ("{\"token\":\"" + WindshieldHudConfig.escapeJson(token.trim())
                    + "\",\"probe\":true}").getBytes(StandardCharsets.UTF_8);
            writePacket(out, TYPE_AUTH, authJson);
            String reply = readStatusPacket(in);
            long rttMs = Math.max(1L, android.os.SystemClock.elapsedRealtime() - startMs);
            if (reply != null && reply.startsWith("pong:")) {
                lastCarStatus = reply;
                return new ProbeResult(true, host, rttMs, reply, "");
            }
            return new ProbeResult(false, host, rttMs, reply == null ? "" : reply,
                    reply == null || reply.isEmpty() ? "Empty reply from car HUD receiver" : reply);
        } catch (IOException e) {
            long rttMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - startMs);
            return new ProbeResult(false, host, rttMs, "", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            if (s != null) {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    private final Context ctx;
    private final ServiceThreadPair service;
    private final String carIp;
    private final HudState hudState;

    private final AaVideoReassembler mainReassembler = new AaVideoReassembler();
    private final AaVideoReassembler clusterReassembler = new AaVideoReassembler();
    private final ArrayBlockingQueue<OutPacket> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    /** Coalesced pending TYPE_CONFIG JSON; drained ahead of video frames without touching the video queue. */
    private final AtomicReference<byte[]> pendingConfigJson = new AtomicReference<>();
    private final Object outWriteLock = new Object();

    /**
     * Minimum Annex-B IDR payload size (bytes) on ch=21 treated as real free-drive map content
     * when no navigation route is active. Waze emits a solid-black 3617..4171B placeholder IDR on
     * ch=21 with no route, whereas a rendered free-drive map (e.g. Google Maps) exceeds 12 KB.
     */
    static final int CLUSTER_LIVE_CONTENT_MIN_BYTES = 12_000;

    private volatile boolean running;
    private volatile boolean connected;
    private volatile boolean clusterVideoActive;
    private volatile boolean clusterHasLiveContent;
    private volatile boolean loggedFirstTap;
    private volatile boolean loggedFirstConfig;
    private volatile boolean loggedFirstKeyframe;
    private volatile boolean loggedBlankClusterHold;
    private volatile long lastVideoTapMs;
    private volatile byte[] latestCodecConfigPacket;
    private volatile boolean latestCodecFromCluster;
    private volatile int latestCodecW;
    private volatile int latestCodecH;
    /** Cached newest Annex-B IDR/SPS access unit (with 8-byte ptsUs prefix) for instant reconnect replay. */
    private volatile byte[] latestKeyframePacket;
    /** Passive standby cache of main-display SPS/PPS + IDR so HUD instantly falls back if cluster stops or has no route. */
    private volatile byte[] latestMainCodecConfigPacket;
    private volatile byte[] latestMainKeyframePacket;
    private volatile int latestMainW;
    private volatile int latestMainH;
    /** Passive standby cache of cluster SPS/PPS + IDR so HUD promotes to cluster instantly when a route starts. */
    private volatile byte[] latestClusterCodecConfigPacket;
    private volatile byte[] latestClusterKeyframePacket;
    private volatile int latestClusterW;
    private volatile int latestClusterH;
    private volatile boolean forceTelemetryNow;
    private volatile Thread senderThread;
    private volatile Socket socket;
    private volatile DataOutputStream activeOut;

    public WindshieldHudStreamer(Context ctx, ServiceThreadPair service, String carIp, HudState hudState) {
        this.ctx = ctx != null ? ctx.getApplicationContext() : null;
        this.service = service;
        this.carIp = carIp;
        this.hudState = hudState;
    }

    public static String getStatusCode() {
        return statusCode;
    }

    public static String getStatusSource() {
        return statusSource;
    }

    public static String getLastCarStatus() {
        return lastCarStatus;
    }

    /** Called by OpenZeekr's UI whenever any Windshield AR-HUD setting changes for instant live preview. */
    public static void pushLiveConfig(Context ctx) {
        WindshieldHudStreamer s = activeInstance;
        if (s == null || !s.running) {
            if (!WindshieldHudConfig.isEnabled(ctx)) {
                statusCode = STATUS_OFF;
                statusSource = "";
            }
            return;
        }
        s.enqueueConfig();
    }

    /**
     * Called when the phone's real {@code NavigationStatus} toggles (ACTIVE/REROUTING vs INACTIVE).
     * Keeps the HUD on live main-screen Waze while no route is active (avoiding Waze's solid-black
     * 4171B cluster placeholder) and switches seamlessly to cluster when navigation begins.
     */
    public static void onNavigationActiveChanged(boolean navActive) {
        WindshieldHudStreamer s = activeInstance;
        if (s == null || !s.running) return;
        boolean enabled = s.ctx != null && WindshieldHudConfig.isEnabled(s.ctx);
        s.reconcileClusterPreference(navActive, enabled);
    }

    /** Pure gate deciding whether cluster ch=21 should supersede main ch=1 on the HUD. */
    static boolean shouldPreferClusterForHud(boolean navActive, boolean clusterHasLiveContent) {
        return navActive || clusterHasLiveContent;
    }

    /** Sends a best-effort TYPE_STOP packet on the active output stream before closing. */
    private void sendStopBestEffort() {
        DataOutputStream out = activeOut;
        if (out == null) return;
        try {
            synchronized (outWriteLock) {
                if (activeOut == out) {
                    writeStopPacket(out);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Closes any active HUD TCP link when car Wi-Fi drops so we pause instead of retrying over cellular. */
    public void onCarWifiLost() {
        connected = false;
        sendStopBestEffort();
        activeOut = null;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        activeInstance = this;
        statusCode = STATUS_CONNECTING;
        Thread t = new Thread(this::senderLoop, "windshield-hud-sender");
        t.setDaemon(true);
        senderThread = t;
        t.start();
    }

    public synchronized void stop() {
        running = false;
        connected = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        if (ctx != null) {
            statusCode = WindshieldHudConfig.isEnabled(ctx) ? STATUS_WAITING_AA : STATUS_OFF;
        } else {
            statusCode = STATUS_OFF;
        }
        statusSource = "";
        sendStopBestEffort();
        activeOut = null;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
        Thread t = senderThread;
        senderThread = null;
        if (t != null) t.interrupt();
        queue.clear();
        pendingConfigJson.set(null);
        latestCodecConfigPacket = null;
        latestKeyframePacket = null;
        latestMainCodecConfigPacket = null;
        latestMainKeyframePacket = null;
        latestClusterCodecConfigPacket = null;
        latestClusterKeyframePacket = null;
        clusterVideoActive = false;
        clusterHasLiveContent = false;
        loggedBlankClusterHold = false;
        mainReassembler.reset();
        clusterReassembler.reset();
    }

    /**
     * Passive read-only tap invoked from {@code CarSimulator} on phone->car AA frames.
     * Must return immediately without mutating {@code msg} or performing I/O.
     */
    public void onPhoneMessage(AAMessage msg) {
        if (!running || msg == null || ctx == null) return;
        onPhoneMessageInternal(msg, WindshieldHudConfig.isEnabled(ctx));
    }

    /** Core tap handler separated so unit tests can exercise video/control switching without Android Context. */
    void onPhoneMessageInternal(AAMessage msg, boolean enabled) {
        int ch = msg.getChannel() & 0xFF;
        int clusterCh = ClusterInfo.getVideoClusterServiceId();
        int mainCh = ClusterInfo.getVideoMainServiceId();

        boolean isCluster = clusterCh >= 0 && ch == (clusterCh & 0xFF) && !HudConfig.ownCluster;
        boolean isMain = mainCh >= 0 && ch == (mainCh & 0xFF);
        if (!isCluster && !isMain) return;

        // Track Gearhead's selected resolution from MEDIA_MESSAGE_START on the main video channel
        // even if HUD is currently toggled off, so enabling mid-drive has the exact dimensions.
        if (isMain && msg.getFlag() == io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL
                && msg.getMessageID() == MediaMessageId.MEDIA_MESSAGE_START_VALUE) {
            try {
                Start st = Start.parseFrom(msg.getData());
                if (st.hasConfigurationIndex()) {
                    ClusterInfo.selectVideoMainConfig(st.getConfigurationIndex());
                }
            } catch (Throwable ignored) {}
            return;
        }

        // If cluster video stops (e.g. Waze ends cluster projection), immediately fall back to
        // main display Waze so the Windshield AR-HUD stays continuously live even with no route!
        if (isCluster && msg.getMessageID() == MediaMessageId.MEDIA_MESSAGE_STOP_VALUE) {
            clusterHasLiveContent = false;
            loggedBlankClusterHold = false;
            latestClusterCodecConfigPacket = null;
            latestClusterKeyframePacket = null;
            if (clusterVideoActive) {
                switchToMainFallback(enabled, "Cluster stopped -> falling back to main display Waze");
            }
            return;
        }

        if (!enabled && msg.getMessageID() != MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG_VALUE) {
            return;
        }

        if (enabled && !loggedFirstTap) {
            loggedFirstTap = true;
            byte[] d = msg.getData();
            AaDiagLog.log("HUD", "First video tap ch=" + ch
                    + " id=" + msg.getMessageID()
                    + " flag=" + (msg.getFlag() & 0xFF)
                    + " len=" + (d != null ? d.length : 0));
        }

        AaVideoReassembler reassembler = isCluster ? clusterReassembler : mainReassembler;
        AaVideoReassembler.CompleteMessage complete =
                reassembler.feed(msg.getFlag(), msg.getMessageID(), msg.getData());
        if (complete == null) return;

        int msgId = complete.messageId;
        byte[] payload = complete.payload;
        // Ignore non-video control frames (CHANNEL_OPEN_REQUEST, SETUP, etc.) so opening
        // svc#21 never prematurely blocks main display video before cluster actually streams H.264.
        if (msgId != MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG_VALUE
                && msgId != MediaMessageId.MEDIA_MESSAGE_DATA_VALUE) {
            return;
        }

        // Always keep main-display AND cluster SPS/PPS + latest IDR cached passively so
        // main <-> cluster switches (no-route free drive <-> active route) are instantaneous.
        if (isMain) {
            if (msgId == MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG_VALUE && payload.length > 0) {
                int mw = ClusterInfo.getVideoMainWidth();
                int mh = ClusterInfo.getVideoMainHeight();
                if (mw <= 0 || mh <= 0) { mw = 1280; mh = 720; }
                ByteBuffer mbb = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.BIG_ENDIAN);
                mbb.putInt(mw);
                mbb.putInt(mh);
                mbb.put(payload);
                latestMainW = mw;
                latestMainH = mh;
                latestMainCodecConfigPacket = mbb.array();
                latestMainKeyframePacket = null;
            } else if (msgId == MediaMessageId.MEDIA_MESSAGE_DATA_VALUE && payload.length > 8
                    && containsIdrOrSps(payload, 8)) {
                latestMainKeyframePacket = payload;
            }
        } else {
            if (msgId == MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG_VALUE && payload.length > 0) {
                int cw = ClusterInfo.getVideoClusterWidth();
                int chH = ClusterInfo.getVideoClusterHeight();
                if (cw <= 0 || chH <= 0) { cw = 1280; chH = 720; }
                ByteBuffer cbb = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.BIG_ENDIAN);
                cbb.putInt(cw);
                cbb.putInt(chH);
                cbb.put(payload);
                latestClusterW = cw;
                latestClusterH = chH;
                latestClusterCodecConfigPacket = cbb.array();
                latestClusterKeyframePacket = null;
            } else if (msgId == MediaMessageId.MEDIA_MESSAGE_DATA_VALUE && payload.length > 8
                    && containsIdrOrSps(payload, 8)) {
                latestClusterKeyframePacket = payload;
                if ((payload.length - 8) >= CLUSTER_LIVE_CONTENT_MIN_BYTES) {
                    clusterHasLiveContent = true;
                }
            }
        }

        if (isCluster) {
            boolean preferCluster = shouldPreferClusterForHud(
                    AaNavHudStore.isNavActiveFresh(), clusterHasLiveContent);
            if (!preferCluster) {
                if (msgId == MediaMessageId.MEDIA_MESSAGE_DATA_VALUE && payload.length > 8 && !loggedBlankClusterHold) {
                    loggedBlankClusterHold = true;
                    AaDiagLog.log("HUD", "Cluster frame looks blank (" + (payload.length - 8)
                            + "B, no route) -> keeping main display map on HUD");
                }
                if (clusterVideoActive) {
                    switchToMainFallback(enabled, "No active route -> falling back to main display Waze");
                }
                return;
            }
            if (!clusterVideoActive) {
                clusterVideoActive = true;
                latestKeyframePacket = null;
                loggedFirstKeyframe = false;
                queue.clear();
                forceTelemetryNow = true;
                AaDiagLog.log("HUD", "Video source -> cluster (ch=" + ch + ")");
                // If promoting on a DATA frame after CSD was cached during no-route hold,
                // replay cluster CSD first so Display 3's decoder switches to cluster dimensions.
                if (msgId == MediaMessageId.MEDIA_MESSAGE_DATA_VALUE && latestClusterCodecConfigPacket != null) {
                    latestCodecFromCluster = true;
                    latestCodecW = latestClusterW;
                    latestCodecH = latestClusterH;
                    latestCodecConfigPacket = latestClusterCodecConfigPacket;
                    statusSource = "cluster · " + latestClusterW + "x" + latestClusterH;
                    if (enabled) {
                        enqueuePacket(new OutPacket(TYPE_VIDEO_CONFIG, latestClusterCodecConfigPacket, true));
                    }
                }
            }
        } else if (clusterVideoActive) {
            // Clean cluster video stream is active -> skip forwarding main display frames.
            return;
        }

        if (msgId == MediaMessageId.MEDIA_MESSAGE_CODEC_CONFIG_VALUE && payload.length > 0) {
            lastVideoTapMs = System.currentTimeMillis();
            int w = isCluster ? ClusterInfo.getVideoClusterWidth() : ClusterInfo.getVideoMainWidth();
            int h = isCluster ? ClusterInfo.getVideoClusterHeight() : ClusterInfo.getVideoMainHeight();
            if (w <= 0 || h <= 0) { w = 1280; h = 720; }
            ByteBuffer bb = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.BIG_ENDIAN);
            bb.putInt(w);
            bb.putInt(h);
            bb.put(payload);
            byte[] cfgPkt = bb.array();
            boolean changed = !loggedFirstConfig || latestCodecFromCluster != isCluster
                    || latestCodecW != w || latestCodecH != h;
            if (latestCodecFromCluster != isCluster || latestCodecW != w || latestCodecH != h) {
                latestKeyframePacket = null;
            }
            latestCodecFromCluster = isCluster;
            latestCodecW = w;
            latestCodecH = h;
            latestCodecConfigPacket = cfgPkt;
            forceTelemetryNow = true;
            statusSource = (isCluster ? "cluster" : "main") + " · " + w + "x" + h;
            if (changed) {
                loggedFirstConfig = true;
                AaDiagLog.log("HUD", "Video config src=" + (isCluster ? "cluster" : "main")
                        + " " + w + "x" + h + " (" + payload.length + "B)");
            }
            if (enabled) {
                enqueuePacket(new OutPacket(TYPE_VIDEO_CONFIG, cfgPkt, true));
            }
        } else if (enabled && msgId == MediaMessageId.MEDIA_MESSAGE_DATA_VALUE && payload.length > 8) {
            lastVideoTapMs = System.currentTimeMillis();
            // AA MEDIA_MESSAGE_DATA already has [8-byte BE ptsUs][Annex-B H.264 AU] — exact wire match!
            boolean isKey = containsIdrOrSps(payload, 8);
            if (isKey) {
                latestKeyframePacket = payload;
                if (!loggedFirstKeyframe) {
                    loggedFirstKeyframe = true;
                    AaDiagLog.log("HUD", "First keyframe queued (" + (payload.length - 8) + "B)");
                }
            }
            enqueuePacket(new OutPacket(TYPE_VIDEO_FRAME, payload, isKey));
        }
    }

    /** Reconciles main vs cluster HUD video immediately when NavigationStatus transitions. */
    void reconcileClusterPreference(boolean navActive, boolean enabled) {
        if (!navActive) {
            // Re-evaluate live cluster content once route stops (Waze clears ch=21 back to black).
            clusterHasLiveContent = false;
            loggedBlankClusterHold = false;
        }
        boolean preferCluster = shouldPreferClusterForHud(navActive, clusterHasLiveContent);
        if (preferCluster) {
            byte[] clusterCsd = latestClusterCodecConfigPacket;
            if (!clusterVideoActive && clusterCsd != null) {
                clusterVideoActive = true;
                queue.clear();
                byte[] clusterKey = latestClusterKeyframePacket;
                latestCodecFromCluster = true;
                latestCodecConfigPacket = clusterCsd;
                latestKeyframePacket = clusterKey;
                latestCodecW = latestClusterW;
                latestCodecH = latestClusterH;
                loggedFirstKeyframe = clusterKey != null;
                forceTelemetryNow = true;
                statusSource = "cluster · " + latestClusterW + "x" + latestClusterH;
                if (enabled) {
                    enqueuePacket(new OutPacket(TYPE_VIDEO_CONFIG, clusterCsd, true));
                    if (clusterKey != null && clusterKey.length > 8) {
                        enqueuePacket(new OutPacket(TYPE_VIDEO_FRAME, clusterKey, true));
                    }
                }
                AaDiagLog.log("HUD", "Nav active -> switching HUD video to cluster ("
                        + latestClusterW + "x" + latestClusterH + ")");
            }
        } else if (clusterVideoActive) {
            switchToMainFallback(enabled, "No active route -> falling back to main display Waze");
        }
    }

    private void switchToMainFallback(boolean enabled, String reason) {
        clusterVideoActive = false;
        queue.clear();
        byte[] mainCsd = latestMainCodecConfigPacket;
        byte[] mainKey = latestMainKeyframePacket;
        latestCodecFromCluster = false;
        latestCodecConfigPacket = mainCsd;
        latestKeyframePacket = mainKey;
        latestCodecW = latestMainW;
        latestCodecH = latestMainH;
        forceTelemetryNow = true;
        if (mainCsd != null) {
            statusSource = "main · " + latestMainW + "x" + latestMainH;
            if (enabled) {
                enqueuePacket(new OutPacket(TYPE_VIDEO_CONFIG, mainCsd, true));
                if (mainKey != null && mainKey.length > 8) {
                    enqueuePacket(new OutPacket(TYPE_VIDEO_FRAME, mainKey, true));
                }
            }
        }
        AaDiagLog.log("HUD", reason);
    }

    private void enqueueConfig() {
        if (ctx == null) return;
        enqueueConfigPayload(WindshieldHudConfig.toConfigJson(ctx).getBytes(StandardCharsets.UTF_8));
    }

    /** Coalesces rapid live-config pushes into a single latest payload without touching the video queue. */
    public void enqueueConfigPayload(byte[] jsonBytes) {
        if (jsonBytes != null) {
            pendingConfigJson.set(jsonBytes);
        }
    }

    /** Pure helper for unit tests: drains any coalesced pending config payload ahead of video frames. */
    public byte[] drainPendingConfigPayload() {
        return pendingConfigJson.getAndSet(null);
    }

    /** Pure helper for unit tests: enqueues a synthetic video frame into the bounded video queue. */
    public boolean enqueueVideoFrameForTest(byte[] payload, boolean keyframe) {
        return queue.offer(new OutPacket(TYPE_VIDEO_FRAME, payload, keyframe));
    }

    /** Pure helper for unit tests: returns current number of queued video packets. */
    public int videoQueueSizeForTest() {
        return queue.size();
    }

    /** Pure helper for unit tests: returns cached IDR keyframe packet (with 8-byte ptsUs prefix). */
    public byte[] cachedKeyframeForTest() {
        return latestKeyframePacket;
    }

    /** Pure helper for unit tests: returns whether cluster stream has taken over from main display. */
    public boolean isClusterVideoActiveForTest() {
        return clusterVideoActive;
    }

    /** Pure helper for unit tests: feeds one frame directly into the video tap logic. */
    public void feedFrameForTest(AAMessage msg, boolean enabled) {
        this.running = true;
        onPhoneMessageInternal(msg, enabled);
    }

    /** Pure helper for unit tests: triggers navigation active/inactive HUD source reconciliation. */
    public void onNavActiveChangedForTest(boolean navActive, boolean enabled) {
        this.running = true;
        reconcileClusterPreference(navActive, enabled);
    }

    /** Pure helper for unit tests: attaches an output stream so {@link #stop()} emits {@link #TYPE_STOP}. */
    public void attachOutputForTest(DataOutputStream out) {
        this.activeOut = out;
    }

    /**
     * Pure helper deciding whether a telemetry keepalive heartbeat should be emitted.
     * While the AA projection session is live ({@code sessionAlive == true}), we always emit
     * periodic heartbeats so VFR stillness while parked or at red lights never trips the car's
     * socket timeout; clean stops emit {@link #TYPE_STOP} immediately.
     */
    public static boolean shouldSendTelemetryHeartbeat(boolean sessionAlive, long lastVideoTapMs, long nowMs) {
        if (sessionAlive) return true;
        return lastVideoTapMs > 0L && (nowMs - lastVideoTapMs) >= 0L && (nowMs - lastVideoTapMs) <= VIDEO_ACTIVE_WINDOW_MS;
    }

    /** Legacy 2-arg overload kept for binary compatibility. */
    public static boolean shouldSendTelemetryHeartbeat(long lastVideoTapMs, long nowMs) {
        return shouldSendTelemetryHeartbeat(false, lastVideoTapMs, nowMs);
    }

    /** Writes a clean {@link #TYPE_STOP} packet (zero-length payload) onto the stream. */
    public static void writeStopPacket(DataOutputStream out) throws IOException {
        writePacket(out, TYPE_STOP, new byte[0]);
    }

    private void enqueuePacket(OutPacket pkt) {
        if (!running) return;
        if (queue.offer(pkt)) return;
        // Drop oldest non-keyframe packet under backpressure; never block CarSimulator.
        droppedFramesTotal++;
        if (pkt.keyframe) {
            queue.poll();
            queue.offer(pkt);
        }
    }

    private void writePacketLocked(DataOutputStream out, byte type, byte[] payload) throws IOException {
        synchronized (outWriteLock) {
            writePacket(out, type, payload);
        }
    }

    private void senderLoop() {
        long backoffMs = 500L;
        while (running && !Thread.currentThread().isInterrupted()) {
            if (ctx == null || !WindshieldHudConfig.isEnabled(ctx)) {
                statusCode = STATUS_OFF;
                liveFps = 0;
                liveBitrateKbps = 0;
                sleepQuietly(1000L);
                continue;
            }
            String token = WindshieldHudConfig.getAuthToken(ctx);
            if (token.isEmpty()) {
                statusCode = STATUS_NO_TOKEN;
                liveFps = 0;
                liveBitrateKbps = 0;
                sleepQuietly(3000L);
                continue;
            }
            Network liveNet = service != null ? service.getCarNetwork() : null;
            if (carIp == null || carIp.isEmpty() || liveNet == null) {
                statusCode = STATUS_WAITING_AA;
                liveFps = 0;
                liveBitrateKbps = 0;
                backoffMs = 500L;
                sleepQuietly(1500L);
                continue;
            }
            lastKnownCarIp = carIp;

            Socket s = null;
            try {
                statusCode = STATUS_CONNECTING;
                s = openSocketOverCarWifi(carIp, PORT, liveNet);
                socket = s;

                final Socket readerSocket = s;
                Thread statusReader = new Thread(() -> readCarStatusLoop(readerSocket), "windshield-hud-reader");
                statusReader.setDaemon(true);
                statusReader.start();

                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
                activeOut = out;
                byte[] replayedKey = null;
                synchronized (outWriteLock) {
                    out.write(MAGIC);
                    out.writeByte(VERSION);

                    byte[] authJson = ("{\"token\":\"" + WindshieldHudConfig.escapeJson(token) + "\"}")
                            .getBytes(StandardCharsets.UTF_8);
                    writePacket(out, TYPE_AUTH, authJson);

                    // Push live config + initial telemetry + cached SPS/PPS + cached IDR keyframe on connect.
                    pendingConfigJson.set(null);
                    forceTelemetryNow = false;
                    writePacket(out, TYPE_CONFIG,
                            WindshieldHudConfig.toConfigJson(ctx).getBytes(StandardCharsets.UTF_8));
                    writePacket(out, TYPE_TELEMETRY,
                            buildCurrentTelemetryJson().getBytes(StandardCharsets.UTF_8));
                    byte[] csd = latestCodecConfigPacket;
                    if (csd != null) {
                        writePacket(out, TYPE_VIDEO_CONFIG, csd);
                        byte[] key = latestKeyframePacket;
                        if (key != null && key.length > 8) {
                            writePacket(out, TYPE_VIDEO_FRAME, key);
                            replayedKey = key;
                        }
                    }
                }

                connected = true;
                backoffMs = 500L;
                statusCode = STATUS_STREAMING;
                Log.i(TAG, "Connected to Zeekr Shortcut HUD receiver on " + carIp + ":" + PORT);
                AaDiagLog.log("HUD", "Connected to car Display 3 receiver " + carIp + ":" + PORT);
                if (replayedKey != null) {
                    AaDiagLog.log("HUD", "Replayed cached keyframe (" + (replayedKey.length - 8) + "B)");
                }

                long lastTelemetryMs = System.currentTimeMillis();
                long statWinStartMs = lastTelemetryMs;
                int statWinFrames = 0;
                long statWinBytes = 0L;
                while (running && !Thread.currentThread().isInterrupted() && !s.isClosed()) {
                    // Drain any coalesced TYPE_CONFIG update ahead of video frames (zero queue flooding).
                    byte[] cfgPayload = pendingConfigJson.getAndSet(null);
                    if (cfgPayload != null) {
                        writePacketLocked(out, TYPE_CONFIG, cfgPayload);
                    }

                    long now = System.currentTimeMillis();
                    boolean videoFresh = shouldSendTelemetryHeartbeat(false, lastVideoTapMs, now);
                    long hbInterval = videoFresh ? TELEMETRY_INTERVAL_MS : 1_000L;
                    if (forceTelemetryNow || (now - lastTelemetryMs >= hbInterval)) {
                        forceTelemetryNow = false;
                        lastTelemetryMs = now;
                        byte[] tel = buildCurrentTelemetryJson().getBytes(StandardCharsets.UTF_8);
                        writePacketLocked(out, TYPE_TELEMETRY, tel);
                    }
                    OutPacket pkt = queue.poll(60, TimeUnit.MILLISECONDS);
                    if (pkt != null) {
                        writePacketLocked(out, pkt.type, pkt.payload);
                        if (pkt.type == TYPE_VIDEO_FRAME) {
                            sentFramesTotal++;
                            statWinFrames++;
                            statWinBytes += pkt.payload.length;
                        }
                    }
                    long statElapsed = now - statWinStartMs;
                    if (statElapsed >= 2_000L) {
                        liveFps = (int) Math.round((statWinFrames * 1000.0) / statElapsed);
                        liveBitrateKbps = (int) Math.round((statWinBytes * 8.0) / statElapsed);
                        statWinStartMs = now;
                        statWinFrames = 0;
                        statWinBytes = 0L;
                    }
                }
            } catch (IOException e) {
                connected = false;
                if (running) {
                    Network stillUp = service != null ? service.getCarNetwork() : null;
                    if (stillUp != null) {
                        Log.d(TAG, "HUD stream connect/write retry (" + e.getMessage() + ")");
                        AaDiagLog.error("HUD", "Stream retry", e);
                        statusCode = STATUS_CONNECTING;
                    } else {
                        statusCode = STATUS_WAITING_AA;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                connected = false;
                activeOut = null;
                socket = null;
                if (s != null) {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }

            if (running) {
                sleepQuietly(backoffMs);
                backoffMs = Math.min(4000L, backoffMs * 2L);
            }
        }
    }

    private void readCarStatusLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 4096));
            while (running && !s.isClosed()) {
                String msg = readStatusPacket(in);
                if (msg != null && !msg.isEmpty()) {
                    lastCarStatus = msg;
                    AaDiagLog.log("HUD-Car", msg);
                    CarStatusListener l = carStatusListener;
                    if (l != null) {
                        try {
                            l.onCarStatus(msg);
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (EOFException ignored) {
            // Peer closed the socket -> wake senderLoop immediately instead of waiting for Broken pipe.
            if (running) {
                AaDiagLog.log("HUD", "Car receiver closed socket -> reconnecting");
            }
        } catch (IOException ignored) {
            // Socket closed by senderLoop / stop() / Wi-Fi drop
        } finally {
            if (!s.isClosed()) {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Reads one car->phone packet from the HUD stream; returns UTF-8 text if {@link #TYPE_STATUS},
     * or {@code null} for unknown packet types.
     */
    public static String readStatusPacket(DataInputStream in) throws IOException {
        byte type = in.readByte();
        int len = in.readInt();
        if (len < 0 || len > MAX_STATUS_BYTES) {
            throw new IOException("Invalid car HUD packet length: " + len);
        }
        byte[] payload = new byte[len];
        if (len > 0) {
            in.readFully(payload);
        }
        if (type == TYPE_STATUS) {
            return new String(payload, StandardCharsets.UTF_8);
        }
        return null;
    }

    private String buildCurrentTelemetryJson() {
        boolean navActive = AaNavHudStore.isNavActiveFresh();
        Integer arrObj = AaNavHudStore.currentArrivalSocPct();
        int arrSoc = arrObj != null ? arrObj : Integer.MIN_VALUE;
        int lowThresh = AaHacksConfig.getLowArrivalPct(ctx);
        boolean lowArr = arrObj != null && arrObj <= lowThresh;
        String eta = AaNavHudStore.getEtaDisplay();
        int remM = AaNavHudStore.getRemainingMeters();
        String nextRoad = AaNavHudStore.getNextRoad();
        int nextTurnM = AaNavHudStore.getNextTurnMeters();
        double spdD = CarLocationStore.getSpeedKmh();
        int speedKmh = Double.isNaN(spdD) ? -1 : (int) Math.round(spdD);

        ForwardAlert alert = null;
        if (WindshieldHudConfig.isShowCameraAlerts(ctx) && hudState != null && CarLocationStore.hasFix()) {
            double lat = CarLocationStore.getLatitude();
            double lon = CarLocationStore.getLongitude();
            double hdg = CarLocationStore.getBearingDeg();
            if (!Double.isNaN(hdg)) {
                int alertDistM = Math.max(600, AaHacksConfig.getAlertDistanceMeters(ctx));
                alert = findClosestForwardAlert(hudState.getMarkers(), lat, lon, hdg, spdD, alertDistM);
            }
        }

        return buildTelemetryJson(
                navActive,
                arrSoc,
                lowArr,
                eta,
                remM,
                nextRoad,
                nextTurnM,
                speedKmh,
                alert,
                clusterVideoActive ? "cluster" : "main"
        );
    }

    /** Pure selector choosing the closest forward camera/police marker inside a +/-35 deg cone. */
    public static ForwardAlert findClosestForwardAlert(
            List<HudMarker> markers,
            double lat,
            double lon,
            double headingDeg,
            double carSpeedKmh,
            int maxDistM
    ) {
        if (markers == null || markers.isEmpty()) return null;
        HudMarker best = null;
        double bestDist = Double.MAX_VALUE;
        for (HudMarker m : markers) {
            double dist = Geo.distanceMeters(lat, lon, m.lat, m.lon);
            if (dist > maxDistM) continue;
            double rel = Geo.relativeBearing(headingDeg, Geo.bearingDegrees(lat, lon, m.lat, m.lon));
            if (Math.abs(rel) > 35.0) continue;
            if (dist < bestDist) {
                bestDist = dist;
                best = m;
            }
        }
        if (best == null) return null;
        boolean isSpeedCam = best.kind == HudMarker.Kind.CAMERA || best.kind == HudMarker.Kind.CAMERA_AVERAGE;
        boolean overspeed = isSpeedCam && best.speed > 0 && !Double.isNaN(carSpeedKmh)
                && carSpeedKmh >= (best.speed - 2.0);
        return new ForwardAlert(best.kind.name(), best.speed, (int) Math.round(bestDist), overspeed);
    }

    /** Pure telemetry JSON builder matching {@code HudNavTelemetry.fromJson}. */
    public static String buildTelemetryJson(
            boolean navActive,
            int arrSoc,
            boolean lowArr,
            String eta,
            int remM,
            String nextRoad,
            int nextTurnM,
            int speedKmh,
            ForwardAlert alert,
            String src
    ) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"navActive\":").append(navActive);
        if (arrSoc >= -99 && arrSoc <= 100) {
            sb.append(",\"arrSoc\":").append(arrSoc);
        }
        sb.append(",\"lowArr\":").append(lowArr);
        sb.append(",\"eta\":\"").append(WindshieldHudConfig.escapeJson(eta)).append('"');
        sb.append(",\"remM\":").append(remM);
        sb.append(",\"nextRoad\":\"").append(WindshieldHudConfig.escapeJson(nextRoad)).append('"');
        sb.append(",\"nextTurnM\":").append(nextTurnM);
        sb.append(",\"speedKmh\":").append(speedKmh);
        if (alert != null) {
            sb.append(",\"alertKind\":\"").append(WindshieldHudConfig.escapeJson(alert.kind)).append('"');
            sb.append(",\"alertSpeed\":").append(alert.speed);
            sb.append(",\"alertDistM\":").append(alert.distM);
            sb.append(",\"overspeed\":").append(alert.overspeed);
        }
        sb.append(",\"src\":\"").append(WindshieldHudConfig.escapeJson(src)).append("\"}");
        return sb.toString();
    }

    private static void writePacket(DataOutputStream out, byte type, byte[] payload) throws IOException {
        out.writeByte(type);
        out.writeInt(payload.length);
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    private static boolean containsIdrOrSps(byte[] data, int offset) {
        if (data == null || data.length < offset + 5) return false;
        for (int i = offset; i < data.length - 4; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                int idx = -1;
                if (data[i + 2] == 1) idx = i + 3;
                else if (data[i + 2] == 0 && data[i + 3] == 1 && i + 4 < data.length) idx = i + 4;
                if (idx >= 0 && idx < data.length) {
                    int naluType = data[idx] & 0x1F;
                    if (naluType == 5 || naluType == 7) return true;
                }
            }
        }
        return false;
    }

    /**
     * Opens a TCP socket over the car's WifiNetworkSpecifier network using transient
     * {@code bindProcessToNetwork} (matching {@code CarHandshakeClient.openTcpOverWifi}) so Android
     * 13+ devices don't fail with EPERM on {@code Network.getSocketFactory().createSocket()}.
     */
    private Socket openSocketOverCarWifi(String host, int port, Network net) throws IOException {
        if (net == null) {
            throw new IOException("Car Wi-Fi network unavailable");
        }
        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network prev = (cm != null) ? cm.getBoundNetworkForProcess() : null;
        Socket s = new Socket();
        try {
            if (cm != null) {
                cm.bindProcessToNetwork(net);
            }
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), 3000);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignored) {}
            throw e;
        } finally {
            if (cm != null) {
                try { cm.bindProcessToNetwork(prev); } catch (Exception ignored) {}
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
