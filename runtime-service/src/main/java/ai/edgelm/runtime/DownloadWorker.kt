package ai.edgelm.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import ai.edgelm.service.DeviceProfile
import ai.edgelm.service.EdgeLMService
import ai.edgelm.service.EngineRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads a model GGUF as durable background work. WorkManager persists the job,
 * so it survives the app closing or the process being killed — on relaunch the UI
 * reconciles from the persisted WorkInfo. Runs as a foreground (dataSync) worker
 * with a progress notification and a reliable Cancel action.
 */
class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val UNIQUE = "model-download"     // unique work name (one download at a time)
        const val KEY_ID = "id"
        const val KEY_PCT = "pct"
        const val KEY_READ = "read"
        const val KEY_TOTAL = "total"
        const val KEY_ERROR = "error"
        /** Which artifact is downloading: "model" or "projector". A multimodal model is two
         *  files, and for Ultravox the projector (1.37 GB) is BIGGER than the model (808 MB) —
         *  without this the UI sat at the model's final 100% for the larger half of the job
         *  and looked hung. */
        const val KEY_PHASE = "phase"
        const val PHASE_MODEL = "model"
        const val PHASE_PROJECTOR = "projector"
        const val TAG_PREFIX = "model:"
        private const val CHANNEL = "edgelm_download"
        private const val NOTIF_ID = 2408
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_ID) ?: return@withContext Result.failure()
        val spec = ModelCatalog.byId(id) ?: return@withContext Result.failure()

        // Pick the artifact the SAME way the engine will be picked to run it: the router
        // resolves this device's engine, and that engine names the URL + format to fetch.
        // A GPU-capable device with a .litertlm model fetches that; otherwise the GGUF.
        EngineRegistry.init(applicationContext)   // LiteRT engine needs a Context
        val engine = EngineRegistry.select(spec, DeviceProfile.current())
        val artifact = engine.artifactFor(spec) ?: EngineRegistry.fallback().artifactFor(spec)
            ?: return@withContext Result.failure(workDataOf(KEY_ID to id, KEY_ERROR to "no downloadable artifact for this device"))

        createChannel()
        setForeground(foregroundInfo(spec, -1, 0, 0))

        val dest = ModelStore.fileFor(applicationContext, spec.id, artifact.format)

        // Projector-only repair. A multimodal model is two artifacts, and the second one can
        // fail on its own (or, before the mmprojUrl fix, never be attempted for audio models).
        // If the LLM is already on disk at the version we want, fetch just the missing
        // projector rather than re-pulling several hundred MB we already have. Gated on the
        // recorded version so this never short-circuits a genuine upgrade.
        val mmprojUrl = spec.mmprojUrl
        if (mmprojUrl != null && dest.exists() &&
            Hub.installedVersion(applicationContext, spec.id) == spec.version) {
            val mmDest = ModelStore.projectorFile(applicationContext, spec.id)
            if (!mmDest.exists()) {
                val err = downloadSimple(mmprojUrl, mmDest, spec)
                if (err != null) return@withContext Result.failure(workDataOf(
                    KEY_ID to id, KEY_ERROR to "Projector download failed — $err. Tap Finish download to retry."))
            }
            return@withContext Result.success(workDataOf(KEY_ID to id))
        }

        // Delta fast-path (Part 10): if the resident version matches the delta's base,
        // fetch the small delta and patch the file locally instead of re-downloading GBs.
        // Any failure falls through to the normal full download.
        if (Hub.deltaAvailable(applicationContext, spec)) {
            if (runCatching { applyDeltaUpdate(spec, artifact.format, dest) }.getOrDefault(false)) {
                Hub.recordInstalledVersion(applicationContext, spec.id, spec.version)
                if (spec.kind == "chat") {
                    ModelStore.setActive(applicationContext, spec.id)
                    runCatching {
                        applicationContext.startService(
                            Intent(applicationContext, EdgeLMService::class.java).setAction("ai.edgelm.action.LOAD"))
                    }
                }
                return@withContext Result.success(workDataOf(KEY_ID to id))
            }
            android.util.Log.w("DownloadWorker", "delta update failed for ${spec.id} — full download")
        }

        val tmp = File(dest.parentFile, "${spec.id}.${artifact.format}.part")
        try {
            // Resume: if a partial file exists, ask the server (HTTP Range) to continue
            // from where we stopped instead of restarting a multi-hundred-MB download.
            val have = if (tmp.exists()) tmp.length() else 0L
            val c = (URL(artifact.url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 30000; readTimeout = 90000   // generous — mobile + large files
                setRequestProperty("User-Agent", "EdgeLM/1.0")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
                connect()
            }
            val code = c.responseCode
            // Genuine client errors (bad URL / gone) won't fix themselves — fail fast.
            if (code in 400..499 && code != 408 && code != 429) {
                tmp.delete()
                return@withContext Result.failure(workDataOf(KEY_ID to id, KEY_ERROR to "server error $code"))
            }
            val resuming = have > 0 && code == HttpURLConnection.HTTP_PARTIAL   // 206
            var read = if (resuming) have else 0L
            val total = read + c.contentLengthLong
            c.inputStream.use { input ->
                FileOutputStream(tmp, /*append=*/resuming).use { out ->
                    val buf = ByteArray(1 shl 16); var lastPct = -1; var n: Int
                    while (input.read(buf).also { n = it } >= 0) {
                        if (isStopped) { tmp.delete(); return@withContext Result.failure() } // cancelled
                        out.write(buf, 0, n); read += n
                        val pct = if (total > 0) (read * 100 / total).toInt() else -1
                        setProgress(workDataOf(KEY_ID to id, KEY_PCT to pct, KEY_READ to read,
                            KEY_TOTAL to total, KEY_PHASE to PHASE_MODEL))
                        if (pct != lastPct) {
                            lastPct = pct
                            notify(foregroundInfo(spec, pct, read, total).notification)
                        }
                    }
                }
            }
            // Hub integrity gate (Part 10): a completed download must match its content
            // address before we install it. A tampered/corrupt artifact is deleted and the
            // job fails rather than loading untrusted weights. Legacy entries without a
            // published hash pass as UNVERIFIED (logged), so nothing regresses.
            when (val v = Hub.verify(tmp, spec, artifact.format)) {
                is Hub.Verification.Mismatch -> {
                    tmp.delete()
                    return@withContext Result.failure(workDataOf(
                        KEY_ID to id,
                        KEY_ERROR to "integrity check failed — file does not match expected SHA-256 (expected ${v.expected.take(12)}…, got ${v.actual.take(12)}…)"
                    ))
                }
                Hub.Verification.Unverified, Hub.Verification.Ok -> { /* install */ }
            }

            if (!tmp.renameTo(dest)) throw IllegalStateException("could not finalize file")

            // Multimodal models are two files: the LLM (just downloaded) + the mmproj
            // projector. Keyed on mmprojUrl, NOT on kind — audio models (kind="audio", e.g.
            // Ultravox) carry a projector too, and gating this on kind=="vision" silently
            // installed them without one, so the audio path could never load.
            if (mmprojUrl != null) {
                val mmDest = ModelStore.projectorFile(applicationContext, spec.id)
                if (!mmDest.exists()) {
                    val err = downloadSimple(mmprojUrl, mmDest, spec)
                    if (err != null) {
                        // KEEP the LLM. It transferred and verified fine; deleting it made a
                        // retry re-download 808 MB to fix a problem with the other file. The
                        // version is recorded so the card can offer "Finish download", which
                        // fetches only the projector.
                        Hub.recordInstalledVersion(applicationContext, spec.id, spec.version)
                        return@withContext Result.failure(workDataOf(
                            KEY_ID to id, KEY_ERROR to "Projector download failed — $err. Tap Finish download to retry just that file."))
                    }
                }
            }

            Hub.recordInstalledVersion(applicationContext, spec.id, spec.version)
            // Only chat models become the active generation model + warm the runtime. An
            // embedding model is a separate resident model (loaded on first /v1/embeddings),
            // so downloading it must NOT hijack the active chat model.
            if (spec.kind == "chat") {
                ModelStore.setActive(applicationContext, spec.id)      // newly downloaded => active
                runCatching {                                          // best-effort warm the runtime
                    applicationContext.startService(
                        Intent(applicationContext, EdgeLMService::class.java).setAction("ai.edgelm.action.LOAD")
                    )
                }
            }
            Result.success(workDataOf(KEY_ID to id))
        } catch (t: Throwable) {
            when {
                isStopped -> { tmp.delete(); Result.failure() }        // user cancelled
                // Transient (timeout/stall/dropped connection): keep the .part and let
                // WorkManager retry with backoff — the next run resumes via Range.
                runAttemptCount < 6 -> Result.retry()
                else -> { tmp.delete(); Result.failure(workDataOf(KEY_ID to id, KEY_ERROR to (t.message ?: "download failed"))) }
            }
        }
    }

    /** Download the delta, apply it to the resident file, verify, and swap in atomically.
     *  Returns true on success; false (with cleanup) so the caller can fall back to a full
     *  download. Never destroys the old file unless the new one is verified + in place. */
    private fun applyDeltaUpdate(spec: ModelSpec, format: String, dest: File): Boolean {
        val old = ModelStore.installedFile(applicationContext, spec.id) ?: return false
        val deltaTmp = File(dest.parentFile, "${spec.id}.delta")
        val newTmp = File(dest.parentFile, "${spec.id}.$format.new")
        try {
            val c = (URL(spec.deltaUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true; connectTimeout = 30000; readTimeout = 90000
                setRequestProperty("User-Agent", "EdgeLM/1.0"); connect()
            }
            if (c.responseCode !in 200..299) return false
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                FileOutputStream(deltaTmp).use { out ->
                    val buf = ByteArray(1 shl 16); var read = 0L; var n: Int; var lastPct = -1
                    while (input.read(buf).also { n = it } >= 0) {
                        if (isStopped) return false
                        out.write(buf, 0, n); read += n
                        val pct = if (total > 0) (read * 100 / total).toInt() else -1
                        if (pct != lastPct) { lastPct = pct; notify(foregroundInfo(spec, pct, read, total).notification) }
                    }
                }
            }
            BinaryPatch.apply(old, deltaTmp, newTmp)          // reconstruct the new file
            spec.deltaSha256?.let {                            // verify the RECONSTRUCTED file
                if (!Hub.sha256Of(newTmp).equals(it, ignoreCase = true)) {
                    android.util.Log.e("DownloadWorker", "delta verify failed"); return false
                }
            }
            // Atomic-ish swap: keep a backup of the old file until the new one is in place.
            val bak = File(dest.parentFile, "${spec.id}.$format.bak")
            if (dest.exists()) dest.renameTo(bak)
            return if (newTmp.renameTo(dest)) { bak.delete(); true }
                   else { bak.renameTo(dest); false }         // restore on failure
        } catch (t: Throwable) {
            android.util.Log.w("DownloadWorker", "delta error: ${t.message}"); return false
        } finally {
            deltaTmp.delete()
            if (newTmp.exists()) newTmp.delete()
        }
    }

    /**
     * Streaming download of the second artifact (the mmproj projector), with progress.
     *
     * "Small extra artifact" was wishful: Ultravox's projector is 1.37 GB against an 808 MB
     * model. This MUST publish [setProgress] like the main loop — reporting only to the
     * notification left the in-app UI frozen at the model's final 100% for the majority of
     * the transfer, which is indistinguishable from a hung download.
     */
    private suspend fun downloadSimple(url: String, dest: File, spec: ModelSpec): String? {
        val id = spec.id
        val tmp = File(dest.parentFile, dest.name + ".part")
        return try {
            // Resume, like the main loop. A 1.37 GB transfer that drops at 90% should continue,
            // not start over — without this a flaky connection can never finish it at all.
            val have = if (tmp.exists()) tmp.length() else 0L
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true; connectTimeout = 30000; readTimeout = 90000
                setRequestProperty("User-Agent", "EdgeLM/1.0")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
                connect()
            }
            val code = c.responseCode
            if (code !in 200..299) {
                // A stale .part against a server that won't resume: drop it so the retry is clean.
                if (have > 0 && code == 416) tmp.delete()
                return "server returned HTTP $code"
            }
            val resuming = have > 0 && code == HttpURLConnection.HTTP_PARTIAL
            var read = if (resuming) have else 0L
            val total = read + c.contentLengthLong
            // Reset the bar for this phase so it visibly restarts rather than sitting at 100%.
            setProgress(workDataOf(KEY_ID to id, KEY_PCT to 0, KEY_READ to read,
                KEY_TOTAL to total, KEY_PHASE to PHASE_PROJECTOR))
            c.inputStream.use { input ->
                FileOutputStream(tmp, /*append=*/resuming).use { out ->
                    val buf = ByteArray(1 shl 16); var n: Int; var lastPct = -1
                    while (input.read(buf).also { n = it } >= 0) {
                        // Keep the .part on stop — the next attempt resumes from here.
                        if (isStopped) return "interrupted by the system before it finished"
                        out.write(buf, 0, n); read += n
                        val pct = if (total > 0) (read * 100 / total).toInt() else -1
                        setProgress(workDataOf(KEY_ID to id, KEY_PCT to pct, KEY_READ to read,
                            KEY_TOTAL to total, KEY_PHASE to PHASE_PROJECTOR))
                        if (pct != lastPct) { lastPct = pct; notify(foregroundInfo(spec, pct, read, total).notification) }
                    }
                }
            }
            if (tmp.renameTo(dest)) null else "could not finalize the projector file"
        } catch (t: Throwable) {
            // Do NOT delete the .part: whatever transferred is resumable. Report the real
            // cause — a bare "download failed" gave no way to tell a timeout from a full disk.
            android.util.Log.w("DownloadWorker", "projector download failed for ${spec.id}", t)
            "${t.javaClass.simpleName}: ${t.message ?: "network error"}"
        }
    }

    // ---- foreground notification ---------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "Progress while downloading an AI model."; setShowBadge(false) }
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun foregroundInfo(spec: ModelSpec, pct: Int, read: Long, total: Long): ForegroundInfo {
        val cancel = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val open = PendingIntent.getActivity(
            applicationContext, 0,
            Intent(applicationContext, RuntimeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (pct >= 0) "$pct%   ·   ${mb(read)} / ${mb(total)} MB" else "Starting…"
        val n: Notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_edgelm)
            .setContentTitle("Downloading ${spec.name}")
            .setContentText(text)
            .setProgress(100, if (pct >= 0) pct else 0, pct < 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setColor(0xFF9BFF3C.toInt())
            .addAction(0, "Cancel", cancel)
            .setContentIntent(open)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIF_ID, n)
    }

    private fun notify(n: Notification) = runCatching {
        applicationContext.getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
    }

    private fun mb(b: Long) = if (b < 0) "?" else (b / 1_048_576).toString()
}
