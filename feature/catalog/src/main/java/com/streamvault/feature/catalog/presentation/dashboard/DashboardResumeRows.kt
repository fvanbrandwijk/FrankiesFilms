package com.streamvault.feature.catalog.presentation.dashboard

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Tv
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.streamvault.core.ui.design.BrowseShapes
import com.streamvault.core.ui.design.LocalAppSpacing
import com.streamvault.core.ui.design.focusRingButtonBorder
import com.streamvault.core.ui.design.secondaryButtonColors
import com.streamvault.core.ui.interaction.TvButton
import com.streamvault.domain.model.AppHomeDashboardShelf
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING_MOVIES
import com.streamvault.domain.model.AppHomeDashboardShelf.CONTINUE_WATCHING_SERIES
import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.PlaybackHistory
import com.streamvault.feature.catalog.R
import com.streamvault.feature.catalog.presentation.components.ContinueWatchingMenuActions
import com.streamvault.feature.catalog.presentation.components.ContinueWatchingRow
import com.streamvault.feature.catalog.presentation.components.phone.CatalogPhoneMetrics
import com.streamvault.feature.catalog.presentation.components.phone.phoneInnerGutter

/** Keep the user's shelf order on All, including when both mixed and dedicated rows are enabled. */
internal class DashboardResumeRows(
    state: DashboardUiState,
    private val localEpisodes: List<PlaybackHistory>,
    ordered: List<AppHomeDashboardShelf>
) {
    private val mixed = CONTINUE_WATCHING in ordered
    private val scopedMovies = state.continueWatchingMovies
    private val movies = (scopedMovies + state.continueWatching.filter {
        it.contentType == ContentType.MOVIE || it.contentType == ContentType.VOD
    }).distinctBy { it.id }.sortedByDescending { it.lastWatchedAt }
    private val onlineSeries = state.continueWatchingSeriesItems.ifEmpty {
        state.continueWatching.filter { it.contentType == ContentType.SERIES || it.contentType == ContentType.SERIES_EPISODE }
    }
    private val series = (onlineSeries + localEpisodes).sortedByDescending { it.lastWatchedAt }

    // A film title does not tell us which language the viewer selected. Include the full resume
    // history above the Dutch catalog, including films with an original, non-Dutch title.
    val home = buildList {
        if (movies.isNotEmpty()) add(CONTINUE_WATCHING_MOVIES)
        if (series.isNotEmpty()) add(CONTINUE_WATCHING_SERIES)
    }
    private val localOnly = !mixed && CONTINUE_WATCHING_SERIES !in ordered
    val all = buildList {
        if (localOnly && localEpisodes.isNotEmpty()) add(CONTINUE_WATCHING_SERIES)
        for (shelf in ordered) {
            if (shelf == CONTINUE_WATCHING) addAll(home) else add(shelf)
        }
    }.distinct()

    fun items(shelf: AppHomeDashboardShelf, onHome: Boolean): List<PlaybackHistory> = when (shelf) {
        CONTINUE_WATCHING_MOVIES -> if (onHome || mixed) movies else scopedMovies
        CONTINUE_WATCHING_SERIES -> if (!onHome && localOnly) localEpisodes else series
        else -> emptyList()
    }
}

@Composable
internal fun DashboardResumeRow(
    shelf: AppHomeDashboardShelf,
    items: List<PlaybackHistory>,
    menu: ContinueWatchingMenuActions,
    onItemClick: (PlaybackHistory) -> Unit,
    phone: Boolean,
    focusModifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val movies = shelf == CONTINUE_WATCHING_MOVIES
    val title = stringResource(
        if (movies) R.string.dashboard_continue_watching_movies else R.string.dashboard_continue_watching_series
    )
    var expanded by rememberSaveable(shelf) { mutableStateOf(false) }
    val spacing = LocalAppSpacing.current
    val inset = if (phone) phoneInnerGutter() else spacing.md + spacing.xxs
    Column(Modifier.fillMaxWidth()) {
        TvButton(
            onClick = { expanded = !expanded },
            modifier = Modifier
                .padding(horizontal = inset, vertical = spacing.xs)
                .fillMaxWidth()
                .heightIn(min = CatalogPhoneMetrics.MinTouchTarget)
                .then(focusModifier)
                .semantics {
                    heading()
                    if (expanded) {
                        collapse {
                            expanded = false
                            true
                        }
                    } else {
                        expand {
                            expanded = true
                            true
                        }
                    }
                },
            colors = secondaryButtonColors(),
            border = focusRingButtonBorder(BrowseShapes.Control),
            shape = ButtonDefaults.shape(BrowseShapes.Control),
            scale = ButtonDefaults.scale(focusedScale = 1.01f),
            contentPadding = PaddingValues(horizontal = spacing.md, vertical = spacing.sm)
        ) {
            Icon(if (movies) Icons.Filled.Movie else Icons.Filled.Tv, contentDescription = null)
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = spacing.sm)
            )
            Text(
                text = items.size.toString(),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(end = spacing.xs)
            )
            Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, contentDescription = null)
        }
        if (expanded) {
            if (phone) {
                PhoneContinueWatchingShelf(items = items, onItemClick = onItemClick, menu = menu)
            } else {
                ContinueWatchingRow(items = items, onItemClick = onItemClick, menu = menu, showTitle = false)
            }
        }
    }
}
