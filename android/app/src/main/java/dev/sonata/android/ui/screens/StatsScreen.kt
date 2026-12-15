/*
 * On-device Listening Statistics screen for Sonata Android.
 *
 * Displays private SQLite WAL playback insights across Week, Month, Year, and All Time
 * windows: total plays, listening minutes, unique tracks/artists, listening streak,
 * top artists/tracks/albums, and per-source breakdown (YTM, LOC, JFN, SUB, SMB, DAV, JIO).
 */
package dev.sonata.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import kotlin.math.roundToInt

@Composable
fun StatsScreen(
    window: AndroidStatsWindow,
    summary: AndroidStatsSummary?,
    loading: Boolean,
    appLanguage: AppLanguage,
    onSelectWindow: (AndroidStatsWindow) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val accent = sonataThemeAccent()
    val statusTop = rememberSafeTopInset()
    val eco = remember(appLanguage) { ecosystemStrings(appLanguage) }
    val pageBg = if (tokens.isDark) BasicPalette.DarkBackground else BasicPalette.LightBackground
    val cardBg = if (tokens.isDark) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
    val elevatedCardBg = if (tokens.isDark) Color(0xFF1A1A1E) else Color(0xFFF4F4F7)
    val dividerColor = if (tokens.isDark) BasicPalette.DarkOutline else BasicPalette.LightOutline
    val primaryText = if (tokens.isDark) Color.White else Color.Black
    val secondaryText = if (tokens.isDark) BasicPalette.DarkOnSurfaceVariant else BasicPalette.LightOnSurfaceVariant
    val activeSegmentBg = if (tokens.isBasic) primaryText else accent
    val activeSegmentText = if (tokens.isBasic) {
        if (tokens.isDark) Color.Black else Color.White
    } else {
        Color.White
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBg)
            .padding(top = statusTop)
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxSize(),
        ) {
            // Top App Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(cardBg)
                        .border(0.75.dp, dividerColor, CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = null,
                        tint = primaryText,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = eco.listeningStatsTitle,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = eco.listeningStatsSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(cardBg)
                        .border(0.75.dp, dividerColor, CircleShape)
                        .clickable(onClick = onRefresh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.History,
                        contentDescription = null,
                        tint = primaryText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Segmented Window Selector
            val windows = listOf(
                AndroidStatsWindow.WEEK to eco.statsWindowWeek,
                AndroidStatsWindow.MONTH to eco.statsWindowMonth,
                AndroidStatsWindow.YEAR to eco.statsWindowYear,
                AndroidStatsWindow.ALL_TIME to eco.statsWindowAllTime,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardBg)
                    .border(0.75.dp, dividerColor, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                windows.forEach { (w, label) ->
                    val selected = window == w
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) activeSegmentBg else Color.Transparent)
                            .clickable { onSelectWindow(w) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 12.sp,
                            ),
                            color = if (selected) activeSegmentText else secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (loading && summary == null) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = accent)
                }
            } else {
                val report = summary ?: AndroidStatsSummary(
                    totalPlays = 0uL,
                    totalMinutes = 0uL,
                    uniqueTracks = 0uL,
                    uniqueArtists = 0uL,
                    streakDays = 0uL,
                    topArtists = emptyList(),
                    topTracks = emptyList(),
                    topAlbums = emptyList(),
                    sourceBreakdown = emptyList(),
                )
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Hero Listening Summary Card
                    item(key = "stats_hero") {
                        val heroShape = RoundedCornerShape(22.dp)
                        val heroBrush = if (tokens.isDark) {
                            Brush.linearGradient(
                                listOf(
                                    Color(0xFF222228),
                                    Color(0xFF121216),
                                ),
                            )
                        } else {
                            Brush.linearGradient(
                                listOf(
                                    Color(0xFFFFFFFF),
                                    Color(0xFFEEEEF3),
                                ),
                            )
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(heroShape)
                                .background(heroBrush)
                                .border(0.85.dp, dividerColor, heroShape)
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = eco.statsTotalMinutes.uppercase(),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            letterSpacing = 1.0.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = secondaryText,
                                    )
                                    Text(
                                        text = eco.statsDurationMinutes(report.totalMinutes),
                                        style = MaterialTheme.typography.displaySmall.copy(
                                            fontSize = 36.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            letterSpacing = (-1.0).sp,
                                        ),
                                        color = primaryText,
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(accent.copy(alpha = if (tokens.isDark) 0.16f else 0.12f))
                                        .border(0.75.dp, accent.copy(alpha = 0.35f), CircleShape)
                                        .padding(horizontal = 11.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Sparkles,
                                        contentDescription = null,
                                        tint = accent,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = eco.statsStreakDays(report.streakDays.toInt()),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = primaryText,
                                    )
                                }
                            }

                            HorizontalDivider(thickness = 0.5.dp, color = dividerColor)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HeroStatPillar(
                                    icon = SonataIcons.Play,
                                    value = report.totalPlays.toString(),
                                    label = eco.statsTotalPlays,
                                    primaryText = primaryText,
                                    secondaryText = secondaryText,
                                    accent = accent,
                                    modifier = Modifier.weight(1f),
                                )
                                HeroStatPillar(
                                    icon = SonataIcons.MusicNote,
                                    value = report.uniqueTracks.toString(),
                                    label = eco.statsUniqueTracks,
                                    primaryText = primaryText,
                                    secondaryText = secondaryText,
                                    accent = accent,
                                    modifier = Modifier.weight(1f),
                                )
                                HeroStatPillar(
                                    icon = SonataIcons.Person,
                                    value = report.uniqueArtists.toString(),
                                    label = eco.statsUniqueArtists,
                                    primaryText = primaryText,
                                    secondaryText = secondaryText,
                                    accent = accent,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    if (report.totalPlays == 0uL &&
                        report.topArtists.isEmpty() &&
                        report.topTracks.isEmpty() &&
                        report.sourceBreakdown.isEmpty()
                    ) {
                        item(key = "stats_empty") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(elevatedCardBg)
                                    .border(0.75.dp, dividerColor, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 24.dp, vertical = 32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(accent.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Sparkles,
                                        contentDescription = null,
                                        tint = accent,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                Text(
                                    text = eco.statsEmptyTitle,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = primaryText,
                                    textAlign = TextAlign.Center,
                                )
                                Text(
                                    text = eco.statsEmptyBody,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = secondaryText,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }

                    if (report.sourceBreakdown.isNotEmpty()) {
                        item(key = "stats_sources") {
                            val totalSourcePlays = report.sourceBreakdown.sumOf { it.plays }.coerceAtLeast(1uL)
                            StatsSectionCard(
                                title = eco.statsSourceBreakdown,
                                icon = SonataIcons.Wifi,
                                cardBg = elevatedCardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                accent = accent,
                            ) {
                                report.sourceBreakdown.forEachIndexed { idx, src ->
                                    if (idx > 0) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor.copy(alpha = 0.6f))
                                    }
                                    val fraction = (src.plays.toFloat() / totalSourcePlays.toFloat()).coerceIn(0f, 1f)
                                    val pct = (fraction * 100f).roundToInt()
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .background(accent.copy(alpha = if (tokens.isDark) 0.16f else 0.12f))
                                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                                ) {
                                                    Text(
                                                        text = formatStatsSourceName(src.sourceTag, appLanguage),
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontWeight = FontWeight.Bold,
                                                            letterSpacing = 0.2.sp,
                                                        ),
                                                        color = accent,
                                                    )
                                                }
                                                Text(
                                                    text = "$pct%",
                                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                    color = primaryText,
                                                )
                                            }
                                            Text(
                                                text = "${src.plays} ${eco.statsPlaysShort} · ${eco.statsDurationMinutes(src.minutes)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = secondaryText,
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(CircleShape)
                                                .background(dividerColor.copy(alpha = 0.55f)),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(fraction.coerceAtLeast(0.03f))
                                                    .fillMaxHeight()
                                                    .clip(CircleShape)
                                                    .background(accent),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (report.topArtists.isNotEmpty()) {
                        item(key = "stats_artists") {
                            val topList = report.topArtists.take(10)
                            val maxPlays = topList.maxOfOrNull { it.plays }?.coerceAtLeast(1uL) ?: 1uL
                            StatsSectionCard(
                                title = eco.statsTopArtists,
                                icon = SonataIcons.Person,
                                cardBg = elevatedCardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                accent = accent,
                            ) {
                                topList.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor.copy(alpha = 0.55f))
                                    }
                                    StatsRankRow(
                                        rank = idx + 1,
                                        title = item.artist,
                                        subtitle = null,
                                        trailing = "${item.plays} · ${eco.statsDurationMinutes(item.minutes)}",
                                        fraction = (item.plays.toFloat() / maxPlays.toFloat()).coerceIn(0f, 1f),
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accent = accent,
                                        dividerColor = dividerColor,
                                        isDark = tokens.isDark,
                                    )
                                }
                            }
                        }
                    }

                    if (report.topTracks.isNotEmpty()) {
                        item(key = "stats_tracks") {
                            val topList = report.topTracks.take(10)
                            val maxPlays = topList.maxOfOrNull { it.plays }?.coerceAtLeast(1uL) ?: 1uL
                            StatsSectionCard(
                                title = eco.statsTopTracks,
                                icon = SonataIcons.MusicNote,
                                cardBg = elevatedCardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                accent = accent,
                            ) {
                                topList.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor.copy(alpha = 0.55f))
                                    }
                                    StatsRankRow(
                                        rank = idx + 1,
                                        title = item.title,
                                        subtitle = "${item.artist} · ${formatStatsSourceName(item.sourceTag, appLanguage)}",
                                        trailing = "${item.plays} · ${eco.statsDurationMinutes(item.minutes)}",
                                        fraction = (item.plays.toFloat() / maxPlays.toFloat()).coerceIn(0f, 1f),
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accent = accent,
                                        dividerColor = dividerColor,
                                        isDark = tokens.isDark,
                                    )
                                }
                            }
                        }
                    }

                    if (report.topAlbums.isNotEmpty()) {
                        item(key = "stats_albums") {
                            val topList = report.topAlbums.take(10)
                            val maxPlays = topList.maxOfOrNull { it.plays }?.coerceAtLeast(1uL) ?: 1uL
                            StatsSectionCard(
                                title = eco.statsTopAlbums,
                                icon = SonataIcons.TabLibrary,
                                cardBg = elevatedCardBg,
                                dividerColor = dividerColor,
                                primaryText = primaryText,
                                accent = accent,
                            ) {
                                topList.forEachIndexed { idx, item ->
                                    if (idx > 0) {
                                        HorizontalDivider(thickness = 0.5.dp, color = dividerColor.copy(alpha = 0.55f))
                                    }
                                    StatsRankRow(
                                        rank = idx + 1,
                                        title = item.album,
                                        subtitle = item.artist,
                                        trailing = "${item.plays} · ${eco.statsDurationMinutes(item.minutes)}",
                                        fraction = (item.plays.toFloat() / maxPlays.toFloat()).coerceIn(0f, 1f),
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        accent = accent,
                                        dividerColor = dividerColor,
                                        isDark = tokens.isDark,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "stats_privacy_footer") {
                        Text(
                            text = eco.statsPrivacyNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroStatPillar(
    icon: ImageVector,
    value: String,
    label: String,
    primaryText: Color,
    secondaryText: Color,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent.copy(alpha = 0.85f),
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                ),
                color = primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            color = secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StatsSectionCard(
    title: String,
    icon: ImageVector,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    accent: Color,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(cardBg)
            .border(0.75.dp, dividerColor, shape)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                ),
                color = primaryText,
            )
        }
        content()
    }
}

@Composable
private fun StatsRankRow(
    rank: Int,
    title: String,
    subtitle: String?,
    trailing: String,
    fraction: Float,
    primaryText: Color,
    secondaryText: Color,
    accent: Color,
    dividerColor: Color,
    isDark: Boolean,
) {
    val isTopThree = rank <= 3
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (isTopThree) {
                            if (isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f)
                        } else {
                            Color.Transparent
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "$rank",
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (isTopThree) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (isTopThree) primaryText else secondaryText,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = secondaryText,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 36.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(dividerColor.copy(alpha = 0.45f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceAtLeast(0.04f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(if (isTopThree) accent else secondaryText.copy(alpha = 0.45f)),
            )
        }
    }
}

private fun formatStatsSourceName(tag: String, appLanguage: AppLanguage): String {
    val resolvedLang = when (appLanguage) {
        AppLanguage.SYSTEM -> when (java.util.Locale.getDefault().language.lowercase(java.util.Locale.ROOT)) {
            "tr" -> AppLanguage.TURKISH
            "ru" -> AppLanguage.RUSSIAN
            else -> AppLanguage.ENGLISH
        }
        else -> appLanguage
    }
    return when (tag.trim().uppercase(java.util.Locale.ROOT)) {
        "DZR" -> "Deezer"
        "TDL" -> "Tidal"
        "QBZ" -> "Qobuz"
        "YTM" -> "YouTube Music"
        "SPF" -> "Spotify"
        "JFN" -> "Jellyfin"
        "SUB" -> "Subsonic"
        "SMB" -> "SMB"
        "DAV" -> "WebDAV"
        "JIO" -> "JioSaavn"
        "LOC" -> when (resolvedLang) {
            AppLanguage.TURKISH -> "Yerel"
            AppLanguage.RUSSIAN -> "Локальные"
            else -> "Local"
        }
        "EXT" -> when (resolvedLang) {
            AppLanguage.TURKISH -> "Eklenti"
            AppLanguage.RUSSIAN -> "Расширение"
            else -> "Extension"
        }
        else -> tag
    }
}
