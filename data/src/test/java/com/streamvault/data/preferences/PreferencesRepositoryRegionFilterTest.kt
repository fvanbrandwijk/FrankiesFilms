package com.streamvault.data.preferences

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PreferencesRepositoryRegionFilterTest {
    @Test fun `NL defaults and independent worldwide selections are persisted`() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        context.preferencesDataStoreFile("user_preferences").delete()
        fun repository() = PreferencesRepository(context, mock(), mock(), mock(), mock())
        val first = repository()
        assertThat(first.activeMoviesCategoryFilter.first()).isEqualTo("NL")
        assertThat(first.activeSeriesCategoryFilter.first()).isEqualTo("NL")
        assertThat(first.activeLiveTvCategoryFilter.first()).isEqualTo("NL")
        first.setActiveMoviesCategoryFilter(null)
        first.setActiveSeriesCategoryFilter(null)
        first.setActiveLiveTvCategoryFilter(null)
        val reopened = first
        assertThat(context.preferencesDataStoreFile("user_preferences").exists()).isTrue()
        assertThat(reopened.activeMoviesCategoryFilter.first()).isEmpty()
        assertThat(reopened.activeSeriesCategoryFilter.first()).isEmpty()
        assertThat(reopened.activeLiveTvCategoryFilter.first()).isEmpty()
        reopened.setActiveSeriesCategoryFilter("NL")
        assertThat(first.activeSeriesCategoryFilter.first()).isEqualTo("NL")
        assertThat(first.activeMoviesCategoryFilter.first()).isEmpty()
        assertThat(first.activeLiveTvCategoryFilter.first()).isEmpty()
    }
}
