package cz.garon.pulselane.core

import kotlin.math.*

/** Veto a bass onset only when the preceding waveform already predicts its continuation.
 * Unlike a short RMS rise, this also recognizes interference between held low pitches.
 * Prediction is conservative: silence, an ill-conditioned fit or a new sound keeps the event.
 */
internal class BassContinuity(pcm: FloatArray, rate: Int) {
    private val stride = max(1, (rate / 690.0).roundToInt())
    private val step = stride.toDouble() / rate
    private val samples = DoubleArray(pcm.size / stride) { i ->
        var sum = 0.0
        for (j in 0 until stride) sum += pcm[i * stride + j]
        sum / stride
    }
    private val history = (.080 / step).toInt()
    // A soft bass front may be timed near its crest. Learn strictly before that
    // front so a newly established tone cannot explain away its own entry.
    private val lead = (.060 / step).toInt()
    private val future = (.120 / step).toInt()
    private val cache = HashMap<Int, Boolean>()

    fun continuesAt(time: Double): Boolean {
        val at = (time / step).toInt()
        return cache.getOrPut(at) { predictable(at - lead) }
    }

    private fun predictable(at: Int): Boolean {
        val order = 10
        if (at < history || at + future > samples.size || history <= order || future < 2) return false
        val start = at - history
        var power = 0.0
        for (i in start until at) power += samples[i] * samples[i]
        power /= history
        if (power < 1e-10) return false
        val scale = sqrt(power)
        val z = DoubleArray(history + future) { samples[start + it] / scale }
        val matrix = Array(order) { DoubleArray(order) }
        val rhs = DoubleArray(order)
        val count = history - order
        for (i in order until history) {
            for (j in 0 until order) {
                val x = z[i - j - 1]
                rhs[j] += x * z[i] / count
                for (k in 0..j) matrix[j][k] += x * z[i - k - 1] / count
            }
        }
        // Ridge-regularized Cholesky solve, fixed order and no platform-dependent solver.
        for (j in 0 until order) {
            matrix[j][j] += 1e-7
            for (k in 0..j) {
                var value = matrix[j][k]
                for (p in 0 until k) value -= matrix[j][p] * matrix[k][p]
                if (k == j) {
                    if (!value.isFinite() || value <= 0) return false
                    matrix[j][k] = sqrt(value)
                } else matrix[j][k] = value / matrix[k][k]
            }
        }
        val coefficients = DoubleArray(order)
        for (j in 0 until order) {
            var value = rhs[j]
            for (k in 0 until j) value -= matrix[j][k] * coefficients[k]
            coefficients[j] = value / matrix[j][j]
        }
        for (j in order - 1 downTo 0) {
            var value = coefficients[j]
            for (k in j + 1 until order) value -= matrix[k][j] * coefficients[k]
            coefficients[j] = value / matrix[j][j]
        }
        var error = 0.0
        var actualPower = 0.0
        for (i in history until z.size) {
            val actual = z[i]
            var predicted = 0.0
            for (j in 0 until order) predicted += coefficients[j] * z[i - j - 1]
            if (!predicted.isFinite() || abs(predicted) > 100) return false
            error += (predicted - actual) * (predicted - actual)
            actualPower += actual * actual
            z[i] = predicted
        }
        return actualPower > 1e-8 && error / actualPower < .005
    }
}
