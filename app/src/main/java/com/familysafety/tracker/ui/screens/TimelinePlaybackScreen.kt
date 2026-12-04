package com.familysafety.tracker.ui.screens

import android.location.Location
import android.view.ViewGroup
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
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.familysafety.tracker.data.model.LocationPoint
import com.familysafety.tracker.data.repository.LocationRepository
import com.familysafety.tracker.ui.theme.PrimaryBlue
import com.familysafety.tracker.ui.theme.SecondaryTeal
import com.familysafety.tracker.util.TimeFormatUtils
import kotlinx.coroutines.delay
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.util.Calendar

private data class DetectedStop(
    val latitude: Double,
    val longitude: Double,
    val startTime: Long,
    val endTime: Long
) {
    val dwellMinutes: Long get() = ((endTime - startTime) / 60_000L).coerceAtLeast(1L)
}

@Composable
fun TimelinePlaybackScreen(
    repository: LocationRepository,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val familyMembers by repository.familyMembers.collectAsState()

    var selectedMemberId by remember { mutableStateOf("user_me") }
    var routePoints by remember { mutableStateOf<List<LocationPoint>>(emptyList()) }
    var sliderProgress by remember { mutableFloatStateOf(0f) }
    var isPlaying by remember { mutableStateOf(false) }
    var mapViewRef by remember { mutableStateOf<MapView?>(null) }

    val selectedMember = familyMembers.firstOrNull { it.id == selectedMemberId } ?: familyMembers.firstOrNull()

    // Query last 24 hours of real recorded route history for the selected member
    LaunchedEffect(selectedMemberId, familyMembers.size) {
        val now = System.currentTimeMillis()
        val startOfDay = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val points = repository.getRouteHistoryForMember(selectedMemberId, startOfDay, now)
        routePoints = points
        sliderProgress = 0f
        isPlaying = false
    }

    val stops = remember(routePoints) { detectStops(routePoints) }

    val currentIndex = if (routePoints.isNotEmpty()) {
        (sliderProgress * (routePoints.size - 1)).toInt().coerceIn(0, routePoints.size - 1)
    } else 0
    val activePoint = routePoints.getOrNull(currentIndex)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapViewRef?.onResume()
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

    LaunchedEffect(isPlaying, routePoints.size) {
        while (isPlaying && routePoints.size > 1) {
            delay(1000L)
            if (sliderProgress < 1f) {
                sliderProgress = (sliderProgress + (1f / (routePoints.size - 1))).coerceAtMost(1f)
            } else {
                isPlaying = false
            }
        }
    }

    LaunchedEffect(activePoint, mapViewRef) {
        if (activePoint != null) {
            mapViewRef?.controller?.animateTo(GeoPoint(activePoint.latitude, activePoint.longitude))
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Member selector chips
        if (familyMembers.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(familyMembers, key = { it.id }) { member ->
                    FilterChip(
                        selected = member.id == selectedMemberId,
                        onClick = { selectedMemberId = member.id },
                        label = {
                            Text(if (member.isCurrentUser) "Me (${member.name})" else member.name)
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = PrimaryBlue,
                            selectedLabelColor = Color.White
                        )
                    )
                }
            }
        }

        // OpenStreetMap Canvas
        Box(modifier = Modifier.weight(1f)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    MapView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        setTileSource(TileSourceFactory.MAPNIK)
                        setMultiTouchControls(true)
                        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                        controller.setZoom(15.0)
                        val startGeo = routePoints.firstOrNull()?.let { GeoPoint(it.latitude, it.longitude) }
                            ?: selectedMember?.let { GeoPoint(it.latitude, it.longitude) }
                            ?: GeoPoint(22.5726, 88.3639)
                        controller.setCenter(startGeo)
                        onResume()
                        mapViewRef = this
                    }
                },
                update = { mapView ->
                    mapViewRef = mapView
                    mapView.overlays.clear()

                    if (routePoints.size >= 2) {
                        val polyline = Polyline(mapView).apply {
                            setPoints(routePoints.map { GeoPoint(it.latitude, it.longitude) })
                            outlinePaint.color = android.graphics.Color.parseColor("#1976D2")
                            outlinePaint.strokeWidth = 11f
                        }
                        mapView.overlays.add(polyline)
                    }

                    if (routePoints.isNotEmpty()) {
                        val first = routePoints.first()
                        val last = routePoints.last()

                        mapView.overlays.add(Marker(mapView).apply {
                            position = GeoPoint(first.latitude, first.longitude)
                            title = "Start (${TimeFormatUtils.formatClockTime(first.timestamp)})"
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                        })

                        if (routePoints.size > 1) {
                            mapView.overlays.add(Marker(mapView).apply {
                                position = GeoPoint(last.latitude, last.longitude)
                                title = "Latest (${TimeFormatUtils.formatClockTime(last.timestamp)})"
                                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                            })
                        }

                        stops.forEach { stop ->
                            mapView.overlays.add(Marker(mapView).apply {
                                position = GeoPoint(stop.latitude, stop.longitude)
                                title = "Stop (${stop.dwellMinutes}m dwell)"
                                snippet = "${TimeFormatUtils.formatClockTime(stop.startTime)} - ${TimeFormatUtils.formatClockTime(stop.endTime)}"
                                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                            })
                        }

                        if (activePoint != null) {
                            mapView.overlays.add(Marker(mapView).apply {
                                position = GeoPoint(activePoint.latitude, activePoint.longitude)
                                title = "Playback (${TimeFormatUtils.formatClockTime(activePoint.timestamp)})"
                                snippet = "${activePoint.activityType.displayName} • ${(activePoint.speed * 3.6f).toInt()} km/h"
                                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                                showInfoWindow()
                            })
                        }
                    }

                    mapView.invalidate()
                }
            )

            if (routePoints.size < 2) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(16.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    shadowElevation = 4.dp
                ) {
                    Text(
                        text = if (routePoints.isEmpty()) {
                            "No route points recorded yet today for ${selectedMember?.name ?: "this member"}."
                        } else {
                            "1 point recorded today. Move around to record a full route!"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                }
            }
        }

        // Timeline Scrubber & Stats Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Today's Route (${routePoints.size} pts • ${stops.size} stops)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = activePoint?.activityType?.displayName ?: "No Data",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SecondaryTeal,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Speed, contentDescription = null, tint = PrimaryBlue, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        val kmh = activePoint?.let { (it.speed * 3.6f).toInt() } ?: 0
                        Text(text = "$kmh km/h", style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Timer, contentDescription = null, tint = PrimaryBlue, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        val timeText = activePoint?.let { TimeFormatUtils.formatClockTime(it.timestamp) } ?: "--:--"
                        Text(text = timeText, style = MaterialTheme.typography.bodyMedium)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Slider(
                    value = sliderProgress,
                    enabled = routePoints.size > 1,
                    onValueChange = {
                        sliderProgress = it
                        isPlaying = false
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = PrimaryBlue,
                        activeTrackColor = PrimaryBlue
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FloatingActionButton(
                        onClick = {
                            if (routePoints.size > 1) {
                                isPlaying = !isPlaying
                            }
                        },
                        containerColor = if (routePoints.size > 1) PrimaryBlue else Color.Gray,
                        contentColor = Color.White,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play"
                        )
                    }
                }
            }
        }
    }
}

private fun detectStops(points: List<LocationPoint>): List<DetectedStop> {
    if (points.size < 2) return emptyList()
    val stops = mutableListOf<DetectedStop>()
    var anchor = points.first()
    var lastInCluster = anchor

    for (i in 1 until points.size) {
        val current = points[i]
        val result = FloatArray(1)
        Location.distanceBetween(anchor.latitude, anchor.longitude, current.latitude, current.longitude, result)
        if (result[0] <= 35f) {
            lastInCluster = current
        } else {
            if (lastInCluster.timestamp - anchor.timestamp >= 180_000L) {
                stops.add(DetectedStop(anchor.latitude, anchor.longitude, anchor.timestamp, lastInCluster.timestamp))
            }
            anchor = current
            lastInCluster = current
        }
    }
    if (lastInCluster.timestamp - anchor.timestamp >= 180_000L) {
        stops.add(DetectedStop(anchor.latitude, anchor.longitude, anchor.timestamp, lastInCluster.timestamp))
    }
    return stops
}
