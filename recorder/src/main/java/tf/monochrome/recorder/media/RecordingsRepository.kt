package tf.monochrome.recorder.media

import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import tf.monochrome.recorder.capture.EditReadySession

data class Recording(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long,
)

/** The videos in Movies/TryptifyRecorder — recordings and exported edits alike. */
class RecordingsRepository(private val context: Context, scope: CoroutineScope) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val collection: Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    private val refreshes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The list, kept: null until the first query has answered, then the last
     * answer. The Library leaves the screen on every tab switch and whenever
     * the editor opens; watching a flow of its own each time, it came back
     * to an empty list — "No recordings" for a frame or two — a new observer
     * and a new query. Now it comes back to the list it left, and the query
     * that follows changes nothing unless something did. One observer
     * however many watch, dropped five seconds after the last one leaves.
     */
    val recordings: StateFlow<List<Recording>?> =
        observe().stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    /** Asks again: for when what the app may see has changed (a permission granted) though no file has. */
    fun refresh() {
        refreshes.tryEmit(Unit)
    }

    /**
     * The observer only signals; the query runs in [map], on IO. (Querying in
     * onChange would run it on the observer's main-thread handler — flowOn
     * moves the flow, not a callback's thread.)
     */
    private fun observe(): Flow<List<Recording>> = merge(
        callbackFlow {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    trySend(Unit)
                }
            }
            resolver.registerContentObserver(collection, true, observer)
            trySend(Unit)
            awaitClose { resolver.unregisterContentObserver(observer) }
        },
        refreshes,
    ).conflate().map { query() }.flowOn(Dispatchers.IO)

    private fun query(): List<Recording> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
        )
        val folder = MediaStoreFile.relativePath(MediaStoreFile.Kind.VIDEO)
        val out = mutableListOf<Recording>()
        runCatching {
            resolver.query(
                collection,
                projection,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("$folder%"),
                "${MediaStore.Video.Media.DATE_ADDED} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    out += Recording(
                        uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                        name = c.getString(1) ?: "",
                        durationMs = c.getLong(2),
                        sizeBytes = c.getLong(3),
                        dateAddedSec = c.getLong(4),
                    )
                }
            }
        }
        return out
    }

    sealed interface Outcome {
        data object Done : Outcome
        data object Failed : Outcome

        /**
         * The file belongs to an earlier install; the system must ask the
         * user. Once they agree (RESULT_OK), call [afterGrant]: on Android 11+
         * the system has already done it and this only tidies up; on Android
         * 10 the grant is only permission, and this does the work.
         */
        class NeedsConsent(val request: PendingIntent, val afterGrant: suspend () -> Outcome) : Outcome
    }

    /** Deletes the recording and the edit-ready stems and markers kept beside it. */
    suspend fun delete(uri: Uri): Outcome = withContext(Dispatchers.IO) {
        try {
            if (resolver.delete(uri, null, null) > 0) {
                EditReadySession.delete(context, uri.toString())
                Outcome.Done
            } else {
                Outcome.Failed
            }
        } catch (e: SecurityException) {
            val tidy: suspend () -> Outcome = {
                withContext(Dispatchers.IO) { EditReadySession.delete(context, uri.toString()) }
                Outcome.Done
            }
            consent(e, { MediaStore.createDeleteRequest(resolver, listOf(uri)) }, tidy) { delete(uri) }
        }
    }

    suspend fun rename(uri: Uri, newName: String): Outcome = withContext(Dispatchers.IO) {
        val name = MediaStoreFile.safeName(newName.removeSuffix(".mp4")) + ".mp4"
        try {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
            if (resolver.update(uri, values, null, null) > 0) Outcome.Done else Outcome.Failed
        } catch (e: SecurityException) {
            // A write request on 11+ only grants access; the rename still has to be made.
            consent(e, { MediaStore.createWriteRequest(resolver, listOf(uri)) }, { rename(uri, newName) }) { rename(uri, newName) }
        }
    }

    /**
     * Android 11+ asks through a MediaStore request. Android 10 says what to
     * ask in a [RecoverableSecurityException]; once granted, the action is
     * simply tried again.
     */
    private fun consent(
        e: SecurityException,
        request: () -> PendingIntent,
        afterGrantR: suspend () -> Outcome,
        retryQ: suspend () -> Outcome,
    ): Outcome = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Outcome.NeedsConsent(request(), afterGrantR)
        e is RecoverableSecurityException -> Outcome.NeedsConsent(e.userAction.actionIntent, retryQ)
        else -> Outcome.Failed
    }
}
