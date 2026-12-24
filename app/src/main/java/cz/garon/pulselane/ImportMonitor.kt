package cz.garon.pulselane

import android.content.Context
import android.os.Looper

/** Main-thread state shared by the service and whichever library Activity is visible. */
internal class ImportMonitor(context: Context) {
    data class State(
        val running: Boolean = false,
        val cancelling: Boolean = false,
        val message: String = "",
        val waiting: Int = 0,
        val songId: String? = null,
        val revision: Long = 0,
        val downloading: Boolean = false,
        val processing: Boolean = false,
        val prefetched: Int = 0,
        /** Task 8.3: the step of the song being imported, for the import card; null when nothing runs. */
        val step: ImportStep? = null,
    )

    private val preferences = context.getSharedPreferences("import_state", Context.MODE_PRIVATE)
    var state = State(message = if (preferences.getBoolean("running", false))
        context.getString(R.string.import_previous_stopped) else "")
        private set
    private val listeners = linkedSetOf<(State) -> Unit>()

    init { preferences.edit().putBoolean("running", false).apply() }

    fun observe(listener: (State) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        listeners.add(listener)
        listener(state)
    }

    fun remove(listener: (State) -> Unit) { listeners.remove(listener) }

    fun publish(next: State) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (next.running != state.running) preferences.edit().putBoolean("running", next.running).apply()
        state = next
        listeners.toList().forEach { it(next) }
    }
}
