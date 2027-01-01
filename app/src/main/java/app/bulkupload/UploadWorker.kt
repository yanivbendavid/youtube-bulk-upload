package app.bulkupload

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.ZoneId

/** Uploads the queue one video at a time, in order, until nothing is waiting. */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.app
    private val queue = app.queue
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var lastTick = 0L

    override suspend fun doWork(): Result = running.withLock {
        try {
            setForeground(getForegroundInfo())
        } catch (e: IllegalStateException) {
            // Android refuses this when a retry starts in the background. The upload still runs,
            // in shorter stretches, and resumes between them.
            if (e is CancellationException) throw e
        }
        try {
            var uploaded = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val video = queue.claimNext() ?: break
                if (uploadOne(video)) uploaded++
            }
            if (uploaded > 0) announce(if (uploaded == 1) "סרטון אחד עלה ליוטיוב" else "$uploaded סרטונים עלו ליוטיוב")
            Result.success()
        } catch (e: LimitException) {
            queue.halt(null)
            val limit = queue.hitLimit(e.kind)
            announce(e.kind.reason + " " + limit.describe(Instant.now(), ZoneId.systemDefault()))
            Result.failure()
        } catch (e: HaltException) {
            queue.halt(e.message)
            announce(e.message.orEmpty())
            Result.failure()
        } catch (_: IOException) {
            Result.retry()
        } finally {
            app.startCleanup()
            // Interrupted, e.g. by a lost connection: back in line until Android runs this again.
            queue.update { d ->
                d.copy(videos = d.videos.map { if (it.state == State.UPLOADING) it.copy(state = State.WAITING) else it })
            }
            notifications.cancel(PROGRESS_ID)
        }
    }

    private suspend fun uploadOne(video: Video): Boolean = supervisorScope {
        val upload = async {
            app.youtube.upload(
                video, { open(Uri.parse(video.uri), it) },
                onSession = { s -> queue.updateVideo(video.id) { it.copy(session = s) } },
                onProgress = { progress(video, it) },
            )
        }
        val removal = launch {
            queue.data.first { d -> d.videos.none { it.id == video.id } }
            upload.cancel()
        }
        try {
            val videoId = upload.await()
            if (queue.data.value.limit != null) queue.update { it.copy(limit = null) }
            queue.updateVideo(video.id) {
                it.copy(state = State.DONE, sent = it.size, videoId = videoId, session = null, error = null)
            }
            true
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // rethrows unless only this video was removed
            false
        } catch (e: VideoException) {
            queue.updateVideo(video.id) { it.copy(state = State.FAILED, error = e.message, session = null, sent = 0) }
            false
        } finally {
            removal.cancel()
        }
    }

    private fun progress(video: Video, sent: Long) {
        val now = System.nanoTime() / 1_000_000
        if (now - lastTick < 500 && sent != video.size) return
        lastTick = now
        queue.updateVideo(video.id, persist = false) { it.copy(sent = sent) }
        notifications.notify(PROGRESS_ID, notification(video.title, (sent * 100 / video.size).toInt()))
    }

    private fun open(uri: Uri, offset: Long): InputStream {
        val resolver = applicationContext.contentResolver
        try {
            val fd = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
            val stream: FileInputStream = fd.createInputStream()
            var left = offset
            while (left > 0) {
                val skipped = stream.skip(left)
                if (skipped <= 0) throw IOException("cannot seek")
                left -= skipped
            }
            return stream
        } catch (e: FileNotFoundException) {
            throw MissingFile(e)
        } catch (e: SecurityException) {
            throw MissingFile(e)
        }
    }

    override suspend fun getForegroundInfo() =
        ForegroundInfo(PROGRESS_ID, notification("מתחיל…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(title: String, percent: Int): Notification {
        val left = queue.data.value.videos.count { it.active }
        return builder().setContentTitle(title).setContentText("$percent% · נותרו $left בתור")
            .setProgress(100, percent, false).setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun announce(text: String) = notifications.notify(
        RESULT_ID, builder().setContentTitle(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true).build()
    )

    private fun builder() = Notification.Builder(applicationContext, App.CHANNEL)
        .setSmallIcon(R.drawable.ic_upload)
        .setContentIntent(
            PendingIntent.getActivity(
                applicationContext, 0, Intent(applicationContext, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )

    companion object {
        private const val PROGRESS_ID = 1
        private const val RESULT_ID = 2
        private val running = Mutex()
    }
}
