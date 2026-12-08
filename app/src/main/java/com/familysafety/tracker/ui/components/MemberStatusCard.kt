package com.familysafety.tracker.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.ui.theme.AccentRed
import com.familysafety.tracker.ui.theme.BatteryGreen
import com.familysafety.tracker.ui.theme.ChipStill
import com.familysafety.tracker.ui.theme.PrimaryBlue
import com.familysafety.tracker.util.TimeFormatUtils
import java.util.Locale

@Composable
fun MemberStatusCard(
    member: FamilyMember,
    modifier: Modifier = Modifier,
    logCount: Int = 0,
    onViewLogs: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val statusColor = if (member.isOnline) BatteryGreen else ChipStill

    val statusText = if (member.lastUpdated <= 0L) {
        "Acquiring location..."
    } else {
        val clockTime = TimeFormatUtils.formatClockTime(member.lastUpdated)
        val relTime = TimeFormatUtils.formatRelativeTime(member.lastUpdated)
        when {
            member.isCurrentUser -> "Live • $clockTime ($relTime)"
            member.isOnline -> "Online • $clockTime ($relTime)"
            else -> "Last online: $clockTime ($relTime)"
        }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (member.isCurrentUser) {
                PrimaryBlue.copy(alpha = 0.08f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            // Top Row: Avatar, Name + Badge + Activity, Battery + Delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    Surface(
                        modifier = Modifier.size(46.dp),
                        shape = CircleShape,
                        color = if (member.isCurrentUser) {
                            PrimaryBlue.copy(alpha = 0.2f)
                        } else if (member.isOnline) {
                            BatteryGreen.copy(alpha = 0.15f)
                        } else {
                            ChipStill.copy(alpha = 0.15f)
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.AccountCircle,
                            contentDescription = member.name,
                            tint = if (member.isCurrentUser) PrimaryBlue else statusColor,
                            modifier = Modifier.padding(6.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .background(Color.White, CircleShape)
                            .padding(2.dp)
                            .background(statusColor, CircleShape)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = member.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        if (member.isCurrentUser) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = PrimaryBlue
                            ) {
                                Text(
                                    text = "YOU",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = statusColor.copy(alpha = 0.15f)
                            ) {
                                Text(
                                    text = if (member.isOnline) "Online" else "Offline",
                                    color = statusColor,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    ActivityChip(
                        activityType = member.activityType,
                        speedKmh = member.speedKmh
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(horizontalAlignment = Alignment.End) {
                    BatteryIndicator(
                        batteryLevel = member.batteryLevel,
                        isCharging = member.isCharging
                    )
                    if (onDelete != null && !member.isCurrentUser) {
                        Spacer(modifier = Modifier.height(4.dp))
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Disconnect Member",
                                tint = AccentRed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Bottom Section: Exact Coordinates + Time, followed by 24h Log & Google Maps Route actions
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = PrimaryBlue,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = String.format(Locale.US, "%.5f, %.5f", member.latitude, member.longitude),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onViewLogs != null) {
                        OutlinedButton(
                            onClick = onViewLogs,
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = "View 24h logs for ${member.name}",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "24h ($logCount)",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    Button(
                        onClick = {
                            openGoogleMapsRoute(
                                context = context,
                                latitude = member.latitude,
                                longitude = member.longitude,
                                memberName = member.name
                            )
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Directions,
                            contentDescription = "Route to ${member.name}",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Route",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

internal fun openGoogleMapsRoute(
    context: Context,
    latitude: Double,
    longitude: Double,
    memberName: String
) {
    val mapsUri = Uri.parse(
        "https://www.google.com/maps/dir/?api=1&destination=$latitude,$longitude"
    )
    val googleMapsIntent = Intent(Intent.ACTION_VIEW, mapsUri).apply {
        setPackage("com.google.android.apps.maps")
    }
    try {
        context.startActivity(googleMapsIntent)
    } catch (_: ActivityNotFoundException) {
        val fallbackIntent = Intent(Intent.ACTION_VIEW, mapsUri)
        try {
            context.startActivity(Intent.createChooser(fallbackIntent, "Route to $memberName"))
        } catch (_: Exception) {
            Toast.makeText(context, "No maps or browser app found", Toast.LENGTH_SHORT).show()
        }
    } catch (_: Exception) {
        val fallbackIntent = Intent(Intent.ACTION_VIEW, mapsUri)
        runCatching {
            context.startActivity(Intent.createChooser(fallbackIntent, "Route to $memberName"))
        }.onFailure {
            Toast.makeText(context, "Unable to open route", Toast.LENGTH_SHORT).show()
        }
    }
}
