package com.openzeekr.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.annotation.StringRes
import com.openzeekr.app.Deps
import com.openzeekr.app.R
import com.openzeekr.app.ble.DkBleManager
import com.openzeekr.app.ble.DkProvisioning
import com.openzeekr.app.ui.theme.Brand
import com.openzeekr.app.net.ReleaseInfo
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private enum class Tab(@StringRes val labelRes: Int, val icon: ImageVector) {
    VEHICLE(R.string.nav_tab_vehicle, Icons.Filled.DirectionsCar),
    TELEMETRY(R.string.nav_tab_telemetry, Icons.Filled.Speed),
    PARKING(R.string.nav_tab_location, Icons.Filled.LocationOn),
    SECURITY(R.string.nav_tab_security, Icons.Filled.Shield),
    AUTOMATIONS(R.string.nav_tab_automations, Icons.Filled.AutoAwesome),
    TRACKERS(R.string.nav_tab_trackers, Icons.Filled.Insights),
    SCHEDULE(R.string.nav_tab_schedule, Icons.Filled.CalendarMonth),
    KEY(R.string.nav_tab_key, Icons.Filled.VpnKey),
    UPDATES(R.string.nav_tab_updates, Icons.Filled.SystemUpdate),
    ANDROID_AUTO(R.string.nav_tab_ar_hud, Icons.Filled.Cast),
    SETTINGS(R.string.nav_tab_settings, Icons.Filled.Settings),
    // Sentry footage/live-view stays hidden (sentinel-monitoring-service is CN-only /
    // unrouted on EU). SentryScreen is kept in the tree for when a workaround is found.
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(deps: Deps) {
    val snackbarHost = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val accessibility = androidx.compose.ui.platform.LocalAccessibilityManager.current
    val snackbar: (String) -> Unit = { msg ->
        scope.launch {
            snackbarHost.currentSnackbarData?.dismiss()
            if (!Brand.isStudio) {
                snackbarHost.showSnackbar(msg)
            } else {
                val base = studioToastMillis(msg)
                val millis = accessibility?.calculateRecommendedTimeoutMillis(base, containsIcons = true, containsText = true) ?: base
                withTimeoutOrNull(millis) { snackbarHost.showSnackbar(msg, duration = SnackbarDuration.Indefinite) }
            }
        }
    }

    // Flow (mirrors the stock app): logged out -> Settings/login; logged in but no
    // key yet -> Key provisioning; once provisioned -> Controls, and the foreground
    // key service runs to keep BLE connected.
    val cfg by deps.config.config.collectAsState()
    // Software updates (OTA) are an OWNER-ONLY privilege - a shared (non-owner) account can't check or
    // start them (the server rejects with 3000013), so don't show the Updates tab to shared users at all. (#23)
    val tabs = Tab.entries.filter { it != Tab.UPDATES || cfg.isOwner }
    val prov by deps.provisioning.state.collectAsState()
    val loggedIn = cfg.accessToken.isNotBlank()
    val provisioned = remember(prov.step) { deps.dkIdentity.isProvisioned } ||
        prov.step == DkProvisioning.Step.DONE

    // First run: guided wizard (login → key). Skip straight to the app once done.
    if (!cfg.onboardingDone) {
        OnboardingScreen(deps, onDone = { deps.config.update { it.copy(onboardingDone = true) } })
        return
    }

    AppBootstrap(deps, serviceEnabled = loggedIn && provisioned)

    // Account taken over on another device (TSP 079021): the interceptor already cleared the
    // token (so we're now on the signed-out flow) - just explain why. Mirrors the stock app,
    // which also signs you out when the account goes active elsewhere.
    val loggedInElsewhere by com.openzeekr.app.net.SessionSignal.loggedInElsewhere.collectAsState()
    LaunchedEffect(loggedInElsewhere) {
        if (loggedInElsewhere) {
            snackbar(context.getString(R.string.nav_signed_out_elsewhere))
            com.openzeekr.app.net.SessionSignal.loggedInElsewhere.value = false
        }
    }
    // Token aged out (079012). The token is already cleared, so we're on the signed-out flow - explain why. (#22)
    val sessionExpired by com.openzeekr.app.net.SessionSignal.sessionExpired.collectAsState()
    LaunchedEffect(sessionExpired) {
        if (sessionExpired) {
            snackbar(context.getString(R.string.nav_session_expired))
            com.openzeekr.app.net.SessionSignal.sessionExpired.value = false
        }
    }

    // The moment a key is provisioned, push it to any paired watch so it's armed without the
    // user opening the watch app (the watch caches it; it also pulls on open as a fallback).
    val pushCtx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(prov.step) {
        if (prov.step == DkProvisioning.Step.DONE) com.openzeekr.app.wear.PhoneKeyPush.pushToWatches(pushCtx)
    }

    // New-version prompt. The Settings "update available" row is easy to miss, so surface a dialog when
    // a newer GitHub release than the installed build is found (deps.checkForUpdate runs at startup).
    // Persist the dismissed version so we prompt ONCE per new release, not on every launch - and prompt
    // again when an even newer one appears.
    val update by deps.updateAvailable.collectAsState()
    var updateDismissed by remember {
        mutableStateOf(runCatching {
            pushCtx.getSharedPreferences("oz_update", android.content.Context.MODE_PRIVATE)
                .getString("dismissed_version", "") ?: ""
        }.getOrDefault(""))
    }
    val dismissUpdate: (String) -> Unit = { v ->
        updateDismissed = v
        runCatching {
            pushCtx.getSharedPreferences("oz_update", android.content.Context.MODE_PRIVATE)
                .edit().putString("dismissed_version", v).apply()
        }
    }
    update?.let { rel ->
        if (rel.version != updateDismissed) {
            UpdateAvailableDialog(
                installed = deps.appVersion,
                rel = rel,
                onDownload = {
                    com.openzeekr.app.updater.InAppUpdater.startDownload(pushCtx, rel)
                    dismissUpdate(rel.version)
                },
                onDismiss = { dismissUpdate(rel.version) },
            )
        }
    }
    com.openzeekr.app.updater.InAppUpdateHost()

    val bleState by deps.ble.state.collectAsState()
    val bleReady = bleState == DkBleManager.State.SESSION_READY || bleState == DkBleManager.State.CONNECTED
    val defaultCarName = stringResource(R.string.nav_default_car_name)
    val carName = cfg.carNickname.ifBlank { defaultCarName }
    var renaming by remember { mutableStateOf(false) }
    var draftName by remember { mutableStateOf("") }
    var showCarMenu by remember { mutableStateOf(false) }   // multi-car switcher dropdown

    // Message center (charging done, abnormal parking, alarms, OTA, …) - a bell in the
    // top bar with an unread badge; opening it takes over the screen.
    var showInbox by remember { mutableStateOf(false) }
    var unread by remember { mutableIntStateOf(0) }
    val refreshUnread: () -> Unit = {
        if (loggedIn) deps.appScope.launch {
            when (val r = deps.inbox.unreadCount()) {
                is com.openzeekr.app.remote.CallResult.Ok -> unread = r.value
                is com.openzeekr.app.remote.CallResult.Err -> {}
            }
            deps.refreshInvites()   // cheap piggyback: catch an invite that arrived after login
        }
    }
    LaunchedEffect(loggedIn) { refreshUnread() }

    // Car-share invitations addressed to us (a car someone shared) - surfaced as a dialog so the
    // user can accept/decline in-app instead of opening the stock app. Held in Deps as a shared flow
    // so both the auto-check here AND the manual "Check for shared cars" button in Settings drive the
    // same dialog. Re-checked on login, when the app returns to the foreground, and after acting on one.
    val invites by deps.pendingInvites.collectAsState()
    var inviteBusy by remember { mutableStateOf(false) }
    // Re-check on login and whenever the inbox unread is refreshed (which happens on the vehicle
    // screen and after closing the inbox), so an invite that arrives after login still surfaces.
    LaunchedEffect(loggedIn) { deps.refreshInvites() }

    if (showInbox) {
        InboxScreen(deps, onBack = { showInbox = false; refreshUnread() }, snackbar = snackbar)
        return
    }

    // Track the selected tab by enum (not index) so filtering the tab list (owner-only Updates) can't
    // shift indices out from under us; persisted via rememberSaveable so folding/unfolding keeps the tab.
    val pendingSentryLink by com.openzeekr.app.sentryntfy.SentryDeepLink.pending.collectAsState()
    val pendingEstimateLink by com.openzeekr.app.energy.TripEstimateDeepLink.pending.collectAsState()
    var selectedTabName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var lastAuthTabKey by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val selectedTab = Tab.entries.firstOrNull { it.name == selectedTabName } ?: when {
        !loggedIn -> Tab.SETTINGS
        !provisioned -> Tab.KEY
        else -> Tab.VEHICLE
    }
    fun selectTab(t: Tab) { selectedTabName = t.name }
    LaunchedEffect(loggedIn, provisioned) {
        val authKey = "$loggedIn:$provisioned"
        if (pendingSentryLink != null && Tab.SECURITY in tabs) {
            selectTab(Tab.SECURITY)
            lastAuthTabKey = authKey
            return@LaunchedEffect
        }
        if (pendingEstimateLink != null && Tab.TRACKERS in tabs) {
            selectTab(Tab.TRACKERS)
            lastAuthTabKey = authKey
            return@LaunchedEffect
        }
        if (selectedTabName.isEmpty() || lastAuthTabKey != authKey) {
            selectTab(
                when {
                    !loggedIn -> Tab.SETTINGS
                    !provisioned -> Tab.KEY
                    else -> Tab.VEHICLE
                },
            )
            lastAuthTabKey = authKey
        }
    }
    LaunchedEffect(pendingSentryLink, tabs) {
        val req = pendingSentryLink ?: return@LaunchedEffect
        if (req.openSecurityTab && Tab.SECURITY in tabs) {
            showInbox = false
            selectTab(Tab.SECURITY)
            com.openzeekr.app.sentryntfy.SentryDeepLink.markSecurityTabOpened(req.token)
        }
    }
    LaunchedEffect(pendingEstimateLink, tabs) {
        val req = pendingEstimateLink ?: return@LaunchedEffect
        if (req.openTrackersTab && Tab.TRACKERS in tabs) {
            showInbox = false
            selectTab(Tab.TRACKERS)
            com.openzeekr.app.energy.TripEstimateDeepLink.markTrackersOpened(req.token)
        }
    }
    // If the current tab stops being visible (e.g. Updates while on a shared account), fall back.
    LaunchedEffect(tabs) { if (selectedTab !in tabs) selectTab(Tab.VEHICLE) }

    val foldable = com.openzeekr.app.foldable.rememberFoldableLayoutState()
    val foldableStore = remember(context) { com.openzeekr.app.foldable.FoldableUiStore.get(context) }
    val foldableCfg by foldableStore.state.collectAsState()
    val bridgeCfg by remember(context) { com.openzeekr.app.carbridge.CarBridgeStore.get(context).state }.collectAsState()
    val attentionTabs = buildSet {
        if (update != null) add(Tab.SETTINGS)
        if (bridgeCfg.pendingSync) add(Tab.AUTOMATIONS)
    }

    Scaffold(
        topBar = {
            val connText = when { bleReady && loggedIn -> stringResource(R.string.nav_conn_ble_cloud); bleReady -> stringResource(R.string.nav_conn_ble); loggedIn -> stringResource(R.string.nav_conn_cloud); else -> stringResource(R.string.nav_conn_offline) }
            val connColor = when { bleReady -> Brand.good; loggedIn -> Brand.accent; else -> Brand.faint }
            val studio = Brand.isStudio
            val barColor = if (studio) Brand.bg else MaterialTheme.colorScheme.surface
            Row(
                Modifier.fillMaxWidth().background(barColor)
                    .statusBarsPadding().padding(start = if (studio) 20.dp else 16.dp, end = 12.dp, top = if (studio) 10.dp else 6.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!studio) {
                    BrandBadge(size = 36)
                    Spacer(Modifier.width(11.dp))
                }
                val multiCar = cfg.vehicles.size > 1
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // Car name - a tappable dropdown when the account has more than one car.
                        // Studio: the name gives way (ellipsis) before the rename pencil is pushed off a narrow screen.
                        Box(if (studio) Modifier.weight(1f, fill = false) else Modifier) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                modifier = if (multiCar) Modifier.clickable { showCarMenu = true } else Modifier,
                            ) {
                                Text(carName, fontWeight = FontWeight.Bold, fontSize = if (studio) 21.sp else 18.sp, fontFamily = Brand.display,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = if (studio) Modifier.weight(1f, fill = false) else Modifier)
                                if (multiCar) Icon(Icons.Filled.ArrowDropDown, stringResource(R.string.nav_switch_car_cd),
                                    tint = if (studio) Brand.text else Brand.accent, modifier = Modifier.size(22.dp))
                            }
                            DropdownMenu(expanded = showCarMenu, onDismissRequest = { showCarMenu = false }) {
                                cfg.vehicles.forEach { v ->
                                    val active = v.vin == cfg.vin
                                    val label = v.name.ifBlank { stringResource(R.string.nav_vin_masked, v.vin.takeLast(4)) }
                                    val prefix = if (active) stringResource(R.string.nav_active_prefix) else stringResource(R.string.nav_inactive_prefix)
                                    DropdownMenuItem(
                                        text = { Text(prefix + label, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal) },
                                        onClick = {
                                            showCarMenu = false
                                            if (!active) {
                                                deps.config.setActiveVehicle(v.vin)
                                                // Reload status + capabilities for the newly-active car.
                                                deps.vehicleState.refreshAfterCommand()
                                                deps.capabilities.reload()
                                                snackbar(context.getString(R.string.nav_switched_to, label))
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        Icon(Icons.Filled.Edit, stringResource(R.string.nav_rename_car_cd), tint = Brand.faint,
                            modifier = Modifier.size(15.dp).clickable { draftName = carName; renaming = true })
                    }
                    Text(if (cfg.vin.isNotBlank()) stringResource(R.string.nav_vin_masked, cfg.vin.takeLast(3)) else stringResource(R.string.nav_name_your_car_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // Notifications bell with unread-count badge. A rounded pill that always shows the number
                // (grows for 2-3 digits), ringed in the bar's surface colour so it reads cleanly over the
                // bell, and nudged onto the icon's top-right corner. Caps at "99+".
                Box {
                    Icon(
                        Icons.Filled.NotificationsNone, stringResource(R.string.nav_messages_cd), tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(38.dp).clip(CircleShape).clickable { showInbox = true }.padding(7.dp),
                    )
                    if (unread > 0) {
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .offset(x = 3.dp, y = (-1).dp)
                                .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Brand.crit)
                                .border(1.5.dp, barColor, RoundedCornerShape(9.dp))
                                .padding(horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (unread > 99) stringResource(R.string.nav_unread_cap) else "$unread",
                                color = if (studio) Brand.onCrit else Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(6.dp))
                Row(
                    Modifier.clip(CircleShape).background(if (studio) Brand.surface else MaterialTheme.colorScheme.surfaceVariant)
                        .border(1.dp, if (studio) Brand.cardBorder else MaterialTheme.colorScheme.outline, CircleShape)
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(connColor))
                    Text(connText, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }
            }
        },
        bottomBar = {
            if (!foldable.useExpandedChrome) {
                // The tab count grew past what fits on a phone (8 tabs), so the bar is now
                // HORIZONTALLY SCROLLABLE with fixed-width items and explicit left/right chevrons that
                // appear only when there is more off-screen in that direction (canScrollBackward /
                // canScrollForward). Tapping a chevron smoothly scrolls the row that way. On a wide
                // screen where every tab fits, the row is centered and the chevrons hide. Labels stay
                // under every icon now that it scrolls; selected = Brand.accent, unselected = Brand.muted.
                val navScroll = rememberScrollState()
                val navScope = rememberCoroutineScope()
                val density = LocalDensity.current
                val tabWidth = 78.dp
                if (Brand.isStudio) {
                    StudioTabBar(tabs, selectedTab, attention = attentionTabs) { selectTab(it) }
                } else Column {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Brand.line))
                    BoxWithConstraints(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).navigationBarsPadding(),
                    ) {
                        val fits = tabWidth * tabs.size.coerceAtLeast(1) <= maxWidth
                        val rowBase = if (fits) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().horizontalScroll(navScroll)
                        Row(
                            rowBase.padding(horizontal = 4.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = if (fits) Arrangement.Center else Arrangement.Start,
                        ) {
                            tabs.forEach { t ->
                                val selected = selectedTab == t
                                val tint = if (selected) Brand.accent else Brand.muted
                                Column(
                                    Modifier.width(tabWidth).clip(RoundedCornerShape(14.dp))
                                        .clickable { selectTab(t) }.padding(vertical = 6.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(t.icon, stringResource(t.labelRes), tint = tint, modifier = Modifier.size(24.dp))
                                    Text(
                                        stringResource(t.labelRes), color = tint, fontSize = 10.sp,
                                        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                }
                            }
                        }

                        // Left / right scroll affordances: only drawn when the row can actually scroll
                        // that way. Each sits over a short surface->transparent fade so it reads as "more".
                        val surface = MaterialTheme.colorScheme.surface
                        val step = with(density) { (tabWidth * 2).toPx() }
                        // matchParentSize() overlays each affordance at the tab row's height WITHOUT
                        // forcing the bar to grow. A direct fillMaxHeight() child here fills the bottomBar's
                        // LOOSE height constraint (the whole screen), which stretched the nav to full height
                        // (tabs pinned top, chevron floating mid-screen, content squeezed to nothing). Only
                        // the chevron box inside is clickable, so taps on the tabs still register.
                        if (navScroll.canScrollBackward) {
                            Row(Modifier.matchParentSize(), horizontalArrangement = Arrangement.Start,
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.fillMaxHeight()
                                        .background(Brush.horizontalGradient(listOf(surface, Color.Transparent)))
                                        .clickable { navScope.launch { navScroll.animateScrollBy(-step) } }
                                        .padding(horizontal = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Filled.ChevronLeft, stringResource(R.string.nav_scroll_left_cd),
                                        tint = Brand.accent, modifier = Modifier.size(26.dp))
                                }
                            }
                        }
                        if (navScroll.canScrollForward) {
                            Row(Modifier.matchParentSize(), horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.fillMaxHeight()
                                        .background(Brush.horizontalGradient(listOf(Color.Transparent, surface)))
                                        .clickable { navScope.launch { navScroll.animateScrollBy(step) } }
                                        .padding(horizontal = 2.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Filled.ChevronRight, stringResource(R.string.nav_scroll_right_cd),
                                        tint = Brand.accent, modifier = Modifier.size(26.dp))
                                }
                            }
                        }
                    }
                }
            }
        },
        snackbarHost = {
            SnackbarHost(snackbarHost) { data ->
                if (Brand.isStudio) StudioToast(data.visuals.message)
                else Snackbar(
                    snackbarData = data,
                    shape = RoundedCornerShape(14.dp),
                    containerColor = Brand.surface2,
                    contentColor = Brand.text,
                    actionColor = Brand.accent,
                    dismissActionContentColor = Brand.muted,
                )
            }
        },
    ) { pad ->
        val renderTab: @Composable (Tab, Modifier) -> Unit = { tab, tabMod ->
            when (tab) {
                Tab.VEHICLE -> VehicleScreen(deps, snackbar, tabMod, onOpenTelemetry = { selectTab(Tab.TELEMETRY) })
                Tab.TELEMETRY -> com.openzeekr.app.carbridge.TelemetryScreen(snackbar = snackbar, modifier = tabMod)
                Tab.PARKING -> ParkingScreen(
                    deps = deps,
                    modifier = tabMod,
                    snackbar = snackbar,
                    onOpenRangeEstimator = { selectTab(Tab.TRACKERS) },
                )
                Tab.SECURITY -> SecurityScreen(deps, snackbar, tabMod)
                Tab.AUTOMATIONS -> AutomationsScreen(deps, snackbar, tabMod)
                Tab.TRACKERS -> TrackersScreen(deps, snackbar, tabMod)
                Tab.SCHEDULE -> ScheduleScreen(deps, snackbar, tabMod)
                Tab.KEY -> androidx.compose.foundation.layout.Box(tabMod) {
                    SetupScreen(
                        provisioning = deps.provisioning,
                        ble = deps.ble,
                        lock = deps.lock,
                        config = deps.config,
                        calib = deps.calibTest,
                        sentryAutoArm = deps.sentryAutoArm,
                        isProvisioned = { deps.dkIdentity.isProvisioned },
                        dkId = remember(provisioned) { runCatching { deps.dkIdentity.credential()?.dkId }.getOrNull() },
                        onRemoveKey = {
                            // Revoke cloud-side (car forgets it) + wipe ALL local material + purge the watch.
                            scope.launch {
                                deps.provisioning.removeKey()
                                com.openzeekr.app.wear.PhoneKeyPush.purgeWatches(pushCtx)
                            }
                        },
                        snackbar = snackbar,
                    )
                }
                Tab.UPDATES -> OtaScreen(deps, tabMod)
                Tab.ANDROID_AUTO -> com.openzeekr.app.hud.WindshieldHudTabScreen(tabMod)
                Tab.SETTINGS -> SettingsScreen(deps, tabMod)
            }
        }
        if (!foldable.useExpandedChrome) {
            renderTab(selectedTab, Modifier.padding(pad))
        } else {
            Row(Modifier.padding(pad).fillMaxSize()) {
                com.openzeekr.app.foldable.FoldableNavRail(
                    items = tabs.map { t ->
                        val railLabel = when (t) {
                            Tab.AUTOMATIONS -> stringResource(R.string.foldable_rail_automations_short)
                            Tab.ANDROID_AUTO -> stringResource(R.string.nav_tab_ar_hud)
                            else -> stringResource(t.labelRes)
                        }
                        com.openzeekr.app.foldable.FoldableNavItem(
                            id = t,
                            label = railLabel,
                            icon = t.icon,
                            attention = t in attentionTabs,
                            sectionBreakBefore = t == Tab.SCHEDULE,
                        )
                    },
                    selected = selectedTab,
                    onSelect = { selectTab(it) },
                )
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (selectedTab == Tab.VEHICLE && foldable.useDualPaneVehicle) {
                        com.openzeekr.app.foldable.FoldableDualPaneVehicle(
                            companionPane = foldableCfg.companionPane,
                            onSelectCompanion = { foldableStore.setCompanionPane(it) },
                            onExpandCompanion = { pane ->
                                selectTab(
                                    when (pane) {
                                        com.openzeekr.app.foldable.CompanionPane.TELEMETRY -> Tab.TELEMETRY
                                        com.openzeekr.app.foldable.CompanionPane.SECURITY -> Tab.SECURITY
                                        com.openzeekr.app.foldable.CompanionPane.PARKING -> Tab.PARKING
                                        com.openzeekr.app.foldable.CompanionPane.AUTOMATIONS -> Tab.AUTOMATIONS
                                    },
                                )
                            },
                            vehicleContent = { vMod ->
                                VehicleScreen(
                                    deps = deps,
                                    snackbar = snackbar,
                                    modifier = vMod,
                                    onOpenTelemetry = {
                                        if (foldableCfg.companionPane == com.openzeekr.app.foldable.CompanionPane.TELEMETRY) {
                                            selectTab(Tab.TELEMETRY)
                                        } else {
                                            foldableStore.setCompanionPane(com.openzeekr.app.foldable.CompanionPane.TELEMETRY)
                                        }
                                    },
                                )
                            },
                            companionContent = { pane, cMod ->
                                when (pane) {
                                    com.openzeekr.app.foldable.CompanionPane.TELEMETRY ->
                                        com.openzeekr.app.carbridge.TelemetryScreen(snackbar = snackbar, modifier = cMod, showPageHeader = false)
                                    com.openzeekr.app.foldable.CompanionPane.SECURITY ->
                                        SecurityScreen(deps, snackbar, cMod)
                                    com.openzeekr.app.foldable.CompanionPane.PARKING ->
                                        ParkingScreen(
                                            deps = deps,
                                            modifier = cMod,
                                            snackbar = snackbar,
                                            onOpenRangeEstimator = { selectTab(Tab.TRACKERS) },
                                        )
                                    com.openzeekr.app.foldable.CompanionPane.AUTOMATIONS ->
                                        AutomationsScreen(deps, snackbar, cMod, showPageHeader = false)
                                }
                            },
                        )
                    } else if (selectedTab == Tab.SECURITY && foldable.useDualPaneVehicle) {
                        com.openzeekr.app.foldable.FoldableTwoPaneSplit(
                            leftWeight = 0.48f,
                            rightWeight = 0.52f,
                            leftContent = { leftMod ->
                                SecurityScreen(
                                    deps = deps,
                                    snackbar = snackbar,
                                    modifier = leftMod,
                                    includeCameraAndDeterrence = false,
                                )
                            },
                            rightContent = { rightMod ->
                                if (Brand.isStudio) {
                                    StudioPage(rightMod) {
                                        com.openzeekr.app.sentryntfy.SentryNtfySection(deps, snackbar)
                                        com.openzeekr.app.carbridge.SentryDeterrenceSection(snackbar)
                                    }
                                } else {
                                    Column(
                                        rightMod
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 16.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        com.openzeekr.app.sentryntfy.SentryNtfySection(deps, snackbar)
                                        com.openzeekr.app.carbridge.SentryDeterrenceSection(snackbar)
                                    }
                                }
                            },
                            fallbackSinglePane = { paneMod -> SecurityScreen(deps, snackbar, paneMod) },
                        )
                    } else if (com.openzeekr.app.foldable.FoldableMetrics.usesFullWidthPane(selectedTab.name)) {
                        renderTab(selectedTab, Modifier.fillMaxSize())
                    } else {
                        com.openzeekr.app.foldable.FoldableUtilityWithGlance(
                            mainContent = { paneMod -> renderTab(selectedTab, paneMod) },
                            glanceContent = { glanceMod ->
                                com.openzeekr.app.foldable.FoldableCarGlancePane(
                                    deps = deps,
                                    snackbar = snackbar,
                                    onOpenVehicle = { selectTab(Tab.VEHICLE) },
                                    onOpenTelemetry = { selectTab(Tab.TELEMETRY) },
                                    onOpenParking = { selectTab(Tab.PARKING) },
                                    modifier = glanceMod,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    if (renaming) {
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text(stringResource(R.string.nav_name_car_title)) },
            text = {
                OutlinedTextField(
                    value = draftName, onValueChange = { draftName = it },
                    singleLine = true, label = { Text(stringResource(R.string.nav_car_name_label)) },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = draftName.trim()
                    // Rename the active car; also update its entry in the multi-car list so the name sticks per-car.
                    deps.config.update { c ->
                        c.copy(
                            carNickname = n,
                            vehicles = c.vehicles.map { if (it.vin == c.vin) it.copy(name = n) else it },
                        )
                    }
                    if (n.isNotBlank()) deps.appScope.launch { runCatching { deps.control.renameVehicle(n) } }
                    renaming = false
                }) { Text(stringResource(R.string.nav_save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text(stringResource(R.string.nav_cancel)) } },
        )
    }

    // Pending car-share invitation - accept/decline the first one; the rest surface in turn.
    invites.firstOrNull()?.let { invite ->
        val respond: (Boolean) -> Unit = { accept ->
            inviteBusy = true
            deps.appScope.launch {
                when (val r = deps.share.respond(invite, accept)) {
                    is com.openzeekr.app.remote.CallResult.Ok -> {
                        snackbar(if (accept) context.getString(R.string.nav_car_added) else context.getString(R.string.nav_invite_declined))
                        deps.pendingInvites.value = deps.pendingInvites.value.drop(1)
                        if (accept) { deps.vehicleState.refresh(); deps.capabilities.reload() }
                        deps.refreshInvites()
                    }
                    is com.openzeekr.app.remote.CallResult.Err -> snackbar(context.getString(R.string.nav_couldnt_respond, r.message))
                }
                inviteBusy = false
            }
        }
        AlertDialog(
            onDismissRequest = { if (!inviteBusy) deps.pendingInvites.value = deps.pendingInvites.value.drop(1) },   // dismiss = decide later
            title = { Text(stringResource(R.string.nav_car_shared_title)) },
            text = {
                Column {
                    val modelName = invite.model ?: stringResource(R.string.nav_a_zeekr)
                    val vinSuffix = invite.vin?.let { stringResource(R.string.nav_vin_dots, it.takeLast(4)) } ?: ""
                    Text(
                        modelName + vinSuffix,
                        fontWeight = FontWeight.SemiBold,
                    )
                    invite.ownerName?.let { Text(stringResource(R.string.nav_shared_by, it), fontSize = 13.sp, color = Brand.muted) }
                    invite.functionNames?.takeIf { it.isNotBlank() }
                        ?.let { Text(stringResource(R.string.nav_access, it), fontSize = 13.sp, color = Brand.muted) }
                    invite.endTime?.let {
                        Text(stringResource(R.string.nav_until, formatShareDate(it)), fontSize = 13.sp, color = Brand.muted)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.nav_accept_explainer),
                        fontSize = 12.sp, color = Brand.muted,
                    )
                }
            },
            confirmButton = { TextButton(enabled = !inviteBusy, onClick = { respond(true) }) { Text(stringResource(R.string.nav_accept)) } },
            dismissButton = { TextButton(enabled = !inviteBusy, onClick = { respond(false) }) { Text(stringResource(R.string.nav_decline)) } },
        )
    }
}

/** Share end/expiry epoch (ms, or seconds) -> short local date. Tolerates seconds-precision values. */
private fun formatShareDate(epoch: Long): String {
    val ms = if (epoch < 100_000_000_000L) epoch * 1000 else epoch   // treat 10-digit values as seconds
    return java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault()).format(java.util.Date(ms))
}

/** Prompt shown once per new release when a newer GitHub build than [installed] is available. */
/**
 * The Studio bottom bar. With more than four tabs it is a strip that slides under the finger (and flings):
 * four and a half tabs fit across, so the half tab at the edge shows there is more. A fade with a small arrow
 * marks each side that has tabs off screen (tapping it slides that way), and a short track under the tabs
 * shows where in the strip you are. The chosen tab is always brought into view. A dot marks a tab that wants
 * attention; when that tab is off screen the dot moves to the arrow that leads to it.
 */
@Composable
private fun StudioTabBar(tabs: List<Tab>, selected: Tab, attention: Set<Tab>, onSelect: (Tab) -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(Modifier.fillMaxWidth().background(Brand.surface)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Brand.line))
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding()) {
            val fits = tabs.size <= 4
            val tabWidth = if (fits) maxWidth / tabs.size.coerceAtLeast(1) else maxWidth / 4.5f
            val tabPx = with(density) { tabWidth.toPx() }
            val viewPx = with(density) { maxWidth.toPx() }
            // Bring the chosen tab to the middle of the strip (as far as the ends allow).
            LaunchedEffect(selected, tabPx, scroll.maxValue) {
                val i = tabs.indexOf(selected)
                if (i >= 0 && !fits) scroll.animateScrollTo((i * tabPx - (viewPx - tabPx) / 2f).roundToInt().coerceIn(0, scroll.maxValue))
            }
            Column {
                Row(
                    (if (fits) Modifier.fillMaxWidth() else Modifier.horizontalScroll(scroll)).padding(top = 6.dp, bottom = if (fits) 6.dp else 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { t ->
                        val on = selected == t
                        val tint = if (on) Brand.text else Brand.muted
                        Column(
                            Modifier.width(tabWidth).clip(RoundedCornerShape(16.dp))
                                .selectable(selected = on, role = Role.Tab) { onSelect(t) }.padding(vertical = 4.dp, horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Box(
                                Modifier.size(width = 56.dp, height = 30.dp).clip(RoundedCornerShape(15.dp))
                                    .background(if (on) Brand.surface2 else Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(t.icon, null, tint = tint, modifier = Modifier.size(23.dp))
                                if (t in attention) Box(Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 11.dp).size(8.dp).clip(CircleShape).background(Brand.accent))
                            }
                            Text(stringResource(t.labelRes), color = tint, fontSize = 11.5.sp, maxLines = 1, softWrap = false,
                                overflow = TextOverflow.Ellipsis, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
                if (!fits) {
                    // Where the visible part sits in the whole strip.
                    val trackColor = Brand.surface3
                    val thumbColor = Brand.muted
                    Canvas(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 6.dp).size(width = 36.dp, height = 4.dp)) {
                        val r = CornerRadius(size.height / 2f)
                        drawRoundRect(trackColor, cornerRadius = r)
                        val total = viewPx + scroll.maxValue
                        val w = (size.width * viewPx / total).coerceAtLeast(size.height * 2)
                        val f = if (scroll.maxValue > 0) scroll.value.toFloat() / scroll.maxValue else 0f
                        val x = (size.width - w) * (if (rtl) 1f - f else f)
                        drawRoundRect(thumbColor, topLeft = Offset(x, 0f), size = Size(w, size.height), cornerRadius = r)
                    }
                }
            }
            if (!fits) {
                val step = tabPx * 3f
                // A tab that wants attention but sits off screen is flagged on the arrow that leads to it.
                fun hidden(before: Boolean) = attention.any { t ->
                    val i = tabs.indexOf(t)
                    if (i < 0) false else if (before) (i + 0.5f) * tabPx < scroll.value else (i + 0.5f) * tabPx > scroll.value + viewPx
                }
                if (scroll.canScrollBackward) StudioTabEdge(back = true, rtl = rtl, dot = hidden(before = true), Modifier.align(Alignment.CenterStart)) {
                    scope.launch { scroll.animateScrollBy(-step) }
                }
                if (scroll.canScrollForward) StudioTabEdge(back = false, rtl = rtl, dot = hidden(before = false), Modifier.align(Alignment.CenterEnd)) {
                    scope.launch { scroll.animateScrollBy(step) }
                }
            }
        }
    }
}

/** The fade and arrow over one end of the tab strip. */
@Composable
private fun BoxScope.StudioTabEdge(back: Boolean, rtl: Boolean, dot: Boolean, modifier: Modifier, onClick: () -> Unit) {
    // The solid end of the fade is at the screen edge: the left edge for "back" in a left-to-right layout.
    val solidLeft = back != rtl
    val colors = if (solidLeft) listOf(Brand.surface, Brand.surface.copy(alpha = 0f)) else listOf(Brand.surface.copy(alpha = 0f), Brand.surface)
    Box(
        modifier.matchParentSize().wrapContentWidth(if (back) Alignment.Start else Alignment.End).width(34.dp)
            .background(Brush.horizontalGradient(colors))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = if (back) Alignment.CenterStart else Alignment.CenterEnd,
    ) {
        Icon(
            if (back) Icons.AutoMirrored.Filled.KeyboardArrowLeft else Icons.AutoMirrored.Filled.KeyboardArrowRight,
            stringResource(if (back) R.string.nav_scroll_left_cd else R.string.nav_scroll_right_cd),
            tint = Brand.text, modifier = Modifier.size(20.dp),
        )
        if (dot) Box(Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 3.dp).size(8.dp).clip(CircleShape).background(Brand.accent))
    }
}

@Composable
private fun UpdateAvailableDialog(installed: String, rel: ReleaseInfo, onDownload: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.nav_update_available_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.nav_update_available_body, rel.version, installed))
                if (rel.notes.isNotBlank()) Text(
                    rel.notes.trim().lines().filter { it.isNotBlank() }.take(8).joinToString("\n"),
                    fontSize = 12.sp, color = Brand.muted,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDownload) { Text(stringResource(R.string.nav_download)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.nav_later)) } },
    )
}
