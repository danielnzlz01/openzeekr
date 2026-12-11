package io.aawireless.wirelessaamanipulator.helpers.simulators;

import static android.content.Context.MODE_PRIVATE;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.CONTROLCHANNEL;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ALL;
import static io.aawireless.wirelessaamanipulator.helpers.Constants.FLAG_ENCRYPTED;
import static io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator.sensorChannel;
import static io.aawireless.wirelessaamanipulator.proto.SensorMessageId.SENSOR_MESSAGE_BATCH_VALUE;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

import javax.net.ssl.SSLEngine;

import io.aawireless.wirelessaamanipulator.helpers.AAMessage;
import io.aawireless.wirelessaamanipulator.helpers.Util;
import io.aawireless.wirelessaamanipulator.helpers.energymodel.EnergyModel;
import io.aawireless.wirelessaamanipulator.helpers.energymodel.EnergyModelFromJson;
import io.aawireless.wirelessaamanipulator.helpers.messageprocessors.EnergyModelTranslator;
import io.aawireless.wirelessaamanipulator.helpers.ssl.NioSSL;
import io.aawireless.wirelessaamanipulator.helpers.ssl.sslEngineBuilder;
import io.aawireless.wirelessaamanipulator.helpers.streams.InOutStream;
import io.aawireless.wirelessaamanipulator.helpers.interfaces.ServiceThreadPair;
import io.aawireless.wirelessaamanipulator.proto.ControlMessageType;
import io.aawireless.wirelessaamanipulator.proto.FuelData;
import io.aawireless.wirelessaamanipulator.proto.MessageStatus;
import io.aawireless.wirelessaamanipulator.proto.PhoneInfo;
import io.aawireless.wirelessaamanipulator.proto.SensorBatch;
import io.aawireless.wirelessaamanipulator.proto.SensorMessageId;
import io.aawireless.wirelessaamanipulator.proto.SensorRequest;
import io.aawireless.wirelessaamanipulator.proto.SensorResponse;
import io.aawireless.wirelessaamanipulator.proto.SensorType;
import io.aawireless.wirelessaamanipulator.proto.ServiceDiscoveryRequest;
import io.aawireless.wirelessaamanipulator.services.MainTaskService;

public class CarSimulator extends AASimulator{
    private static final String TAG = "CarSimulator";
    private final boolean isDummyBattery;
    private NioSSL ssl;
    /** Listening socket (6288), held so stopself() can unblock a thread parked in accept(). */
    private volatile ServerSocket serverSocket;

    // Bind-readiness gate. These are PRIMITIVE fields (default false before any ctor
    // runs), so they're safe to touch from run() even though AASimulator starts the
    // thread inside its constructor (start-in-ctor). awaitBound() lets the caller
    // hold off the "connect to 127.0.0.1:6288" broadcast until the ServerSocket is
    // actually bound - otherwise gearhead races us and its connect() is refused,
    // which is why projection "sometimes doesn't fire up".
    private volatile boolean bound = false;
    private volatile boolean bindFailed = false;
    /** True once gearhead (or any client) has connected to 6288 / we connected to 5277. */
    private volatile boolean accepted = false;

    /**
     * AA &gt; 17.3 killed the 6288 START broadcast, so instead of binding+accepting on 6288
     * we connect OUT to gearhead's DHU head-unit server on 127.0.0.1:5277 (the user starts it from
     * Android Auto's Developer settings). Protocol + TLS role are identical; only the TCP direction
     * is reversed. We keep the loopback link self-clearing via a proactive close on drop/silence.
     */
    private final boolean useHeadUnitServer;
    private final boolean experimentalAa18Probe;
    private volatile boolean activeDhu5277;
    /** How long to keep trying to reach 5277 (the user may start the server after us). */
    private static final long HUS_CONNECT_TIMEOUT_MS = 90_000;
    private static final long HUS_RETRY_INTERVAL_MS  = 1_000;
    /** Probe window (ms) on 127.0.0.1:6288 before automatically falling back to DHU 5277. */
    private static final int EXP_6288_PROBE_TIMEOUT_MS = 8_000;

    public boolean hasAccepted() { return accepted; }
    public boolean isHeadUnitServerMode() { return useHeadUnitServer; }

    public CarSimulator(ServiceThreadPair other, EnergyModelTranslator t) {
        super(other,  "CarToPhone", t);
        Log.d(TAG,"CarSimulator created");
        SharedPreferences prefs = other.getContext().getSharedPreferences("AA_SETTINGS", MODE_PRIVATE);
        isDummyBattery=prefs.getBoolean("dummy_battery",false);
        this.useHeadUnitServer =
                io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.needsHeadUnitServer(other.getContext());
        this.experimentalAa18Probe = this.useHeadUnitServer
                && io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.isExperimentalAa18ProbeEnabled(other.getContext());
        this.activeDhu5277 = this.useHeadUnitServer && !this.experimentalAa18Probe;
        String ghVer = io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.getVersionName(other.getContext());
        String modeDesc = !useHeadUnitServer
                ? "Legacy 6288"
                : (experimentalAa18Probe ? "Exp 6288->5277" : "DHU 5277");
        Log.d(TAG, "gearhead versionName=" + ghVer + " -> " + modeDesc);
        io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Gearhead " + ghVer + " -> " + modeDesc);
    }

    /**
     * Block until port 6288 is bound (backlog now queues incoming connects) or the
     * bind fails / times out.
     * @return true if bound and ready to accept, false otherwise.
     */
    public boolean awaitBound(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!bound && !bindFailed && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return bound;
            }
        }
        return bound;
    }

    /**
     * Experimental AA >17.3 workaround: binds 127.0.0.1:6288 for up to 8s and fires Gearhead's
     * still-exported {@code WifiBluetoothReceiver} ({@code START_WIRELESS_PROJECTION} with the
     * actively connected ZEEKR Bluetooth device) + {@code WirelessStartupReceiver}. If Gearhead
     * ignores it, cleanly closes 6288 and returns null so caller falls back to DHU 5277.
     */
    private java.net.Socket tryExperimental6288Probe() {
        long readyDeadline = System.currentTimeMillis() + 15_000;
        while (MainTaskService.running && !isInterrupted() && System.currentTimeMillis() < readyDeadline) {
            if (other.getCarNetwork() != null && other.isPhoneready()) {
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (!MainTaskService.running || isInterrupted()) return null;

        ServerSocket probeSrv = null;
        try {
            probeSrv = new ServerSocket();
            probeSrv.setReuseAddress(true);
            probeSrv.setSoTimeout(EXP_6288_PROBE_TIMEOUT_MS);
            probeSrv.bind(new InetSocketAddress(6288));
            serverSocket = probeSrv;
            bound = true;
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim",
                    "Exp probe: bound 127.0.0.1:6288 (8s window)");

            final android.content.Context appCtx = other.getContext();
            final android.bluetooth.BluetoothDevice carDev = other.getTargetBluetoothDevice();
            final android.net.Network carNet = other.getCarNetwork();
            io.aawireless.wirelessaamanipulator.helpers.AAStarter.probeAa18Broadcasts(
                    appCtx, carDev, carNet, true);

            Thread retryNudge = new Thread(() -> {
                try {
                    Thread.sleep(2_500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!accepted && MainTaskService.running && serverSocket != null && !serverSocket.isClosed()) {
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim",
                            "Exp probe: re-sending AA 18.x broadcast (2.5s)");
                    io.aawireless.wirelessaamanipulator.helpers.AAStarter.probeAa18Broadcasts(
                            appCtx, carDev, carNet, false);
                }
            }, "aa-exp-probe-nudge");
            retryNudge.setDaemon(true);
            retryNudge.start();

            java.net.Socket s = probeSrv.accept();
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim",
                    "Exp probe ACCEPTED Gearhead on 127.0.0.1:6288!");
            return s;
        } catch (java.net.SocketTimeoutException ste) {
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim",
                    "Exp probe timed out (8s) on 6288 -> falling back to DHU 5277");
            return null;
        } catch (Exception e) {
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.error("CarSim",
                    "Exp probe error on 6288 -> falling back to DHU 5277", e);
            return null;
        } finally {
            if (probeSrv != null) {
                try { probeSrv.close(); } catch (Exception ignored) {}
            }
            if (serverSocket == probeSrv) {
                serverSocket = null;
            }
        }
    }

    /**
     * Connect to gearhead's DHU head-unit server on 127.0.0.1:5277, but only once the car Wi-Fi is
     * joined, retrying while the user starts the server from Android Auto's Developer settings.
     * Returns the connected socket, or null if we time out / are asked to stop. The loopback link is
     * made self-clearing by a proactive close on car drop / projection silence (closeGearheadLink()).
     */
    private java.net.Socket connectHeadUnitServer() {
        long deadline = System.currentTimeMillis() + HUS_CONNECT_TIMEOUT_MS;
        boolean advised = false;
        boolean advisedNoWifi = false;
        boolean waitedCarTls = false;
        int attempt = 0;
        while (MainTaskService.running && !isInterrupted() && System.currentTimeMillis() < deadline) {
            // GATE 1: do NOT connect to gearhead's DHU (5277) until the car Wi-Fi is actually joined.
            if (other.getCarNetwork() == null) {
                if (!advisedNoWifi) {
                    advisedNoWifi = true;
                    Log.d(TAG, "car Wi-Fi not joined yet - NOT connecting to 5277 (waiting for the join)");
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Waiting for car Wi-Fi before connecting 127.0.0.1:5277");
                }
                try { Thread.sleep(HUS_RETRY_INTERVAL_MS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
                continue;
            }
            // GATE 2: wait until PhoneSimulator completes Car Hello + Car TLS (~40ms) before
            // touching 127.0.0.1:5277 so Gearhead's DHU never parks idle waiting for CarTCP.
            if (!other.isPhoneready()) {
                if (!waitedCarTls) {
                    waitedCarTls = true;
                    Log.d(TAG, "Waiting for CarTCP TLS ready before connecting 127.0.0.1:5277");
                }
                try { Thread.sleep(50); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
                continue;
            }
            attempt++;

            // Connect to gearhead's DHU on LOOPBACK (127.0.0.1:5277). The server binds 0.0.0.0, but we
            // deliberately stay on loopback and do NOT route this over the car Wi-Fi: that AP is an
            // app-private WifiNetworkSpecifier network (uid-scoped), and gearhead (a different uid)
            // accepting a client whose local address lives on our private network is the likely cause
            // of the "broke startup" failures. Instead we keep the loopback link but make it
            // SELF-CLEARING: on a car drop (onCarWifiLost) or projection silence (the idle watchdog)
            // we proactively full-close it (closeGearheadLink()), which sends FIN/RST and cascades
            // through gearhead's shared socketpair fd to free its stuck accept-loop - no dependence on
            // the network's own teardown, and no app-private-routing risk.
            java.net.Socket s = new java.net.Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", 5277), 2000);
                s.setTcpNoDelay(true);
                Log.d(TAG, "Connected to head unit server 127.0.0.1:5277 (attempt " + attempt + ")");
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Connected to 127.0.0.1:5277 (attempt " + attempt + ")");
                io.aawireless.wirelessaamanipulator.status.AppStatus.clearAdvice();
                return s;
            } catch (Exception e) {
                try { s.close(); } catch (Exception ignored) {}
                if (!advised) {
                    advised = true;
                    Log.w(TAG, "head unit server (5277) not up yet - asking user to start it");
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.error("CarSim", "127.0.0.1:5277 not reachable yet", e);
                    String advice = (e instanceof java.net.SocketTimeoutException)
                            ? "Head unit server (5277) is wedged (connect timed out). Force-stop Android Auto and tap Start head unit server — or use Android Auto 17.3 for hands-free auto-connect."
                            : io.aawireless.wirelessaamanipulator.helpers.GearheadSettings.START_HEAD_UNIT_SERVER_ADVICE;
                    io.aawireless.wirelessaamanipulator.status.AppStatus.setAdvice(advice);
                }
                try { Thread.sleep(HUS_RETRY_INTERVAL_MS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
            }
        }
        Log.e(TAG, "Gave up connecting to head unit server (5277) after " + attempt + " attempts");
        io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Gave up connecting to 127.0.0.1:5277 after " + attempt + " attempts");
        return null;
    }

    @Override
    protected boolean alwaysAbortiveClose() {
        return activeDhu5277;
    }

    @Override
    public void stopself() {
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        try {
            if (inoutstream != null) {
                if (activeDhu5277) inoutstream.closeAbortive(); else inoutstream.close();
            }
        } catch (Exception ignored) {}
        super.stopself();
    }

    /**
     * Proactively RST-close our link to gearhead's DHU (5277) when car Wi-Fi drops so Gearhead's
     * single-connection accept-loop unblocks immediately instead of lingering in CLOSE_WAIT.
     */
    public void closeGearheadLink() {
        if (inoutstream != null) {
            Log.d(TAG, "closeGearheadLink: proactively closing gearhead link");
            try {
                if (activeDhu5277) inoutstream.closeAbortive(); else inoutstream.close();
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void run() {
        super.run();

        serverSocket = null;
        // Declared OUTSIDE the try so the finally can GUARANTEE this socket is fully closed on every
        // exit path - even if an exception hits after we connect but before it is wrapped in
        // inoutstream (otherwise the open 5277 socket leaks and wedges gearhead's DHU accept-loop).
        java.net.Socket socket = null;
        try {
            if (useHeadUnitServer) {
                if (experimentalAa18Probe) {
                    socket = tryExperimental6288Probe();
                }
                if (socket != null) {
                    activeDhu5277 = false;
                    bound = true;
                    accepted = true;
                    io.aawireless.wirelessaamanipulator.status.AppStatus.clearAdvice();
                } else {
                    activeDhu5277 = true;
                    // AA > 17.3: connect OUT to gearhead's DHU head-unit server on 5277.
                    socket = connectHeadUnitServer();
                    if (socket == null) {
                        bindFailed = true; // release awaitBound()
                        throw new java.io.IOException("head unit server (5277) not reachable");
                    }
                    bound = true;
                    accepted = true; // we're in - treat as accepted (no broadcast/nudge needed)
                    io.aawireless.wirelessaamanipulator.status.AppStatus.clearAdvice();
                }
            } else {
                activeDhu5277 = false;
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                try {
                    serverSocket.bind(new InetSocketAddress(6288));
                } catch (Exception bindEx) {
                    bindFailed = true; // release awaitBound() so we don't hang the broadcast
                    throw bindEx;
                }
                bound = true; // 6288 now accepts into the backlog; safe to tell gearhead to connect
                Log.d(TAG,"CarSimulator listening on port 6288 (bound)");
                socket = serverSocket.accept();
                accepted = true; // gearhead connected - stop any re-broadcast nudging
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Accepted Gearhead on 6288");
            }

            Log.d(TAG,"CarSimulator accepted connection, socket is: "+socket);
            inoutstream=new InOutStream(socket);
            inoutstream.setNamedstring(TAG);

            SSLEngine engine = sslEngineBuilder.Builder(other.getContext(),"keystore");
            Log.w(TAG, "Send Car hello: ");
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Sending Car Hello to Gearhead");
            if (activeDhu5277) {
                try { socket.setSoTimeout(6000); } catch (Exception ignored) {}
            }
            inoutstream.write(new byte[]{0, 3, 0, 6, 0, 1, 0, 4, 0, 1}, 500);
            //00 03 00 06 00 01 00 04 00 01

            byte[] data;
            try {
                data = inoutstream.readraw();
            } catch (java.net.SocketTimeoutException ste) {
                if (activeDhu5277) {
                    io.aawireless.wirelessaamanipulator.status.AppStatus.setAdvice(
                            "Head unit server (5277) accepted TCP but did not reply — in Android Auto Developer settings tap Stop then Start head unit server (and set Android Auto battery to Unrestricted).");
                }
                throw ste;
            }
            if (activeDhu5277) {
                try { socket.setSoTimeout(10000); } catch (Exception ignored) {}
            }
            Log.w(TAG, "Read phone hello: "+ Util.bytesToHex(data));
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Read Phone Hello (" + (data != null ? data.length : 0) + "B) -> starting Gearhead TLS");

            Log.w(TAG, "Phone hello: ");
            ssl = new NioSSL(engine, inoutstream, true, TAG);
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Gearhead TLS handshake complete");

            other.setphoneSSL(ssl);
            linkSsl = ssl;   // enables a proper ByeBye to gearhead on shutdown
            //Auth complete should be sent by the car
            //inoutstream.write(new byte[]{0, 3, 0, 4, 0, 4, 8, 0}); // Auth Complete, must be sent in plaintext
            ready=true;
            while (!other.isPhoneready())
            {
                Thread.sleep(50);
            }
            Log.d(TAG,"Phone connected to AA, starting reading data from AA");
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "Both TLS ready -> relay loop started");
            boolean loggedFirstPhoneMsg = false;
            while (MainTaskService.running  && !isInterrupted()) {
                AAMessage message = new AAMessage(inoutstream.readraw(), ssl);
                sessionLive = true;   // gearhead is talking encrypted -> a ByeBye will be understood
                if (!loggedFirstPhoneMsg) {
                    loggedFirstPhoneMsg = true;
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("CarSim", "First msg from Gearhead: ch=" + (message.channel & 0xFF) + " id=" + message.getMessageID());
                }
                if (consumeOwnByeByeResponse(message)) continue;   // answer to OUR ByeBye: don't relay
                // Passive read-only tap for Windshield AR-HUD (non-blocking, never mutates message).
                other.onPhoneVideoMessage(message);
                // Visibility: what does gearhead send on the cluster channel? (open/setup)
                int vcl = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterServiceId();
                if (vcl >= 0 && (message.channel & 0xFF) == (vcl & 0xFF)) {
                    Log.d(TAG, "phone->car cluster id=" + message.getMessageID()
                            + " len=" + (message.getData() != null ? message.getData().length : 0));
                }
                if (isDummyBattery && message.getMessageID() == SensorMessageId.SENSOR_MESSAGE_REQUEST_VALUE && sensorChannel != null  && message.channel==sensorChannel)
                {

                    SensorRequest req = SensorRequest.parseFrom(message.getData());




                    if (req.getType() == SensorType.SENSOR_VEHICLE_ENERGY_MODEL_DATA) {
                        Log.d(TAG, "Received vehicle energy model data request: "+req);

                        AAMessage response=new AAMessage(message.channel,message.flag,SensorMessageId.SENSOR_MESSAGE_RESPONSE_VALUE);
                        response.setEncrypted(FLAG_ENCRYPTED);
                        response.setData(SensorResponse.newBuilder().setStatus(MessageStatus.STATUS_SUCCESS).build().toByteArray());
                        inoutstream.write(response.getFormated(ssl));

                        //fakeBattery(100);


                    }

                    else if (req.getType() == SensorType.SENSOR_FUEL){
                        Log.d(TAG, "Received vehicle fuel data request: "+req);
                        AAMessage response=new AAMessage(message.channel,message.flag,SensorMessageId.SENSOR_MESSAGE_RESPONSE_VALUE);
                        response.setEncrypted(FLAG_ENCRYPTED);
                        response.setData(SensorResponse.newBuilder().setStatus(MessageStatus.STATUS_SUCCESS).build().toByteArray());
                        inoutstream.write(response.getFormated(ssl));

                        AAMessage dummy = new AAMessage(EnergyModelTranslator.sensorChannel.byteValue(), FLAG_ALL, SENSOR_MESSAGE_BATCH_VALUE);
                        SensorBatch.Builder sb = SensorBatch.newBuilder();
                        sb.addFuelData(FuelData.newBuilder().setFuelLevel(100).setRange(500).setLowFuelWarning(false).build());
                        SensorBatch sbb=sb.build();
                        dummy.setData(sbb.toByteArray());
                        inoutstream.write(dummy.getFormated(ssl));


                    }

                    else
                        other.pushToPhone(message);
                }
                    else {
                        AAMessage outMsg = translator.process(message);
                        if (outMsg != null) other.pushToPhone(outMsg); // null = consumed
                    }

            }

        } catch (InterruptedException e) {
            lastEndReason = "interrupted";
            Log.d(TAG, "CarSimulator interrupted, exiting cleanly");
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // A dropped socket (e.g. the car's WiFi going away) must NEVER kill the
            // process. Log and let the thread end; the service/receiver decides
            // whether to restart. Previously this rethrew as RuntimeException and
            // became an uncaught FATAL exception.
            lastEndReason = io.aawireless.wirelessaamanipulator.status.AaDiagLog.summarizeThrowable(e);
            Log.w(TAG, "CarSimulator terminating due to: " + e, e);
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.error("CarSim", "Ended", e);
        } finally {
            ready = false;
            try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
            try {
                if (inoutstream != null) {
                    if (useHeadUnitServer) inoutstream.closeAbortive(); else inoutstream.close();
                }
            } catch (Exception ignored) {}
            try {
                if (socket != null && !socket.isClosed()) {
                    if (useHeadUnitServer) {
                        try { socket.setSoLinger(true, 0); } catch (Exception ignored) {}
                    }
                    socket.close();
                }
            } catch (Exception ignored) {}
            other.onSimulatorEnded(this);
            Log.d(TAG, "CarSimulator thread exiting");
        }

    }

    public void fakeBattery(int bat) throws JSONException {

        AAMessage dummy = new AAMessage(EnergyModelTranslator.sensorChannel.byteValue(), FLAG_ALL, SENSOR_MESSAGE_BATCH_VALUE);
        SensorBatch.Builder sb = SensorBatch.newBuilder();
        sb.addEnergyModel(EnergyModelFromJson.create(bat));
        SensorBatch sbb=sb.build();
        dummy.setData(sbb.toByteArray());
        send(dummy.getFormated(ssl));
        Log.d(TAG,"EnergyModel reported battery: "+sb.getEnergyModelList().get(0).getVehicleInfo().getBatteryLevelWh());
    }

   
}
