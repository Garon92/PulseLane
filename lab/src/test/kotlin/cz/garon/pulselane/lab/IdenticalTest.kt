package cz.garon.pulselane.lab

import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class IdenticalTest {
    @Test fun `stretches are the maximal equal runs of at least 8 s and add up to the metric`() {
        val hard = (0..40).map { it * .5 }
        val extreme = hard.filter { it != 10.0 } + 10.25
        val stretches = Identical.stretches(hard, extreme.sorted())
        assertEquals(listOf(Identical.Stretch(0.0, 9.5), Identical.Stretch(10.5, 20.0)), stretches)
        val random = Random(4)
        repeat(50) {
            val a = (0 until 200).map { (random.nextInt(4000) / 10.0) }.distinct().sorted()
            val b = a.filter { random.nextDouble() > .02 }
            assertEquals(Metrics.identicalStretchSeconds(a, b), Identical.stretches(a, b).sumOf { it.end - it.start }, 1e-9)
        }
    }
}
