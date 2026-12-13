package com.abdullah.visionbridge.companion

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.R
import com.abdullah.visionbridge.domain.model.CaptureState
import com.abdullah.visionbridge.ui.MainScreen
import com.abdullah.visionbridge.ui.MainUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SightCompanionScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun startAndStopExposeSingleLabelledActionsToAccessibility() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val start = context.getString(R.string.companion_start)
        val stop = context.getString(R.string.companion_stop)
        val state = mutableStateOf(MainUiState())
        var starts = 0
        var stops = 0
        compose.setContent {
            MainScreen(
                state = state.value,
                onModeChange = {}, onOpenSettings = {}, onStartCapture = {},
                onStartCompanion = {
                    starts++
                    state.value = state.value.copy(capture = CaptureState(isRunning = true, companionActive = true))
                },
                onRepeatReading = {},
                onStopCapture = {
                    stops++
                    state.value = state.value.copy(capture = CaptureState())
                },
                onMessageConsumed = {},
            )
        }
        compose.onNodeWithText(start).performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithText(start).assertDoesNotExist()
        compose.onNodeWithContentDescription(stop).performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithText(start).assertExists()
        compose.runOnIdle { assertEquals(1, starts); assertEquals(1, stops) }
    }
}
