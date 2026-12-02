// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.preferences.reviewer.ViewerAction
import com.ichi2.anki.settings.Prefs
import com.ichi2.anki.ui.windows.reviewer.BackgroundListening.Command
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How the study screen handles the [Command]s of [BackgroundListeningService]:
 * media buttons, the actions of its notification, and calls.
 */
@RunWith(AndroidJUnit4::class)
class BackgroundListeningCommandsTest : RobolectricTest() {
    private val viewModelStore = ViewModelStore()

    override fun getCollectionStorageMode() = CollectionStorageMode.IN_MEMORY_WITH_MEDIA

    @After
    fun clearViewModels() {
        viewModelStore.clear()
        BackgroundListening.isPaused.value = false
        BackgroundListening.nowPlaying.value = null
    }

    @Test
    fun `now playing is the sort field of the card, the studied deck and the number of cards to study`() =
        runTest {
            Prefs.continueAutoAdvanceInBackground = true
            startReviewer(noteCount = 3)

            assertEquals(
                BackgroundListening.NowPlaying(title = "front 0", deckName = "Default", trackNumber = 1, trackCount = 3),
                BackgroundListening.nowPlaying.value,
            )
        }

    @Test
    fun `now playing follows the cards`() =
        runTest {
            Prefs.continueAutoAdvanceInBackground = true
            startReviewer(noteCount = 3)

            // shows the answer: still the same card
            send(Command.NEXT)
            assertEquals(1, BackgroundListening.nowPlaying.value?.trackNumber)
            // buries the card
            send(Command.NEXT)

            assertEquals(
                BackgroundListening.NowPlaying(title = "front 1", deckName = "Default", trackNumber = 2, trackCount = 2),
                BackgroundListening.nowPlaying.value,
            )
        }

    @Test
    fun `now playing is the name of the filtered deck that is studied`() =
        runTest {
            Prefs.continueAutoAdvanceInBackground = true
            val homeDeckId = addDeck("Language::Russian")
            addNoteToDeck(homeDeckId)
            addDynamicDeck("Exercise::Russian", search = "\"deck:Language::Russian\"")
            startReviewer(noteCount = 0)

            assertEquals("Exercise::Russian", BackgroundListening.nowPlaying.value?.deckName)
        }

    @Test
    fun `now playing is only set while background listening is active`() =
        runTest {
            Prefs.continueAutoAdvanceInBackground = true
            val viewModel = startReviewer(enableAutoAdvance = false)
            assertNull(BackgroundListening.nowPlaying.value)

            viewModel.executeAction(ViewerAction.TOGGLE_AUTO_ADVANCE)
            runCurrent()
            assertEquals("front 0", BackgroundListening.nowPlaying.value?.title)

            viewModel.executeAction(ViewerAction.TOGGLE_AUTO_ADVANCE)
            runCurrent()
            assertNull(BackgroundListening.nowPlaying.value)
        }

    @Test
    fun `now playing is not set if the setting is disabled`() =
        runTest {
            Prefs.continueAutoAdvanceInBackground = false
            startReviewer()

            assertNull(BackgroundListening.nowPlaying.value)
        }

    @Test
    fun `title is the text of the field, without HTML and sound tags`() {
        assertEquals("слово", ReviewerViewModel.fieldAsPlainText("<b>слово</b>[sound:слово.mp3]"))
        assertEquals("доброе утро", ReviewerViewModel.fieldAsPlainText("<div>доброе</div><div>утро</div>&nbsp;"))
        assertEquals("a & b", ReviewerViewModel.fieldAsPlainText("[sound:a.mp3] a &amp; b <img src=\"x.png\">"))
        assertEquals("", ReviewerViewModel.fieldAsPlainText("[sound:a.mp3]"))
    }

    @Test
    fun `pausing holds the countdown and silences the card, with auto advance still on`() =
        runTest {
            val viewModel = startReviewer()
            val pausedHtmlMedia = awaitEval(viewModel) { it == ReviewerViewModel.PAUSE_HTML_MEDIA_JS }

            send(Command.PAUSE)

            assertTrue(BackgroundListening.isPaused.value)
            assertTrue(pausedHtmlMedia.isCompleted)
            assertTrue(viewModel.isAutoAdvanceEnabledFlow.value)
            advance(60.seconds)
            assertFalse(viewModel.showingAnswer.value)
        }

    @Test
    fun `resuming shows the question again and restarts its countdown`() =
        runTest {
            val viewModel = startReviewer()
            advance(3.seconds)
            send(Command.PAUSE)
            advance(60.seconds)
            val shownAgain = awaitEval(viewModel) { it.startsWith("_showQuestion(") }

            send(Command.RESUME)

            assertFalse(BackgroundListening.isPaused.value)
            assertTrue(shownAgain.isCompleted)
            advance(4.seconds)
            assertFalse(viewModel.showingAnswer.value, "the whole countdown runs again")
            advance(2.seconds)
            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `resuming shows the answer again and restarts its countdown`() =
        runTest {
            val viewModel = startReviewer(secondsToShowQuestion = 0.0, secondsToShowAnswer = 5.0, noteCount = 2)
            val cardId = viewModel.currentCard.await().id
            showAnswer(viewModel)
            send(Command.PAUSE)
            advance(60.seconds)
            assertEquals(cardId, viewModel.currentCard.await().id)
            val shownAgain = awaitEval(viewModel) { it.startsWith("_showAnswer(") }

            send(Command.RESUME)

            assertTrue(shownAgain.isCompleted)
            assertTrue(viewModel.showingAnswer.value)
            advance(4.seconds)
            assertEquals(cardId, viewModel.currentCard.await().id)
            advance(2.seconds)
            assertNotEquals(cardId, viewModel.currentCard.await().id, "the answer action ran")
        }

    @Test
    fun `resuming without a pause does nothing`() =
        runTest {
            val viewModel = startReviewer()
            val shownAgain = awaitEval(viewModel) { it.startsWith("_showQuestion(") }

            send(Command.RESUME)

            assertFalse(shownAgain.isCompleted)
            shownAgain.cancel()
        }

    @Test
    fun `a call pauses and it resumes when the call ends`() =
        runTest {
            val viewModel = startReviewer()

            send(Command.INTERRUPTION_BEGAN)
            assertTrue(BackgroundListening.isPaused.value)
            advance(60.seconds)
            assertFalse(viewModel.showingAnswer.value)

            send(Command.INTERRUPTION_ENDED)
            assertFalse(BackgroundListening.isPaused.value)
            advance(6.seconds)
            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `a pause by the user does not end with a call`() =
        runTest {
            val viewModel = startReviewer()

            send(Command.PAUSE)
            send(Command.INTERRUPTION_BEGAN)
            send(Command.INTERRUPTION_ENDED)

            assertTrue(BackgroundListening.isPaused.value)
            advance(60.seconds)
            assertFalse(viewModel.showingAnswer.value)
        }

    @Test
    fun `pausing during a call keeps it paused after the call`() =
        runTest {
            startReviewer()

            send(Command.INTERRUPTION_BEGAN)
            send(Command.PAUSE)
            send(Command.INTERRUPTION_ENDED)

            assertTrue(BackgroundListening.isPaused.value)
        }

    @Test
    fun `the end of a call does not resume if nothing was paused by it`() =
        runTest {
            val viewModel = startReviewer()
            val shownAgain = awaitEval(viewModel) { it.startsWith("_showQuestion(") }

            send(Command.INTERRUPTION_ENDED)

            assertFalse(shownAgain.isCompleted)
            shownAgain.cancel()
        }

    @Test
    fun `next shows the answer from the question`() =
        runTest {
            val viewModel = startReviewer()

            send(Command.NEXT)

            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `next runs the answer action from the answer, once`() =
        runTest {
            val viewModel = startReviewer(secondsToShowQuestion = 0.0, secondsToShowAnswer = 5.0, noteCount = 3)
            val firstCardId = viewModel.currentCard.await().id
            showAnswer(viewModel)
            advance(3.seconds)

            send(Command.NEXT)

            val secondCardId = viewModel.currentCard.await().id
            assertNotEquals(firstCardId, secondCardId)
            assertFalse(viewModel.showingAnswer.value)
            // the countdown that was running didn't answer the second card
            advance(60.seconds)
            assertEquals(secondCardId, viewModel.currentCard.await().id)
        }

    @Test
    fun `next silences the media of the current side and ends a pause`() =
        runTest {
            val viewModel = startReviewer()
            send(Command.PAUSE)
            val pausedHtmlMedia = awaitEval(viewModel) { it == ReviewerViewModel.PAUSE_HTML_MEDIA_JS }

            send(Command.NEXT)

            assertTrue(pausedHtmlMedia.isCompleted)
            assertFalse(BackgroundListening.isPaused.value)
            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `previous plays the card again from its question`() =
        runTest {
            val viewModel = startReviewer(noteCount = 2)
            val cardId = viewModel.currentCard.await().id
            showAnswer(viewModel)
            val shownAgain = awaitEval(viewModel) { it.startsWith("_showQuestion(") }

            send(Command.PREVIOUS)

            assertTrue(shownAgain.isCompleted)
            assertFalse(viewModel.showingAnswer.value)
            assertEquals(cardId, viewModel.currentCard.await().id)
            // and auto advance continues from the question
            advance(6.seconds)
            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `stop turns off auto advance and ends a pause`() =
        runTest {
            val viewModel = startReviewer()
            send(Command.PAUSE)

            send(Command.STOP)

            assertFalse(viewModel.isAutoAdvanceEnabledFlow.value)
            assertFalse(BackgroundListening.isPaused.value)
            advance(60.seconds)
            assertFalse(viewModel.showingAnswer.value)
        }

    @Test
    fun `turning off auto advance ends a pause, and turning it on again starts the countdown`() =
        runTest {
            val viewModel = startReviewer()
            send(Command.PAUSE)

            viewModel.executeAction(ViewerAction.TOGGLE_AUTO_ADVANCE)
            runCurrent()
            assertFalse(viewModel.isAutoAdvanceEnabledFlow.value)
            assertFalse(BackgroundListening.isPaused.value)

            viewModel.executeAction(ViewerAction.TOGGLE_AUTO_ADVANCE)
            runCurrent()
            assertTrue(viewModel.isAutoAdvanceEnabledFlow.value)
            advance(6.seconds)
            assertTrue(viewModel.showingAnswer.value)
        }

    @Test
    fun `commands are ignored while auto advance is off`() =
        runTest {
            val viewModel = startReviewer(enableAutoAdvance = false)

            send(Command.PAUSE)
            assertFalse(BackgroundListening.isPaused.value)
            send(Command.NEXT)
            assertFalse(viewModel.showingAnswer.value)
        }

    /**
     * Opens the study screen with auto advance on. Autoplay and 'Wait for audio' are disabled,
     * so the countdown doesn't depend on sound tags, which are played from another thread.
     */
    private fun TestScope.startReviewer(
        secondsToShowQuestion: Double = 5.0,
        secondsToShowAnswer: Double = 0.0,
        noteCount: Int = 1,
        enableAutoAdvance: Boolean = true,
    ): ReviewerViewModel {
        updateDeckConfig(col.decks.selected()) {
            this.secondsToShowQuestion = secondsToShowQuestion
            this.secondsToShowAnswer = secondsToShowAnswer
            autoplay = false
            jsonObject.put("waitForAudio", false)
        }
        repeat(noteCount) { addBasicNote("front $it", "back $it") }
        val viewModel = ReviewerViewModel(SavedStateHandle()).also { viewModelStore.put("reviewer", it) }
        viewModel.onPageFinished(false)
        runCurrent()
        assertFalse(viewModel.showingAnswer.value)
        if (enableAutoAdvance) {
            viewModel.executeAction(ViewerAction.TOGGLE_AUTO_ADVANCE)
            runCurrent()
            assertTrue(viewModel.isAutoAdvanceEnabledFlow.value)
        }
        return viewModel
    }

    private fun TestScope.send(command: Command) {
        BackgroundListening.send(command)
        runCurrent()
    }

    private fun TestScope.showAnswer(viewModel: ReviewerViewModel) {
        viewModel.executeAction(ViewerAction.SHOW_ANSWER)
        runCurrent()
        assertTrue(viewModel.showingAnswer.value)
    }

    private fun TestScope.advance(duration: Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    /** @return a [Deferred] that completes with the next JavaScript sent to the page which matches [predicate] */
    private fun TestScope.awaitEval(
        viewModel: ReviewerViewModel,
        predicate: (String) -> Boolean,
    ): Deferred<String> = async { viewModel.eval.first(predicate) }.also { runCurrent() }
}
