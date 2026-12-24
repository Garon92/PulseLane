package cz.garon.pulselane

import android.app.Application
import java.io.File

class PulseApplication : Application() {
    internal val sleeves by lazy { SleeveStore(this) }
    internal val imports by lazy { ImportMonitor(this) }
    internal data class Selection(val song: LibrarySong, val sleeve: SongSleeve)
    internal var launchSelection: Selection? = null // Only passed across the normal menu → game transition.
    /** Task 8.2: the results asked for the next song; the library moves on to it when it shows again. */
    internal var advanceAfterGame = false

    override fun onCreate() {
        super.onCreate()
        // Capture abandoned temporary files before this process can start a new decode or import.
        val uuid = "[0-9a-fA-F-]{36}"
        val scratch = cacheDir.listFiles().orEmpty().filter {
            it.name.matches(Regex("play-stream-[-0-9]+\\.pcm|pcm-$uuid|pulse-demo-.*\\.wav"))
        } + File(filesDir,"songs").listFiles().orEmpty().filter { it.name.matches(Regex("\\.import-$uuid")) } +
            File(cacheDir, "youtube-imports").listFiles().orEmpty().filter { it.name.matches(Regex(uuid)) }
        if (scratch.isNotEmpty()) Thread({ scratch.forEach { it.deleteRecursively() } }, "Pulse cache cleanup").start()
    }
}
