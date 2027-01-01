package app.bulkupload

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.io.IOException

/**
 * Deletes originals the user marked, but only after YouTube reports the video as processed.
 * A finished upload is not enough: YouTube can still reject a video, and the original would be the only copy.
 */
class CleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val queue = context.app.queue

    override suspend fun doWork(): Result {
        try {
            waiting().chunked(50).forEach { batch ->
                val status = applicationContext.app.youtube.uploadStatus(batch.mapNotNull { it.videoId })
                batch.forEach { settle(it, status[it.videoId]) }
            }
        } catch (_: IOException) {
            return Result.retry()
        } catch (_: LimitException) { // the quota for questions, not for uploads
            return Result.retry()
        } catch (e: HaltException) {
            queue.update { it.copy(notice = e.message) }
            return Result.retry()
        } catch (_: VideoException) {
            return Result.retry()
        }
        return if (waiting().isEmpty()) Result.success() else Result.retry()
    }

    private fun waiting() = queue.data.value.videos.filter { it.awaitingDeletion }

    private fun settle(checked: Video, status: String?) {
        when (status) {
            "uploaded" -> return // still processing
            "processed" -> Unit
            null -> return keep(checked, "הסרטון כבר לא נמצא ביוטיוב. המקור נשמר בנייד.")
            else -> return keep(checked, "יוטיוב דחה את הסרטון אחרי ההעלאה. המקור נשמר בנייד.")
        }
        val videos = queue.data.value.videos
        // The user may have unticked it, or queued the same file again, while we were asking.
        if (videos.none { it.id == checked.id && it.awaitingDeletion }) return
        if (videos.any { it.uri == checked.uri && it.state != State.DONE }) return
        val deleted = try {
            DocumentsContract.deleteDocument(applicationContext.contentResolver, Uri.parse(checked.uri))
        } catch (_: Exception) { // providers throw anything here, across the process boundary
            false
        }
        if (deleted) queue.updateVideo(checked.id) { it.copy(deleted = true) }
        else keep(checked, "הועלה, אבל המחיקה מהנייד נכשלה.")
    }

    private fun keep(video: Video, why: String) =
        queue.updateVideo(video.id) { it.copy(error = why, deleteAfter = false) }
}
