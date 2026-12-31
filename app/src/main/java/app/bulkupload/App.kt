package app.bulkupload

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

class App : Application() {
    val queue by lazy { Queue(File(filesDir, "queue.json")) }
    val google by lazy { Google(this, queue) }
    var youtube: YouTube
        get() = override ?: YouTube(google).also { override = it }
        set(value) { override = value }
    private var override: YouTube? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "העלאות", NotificationManager.IMPORTANCE_LOW)
        )
    }

    /** (Re)starts the worker. A running upload resumes from what YouTube already received. */
    fun startWorker() {
        val network = if (queue.data.value.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        WorkManager.getInstance(this).enqueueUniqueWork(
            WORK, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build(),
        )
    }

    /** Deletes marked originals once YouTube has finished processing them; checks back until then. */
    fun startCleanup() {
        if (queue.data.value.videos.none { it.awaitingDeletion }) return
        WorkManager.getInstance(this).enqueueUniqueWork(
            CLEANUP, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<CleanupWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(1, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build(),
        )
    }

    fun stop() {
        WorkManager.getInstance(this).cancelUniqueWork(WORK)
        queue.halt(null)
    }

    /** Reads name and size of the picked files and keeps permission to read them later. */
    fun describe(uris: List<Uri>): List<Video> = uris.mapNotNull { uri ->
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        // Separately: a file may be offered for reading only.
        val writable = runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.isSuccess
        runCatching {
            var name = ""
            var size = -1L
            var flags = 0
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, Document.COLUMN_FLAGS)
            contentResolver.query(uri, columns, null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        name = c.getString(0).orEmpty()
                        if (!c.isNull(1)) size = c.getLong(1)
                        c.getColumnIndex(Document.COLUMN_FLAGS).let { if (it >= 0) flags = c.getInt(it) }
                    }
                }
            if (size <= 0) size = contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
            if (size <= 0) return@runCatching null
            Video(
                id = UUID.randomUUID().toString(), uri = uri.toString(),
                title = YouTube.cleanTitle(name.substringBeforeLast('.').ifEmpty { name }), size = size,
                mime = contentResolver.getType(uri)?.takeIf { it.startsWith("video/") } ?: "application/octet-stream",
                deletable = writable && flags and Document.FLAG_SUPPORTS_DELETE != 0,
            )
        }.getOrNull()
    }

    companion object {
        const val CHANNEL = "uploads"
        const val WORK = "upload"
        const val CLEANUP = "cleanup"
    }
}

val Context.app get() = applicationContext as App
