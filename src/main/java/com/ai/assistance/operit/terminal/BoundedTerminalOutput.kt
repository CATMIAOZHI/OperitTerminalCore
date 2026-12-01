package com.ai.assistance.operit.terminal

internal fun terminalOmissionNotice(count: Long) = "[… $count characters omitted …]"

internal data class TerminalOutputPreview(val text: String, val noticeStart: Int = -1, val noticeLength: Int = 0) {
    fun localized(notice: String): String =
        text.replaceRange(noticeStart, noticeStart + noticeLength, "\n$notice\n")

    companion object {
        fun shortened(head: CharSequence, end: Int, tail: CharSequence, start: Int, original: Long): TerminalOutputPreview {
            val first = if (end > 0 && head[end - 1].isHighSurrogate()) end - 1 else end
            val last = if (start < tail.length && tail[start].isLowSurrogate()) start + 1 else start
            val notice = "\n${terminalOmissionNotice(original - first - (tail.length - last))}\n"
            val text = buildString(first + notice.length + tail.length - last) {
                append(head, 0, first)
                append(notice)
                append(tail, last, tail.length)
            }
            return TerminalOutputPreview(text, first, notice.length)
        }
    }
}

/** Retains the start and end of a text stream. Small writes share the same character storage. */
class BoundedTerminalOutput(private val limit: Int = 64_000) {
    private companion object { val EMPTY_RING = CharArray(0) }
    private val headLimit = limit / 4
    private val tailLimit = limit - headLimit
    private var head = StringBuilder()
    private var headSealed = false
    private var ring = EMPTY_RING
    private var writeAt = 0
    private var tailSize = 0
    var total = 0L
        private set
    val length: Int get() = head.length + tailSize
    internal val headLength: Int get() = head.length
    val omitted: Long get() = total - length

    init { require(limit > 0) }

    fun append(text: CharSequence, start: Int = 0, end: Int = text.length) {
        require(start in 0..end && end <= text.length)
        total += end - start
        val split = if (headSealed) start else start + minOf(end - start, headLimit - head.length)
        head.append(text, start, split)
        val count = minOf(end - split, tailLimit)
        if (count == 0) return
        val needed = minOf(tailLimit, tailSize + count)
        if (ring.size < needed) {
            val grown = CharArray(minOf(tailLimit, maxOf(64, needed, ring.size * 2)))
            // Wrapping only occurs once a write exceeds the maximum size.
            ring.copyInto(grown, endIndex = tailSize)
            ring = grown
            writeAt = tailSize
        }
        for (i in end - count until end) {
            ring[writeAt++] = text[i]
            if (writeAt == ring.size) writeAt = 0
        }
        tailSize = needed
    }

    fun suffix(count: Int): String {
        val n = minOf(count, length)
        val fromRing = minOf(n, tailSize)
        if (n == 0) return ""
        if (fromRing == 0) return head.substring(head.length - n)
        val from = (writeAt - fromRing + ring.size) % ring.size
        if (fromRing == n && from + n <= ring.size) return String(ring, from, n)
        return buildString(n) {
            if (fromRing < n) append(head, head.length - (n - fromRing), head.length)
            val first = minOf(fromRing, ring.size - from)
            append(ring, from, first)
            append(ring, 0, fromRing - first)
        }
    }

    fun preview(max: Int = limit): String = modelPreview(max).text

    internal fun modelPreview(max: Int = limit): TerminalOutputPreview {
        val budget = minOf(max, limit)
        if (omitted == 0L && length <= budget) return TerminalOutputPreview(suffix(length))
        val first = minOf(head.length, budget / 4)
        val last = minOf(if (omitted > 0) tailSize else length - first, budget - first)
        val tail = suffix(last)
        return TerminalOutputPreview.shortened(head, first, tail, 0, total)
    }

    /** Completion replaces the incremental transcript. Generated notices never become command text. */
    fun append(event: CommandExecutionEvent, separator: String = "") {
        val text = event.outputChunk
        if (text.isEmpty()) return
        if (event.isCompleted) clear() else if (length != 0) append(separator)
        val prefix = event.skippedPrefixLength
        if (prefix > 0) appendGap(0)
        if (event.noticeStart >= 0) {
            append(text, prefix, event.noticeStart)
            appendGap(0)
            append(text, event.noticeStart + event.noticeLength)
        } else append(text, prefix)
        if (prefix > 0 || event.noticeStart >= 0)
            total += event.originalOutputChars - (text.length - prefix - event.noticeLength)
    }

    internal fun appendGap(count: Long) {
        headSealed = true
        // Only text after the last gap is contiguous with the true end of the stream.
        tailSize = 0
        writeAt = 0
        total += count
    }

    /** Both streams use the same budget, so their retained ends determine the combined ends. */
    fun append(other: BoundedTerminalOutput) {
        require(limit == other.limit && this !== other)
        append(other.head)
        append(other.suffix(other.tailSize))
        total += other.omitted
    }

    fun clear() {
        if (head.capacity() > 256) head = StringBuilder() else head.setLength(0)
        headSealed = false
        ring = EMPTY_RING
        writeAt = 0
        tailSize = 0
        total = 0
    }
}
