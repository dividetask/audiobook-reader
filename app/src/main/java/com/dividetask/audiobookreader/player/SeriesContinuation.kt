package com.dividetask.audiobookreader.player

import com.dividetask.audiobookreader.audible.api.AudibleBook
import com.dividetask.audiobookreader.audible.api.AudibleImages
import com.dividetask.audiobookreader.audible.api.AudiblePerson
import com.dividetask.audiobookreader.audible.download.AaxImporter
import com.dividetask.audiobookreader.audible.download.AudibleDownloadManager
import com.dividetask.audiobookreader.data.db.entity.BookEntity
import com.dividetask.audiobookreader.data.repository.BookRepository
import com.dividetask.audiobookreader.data.repository.HistoryRepository
import com.dividetask.audiobookreader.data.series.SeriesIndex
import com.dividetask.audiobookreader.data.series.SeriesRepository
import com.dividetask.audiobookreader.debug.AppDebugLog
import com.dividetask.audiobookreader.remote.RemoteLibraryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Plays a series as if it were one book: when a book ends (or "next chapter" is pressed on its
 * last chapter) it's marked finished (position and listening history cleared) and the next book
 * in the series starts from the beginning; "previous chapter" at the start of a book goes to the
 * previous book's last chapter. A book that isn't on the phone is downloaded first — from the
 * server if it's there, else from Audible or Libro.fm — and played once it's in the library.
 */
@Singleton
class SeriesContinuation @Inject constructor(
    private val seriesRepository: SeriesRepository,
    private val bookRepository: BookRepository,
    private val historyRepository: HistoryRepository,
    private val remoteLibrary: RemoteLibraryManager,
    private val downloadManager: AudibleDownloadManager,
    private val importer: AaxImporter,
    private val playbackController: PlaybackController,
    private val debugLog: AppDebugLog
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** What the series hand-off is doing, e.g. "Next: Book 2 — downloading from the server"; null when idle. */
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    /** The book reached its end. */
    fun bookFinished(bookId: Long) = start { finishAndAdvance(bookId) }

    /** "Next chapter" on the last chapter: finish this book and go to the next. */
    fun skipToNextBook(bookId: Long) = start {
        debugLog.log("USER", "Next chapter at the end of the book")
        finishAndAdvance(bookId)
    }

    /** "Previous chapter" at the start of the book: the previous book's last chapter. */
    fun skipToPreviousBook(bookId: Long) = start {
        debugLog.log("USER", "Previous chapter at the start of the book")
        val book = bookRepository.getBookById(bookId) ?: return@start
        advance(book, forward = false)
    }

    private fun start(block: suspend () -> Unit) {
        job?.cancel()
        _status.value = null
        job = scope.launch { block() }
    }

    private suspend fun finishAndAdvance(bookId: Long) {
        val book = bookRepository.getBookById(bookId) ?: return
        // Stop it first, and let the player save its last position and listening span, so
        // clearing them below isn't undone a moment later
        withContext(Dispatchers.Main) { playbackController.pause() }
        delay(1_500)
        // Finished: the next listen starts fresh
        bookRepository.updatePosition(bookId, 0, 0)
        historyRepository.clear(bookId)
        debugLog.section("Series: finished ${book.title}")
        debugLog.log("SERIES", "Position and listening history cleared")
        advance(book, forward = true)
    }

    private suspend fun advance(book: BookEntity, forward: Boolean) {
        val index = seriesRepository.index.first()
        val ref = index.forLocal(book)
        val current = ref?.let { range(it.sequence) }
        if (ref == null || current == null) {
            debugLog.log("SERIES", "${book.title}: not in a numbered series — nothing to ${if (forward) "continue with" else "go back to"}")
            return
        }
        // Every numbered book in the series: on the phone, in the series list, on the server
        val local = bookRepository.getAllBooksOnce().filter { it.id != book.id }.mapNotNull { b ->
            index.forLocal(b)?.takeIf { it.seriesAsin == ref.seriesAsin }?.let { r -> range(r.sequence)?.let { b to it } }
        }
        val listed = index.booksBySeries[ref.seriesAsin].orEmpty().mapNotNull { m -> range(m.sequence)?.let { m to it } }
        val numbers = (local.map { it.second.start } + listed.map { it.second.start }).distinct()
        val target = if (forward) numbers.filter { it > current.endInclusive }.minOrNull()
            else numbers.filter { it < current.start }.maxOrNull()
        if (target == null) {
            debugLog.log("SERIES", "${book.title}: no ${if (forward) "next" else "previous"} book in ${ref.seriesTitle}")
            if (forward) _status.value = "No next book in ${ref.seriesTitle}"
            return
        }
        val label = listed.firstOrNull { target in it.second }?.first?.title
            ?: local.firstOrNull { target in it.second }?.first?.title ?: "book ${SeriesIndexNumber.format(target)}"
        debugLog.log("SERIES", "${if (forward) "Next" else "Previous"} in ${ref.seriesTitle}: $label")

        // On the phone: play it
        local.firstOrNull { target in it.second }?.first?.let { next ->
            play(next, forward)
            return
        }

        // Not on the phone: the server first, then Audible, then Libro.fm
        _status.value = "${if (forward) "Next" else "Previous"}: $label — finding it"
        if (!fetch(index, ref.seriesAsin, target, label)) {
            debugLog.log("SERIES", "$label isn't on the server, Audible or Libro.fm")
            _status.value = "No copy of \"$label\" to download"
            return
        }
        // Wait for it to arrive in the library; stop if something else is played meanwhile
        val waitingFor = playbackController.playbackState.value.bookId
        while (true) {
            delay(5_000)
            if (playbackController.playbackState.value.bookId != waitingFor) {
                debugLog.log("SERIES", "Another book was played — not starting $label")
                _status.value = null
                return
            }
            val idx = seriesRepository.index.first()
            val arrived = bookRepository.getAllBooksOnce().firstOrNull { b ->
                idx.forLocal(b)?.takeIf { it.seriesAsin == ref.seriesAsin }?.let { range(it.sequence) }?.contains(target) == true
            }
            if (arrived != null) {
                play(arrived, forward)
                return
            }
        }
    }

    /** Starts downloading the book numbered [target]. False when there's no copy to get. */
    private suspend fun fetch(index: SeriesIndex, seriesAsin: String, target: Double, label: String): Boolean {
        // The server: list it if that hasn't happened yet
        if (remoteLibrary.isConfigured) {
            if (remoteLibrary.files.value.isEmpty()) {
                remoteLibrary.refresh()
                withTimeoutOrNull(30_000) { while (remoteLibrary.isLoading.value || remoteLibrary.files.value.isEmpty()) delay(500) }
            }
            remoteLibrary.files.value.firstOrNull { f ->
                index.forTitle(f.title, f.folder)?.takeIf { it.seriesAsin == seriesAsin }?.let { range(it.sequence) }?.contains(target) == true
            }?.let { file ->
                debugLog.log("SERIES", "Downloading $label from the server: ${file.relPath}")
                _status.value = "Next: $label — downloading from the server"
                remoteLibrary.download(file)
                return true
            }
        }
        val members = index.booksBySeries[seriesAsin].orEmpty().filter { range(it.sequence)?.contains(target) == true }
        // Audible
        members.firstNotNullOfOrNull { m -> index.libraryByAsin[m.asin] }?.let { owned ->
            debugLog.log("SERIES", "Downloading $label from Audible (${owned.asin})")
            _status.value = "Next: $label — downloading from Audible"
            withContext(Dispatchers.Main) {
                downloadManager.queueDownload(AudibleBook(
                    asin = owned.asin, title = owned.title, authors = listOf(AudiblePerson(owned.author)),
                    runtimeLengthMin = owned.runtimeMinutes,
                    productImages = owned.coverUrl?.let { AudibleImages(image500 = it) }
                ))
            }
            return true
        }
        // Libro.fm
        members.firstNotNullOfOrNull { m -> index.libroMatch(m.title) }?.let { libro ->
            debugLog.log("SERIES", "Downloading $label from Libro.fm (${libro.isbn})")
            _status.value = "Next: $label — downloading from Libro.fm"
            importer.downloadLibro(libro)
            return true
        }
        return false
    }

    /** Plays [book] from the beginning (forward) or from its last chapter (back). */
    private suspend fun play(book: BookEntity, forward: Boolean) {
        val start = if (forward) 0L else bookRepository.getChaptersOnce(book.id).lastOrNull()?.startPositionMs ?: 0L
        debugLog.log("SERIES", "Playing ${book.title} from ${start / 1000}s")
        _status.value = null
        withContext(Dispatchers.Main) {
            playbackController.play(book.id, book.fileUri, book.title, book.author, book.coverUri, start)
        }
    }

    /** "3" → 3..3, "1-3" → 1..3; null when unnumbered. */
    private fun range(sequence: String?): ClosedFloatingPointRange<Double>? {
        sequence ?: return null
        RANGE.find(sequence)?.let { m ->
            val lo = m.groupValues[1].toDoubleOrNull()
            val hi = m.groupValues[2].toDoubleOrNull()
            if (lo != null && hi != null && lo <= hi) return lo..hi
        }
        return SeriesIndex.sequenceNumber(sequence)?.let { it..it }
    }

    private object SeriesIndexNumber {
        fun format(n: Double) = if (n % 1.0 == 0.0) n.toLong().toString() else n.toString()
    }

    private companion object {
        val RANGE = Regex("""(\d+(?:\.\d+)?)\s*[-–—]\s*(\d+(?:\.\d+)?)""")
    }
}
