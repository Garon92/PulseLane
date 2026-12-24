package cz.garon.pulselane

/**
 * Task 8.3: background work that could starve a game of the processor (an import's decoding, analysis and mapping, the
 * library's map conversion) waits while a game is on screen, at its next cancellation check, and goes on after it.
 */
internal object PlayGate {
    private val lock = Object()
    private var holders = 0

    /** A game came on screen. */
    fun hold() = synchronized(lock) { holders++ }

    /** A game left the screen. */
    fun release() = synchronized(lock) { holders = maxOf(0, holders - 1); lock.notifyAll() }

    val held: Boolean get() = synchronized(lock) { holders > 0 }

    /**
     * Blocks while a game is on screen; returns as soon as [cancelled] says the work is no longer wanted. Never inside the
     * library's publication lock: the game on screen needs that lock itself (its song, its timing log), so a check made
     * there answers at once and the work waits at its next check outside the lock.
     */
    fun awaitFree(cancelled: () -> Boolean) {
        if (SongRepository.holdsPublication()) return
        synchronized(lock) {
            while (holders > 0 && !cancelled()) lock.wait(250)
        }
    }

    /** [cancelled] that also waits for the game to leave the screen first. */
    fun gated(cancelled: () -> Boolean): () -> Boolean = { awaitFree(cancelled); cancelled() }
}
