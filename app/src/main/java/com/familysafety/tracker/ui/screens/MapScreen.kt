package com.familysafety.tracker.ui.screens

import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.data.repository.LocationRepository
import com.familysafety.tracker.sync.SyncConnectionState
import com.familysafety.tracker.ui.components.MemberStatusCard
import com.familysafety.tracker.ui.components.SosButton
import com.familysafety.tracker.ui.theme.AccentRed
import com.familysafety.tracker.ui.theme.BatteryGreen
import com.familysafety.tracker.ui.theme.ChipStill
import com.familysafety.tracker.ui.theme.PrimaryBlue
import com.familysafety.tracker.util.MarkerIconFactory
import com.familysafety.tracker.util.TimeFormatUtils
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polygon

@Composable
fun MapScreen(
    repository: LocationRepository,
    emergencyContacts: List<String>,
    focusMemberId: String?,
    onFocusMemberConsumed: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onNavigateToFamilyTab: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val familyMembers by repository.familyMembers.collectAsState()
    val unsyncedCount by repository.unsyncedCountFlow.collectAsState(initial = 0)
    val isOnline by repository.isNetworkOnline.collectAsState()
    val syncState by repository.syncConnectionState.collectAsState()
    val hasLocationPermission by repository.hasLocationPermission.collectAsState()
    val isGpsEnabled by repository.isGpsEnabled.collectAsState()
    val isSharingEnabled by repository.isSharingEnabled.collectAsState()

    var mapViewRef by remember { mutableStateOf<MapView?>(null) }
    var selectedMember by remember { mutableStateOf<FamilyMember?>(null) }
    var followCurrentUser by remember { mutableStateOf(true) }
    var hasInitialCentered by remember { mutableStateOf(false) }

    val iconCache = remember { mutableMapOf<String, Drawable>() }
    val fallbackCenter = remember { GeoPoint(22.5726, 88.3639) }

    val currentUser = familyMembers.firstOrNull { it.isCurrentUser }
    val remoteMembers = familyMembers.filter { !it.isCurrentUser }

    // Connect MapView to Lifecycle and trigger immediate location check on resume
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    mapViewRef?.onResume()
                    repository.refreshCurrentUserLocation()
                }
                Lifecycle.Event.ON_PAUSE -> mapViewRef?.onPause()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapViewRef?.onDetach()
        }
    }

    // Center camera immediately once BOTH MapView and real GPS fix are ready
    LaunchedEffect(currentUser?.latitude, currentUser?.longitude, mapViewRef) {
        val map = mapViewRef ?: return@LaunchedEffect
        val me = currentUser ?: return@LaunchedEffect
        val geo = GeoPoint(me.latitude, me.longitude)
        if (!hasInitialCentered) {
            hasInitialCentered = true
            map.controller.setZoom(16.5)
            map.controller.setCenter(geo)
        } else if (followCurrentUser && focusMemberId == null) {
            map.controller.animateTo(geo)
        }
    }

    // Handle jumping to a specific family member tapped in FamilyListScreen
    LaunchedEffect(focusMemberId, mapViewRef, familyMembers) {
        val map = mapViewRef ?: return@LaunchedEffect
        val targetId = focusMemberId ?: return@LaunchedEffect
        val targetMember = familyMembers.firstOrNull { it.id == targetId }
        if (targetMember != null) {
            followCurrentUser = targetMember.isCurrentUser
            selectedMember = targetMember
            map.controller.animateTo(
                GeoPoint(targetMember.latitude, targetMember.longitude),
                16.5,
                700L
            )
            onFocusMemberConsumed()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1. OpenStreetMap Canvas
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                MapView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setTileSource(TileSourceFactory.MAPNIK)
                    setMultiTouchControls(true)
                    zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                    controller.setZoom(15.5)
                    val startCenter = currentUser?.let { GeoPoint(it.latitude, it.longitude) }
                        ?: remoteMembers.firstOrNull()?.let { GeoPoint(it.latitude, it.longitude) }
                        ?: fallbackCenter
                    controller.setCenter(startCenter)
                    setOnTouchListener { _, event ->
                        if (event.action == MotionEvent.ACTION_MOVE) {
                            followCurrentUser = false
                        }
                        false
                    }
                    onResume()
                    mapViewRef = this
                }
            },
            update = { mapView ->
                mapViewRef = mapView
                mapView.overlays.clear()

                // Draw accuracy halo around current user
                if (currentUser != null) {
                    val userGeo = GeoPoint(currentUser.latitude, currentUser.longitude)
                    val radiusMeters = currentUser.accuracy.toDouble().coerceIn(12.0, 180.0)
                    val accuracyCircle = Polygon(mapView).apply {
                        points = Polygon.pointsAsCircle(userGeo, radiusMeters)
                        fillPaint.color = android.graphics.Color.argb(38, 25, 118, 210)
                        outlinePaint.color = android.graphics.Color.argb(140, 25, 118, 210)
                        outlinePaint.strokeWidth = 2f
                        infoWindow = null
                        setOnClickListener { _, _, _ -> false }
                    }
                    mapView.overlays.add(accuracyCircle)
                }

                // Draw markers for remote members first, then current user on top
                val orderedMembers = remoteMembers + listOfNotNull(currentUser)
                orderedMembers.forEach { member ->
                    val marker = Marker(mapView).apply {
                        position = GeoPoint(member.latitude, member.longitude)
                        if (member.isCurrentUser) {
                            title = "${member.name} (You)"
                            snippet = "Live • Accuracy: ${member.accuracy.toInt()}m • Bat: ${member.batteryLevel}%"
                            icon = iconCache.getOrPut("self_icon") {
                                MarkerIconFactory.createCurrentUserIcon(mapView.context)
                            }
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        } else {
                            val stateLabel = if (member.isOnline) "Online" else "Offline (Last Known)"
                            val relTime = TimeFormatUtils.formatRelativeTime(member.lastUpdated)
                            title = "${member.name} • $stateLabel"
                            snippet = "${member.activityType.displayName} • Bat: ${member.batteryLevel}% • $relTime"
                            val cacheKey = "${member.id}_${member.isOnline}_${member.name}"
                            icon = iconCache.getOrPut(cacheKey) {
                                MarkerIconFactory.createMemberPinIcon(
                                    context = mapView.context,
                                    name = member.name,
                                    isOnline = member.isOnline
                                )
                            }
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                        }
                        setOnMarkerClickListener { _, _ ->
                            selectedMember = member
                            showInfoWindow()
                            true
                        }
                    }
                    mapView.overlays.add(marker)
                }
                mapView.invalidate()
            }
        )

        // 2. Top Status & Permission / Offline Banner Stack
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 12.dp, start = 12.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Permission / GPS Warning Card
            if (!hasLocationPermission) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = AccentRed),
                    elevation = CardDefaults.cardElevation(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.LocationOff, contentDescription = null, tint = Color.White)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Grant Location permission to show your real-time location",
                                color = Color.White,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = onRequestLocationPermission,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White,
                                contentColor = AccentRed
                            )
                        ) {
                            Text("Allow")
                        }
                    }
                }
            } else if (!isGpsEnabled) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = AccentRed),
                    elevation = CardDefaults.cardElevation(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Device GPS is OFF. Turn on Location to see your live position.",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White,
                                contentColor = AccentRed
                            )
                        ) {
                            Text("Enable")
                        }
                    }
                }
            }

            // Live Location + Connection Pill Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Current User Live Coordinate / Acquiring GPS pill
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    shadowElevation = 4.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (currentUser != null) {
                            Icon(
                                imageVector = Icons.Default.MyLocation,
                                contentDescription = null,
                                tint = PrimaryBlue,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "%.4f, %.4f".format(currentUser.latitude, currentUser.longitude),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = PrimaryBlue
                            )
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = PrimaryBlue
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Locating GPS...",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = PrimaryBlue
                            )
                        }
                    }
                }

                // Right: Live Network & Family Sync Status Pill
                val statusColor = when {
                    !isOnline -> AccentRed
                    syncState == SyncConnectionState.CONNECTED && isSharingEnabled -> BatteryGreen
                    syncState == SyncConnectionState.CONNECTING -> PrimaryBlue
                    else -> ChipStill
                }
                val statusIcon = when {
                    !isOnline -> Icons.Default.CloudOff
                    syncState == SyncConnectionState.CONNECTED -> Icons.Default.CloudDone
                    else -> Icons.Default.Sync
                }
                val statusLabel = when {
                    !isOnline -> "Offline ($unsyncedCount queued)"
                    !isSharingEnabled -> "Sharing Paused"
                    syncState == SyncConnectionState.CONNECTED -> "Live • ${remoteMembers.count { it.isOnline }}/${remoteMembers.size} online"
                    syncState == SyncConnectionState.CONNECTING -> "Connecting..."
                    else -> "Reconnecting..."
                }

                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = statusColor.copy(alpha = 0.95f),
                    shadowElevation = 4.dp,
                    onClick = onNavigateToFamilyTab
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = statusLabel,
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            // Selected Remote Member Quick Detail Banner (for Offline last location / Directions)
            AnimatedVisibility(visible = selectedMember != null && selectedMember?.isCurrentUser == false) {
                selectedMember?.let { target ->
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${target.name} • ${if (target.isOnline) "Online Now" else "Offline (Last Location)"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (target.isOnline) BatteryGreen else ChipStill
                                )
                                Text(
                                    text = "Last seen: ${TimeFormatUtils.formatDateTime(target.lastUpdated)} • Bat: ${target.batteryLevel}%",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    val uri = Uri.parse("geo:${target.latitude},${target.longitude}?q=${target.latitude},${target.longitude}(${Uri.encode(target.name)})")
                                    val intent = Intent(Intent.ACTION_VIEW, uri)
                                    runCatching { context.startActivity(intent) }
                                },
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.Directions, contentDescription = "Directions", modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Route")
                            }
                        }
                    }
                }
            }
        }

        // 3. Center on Me + Connect Shortcut FABs (Right side)
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(bottom = 175.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.End
        ) {
            if (remoteMembers.isEmpty()) {
                FloatingActionButton(
                    onClick = onNavigateToFamilyTab,
                    containerColor = PrimaryBlue,
                    contentColor = Color.White
                ) {
                    Icon(Icons.Default.QrCode2, contentDescription = "Connect with QR or Code")
                }
            }

            FloatingActionButton(
                onClick = {
                    followCurrentUser = true
                    selectedMember = currentUser
                    repository.refreshCurrentUserLocation()
                    val target = currentUser?.let { GeoPoint(it.latitude, it.longitude) } ?: fallbackCenter
                    mapViewRef?.controller?.animateTo(target, 16.5, 700L)
                },
                containerColor = if (followCurrentUser) PrimaryBlue else MaterialTheme.colorScheme.surface,
                contentColor = if (followCurrentUser) Color.White else PrimaryBlue
            ) {
                Icon(Icons.Default.MyLocation, contentDescription = "My Real-Time Location")
            }
        }

        // 4. Emergency SOS Button (Left side)
        SosButton(
            latitude = currentUser?.latitude ?: 0.0,
            longitude = currentUser?.longitude ?: 0.0,
            batteryPct = currentUser?.batteryLevel ?: 100,
            emergencyContacts = emergencyContacts,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 175.dp, start = 16.dp)
        )

        // 5. Bottom Family Carousel (or Quick Connect Prompt)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Transparent)
                .padding(bottom = 12.dp)
        ) {
            if (familyMembers.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                ) {
                    items(familyMembers, key = { it.id }) { member ->
                        Box(
                            modifier = Modifier
                                .width(290.dp)
                                .padding(horizontal = 6.dp)
                        ) {
                            MemberStatusCard(
                                member = member,
                                onClick = {
                                    selectedMember = member
                                    followCurrentUser = member.isCurrentUser
                                    mapViewRef?.controller?.animateTo(
                                        GeoPoint(member.latitude, member.longitude),
                                        16.5,
                                        700L
                                    )
                                }
                            )
                        }
                    }
                }
            } else {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Waiting for GPS location...",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Tap refresh or allow location permissions",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                            )
                        }
                        IconButton(onClick = { repository.refreshCurrentUserLocation() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh GPS", tint = PrimaryBlue)
                        }
                    }
                }
            }
        }
    }
}
