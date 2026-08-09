package ai.edgelm.internal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import ai.edgelm.EdgeLMUnavailableException
import ai.edgelm.contract.IEdgeLMService
import ai.edgelm.contract.ITokenCallback
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.resume

/**
 * Manages the Binder connection to the runtime-service and adapts the
 * callback-based AIDL into coroutines/Flow.
 *
 * Distribution-safe: if the runtime app is absent or never binds, we DON'T hang —
 * we detect it and throw [EdgeLMUnavailableException] so callers can fall back or
 * prompt the user to install the runtime.
 */
internal class RuntimeConnection(private val context: Context) {

    companion object {
        const val RUNTIME_PACKAGE = "ai.edgelm.runtime"
        private const val RUNTIME_CLASS = "ai.edgelm.service.EdgeLMService"
        private const val BIND_TIMEOUT_MS = 8_000L   // model loads in onCreate (~2s); allow slack
    }

    private val runtimeComponent = ComponentName(RUNTIME_PACKAGE, RUNTIME_CLASS)

    @Volatile private var service: IEdgeLMService? = null
    @Volatile private var failed = false
    private val waiters = CopyOnWriteArrayList<CancellableContinuation<IEdgeLMService?>>()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = IEdgeLMService.Stub.asInterface(binder)
            service = s
            drain { it.resume(s) }
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
        override fun onNullBinding(name: ComponentName?) { failed = true; drain { it.resume(null) } }
        override fun onBindingDied(name: ComponentName?)  { service = null; failed = true; drain { it.resume(null) } }
    }

    private inline fun drain(action: (CancellableContinuation<IEdgeLMService?>) -> Unit) {
        val snapshot = waiters.toList(); waiters.clear(); snapshot.forEach(action)
    }

    /** Is the runtime app installed at all? (Cheap PackageManager check.) */
    fun isRuntimeInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(RUNTIME_PACKAGE, 0); true
    }.getOrDefault(false)

    /** Attempt to bind. Returns false immediately if the runtime isn't installed / bind is refused. */
    fun bind(): Boolean {
        if (!isRuntimeInstalled()) { failed = true; return false }
        val ok = runCatching {
            context.bindService(Intent().setComponent(runtimeComponent), conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!ok) failed = true
        return ok
    }

    fun unbind() {
        runCatching { context.unbindService(conn) }
        service = null
    }

    /** Suspend until connected, or throw [EdgeLMUnavailableException] on absence/timeout. */
    private suspend fun awaitService(): IEdgeLMService {
        service?.let { return it }
        val svc = withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                service?.let { cont.resume(it); return@suspendCancellableCoroutine }
                if (failed)  { cont.resume(null); return@suspendCancellableCoroutine }
                waiters.add(cont)
                cont.invokeOnCancellation { waiters.remove(cont) }
            }
        }
        return svc ?: throw EdgeLMUnavailableException(
            if (!isRuntimeInstalled())
                "EdgeLM Runtime is not installed on this device."
            else
                "EdgeLM Runtime did not respond within ${BIND_TIMEOUT_MS}ms."
        )
    }

    /** Turn one AIDL streaming request into a cold Flow<String>. */
    fun stream(model: String, sessionId: String, prompt: String, priority: Int): Flow<String> = callbackFlow {
        val svc = awaitService()   // throws EdgeLMUnavailableException instead of hanging
        val cb = object : ITokenCallback.Stub() {
            override fun onTokens(chunk: String) { trySend(chunk) }
            override fun onDone(tokenCount: Int, elapsedMs: Long) { close() }
            override fun onError(message: String) { close(RuntimeException(message)) }
        }
        val requestId = svc.submit(model, sessionId, prompt, priority, cb)
        awaitClose { runCatching { svc.cancel(requestId) } }
    }

    /**
     * One multimodal request (image or audio) as a cold Flow<String>.
     *
     * The bytes go over a **pipe**, not the Binder transaction: a parcel is capped around
     * 1 MB and a photo or a few seconds of WAV blows straight through that. We hand the
     * runtime the read end, pump the payload from a daemon thread, and close — the runtime
     * reads to EOF. [openPayload] is called lazily, on collect, so nothing is opened for a
     * Flow that's never collected.
     */
    private fun multimodal(
        vision: Boolean,
        prompt: String,
        openPayload: () -> java.io.InputStream,
    ): Flow<String> = callbackFlow {
        val svc = awaitService()   // throws EdgeLMUnavailableException instead of hanging
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]

        // Pump on our own thread: the runtime reads the fd on ITS worker, so writing from
        // this thread would deadlock the moment the payload exceeds the pipe buffer (64 KB).
        // On failure we closeWithError rather than plain-close, so the runtime sees a broken
        // pipe instead of a silently truncated image and captioning half a photo.
        val pump = Thread({
            val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
            try {
                openPayload().use { input -> input.copyTo(out) }
                out.close()
            } catch (t: Throwable) {
                runCatching { write.closeWithError(t.message ?: "media read failed") }
                runCatching { out.close() }
            }
        }, "edgelm-media-pump").apply { isDaemon = true }

        val cb = object : ITokenCallback.Stub() {
            override fun onTokens(chunk: String) { trySend(chunk) }
            override fun onDone(tokenCount: Int, elapsedMs: Long) { close() }
            override fun onError(message: String) { close(RuntimeException(message)) }
        }
        val requestId = try {
            if (vision) svc.describeImage(prompt, read, cb) else svc.transcribeAudio(prompt, read, cb)
        } catch (t: Throwable) {
            // Never leak the pipe if the transaction itself fails (runtime died mid-call).
            runCatching { read.close() }; runCatching { write.close() }
            throw t
        }
        // The fd was duped into the runtime during the Binder marshal; drop our copy so the
        // runtime's read sees EOF when the pump finishes.
        runCatching { read.close() }
        pump.start()

        awaitClose { runCatching { svc.cancel(requestId) } }
    }

    /**
     * Live captions from a continuous PCM stream (AUDIO).
     *
     * Unlike [multimodal] this is open-ended, so the payload is *pushed*: [pump] writes
     * 16 kHz mono s16le samples until the supplied `stopped` check flips, which happens when
     * the collector's scope is cancelled. Ending the pump closes the write end, the runtime
     * reads EOF, finishes the last utterance, and completes the Flow.
     */
    fun liveTranscribe(
        prompt: String,
        pump: (out: java.io.OutputStream, stopped: () -> Boolean) -> Unit,
    ): Flow<String> = callbackFlow {
        val svc = awaitService()
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)

        val source = Thread({
            val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
            try {
                pump(out) { stop.get() }
                out.close()
            } catch (t: Throwable) {
                runCatching { write.closeWithError(t.message ?: "audio capture failed") }
                runCatching { out.close() }
                // Surface the *capture* failure (mic denied, device busy) rather than letting
                // the collector see the runtime's downstream "broken pipe" instead.
                close(t)
            }
        }, "edgelm-live-audio").apply { isDaemon = true }

        val cb = object : ITokenCallback.Stub() {
            override fun onTokens(chunk: String) { trySend(chunk) }
            override fun onDone(tokenCount: Int, elapsedMs: Long) { close() }
            override fun onError(message: String) { close(RuntimeException(message)) }
        }
        val requestId = try {
            svc.startAudioStream(prompt, read, cb)
        } catch (t: Throwable) {
            runCatching { read.close() }; runCatching { write.close() }
            throw t
        }
        runCatching { read.close() }
        source.start()

        awaitClose {
            stop.set(true)                              // stops the mic → EOF → runtime wraps up
            runCatching { svc.cancel(requestId) }
        }
    }

    /** Describe / answer about an image (VISION). [openImage] yields encoded jpg/png/webp bytes. */
    fun describeImage(prompt: String, openImage: () -> java.io.InputStream): Flow<String> =
        multimodal(vision = true, prompt = prompt, openPayload = openImage)

    /** Transcribe / answer about audio (AUDIO). [openAudio] yields wav/mp3/flac bytes. */
    fun transcribeAudio(prompt: String, openAudio: () -> java.io.InputStream): Flow<String> =
        multimodal(vision = false, prompt = prompt, openPayload = openAudio)

    suspend fun warmModels(): List<String> = awaitService().warmModels().toList()

    /** Does the calling app currently hold [capability]? (Binder resolves our own UID.) */
    suspend fun hasCapability(capability: String): Boolean =
        runCatching { awaitService().hasCapability(capability) }.getOrDefault(false)

    /** True if [capability] is high-risk and requires launching the consent UI first. */
    suspend fun capabilityNeedsConsent(capability: String): Boolean =
        runCatching { awaitService().capabilityNeedsConsent(capability) }.getOrDefault(false)
}
