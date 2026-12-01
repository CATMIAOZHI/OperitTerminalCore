package com.ai.assistance.operit.terminal

/**
 * Command events waiting for a slow subscriber, oldest first, kept within [maxChars] so they
 * cannot fill the heap:
 * - a later event that carries nothing (an empty line) is not kept;
 * - a command keeps only its newest waiting screen picture;
 * - past the limit the oldest waiting output goes first, and the command's next output says how
 *   much was skipped (its completion holds the final output, which skipping does not touch);
 * - a command's start and completion always arrive. When only those are left and still over the
 *   limit, the oldest completions leave out their output and screen: the output then only says
 *   so, and [CommandExecutionEvent.outputCut] / [CommandExecutionEvent.screenCut] are set. Nothing
 *   is kept in part: the text is not yet masked here, and a part could hold half of a secret that
 *   masking would no longer recognise.
 * What then remains is about a hundred characters per command whose completion waits; [maxEvents]
 * stops output from piling up, but starts and completions are kept past it.
 */
internal class CommandEventQueue(
    private val maxChars: Long = 1_000_000,
    private val maxEvents: Int = 4_096,
) {
    private class Entry(var event: CommandExecutionEvent?, val key: Pair<String, String>, val kept: Boolean)

    private val entries = ArrayDeque<Entry>()
    /** Commands whose first event was seen and whose completion was not. */
    private val started = HashSet<Pair<String, String>>()
    private val screens = HashMap<Pair<String, String>, Entry>()
    private val skipped = HashMap<Pair<String, String>, Long>()
    /** Waiting completions whose output and screen are worth leaving out, oldest first. */
    private val cuttable = ArrayDeque<Entry>()
    private var chars = 0L
    /** Waiting events that may be left out. */
    private var droppable = 0
    /** Entries emptied (a screen picture replaced by a newer one) and not yet removed. */
    private var holes = 0
    private var delivering = false

    /** Adds [event]; true when no delivery is running and the caller must start one. */
    @Synchronized
    fun offer(event: CommandExecutionEvent): Boolean {
        val key = event.sessionId to event.commandId
        if (started.size > 10_000) started.clear()
        val first = started.add(key)
        if (event.isCompleted) started.remove(key)
        else if (!first && event.outputChunk.isEmpty() && event.screen == null) return false
        val entry = Entry(event, key, kept = first || event.isCompleted)
        if (event.isScreenOnly()) screens.put(key, entry)?.let { old -> if (clear(old)) holes++ }
        entries.addLast(entry)
        chars += event.cost()
        if (!entry.kept) droppable++
        if (event.isCompleted && event.outputChunk.length + (event.screen?.length ?: 0) > MIN_CUT_CHARS) {
            cuttable.addLast(entry)
        }
        if (over()) trim()
        return (!delivering).also { if (it) delivering = true }
    }

    /** The next event to deliver; null, and delivery ends, when none waits. */
    @Synchronized
    fun poll(): CommandExecutionEvent? {
        while (true) {
            val entry = entries.removeFirstOrNull() ?: run { delivering = false; return null }
            if (cuttable.firstOrNull() === entry) cuttable.removeFirst()
            val event = entry.event ?: run { holes--; null } ?: continue
            clear(entry)
            if (event.isCompleted) {
                skipped.remove(entry.key)
                return event
            }
            if (entry.kept || event.outputChunk.isEmpty()) return event
            val count = skipped.remove(entry.key) ?: return event
            val prefix = "[… $count characters of output skipped: printed faster than read …]\n"
            return event.copy(
                outputChunk = prefix + event.outputChunk,
                originalOutputChars = count + event.originalChars(),
                noticeStart = if (event.noticeStart >= 0) prefix.length + event.noticeStart else -1,
                skippedPrefixLength = prefix.length,
                outputCut = true,
            )
        }
    }

    /** Delivery stopped early (its scope was cancelled); a later [offer] starts it again. */
    @Synchronized
    fun stopped() { delivering = false }

    private fun over() = chars > maxChars || entries.size > maxEvents

    private fun trim() {
        if (droppable > 0 || holes > 0) {
            val waiting = entries.iterator()
            while (over() && (droppable > 0 || holes > 0) && waiting.hasNext()) {
                val entry = waiting.next()
                val event = entry.event
                if (event == null) { waiting.remove(); holes--; continue }
                if (entry.kept) continue
                waiting.remove()
                clear(entry)
                if (event.outputChunk.isNotEmpty()) skipped.merge(entry.key, event.originalChars(), Long::plus)
            }
        }
        // Cutting only lowers characters, not the number of events.
        while (chars > maxChars && cuttable.isNotEmpty()) cut(cuttable.removeFirst())
    }

    /** Completion [entry] leaves out its output and screen, saying so. */
    private fun cut(entry: Entry) {
        val event = entry.event ?: return
        val left = listOfNotNull(
            "output (${event.outputChunk.length} characters)".takeIf { event.outputChunk.isNotEmpty() },
            "final screen".takeIf { event.screen != null },
        ).joinToString(" and ")
        val shorter = event.copy(
            // Neutral on purpose: the command did finish, and running it again may repeat what it did.
            outputChunk = "[… this command finished, but its $left could not be kept while waiting to be read. " +
                "Check the files or logs it wrote …]",
            originalOutputChars = 0,
            noticeStart = -1,
            noticeLength = 0,
            skippedPrefixLength = 0,
            screen = null,
            outputCut = event.outputChunk.isNotEmpty(),
            screenCut = event.screen != null,
        )
        chars += shorter.cost() - event.cost()
        entry.event = shorter
    }

    /** Empties [entry]; true when it held an event. */
    private fun clear(entry: Entry): Boolean {
        val event = entry.event ?: return false
        chars -= event.cost()
        if (!entry.kept) droppable--
        entry.event = null
        if (screens[entry.key] === entry) screens.remove(entry.key)
        return true
    }

    private fun CommandExecutionEvent.isScreenOnly() = !isCompleted && outputChunk.isEmpty() && screen != null

    private fun CommandExecutionEvent.originalChars() = originalOutputChars.takeIf { it > 0 } ?: outputChunk.length.toLong()

    /** Characters held, plus a little for the event itself. */
    private fun CommandExecutionEvent.cost(): Long = 32L + outputChunk.length + (screen?.length ?: 0)

    private companion object {
        /** Shorter completions are kept whole: leaving them out would save little. */
        const val MIN_CUT_CHARS = 1_000
    }
}
