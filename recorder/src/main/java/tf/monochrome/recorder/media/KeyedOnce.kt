package tf.monochrome.recorder.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Loads a value once per key, however many ask for it, and keeps the last
 * [keep] of them. Pure, for the JVM tests.
 *
 * The load runs in [scope], not in whoever asked: a caller that goes away —
 * a screen left while a file was still being read — neither stops the load
 * nor loses what it finds, and one that asks again while it runs waits for
 * that same load instead of starting another beside it.
 *
 * A load that finds nothing (null) is not remembered: the next caller tries
 * again. [load] must not throw; a failure is its null.
 */
internal class KeyedOnce<K : Any, V : Any>(private val scope: CoroutineScope, private val keep: Int = 32) {
    private val lock = Any()

    /** Least recently asked for first, so that is the one to go. */
    private val done = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > keep
    }
    private val running = HashMap<K, Deferred<V?>>()

    suspend fun get(key: K, load: suspend (K) -> V?): V? {
        val job = synchronized(lock) {
            done[key]?.let { return it }
            // Lazy, and started below: it must be in [running] before it can
            // finish and take itself out again, whatever thread it runs on.
            running[key] ?: scope.async(start = CoroutineStart.LAZY) {
                try {
                    load(key)?.also { value -> synchronized(lock) { done[key] = value } }
                } finally {
                    synchronized(lock) { running.remove(key) }
                }
            }.also { running[key] = it }
        }
        job.start()
        return job.await()
    }
}
