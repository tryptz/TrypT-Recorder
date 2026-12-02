package tf.monochrome.recorder.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class KeyedOnceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun `a value is loaded once and then remembered`() = runBlocking {
        val loads = AtomicInteger()
        val once = KeyedOnce<String, String>(scope)
        assertEquals("a!", once.get("a") { loads.incrementAndGet(); "$it!" })
        assertEquals("a!", once.get("a") { loads.incrementAndGet(); "again" })
        assertEquals(1, loads.get())
        // Another key is another load.
        assertEquals("b!", once.get("b") { loads.incrementAndGet(); "$it!" })
        assertEquals(2, loads.get())
    }

    @Test
    fun `callers that ask while it loads share the one load`() = runBlocking {
        val loads = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val once = KeyedOnce<String, String>(scope)
        val load: suspend (String) -> String? = {
            loads.incrementAndGet()
            started.complete(Unit)
            release.await()
            "read"
        }
        val first = async(Dispatchers.Default) { once.get("file", load) }
        withTimeout(5_000) { started.await() }
        val others = List(8) { async(Dispatchers.Default) { once.get("file", load) } }
        release.complete(Unit)
        withTimeout(5_000) {
            assertEquals("read", first.await())
            others.forEach { assertEquals("read", it.await()) }
        }
        assertEquals(1, loads.get())
    }

    @Test
    fun `a caller that leaves neither stops the load nor loses its result`() = runBlocking {
        val loads = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val once = KeyedOnce<String, String>(scope)
        // The screen that asked, left while the file was still being read.
        val screen = launch(Dispatchers.Default) {
            once.get("file") {
                loads.incrementAndGet()
                started.complete(Unit)
                release.await()
                finished.complete(Unit)
                "read"
            }
        }
        withTimeout(5_000) { started.await() }
        screen.cancelAndJoin()
        release.complete(Unit)
        withTimeout(5_000) { finished.await() }
        // Coming back gets what that read found, without another.
        val back = withTimeout(5_000) { once.get("file") { loads.incrementAndGet(); "read again" } }
        assertEquals("read", back)
        assertEquals(1, loads.get())
    }

    @Test
    fun `a load that finds nothing is tried again next time`() = runBlocking {
        val loads = AtomicInteger()
        val once = KeyedOnce<String, String>(scope)
        assertNull(once.get("file") { loads.incrementAndGet(); null })
        assertEquals("read", once.get("file") { loads.incrementAndGet(); "read" })
        assertEquals(2, loads.get())
    }

    @Test
    fun `only the most recently asked for are kept`() = runBlocking {
        val loads = AtomicInteger()
        val once = KeyedOnce<String, String>(scope, keep = 2)
        val load: suspend (String) -> String? = { loads.incrementAndGet(); it }
        once.get("a", load)
        once.get("b", load)
        once.get("a", load) // asked for again: "b" is now the one to go
        once.get("c", load)
        assertEquals(3, loads.get())
        once.get("a", load)
        assertEquals(3, loads.get())
        once.get("b", load)
        assertEquals(4, loads.get())
    }
}
