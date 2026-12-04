package com.familysafety.tracker.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.ui.theme.AccentRed
import com.familysafety.tracker.ui.theme.BatteryGreen
import com.familysafety.tracker.ui.theme.ChipStill
import com.familysafety.tracker.ui.theme.PrimaryBlue
import com.familysafety.tracker.util.TimeFormatUtils

@Composable
fun MemberStatusCard(
    member: FamilyMember,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onDelete: (() -> Unit)? = null
) {
    val statusColor = if (member.isOnline) BatteryGreen else ChipStill

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() },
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar with Online/Offline indicator dot
            Box(contentAlignment = Alignment.BottomEnd) {
                Surface(
                    modifier = Modifier.size(48.dp),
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

            // Member Info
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

                Spacer(modifier = Modifier.height(4.dp))

                val clockTime = TimeFormatUtils.formatClockTime(member.lastUpdated)
                val relTime = TimeFormatUtils.formatRelativeTime(member.lastUpdated)
                val statusText = when {
                    member.isCurrentUser -> "Live • $clockTime ($relTime)"
                    member.isOnline -> "Online • $clockTime ($relTime)"
                    else -> "Last online: $clockTime ($relTime)"
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Battery telemetry & Delete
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
    }
}
