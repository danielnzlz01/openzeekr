package io.aawireless.wirelessaamanipulator.helpers.messageprocessors;


import static android.content.Context.MODE_PRIVATE;

import android.content.Context;
import android.util.Log;

import java.util.List;

import androidauto.ev.proto.Ev;
import io.aawireless.wirelessaamanipulator.R;
import io.aawireless.wirelessaamanipulator.helpers.AAMessage;


// ev.proto package (as you pasted)
import io.aawireless.wirelessaamanipulator.helpers.energymodel.EnergyModel;
import io.aawireless.wirelessaamanipulator.helpers.energymodel.EnergyModelFromJson;
import io.aawireless.wirelessaamanipulator.helpers.weather.OutsideTempService;
import io.aawireless.wirelessaamanipulator.proto.*;



public final class EnergyModelTranslator {

    public static Integer sensorChannel = null;
    private static int counter;
    public static int sensorIdx;
    private boolean hasFuelSensor;

    private final Context context;
    private final io.aawireless.wirelessaamanipulator.helpers.interfaces.ServiceThreadPair service;
    private volatile boolean clusterFocusProjected = false;
    private volatile boolean clusterKickScheduled = false;
    private volatile boolean navStatusSentToCar = false;
    private volatile String lastNavStatusLogged = "";
    private volatile String lastClusterFocusLogged = "";
    private volatile int sessionGen = 0;

    public EnergyModelTranslator(Context context) {
        this.context = context;
        this.service = (context instanceof io.aawireless.wirelessaamanipulator.helpers.interfaces.ServiceThreadPair)
                ? (io.aawireless.wirelessaamanipulator.helpers.interfaces.ServiceThreadPair) context
                : null;
    }

    // We only translate responses if we previously converted an EnergyModel request into Fuel


    public AAMessage process(AAMessage in) {
        try {
            // 1) Patch ServiceDiscoveryResponse and capture sensor channel
            if (isServiceDiscoveryResponse(in)) {
                return patchServiceDiscoveryResponse(in,context);
                //return in;
            }

            // 1b) Observe Waze/Maps navigation channel (ch=9) for live destination/ETA/Arrival SoC
            // AND optionally keep NavigationStatus = ACTIVE so Zeekr's instrument cluster keeps
            // showing the Waze mini-map even when no route is set.
            int navCh = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getNavServiceId();
            if (navCh > 0 && (in.getChannel() & 0xFF) == (navCh & 0xFF)) {
                observeNavigationMessage(in);
                return maybeKeepClusterNavActive(in);
            }

            // 1c) Non-spammy diagnostic logging of Gearhead->Car cluster video control frames.
            int clusterCh = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterServiceId();
            if (clusterCh > 0 && (in.getChannel() & 0xFF) == (clusterCh & 0xFF)
                    && !io.aawireless.wirelessaamanipulator.hud.HudConfig.ownCluster) {
                observePhoneClusterControl(in);
                return in;
            }

            // Nothing to do until we know the sensor channel
            if (sensorChannel == null) return in;

            // Only act on messages on sensor channel
            if ((in.getChannel() & 0xFF) != (sensorChannel & 0xFF)) return in;


            //Log.d("EnergyModelTranslator","Processing message: "+in.getMessageID());

            // 2) SensorRequest handling
            if (in.getMessageID() == SensorMessageId.SENSOR_MESSAGE_REQUEST_VALUE
                    && in.channel==sensorChannel) {

                return handleSensorRequest(in);
            }

            // 2) SensorRequest handling
            if (in.getMessageID() == SensorMessageId.SENSOR_MESSAGE_RESPONSE_VALUE
                    && in.channel==sensorChannel) {

                    SensorResponse resp=SensorResponse.parseFrom(in.getData());
                    Log.d("EnergyModelTranslator","Sensor response from car: "+ resp);

            }

            // 3) SensorResponse handling
            if (in.getMessageID() == SensorMessageId.SENSOR_MESSAGE_BATCH_VALUE
                    && in.channel==sensorChannel) {

                return handleSensorResponse(in);
            }

            return in;
        } catch (Throwable t) {
            // fail-safe: do not break AA
            return in;
        }
    }

    /**
     * Pure helper: when {@code keepClusterActive} is true and Gearhead sends
     * {@code NavigationStatus(INACTIVE/UNAVAILABLE)}, rewrites the outgoing protobuf payload to
     * {@code NavigationStatus(ACTIVE)} so Zeekr's instrument cluster keeps showing Waze even with
     * no active route. Returns {@code null} when no rewrite is needed.
     */
    public static byte[] rewriteInactiveNavStatusToActive(byte[] rawNavStatus, boolean keepClusterActive) {
        if (!keepClusterActive || rawNavStatus == null || rawNavStatus.length == 0) return null;
        try {
            NavigationStatus st = NavigationStatus.parseFrom(rawNavStatus);
            NavigationStatus.NavigationStatusEnum e = st.getStatus();
            if (e == NavigationStatus.NavigationStatusEnum.INACTIVE
                    || e == NavigationStatus.NavigationStatusEnum.UNAVAILABLE) {
                return st.toBuilder()
                        .setStatus(NavigationStatus.NavigationStatusEnum.ACTIVE)
                        .build()
                        .toByteArray();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private AAMessage maybeKeepClusterNavActive(AAMessage in) {
        if (in.getMessageID() != NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE) {
            return in;
        }
        navStatusSentToCar = true;
        boolean alwaysCluster = context != null
                && !io.aawireless.wirelessaamanipulator.hud.HudConfig.ownCluster
                && io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.isAlwaysClusterMapEnabled(context);
        try {
            NavigationStatus st = NavigationStatus.parseFrom(in.getData());
            String stName = st.getStatus().name();
            if (!stName.equals(lastNavStatusLogged)) {
                lastNavStatusLogged = stName;
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Nav",
                        "phone->car NavigationStatus=" + stName + (alwaysCluster ? " (alwaysCluster=on)" : ""));
            }
            byte[] rewritten = rewriteInactiveNavStatusToActive(in.getData(), alwaysCluster);
            if (rewritten != null) {
                in.setData(rewritten);
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "Rewrote NavStatus " + stName + " -> ACTIVE for no-route cluster mini-map");
            }
        } catch (Throwable ignored) {
        }
        return in;
    }

    private void observePhoneClusterControl(AAMessage in) {
        int id = in.getMessageID();
        try {
            if (id == MediaMessageId.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE) {
                VideoFocusRequestNotification req = VideoFocusRequestNotification.parseFrom(in.getData());
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "phone->car VideoFocusReq mode=" + req.getMode());
            } else if (id == MediaMessageId.MEDIA_MESSAGE_START_VALUE) {
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "phone->car MediaStart ch=" + (in.getChannel() & 0xFF));
            } else if (id == MediaMessageId.MEDIA_MESSAGE_STOP_VALUE) {
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "phone->car MediaStop ch=" + (in.getChannel() & 0xFF));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Passive observer of Car->Phone cluster (svc#21) and nav (svc#9) control messages when
     * Gearhead owns the cluster. Logs focus transitions and, if "Always show Waze on cluster"
     * is enabled and the car hasn't granted VIDEO_FOCUS_PROJECTED shortly after Config, sends
     * NavigationStatus(ACTIVE) + VideoFocusRequest(PROJECTED) so Waze renders even with no route.
     */
    public void observeCarClusterControl(AAMessage in) {
        if (in == null) return;
        int ch = in.getChannel() & 0xFF;
        int id = in.getMessageID();
        int clusterCh = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterServiceId();
        int navCh = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getNavServiceId();

        if (navCh > 0 && ch == (navCh & 0xFF)
                && id == ControlMessageType.MESSAGE_CHANNEL_OPEN_RESPONSE_VALUE) {
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Nav", "car->phone ch=" + navCh + " opened");
            return;
        }

        if (clusterCh <= 0 || ch != (clusterCh & 0xFF)) return;
        try {
            if (id == MediaMessageId.MEDIA_MESSAGE_CONFIG_VALUE) {
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "car->phone Config ch=" + clusterCh);
                scheduleClusterFocusKickIfNeeded(clusterCh, navCh);
            } else if (id == MediaMessageId.MEDIA_MESSAGE_VIDEO_FOCUS_NOTIFICATION_VALUE) {
                VideoFocusNotification f = VideoFocusNotification.parseFrom(in.getData());
                boolean projected = f.getFocus() == VideoFocusMode.VIDEO_FOCUS_PROJECTED;
                clusterFocusProjected = projected;
                String tag = f.getFocus().name() + "/" + f.getUnsolicited();
                if (!tag.equals(lastClusterFocusLogged)) {
                    lastClusterFocusLogged = tag;
                    io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                            "car->phone VideoFocus=" + f.getFocus().name() + " unsolicited=" + f.getUnsolicited());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void scheduleClusterFocusKickIfNeeded(final int clusterCh, final int navCh) {
        if (clusterKickScheduled || service == null || context == null) return;
        if (!io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.isAlwaysClusterMapEnabled(context)) {
            return;
        }
        clusterKickScheduled = true;
        final int gen = sessionGen;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1_800L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (gen != sessionGen || clusterFocusProjected || !service.isPhoneready()) {
                return;
            }
            try {
                if (navCh > 0 && !navStatusSentToCar) {
                    byte[] activeNav = NavigationStatus.newBuilder()
                            .setStatus(NavigationStatus.NavigationStatusEnum.ACTIVE)
                            .build()
                            .toByteArray();
                    service.sendToCarFragmented(
                            navCh,
                            NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE,
                            activeNav,
                            false);
                }
                byte[] focusReq = VideoFocusRequestNotification.newBuilder()
                        .setMode(VideoFocusMode.VIDEO_FOCUS_PROJECTED)
                        .build()
                        .toByteArray();
                service.sendToCarFragmented(
                        clusterCh,
                        MediaMessageId.MEDIA_MESSAGE_VIDEO_FOCUS_REQUEST_VALUE,
                        focusReq,
                        false);
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Cluster",
                        "Sent ACTIVE nav + VideoFocusReq(PROJECTED) for no-route cluster map");
            } catch (Throwable ignored) {
            }
        }, "aa-cluster-focus-kick");
        t.setDaemon(true);
        t.start();
    }

    private volatile boolean loggedFirstNavProgress = false;

    /** D1/D6: Read-only tap on NavigationStatusService frames (Waze / Maps) for Arrival SoC % & ETA. */
    private void observeNavigationMessage(AAMessage in) {
        boolean needNav = io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.isWazeArrivalSocEnabled(context)
                || io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.isEnabled(context);
        if (!needNav) {
            io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.setNavActive(false);
            return;
        }
        try {
            int msgId = in.getMessageID();
            if (msgId == NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_STATUS_VALUE) {
                NavigationStatus st = NavigationStatus.parseFrom(in.getData());
                boolean active = st.getStatus() == NavigationStatus.NavigationStatusEnum.ACTIVE
                        || st.getStatus() == NavigationStatus.NavigationStatusEnum.REROUTING;
                io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.setNavActive(active);
                io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.onNavigationActiveChanged(active);
                if (!active) loggedFirstNavProgress = false;
            } else if (msgId == NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION_VALUE) {
                NavigationCurrentPosition pos = NavigationCurrentPosition.parseFrom(in.getData());
                if (pos.getDestinationDistancesCount() > 0) {
                    NavigationDestinationDistance dd = pos.getDestinationDistances(0);
                    int rawM = dd.hasDistance() && dd.getDistance().hasMeters() ? dd.getDistance().getMeters() : -1;
                    String dispVal = dd.hasDistance() && dd.getDistance().hasDisplayValue() ? dd.getDistance().getDisplayValue() : "";
                    int dispUnit = dd.hasDistance() && dd.getDistance().hasDisplayUnits()
                            ? dd.getDistance().getDisplayUnits().getNumber() : 0;
                    int meters = io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(
                            rawM, dispVal, dispUnit);
                    long tta = dd.hasTimeToArrivalSeconds() ? dd.getTimeToArrivalSeconds() : -1L;
                    String eta = dd.hasEstimatedTimeAtArrival() ? dd.getEstimatedTimeAtArrival().trim() : "";
                    if (eta.isEmpty() && tta > 0L) {
                        eta = io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.formatEtaFromTtaSeconds(
                                tta, System.currentTimeMillis());
                    }
                    io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateDestinationProgress(meters, tta, eta);
                    if (meters >= 0) {
                        io.aawireless.wirelessaamanipulator.hud.WindshieldHudStreamer.onNavigationActiveChanged(true);
                    }
                    if (!loggedFirstNavProgress) {
                        loggedFirstNavProgress = true;
                        Integer arr = io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.currentArrivalSocPct();
                        io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("Nav",
                                "ch=" + (in.getChannel() & 0xFF) + " rem=" + meters + "m (raw=" + rawM
                                        + " disp='" + dispVal + "' u=" + dispUnit + ") tta=" + tta
                                        + "s eta='" + eta + "' soc=" + io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.getVehicleSocPct()
                                        + "% arr=" + (arr != null ? arr + "%" : "null"));
                    }
                }
                if (pos.hasStepDistance() && pos.getStepDistance().hasDistance()) {
                    NavigationDistance sd = pos.getStepDistance().getDistance();
                    int stepM = io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.parseDistanceMeters(
                            sd.hasMeters() ? sd.getMeters() : -1,
                            sd.hasDisplayValue() ? sd.getDisplayValue() : "",
                            sd.hasDisplayUnits() ? sd.getDisplayUnits().getNumber() : 0);
                    io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateNextTurn(
                            pos.hasCurrentRoad() ? pos.getCurrentRoad().getName() : null,
                            stepM);
                }
            } else if (msgId == NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_STATE_VALUE) {
                NavigationState state = NavigationState.parseFrom(in.getData());
                if (state.getDestinationsCount() > 0) {
                    NavigationDestination dest = state.getDestinations(0);
                    if (dest.hasAddress() && !dest.getAddress().trim().isEmpty()) {
                        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateDestinationName(dest.getAddress());
                    }
                }
                if (state.getStepsCount() > 0) {
                    NavigationStep step = state.getSteps(0);
                    if (step.hasRoad() && step.getRoad().hasName()) {
                        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateNextTurn(step.getRoad().getName(), -1);
                    }
                }
            } else if (msgId == NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT_VALUE) {
                NavigationNextTurnEvent ev = NavigationNextTurnEvent.parseFrom(in.getData());
                if (ev.hasRoad()) {
                    io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateNextTurn(ev.getRoad(), -1);
                }
            } else if (msgId == NavigationStatusMessageId.INSTRUMENT_CLUSTER_NAVIGATION_DISTANCE_EVENT_VALUE) {
                NavigationNextTurnDistanceEvent d = NavigationNextTurnDistanceEvent.parseFrom(in.getData());
                if (d.hasDistanceMeters()) {
                    io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateNextTurn(null, d.getDistanceMeters());
                }
            }
        } catch (Throwable ignored) {
            // Never disrupt AA navigation forwarding.
        }
    }

    // ----------------------------
    // ServiceDiscoveryResponse patch
    // ----------------------------

    private boolean isServiceDiscoveryResponse(AAMessage msg) {
        return (msg.getChannel() & 0xFF) == 0
                && msg.getMessageID() == ControlMessageType.MESSAGE_SERVICE_DISCOVERY_RESPONSE_VALUE;
    }

    private AAMessage patchServiceDiscoveryResponse(AAMessage msg, Context context) throws Exception {
        ServiceDiscoveryResponse sdr = ServiceDiscoveryResponse.parseFrom(msg.getData());
        ServiceDiscoveryResponse.Builder sdrB = sdr.toBuilder();

        // A new SDR = a new car session. Drop anything learned from a previous car
        // (static state survives across connections in the same process) BEFORE we
        // decide what to strip / which channel is the sensor channel.
        sensorChannel = null;
        sessionGen++;
        clusterFocusProjected = false;
        clusterKickScheduled = false;
        navStatusSentToCar = false;
        lastNavStatusLogged = "";
        lastClusterFocusLogged = "";
        loggedFirstNavProgress = false;
        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.reset();
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.resetSession();
        io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateVehicleTelemetry(
                null,
                null,
                io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.getBatteryKwh(context),
                io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.getWhPerKm(context));

        // Learn the car's instrument-cluster + display capabilities. This decides
        // whether the police-HUD compass can be pushed as a bitmap (IMAGE) or needs
        // the heavier video-sink route (ENUM). Never break AA if parsing surprises us.
        try {
            captureClusterInfo(sdr);
        } catch (Throwable t) {
            Log.w("EnergyModelTranslator", "captureClusterInfo failed (non-fatal)", t);
        }

        // D3: Apply optional main-display DPI override (like AAWireless DPI scaling).
        applyDpiOverride(sdrB, context);

        // Windshield AR-HUD: lower svc#21 cluster DPI so Waze renders more side streets (wider FOV),
        // and optionally enable experimental 1280x480 panoramic stream (VIDEO_1280x720 + height_margin=240).
        applyClusterHudOverrides(sdrB, context);

        sensorIdx = -1;

        // Locate the service that contains sensor_source_service.sensors (aka "sensor batch" list)
        for (int i = 0; i < sdrB.getServicesCount(); i++) {
            Service svc = sdrB.getServices(i);
            if (svc.hasSensorSourceService()
                    && svc.getSensorSourceService().getSensorsCount() > 0) {
                sensorIdx = i;
                break;
            }
        }

        if (sensorIdx < 0) {
            // If the car/phone doesn't advertise sensors at all, we can't inject EV sensor cleanly.
            // Keep SDR unchanged.
            return msg;
        }

        Service.Builder svcB = sdrB.getServices(sensorIdx).toBuilder();
        SensorSourceService.Builder ssB = svcB.getSensorSourceService().toBuilder();

        // Save sensor channel ID (service id)
        sensorChannel = svcB.getId();

        // Add one more sensor of type SENSOR_VEHICLE_ENERGY_MODEL_DATA if missing
        hasFuelSensor = false;
        for (SensorSourceService.Sensor s : ssB.getSensorsList()) {
            if (s.getSensorType() == SensorType.SENSOR_FUEL) {
                hasFuelSensor = true;
                break;
            }
        }

        if (!hasFuelSensor) {
            SensorSourceService.Sensor em = SensorSourceService.Sensor.newBuilder()
                    .setSensorType(SensorType.SENSOR_FUEL)
                    .build();
            ssB.addSensors(em);

            ssB.addSupportedFuelTypes(FuelType.FUEL_TYPE_ELECTRIC);
            ssB.addAllSupportedEvConnectorTypes(List.of(new EvConnectorType[]{EvConnectorType.EV_CONNECTOR_TYPE_MENNEKES, EvConnectorType.EV_CONNECTOR_TYPE_COMBO_2}));

            svcB.setSensorSourceService(ssB.build());
            sdrB.setServices(sensorIdx, svcB.build());



            msg.setData(sdrB.build().toByteArray());
            Log.d("EnergyModelTranslator", "Added Fuel sensor: "+sdrB.build());
        }

        boolean hasEnergyModel = false;
        for (SensorSourceService.Sensor s : ssB.getSensorsList()) {
            if (s.getSensorType() == SensorType.SENSOR_VEHICLE_ENERGY_MODEL_DATA) {
                hasEnergyModel = true;
                break;
            }
        }

        if (!hasEnergyModel) {
            SensorSourceService.Sensor em = SensorSourceService.Sensor.newBuilder()
                    .setSensorType(SensorType.SENSOR_VEHICLE_ENERGY_MODEL_DATA)
                    .build();
            ssB.addSensors(em);

            svcB.setSensorSourceService(ssB.build());
            sdrB.setServices(sensorIdx, svcB.build());

            msg.setData(sdrB.build().toByteArray());
            Log.d("EnergyModelTranslator", "Added EnergyModel sensor: "+sdrB.build());
        }

       // EnergyModel.setup(145.33f,2.47952f,0.67997f,2520,189,48.3f,22.4f,6.3f,13.8f,28.9f,-10,0.26f);
        //EnergyModel.setup(109, 145.33f,2.47952f,0.67997f,2520,189,0,0,0,0,28.9f,0,0.26f); //Lotus static - 28.9kwh/100 at 0C
        //EnergyModel.setup(96,130.62f,2.22861f,0.61163f,2265,212,0,0,0,0,28.9f,0,0.26f); // Plaid - 26.2 khwh/100 at 0C
        //EnergyModel.setup(77,92f,1.9f,0.41f,1919,91,0,0,0,0,28.9f,0,0.23f); // Model 3 - 22.3 kw/h
        int profileRes = io.aawireless.wirelessaamanipulator.helpers.energymodel.EnergyProfiles.selectedRawRes(context);
        EnergyModelFromJson.loadFromRaw(context, profileRes,
                context.getSharedPreferences("AA_SETTINGS", MODE_PRIVATE).getInt("offset_value", 0));

        // We own the cluster: strip its sink+input from the SDR gearhead sees so gearhead
        // never opens channel 21. Otherwise it fights us for it. We then drive the whole
        // A/V handshake ourselves (ClusterVideoSession), including the VideoFocusRequest
        // the car waits for before it will show projected video.
        stripClusterFromSdr(sdrB);
        msg.setData(sdrB.build().toByteArray());
        return msg; // already contains EnergyModel sensor
    }

    /** Remove the cluster video sink + paired input from the SDR forwarded to gearhead. */
    private void stripClusterFromSdr(ServiceDiscoveryResponse.Builder sdrB) {
        if (!io.aawireless.wirelessaamanipulator.hud.HudConfig.ownCluster) return;
        int sinkId = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterServiceId();
        int inputId = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterInputServiceId();
        if (sinkId < 0) return;
        for (int i = sdrB.getServicesCount() - 1; i >= 0; i--) {
            int id = sdrB.getServices(i).getId();
            if (id == sinkId || (inputId >= 0 && id == inputId)) {
                sdrB.removeServices(i);
                Log.d("EnergyModelTranslator", "Stripped cluster service #" + id + " from SDR to gearhead");
            }
        }
    }

    /**
     * Record the car's instrument-cluster (NavigationStatusService) and any video
     * displays (MediaSinkService) from the SDR into {@link io.aawireless.wirelessaamanipulator.hud.ClusterInfo}.
     * Read-only: this does NOT modify the SDR.
     */
    private void captureClusterInfo(ServiceDiscoveryResponse sdr) {
        StringBuilder video = new StringBuilder();
        int clusterDisplayId = Integer.MIN_VALUE;
        for (int i = 0; i < sdr.getServicesCount(); i++) {
            Service svc = sdr.getServices(i);

            if (svc.hasNavigationStatusService()) {
                NavigationStatusService nav = svc.getNavigationStatusService();
                boolean image = nav.getType() == NavigationStatusService.InstrumentClusterType.IMAGE;
                if (image && nav.hasImageOptions()) {
                    NavigationStatusService.ImageOptions opts = nav.getImageOptions();
                    io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setNavStatus(
                            svc.getId(), true, nav.getMinimumIntervalMs(),
                            opts.getWidth(), opts.getHeight(), opts.getColourDepthBits());
                } else {
                    io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setNavStatusEnumOnly(
                            svc.getId(), nav.getMinimumIntervalMs());
                }
            }

            if (svc.hasMediaSinkService()) {
                MediaSinkService sink = svc.getMediaSinkService();
                if (video.length() > 0) video.append("; ");
                video.append("svc#").append(svc.getId())
                        .append(" displayType=").append(sink.getDisplayType())
                        .append(" displayId=").append(sink.getDisplayId())
                        .append(" videoConfigs=").append(sink.getVideoConfigsCount());

                boolean isMainDisplay = !sink.hasDisplayType() || sink.getDisplayType() == DisplayType.DISPLAY_TYPE_MAIN;
                if (isMainDisplay && sink.getVideoConfigsCount() > 0) {
                    int nMain = sink.getVideoConfigsCount();
                    int[][] mainCfgs = new int[nMain][];
                    for (int c = 0; c < nMain; c++) {
                        mainCfgs[c] = resolutionToWh(sink.getVideoConfigs(c).getCodecResolution());
                    }
                    io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoMain(
                            svc.getId(), mainCfgs[0][0], mainCfgs[0][1], mainCfgs);
                }

                boolean isClusterOrHud = sink.getDisplayType() == DisplayType.DISPLAY_TYPE_CLUSTER
                        || sink.getDisplayType() == DisplayType.DISPLAY_TYPE_AUXILIARY;
                // Prefer DISPLAY_TYPE_CLUSTER when both exist, but accept DISPLAY_TYPE_AUXILIARY when the
                // car routes its secondary navigation projection to the windshield HUD. A real CLUSTER
                // can still override a previously-taken AUXILIARY (canTakeSink), not the other way round.
                boolean canTakeSink = clusterDisplayId == Integer.MIN_VALUE
                        || sink.getDisplayType() == DisplayType.DISPLAY_TYPE_CLUSTER;
                if (isClusterOrHud && canTakeSink
                        && sink.getVideoConfigsCount() > 0) {
                    // Record EVERY config the car offers, indexed exactly like its list (the
                    // car's Config/Start refer to these positions), and remember which ones we
                    // can encode. Resolution + safe area then follow whatever the car picks.
                    int n = sink.getVideoConfigsCount();
                    int[][] cfgs = new int[n][];
                    int firstUsable = -1;
                    for (int c = 0; c < n; c++) {
                        VideoConfiguration vc = sink.getVideoConfigs(c);
                        int[] wh = resolutionToWh(vc.getCodecResolution());

                        // Safe drawable area = codec margins + content insets.
                        int mL = 0, mT = 0, mR = vc.getWidthMargin(), mB = vc.getHeightMargin();
                        int iL = 0, iT = 0, iR = 0, iB = 0;
                        if (vc.hasUiConfig()) {
                            UiConfig ui = vc.getUiConfig();
                            if (ui.hasMargins()) {
                                Insets m = ui.getMargins();
                                mL = m.getLeft(); mT = m.getTop(); mR = m.getRight(); mB = m.getBottom();
                            }
                            if (ui.hasContentInsets()) {
                                Insets ci = ui.getContentInsets();
                                iL = ci.getLeft(); iT = ci.getTop(); iR = ci.getRight(); iB = ci.getBottom();
                            }
                        }
                        // We only encode H.264 Baseline; an absent codec type means H.264 BP.
                        boolean usable = !vc.hasVideoCodecType()
                                || vc.getVideoCodecType() == MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP;
                        cfgs[c] = new int[]{wh[0], wh[1], mL + iL, mT + iT, mR + iR, mB + iB, usable ? 1 : 0};
                        if (usable && firstUsable < 0) firstUsable = c;
                    }

                    if (firstUsable < 0) {
                        // Never take the cluster away from gearhead if we can't drive it.
                        Log.w("EnergyModelTranslator", "cluster sink svc#" + svc.getId()
                                + " offers no H.264 Baseline config -> leaving it to Android Auto");
                    } else {
                        clusterDisplayId = sink.getDisplayId();
                        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoCluster(
                                svc.getId(), cfgs[firstUsable][0], cfgs[firstUsable][1]);
                        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoClusterConfigs(cfgs);
                        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.selectVideoClusterConfig(firstUsable);
                    }
                }
            }
        }

        // The input service paired with the cluster display (same display_id).
        if (clusterDisplayId != Integer.MIN_VALUE) {
            for (int i = 0; i < sdr.getServicesCount(); i++) {
                Service svc = sdr.getServices(i);
                if (svc.hasInputSourceService()
                        && svc.getInputSourceService().getDisplayId() == clusterDisplayId) {
                    io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoClusterInput(svc.getId());
                }
            }
        }

        // Highest service id gearhead will still open (anything except the cluster sink +
        // input we strip). We hold our cluster channel-open until the car has answered the
        // open for THIS channel, so we never inject in the middle of gearhead's setup.
        // Must be the max over ALL remaining ids, not just those below the sink: on the Zeekr
        // the cluster happens to be the top id, on other cars it can sit mid-range. If
        // gearhead never opens that service, ClusterVideoSession's quiet-period fallback fires.
        int sinkId = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterServiceId();
        int inputId = io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoClusterInputServiceId();
        int trigger = -1;
        if (sinkId > 0) {
            for (int i = 0; i < sdr.getServicesCount(); i++) {
                int id = sdr.getServices(i).getId();
                if (id == sinkId || id == inputId) continue;   // skip the ones we strip
                if (id > trigger) trigger = id;                 // last channel gearhead opens
            }
        }
        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setOpenTriggerChannelId(trigger);

        io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoDisplays(video.toString());
        Log.d("EnergyModelTranslator", "cluster openTriggerChannelId=" + trigger + "; "
                + io.aawireless.wirelessaamanipulator.hud.ClusterInfo.summary());
        io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("SDR",
                "mainCh=" + io.aawireless.wirelessaamanipulator.hud.ClusterInfo.getVideoMainServiceId()
                        + " clusterCh=" + sinkId + " | "
                        + io.aawireless.wirelessaamanipulator.hud.ClusterInfo.summary());
    }

    /** Parse a VideoCodecResolutionType like VIDEO_800x480 into {width,height}. */
    private static int[] resolutionToWh(Object resolutionEnum) {
        String n = String.valueOf(resolutionEnum);          // e.g. "VIDEO_800x480"
        try {
            String[] p = n.replace("VIDEO_", "").split("x");
            return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())};
        } catch (Exception e) {
            return new int[]{800, 480}; // sane default
        }
    }

    // ----------------------------
    // SensorRequest: EnergyModel -> Fuel
    // ----------------------------

    private AAMessage handleSensorRequest(AAMessage msg) throws Exception {
        SensorRequest req = SensorRequest.parseFrom(msg.getData());


        Log.d("EnergyModelTranslator","Sensor request from phone: "+ req);

        if (req.getType() != SensorType.SENSOR_VEHICLE_ENERGY_MODEL_DATA) {
            return msg;
        }

        // To get a percentage, we need the other side's FUEL response.
        // So translate the request into FUEL.
        SensorRequest fuelReq = req.toBuilder()
                .setType(SensorType.SENSOR_FUEL)
                .build();

        msg.setData(fuelReq.toByteArray());
        return msg;
    }

    /** D3: Override VideoConfiguration.density (and real_density) on the main head-unit display. */
    private void applyDpiOverride(ServiceDiscoveryResponse.Builder sdrB, Context ctx) {
        int dpi = io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.getDpiOverride(ctx);
        if (dpi <= 0) return;
        int patched = 0;
        for (int i = 0; i < sdrB.getServicesCount(); i++) {
            Service svc = sdrB.getServices(i);
            if (!svc.hasMediaSinkService()) continue;
            MediaSinkService sink = svc.getMediaSinkService();
            if (sink.getVideoConfigsCount() == 0) continue;
            boolean isMain = !sink.hasDisplayType() || sink.getDisplayType() == DisplayType.DISPLAY_TYPE_MAIN;
            if (!isMain) continue;
            MediaSinkService.Builder sinkB = sink.toBuilder();
            for (int c = 0; c < sinkB.getVideoConfigsCount(); c++) {
                VideoConfiguration.Builder vcB = sinkB.getVideoConfigs(c).toBuilder();
                vcB.setDensity(dpi);
                if (vcB.hasRealDensity()) vcB.setRealDensity(dpi);
                sinkB.setVideoConfigs(c, vcB.build());
                patched++;
            }
            sdrB.setServices(i, svc.toBuilder().setMediaSinkService(sinkB.build()).build());
        }
        if (patched > 0) {
            Log.d("EnergyModelTranslator", "Patched main-screen DPI override=" + dpi + " on " + patched + " video config(s)");
        }
    }

    /**
     * Windshield AR-HUD: optionally switches {@code DISPLAY_TYPE_CLUSTER} ({@code svc#21}) to
     * exact {@code 3.02:1} panoramic mode ({@code VIDEO_1280x720}, {@code width_margin=0},
     * {@code height_margin=296} -> active {@code 1280x424}) while preserving Zeekr's native
     * {@code density} and {@code real_density} ({@code 154/193}).
     */
    private void applyClusterHudOverrides(ServiceDiscoveryResponse.Builder sdrB, Context ctx) {
        boolean enabled = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.isEnabled(ctx);
        boolean widescreen = io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.isWidescreenClusterEnabled(ctx);
        patchClusterHudVideoConfig(sdrB, enabled, widescreen);
    }

    /** Pure SDR patcher exposed for unit testing. */
    public static void patchClusterHudVideoConfig(
            ServiceDiscoveryResponse.Builder sdrB,
            boolean enabled,
            boolean widescreen
    ) {
        if (!enabled || sdrB == null) return;
        for (int i = 0; i < sdrB.getServicesCount(); i++) {
            Service svc = sdrB.getServices(i);
            if (!svc.hasMediaSinkService()) continue;
            MediaSinkService sink = svc.getMediaSinkService();
            if (sink.getVideoConfigsCount() == 0) continue;
            if (sink.getDisplayType() != DisplayType.DISPLAY_TYPE_CLUSTER) continue;

            VideoConfiguration orig = sink.getVideoConfigs(0);
            String origSummary = "svc#" + svc.getId()
                    + " orig=" + orig.getCodecResolution()
                    + " dpi=" + orig.getDensity()
                    + (orig.hasRealDensity() ? "/" + orig.getRealDensity() : "")
                    + " margin=" + orig.getWidthMargin() + "x" + orig.getHeightMargin();

            if (!widescreen) {
                io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("SDR", origSummary + " (unchanged)");
                continue;
            }

            MediaSinkService.Builder sinkB = sink.toBuilder();
            for (int c = 0; c < sinkB.getVideoConfigsCount(); c++) {
                VideoConfiguration.Builder vcB = sinkB.getVideoConfigs(c).toBuilder();
                // Always preserve Zeekr's native density / real_density (154/193).
                vcB.setCodecResolution(VideoCodecResolutionType.VIDEO_1280x720);
                vcB.setWidthMargin(0);
                vcB.setHeightMargin(io.aawireless.wirelessaamanipulator.hud.WindshieldHudConfig.WIDESCREEN_HEIGHT_MARGIN);
                sinkB.setVideoConfigs(c, vcB.build());
            }
            io.aawireless.wirelessaamanipulator.hud.ClusterInfo.setVideoCluster(svc.getId(), 1280, 720);
            sdrB.setServices(i, svc.toBuilder().setMediaSinkService(sinkB.build()).build());
            io.aawireless.wirelessaamanipulator.status.AaDiagLog.log("SDR",
                    origSummary + " -> wide=1280x424 (3.0:1, margin=0x296, native dpi preserved)");
        }
    }

    /** Protobuf-free snapshot of a patched cluster VideoConfiguration for :app JVM tests. */
    public static final class ClusterPatchResult {
        public final String codecResolution;
        public final int widthMargin;
        public final int heightMargin;
        public final int density;
        public final int realDensity;

        public ClusterPatchResult(String codecResolution, int widthMargin, int heightMargin, int density, int realDensity) {
            this.codecResolution = codecResolution;
            this.widthMargin = widthMargin;
            this.heightMargin = heightMargin;
            this.density = density;
            this.realDensity = realDensity;
        }
    }

    /** Builds a synthetic svc#21 DISPLAY_TYPE_CLUSTER SDR, runs {@link #patchClusterHudVideoConfig}, and returns the result. */
    public static ClusterPatchResult runClusterHudPatchForTest(
            int origDensity,
            int origRealDensity,
            boolean enabled,
            boolean widescreen
    ) {
        VideoConfiguration vcOrig = VideoConfiguration.newBuilder()
                .setCodecResolution(VideoCodecResolutionType.VIDEO_800x480)
                .setDensity(origDensity)
                .setRealDensity(origRealDensity)
                .setWidthMargin(0)
                .setHeightMargin(0)
                .build();
        Service clusterSvc = Service.newBuilder()
                .setId(21)
                .setMediaSinkService(
                        MediaSinkService.newBuilder()
                                .setDisplayType(DisplayType.DISPLAY_TYPE_CLUSTER)
                                .addVideoConfigs(vcOrig))
                .build();
        ServiceDiscoveryResponse.Builder sdrB = ServiceDiscoveryResponse.newBuilder()
                .addServices(clusterSvc);
        patchClusterHudVideoConfig(sdrB, enabled, widescreen);
        VideoConfiguration out = sdrB.getServices(0).getMediaSinkService().getVideoConfigs(0);
        return new ClusterPatchResult(
                out.getCodecResolution().name(),
                out.getWidthMargin(),
                out.getHeightMargin(),
                out.getDensity(),
                out.getRealDensity());
    }

    // ----------------------------
    // SensorResponse: Fuel -> EnergyModel + Speed + D4 Driving Status Unlock
    // ----------------------------

    private AAMessage handleSensorResponse(AAMessage msg) throws Exception {
        SensorBatch resp = SensorBatch.parseFrom(msg.getData());
        SensorBatch.Builder batchB = null;

        if (resp.getLocationDataCount() > 0) {
            LocationData loc = resp.getLocationData(0);
            OutsideTempService.updateLocation(loc.getLatitudeE7() / 1e7, loc.getLongitudeE7() / 1e7);

            // Feed the HUD location store from the car's own GPS stream so we never
            // have to wake the phone's FusedLocationProvider (battery/heat).
            io.aawireless.wirelessaamanipulator.hud.CarLocationStore.update(
                    loc.getLatitudeE7(), loc.getLongitudeE7(),
                    loc.getBearingE6(), loc.getSpeedE3(),
                    loc.hasBearingE6(), loc.hasSpeedE3());
        }

        if (resp.getSpeedDataCount() > 0) {
            SpeedData spd = resp.getSpeedData(0);
            io.aawireless.wirelessaamanipulator.hud.CarLocationStore.updateSpeedMps(spd.getSpeedE3() / 1000.0);
        }

        // D4: Opt-in unlock of driving restrictions (passenger typing + full list scrolling).
        if (resp.getDrivingStatusDataCount() > 0
                && io.aawireless.wirelessaamanipulator.hud.AaHacksConfig.isUnlockDrivingEnabled(context)) {
            batchB = resp.toBuilder();
            for (int i = 0; i < batchB.getDrivingStatusDataCount(); i++) {
                batchB.setDrivingStatusData(i,
                        batchB.getDrivingStatusData(i).toBuilder().setStatus(0).build());
            }
        }

        if (resp.getFuelDataCount() > 0) {
            FuelData fuel = resp.getFuelData(0);
            int percent = fuel.hasFuelLevel() ? fuel.getFuelLevel() : 90;
            int rangeKm = fuel.hasRange() ? fuel.getRange() : -1;
            io.aawireless.wirelessaamanipulator.hud.AaNavHudStore.updateAaFuel(percent, rangeKm);

            Ev.EnergyModel model = EnergyModelFromJson.create(percent);
            if (batchB == null) batchB = resp.toBuilder();
            batchB.addEnergyModel(model);
        }

        if (batchB != null) {
            msg.setData(batchB.build().toByteArray());
        }
        return msg;
    }

}
