// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.session

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lodestone.companion.AppViewModel
import dev.lodestone.companion.data.AppPrefs
import dev.lodestone.companion.guide.ShortwaveGuideUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Real [AppViewModel] test for the guide's CSV import: a read that failed is reported as a failure,
 * not as an empty file. The picker turns a dead document into this path instead of handing `""` to
 * [AppViewModel.importGuideCsv].
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppViewModelGuideImportTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private fun createModel(): AppViewModel {
        lateinit var model: AppViewModel
        activity.scenario.onActivity { owner ->
            AppPrefs(owner.application).dailyCheck = false
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AppViewModel(owner.application) as T
            }
            model = ViewModelProvider(owner, factory)[AppViewModel::class.java]
        }
        return model
    }

    private fun awaitGuide(model: AppViewModel, what: String, predicate: (ShortwaveGuideUi) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate(model.ui.value.guide)) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("timed out waiting for $what", predicate(model.ui.value.guide))
    }

    @Test fun a_failed_guide_read_is_reported_as_a_failure_not_an_empty_file() {
        val model = createModel()
        model.guideImportFailed("locked.csv")
        awaitGuide(model, "the read failure") { guide ->
            guide.fileName == "locked.csv" && guide.problems.any { it.contains("could not be read") }
        }
        assertTrue(model.ui.value.guide.userRows.isEmpty())
    }

    @Test fun an_empty_guide_file_still_says_the_file_is_empty() {
        val model = createModel()
        model.importGuideCsv("empty.csv", "")
        awaitGuide(model, "the empty file") { guide ->
            guide.fileName == "empty.csv" && guide.problems.any { it.contains("empty") }
        }
    }
}
