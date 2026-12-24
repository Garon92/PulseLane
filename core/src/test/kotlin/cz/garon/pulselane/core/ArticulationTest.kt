package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.*

class ArticulationTest {
    @Test fun quietConsonantsOwnTheFollowingStressedVowelsOnAndOffTheBeat() {
        val rate = 11025
        val starts = List(24) { 0.6 + (it / 4) * 2.25 + listOf(0.0, .50, 1.125, 1.75)[it % 4] }
        val pcm = FloatArray(rate*15) { (.028*sin(2*PI*110*it/rate)).toFloat() }
        val noise = Random(381)
        for ((index,time) in starts.withIndex()) {
            val begin = (time*rate).roundToInt()
            val delay = if (index % 2 == 0) .073 else .106
            for (i in 0 until (rate*.28).toInt()) {
                val t = i.toDouble()/rate
                val consonant = .09 * min(1.0,t/.008) * exp(-19*t) * (noise.nextDouble()*2-1)
                val age = max(0.0, t-delay)
                val vowel = .48 * min(1.0,age/.024) * exp(-12*age) * (sin(2*PI*196*age) + .25*sin(2*PI*590*age))
                pcm[begin+i] += (consonant+vowel).toFloat()
            }
        }
        val audio = AudioAnalyzer.analyze(pcm,rate)
        for (level in listOf(Difficulty.NORMAL,Difficulty.EXTREME)) {
            val chart = ChartGenerator.generate(audio,level)
            val taps = chart.notes.map { it.timeSeconds }.distinct()
            val onTime = starts.count { t -> taps.any { abs(it-t) <= .04 } }
            assertTrue("$level recovered $onTime/24 starts: $taps", onTime >= 21)
            assertTrue("$level added too many unaccented events", taps.size <= starts.size + 6)
        }
    }

    @Test fun separateDrumAfterAVoiceAndGenuineRestsSurviveAlignment() {
        val rate=11025
        val starts=listOf(.5,1.5,2.5,4.5,5.5)
        val pcm=FloatArray(rate*7)
        for (start in starts) {
            for (i in 0 until rate/3) {
                val t=i.toDouble()/rate
                val vowel=.23*sin(2*PI*360*t)*min(1.0,t/.025)*exp(-7*t)
                val age=max(0.0,t-.13)
                val kick=.70*sin(2*PI*81*age)*min(1.0,age/.003)*exp(-30*age)
                pcm[(start*rate).roundToInt()+i]=(vowel+kick).toFloat()
            }
        }
        val audio=AudioAnalyzer.analyze(pcm,rate)
        for (start in starts) {
            assertTrue("Missing first sound $start", audio.onsets.any { abs(it.timeSeconds-start) < .035 })
            assertTrue("Collapsed follow-up kick $start", audio.onsets.any { abs(it.timeSeconds-start-.13) < .035 })
        }
        assertFalse(audio.onsets.any { it.timeSeconds in 3.0..4.45 })
    }

    @Test fun aChangingInstrumentalGrooveKeepsDrumsAndOffbeatPianoAtTheirAttacks() {
        val rate = 11025
        val pcm = FloatArray(17 * rate)
        val drums = mutableListOf<Double>()
        val keys = mutableListOf<Double>()
        val noise = Random(133)
        for (section in 0..1) {
            val beat = if (section == 0) .48 else .39
            for (i in 0 until 16) {
                val time = (if (section == 0) .25 else 9.40) + i * beat
                val pianoBreak = i % 8 in 5..6
                if (!pianoBreak) drums += time
                for (j in 0 until (if (pianoBreak) 0 else rate / 5)) {
                    val t = j.toDouble() / rate
                    val sound = if (i % 2 == 0) {
                        .7 * sin(2 * PI * (62 * t + .7 * (1 - exp(-46 * t)))) * exp(-24 * t)
                    } else {
                        .35 * (noise.nextDouble() * 2 - 1) * exp(-37 * t)
                    }
                    pcm[(time * rate).roundToInt() + j] += sound.toFloat()
                }
                if (i % 4 !in 1..2) continue
                val key = time + beat * .5
                keys += key
                for (j in 0 until rate / 3) {
                    val t = j.toDouble() / rate
                    val pitch = if (i % 4 == 1) 440 else 523
                    val phase = 2 * PI * pitch * t
                    val tone = .43 * (sin(phase) + .35 * sin(phase * 2)) *
                        min(1.0, t / .018) * exp(-10 * t)
                    pcm[(key * rate).roundToInt() + j] += tone.toFloat()
                }
            }
        }
        val analysis = AudioAnalyzer.analyze(pcm, rate)
        val accents = drums + keys
        for (level in listOf(Difficulty.NORMAL, Difficulty.EXTREME)) {
            val heads = ChartGenerator.generate(analysis, level).notes.map { it.timeSeconds }.distinct()
            val drumHits = drums.count { drum -> heads.any { abs(it - drum) <= .035 } }
            val melodyHits = keys.count { key -> heads.any { abs(it - key) <= .04 } }
            val unmarked = heads.count { head -> accents.none { abs(it - head) <= .04 } }
            assertTrue("$level kept $drumHits of ${drums.size} drum strokes", drumHits >= 18)
            assertTrue("$level kept $melodyHits of 16 offbeat keys", melodyHits >= if (level == Difficulty.EXTREME) 10 else 2)
            assertTrue("$level added $unmarked heads between real attacks", unmarked <= 2)
            assertFalse(heads.any { it in 8.0..9.30 })
        }
    }

    @Test fun localPulseRequiresRepetitionAndNeverCreatesEvents() {
        val pulse = List(64) { Onset(.12 + .25*it,.7,.75) }
        val a=AudioAnalysis(16.0,"a3".repeat(32),11025,120.0,pulse,emptyList(),
            tempo=TempoEstimate(120.0,.12,2,.48,false,emptyList()))
        val ranks=PhrasePulse(a)
        val aligned=Onset(8.12,.5,.45)
        val between=Onset(8.21,.5,.45)
        assertTrue(ranks.weight(aligned,Difficulty.NORMAL,false)>ranks.weight(between,Difficulty.NORMAL,false)*1.5)
        assertTrue(ranks.weight(between,Difficulty.NORMAL,true)>ranks.weight(between,Difficulty.NORMAL,false))
        val gap=a.copy(onsets=pulse.filter { it.timeSeconds !in 4.0..12.0 })
        assertFalse(ChartGenerator.generate(gap,Difficulty.EXTREME).notes.any { it.timeSeconds in 4.0..12.0 })
        assertEquals("tile-gesture-score-v4", HoldGame.scoringVersionFor(ChartGenerator.generate(a,Difficulty.NORMAL)
            .copy(algorithmVersion="balanced-layers-v11")))
    }
}
