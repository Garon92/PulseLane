package cz.garon.pulselane.core

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class AnalysisJsonTest {
    @Test fun `stored format is frozen for a small analysis`() {
        val golden = "{\"format\":\"pulse-analysis-json-v6\",\"analysisVersion\":\"fixture-v1\"," +
            "\"fingerprint\":\"${"ab".repeat(32)}\",\"sampleRate\":11025,\"durationSeconds\":2.5,\"estimatedBpm\":120.0," +
            "\"tempo\":{\"bpm\":120.0,\"phaseSeconds\":0.0625,\"gridDivision\":2,\"confidence\":0.875," +
            "\"octaveAmbiguous\":true,\"alternatives\":[[60.0,4,0.5]]},\"beats\":[[0.5,1.0],[1.0,0.5]],\"bars\":[[0.5,0.25]],\"parts\":[[0.5,2.25,1,0]]," +
            "\"window\":[0.25,2.25],\"playableFloorDb\":-70," +
            "\"energyDb\":[-96,-40,-12],\"onsets\":[[0.5,0.75],[1.0,0.25,0.5],[1.5,1.0,null,1]]," +
            "\"percussion\":[[0.75,0.0625]],\"bass\":[[0.5,0.5,0.25,1]],\"melody\":[]," +
            "\"onsetSounds\":[[0.6,0.3,0.1,0.25,12.5],null,[0.0,0.25,0.75,0.05,null]],\"percussionSounds\":[[0.1,0.2,0.7,0.02,20.0]]," +
            "\"bassSounds\":[null],\"melodySounds\":[]," +
            "\"singing\":[[0.25,2.0]],\"syllables\":[[0.5,0.875],[1.25,0.25]]," +
            "\"boundaryCandidates\":[[1.25,0.125]]}"
        assertEquals(golden, AnalysisJson.write(small()))
        assertEquals(small(), AnalysisJson.read(golden))
    }

    @Test fun `every field survives bit for bit including awkward doubles`() {
        val awkward = listOf(0.1 + 0.2, Double.MIN_VALUE, -0.0, Double.MAX_VALUE, 1e-7, 123456789.98765433, 1.0 / 3)
        val special = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val layer = (awkward + special).mapIndexed { i, value ->
            Onset(i * .1 + 1e-9, value, value.takeIf { i % 2 == 0 }, i % 3 == 0,
                OnsetSound(value, -value, 1.0 / 3, -value, value.takeIf { i % 3 != 2 }).takeIf { i % 4 != 1 })
        }
        val source = small().copy(
            durationSeconds = 241.73287981859412, estimatedBpm = 0.1 + 0.2,
            tempo = TempoEstimate(1.0 / 3, -0.0, 3, Double.MIN_VALUE, false,
                listOf(TempoCandidate(Double.MAX_VALUE, 1, 1e-7), TempoCandidate(97.5, 2, Double.NaN))),
            energyDb = listOf(-96, 0, Int.MIN_VALUE, Int.MAX_VALUE),
            onsets = layer, percussion = layer.reversed(), bass = layer.take(4), melody = layer.drop(4),
            boundaryCandidates = awkward.map { BoundaryCandidate(it, -it) },
            window = SongWindow(Double.MIN_VALUE, 241.73287981859412), playableFloorDb = Int.MIN_VALUE,
            beats = (awkward + special).map { Beat(it, -it) },
            bars = (special + awkward).map { Bar(-it, it) },
            parts = awkward.mapIndexed { i, value -> SongPart(value, -value, listOf(0, 1, Int.MAX_VALUE, Int.MIN_VALUE)[i % 4], i) },
            singing = (awkward + special).map { SungStretch(it, -it) },
            syllables = (special + awkward).map { Onset(it, -it) },
        )
        val text = AnalysisJson.write(source)
        val restored = AnalysisJson.read(text)
        assertEquals(source, restored)
        assertEquals(text, AnalysisJson.write(restored))
        val expected = (awkward + special).map { java.lang.Double.doubleToRawLongBits(it) }
        assertEquals(expected, restored.onsets.map { java.lang.Double.doubleToRawLongBits(it.strength) })
        assertEquals(java.lang.Double.doubleToRawLongBits(-0.0), java.lang.Double.doubleToRawLongBits(restored.tempo!!.phaseSeconds))
    }

    @Test fun `absent optional values and empty layers stay absent`() {
        val legacy = AudioAnalysis(0.0, "0".repeat(64), 11025, null, emptyList(), emptyList())
        val restored = AnalysisJson.read(AnalysisJson.write(legacy))
        assertEquals(legacy, restored)
        assertNull(restored.tempo); assertNull(restored.window); assertNull(restored.playableFloorDb)
        assertEquals("onset-analysis-v1", restored.analysisVersion)
    }

    @Test fun `analyzer output read back generates the same charts`() {
        val analysis = AudioAnalyzer.analyze(band(), RATE)
        // The synthetic band exercises every layer the analyzer can report.
        assertNotNull(analysis.tempo); assertNotNull(analysis.window); assertNotNull(analysis.playableFloorDb)
        for (layer in listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody, analysis.boundaryCandidates))
            assertTrue(layer.isNotEmpty())
        assertTrue(analysis.onsets.any { it.definition != null } && analysis.onsets.any { it.recurringStrike })
        // Task 6.1: the events say what they sound like; not those at the song's edges, and not a new
        // pitch inside one band at an even level, where no band rises (3 of 53 events of one layer here, 0.1-1.2 % in the corpus).
        for (layer in listOf(analysis.onsets, analysis.percussion, analysis.bass, analysis.melody))
            assertTrue("${layer.count { it.sound != null }} of ${layer.size}", layer.count { it.sound != null } >= layer.size * .9)
        // Task 5.1: the bar starts are tracked beats; task 5.2: the parts start on bar starts.
        assertTrue(analysis.bars.isNotEmpty() && analysis.bars.all { bar -> analysis.beats.any { it.timeSeconds == bar.timeSeconds } })
        assertTrue(analysis.parts.isNotEmpty() && analysis.parts.all { part -> analysis.bars.any { it.timeSeconds == part.startSeconds } })
        val text = AnalysisJson.write(analysis)
        val restored = AnalysisJson.read(text)
        assertEquals(analysis, restored)
        assertEquals(text, AnalysisJson.write(restored))
        for (difficulty in Difficulty.values()) for (variant in 0..2) {
            assertEquals(ChartGenerator.generate(analysis, difficulty, variant).toCanonicalJson(),
                ChartGenerator.generate(restored, difficulty, variant).toCanonicalJson())
        }
    }

    @Test fun `files from before the singing, the onset sounds, the bar starts or the parts read without them`() {
        val current = AnalysisJson.write(small())
        val sung = ",\"singing\":[[0.25,2.0]],\"syllables\":[[0.5,0.875],[1.25,0.25]]"
        val text = current.replace(sung, "")
        val silent = small().copy(singing = emptyList(), syllables = emptyList())
        assertEquals(silent, AnalysisJson.read(text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v5")))
        val bands = ",\"onsetSounds\":[[0.6,0.3,0.1,0.25,12.5],null,[0.0,0.25,0.75,0.05,null]],\"percussionSounds\":[[0.1,0.2,0.7,0.02,20.0]]," +
            "\"bassSounds\":[null],\"melodySounds\":[]"
        val plain = silent.copy(onsets = small().onsets.map { it.copy(sound = null) }, percussion = small().percussion.map { it.copy(sound = null) })
        val withoutBands = text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v4").replace(bands, "")
        assertEquals(plain, AnalysisJson.read(withoutBands))
        val withoutParts = withoutBands.replace("pulse-analysis-json-v4", "pulse-analysis-json-v3").replace(",\"parts\":[[0.5,2.25,1,0]]", "")
        assertEquals(plain.copy(parts = emptyList()), AnalysisJson.read(withoutParts))
        val withoutBars = withoutParts.replace("pulse-analysis-json-v3", "pulse-analysis-json-v2").replace(",\"bars\":[[0.5,0.25]]", "")
        assertEquals(plain.copy(bars = emptyList(), parts = emptyList()), AnalysisJson.read(withoutBars))
        // They are written back in the current format.
        assertEquals(current.replace("[[0.5,0.25]]", "[]").replace("[[0.5,2.25,1,0]]", "[]").replace(bands,
            ",\"onsetSounds\":[null,null,null],\"percussionSounds\":[null],\"bassSounds\":[null],\"melodySounds\":[]")
            .replace(sung, ",\"singing\":[],\"syllables\":[]"),
            AnalysisJson.write(AnalysisJson.read(withoutBars)))
    }

    @Test fun `incomplete foreign or non canonical files are refused`() {
        val text = AnalysisJson.write(small())
        val broken = listOf(
            // A stored analysis from before the beats is refused, so it is computed again.
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v1").replace(",\"beats\":[[0.5,1.0],[1.0,0.5]]", "")
                .replace(",\"bars\":[[0.5,0.25]]", "").replace(",\"parts\":[[0.5,2.25,1,0]]", ""),
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v1"),
            // Older formats lack what came later; the current one must have it.
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v2"),
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v3"),
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v4"),
            text.replace(AnalysisJson.FORMAT, "pulse-analysis-json-v5"),
            text.replace(",\"singing\":[[0.25,2.0]]", ""),
            text.replace(",\"syllables\":[[0.5,0.875],[1.25,0.25]]", ""),
            text.replace("[[0.25,2.0]]", "[[0.25,2.0,1]]"),
            text.replace(",\"melodySounds\":[]", ""),
            text.replace("\"percussionSounds\":[[0.1,0.2,0.7,0.02,20.0]]", "\"percussionSounds\":[]"),
            text.replace("\"percussionSounds\":[[0.1,0.2,0.7,0.02,20.0]]", "\"percussionSounds\":[[0.1,0.2,0.7,0.02,20.0],null]"),
            text.replace("[[0.1,0.2,0.7,0.02,20.0]]", "[[0.1,0.2,0.7,0.02]]"),
            text.replace("[[0.1,0.2,0.7,0.02,20.0]]", "[[0.1,0.2,0.7,0.02,20.0,0.0]]"),
            text.replace("[[0.1,0.2,0.7,0.02,20.0]]", "[[0.1,0.2,0.7,null,20.0]]"),
            text.replace(",\"bars\":[[0.5,0.25]]", ""),
            text.replace(",\"parts\":[[0.5,2.25,1,0]]", ""),
            text.replace("[[0.5,0.25]]", "[[0.5,0.25,1]]"),
            text.replace("[[0.5,2.25,1,0]]", "[[0.5,2.25,1]]"),
            text.replace("[[0.5,2.25,1,0]]", "[[0.5,2.25,1.0,0]]"),
            text.replace("[[0.5,1.0],[1.0,0.5]]", "[[0.5,1.0,1],[1.0,0.5]]"),
            text.replace(",\"melody\":[]", ""),
            text.replace("{\"format\"", "{\"extra\":1,\"format\""),
            text + "x",
            text.dropLast(1),
            text.replace("\"sampleRate\":11025", "\"sampleRate\":11025.0"),
            text.replace("[0.5,0.75]", "[0.5,0.75,null]"),
            text.replace("[1.5,1.0,null,1]", "[1.5,1.0,null,0]"),
            text.replace("[0.5,0.75]", "[0.5,0.75,0.5,1,1]"),
            text.replace("[0.25,2.25]", "[2.25,0.25]"),
            text.replace("\"octaveAmbiguous\":true", "\"octaveAmbiguous\":1"),
            text.replace("\"durationSeconds\":2.5", "\"durationSeconds\":\"2.5\""),
            text.replace("\"durationSeconds\":2.5", "\"durationSeconds\":null"),
            text.replace("\"durationSeconds\":2.5", "\"durationSeconds\":.5"),
            text.replace("\"bpm\":120.0", "\"bpm\":120.0,\"bpm\":121.0"),
            "[]",
        )
        for (candidate in broken) {
            assertNotEquals(text, candidate)
            try { AnalysisJson.read(candidate); fail("Accepted: $candidate") } catch (expected: IllegalArgumentException) {}
        }
    }

    @Test fun `json reader handles escapes and rejects malformed numbers`() {
        assertEquals(mapOf("a\"\\/\b\u000C\n\r\t\u00e9" to listOf(true, false, null)),
            JsonText.parse(" {\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00E9\" : [ true , false , null ] } "))
        assertEquals(listOf(JsonNumber("-0.0"), JsonNumber("1.0E-7"), JsonNumber("12e+3")), JsonText.parse("[-0.0,1.0E-7,12e+3]"))
        for (bad in listOf("01", "1.", ".5", "+1", "1e", "-", "[1,]", "{\"a\":1,}", "\"\\x\"", "\"\\u12G4\"", "tru", "\"a\nb\""))
            try { JsonText.parse(bad); fail("Accepted: $bad") } catch (expected: IllegalArgumentException) {}
        try { JsonText.parse("[".repeat(100) + "]".repeat(100)); fail("Accepted deep nesting") }
        catch (expected: IllegalArgumentException) {}
    }

    private fun small() = AudioAnalysis(
        2.5, "ab".repeat(32), 11025, 120.0,
        onsets = listOf(Onset(0.5, 0.75, sound = OnsetSound(0.6, 0.3, 0.1, 0.25, 12.5)), Onset(1.0, 0.25, 0.5),
            Onset(1.5, 1.0, null, true, OnsetSound(0.0, 0.25, 0.75, 0.05, null))),
        boundaryCandidates = listOf(BoundaryCandidate(1.25, 0.125)),
        analysisVersion = "fixture-v1",
        tempo = TempoEstimate(120.0, 0.0625, 2, 0.875, true, listOf(TempoCandidate(60.0, 4, 0.5))),
        energyDb = listOf(-96, -40, -12),
        percussion = listOf(Onset(0.75, 0.0625, sound = OnsetSound(0.1, 0.2, 0.7, 0.02, 20.0))),
        bass = listOf(Onset(0.5, 0.5, 0.25, true)),
        melody = emptyList(),
        window = SongWindow(0.25, 2.25),
        playableFloorDb = -70,
        beats = listOf(Beat(0.5, 1.0), Beat(1.0, 0.5)),
        bars = listOf(Bar(0.5, 0.25)),
        parts = listOf(SongPart(0.5, 2.25, 1, 0)),
        singing = listOf(SungStretch(0.25, 2.0)),
        syllables = listOf(Onset(0.5, 0.875), Onset(1.25, 0.25)),
    )

    /** Silence, then 20 s of kick, off-beat hats, a sustained bass line and a melody, then silence. */
    private fun band(): FloatArray {
        val pcm = FloatArray(24 * RATE)
        val melody = listOf(0, 4, 7, 4, 9, 7, 4, 2)
        for (i in 2 * RATE until 22 * RATE) {
            val t = i.toDouble() / RATE - 2
            val kick = t % .5
            val hat = (t + .25) % .5
            val bassNote = t % 2.0
            val bassHz = if ((t / 2).toInt() % 2 == 0) 55.0 else 73.42
            val melodyNote = t % .5
            val melodyHz = 440 * 2.0.pow(melody[(t / .5).toInt() % melody.size] / 12.0)
            pcm[i] = (.45 * exp(-11 * kick) * sin(2 * PI * 96 * kick) +
                .02 * exp(-90 * hat) * sin(2 * PI * 3200 * hat) +
                .22 * min(1.0, bassNote / .01) * exp(-.6 * bassNote) * sin(2 * PI * bassHz * t) +
                .12 * min(1.0, melodyNote / .03) * exp(-2.5 * melodyNote) * sin(2 * PI * melodyHz * t)).toFloat()
        }
        return pcm
    }

    private companion object {
        const val RATE = 11025
    }
}
