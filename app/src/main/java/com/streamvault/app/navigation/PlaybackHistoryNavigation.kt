package com.streamvault.app.navigation

import com.streamvault.core.navigation.AppDestination
import com.streamvault.core.navigation.PlayerNavigationRequest
import com.streamvault.domain.model.PlaybackHistory
import com.streamvault.domain.model.ContentType
import com.streamvault.domain.model.IMPORTED_LOCAL_PLAYBACK_ID

internal fun PlaybackHistory.toPlayerNavigationRequest(
    returnDestination: AppDestination? = null
): PlayerNavigationRequest = playerNavigationRequest(
    streamUrl = streamUrl,
    title = title,
    internalId = contentId,
    providerId = providerId.takeUnless { contentId == IMPORTED_LOCAL_PLAYBACK_ID && it == -1L },
    // Imported episodes are played as local files, just as in Downloads.
    contentType = if (contentId == IMPORTED_LOCAL_PLAYBACK_ID && providerId == -1L &&
        streamUrl.startsWith("content://")) ContentType.MOVIE.name else contentType.name,
    artworkUrl = posterUrl,
    returnDestination = returnDestination,
    seriesId = seriesId,
    seasonNumber = seasonNumber,
    episodeNumber = episodeNumber,
    remoteContentId = remoteContentId,
    remoteSeriesId = remoteSeriesId
)

