package com.streamvault.feature.catalog.presentation.dashboard

import com.google.common.truth.Truth.assertThat
import com.streamvault.domain.model.DownloadContentType
import com.streamvault.domain.model.DownloadItem
import com.streamvault.domain.model.DownloadStatus
import org.junit.Test

class LocalSeriesResumeTest {
    @Test
    fun `shows latest partially watched imported episode per series`() {
        val one = episode(1)
        val two = episode(2)
        val other = episode(3).copy(seriesName = "Other")
        val progress = mapOf(
            one.outputUri to LocalSeriesProgress(120_000, 1_800_000, 100),
            two.outputUri to LocalSeriesProgress(250_000, 1_800_000, 200),
            other.outputUri to LocalSeriesProgress(0, 1_800_000, 300)
        )
        val rows = buildLocalSeriesResume(listOf(one, two, other)) { progress.getValue(it) }
        assertThat(rows).hasSize(1)
        assertThat(rows.single().episodeNumber).isEqualTo(2)
        assertThat(rows.single().resumePositionMs).isEqualTo(250_000L)
        assertThat(rows.single().streamUrl).isEqualTo(two.outputUri)
    }

    @Test
    fun `completed latest episode does not resurrect an old episode`() {
        val one = episode(1)
        val two = episode(2)
        val rows = buildLocalSeriesResume(listOf(one, two)) {
            if (it == one.outputUri) LocalSeriesProgress(120_000, 1_800_000, 10)
            else LocalSeriesProgress(1_800_000, 1_800_000, 20)
        }
        assertThat(rows).isEmpty()
    }

    private fun episode(number: Int) = DownloadItem(
        id = "local-import:$number",
        providerId = -1L,
        contentType = DownloadContentType.SERIES_EPISODE,
        contentId = -2L,
        contentName = "Example S01E0$number",
        streamUrl = "content://example/$number",
        outputUri = "content://example/$number",
        status = DownloadStatus.COMPLETED,
        seriesName = "Example",
        seasonNumber = 1,
        episodeNumber = number
    )
}
