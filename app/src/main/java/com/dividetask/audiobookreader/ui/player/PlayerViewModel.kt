package com.dividetask.audiobookreader.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dividetask.audiobookreader.data.db.entity.BookEntity
import com.dividetask.audiobookreader.data.db.entity.ChapterEntity
import com.dividetask.audiobookreader.data.db.entity.ListenSessionEntity
import com.dividetask.audiobookreader.data.db.entity.PositionJumpEntity
import com.dividetask.audiobookreader.data.metadata.ChapterLoader
import com.dividetask.audiobookreader.data.repository.BookRepository
import com.dividetask.audiobookreader.data.repository.HistoryRepository
import com.dividetask.audiobookreader.player.PlaybackController
import com.dividetask.audiobookreader.player.PlaybackPreferences
import com.dividetask.audiobookreader.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val savedState: androidx.lifecycle.SavedStateHandle,
    private val bookRepository: BookRepository,
    private val historyRepository: HistoryRepository,
    private val chapterLoader: ChapterLoader,
    playbackPreferences: PlaybackPreferences,
    val playbackController: PlaybackController,
    private val seriesContinuation: com.dividetask.audiobookreader.player.SeriesContinuation
) : ViewModel() {

    /** The series hand-off, e.g. "Next: Book 2 — downloading from the server". */
    val seriesStatus: StateFlow<String?> = seriesContinuation.status

    /** Set once this screen's book is playing: from then on the screen follows the player to the next book. */
    private var followPlaying = false


    private val _book = MutableStateFlow<BookEntity?>(null)
    val book: StateFlow<BookEntity?> = _book.asStateFlow()

    private val bookId = MutableStateFlow(-1L)

    val playbackState: StateFlow<PlaybackState> = playbackController.playbackState

    val skipBackSeconds: StateFlow<Int> = playbackPreferences.skipBackSeconds
    val skipForwardSeconds: StateFlow<Int> = playbackPreferences.skipForwardSeconds

    val chapters: StateFlow<List<ChapterEntity>> = bookId
        .flatMapLatest { id -> if (id < 0) flowOf(emptyList()) else bookRepository.getChapters(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Index into [chapters] of the chapter at the current position, or -1 if there are none. */
    val currentChapterIndex: StateFlow<Int> = combine(chapters, playbackState) { chapters, state ->
        chapterIndexAt(chapters, state.currentPositionMs)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), -1)

    val sessions: StateFlow<List<ListenSessionEntity>> = bookId
        .flatMapLatest { id -> if (id < 0) flowOf(emptyList()) else historyRepository.getSessions(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val jumps: StateFlow<List<PositionJumpEntity>> = bookId
        .flatMapLatest { id -> if (id < 0) flowOf(emptyList()) else historyRepository.getJumps(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var positionUpdateJob: kotlinx.coroutines.Job? = null

    // After every property above is set: the collector reads them at once
    init {
        // The series moved on to another book: show that one
        viewModelScope.launch {
            playbackController.playbackState.map { it.bookId }.distinctUntilChanged().collect { id ->
                if (id >= 0 && id == bookId.value) {
                    followPlaying = true
                } else if (followPlaying && id >= 0) {
                    bookId.value = id
                    bookRepository.getBookById(id)?.let { _book.value = it }
                }
            }
        }
    }

    fun loadBook(bookId: Long) {
        this.bookId.value = bookId
        viewModelScope.launch {
            val bookEntity = bookRepository.getBookById(bookId) ?: return@launch
            _book.value = bookEntity

            if (bookEntity.fileUri.endsWith(".aax")) return@launch

            launch { chapterLoader.ensureChapters(bookEntity) }

            playbackController.connect()

            // Android brings this screen back after the app was closed; it then shows its
            // book paused instead of starting it, and the mini player shows the same book
            if (savedState.get<Boolean>(STARTED_KEY) == true) {
                playbackController.restoreLastBook(bookEntity, replace = true)
            }
            savedState[STARTED_KEY] = true

            viewModelScope.launch {
                playbackController.isConnected.collect { connected ->
                    if (connected && playbackState.value.bookId != this@PlayerViewModel.bookId.value) {
                        playbackController.play(
                            bookId = bookEntity.id,
                            fileUri = bookEntity.fileUri,
                            title = bookEntity.title,
                            author = bookEntity.author,
                            coverUri = bookEntity.coverUri,
                            startPositionMs = bookEntity.currentPositionMs
                        )
                    }
                    if (connected) startPositionUpdates()
                }
            }
        }
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = viewModelScope.launch {
            while (true) {
                delay(500)
                playbackController.updateState()
            }
        }
    }

    fun togglePlayPause() {
        playbackController.togglePlayPause()
    }

    fun seekTo(positionMs: Long) {
        playbackController.seekTo(positionMs)
    }

    fun skipForward() {
        playbackController.skipForward()
    }

    fun skipBackward() {
        playbackController.skipBackward()
    }

    /** Restarts the current chapter, or goes to the previous one if within 3s of its start. */
    fun previousChapter() {
        val chapters = chapters.value
        val index = currentChapterIndex.value
        if (index < 0) return
        val position = playbackState.value.currentPositionMs
        // At the very start of the book: the previous book in the series, as if they were one
        if (index == 0 && position - chapters[0].startPositionMs <= 3_000) {
            seriesContinuation.skipToPreviousBook(playbackState.value.bookId)
            return
        }
        val target = if (position - chapters[index].startPositionMs > 3_000 || index == 0) {
            chapters[index].startPositionMs
        } else {
            chapters[index - 1].startPositionMs
        }
        playbackController.seekTo(target, "Previous chapter")
    }

    fun nextChapter() {
        val chapters = chapters.value
        val index = currentChapterIndex.value
        if (index < 0) return
        // On the last chapter: finish the book and go on to the next in the series
        if (index >= chapters.lastIndex) {
            seriesContinuation.skipToNextBook(playbackState.value.bookId)
            return
        }
        playbackController.seekTo(chapters[index + 1].startPositionMs, "Next chapter")
    }

    fun jumpToChapter(index: Int) {
        val chapter = chapters.value.getOrNull(index) ?: return
        playbackController.seekTo(chapter.startPositionMs, "Chapter list")
        // Picking a chapter means listening to it
        playbackController.resume()
    }

    fun jumpToHistory(positionMs: Long) {
        playbackController.seekTo(positionMs, "History")
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackController.setPlaybackSpeed(speed)
    }

    override fun onCleared() {
        super.onCleared()
        positionUpdateJob?.cancel()
    }

    private companion object {
        /** Set once this screen has started its book, so a restored screen doesn't start it again. */
        const val STARTED_KEY = "started"
    }
}

fun chapterIndexAt(chapters: List<ChapterEntity>, positionMs: Long): Int {
    if (chapters.isEmpty()) return -1
    return chapters.indexOfLast { it.startPositionMs <= positionMs }.coerceAtLeast(0)
}

/** End of a chapter, falling back to the next chapter's start or the book's end if the stored end is missing. */
fun chapterEndMs(chapters: List<ChapterEntity>, index: Int, bookDurationMs: Long): Long {
    val chapter = chapters[index]
    if (chapter.endPositionMs > chapter.startPositionMs) return chapter.endPositionMs
    return chapters.getOrNull(index + 1)?.startPositionMs ?: bookDurationMs
}
