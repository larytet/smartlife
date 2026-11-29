package com.smartlife.relay.data.shared

import com.smartlife.relay.domain.PushPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps one 3.5 session per device open while somebody collects [updates], and emits the device's own status pushes.
 * It sends a heartbeat every [heartbeatMs]; a device that stays silent for [replyTimeoutMs] after one is dropped and
 * reconnected, as is a closed socket, waiting [backoffMinMs] doubling up to [backoffMaxMs] between attempts.
 * Requests made through [LanDirectory.withLink] while the session is open use it instead of opening a second socket.
 *
 * Only the stand-in device in the tests has been used with this; see protocols/EARU/lan-3.5.md.
 */
class LanUpdates(
    private val dir: LanDirectory,
    private val scope: CoroutineScope,
    private val dp: String = "1",
    private val heartbeatMs: Long = 10_000,
    private val replyTimeoutMs: Long = 5_000,
    private val backoffMinMs: Long = 1_000,
    private val backoffMaxMs: Long = 30_000,
    /** How long the session stays open after the last collector leaves, so moving between screens does not reconnect. */
    private val lingerMs: Long = 5_000,
    private val log: (String) -> Unit = {},
) : PushPort {
    private val flows = ConcurrentHashMap<String, SharedFlow<Map<String, JsonElement>>>()
    private val up = ConcurrentHashMap.newKeySet<String>()

    override fun isUp(deviceId: String): Boolean = deviceId in up

    /** The latest value of every data point seen so far (merged across frames), emitted whenever a frame changes any. */
    fun updates(deviceId: String): Flow<Map<String, JsonElement>> = flows.getOrPut(deviceId) {
        connection(deviceId).shareIn(scope, SharingStarted.WhileSubscribed(lingerMs, replayExpirationMillis = 0), replay = 1)
    }

    override fun relay(deviceId: String): Flow<Boolean> =
        updates(deviceId).mapNotNull { (it[dp] as? JsonPrimitive)?.booleanOrNull }

    private fun connection(id: String): Flow<Map<String, JsonElement>> = callbackFlow {
        val merged = LinkedHashMap<String, JsonElement>()      // written only by the reading thread
        val current = java.util.concurrent.atomic.AtomicReference<Lan35.Link?>()
        val job = launch(Dispatchers.IO) {
            var backoff = backoffMinMs
            while (isActive) {
                val link = runCatching { dir.openLink(id) }
                    .onFailure { log("push: connecting to $id failed: ${it.javaClass.simpleName}") }.getOrNull()
                if (link == null) {
                    delay(backoff); backoff = (backoff * 2).coerceAtMost(backoffMaxMs); continue
                }
                current.set(link)
                if (!isActive) { link.close(); break }
                if (session(id, link, merged) { trySend(it) }) backoff = backoffMinMs
                current.set(null)
                if (isActive) { delay(backoff); backoff = (backoff * 2).coerceAtMost(backoffMaxMs) }
            }
        }
        // The read blocks, so only closing the socket ends it.
        awaitClose { job.cancel(); current.get()?.close() }
    }.conflate()

    /** Runs one session until the socket ends. Returns true if the device sent anything. */
    private suspend fun session(id: String, link: Lan35.Link, merged: MutableMap<String, JsonElement>, emit: (Map<String, JsonElement>) -> Unit): Boolean {
        dir.attach(id, link)
        up += id
        link.multiplexed = true                                 // before anything can request, so replies are not missed
        try {
            coroutineScope {
                val reader = launch(Dispatchers.IO) {
                    runCatching {
                        link.pump { frame ->
                            val dps = Lan35.dpsOf(Lan35.jsonOf(frame.plaintext))
                            if (dps.isNotEmpty()) { merged.putAll(dps); emit(merged.toMap()) }
                        }
                    }.onFailure { log("push: session with $id ended: ${it.javaClass.simpleName}") }
                }
                val beat = launch(Dispatchers.IO) {
                    runCatching { link.status(id) }              // the answer is merged by the reader; this fetches the full state
                    delay(heartbeatMs)
                    while (isActive) {
                        val seen = link.framesRead.get()
                        if (runCatching { link.heartbeat() }.isFailure) break
                        val wait = replyTimeoutMs.coerceAtMost(heartbeatMs)          // beats stay heartbeatMs apart
                        delay(wait)
                        if (link.framesRead.get() == seen) { log("push: $id did not answer a heartbeat"); break }
                        delay(heartbeatMs - wait)
                    }
                    link.close()                                // unblocks the reader
                }
                reader.join()
                beat.cancel()
            }
        } finally {
            up -= id
            dir.detach(id, link)
            link.close()
        }
        return link.framesRead.get() > 0
    }
}
