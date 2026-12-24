package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class BalanceAndLoudnessTest {
    private val rate = 44100
    private fun tone(amp: Double, seconds: Double = 1.0, stereo: Boolean = true): ByteBuffer {
        val frames = (rate * seconds).toInt()
        return ByteBuffer.allocate(frames * if (stereo) 4 else 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (i in 0 until frames) {
                val sample = (amp * 32767 * sin(2 * PI * 997 * i / rate)).roundToInt().toShort()
                putShort(sample)
                if (stereo) putShort((-sample).toShort()) // stereo power survives phase cancellation
            }
            flip()
        }
    }

    @Test fun gatedStereoMeasurementMatchesReferenceAndKeepsDynamics() {
        val quiet = TrackLoudness(rate)
        val loud = TrackLoudness(rate)
        repeat(4) {
            quiet.addPcm(tone(.1), 2, 2, false, false)
            loud.addPcm(tone(.4), 2, 2, false, false)
        }
        assertEquals(-20.0, quiet.integratedLufs()!!, .2)
        assertEquals(12.041, loud.integratedLufs()!! - quiet.integratedLufs()!!, .01)
        assertEquals(4.0, quiet.playbackGain() / loud.playbackGain(), .01)
        repeat(4) { quiet.addPcm(tone(.0005), 2, 2, false, false) }
        assertEquals(-20.0, quiet.integratedLufs()!!, .35)
        val silence = TrackLoudness(rate)
        silence.addPcm(tone(0.0), 2, 2, false, false)
        assertNull(silence.integratedLufs())
        assertEquals(1.0, silence.playbackGain(), 0.0)
    }

    @Test fun oneDecodedPeakLimitsGainAndChunkSizesDoNotChangeIt() {
        val all = tone(.035)
        all.putShort(200, 32767)
        val whole = TrackLoudness(rate)
        whole.addPcm(all, 2, 2, false, false)
        val split = TrackLoudness(rate)
        while (all.hasRemaining()) {
            val slice = all.slice()
            slice.limit(min(slice.remaining(), 884))
            split.addPcm(slice, 2, 2, false, false)
            all.position(all.position() + slice.limit())
        }
        assertEquals(.89125, split.playbackGain(), .0001)
        assertEquals(whole.integratedLufs()!!, split.integratedLufs()!!, .00001)
    }

    @Test fun sparseMeasuredMelodyIsRetainedAndRestStaysEmpty() {
        val r = 11025
        val pcm = FloatArray(r*24) { i ->
            val t = i.toDouble()/r
            if (t < 8 || t >= 16) 0f else {
                val phrase = t-8
                val pitch = doubleArrayOf(220.0, 330.0, 440.0, 275.0)[(phrase*4).toInt()%4]
                (.14 * sin(2 * PI * pitch * (phrase % .25))).toFloat()
            }
        }
        val a = AudioAnalyzer.analyze(pcm, r)
        assertTrue("Measured pitch changes", a.melody.count { it.timeSeconds in 8.1..15.9 } >= 23)
        val withSparseDrums = a.copy(onsets = listOf(Onset(8.0,.9),Onset(12.0,.9)), percussion = emptyList())
        val notes = ChartGenerator.generate(withSparseDrums, Difficulty.EXTREME).notes
        assertTrue(notes.size > 16)
        assertTrue(notes.all { it.timeSeconds in 7.95..16.05 })
        val steady = AudioAnalyzer.analyze(FloatArray(6*r) { (.1*sin(2*PI*300*it/r)).toFloat() }, r)
        assertFalse((steady.bass + steady.melody).any { it.timeSeconds in .25..5.75 })
    }

    @Test fun extremePhraseBudgetIncludesDoubleHitsAndLongSongAllowance() {
        val a = AudioAnalysis(240.0, "35".repeat(32), 11025, 125.0,
            List(1920) { Onset(it * .125, .8) }, emptyList())
        val chart = ChartGenerator.generate(a, Difficulty.EXTREME)
        // Task 7.2: the phrase budget is the target density of the stage of its first note (DensityTargets).
        for ((phrase, notes) in chart.notes.groupBy { (it.timeSeconds / 8).toInt() }) {
            val first = notes.minBy { it.timeSeconds }
            assertTrue(notes.size <= PhraseBalance.budget(a, 8.0, phrase, Difficulty.EXTREME, first.stage, chart.stages.size))
        }
        assertTrue(PhraseBalance.budget(a.copy(durationSeconds = 600.0),8.0,2,Difficulty.EXTREME,2,5) <
            PhraseBalance.budget(a.copy(durationSeconds = 120.0),8.0,2,Difficulty.EXTREME,2,5))
    }
}
