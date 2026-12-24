package cz.garon.pulselane.core

import org.junit.Assert.*
import org.junit.Test

class HoldGameTest {
    /**
     * Task 9.1, the calibration test's case: +200 ms calibration, a tap at the note's time delivered 40 or 90 ms late (the
     * app takes a touch up to 100 ms late), pressed and released at once, after frames moved the watermark to 100 ms
     * behind the delivery. The rules must give the note PERFECT+ and no second miss.
     */
    @Test fun `a late delivered zero length tap at the note time hits it`() {
        for (lateMs in listOf(40, 90)) {
            val chart = Chart(6.0, Difficulty.NORMAL, "0".repeat(64), "calibration-fixture-v1", 0, null,
                listOf(Stage(0, 0.0, 6.0)), listOf(Note(0.100, 2, 0), Note(1.000, 0, 0), Note(3.000, 1, 0)))
            val game = HoldGame(chart)
            val judge = .2
            val event = 1.2 // the tap's source time; minus the judging offset it is the note's time
            val delivered = event + lateMs / 1000.0
            var source = 0.0
            while (source < delivered) { game.advance(source - .1 - judge); source += 1.0 / 60 }
            assertEquals("$lateMs ms: only the untouched 0.1 s note has expired", 1, game.missCount)
            val hit = game.down(0, 0, event - judge, game.inputSegment, 1)
            assertEquals("$lateMs ms", Judgement.PERFECT_PLUS, hit?.judgement)
            game.up(0, event - judge, game.inputSegment)
            assertEquals("$lateMs ms: no second miss", 1, game.missCount)
        }
    }

    @Test fun `manual two to four and double six to eight fixture reaches one million`() {
        val game = HoldGame(manual())
        assertEquals(4, game.totalNotes)
        assertEquals(7, game.totalJudgements)
        assertEquals(Judgement.PERFECT_PLUS, game.down(10, 0, 2.0, 0)!!.judgement)
        assertNull(game.down(10, 0, 2.01, 0)) // Duplicate does not judge again.
        assertEquals(1, game.judgedEndpoints)
        assertEquals(1, game.down(20, 1, 3.0, 0)!!.noteIndex)
        assertEquals(2, game.combo) // The tap commits before the long hold's end.
        game.up(20, 3.01, 0)
        assertNull(game.tailJudgementAt(0))
        assertEquals(1, game.advance(4.0))
        assertEquals(3, game.combo)
        game.up(10, 5.0, 0) // Deliberately late release is not a timing error.
        game.down(10, 0, 6.0, 0); game.down(20, 2, 6.0, 0)
        assertEquals(5, game.combo)
        assertEquals(2, game.advance(8.0))
        val result = game.finish()
        assertEquals(1_000_000, result.score)
        assertEquals(100.0, result.accuracyPercent, 0.0)
        assertEquals(7, result.perfectPlusCount)
        assertEquals(7, result.maxCombo)
        assertEquals(Medal.DIAMOND, result.medal)
    }

    @Test fun `delayed early UP inside grace breaks tail before its watermark commits`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        game.down(7, 0, 2.0, 0)
        game.advance(3.90)
        // Physical UP 3.999 is delivered when audio is already 4.08; renderer time is not an input.
        assertTrue(game.up(7, 3.999, 0))
        assertNull(game.tailJudgementAt(0))
        assertFalse(game.isHoldViable(0))
        assertEquals(1, game.advance(4.0))
        assertEquals(Judgement.GREAT, game.tailJudgementAt(0))
        val result = game.finish()
        assertEquals(750_000, result.score)
        assertEquals(75.0, result.accuracyPercent, 0.0)
        assertEquals(1, result.perfectPlusCount)
        assertEquals(0, result.missCount)
        assertEquals(0, game.combo)
    }

    @Test fun `UP exactly at end is neutral on either side of automatic completion`() {
        fun run(upFirst: Boolean): HoldGameResult {
            val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
            game.down(7, 0, 2.0, 0)
            if (upFirst) {
                assertTrue(game.up(7, 4.0, 0))
                assertNull(game.tailJudgementAt(0))
                game.advance(4.0)
            } else {
                game.advance(4.0)
                assertTrue(game.up(7, 4.0, 0))
            }
            assertFalse(game.up(7, 4.1, 0))
            assertEquals(0, game.advance(4.0))
            assertEquals(0, game.strayTapCount)
            return game.finish()
        }
        assertEquals(run(true), run(false))
        assertEquals(1_000_000, run(true).score)
    }

    @Test fun `watermark rejects stale early UP rather than changing committed score`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        game.down(7, 0, 2.0, 0); game.advance(4.0)
        val before = game.snapshot()
        assertFalse(game.up(7, 3.999, 0))
        assertEquals(before, game.snapshot())
        assertTrue(game.up(7, 4.5, 0))
        assertEquals(1_000_000, game.finish().score)
    }

    @Test fun `missing head never earns an automatic tail and finish cannot bypass watermark`() {
        val missing = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        missing.advance(4.0)
        assertEquals(Judgement.MISS, missing.headJudgementAt(0))
        assertEquals(Judgement.MISS, missing.tailJudgementAt(0))
        assertEquals(2, missing.finish().missCount)

        val unsealed = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        unsealed.down(7, 0, 2.0, 0)
        assertEquals(500_000, unsealed.finish().score)
        assertEquals(Judgement.MISS, unsealed.tailJudgementAt(0))
        assertEquals(0, unsealed.advance(10.0))
        assertNull(unsealed.down(8, 0, 2.0, 0))
        assertEquals(unsealed.snapshot(), unsealed.finish())
    }

    /**
     * The owner's choice of 30. 11. 2026 (scoring v6): a hold whose head was missed broke the combo a second time at its
     * end and showed a miss over an empty lane there. From v6 its end changes nothing a player sees; older rules keep it.
     */
    @Test fun `from v6 a missed hold breaks the combo once and its end shows no second miss`() {
        fun play(version: String): HoldGame {
            // A hold whose head is never touched and three taps in other lanes while it runs.
            val map = Chart(12.0, Difficulty.NORMAL, "00".repeat(32), version, 0, null, listOf(Stage(0, 0.0, 12.0)),
                listOf(Note(2.0, 0, 0, 6.0), Note(3.0, 1, 0), Note(4.0, 2, 0), Note(5.0, 1, 0)))
            val game = HoldGame(map)
            for (i in 1..3) {
                val t = map.notes[i].timeSeconds
                game.advance(t - .05)
                assertNotNull(game.down(0, map.notes[i].lane, t, game.inputSegment))
                game.up(0, t + .03, game.inputSegment)
            }
            game.advance(5.8)
            assertEquals("The head's miss broke the combo; three taps since", 3, game.combo)
            game.advance(6.5)
            assertEquals(Judgement.MISS, game.tailJudgementAt(0))
            assertEquals("Both ends count as judged misses", 2, game.missCount)
            return game
        }
        val current = play(ChartGenerator.ALGORITHM_VERSION)
        assertEquals(HoldGame.CURRENT_SCORING_VERSION, current.scoringVersion)
        assertEquals("The end does not break the combo again", 3, current.combo)
        assertEquals("…and shows no miss on the field", -1, current.lastExpiredNote)
        assertEquals(1, current.releasedTailCount)
        assertEquals(1, current.shownMissCount)
        val older = play("grounded-bass-v18")
        assertEquals("Older rules keep their second break", 0, older.combo)
        assertEquals(0, older.lastExpiredNote)
        assertEquals(0, older.releasedTailCount)
        assertEquals(2, older.shownMissCount)
    }

    /**
     * A review of 30. 11. 2026: the scoring clock runs about 100 ms behind the music, so a pause just after a hold ended
     * froze it as still held, asked to grip it again and broke it without that grip. A hold over at the pause completes.
     */
    @Test fun `a hold already over at the pause needs no new grip and completes`() {
        val over = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        assertNotNull(over.down(7, 0, 2.0, 0))
        over.advance(3.9)
        assertTrue(over.up(7, 4.02, 0))
        over.freezeContacts(4.05)
        assertFalse("Over in the music: nothing to grip", over.requiresRegrip(0))
        assertFalse(over.hasRegrip)
        over.resume()
        over.advance(4.2)
        assertEquals(Judgement.PERFECT_PLUS, over.tailJudgementAt(0))
        assertEquals(1_000_000, over.finish().score)

        val running = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        assertNotNull(running.down(7, 0, 2.0, 0))
        running.advance(3.4)
        running.freezeContacts(3.5)
        assertTrue("Still running at the pause: grip it again", running.requiresRegrip(0))
    }

    @Test fun `head timing weights stay graded while maintained tail receives full weight`() {
        for ((offset, expected) in listOf(0.040 to Judgement.PERFECT_PLUS, 0.080 to Judgement.PERFECT, 0.140 to Judgement.GREAT)) {
            for (sign in listOf(-1, 1)) {
                val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
                assertEquals(expected, game.down(7, 0, 2 + offset * sign, 0)!!.judgement)
                game.advance(4.0)
                assertEquals(Judgement.PERFECT_PLUS, game.tailJudgementAt(0))
                assertEquals(when (expected) {
                    Judgement.PERFECT_PLUS -> 1_000_000
                    Judgement.PERFECT -> 900_000
                    else -> 750_000
                }, game.finish().score)
            }
        }
    }

    @Test fun `MOVE out breaks continuity and cannot transfer or recover the tail`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        game.down(7, 0, 2.0, 0)
        assertFalse(game.up(8, 3.0, 0)) // A different finger cannot release this hold.
        assertTrue(game.move(7, true, 2.5, 0))
        assertTrue(game.isHoldViable(0))
        assertTrue(game.move(7, false, 3.0, 0))
        assertTrue(game.move(7, true, 3.1, 0))
        game.up(7, 3.2, 0)
        assertNull(game.down(8, 0, 3.3, 0))
        assertEquals(1, game.strayTapCount)
        game.advance(4.0)
        assertEquals(Judgement.GREAT, game.tailJudgementAt(0))
        assertEquals(500_000, game.finish().score)
    }

    @Test fun `duplicate and third physical pointers cannot hit or steal an occupied lane`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.0, 1, 0)))
        game.down(10, 0, 2.0, 0)
        assertNull(game.down(10, 1, 3.0, 0))
        assertNull(game.headJudgementAt(1))
        assertEquals(0, game.strayTapCount)
        assertNull(game.down(20, 0, 3.0, 0)) // Occupied lane; second contact is still physically down.
        assertEquals(10, game.ownerPointerIdAt(0))
        assertNull(game.down(30, 1, 3.0, 0)) // Third contact is rejected, never a second head hit.
        assertEquals(2, game.strayTapCount)
        assertNull(game.headJudgementAt(1))
        game.up(20, 3.01, 0)
        assertEquals(1, game.down(30, 1, 3.02, 0)!!.noteIndex)
        assertEquals(10, game.ownerPointerIdAt(0))
    }

    @Test fun `chronological head tail group scoring is pointer order independent near multiplier boundary`() {
        val prefix = (1..9).map { Note(it / 10.0, 1, 0) }
        val map = chart(*(prefix + listOf(Note(2.0, 0, 0, 4.0), Note(4.0, 2, 0))).toTypedArray())
        fun run(tailFirst: Boolean): HoldGameResult {
            val game = HoldGame(map)
            prefix.forEach { game.down(3, 1, it.timeSeconds, 0); game.up(3, it.timeSeconds, 0) }
            game.down(7, 0, 2.1, 0) // GREAT head; tail remains full weight.
            assertEquals(0, game.combo)
            if (tailFirst) { game.advance(4.0); game.down(8, 2, 4.0, 0) }
            else { game.down(8, 2, 4.0, 0); game.advance(4.0) }
            assertEquals(2, game.combo)
            return game.finish()
        }
        assertEquals(run(true), run(false))
        assertEquals(821_429, run(true).score) // (9*1000 + 500 + 2000) / 14000.
    }

    @Test fun `double holds mixed outcomes are independent of both pointer delivery orders`() {
        fun run(reverseHeads: Boolean, reverseUps: Boolean): HoldGameResult {
            val game = HoldGame(chart(Note(6.0, 0, 0, 8.0), Note(6.0, 2, 0, 8.0)))
            val lanes = if (reverseHeads) listOf(2, 0) else listOf(0, 2)
            lanes.forEach { lane -> game.down(lane + 10, lane, 6.0, 0) }
            assertEquals(2, game.combo)
            if (reverseUps) { game.up(12, 8.0, 0); game.up(10, 7.95, 0) }
            else { game.up(10, 7.95, 0); game.up(12, 8.0, 0) }
            game.advance(8.0)
            assertEquals(1, game.combo)
            assertEquals(2, game.maxCombo)
            return game.finish()
        }
        val expected = run(false, false)
        assertEquals(875_000, expected.score)
        for (heads in listOf(false, true)) for (ups in listOf(false, true)) assertEquals(expected, run(heads, ups))
    }

    @Test fun `frozen time does not advance and old segment cannot release a reused pointer`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        game.down(7, 0, 2.0, 0)
        val fresh = game.freeze(3.9)
        assertEquals(1L, fresh)
        assertTrue(game.requiresRegrip(0))
        assertNull(game.ownerPointerIdAt(0))
        assertEquals(0, game.advance(100.0))
        assertNull(game.tailJudgementAt(0))
        assertTrue(game.regrip(7, 0, fresh))
        game.clearFrozenRegrips()
        assertNull(game.ownerPointerIdAt(0))
        assertTrue(game.requiresRegrip(0))
        assertTrue(game.regrip(7, 0, fresh))
        assertTrue(game.releaseRegrip(7, fresh))
        assertTrue(game.regrip(7, 0, fresh))
        assertEquals(1, game.judgedEndpoints)
        game.resume()
        assertFalse(game.cancel(7, 3.99, 0))
        assertFalse(game.up(7, 3.99, 0))
        assertEquals(7, game.ownerPointerIdAt(0))
        game.advance(4.0)
        assertEquals(1_000_000, game.finish().score)
    }

    @Test fun `one finger cannot regrip two holds and missing grip loses only its tail`() {
        val game = HoldGame(chart(Note(6.0, 0, 0, 8.0), Note(6.0, 2, 0, 8.0)))
        game.down(1, 0, 6.0, 0); game.down(2, 2, 6.0, 0)
        val fresh = game.freeze(7.0)
        assertTrue(game.regrip(10, 0, fresh))
        assertFalse(game.regrip(10, 2, fresh))
        assertFalse(game.regrip(11, 0, fresh))
        game.resume(); game.advance(8.0)
        assertEquals(Judgement.PERFECT_PLUS, game.tailJudgementAt(0))
        assertEquals(Judgement.GREAT, game.tailJudgementAt(1))
        assertEquals(875_000, game.finish().score)
    }

    @Test fun `expiry does not let pending late head delay a due tail`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.95, 1, 0)))
        game.down(7, 0, 2.0, 0)
        game.advance(4.0)
        assertEquals(Judgement.PERFECT_PLUS, game.tailJudgementAt(0))
        assertNull(game.headJudgementAt(1))
        assertEquals(1, game.combo) // Tail waits only for the earlier chronological head's outcome.
        game.down(8, 1, 4.01, 0)
        assertEquals(3, game.combo)
        assertEquals(933_333, game.finish().score)
    }

    @Test fun `known delayed replay is independent of frame partitioning`() {
        data class Input(val time: Double, val id: Int, val lane: Int?, val delay: Double)
        val events = listOf(Input(2.0, 1, 0, .035), Input(3.0, 2, 1, .035), Input(3.01, 2, null, .035),
            Input(3.999, 1, null, .080), Input(6.0, 1, 0, .035), Input(6.0, 2, 2, .035),
            Input(8.0, 2, null, .035), Input(8.1, 1, null, .035))
        fun replay(fps: Int): HoldGameResult {
            val game = HoldGame(manual()); var index = 0
            for (frame in 0..(10 * fps)) {
                val audio = frame.toDouble() / fps
                while (index < events.size && events[index].time + events[index].delay <= audio) {
                    val event = events[index++]
                    if (event.lane != null) game.down(event.id, event.lane, event.time, 0)
                    else game.up(event.id, event.time, 0)
                }
                game.advance(audio - .100)
            }
            assertEquals(events.size, index)
            return game.finish()
        }
        val expected = replay(30)
        assertEquals(6, expected.perfectPlusCount)
        assertEquals(0, expected.missCount)
        assertEquals(1, expected.greatCount)
        assertEquals(0, expected.strayTapCount)
        assertEquals(928_571, expected.score)
        for (fps in listOf(60, 120, 144)) assertEquals("fps=$fps", expected, replay(fps))
    }

    @Test fun `pure taps preserve legacy scoring for the same valid input trace`() {
        val notes = (0..34).map { Note(1.0 + it * .25, it % 3, 0) }
        val map = chart(*notes.toTypedArray())
        val legacy = TapGame(map); val next = HoldGame(map)
        notes.forEachIndexed { index, note ->
            if (index % 7 != 0) {
                val time = note.timeSeconds + listOf(.02, .07, .11)[index % 3]
                assertEquals(legacy.tap(note.lane, time), next.down(1, note.lane, time, 0))
                next.up(1, time, 0)
                if (index % 5 == 0) {
                    legacy.tap((note.lane + 1) % 3, time)
                    next.down(1, (note.lane + 1) % 3, time, 0); next.up(1, time, 0)
                }
            }
            legacy.advance(note.timeSeconds + .20); next.advance(note.timeSeconds + .20)
            assertEquals(legacy.score, next.score)
            assertEquals(legacy.combo, next.combo)
        }
        val a = legacy.finish(); val b = next.finish()
        assertEquals(a, GameResult(b.score, b.accuracyPercent, b.maxCombo, b.medal, b.perfectPlusCount,
            b.perfectCount, b.greatCount, b.missCount, b.strayTapCount, b.totalNotes, b.completed))
        assertEquals(TapGame.SCORING_VERSION, next.scoringVersion)
        assertEquals(b.totalNotes, b.totalJudgements)
    }

    @Test fun `overlap validation rejects three thumbs and occupied lanes without tightening old taps`() {
        invalid { HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.0, 0, 0))) }
        invalid { HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.0, 1, 0), Note(3.0, 2, 0))) }
        invalid { HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(2.0, 2, 0, 4.0), Note(3.0, 1, 0))) }
        invalid { HoldGame(chart(Note(2.0, 0, 0, 2.1))) } // A legal late head must precede tail.
        invalid { HoldGame(chart(Note(2.0, 0, 0, Double.NaN))) }
        invalid { HoldGame(chart(Note(2.0, 0, 0, 13.0))) }
        invalid { HoldGame(chart(Note(2.0, 3, 0, 4.0))) }
        invalid { HoldGame(chart(Note(3.0, 0, 0), Note(2.0, 1, 0))) }
        // Existing tap charts keep their original permissive spacing, independently of generator rules.
        HoldGame(chart(Note(2.0, 0, 0), Note(2.01, 0, 0)))
        HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.0, 1, 0), Note(4.0, 0, 0)))
    }

    @Test fun `invalid input cannot mutate state and frozen time cannot precede accepted input`() {
        val game = HoldGame(chart(Note(2.0, 0, 0, 4.0)))
        val before = game.snapshot()
        invalid { game.down(-1, 0, 2.0, 0) }
        invalid { game.down(1, 3, 2.0, 0) }
        invalid { game.down(1, 0, Double.NaN, 0) }
        invalid { game.advance(Double.POSITIVE_INFINITY) }
        assertEquals(before, game.snapshot())
        game.down(1, 0, 2.0, 0)
        invalid { game.freeze(1.9) }
        assertFalse(game.isFrozen)
        assertEquals(0L, game.inputSegment)
        val empty = HoldGame(chart()).finish()
        assertEquals(0, empty.score); assertEquals(0.0, empty.accuracyPercent, 0.0)
        assertEquals(Medal.NONE, empty.medal)
    }

    private fun manual() = chart(Note(2.0, 0, 0, 4.0), Note(3.0, 1, 0), Note(6.0, 0, 0, 8.0), Note(6.0, 2, 0, 8.0))
    @Test fun `short hold costs exactly one multiplier tier and its tail cannot apply it twice`() {
        val notes = (1..32).map { Note(it * .15, 0, 0) } + listOf(Note(6.0, 1, 0, 8.0), Note(7.0, 0, 0))
        val game = HoldGame(chart(*notes.toTypedArray()))
        for (n in notes.take(32)) { game.down(0, 0, n.timeSeconds, 0); game.up(0, n.timeSeconds, 0) }
        assertEquals(4, game.multiplier)
        game.down(1, 1, 6.0, 0)
        game.up(1, 6.8, 0)
        assertEquals(3, game.multiplier)
        game.down(2, 0, 7.0, 0)
        game.advance(8.1)
        assertEquals(3, game.multiplier)
        assertEquals(0, game.missCount)
        assertEquals(Judgement.GREAT, game.tailJudgementAt(32))
    }

    @Test fun `a touch the system cancels is no hit, miss or release`() {
        // A held note stays held, the pointer is free again and nothing is counted.
        val hold = HoldGame(chart(Note(2.0, 0, 0, 4.0), Note(3.5, 1, 0)))
        assertEquals(Judgement.PERFECT_PLUS, hold.down(7, 0, 2.0, 0)?.judgement)
        assertTrue(hold.cancel(7, 3.0, 0))
        assertFalse("A pointer is cancelled once", hold.cancel(7, 3.1, 0))
        assertTrue(hold.isHoldViable(0))
        assertNull(hold.ownerPointerIdAt(0))
        assertEquals(Judgement.PERFECT_PLUS, hold.down(7, 1, 3.5, 0)?.judgement)
        hold.advance(4.0)
        assertEquals(Judgement.PERFECT_PLUS, hold.tailJudgementAt(0))
        assertEquals(0, hold.missCount)
        assertEquals(0, hold.strayTapCount)
        assertEquals(1_000_000, hold.finish().score)

        // A started stroke is not failed; another finger can still play it inside its window.
        val stroke = HoldGame(chart(Note(2.0, 0, 0, swipe = Swipe.LEFT)))
        assertNull(stroke.down(5, 0, 2.0, 0))
        assertTrue(stroke.cancel(5, 2.05, 0))
        assertNull(stroke.headJudgementAt(0))
        assertEquals(0, stroke.missCount)
        assertNull(stroke.down(6, 0, 2.06, 0))
        assertNotEquals(Judgement.MISS, stroke.swipe(6, Swipe.LEFT, 2.1, 0)?.judgement)
        assertEquals(0, stroke.missCount)

        // Without another finger the stroke expires as a normal miss, not because of the cancel.
        val late = HoldGame(chart(Note(2.0, 0, 0, swipe = Swipe.LEFT)))
        late.down(5, 0, 2.0, 0)
        assertTrue(late.cancel(5, 2.05, 0))
        late.advance(3.0)
        assertEquals(Judgement.MISS, late.headJudgementAt(0))
    }

    /**
     * A review of 24. 11. 2026: a stroke whose finger the system took back after the head's deadline was never judged.
     * The clock had passed the owned head (the stroke's own timer judges it), the cancel freed the finger, and neither
     * that timer nor the passed expiry cursor saw the note again, so the run could not reach its results.
     */
    @Test fun `a stroke cancelled after its head deadline expires and the run still completes`() {
        val arrows = listOf(Note(2.0, 0, 0, swipe = Swipe.LEFT), Note(4.0, 1, 0))
        // The old fixture's rules and the current mapper's (longer head window and stroke).
        for (map in listOf(chart(*arrows.toTypedArray()), Chart(12.0, Difficulty.NORMAL, "00".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0,
            null, listOf(Stage(0, 0.0, 12.0)), arrows))) {
            val game = HoldGame(map)
            val deadline = 2.0 + game.headWindowSeconds(0)
            assertNull(game.down(5, 0, 2.0, 0))
            // The head's deadline passes while the finger still owns the stroke; the stroke's own time is not up yet.
            assertEquals(0, game.advance(deadline + .02))
            assertEquals(5, game.ownerPointerIdAt(0))
            assertTrue(game.cancel(5, deadline + .03, 0))
            assertNull("The cancel itself judges nothing", game.headJudgementAt(0))
            // Nobody can take the stroke any more: the next step of the clock expires it like any unjudged head.
            assertEquals(1, game.advance(deadline + .04))
            assertEquals(Judgement.MISS, game.headJudgementAt(0))
            assertEquals(0, game.lastExpiredNote)
            assertEquals(Judgement.PERFECT_PLUS, game.down(6, 1, 4.0, 0)?.judgement)
            game.up(6, 4.0, 0)
            game.advance(5.0)
            assertEquals("Every endpoint is judged, so the run can end", game.totalJudgements, game.judgedEndpoints)
            assertEquals(1, game.missCount)
        }
        // Cancelled while another finger's stroke is still owned: only the freed one expires.
        val pair = HoldGame(Chart(12.0, Difficulty.NORMAL, "00".repeat(32), ChartGenerator.ALGORITHM_VERSION, 0, null,
            listOf(Stage(0, 0.0, 12.0)), listOf(Note(2.0, 0, 0, swipe = Swipe.LEFT), Note(2.0, 2, 0, swipe = Swipe.RIGHT))))
        val deadline = 2.0 + pair.headWindowSeconds(0)
        assertNull(pair.down(5, 0, 2.1, 0)); assertNull(pair.down(6, 2, 2.1, 0))
        assertEquals(0, pair.advance(deadline + .02))
        assertTrue(pair.cancel(5, deadline + .03, 0))
        assertEquals(1, pair.advance(deadline + .04))
        assertEquals(Judgement.MISS, pair.headJudgementAt(0))
        assertNull(pair.headJudgementAt(1))
        assertNotEquals(Judgement.MISS, pair.swipe(6, Swipe.RIGHT, deadline + .05, 0)?.judgement)
        assertEquals(pair.totalJudgements, pair.judgedEndpoints)
    }

    private fun chart(vararg notes: Note) = Chart(12.0, Difficulty.NORMAL, "00".repeat(32), "hold-fixture-v1", 0,
        null, listOf(Stage(0, 0.0, 12.0)), notes.toList())
    private fun invalid(action: () -> Unit) {
        try { action(); fail("Expected invalid input to be rejected") }
        catch (_: IllegalArgumentException) { /* expected */ }
    }
}
