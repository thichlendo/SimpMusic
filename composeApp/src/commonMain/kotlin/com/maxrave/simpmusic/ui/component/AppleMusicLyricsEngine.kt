package com.maxrave.simpmusic.ui.component

import com.maxrave.common.AppleMusicKaraokeConfig
import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.extension.decodeHtmlEntities
import com.maxrave.simpmusic.extension.parseRichSyncWords
import kotlin.math.roundToLong

data class TimedWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
}

data class PreparedLyricLine(
    val id: String,
    val originalLineIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val rawText: String,
    val words: List<TimedWord>,
    val hasWordTimings: Boolean = false,
    val isInterlude: Boolean = false,
)

/**
 * Pure functions powering Apple Music lyrics preparation, word timing interpolation,
 * O(log N) binary search active-line lookup, and continuous word progress.
 */
object AppleMusicLyricsEngine {
    private val WHITESPACE_SPLIT = Regex("""\s+""")

    /**
     * Distributes `[startMs, endMs]` across non-blank words in [text] proportionally to each word's
     * character count (ignoring redundant whitespace).
     */
    fun interpolateLineWords(
        text: String,
        startMs: Long,
        endMs: Long,
    ): List<TimedWord> {
        val decoded = decodeHtmlEntities(text).trim()
        if (decoded.isEmpty()) return emptyList()
        val tokens = decoded.split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        val safeEnd = maxOf(endMs, startMs + tokens.size.toLong() * 80L)
        val totalSpan = (safeEnd - startMs).coerceAtLeast(1L)
        val totalChars = tokens.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)

        var accumChars = 0
        var prevEnd = startMs
        return List(tokens.size) { idx ->
            val token = tokens[idx]
            val weight = token.length.coerceAtLeast(1)
            val wStart = prevEnd
            val wEnd =
                if (idx == tokens.lastIndex) {
                    safeEnd
                } else {
                    accumChars += weight
                    val frac = accumChars.toDouble() / totalChars.toDouble()
                    (startMs + (totalSpan * frac).roundToLong()).coerceIn(wStart + 1L, safeEnd)
                }
            prevEnd = wEnd
            TimedWord(text = token, startMs = wStart, endMs = wEnd)
        }
    }

    /**
     * Converts raw lyrics into immutable [PreparedLyricLine] entries with word timings (either parsed
     * from `RICH_SYNCED` or character-interpolated for `LINE_SYNCED`) plus intro / interlude dots
     * wherever silence exceeds [AppleMusicKaraokeConfig.INTERLUDE_MIN_GAP_MS] (`5000ms`).
     */
    fun prepareLines(
        lines: List<Line>?,
        syncType: String?,
        trackDurationMs: Long = 0L,
    ): List<PreparedLyricLine> {
        val raw = lines.orEmpty()
        if (raw.isEmpty()) return emptyList()

        val parsedTimes = raw.map { it.startTimeMs.toLongOrNull() }
        val distinctTimestamps = parsedTimes.filterNotNull().distinct().size
        val isSynced = distinctTimestamps > 1 && (syncType == "LINE_SYNCED" || syncType == "RICH_SYNCED")

        if (!isSynced) {
            return raw.mapIndexed { idx, line ->
                val clean = decodeHtmlEntities(line.words).trim()
                val words =
                    clean.split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }.map {
                        TimedWord(text = it, startMs = 0L, endMs = 0L)
                    }
                PreparedLyricLine(
                    id = "unsynced_$idx",
                    originalLineIndex = idx,
                    startMs = 0L,
                    endMs = 0L,
                    rawText = clean,
                    words = words,
                    isInterlude = false,
                )
            }
        }

        // Pair valid timed lines sorted ascending by startTimeMs while retaining original index for translations
        data class IndexedRaw(val origIdx: Int, val line: Line, val startMs: Long)
        val sortedRaw =
            raw.mapIndexedNotNull { idx, line ->
                val ts = line.startTimeMs.toLongOrNull() ?: return@mapIndexedNotNull null
                IndexedRaw(idx, line, ts)
            }.sortedBy { it.startMs }

        if (sortedRaw.isEmpty()) return emptyList()

        val result = ArrayList<PreparedLyricLine>(sortedRaw.size + 4)

        // Intro interlude (> 5000ms before first line)
        val firstStart = sortedRaw.first().startMs
        if (firstStart > AppleMusicKaraokeConfig.INTERLUDE_MIN_GAP_MS) {
            result.add(
                PreparedLyricLine(
                    id = "interlude_intro",
                    originalLineIndex = -1,
                    startMs = 0L,
                    endMs = firstStart,
                    rawText = "...",
                    words = emptyList(),
                    isInterlude = true,
                ),
            )
        }

        for (i in sortedRaw.indices) {
            val item = sortedRaw[i]
            val nextStart = sortedRaw.getOrNull(i + 1)?.startMs
            val explicitEnd = item.line.endTimeMs.toLongOrNull()?.takeIf { it > item.startMs }

            val richParsed =
                if (syncType == "RICH_SYNCED") {
                    parseRichSyncWords(item.line.words, item.line.startTimeMs, item.line.endTimeMs)
                } else {
                    null
                }

            val lineEndMs =
                when {
                    explicitEnd != null -> if (nextStart != null) minOf(explicitEnd, nextStart) else explicitEnd
                    nextStart != null -> nextStart
                    trackDurationMs > item.startMs -> trackDurationMs
                    else -> item.startMs + DEFAULT_LAST_LINE_DURATION_MS
                }

            val hasRichWords = richParsed != null && richParsed.words.isNotEmpty()
            val timedWords =
                if (hasRichWords) {
                    val rw = richParsed!!.words
                    List(rw.size) { wIdx ->
                        val w = rw[wIdx]
                        val wEnd =
                            when {
                                wIdx < rw.lastIndex -> maxOf(w.startTimeMs + 1L, rw[wIdx + 1].startTimeMs)
                                lineEndMs > w.startTimeMs -> lineEndMs
                                else -> w.startTimeMs + DEFAULT_LAST_WORD_DURATION_MS
                            }
                        TimedWord(text = w.text, startMs = w.startTimeMs, endMs = wEnd)
                    }
                } else {
                    interpolateLineWords(item.line.words, item.startMs, lineEndMs)
                }

            val actualEndMs =
                maxOf(
                    lineEndMs,
                    timedWords.lastOrNull()?.endMs ?: item.startMs,
                )

            val plainText =
                if (timedWords.isNotEmpty()) {
                    timedWords.joinToString(" ") { it.text }
                } else {
                    decodeHtmlEntities(item.line.words).trim()
                }

            result.add(
                PreparedLyricLine(
                    id = "line_${item.origIdx}_${item.startMs}",
                    originalLineIndex = item.origIdx,
                    startMs = item.startMs,
                    endMs = actualEndMs,
                    rawText = plainText,
                    words = timedWords,
                    hasWordTimings = hasRichWords,
                    isInterlude = false,
                ),
            )

            // Mid-song instrumental interlude (> 5000ms gap between actual line end and next line start)
            if (nextStart != null) {
                val silenceStart = explicitEnd ?: actualEndMs
                val gap = nextStart - silenceStart
                if (gap > AppleMusicKaraokeConfig.INTERLUDE_MIN_GAP_MS) {
                    result.add(
                        PreparedLyricLine(
                            id = "interlude_${item.origIdx}_$silenceStart",
                            originalLineIndex = -1,
                            startMs = silenceStart,
                            endMs = nextStart,
                            rawText = "...",
                            words = emptyList(),
                            isInterlude = true,
                        ),
                    )
                }
            }
        }
        return result
    }

    fun effectivePositionMs(
        positionMs: Long,
        lyricsOffsetMs: Long = 0L,
    ): Long = (positionMs - lyricsOffsetMs).coerceAtLeast(0L)

    /**
     * Pure O(log N) binary search mapping [currentTimeMs] (compensated by [lyricsOffsetMs]) to the
     * active index in [lines]. Returns `-1` when [lines] is empty or before the first line.
     */
    fun findActiveLineIndex(
        lines: List<PreparedLyricLine>,
        currentTimeMs: Long,
        lyricsOffsetMs: Long = 0L,
    ): Int {
        val effectiveMs = effectivePositionMs(currentTimeMs, lyricsOffsetMs)
        if (lines.isEmpty()) return -1
        if (effectiveMs < lines[0].startMs) return -1
        var lo = 0
        var hi = lines.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].startMs <= effectiveMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    fun computeWordProgress(
        word: TimedWord,
        effectiveTimeMs: Long,
        lyricsOffsetMs: Long = 0L,
    ): Float {
        val dur = word.durationMs.toFloat()
        return ((effectiveTimeMs - lyricsOffsetMs - word.startMs).toFloat() / dur).coerceIn(0f, 1f)
    }

    private const val DEFAULT_LAST_LINE_DURATION_MS = 4_000L
    private const val DEFAULT_LAST_WORD_DURATION_MS = 600L
}
