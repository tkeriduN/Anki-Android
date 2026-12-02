// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import anki.collection.OpChanges
import anki.frontend.SetSchedulingStatesRequest
import anki.scheduler.CardAnswer.Rating
import com.ichi2.anki.AbstractFlashcardViewer
import com.ichi2.anki.AbstractFlashcardViewer.Companion.RESULT_NO_MORE_CARDS
import com.ichi2.anki.CollectionManager.TR
import com.ichi2.anki.CollectionManager.withCol
import com.ichi2.anki.Flag
import com.ichi2.anki.R
import com.ichi2.anki.Reviewer
import com.ichi2.anki.asyncIO
import com.ichi2.anki.backend.stripHTML
import com.ichi2.anki.cardviewer.SingleCardSide
import com.ichi2.anki.cardviewer.appendNoSuggestAttributes
import com.ichi2.anki.common.android.appContext
import com.ichi2.anki.common.annotations.NeedsTest
import com.ichi2.anki.common.coroutines.applicationScope
import com.ichi2.anki.common.destinations.BrowserDestination
import com.ichi2.anki.common.destinations.CardInfoDestination
import com.ichi2.anki.common.destinations.CardInfoDestination.EntryPoint
import com.ichi2.anki.common.destinations.DeckOptionsDestination
import com.ichi2.anki.common.destinations.DeckOptionsEntry
import com.ichi2.anki.common.destinations.NoteEditorDestination
import com.ichi2.anki.common.destinations.StatisticsDestination
import com.ichi2.anki.jsapi.legacy.LegacyJsApiBridge
import com.ichi2.anki.launchCatchingIO
import com.ichi2.anki.libanki.Card
import com.ichi2.anki.libanki.CardId
import com.ichi2.anki.libanki.Collection
import com.ichi2.anki.libanki.DeckId
import com.ichi2.anki.libanki.NoteId
import com.ichi2.anki.libanki.redoLabel
import com.ichi2.anki.libanki.sched.CurrentQueueState
import com.ichi2.anki.libanki.undoLabel
import com.ichi2.anki.observability.ChangeManager
import com.ichi2.anki.observability.undoableOp
import com.ichi2.anki.pages.PostRequestUri
import com.ichi2.anki.preferences.reviewer.ViewerAction
import com.ichi2.anki.previewer.CardViewerViewModel
import com.ichi2.anki.previewer.TypeAnswer
import com.ichi2.anki.previewer.typeAnsRe
import com.ichi2.anki.reviewer.BindingProcessor
import com.ichi2.anki.reviewer.CardSide
import com.ichi2.anki.reviewer.ReviewerBinding
import com.ichi2.anki.servicelayer.MARKED_TAG
import com.ichi2.anki.servicelayer.NoteService
import com.ichi2.anki.servicelayer.isBuryNoteAvailable
import com.ichi2.anki.servicelayer.isSuspendNoteAvailable
import com.ichi2.anki.tryRedo
import com.ichi2.anki.tryUndo
import com.ichi2.anki.ui.windows.reviewer.autoadvance.AnswerAction
import com.ichi2.anki.ui.windows.reviewer.autoadvance.AutoAdvance
import com.ichi2.anki.ui.windows.reviewer.autoadvance.AutoAdvanceAction
import com.ichi2.anki.ui.windows.reviewer.autoadvance.QuestionAction
import com.ichi2.anki.utils.ext.answerCard
import com.ichi2.anki.utils.ext.cardStatsNoCardClean
import com.ichi2.anki.utils.ext.flag
import com.ichi2.anki.utils.ext.getLongOrNull
import com.ichi2.anki.utils.ext.setUserFlagForCards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.intellij.lang.annotations.Language
import org.json.JSONObject
import timber.log.Timber
import kotlin.time.Duration.Companion.seconds
import com.ichi2.anki.common.destinations.Destination as NavigateDestination

class ReviewerViewModel(
    savedStateHandle: SavedStateHandle,
) : CardViewerViewModel(savedStateHandle),
    ChangeManager.Subscriber,
    BindingProcessor<ReviewerBinding, ViewerAction>,
    AutoAdvance.ActionListener {
    private var queueState: Deferred<CurrentQueueState?> =
        asyncIO {
            withCol { sched.currentQueueState() }
        }
    override var currentCard =
        asyncIO {
            queueState.await()?.topCard
                ?: Card(anki.cards.Card.getDefaultInstance())
        }
    private val repository = StudyScreenRepository()
    private var isInputFocused = false
    val finishResultFlow = MutableSharedFlow<Int>()
    val isMarkedFlow = MutableStateFlow(false)
    val flagFlow = MutableStateFlow(Flag.NONE)
    val actionFeedbackFlow = MutableSharedFlow<String>()
    val canBuryNoteFlow = MutableStateFlow(true)
    val canSuspendNoteFlow = MutableStateFlow(true)
    val undoLabelFlow = MutableStateFlow<String?>(null)
    val redoLabelFlow = MutableStateFlow<String?>(null)
    val countsFlow = savedStateHandle.getMutableStateFlow(KEY_COUNTS, StudyCounts())
    val typeAnswerFlow = MutableStateFlow<TypeAnswer?>(null)
    val onTypedAnswerResultFlow = MutableSharedFlow<CompletableDeferred<String>>()
    val onCardUpdatedFlow = MutableSharedFlow<Unit>()
    val navigateFlow = MutableSharedFlow<NavigateDestination>()
    val editNoteTagsFlow = MutableSharedFlow<NoteId>()
    val setDueDateFlow = MutableSharedFlow<CardId>()
    val resetProgressFlow = MutableSharedFlow<Unit>()
    val answerFeedbackFlow = MutableSharedFlow<Rating>()
    val voiceRecorderEnabledFlow = MutableStateFlow(repository.isRecordVoiceEnabled)
    val whiteboardEnabledFlow = MutableStateFlow(repository.isWhiteboardEnabled)
    val replayVoiceFlow = MutableSharedFlow<Unit>()
    val gestureFlow = MutableSharedFlow<RawGesture>()
    val timeBoxReachedFlow = MutableSharedFlow<Collection.TimeboxReached>()
    val pageUpFlow = MutableSharedFlow<Unit>()
    val pageDownFlow = MutableSharedFlow<Unit>()
    val statesMutationEvalFlow = MutableSharedFlow<String>()

    val legacyJsApi = LegacyJsApiBridge()

    private val stateMutationKey = repository.generateStateMutationKey()
    private val stateMutationJs: Deferred<String> = asyncIO { repository.getCustomSchedulingJs() }
    private var typedAnswer = ""

    private val autoAdvance = AutoAdvance(viewModelScope, this, currentCard)

    /**
     * Whether an `<audio>` or `<video>` element in the HTML of the card is playing,
     * like one started by a script of the card template.
     *
     * `[sound:]` tags aren't included: see [cardMediaPlayer].
     */
    @Volatile
    private var isHtmlMediaPlaying = false

    /** Sequence number of the last handled `htmlMediaStateChanged` request */
    @Volatile
    private var lastHtmlMediaStateSequence = -1L

    /**
     * Whether the auto advance countdown of the current card side was requested,
     * so HTML media may hold it, and restart it once it stops playing.
     *
     * @see startAutoAdvanceCountdown
     * @see onHtmlMediaStateChanged
     */
    @Volatile
    private var isAutoAdvanceCountdownDue = false

    /** Serializes the changes of the auto advance countdown caused by media */
    private val autoAdvanceMutex = Mutex()
    private val isHtmlTypeAnswerEnabled = repository.isHtmlTypeAnswerEnabled
    val answerTimer = AnswerTimer()
    private val actionsMutex = Mutex()

    /**
     * A flag that determines if the SchedulingStates in CurrentQueueState are
     * safe to persist in the database when answering a card. This is used to
     * ensure that the custom JS scheduler has persisted its SchedulingStates
     * back to the Reviewer before we save it to the database.
     *
     * This flag is reset before we show the front of the card
     * and only completes once we know the custom scheduler has finished its
     * execution, or completes immediately if the custom scheduler has not
     * been configured.
     */
    private var mutationSignal = CompletableDeferred<Unit>()

    val isAutoAdvanceEnabledFlow = MutableStateFlow(autoAdvance.isEnabled)

    /** Value of the 'Continue auto advance in the background' setting */
    val isBackgroundListeningEnabledFlow = MutableStateFlow(repository.isBackgroundListeningEnabled)

    /**
     * Whether auto advance keeps running while the screen is off or the app is in the background:
     * auto advance is on, and 'Continue auto advance in the background' is enabled.
     *
     * @see BackgroundListeningService
     */
    val isBackgroundListeningActiveFlow: StateFlow<Boolean> =
        combine(isAutoAdvanceEnabledFlow, isBackgroundListeningEnabledFlow) { autoAdvance, background ->
            autoAdvance && background
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isBackgroundListeningActive: Boolean
        get() = isAutoAdvanceEnabledFlow.value && isBackgroundListeningEnabledFlow.value
    val answerButtonsNextTimeFlow: MutableStateFlow<AnswerButtonsNextTime?> = MutableStateFlow(null)
    private val shouldShowNextTimes = asyncIO { repository.getShouldShowNextTimes() }

    /** The deck that is studied: the one that was selected when the screen was opened */
    @Volatile
    private var studiedDeckId: DeckId? = null

    init {
        ChangeManager.subscribe(this)
        launchCatchingIO {
            studiedDeckId = withCol { decks.getCurrentId() }
            withCol { startTimebox() }
            updateUndoAndRedoLabels()
            // The height of the answer buttons may increase if `Show button time` is enabled.
            // To ensure consistent height, load the times to match the height of the `Show answer`
            // button with the answer buttons.
            updateNextTimes()
        }
        cardMediaPlayer.setOnMediaGroupCompletedListener {
            if (!autoAdvance.shouldWaitForAudio()) return@setOnMediaGroupCompletedListener
            startAutoAdvanceCountdown()
        }
        viewModelScope.launch {
            BackgroundListening.commands.collect { onBackgroundListeningCommand(it) }
        }
        viewModelScope.launch {
            // the card may have been shown before background listening was enabled
            isBackgroundListeningActiveFlow.collect { updateNowPlaying() }
        }
    }

    override fun onPageFinished(isAfterRecreation: Boolean) {
        Timber.v("ReviewerViewModel::onPageFinished %b", isAfterRecreation)
        // the page was (re)loaded: nothing is playing and its script restarts the sequence
        isHtmlMediaPlaying = false
        lastHtmlMediaStateSequence = -1L
        if (isAfterRecreation) {
            launchCatchingIO {
                // TODO handle "Don't keep activities"
                if (showingAnswer.value) {
                    showAnswer()
                    // on configuration change: mutationSignal & queueState are retained
                    // on process death: a new queueState/mutationSignal exist. Call
                    // `runStateMutationHook` to ensure mutationSignal completes.
                    if (!mutationSignal.isCompleted) {
                        runStateMutationHook()
                    }
                } else {
                    showQuestion()
                }
            }
        } else {
            launchCatchingIO {
                updateCurrentCard()
            }
        }
    }

    /**
     * Called when the study screen is closed, but not when it is recreated.
     *
     * @see emptyPreviewDeck
     */
    override fun onCleared() {
        BackgroundListening.isPaused.value = false
        BackgroundListening.nowPlaying.value = null
        BackgroundListening.stop(appContext)
        val deckId = studiedDeckId ?: return
        if (!repository.shouldEmptyPreviewDecksOnExit) return
        // viewModelScope is canceled at this point
        applicationScope.launch {
            try {
                emptyPreviewDeck(deckId)
            } catch (e: Exception) {
                Timber.w(e, "failed to empty the preview deck")
            }
        }
    }

    fun onShowAnswer() {
        executeAction(ViewerAction.SHOW_ANSWER)
    }

    fun answerCard(rating: Rating) {
        val action =
            when (rating) {
                Rating.AGAIN -> ViewerAction.ANSWER_AGAIN
                Rating.HARD -> ViewerAction.ANSWER_HARD
                Rating.GOOD -> ViewerAction.ANSWER_GOOD
                Rating.EASY -> ViewerAction.ANSWER_EASY
                Rating.UNRECOGNIZED -> return
            }
        executeAction(action)
    }

    suspend fun getCardId() = currentCard.await().id

    /**
     * Sends an [eval] request to load the card answer, and updates components
     * with behavior specific to the `Answer` card side.
     *
     * @see showAnswer
     */
    private suspend fun showAnswerInternal() {
        Timber.v("ReviewerViewModel::onShowAnswer")
        mutationSignal.await()

        val typedAnswerResult = CompletableDeferred<String>()
        if (typeAnswerFlow.value != null) {
            onTypedAnswerResultFlow.emit(typedAnswerResult)
        } else {
            typedAnswerResult.complete("")
        }
        typedAnswer = withTimeoutOrNull(1.seconds) {
            typedAnswerResult.await()
        } ?: ""

        updateNextTimes()
        autoAdvance.cancelQuestionAction()
        onCardSideChangeForAutoAdvance()
        showAnswer()
        loadAndPlayMedia(CardSide.ANSWER)
        if (!autoAdvance.shouldWaitForAudio()) {
            autoAdvance.onShowAnswer()
        } // else wait for onMediaGroupCompleted

        if (answerTimer.state.value == AnswerTimerState.Hidden) return
        val did = currentCard.await().currentDeckId()
        val stopTimerOnAnswer = withCol { decks.configDictForDeckId(did) }.stopTimerOnAnswer
        if (stopTimerOnAnswer) {
            answerTimer.stop()
        }
    }

    private suspend fun toggleMark() {
        Timber.v("ReviewerViewModel::toggleMark")
        val card = currentCard.await()
        val note = withCol { card.note(this@withCol) }
        NoteService.toggleMark(note)
        isMarkedFlow.emit(NoteService.isMarked(note))
    }

    private suspend fun setFlag(flag: Flag) {
        Timber.v("ReviewerViewModel::setFlag")
        val card = currentCard.await()
        undoableOp {
            setUserFlagForCards(listOf(card.id), flag)
        }
        flagFlow.emit(flag)
    }

    private suspend fun toggleFlag(flag: Flag) {
        Timber.v("ReviewerViewModel::toggleFlag")
        if (flag == flagFlow.value) {
            setFlag(Flag.NONE)
        } else {
            setFlag(flag)
        }
    }

    fun onStateMutationCallback() {
        mutationSignal.complete(Unit)
    }

    private suspend fun emitEditNoteDestination() {
        val cardId = currentCard.await().id
        Timber.i("Opening 'edit note' for card %d", cardId)
        navigateFlow.emit(NoteEditorDestination.EditNoteFromPreviewer(cardId))
    }

    private suspend fun emitAddNoteDestination() {
        Timber.i("Launching 'add note'")
        navigateFlow.emit(NoteEditorDestination.AddNoteFromReviewer())
    }

    private suspend fun emitCardInfoDestination() {
        val cardId = currentCard.await().id
        val destination = CardInfoDestination(cardId, EntryPoint.CURRENT_CARD_STUDY)
        Timber.i("Launching 'card info' for card %d", cardId)
        navigateFlow.emit(destination)
    }

    private suspend fun emitPreviousCardInfoDestination() {
        val previousCardId: CardId? = savedStateHandle.getLongOrNull(KEY_PREVIOUS_CARD_ID)
        if (previousCardId == null) {
            Timber.i("No previous answered card found, ignoring request for 'previous card info'")
            actionFeedbackFlow.emit(TR.cardStatsNoCardClean())
            return
        }
        val destination = CardInfoDestination(previousCardId, EntryPoint.PREVIOUS_CARD_STUDY)
        Timber.i("Launching 'previous card info' for card %d", previousCardId)
        navigateFlow.emit(destination)
    }

    @NeedsTest("verify that we show the proper deck option targets for the current card")
    private suspend fun emitDeckOptionsDestination() {
        val deckId = withCol { decks.getCurrentId() }
        val card = currentCard.await()
        val options = getDeckOptionsTargets(deckId, card)
        val isFiltered = options.first { it.deckId == deckId }.isFiltered
        val destination = DeckOptionsDestination(deckId, isFiltered, options)
        Timber.i("Launching 'deck options' for deck %d", deckId)
        navigateFlow.emit(destination)
    }

    /**
     *  Builds the valid(all [DeckOptionsEntry] that have a proper deck name) list of
     *  [DeckOptionsEntry] from which the user can select one to see its deck options.
     *  @param currentDeckId the [DeckId] of the currently selected deck
     *  @param card current card shown in the study screen
     *  See https://github.com/ankitects/anki/blob/b8884bac72aa50fa1189fe0a5079a71574bc5043/qt/aqt/deckoptions.py#L83-L100
     *  for backend implementation and ordering of the entries.
     */
    private suspend fun getDeckOptionsTargets(
        currentDeckId: DeckId,
        card: Card,
    ): List<DeckOptionsEntry> {
        val extraDeckIds = mutableListOf(currentDeckId)
        if (card.oDid != 0L && card.oDid != currentDeckId) {
            extraDeckIds.add(card.oDid)
        }
        if (card.did != currentDeckId) {
            extraDeckIds.add(card.did)
        }
        return withCol {
            extraDeckIds
                .map { deckId ->
                    DeckOptionsEntry(
                        deckId = deckId,
                        name = decks.nameIfExists(deckId),
                        isFiltered = decks.isFiltered(deckId),
                    )
                }.filter { it.name != null }
                .sortedBy { it.isFiltered }
        }
    }

    private suspend fun emitBrowseDestination() {
        val deckId = withCol { decks.getCurrentId() }
        val cardId = currentCard.await().id
        val destination = BrowserDestination.ScrollToCard(deckId, cardId)
        Timber.i("Launching 'browse options' for deck %d", deckId)
        navigateFlow.emit(destination)
    }

    private suspend fun deleteNote() {
        val cardId = currentCard.await().id
        val noteCount =
            undoableOp(handler = this) {
                removeNotes(cardIds = listOf(cardId))
            }.count
        actionFeedbackFlow.emit(TR.browsingCardsDeleted(noteCount))
        updateCurrentCard()
    }

    private suspend fun buryCard() {
        val cardId = currentCard.await().id
        val noteCount =
            undoableOp(handler = this) {
                sched.buryCards(cids = listOf(cardId))
            }.count
        actionFeedbackFlow.emit(TR.studyingCardsBuried(noteCount))
        updateCurrentCard()
    }

    private suspend fun buryNote() {
        val noteId = currentCard.await().nid
        val noteCount =
            undoableOp(handler = this) {
                sched.buryNotes(nids = listOf(noteId))
            }.count
        actionFeedbackFlow.emit(TR.studyingCardsBuried(noteCount))
        updateCurrentCard()
    }

    private suspend fun suspendCard() {
        val cardId = currentCard.await().id
        undoableOp(handler = this) {
            sched.suspendCards(ids = listOf(cardId))
        }.count
        actionFeedbackFlow.emit(TR.studyingCardSuspended())
        updateCurrentCard()
    }

    private suspend fun suspendNote() {
        val noteId = currentCard.await().nid
        undoableOp(handler = this) {
            sched.suspendNotes(ids = listOf(noteId))
        }
        actionFeedbackFlow.emit(TR.studyingNoteSuspended())
        updateCurrentCard()
    }

    private suspend fun undo() {
        Timber.v("ReviewerViewModel::undo")
        actionFeedbackFlow.emit(tryUndo())
    }

    private suspend fun redo() {
        Timber.v("ReviewerViewModel::redo")
        actionFeedbackFlow.emit(tryRedo())
    }

    private suspend fun userAction(
        @Reviewer.UserAction number: Int,
    ) {
        eval.emit("ankidroid.userAction($number);")
    }

    fun stopAutoAdvance() {
        Timber.v("ReviewerViewModel::stopAutoAdvance")
        // HTML media that stops later doesn't resume auto advance
        isAutoAdvanceCountdownDue = false
        autoAdvance.cancelQuestionAndAnswerActionJobs()
    }

    /** The countdown of the previous side is no longer due: media of that side can't start it */
    private suspend fun onCardSideChangeForAutoAdvance() =
        autoAdvanceMutex.withLock {
            isAutoAdvanceCountdownDue = false
        }

    /**
     * Starts the auto advance countdown of the current card side.
     *
     * If 'Wait for audio' is enabled and media in the HTML of the card is playing,
     * the countdown starts once it stops. See [onHtmlMediaStateChanged]
     */
    private suspend fun startAutoAdvanceCountdown() =
        autoAdvanceMutex.withLock {
            isAutoAdvanceCountdownDue = true
            if (isHtmlMediaPlaying && autoAdvance.shouldWaitForAudio()) {
                Timber.v("auto advance: waiting for HTML media")
                return@withLock
            }
            restartAutoAdvanceCountdown()
        }

    private suspend fun restartAutoAdvanceCountdown() {
        // a countdown of this side may be running: don't run its action twice
        autoAdvance.cancelQuestionAndAnswerActionJobs()
        if (showingAnswer.value) {
            autoAdvance.onShowAnswer()
        } else {
            autoAdvance.onShowQuestion()
        }
    }

    /**
     * Called when `<audio>` or `<video>` elements in the HTML of the card start playing,
     * or when all of them have stopped. `[sound:]` tags aren't reported.
     *
     * If 'Wait for audio' is enabled, the auto advance countdown is held while they play,
     * and it (re)starts when they stop, so media played by a script of the card template
     * is waited for, even if it is played as a sequence with gaps.
     *
     * @param bytes JSON with `isPlaying` and `sequence`. See `ankidroid-reviewer.js`
     */
    private suspend fun onHtmlMediaStateChanged(bytes: ByteArray) {
        val state = JSONObject(bytes.decodeToString())
        val sequence = state.getLong("sequence")
        val isPlaying = state.getBoolean("isPlaying")
        autoAdvanceMutex.withLock {
            if (sequence <= lastHtmlMediaStateSequence) return
            lastHtmlMediaStateSequence = sequence
            isHtmlMediaPlaying = isPlaying
            Timber.v("ReviewerViewModel::onHtmlMediaStateChanged isPlaying=%b", isPlaying)

            // if the countdown isn't due, it starts as usual, e.g. after the `[sound:]` tags
            if (!isAutoAdvanceCountdownDue || !autoAdvance.shouldWaitForAudio()) return
            if (isPlaying) {
                // the countdown may be running, like in the gap between two clips
                autoAdvance.cancelQuestionAndAnswerActionJobs()
            } else {
                restartAutoAdvanceCountdown()
            }
        }
    }

    /** Updates the state of the setting, which may have been changed while the screen was in the background */
    fun refreshBackgroundListeningSetting() {
        isBackgroundListeningEnabledFlow.value = repository.isBackgroundListeningEnabled
    }

    private suspend fun toggleBackgroundListening() {
        Timber.v("ReviewerViewModel::toggleBackgroundListening")
        val isEnabled = !repository.isBackgroundListeningEnabled
        repository.isBackgroundListeningEnabled = isEnabled
        isBackgroundListeningEnabledFlow.value = isEnabled
        val message =
            if (isEnabled) {
                R.string.background_listening_enabled
            } else {
                R.string.background_listening_disabled
            }
        actionFeedbackFlow.emit(appContext.getString(message))
    }

    /** Number of different cards shown since the screen was opened */
    private var shownCardCount = 0
    private var lastShownCardId: CardId? = null

    /**
     * Updates the card shown by the notification of [BackgroundListeningService],
     * and by the devices that display what is playing.
     */
    private suspend fun updateNowPlaying() {
        try {
            val state = queueState.await()
            val card = state?.topCard
            if (card != null && card.id != lastShownCardId) {
                lastShownCardId = card.id
                shownCardCount++
            }
            if (card == null || !isBackgroundListeningActive) {
                BackgroundListening.nowPlaying.value = null
                return
            }
            val (sortField, deckName) =
                withCol {
                    val note = card.note(this)
                    val sortField = note.fields.getOrNull(note.notetype.sortf).orEmpty()
                    sortField to decks.name(studiedDeckId ?: card.did)
                }
            BackgroundListening.nowPlaying.value =
                BackgroundListening.NowPlaying(
                    title = fieldAsPlainText(sortField).ifEmpty { deckName },
                    deckName = deckName,
                    trackNumber = shownCardCount,
                    trackCount = state.counts.run { new + lrn + rev },
                )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "failed to update the card shown by background listening")
        }
    }

    /**
     * Whether auto advance is paused by a [BackgroundListening.Command]. Unlike turning it off,
     * [isAutoAdvanceEnabledFlow] is still true, and [BackgroundListeningService] keeps running.
     */
    private val isListeningPaused get() = BackgroundListening.isPaused.value

    /** Whether the pause was caused by [BackgroundListening.Command.INTERRUPTION_BEGAN], so it ends with the interruption */
    @Volatile
    private var isPausedByInterruption = false

    /**
     * Handles the media buttons, the actions of the notification and the calls
     * reported by [BackgroundListeningService], which runs while auto advance is on.
     */
    private fun onBackgroundListeningCommand(command: BackgroundListening.Command) {
        Timber.i("ReviewerViewModel::onBackgroundListeningCommand %s", command)
        launchCatchingIO {
            actionsMutex.withLock {
                if (!isAutoAdvanceEnabledFlow.value) return@withLock
                when (command) {
                    BackgroundListening.Command.PAUSE -> pauseListening(isInterruption = false)
                    BackgroundListening.Command.INTERRUPTION_BEGAN -> pauseListening(isInterruption = true)
                    BackgroundListening.Command.RESUME -> resumeListening()
                    BackgroundListening.Command.INTERRUPTION_ENDED -> if (isPausedByInterruption) resumeListening()
                    BackgroundListening.Command.NEXT -> stepForward()
                    BackgroundListening.Command.PREVIOUS -> replayCard()
                    BackgroundListening.Command.STOP -> {
                        endListeningPause()
                        autoAdvance.isEnabled = false
                        isAutoAdvanceEnabledFlow.value = false
                        silenceCard()
                    }
                }
            }
        }
    }

    /** Stops the countdown and the media of the card */
    private suspend fun silenceCard() {
        stopAutoAdvance()
        cardMediaPlayer.stop()
        eval.emit(PAUSE_HTML_MEDIA_JS)
    }

    private suspend fun pauseListening(isInterruption: Boolean) {
        if (isListeningPaused) {
            // a pause requested by the user doesn't end with the interruption
            if (!isInterruption) isPausedByInterruption = false
            return
        }
        isPausedByInterruption = isInterruption
        BackgroundListening.isPaused.value = true
        // nothing starts the countdown while paused
        autoAdvance.isEnabled = false
        silenceCard()
        actionFeedbackFlow.emit(appContext.getString(R.string.background_listening_paused))
    }

    /** @return whether it was paused */
    private fun endListeningPause(): Boolean {
        val wasPaused = isListeningPaused
        isPausedByInterruption = false
        BackgroundListening.isPaused.value = false
        autoAdvance.isEnabled = isAutoAdvanceEnabledFlow.value
        return wasPaused
    }

    /** Plays the current card side again, as its media was stopped, which also starts its countdown */
    private suspend fun resumeListening() {
        if (!endListeningPause()) return
        actionFeedbackFlow.emit(appContext.getString(R.string.background_listening_resumed))
        if (showingAnswer.value) {
            onCardSideChangeForAutoAdvance()
            showAnswer()
            loadAndPlayMedia(CardSide.ANSWER)
            if (!autoAdvance.shouldWaitForAudio()) {
                autoAdvance.onShowAnswer()
            } // else wait for onMediaGroupCompleted
        } else {
            showQuestion()
            loadAndPlayMedia(CardSide.QUESTION)
        }
    }

    /** Runs the auto advance action of the current card side now, instead of when its countdown ends */
    private suspend fun stepForward() {
        endListeningPause()
        // the action isn't run again by the countdown
        stopAutoAdvance()
        // media played by the HTML of the card keeps playing after the side changes
        eval.emit(PAUSE_HTML_MEDIA_JS)
        val action = if (showingAnswer.value) autoAdvance.answerAction() else autoAdvance.questionAction()
        onAutoAdvanceAction(action)
    }

    /** Plays the current card again, from its question */
    private suspend fun replayCard() {
        endListeningPause()
        stopAutoAdvance()
        eval.emit(PAUSE_HTML_MEDIA_JS)
        showQuestion()
        loadAndPlayMedia(CardSide.QUESTION)
    }

    private suspend fun toggleAutoAdvance() {
        Timber.v("ReviewerViewModel::toggleAutoAdvance")
        isAutoAdvanceEnabledFlow.value = !isAutoAdvanceEnabledFlow.value
        endListeningPause()
        val message =
            if (autoAdvance.isEnabled) {
                TR.actionsAutoAdvanceActivated()
            } else {
                TR.actionsAutoAdvanceDeactivated()
            }
        actionFeedbackFlow.emit(message)

        if (autoAdvance.shouldWaitForAudio() && cardMediaPlayer.isPlaying) return
        startAutoAdvanceCountdown()
    }

    override suspend fun handlePostRequest(
        uri: PostRequestUri,
        bytes: ByteArray,
    ): ByteArray {
        uri.jsApiMethodName?.let { return legacyJsApi.handleRequest(it, bytes) }
        when (uri.ankidroidMethodName) {
            "focusin" -> {
                isInputFocused = true
                return byteArrayOf()
            }
            "focusout" -> {
                isInputFocused = false
                return byteArrayOf()
            }
            "statesMutated" -> {
                onStateMutationCallback()
                return byteArrayOf()
            }
            "multiFingerTap" -> {
                gestureFlow.emit(RawGesture.MultiTouch.fromJson(bytes))
                return byteArrayOf()
            }
            "tapOrSwipe" -> {
                gestureFlow.emit(RawGesture.TapOrSwipe.fromJson(bytes))
                return byteArrayOf()
            }
            "htmlMediaStateChanged" -> {
                onHtmlMediaStateChanged(bytes)
                return byteArrayOf()
            }
        }
        return when (uri.backendMethodName) {
            "getSchedulingStatesWithContext" -> getSchedulingStatesWithContext()
            "setSchedulingStates" -> setSchedulingStates(bytes)
            else -> super.handlePostRequest(uri, bytes)
        }
    }

    override suspend fun showQuestion() {
        Timber.v("ReviewerViewModel::showQuestion")
        // 'Show answer' may be pressed while the question loads: reset before, not after.
        // If it was pressed earlier, it is already waiting on the pending signal: keep it.
        if (mutationSignal.isCompleted) {
            mutationSignal = CompletableDeferred()
        }
        onCardSideChangeForAutoAdvance()
        super.showQuestion()
        runStateMutationHook()
        updateMarkIcon()
        updateFlagIcon()
        if (!autoAdvance.shouldWaitForAudio()) {
            autoAdvance.onShowQuestion()
        } // else run in onMediaGroupCompleted
    }

    private suspend fun runStateMutationHook() {
        val js = stateMutationJs.await()
        if (js.isEmpty()) {
            if (!mutationSignal.isCompleted) {
                mutationSignal.complete(Unit)
            }
            return
        }
        // https://github.com/ankitects/anki/commit/bd88c6d352dc7aeb4a674029eab7bdda2a821a78
        statesMutationEvalFlow.emit(
            """
            anki.mutateNextCardStates('$stateMutationKey', async (states, customData, ctx) => { $js })
                .finally(() => ankidroid.request("statesMutated"));
            """,
        )
    }

    private suspend fun getSchedulingStatesWithContext(): ByteArray {
        val state = queueState.await() ?: return ByteArray(0)
        return state
            .schedulingStatesWithContext()
            .toBuilder()
            .mergeStates(
                state.states
                    .toBuilder()
                    .mergeCurrent(
                        state.states.current
                            .toBuilder()
                            .setCustomData(state.topCard.customData)
                            .build(),
                    ).build(),
            ).build()
            .toByteArray()
    }

    private suspend fun setSchedulingStates(bytes: ByteArray): ByteArray {
        val state = queueState.await() ?: return ByteArray(0)
        val req = SetSchedulingStatesRequest.parseFrom(bytes)
        if (req.key == stateMutationKey) {
            state.states = req.states
        }
        return ByteArray(0)
    }

    private suspend fun answerCardInternal(rating: Rating) {
        Timber.v("ReviewerViewModel::answerCard")
        mutationSignal.await()
        val state = queueState.await() ?: return
        val card = currentCard.await()
        val answer =
            withCol {
                sched.answerCard(
                    card = card,
                    states = state.states,
                    rating,
                )
            }

        undoableOp(handler = this) { sched.answerCard(answer) }
        answerFeedbackFlow.emit(rating)
        savedStateHandle[KEY_PREVIOUS_CARD_ID] = card.id

        val wasLeech = withCol { sched.stateIsLeech(answer.newState) }
        if (wasLeech) {
            withCol { card.load(this) }
            val isSuspended = card.queue.code < 0
            onLeech(isSuspended)
        }
        updateCurrentCard()
    }

    // https://github.com/ankitects/anki/blob/da907053460e2b78c31199f97bbea3cf3600f0c2/qt/aqt/reviewer.py#L954
    private suspend fun onLeech(isSuspended: Boolean) {
        Timber.i("ReviewerViewModel::onLeech (isSuspended = %b)", isSuspended)
        val message = StringBuilder(TR.studyingCardWasALeech())
        if (isSuspended) {
            message.append(" ")
            message.append(TR.studyingItHasBeenSuspended())
        }
        actionFeedbackFlow.emit(message.toString())
    }

    private suspend fun loadAndPlayMedia(side: CardSide) {
        Timber.v("ReviewerViewModel::loadAndPlaySounds")
        cardMediaPlayer.loadCardAvTags(currentCard.await())
        cardMediaPlayer.autoplayAllForSide(side)
    }

    private suspend fun updateMarkIcon() {
        Timber.v("ReviewerViewModel::updateMarkIcon")
        val card = currentCard.await()
        val isMarkedValue = withCol { card.note(this@withCol).hasTag(this@withCol, MARKED_TAG) }
        isMarkedFlow.emit(isMarkedValue)
    }

    private suspend fun updateFlagIcon() {
        Timber.v("ReviewerViewModel::updateFlagIcon")
        val card = currentCard.await()
        flagFlow.emit(card.flag)
    }

    private suspend fun updateCurrentCard() {
        Timber.v("ReviewerViewModel::updateCurrentCard")
        queueState =
            asyncIO {
                withCol {
                    sched.currentQueueState()
                }
            }
        val state = queueState.await()
        if (state == null) {
            finishResultFlow.emit(RESULT_NO_MORE_CARDS)
            return
        }
        state.timeboxReached?.let {
            timeBoxReachedFlow.emit(it)
            return
        }

        val card = state.topCard
        currentCard = CompletableDeferred(card)
        setupAnswerTimer(card)
        autoAdvance.onCardChange(card)
        onCardUpdatedFlow.emit(Unit) // must be before showQuestion()
        // must be before showQuestion(), so the counts can be used by the API
        countsFlow.emit(StudyCounts(state))
        updateNowPlaying()
        showQuestion()
        loadAndPlayMedia(CardSide.QUESTION)
        canBuryNoteFlow.emit(isBuryNoteAvailable(card))
        canSuspendNoteFlow.emit(isSuspendNoteAvailable(card))
    }

    override suspend fun typeAnsFilter(text: String): String {
        Timber.v("ReviewerViewModel::typeAnsFilter")
        val typeAnswer = TypeAnswer.getInstance(currentCard.await(), text)
        return if (showingAnswer.value) {
            typeAnswerFlow.emit(null)
            typeAnswer?.answerFilter(typedAnswer) ?: text
        } else {
            typeAnswerFlow.emit(typeAnswer)
            if (isHtmlTypeAnswerEnabled) {
                typeAnswer?.let { typeAnsQuestionFilter(text, it) } ?: text
            } else {
                TypeAnswer.removeTags(text)
            }
        }
    }

    // https://github.com/ankitects/anki/blob/da907053460e2b78c31199f97bbea3cf3600f0c2/qt/aqt/reviewer.py#L704
    private fun typeAnsQuestionFilter(
        text: String,
        typeAnswer: TypeAnswer,
    ): String {
        val keyboardAttributes =
            buildString {
                if (typeAnswer.noSuggest) appendNoSuggestAttributes()
            }

        @Suppress("XmlDeprecatedElement") // upstream uses `<center>`
        @Language("HTML")
        val repl =
            """
            <center>
            <input type="text" id="typeans" onkeydown="ankidroid.onTypeAnswerKeyDown(event);" 
               $keyboardAttributes
               style="font-family: '${typeAnswer.font}'; font-size: ${typeAnswer.fontSize}px;">
            </center>
            """.trimIndent()
        return typeAnsRe.replace(text, repl)
    }

    private suspend fun updateUndoAndRedoLabels() {
        Timber.v("ReviewerViewModel::updateUndoAndRedoLabels")
        undoLabelFlow.emit(withCol { undoLabel() })
        redoLabelFlow.emit(withCol { redoLabel() })
    }

    private suspend fun updateNextTimes() {
        Timber.v("ReviewerViewModel::updateNextTimes")
        if (!shouldShowNextTimes.await()) return
        val state = queueState.await() ?: return

        val nextTimes = AnswerButtonsNextTime.from(state)
        answerButtonsNextTimeFlow.emit(nextTimes)
    }

    private suspend fun editNoteTags() {
        val noteId = currentCard.await().nid
        editNoteTagsFlow.emit(noteId)
    }

    fun onEditedTags(selectedTags: List<String>) {
        launchCatchingIO {
            val card = currentCard.await()
            val note = withCol { card.note(this@withCol) }
            if (note.tags == selectedTags) {
                Timber.d("No changed tags")
                return@launchCatchingIO
            }

            val tagsString = selectedTags.joinToString(" ")
            withCol { note.setTagsFromStr(this@withCol, tagsString) }
            undoableOp {
                updateNote(note)
            }
        }
    }

    private suspend fun launchSetDueDate() {
        val cardId = currentCard.await().id
        setDueDateFlow.emit(cardId)
    }

    private suspend fun launchResetProgress() = resetProgressFlow.emit(Unit)

    private suspend fun setupAnswerTimer(card: Card) {
        val shouldShowTimer = withCol { card.shouldShowTimer(this@withCol) }
        val limitMs = withCol { card.timeLimit(this@withCol) }
        answerTimer.configureForCard(shouldShowTimer, limitMs)
    }

    private suspend fun replayMedia() {
        val side = if (showingAnswer.value) SingleCardSide.BACK else SingleCardSide.FRONT
        cardMediaPlayer.replayAll(side)
    }

    private fun toggleWhiteboard() {
        val newValue = !whiteboardEnabledFlow.value
        whiteboardEnabledFlow.value = newValue
        repository.isWhiteboardEnabled = newValue
    }

    private fun toggleRecordVoice() {
        val newValue = !voiceRecorderEnabledFlow.value
        voiceRecorderEnabledFlow.value = newValue
        repository.isRecordVoiceEnabled = newValue
    }

    fun executeAction(action: ViewerAction) {
        Timber.v("ReviewerViewModel::executeAction %s", action.name)
        launchCatchingIO {
            actionsMutex.withLock {
                when (action) {
                    ViewerAction.ADD_NOTE -> emitAddNoteDestination()
                    ViewerAction.CARD_INFO -> emitCardInfoDestination()
                    ViewerAction.PREVIOUS_CARD_INFO -> emitPreviousCardInfoDestination()
                    ViewerAction.DECK_OPTIONS -> emitDeckOptionsDestination()
                    ViewerAction.EDIT -> emitEditNoteDestination()
                    ViewerAction.TAG -> editNoteTags()
                    ViewerAction.DELETE -> deleteNote()
                    ViewerAction.MARK -> toggleMark()
                    ViewerAction.REDO -> redo()
                    ViewerAction.UNDO -> undo()
                    ViewerAction.RESCHEDULE_NOTE -> launchSetDueDate()
                    ViewerAction.RESET_PROGRESS -> launchResetProgress()
                    ViewerAction.TOGGLE_AUTO_ADVANCE -> toggleAutoAdvance()
                    ViewerAction.TOGGLE_BACKGROUND_LISTENING -> toggleBackgroundListening()
                    ViewerAction.BURY_NOTE -> buryNote()
                    ViewerAction.BURY_CARD -> buryCard()
                    ViewerAction.SUSPEND_NOTE -> suspendNote()
                    ViewerAction.SUSPEND_CARD -> suspendCard()
                    ViewerAction.UNSET_FLAG -> setFlag(Flag.NONE)
                    ViewerAction.FLAG_RED -> setFlag(Flag.RED)
                    ViewerAction.FLAG_ORANGE -> setFlag(Flag.ORANGE)
                    ViewerAction.FLAG_BLUE -> setFlag(Flag.BLUE)
                    ViewerAction.FLAG_GREEN -> setFlag(Flag.GREEN)
                    ViewerAction.FLAG_PINK -> setFlag(Flag.PINK)
                    ViewerAction.FLAG_TURQUOISE -> setFlag(Flag.TURQUOISE)
                    ViewerAction.FLAG_PURPLE -> setFlag(Flag.PURPLE)
                    ViewerAction.TOGGLE_FLAG_RED -> toggleFlag(Flag.RED)
                    ViewerAction.TOGGLE_FLAG_ORANGE -> toggleFlag(Flag.ORANGE)
                    ViewerAction.TOGGLE_FLAG_BLUE -> toggleFlag(Flag.BLUE)
                    ViewerAction.TOGGLE_FLAG_GREEN -> toggleFlag(Flag.GREEN)
                    ViewerAction.TOGGLE_FLAG_PINK -> toggleFlag(Flag.PINK)
                    ViewerAction.TOGGLE_FLAG_TURQUOISE -> toggleFlag(Flag.TURQUOISE)
                    ViewerAction.TOGGLE_FLAG_PURPLE -> toggleFlag(Flag.PURPLE)
                    ViewerAction.SHOW_ANSWER -> if (!showingAnswer.value) showAnswerInternal()
                    ViewerAction.ANSWER_AGAIN -> answerCardInternal(Rating.AGAIN)
                    ViewerAction.ANSWER_HARD -> answerCardInternal(Rating.HARD)
                    ViewerAction.ANSWER_GOOD -> answerCardInternal(Rating.GOOD)
                    ViewerAction.ANSWER_EASY -> answerCardInternal(Rating.EASY)
                    ViewerAction.SHOW_HINT -> eval.emit("ankidroid.showHint()")
                    ViewerAction.SHOW_ALL_HINTS -> eval.emit("ankidroid.showAllHints()")
                    ViewerAction.TOGGLE_WHITEBOARD -> toggleWhiteboard()
                    ViewerAction.RECORD_VOICE -> toggleRecordVoice()
                    ViewerAction.REPLAY_VOICE -> replayVoiceFlow.emit(Unit)
                    ViewerAction.PAGE_UP -> pageUpFlow.emit(Unit)
                    ViewerAction.PAGE_DOWN -> pageDownFlow.emit(Unit)
                    ViewerAction.EXIT -> finishResultFlow.emit(AbstractFlashcardViewer.RESULT_DEFAULT)
                    ViewerAction.USER_ACTION_1 -> userAction(1)
                    ViewerAction.USER_ACTION_2 -> userAction(2)
                    ViewerAction.USER_ACTION_3 -> userAction(3)
                    ViewerAction.USER_ACTION_4 -> userAction(4)
                    ViewerAction.USER_ACTION_5 -> userAction(5)
                    ViewerAction.USER_ACTION_6 -> userAction(6)
                    ViewerAction.USER_ACTION_7 -> userAction(7)
                    ViewerAction.USER_ACTION_8 -> userAction(8)
                    ViewerAction.USER_ACTION_9 -> userAction(9)
                    ViewerAction.SUSPEND_MENU -> suspendCard()
                    ViewerAction.BURY_MENU -> buryCard()
                    ViewerAction.STATISTICS -> navigateFlow.emit(StatisticsDestination)
                    ViewerAction.BROWSE -> emitBrowseDestination()
                    ViewerAction.PLAY_MEDIA -> replayMedia()
                    ViewerAction.FLAG_MENU -> {}
                }
            }
        }
    }

    override fun processAction(
        action: ViewerAction,
        binding: ReviewerBinding,
    ): Boolean {
        Timber.v("ReviewerViewModel::processAction")
        if ((binding.side != CardSide.BOTH && CardSide.fromAnswer(showingAnswer.value) != binding.side) ||
            (binding.isKey && isInputFocused)
        ) {
            return false
        }
        executeAction(action)
        return true
    }

    override suspend fun onAutoAdvanceAction(action: AutoAdvanceAction) {
        when (action) {
            QuestionAction.SHOW_ANSWER -> executeAction(ViewerAction.SHOW_ANSWER)
            QuestionAction.SHOW_REMINDER -> actionFeedbackFlow.emit(TR.studyingQuestionTimeElapsed())
            AnswerAction.BURY_CARD -> executeAction(ViewerAction.BURY_CARD)
            AnswerAction.ANSWER_AGAIN -> executeAction(ViewerAction.ANSWER_AGAIN)
            AnswerAction.ANSWER_GOOD -> executeAction(ViewerAction.ANSWER_GOOD)
            AnswerAction.ANSWER_HARD -> executeAction(ViewerAction.ANSWER_HARD)
            AnswerAction.SHOW_REMINDER -> actionFeedbackFlow.emit(TR.studyingAnswerTimeElapsed())
        }
    }

    // Based in https://github.com/ankitects/anki/blob/1f95d030bbc7ebcc004ffe1e2be2a320c9fe1e94/qt/aqt/reviewer.py#L201
    // and https://github.com/ankitects/anki/blob/1f95d030bbc7ebcc004ffe1e2be2a320c9fe1e94/qt/aqt/reviewer.py#L219
    override fun opExecuted(
        changes: OpChanges,
        handler: Any?,
    ) {
        launchCatchingIO {
            updateUndoAndRedoLabels()

            if (handler == this) return@launchCatchingIO

            when {
                changes.studyQueues -> updateCurrentCard()
                changes.noteText -> {
                    val card = currentCard.await()
                    withCol { card.load(this) }
                    cardMediaPlayer.loadCardAvTags(card)
                    updateMarkIcon()
                    if (showingAnswer.value) {
                        showAnswer()
                    } else {
                        showQuestion()
                    }
                }
                changes.card -> {
                    val card = currentCard.await()
                    withCol { card.load(this) }
                    updateFlagIcon()
                }
            }
        }
    }

    companion object {
        private const val KEY_PREVIOUS_CARD_ID = "key_previous_card_id"
        private const val KEY_COUNTS = "counts"

        /** Pauses the `<audio>` and `<video>` elements of the card, e.g. ones played by its template */
        @VisibleForTesting
        const val PAUSE_HTML_MEDIA_JS = "document.querySelectorAll('audio, video').forEach(media => media.pause());"

        private val SOUND_TAG_REGEX = Regex("""\[sound:[^\]]*\]""")
        private val WHITESPACE_REGEX = Regex("""\s+""")

        /** HTML tags that start a new line, so the text around them is not a single word */
        private val LINE_BREAK_TAG_REGEX = Regex("""</?(br|div|p|li|tr|td|h[1-6])\b[^>]*>""", RegexOption.IGNORE_CASE)

        /** @return the text of a note field, without HTML, sound tags and line breaks */
        @VisibleForTesting
        fun fieldAsPlainText(field: String): String =
            stripHTML(field.replace(SOUND_TAG_REGEX, " ").replace(LINE_BREAK_TAG_REGEX, " "))
                // a non-breaking space isn't matched by \s
                .replace('\u00A0', ' ')
                .replace(WHITESPACE_REGEX, " ")
                .trim()
    }
}
