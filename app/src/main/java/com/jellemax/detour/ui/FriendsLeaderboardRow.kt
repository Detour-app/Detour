package com.jellemax.detour.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Diversity3
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jellemax.detour.R
import com.jellemax.detour.data.FriendsStore
import com.jellemax.detour.presentation.LeaderboardRow
import com.jellemax.detour.presentation.friendsBoardStateFrom

/**
 * One leaderboard row: rank, initial avatar, name, trailing distance — all but
 * the rank number arriving pre-formatted on [row] from [friendsBoardStateFrom].
 * Named `Item` because [com.jellemax.detour.presentation.LeaderboardRow] — the
 * data this renders — already owns the plain name one package over.
 *
 * The leader (rank 1) and the signed-in rider's own row both draw a primary
 * outline on the avatar and a primary-tinted rank/distance; [LeaderboardRow.isMe]
 * additionally tints the whole row's background, so "you" stays easy to find
 * even when you're not in front.
 */
@Composable
internal fun LeaderboardRowItem(
    rank: Int,
    row: LeaderboardRow,
    busy: Boolean,
    /** Null for the signed-in rider's own row — you can't unfriend yourself. */
    onRemove: (() -> Unit)?,
    /** Null for the own row too — you can't be your own family. Toggles the
     *  mutual family tier by [LeaderboardRow.family]. */
    onFamily: (() -> Unit)?,
) {
    val highlight = row.isMe || rank == 1
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (row.isMe) {
                    Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.18f))
                } else Modifier
            )
            // Trailing remove button carries its own 48dp target; drop the end
            // inset to 4dp on those rows so the icon still lines up with the edge.
            .padding(
                start = 16.dp,
                end = if (onRemove != null) 4.dp else 16.dp,
                top = 12.dp,
                bottom = 12.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$rank",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = if (highlight) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(22.dp),
        )
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .then(
                    if (highlight) {
                        Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                    } else Modifier
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(row.avatarInitial, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f)) {
            Text(
                if (row.isMe) stringResource(R.string.friends_row_you, row.username) else row.username,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (row.isMe) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                row.statsLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Distance sits above the actions, not beside them: side by side they leave
        // the name column about one character wide on a 360dp phone (#1126).
        Column(horizontalAlignment = Alignment.End) {
            Text(
                row.distanceLabel,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                // Lines the text up with the edge of the icons' 48dp targets.
                modifier = Modifier.padding(end = if (onRemove != null) 12.dp else 0.dp),
            )
            Row {
                if (onFamily != null) {
                    FamilyButton(family = row.family, username = row.username, busy = busy, onClick = onFamily)
                }
                if (onRemove != null) {
                    IconButton(enabled = !busy, onClick = onRemove) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.friends_remove_named, row.username),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

/** The mutual-family toggle on a leaderboard row: one glyph whose label and tint tell the
 *  rider where the request stands, and whose tap moves it — mark, agree, cancel or drop, all
 *  decided by [toggleFamily] off the same [family] string. */
@Composable
private fun FamilyButton(family: String, username: String, busy: Boolean, onClick: () -> Unit) {
    val label = when (family) {
        "family" -> stringResource(R.string.friends_family_remove, username)
        "outgoing" -> stringResource(R.string.friends_family_cancel, username)
        "incoming" -> stringResource(R.string.friends_family_accept, username)
        else -> stringResource(R.string.friends_family_mark, username)
    }
    val tint = when (family) {
        "family" -> MaterialTheme.colorScheme.primary
        "outgoing", "incoming" -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(enabled = !busy, onClick = onClick) {
        Icon(Icons.Outlined.Diversity3, contentDescription = label, tint = tint)
    }
}

/** True when tapping family on [this] drops the tier (a removal, so no Retry). */
internal val LeaderboardRow.dropsFamily: Boolean get() = family == "family" || family == "outgoing"

/** Mutual family is a toggle from the row's current [LeaderboardRow.family]: an agreed or
 *  outgoing tier drops, anything else asks (which agrees when they already asked). */
internal suspend fun toggleFamily(row: LeaderboardRow) {
    if (row.dropsFamily) {
        FriendsStore.unmarkFamily(row.riderId)
    } else {
        FriendsStore.markFamily(row.riderId)
    }
}
