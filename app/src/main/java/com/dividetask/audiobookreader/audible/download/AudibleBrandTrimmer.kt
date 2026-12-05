package com.dividetask.audiobookreader.audible.download

import com.dividetask.audiobookreader.audible.api.AudibleApiClient
import com.dividetask.audiobookreader.debug.AppDebugLog
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Removes Audible's spoken "This is Audible" at the start of a new download and "Audible hopes
 * you have enjoyed this program" at the end. Their exact lengths come from Audible's chapter
 * data (one content-metadata request, in the Audible request log like every other).
 */
@Singleton
class AudibleBrandTrimmer @Inject constructor(
    private val apiClient: AudibleApiClient,
    private val converter: AaxConverter,
    private val debugLog: AppDebugLog
) {
    /** Trims [file] (a converted .m4b/.m4a of [asin]) in place. Never fails the download: on trouble the file stays whole. */
    suspend fun trim(asin: String, file: File) {
        if (file.extension.lowercase() !in setOf("m4b", "m4a")) return
        val result = apiClient.getChapterInfo(asin)
        val info = result.data ?: run {
            debugLog.log("CONV", "No chapter data for $asin — keeping Audible's intro and outro (${result.error ?: result.debugLog.lastOrNull()})")
            return
        }
        val intro = info.brandIntroDurationMs.takeIf { it in 1..MAX_CLIP_MS } ?: 0L
        val outro = info.brandOutroDurationMs.takeIf { it in 1..MAX_CLIP_MS } ?: 0L
        if (intro == 0L && outro == 0L) {
            debugLog.log("CONV", "$asin: Audible lists no intro or outro to remove")
            return
        }
        if (!converter.trimEnds(file, intro, outro)) {
            debugLog.log("CONV", "$asin: couldn't remove the intro and outro — keeping the file whole")
        }
    }

    private companion object {
        /** The spoken clips are a few seconds; anything far longer isn't one. */
        const val MAX_CLIP_MS = 15_000L
    }
}
