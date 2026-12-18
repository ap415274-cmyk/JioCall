package com.pp.jiocall

import android.content.Context
import android.os.Environment
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.sip.CallQuality
import com.pp.jiocall.sip.CallRecorder
import com.pp.jiocall.sip.CallSnapshot
import com.pp.jiocall.sip.CallState
import com.pp.jiocall.ui.CallScreen
import com.pp.jiocall.ui.RecentsScreen
import com.pp.jiocall.ui.theme.JioCallTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class RecordingAndRecentsInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val createdRecordings = mutableListOf<String>()

    @After
    fun cleanUpRecordings() {
        createdRecordings.forEach { path ->
            CallRecorder.deleteRecordingFile(context, path)
        }
        createdRecordings.clear()
    }

    private fun createRealWavRecording(
        remoteNumber: String = "+919876543210",
        remoteName: String = "Amit Sharma",
        outgoing: Boolean = true,
    ): String {
        val file = CallRecorder.createRecordingFile(
            context = context,
            remoteNumber = remoteNumber,
            remoteName = remoteName,
            outgoing = outgoing,
        )
        val recorder = CallRecorder(file, 16_000)
        assertTrue(recorder.start())
        val chunk = ShortArray(320) { i ->
            (3_000.0 * sin(2.0 * PI * 440.0 * i / 16_000.0)).roundToInt().toShort()
        }
        repeat(10) {
            recorder.writeRx(chunk)
            recorder.writeTx(ShortArray(320))
        }
        val stopped = recorder.stop()
        assertNotNull("Expected recorded WAV file to have audio data", stopped)
        val finalized = CallRecorder.finalizeRecordingFile(context, stopped)
        assertTrue("Finalized recording path must not be blank", finalized.isNotBlank())
        createdRecordings += finalized
        return finalized
    }

    @Test
    fun recordingSavesWithStandardNameAndCanBePlayedAndSharedInRecentsUi() {
        val recPath = createRealWavRecording()
        assertTrue(
            "Expected standard Music/JioCall path or content URI, got: $recPath",
            recPath.contains("${Environment.DIRECTORY_MUSIC}/JioCall") ||
                recPath.contains("Call recording Amit Sharma") ||
                recPath.startsWith("content://"),
        )
        assertTrue(CallRecorder.isRecordingAvailable(context, recPath))
        assertNotNull(CallRecorder.shareableUri(context, recPath))

        val displayTitle = CallRecorder.recordingDisplayName(context, recPath)
        assertTrue(
            "Expected standard date/time recording title, got: $displayTitle",
            displayTitle.startsWith("Call recording Amit Sharma (Outgoing) "),
        )

        val now = System.currentTimeMillis()
        val calls = listOf(
            CallLogEntry(
                id = "rec-call-1",
                number = "+919876543210",
                name = "Amit Sharma",
                accountTitle = "JioFiber",
                outgoing = true,
                missed = false,
                startedAt = now - 60_000L,
                durationSeconds = 24,
                recordingPath = recPath,
            ),
            CallLogEntry(
                id = "missed-call-2",
                number = "198",
                name = "Jio Care",
                accountTitle = "JioFiber",
                outgoing = false,
                missed = true,
                unread = true,
                startedAt = now - 120_000L,
                durationSeconds = 0,
                recordingPath = null,
            ),
        )

        composeRule.setContent {
            JioCallTheme(darkTheme = true, manageSystemBars = false) {
                RecentsScreen(
                    calls = calls,
                    onDial = {},
                    onClear = {},
                    isDark = true,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Recorded (1)").assertIsDisplayed()
        composeRule.onNodeWithText("Missed (1)").assertIsDisplayed()
        composeRule.onNodeWithText("Amit Sharma").assertIsDisplayed()
        composeRule.onNodeWithText("Recorded").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Play Recording").assertIsDisplayed()

        // Tap row to reveal expanded recording card & action tray
        composeRule.onNodeWithText("Amit Sharma").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Play latest recording").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share recording").assertIsDisplayed()
        composeRule.onNodeWithText("All recent (1)").assertIsDisplayed()

        // Start playback from Recents -> docked InlineRecordingPlayerBar opens cleanly
        composeRule.onNodeWithContentDescription("Play Recording").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Close player").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Close player").performClick()
        composeRule.waitForIdle()

        // Filter to Recorded tab -> recorded item stays visible, missed item hides
        composeRule.onNodeWithText("Recorded (1)").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Amit Sharma").assertIsDisplayed()

        // Delete recording cleanly removes it from disk / MediaStore
        CallRecorder.deleteRecordingFile(context, recPath)
        assertFalse(CallRecorder.isRecordingAvailable(context, recPath))
    }

    @Test
    fun savedContactCallScreenFitsCompactViewportWithoutClipping() {
        var maxPx = 0f
        composeRule.setContent {
            maxPx = with(LocalDensity.current) { 699.dp.toPx() }
            JioCallTheme(darkTheme = true, manageSystemBars = false) {
                Box(modifier = Modifier.size(width = 360.dp, height = 699.dp)) {
                    CallScreen(
                        call = CallSnapshot(
                            callId = "saved-199",
                            accountId = 1L,
                            accountTitle = "JioFiber",
                            outgoing = true,
                            number = "199",
                            name = "Jio Customer Care",
                            state = CallState.ACTIVE,
                            muted = false,
                            onHold = false,
                            startedAt = System.currentTimeMillis() - 8_000L,
                            error = null,
                            quality = CallQuality(
                                codec = "AMR",
                                clockRate = 8000,
                                isHdVoice = false,
                                mos = 4.1f,
                                packetsRx = 0L,
                                packetsTx = 400L,
                                lossPercent = 0f,
                            ),
                        ),
                        speakerOn = false,
                        onAnswer = {},
                        onHangup = {},
                        onMute = {},
                        onHold = {},
                        onSpeaker = {},
                        onDtmf = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Jio Customer Care").assertIsDisplayed()
        composeRule.onNodeWithText("199").assertIsDisplayed()
        composeRule.onNodeWithText("No remote audio").assertIsDisplayed()
        composeRule.onNodeWithText("Turn on video").assertIsDisplayed()
        val endBounds = composeRule.onNodeWithContentDescription("End Call")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val endBottomPx = with(composeRule.density) { endBounds.bottom.toPx() }
        val videoBounds = composeRule.onNodeWithText("Turn on video").getUnclippedBoundsInRoot()
        val muteBounds = composeRule.onNodeWithContentDescription("Mute").getUnclippedBoundsInRoot()
        assertTrue(
            "End Call button clipped/overflowed compact viewport ($endBottomPx > $maxPx)",
            endBottomPx <= maxPx + 1f,
        )
        assertTrue(
            "Turn on video pill overlapped control panel (${videoBounds.bottom} > ${muteBounds.top})",
            videoBounds.bottom <= muteBounds.top,
        )
    }
}
