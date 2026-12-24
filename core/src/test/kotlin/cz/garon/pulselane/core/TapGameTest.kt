package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class TapGameTest {
    @Test fun `inclusive early and late boundaries give the documented grades`() {
        val cases = listOf(0.0 to Judgement.PERFECT_PLUS, 0.040 to Judgement.PERFECT_PLUS,
            0.040001 to Judgement.PERFECT, 0.080 to Judgement.PERFECT,
            0.080001 to Judgement.GREAT, 0.140 to Judgement.GREAT)
        for ((offset, expected) in cases) for (sign in listOf(-1, 1)) {
            val game = TapGame(chart(Note(1.0, 1, 0)))
            val hit = game.tap(1, 1.0 + offset * sign)!!
            assertEquals("offset=$offset sign=$sign", expected, hit.judgement)
            assertEquals(offset * sign, hit.deltaSeconds, 1e-12)
            assertEquals(expected, game.judgementAt(0))
        }
    }

    @Test fun `outside the window cannot steal a note and exact late boundary is not a miss`() {
        val early = TapGame(chart(Note(1.0, 0, 0)))
        assertNull(early.tap(0, 0.859999))
        assertNull(early.judgementAt(0))
        assertEquals(1, early.strayTapCount)
        assertEquals(Judgement.PERFECT_PLUS, early.tap(0, 1.0)!!.judgement)

        val late = TapGame(chart(Note(1.0, 0, 0)))
        assertEquals(0, late.advance(1.140))
        assertEquals(Judgement.GREAT, late.tap(0, 1.140)!!.judgement)
        assertEquals(0, late.advance(5.0))

        val missed = TapGame(chart(Note(1.0, 0, 0)))
        assertEquals(1, missed.advance(1.140001))
        assertEquals(Judgement.MISS, missed.judgementAt(0))
        assertNull(missed.tap(0, 1.0))
        assertEquals(1, missed.missCount)
        assertEquals(0, missed.advance(8.0))
        assertEquals(0, missed.advance(1.0))
    }

    @Test fun `earliest eligible note wins instead of the nearest future note`() {
        val game = TapGame(chart(Note(1.0, 0, 0), Note(1.1, 0, 0)))
        assertEquals(0, game.tap(0, 1.09)!!.noteIndex)
        assertEquals(1, game.tap(0, 1.09)!!.noteIndex)
        assertNull(game.tap(0, 1.09))
        assertEquals(2, game.judgedNotes)
        assertEquals(1, game.strayTapCount)
    }

    @Test fun `wrong lane keeps the note pending and penalizes score and accuracy`() {
        val game = TapGame(chart(Note(1.0, 1, 0)))
        assertNull(game.tap(0, 1.0))
        assertNull(game.judgementAt(0))
        assertEquals(0, game.score)
        assertEquals(Judgement.PERFECT_PLUS, game.tap(1, 1.0)!!.judgement)
        val result = game.finish()
        assertEquals(500_000, result.score)
        assertEquals(50.0, result.accuracyPercent, 0.0)
        assertEquals(1, result.maxCombo)
        assertEquals(1, result.strayTapCount)
        assertEquals(0, result.missCount)
        assertEquals(Medal.BRONZE, result.medal)
    }

    @Test fun `mixed chord grades have identical score regardless of pointer delivery order`() {
        val notes = (1..9).map { Note(it.toDouble(), 0, 0) } + listOf(Note(10.0, 0, 0), Note(10.0, 2, 0))
        fun play(reverse: Boolean): GameResult {
            val game = TapGame(chart(*notes.toTypedArray()))
            for (i in 1..9) game.tap(0, i.toDouble())
            assertEquals(1, game.multiplier)
            if (reverse) {
                game.tap(2, 10.1)
                game.tap(0, 10.0)
            } else {
                game.tap(0, 10.0)
                assertEquals("Chord commits only when both notes resolve", 9, game.combo)
                game.tap(2, 10.1)
            }
            assertEquals(11, game.combo)
            assertEquals(2, game.multiplier)
            return game.finish()
        }
        val a = play(false)
        assertEquals(a, play(true))
        assertEquals(954_545, a.score) // (9 * 1000 + 1000 + 500) / (11 * 1000).
        assertEquals(10, a.perfectPlusCount)
        assertEquals(1, a.greatCount)
    }

    @Test fun `missed chord member resets combo without losing credit for the other member`() {
        val game = TapGame(chart(Note(1.0, 0, 0), Note(2.0, 0, 0), Note(2.0, 2, 0), Note(3.0, 1, 0)))
        game.tap(0, 1.0)
        game.tap(2, 2.0)
        assertEquals(1, game.combo)
        assertEquals(1, game.advance(2.2))
        assertEquals(0, game.combo)
        game.tap(1, 3.0)
        val result = game.finish()
        assertEquals(750_000, result.score)
        assertEquals(75.0, result.accuracyPercent, 0.0)
        assertEquals(3, result.perfectPlusCount)
        assertEquals(1, result.missCount)
        assertEquals(1, result.maxCombo)
    }

    @Test fun `out of order delivery inside the input watermark preserves the same result`() {
        val notes = (0 until 35).map { Note(1.0 + it * 0.1, it % 3, 0) }
        val ordered = TapGame(chart(*notes.toTypedArray()))
        val shuffled = TapGame(chart(*notes.toTypedArray()))
        notes.forEach { ordered.tap(it.lane, it.timeSeconds) }
        for (batch in notes.chunked(2)) {
            batch.reversed().forEach { shuffled.tap(it.lane, it.timeSeconds) }
            shuffled.advance(batch.last().timeSeconds - 0.1)
        }
        assertEquals(ordered.finish(), shuffled.finish())
        assertEquals(1_000_000, shuffled.score)
    }

    @Test fun `expired pending predecessor does not block later input or become an implicit watermark`() {
        val game = TapGame(chart(Note(1.0, 0, 0), Note(1.3, 0, 0)))
        assertEquals(1, game.tap(0, 1.3)!!.noteIndex)
        assertEquals(0, game.score) // Later group waits for earlier outcome, not input order.
        assertNull(game.judgementAt(0))
        assertEquals(0, game.tap(0, 1.0)!!.noteIndex)
        assertEquals(1_000_000, game.finish().score)
    }

    @Test fun `render rate and frame grouping cannot change timestamped replay results`() {
        val notes = (0 until 40).map { Note(1.0 + it * 0.25, it % 3, 0) }
        val events = notes.mapIndexedNotNull { index, note ->
            if (index % 7 == 0) null else note.lane to (note.timeSeconds + when (index % 3) { 0 -> -0.035; 1 -> 0.070; else -> 0.110 })
        }.sortedBy { it.second }
        fun replay(fps: Int): GameResult {
            val game = TapGame(chart(*notes.toTypedArray()))
            var eventIndex = 0
            for (frame in 0..(12 * fps)) {
                val audioTime = frame.toDouble() / fps
                // Deliver 35 ms after physical input, using the original timestamp.
                while (eventIndex < events.size && events[eventIndex].second + 0.035 <= audioTime) {
                    val event = events[eventIndex++]
                    game.tap(event.first, event.second)
                }
                game.advance(audioTime - 0.100)
            }
            assertEquals(events.size, eventIndex)
            return game.finish()
        }
        val expected = replay(30)
        assertEquals(6, expected.missCount)
        assertEquals(0, expected.strayTapCount)
        for (fps in listOf(60, 90, 120, 144)) assertEquals("fps=$fps", expected, replay(fps))
    }

    @Test fun `perfect runs normalize equally across chart lengths and earn diamond`() {
        for (count in listOf(1, 10, 31, 101)) {
            val notes = (0 until count).map { Note(it * 0.5, it % 3, 0) }
            val game = TapGame(chart(*notes.toTypedArray()))
            notes.forEach { game.tap(it.lane, it.timeSeconds + 0.02) }
            assertFalse("Audio completion is explicit", game.isComplete)
            assertFalse(game.snapshot().completed)
            assertEquals(Medal.NONE, game.snapshot().medal)
            val result = game.finish()
            assertTrue(result.completed)
            assertEquals(1_000_000, result.score)
            assertEquals(100.0, result.accuracyPercent, 0.0)
            assertEquals(count, result.maxCombo)
            assertEquals(Medal.DIAMOND, result.medal)
        }
    }

    @Test fun `combo multiplier changes score beyond raw timing accuracy`() {
        val notes = (0 until 40).map { Note(1.0 + it * 0.5, 0, 0) }
        fun play(missedIndex: Int): GameResult {
            val game = TapGame(chart(*notes.toTypedArray()))
            notes.forEachIndexed { index, note ->
                if (index != missedIndex) game.tap(0, note.timeSeconds)
                game.advance(note.timeSeconds + 0.2)
            }
            return game.finish()
        }
        val middleMiss = play(20)
        val finalMiss = play(39)
        assertEquals(middleMiss.accuracyPercent, finalMiss.accuracyPercent, 0.0)
        assertEquals(580_000, middleMiss.score)
        assertEquals(960_000, finalMiss.score)
        assertEquals(20, middleMiss.maxCombo)
        assertEquals(39, finalMiss.maxCombo)
    }

    @Test fun `spamming every lane cannot keep a perfect score or accuracy`() {
        val notes = (0 until 40).map { Note(1.0 + it * 0.5, it % 3, 0) }
        val clean = TapGame(chart(*notes.toTypedArray()))
        val spam = TapGame(chart(*notes.toTypedArray()))
        notes.forEach { note ->
            clean.tap(note.lane, note.timeSeconds)
            for (lane in 0..2) spam.tap(lane, note.timeSeconds)
        }
        val cleanResult = clean.finish()
        val spamResult = spam.finish()
        assertEquals(40, spamResult.perfectPlusCount)
        assertEquals(80, spamResult.strayTapCount)
        assertEquals(333_333, spamResult.score)
        assertEquals(100.0 / 3, spamResult.accuracyPercent, 1e-12)
        assertTrue(spamResult.score < cleanResult.score)
        assertTrue(spamResult.accuracyPercent < cleanResult.accuracyPercent)
    }

    @Test fun `finish records remaining misses and permanently freezes the result`() {
        val game = TapGame(chart(Note(1.0, 0, 0), Note(2.0, 1, 0)))
        game.tap(0, 1.0)
        val result = game.finish()
        assertEquals(1, result.missCount)
        assertEquals(2, result.judgedNotes)
        assertTrue(game.isComplete)
        assertNull(game.tap(1, 2.0))
        assertEquals(0, game.advance(40.0))
        assertEquals(result, game.finish())
        assertEquals(result, game.snapshot())
    }

    @Test fun `unmatched preroll is ignored while stray taps during outro still count`() {
        val game = TapGame(chart(Note(0.0, 0, 0)))
        assertNull(game.tap(2, -1.0))
        assertEquals(0, game.strayTapCount)
        assertEquals(Judgement.PERFECT_PLUS, game.tap(0, -0.02)!!.judgement)
        assertFalse(game.isComplete)
        assertNull(game.tap(0, 1.0))
        assertEquals(1, game.strayTapCount)
        assertEquals(500_000, game.finish().score)
    }

    @Test fun `empty charts and invalid inputs never produce NaN or mutate valid state`() {
        val empty = TapGame(chart())
        val result = empty.finish()
        assertTrue(result.completed)
        assertEquals(0, result.score)
        assertEquals(0.0, result.accuracyPercent, 0.0)
        assertEquals(Medal.NONE, result.medal)

        val game = TapGame(chart(Note(1.0, 1, 0)))
        val before = game.snapshot()
        expectInvalid { game.tap(3, 1.0) }
        expectInvalid { game.tap(1, Double.NaN) }
        expectInvalid { game.advance(Double.POSITIVE_INFINITY) }
        assertEquals(before, game.snapshot())
    }

    @Test fun `malformed timing and impossible simultaneous charts are rejected`() {
        expectInvalid { TapGame(chart(Note(Double.NaN, 0, 0))) }
        expectInvalid { TapGame(chart(Note(-1.0, 0, 0))) }
        expectInvalid { TapGame(chart(Note(1.0, 3, 0))) }
        expectInvalid { TapGame(chart(Note(2.0, 0, 0), Note(1.0, 1, 0))) }
        expectInvalid { TapGame(chart(Note(1.0, 0, 0), Note(1.0, 0, 0))) }
        expectInvalid { TapGame(chart(Note(1.0, 0, 0), Note(1.0, 1, 0), Note(1.0, 2, 0))) }
    }

    private fun chart(vararg notes: Note): Chart {
        val duration = (notes.map { it.timeSeconds }.filter { it.isFinite() }.maxOrNull() ?: 1.0).coerceAtLeast(1.0) + 2
        return Chart(duration, Difficulty.NORMAL, "00".repeat(32), "test", 0, 120.0,
            listOf(Stage(0, 0.0, duration)), notes.toList())
    }

    private fun expectInvalid(block: () -> Unit) {
        try { block(); fail("Invalid input should throw IllegalArgumentException") }
        catch (_: IllegalArgumentException) { /* expected */ }
    }
}
