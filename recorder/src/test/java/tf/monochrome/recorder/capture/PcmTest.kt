package tf.monochrome.recorder.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmTest {
    @Test
    fun `mono is duplicated into both channels`() {
        val out = ShortArray(6)
        Pcm.monoToStereo(shortArrayOf(1, -2, 3), 3, out)
        assertArrayEquals(shortArrayOf(1, 1, -2, -2, 3, 3), out)
    }

    @Test
    fun `mixing saturates instead of wrapping`() {
        val dst = shortArrayOf(30_000, -30_000, 100)
        Pcm.mixInto(dst, shortArrayOf(10_000, -10_000, 23), 3)
        assertArrayEquals(shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE, 123), dst)
    }

    @Test
    fun `fifo pads underruns with silence`() {
        val f = ShortFifo(8)
        f.write(shortArrayOf(1, 2, 3), 3)
        val dst = ShortArray(5) { 9 }
        assertEquals(3, f.readPadded(dst, 5))
        assertArrayEquals(shortArrayOf(1, 2, 3, 0, 0), dst)
        assertEquals(0, f.available)
    }

    @Test
    fun `fifo overrun drops the oldest samples`() {
        val f = ShortFifo(4)
        f.write(shortArrayOf(1, 2, 3), 3)
        f.write(shortArrayOf(4, 5, 6), 3)
        val dst = ShortArray(4)
        assertEquals(4, f.readPadded(dst, 4))
        assertArrayEquals(shortArrayOf(3, 4, 5, 6), dst)
    }

    @Test
    fun `fifo keeps order across the wrap point`() {
        val f = ShortFifo(4)
        val dst = ShortArray(3)
        f.write(shortArrayOf(1, 2, 3), 3)
        f.readPadded(dst, 2)
        f.write(shortArrayOf(4, 5, 6), 3)
        assertEquals(4, f.available)
        val all = ShortArray(4)
        f.readPadded(all, 4)
        assertArrayEquals(shortArrayOf(3, 4, 5, 6), all)
    }

    @Test
    fun `fifo matches a sample-by-sample model through random writes and reads`() {
        // The fifo copies in bulk across its wrap point; the model does the
        // plain thing, one sample at a time: drop the oldest when full, pad
        // with silence when empty.
        val random = java.util.Random(7)
        for (capacity in intArrayOf(1, 2, 5, 16, 64)) {
            val fifo = ShortFifo(capacity)
            val model = ArrayDeque<Short>()
            var next = 1
            repeat(4_000) {
                if (random.nextBoolean()) {
                    val count = random.nextInt(capacity * 2 + 2)
                    val src = ShortArray(count + random.nextInt(3)) { (next++ and 0x7FFF).toShort() }
                    fifo.write(src, count)
                    for (i in 0 until count) {
                        if (model.size == capacity) model.removeFirst()
                        model.addLast(src[i])
                    }
                } else {
                    val count = random.nextInt(capacity * 2 + 2)
                    val dst = ShortArray(count + 2) { 9 }
                    val real = fifo.readPadded(dst, count)
                    val expected = ShortArray(count + 2) { 9 }
                    val have = minOf(count, model.size)
                    for (i in 0 until count) expected[i] = if (i < have) model.removeFirst() else 0
                    assertEquals(have, real)
                    assertArrayEquals(expected, dst)
                }
                assertEquals(model.size, fifo.available)
            }
        }
    }

    @Test
    fun `a write larger than the fifo keeps only the newest`() {
        val f = ShortFifo(3)
        f.write(shortArrayOf(1, 2, 3, 4, 5), 5)
        val dst = ShortArray(3)
        f.readPadded(dst, 3)
        assertArrayEquals(shortArrayOf(3, 4, 5), dst)
    }
}
