package com.example.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.audio.TranslationPhase
import com.example.audio.TranslationState
import com.example.ui.components.VoiceLanguageCard
import com.example.ui.theme.MegaphoneTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceLanguageCardRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `same language displays direct mic mode badge`() {
        composeTestRule.setContent {
            MegaphoneTheme(darkTheme = true) {
                VoiceLanguageCard(
                    translationState = TranslationState(
                        inputLanguageCode = "en-US",
                        outputLanguageCode = "en-US"
                    ),
                    isBroadcasting = false,
                    isMuted = false,
                    onSelectInputLanguage = {},
                    onSelectOutputLanguage = {},
                    onSwapLanguages = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Direct Mic").assertIsDisplayed()
        composeTestRule.onNodeWithTag("swap_languages_button").assertIsDisplayed()
    }

    @Test
    fun `different languages show transcript and trigger swap and picker selection`() {
        var swapped = false
        var selectedInput: String? = null

        composeTestRule.setContent {
            MegaphoneTheme(darkTheme = true) {
                VoiceLanguageCard(
                    translationState = TranslationState(
                        inputLanguageCode = "en-US",
                        outputLanguageCode = "es-ES",
                        phase = TranslationPhase.SPEAKING,
                        lastHeardText = "Good morning",
                        lastTranslatedText = "Buenos días"
                    ),
                    isBroadcasting = true,
                    isMuted = false,
                    onSelectInputLanguage = { selectedInput = it },
                    onSelectOutputLanguage = {},
                    onSwapLanguages = { swapped = true }
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("translation_transcript_box").assertIsDisplayed()
        composeTestRule.onNodeWithText("Good morning").assertIsDisplayed()
        composeTestRule.onNodeWithText("Buenos días").assertIsDisplayed()

        composeTestRule.onNodeWithTag("swap_languages_button").performClick()
        composeTestRule.waitForIdle()
        assertTrue(swapped)

        composeTestRule.onNodeWithTag("input_language_selector").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("language_option_fr-FR").performClick()
        composeTestRule.waitForIdle()
        assertEquals("fr-FR", selectedInput)
    }

    @Test
    fun `connecting phase displays connecting badge for simultaneous live session`() {
        composeTestRule.setContent {
            MegaphoneTheme(darkTheme = true) {
                VoiceLanguageCard(
                    translationState = TranslationState(
                        inputLanguageCode = "en-US",
                        outputLanguageCode = "es-ES",
                        phase = TranslationPhase.CONNECTING
                    ),
                    isBroadcasting = true,
                    isMuted = false,
                    onSelectInputLanguage = {},
                    onSelectOutputLanguage = {},
                    onSwapLanguages = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }
}
