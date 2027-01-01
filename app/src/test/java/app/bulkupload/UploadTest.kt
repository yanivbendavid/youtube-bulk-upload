package app.bulkupload

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Behaves like YouTube's resumable upload endpoint and checks what actually arrived. */
class FakeYouTube : Dispatcher() {
    class Session(val total: Int, val meta: JSONObject) { var data = ByteArray(0); var id: String? = null }
    val sessions = mutableListOf<Session>()
    /** Each entry replaces the reply to one body upload, after keeping that many bytes. */
    val faults = ArrayDeque<Pair<Int, MockResponse>>()
    var startReplies = ArrayDeque<MockResponse>()
    var validToken = "t1"
    val statuses = mutableMapOf<String, String>()
    lateinit var server: MockWebServer

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val r = request
        if (r.getHeader("Authorization") != "Bearer $validToken") return error(401, "authError")
        if (r.method == "GET") return MockResponse().setBody(statuses.entries.joinToString(",", """{"items":[""", "]}") {
            """{"id":"${it.key}","status":{"uploadStatus":"${it.value}"}}""" })
        if (r.method == "POST") {
            startReplies.removeFirstOrNull()?.let { return it }
            sessions += Session(r.getHeader("X-Upload-Content-Length")!!.toInt(), JSONObject(r.body.readUtf8()))
            return MockResponse().setHeader("Location", server.url("/session/${sessions.size - 1}").toString())
        }
        val s = sessions.getOrNull(r.path!!.substringAfterLast('/').toInt()) ?: return MockResponse().setResponseCode(404)
        val range = r.getHeader("Content-Range")!!
        if (range.startsWith("bytes */")) return status(s)
        val from = range.removePrefix("bytes ").substringBefore('-').toInt()
        assertEquals("upload must continue exactly where it stopped", s.data.size, from)
        val body = r.body.readByteArray()
        val fault = faults.removeFirstOrNull()
        s.data += if (fault == null) body else body.copyOf(minOf(fault.first, body.size))
        if (s.data.size == s.total) s.id = "video${sessions.indexOf(s)}"
        return fault?.second ?: status(s)
    }

    private fun status(s: Session) = s.id?.let { MockResponse().setResponseCode(201).setBody("""{"id":"$it"}""") }
        ?: MockResponse().setResponseCode(308).apply { if (s.data.isNotEmpty()) setHeader("Range", "bytes=0-${s.data.size - 1}") }

    companion object {
        fun error(code: Int, reason: String) = MockResponse().setResponseCode(code)
            .setBody("""{"error":{"message":"m","errors":[{"reason":"$reason"}]}}""")
        val DROP get() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = App::class)
class UploadTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>() as App
    private val fake = FakeYouTube()
    private val server = MockWebServer()
    private var token = "t1"
    private val tokens = object : Tokens {
        override suspend fun get() = token
        override suspend fun invalidate(token: String) { this@UploadTest.token = "t2" }
    }

    @Before fun start() {
        fake.server = server
        server.dispatcher = fake
        server.start()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(app)
        app.youtube = YouTube(tokens, server.url("/").toString().trimEnd('/'), retryDelayMs = 1)
    }
    @After fun end() = server.shutdown()

    private fun content(i: Int) = ByteArray(300_000 + i) { (it * 31 + i).toByte() }

    private fun addVideos(n: Int) = app.queue.add((0 until n).map { i ->
        val f = File(app.cacheDir, "v$i.mp4").apply { writeBytes(content(i)) }
        Video("id$i", Uri.fromFile(f).toString(), "סרטון $i", f.length(), "video/mp4")
    })

    private fun work() = runBlocking { TestListenableWorkerBuilder<UploadWorker>(app).build().doWork() }
    private val videos get() = app.queue.data.value.videos

    private fun assertAllArrived(n: Int) {
        val finished = fake.sessions.filter { it.id != null }
        assertEquals("each video once", n, finished.size)
        finished.forEachIndexed { i, s -> assertArrayEquals(content(i), s.data) }
        assertTrue(videos.all { it.state == State.DONE && it.videoId != null })
    }

    @Test fun uploadsWholeBatchWithSharedOptions() {
        addVideos(5)
        app.queue.update { it.copy(options = Options("תיאור", Privacy.UNLISTED, false)) }
        app.queue.enqueueAll()
        assertEquals(Result.success(), work())
        assertAllArrived(5)
        val m = fake.sessions[3].meta
        assertEquals("סרטון 3", m.getJSONObject("snippet").getString("title"))
        assertEquals("תיאור", m.getJSONObject("snippet").getString("description"))
        assertEquals("unlisted", m.getJSONObject("status").getString("privacyStatus"))
        assertFalse(m.getJSONObject("status").getBoolean("selfDeclaredMadeForKids"))
    }

    @Test fun resumesAfterDroppedConnectionAndServerError() {
        addVideos(2); app.queue.enqueueAll()
        fake.faults += 100_000 to FakeYouTube.DROP
        fake.faults += 50_000 to MockResponse().setResponseCode(503)
        assertEquals(Result.success(), work())
        assertAllArrived(2)
        assertEquals(2, fake.sessions.size)
    }

    @Test fun lostFinalReplyDoesNotUploadTwice() {
        addVideos(1); app.queue.enqueueAll()
        fake.faults += Int.MAX_VALUE to FakeYouTube.DROP
        assertEquals(Result.success(), work())
        assertAllArrived(1)
        assertEquals(1, fake.sessions.size)
    }

    @Test fun longOutageRetriesLaterFromSamePointEvenAfterRestart() {
        addVideos(1); app.queue.enqueueAll()
        fake.faults += 120_000 to FakeYouTube.DROP
        repeat(6) { fake.faults += 0 to FakeYouTube.DROP }
        assertEquals(Result.retry(), work())
        assertEquals(State.WAITING, videos[0].state)
        // what a fresh process would load from disk
        val reloaded = Queue(File(app.filesDir, "queue.json")).claimNext()!!
        assertNotNull(reloaded.session)
        fake.faults.clear()
        assertEquals(Result.success(), work())
        assertAllArrived(1)
        assertEquals(1, fake.sessions.size)
    }

    @Test fun expiredSessionStartsOver() {
        addVideos(1); app.queue.enqueueAll()
        app.queue.updateVideo("id0") { it.copy(session = server.url("/session/99").toString()) }
        assertEquals(Result.success(), work())
        assertAllArrived(1)
    }

    @Test fun expiredTokenIsRefreshed() {
        addVideos(2); app.queue.enqueueAll()
        fake.validToken = "t2"
        assertEquals(Result.success(), work())
        assertAllArrived(2)
    }

    @Test fun badVideoDoesNotBlockTheOthers() {
        addVideos(3)
        File(app.cacheDir, "v0.mp4").delete()
        app.queue.enqueueAll()
        assertEquals(Result.success(), work())
        assertEquals(listOf(State.FAILED, State.DONE, State.DONE), videos.map { it.state })
        assertTrue(videos[0].error!!.contains("הקובץ"))
    }

    @Test fun dailyLimitStopsAndKeepsTheRest() {
        addVideos(3); app.queue.enqueueAll()
        fake.startReplies += FakeYouTube.error(400, "uploadLimitExceeded")
        assertEquals(Result.failure(), work())
        assertTrue(videos.all { it.state == State.READY })
        val limit = app.queue.data.value.limit!!
        assertEquals(LimitKind.CHANNEL, limit.kind)
        assertEquals("survives a restart", limit.until.toEpochMilli(),
            Queue(File(app.filesDir, "queue.json")).data.value.limit!!.until.toEpochMilli())
        app.queue.enqueueAll()
        fake.startReplies += FakeYouTube.error(400, "uploadLimitExceeded")
        assertEquals(Result.failure(), work())
        assertEquals("trying early does not push the end back", limit, app.queue.data.value.limit)
        app.queue.enqueueAll()
        assertEquals(Result.success(), work())
        assertAllArrived(3)
        assertNull(app.queue.data.value.limit)
    }

    @Test fun perMinuteLimitIsRetriedButDailyOneStops() {
        addVideos(1); app.queue.enqueueAll()
        fun limited(per: String) = MockResponse().setResponseCode(403).setBody(
            """{"error":{"message":"Quota exceeded for limit 'Uploads $per'","errors":[{"reason":"rateLimitExceeded"}]}}""")
        fake.startReplies += limited("per minute")
        fake.startReplies += limited("per day")
        assertEquals(Result.failure(), work())
        assertEquals(LimitKind.PROJECT, app.queue.data.value.limit!!.kind)
        assertTrue(fake.startReplies.isEmpty())
    }

    @Test fun markingAllSkipsUploadedAndUndeletableVideos() {
        val v = Video("a", "u", "t", 1, "video/mp4", deletable = true)
        app.queue.add(listOf(v, v.copy(id = "b", uri = "u2", deletable = false),
            v.copy(id = "c", uri = "u3", state = State.DONE), v.copy(id = "d", uri = "u4", state = State.UPLOADING)))
        app.queue.setDeleteAfterAll(true)
        assertEquals(listOf("a", "d"), videos.filter { it.deleteAfter }.map { it.id })
        app.queue.updateVideo("d") { it.copy(state = State.DONE) }
        app.queue.setDeleteAfterAll(false)
        assertTrue("unmarking also rescues one waiting for deletion", videos.none { it.deleteAfter })
    }

    @Test fun changingOptionsAfterStopOpensNewSession() {
        addVideos(1); app.queue.enqueueAll()
        app.queue.updateVideo("id0") { it.copy(session = "old", sent = 5) }
        app.queue.halt(null)
        app.queue.update { it.copy(options = it.options.copy(privacy = Privacy.PUBLIC)) }
        app.queue.enqueueAll()
        assertNull(videos[0].session)
    }

    /** Stands in for the system picker's files: name and size come from a query, bytes from a descriptor. */
    class Picked : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
            assertEquals("android:deleteDocument", method)
            deletions += (extras!!.get("uri") as Uri).lastPathSegment!!
            if (refuse) throw IllegalStateException("no")
            return android.os.Bundle()
        }
        override fun getType(uri: Uri) = "video/mp4"
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) =
            android.database.MatrixCursor(arrayOf("_display_name", "_size")).apply {
                addRow(arrayOf<Any?>("יום הולדת.2026.mp4", if (uri.lastPathSegment == "nosize") null else 300_000))
            }
        override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
            if (uri.lastPathSegment == "gone") throw java.io.FileNotFoundException()
            return android.os.ParcelFileDescriptor.open(
                File(context!!.cacheDir, "v0.mp4"), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri: Uri, v: android.content.ContentValues?) = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, v: android.content.ContentValues?, s: String?, a: Array<String>?) = 0
    }

    @Test fun pickedFilesAreDescribedAndUploadedWithResume() {
        File(app.cacheDir, "v0.mp4").writeBytes(content(0))
        org.robolectric.Robolectric.setupContentProvider(Picked::class.java, "picked")
        val found = app.describe(listOf("a", "nosize").map { Uri.parse("content://picked/$it") })
        assertEquals(listOf("יום הולדת.2026", "יום הולדת.2026"), found.map { it.title })
        assertEquals(listOf(300_000L, 300_000L), found.map { it.size })
        app.queue.add(found.take(1)); app.queue.add(found.take(1).map { it.copy(id = "again") })
        assertEquals("the same file is not queued twice", 1, videos.size)
        app.queue.enqueueAll()
        fake.faults += 100_000 to FakeYouTube.DROP
        assertEquals(Result.success(), work())
        assertAllArrived(1)
    }

    private val deletions get() = Companion.deletions
    companion object { val deletions = mutableListOf<String>(); var refuse = false }

    private fun cleanup() = runBlocking { TestListenableWorkerBuilder<CleanupWorker>(app).build().doWork() }

    /** Three uploaded videos, the first two marked for deletion. */
    private fun uploadedAndMarked() {
        deletions.clear(); refuse = false
        org.robolectric.Robolectric.setupContentProvider(Picked::class.java, "picked")
        File(app.cacheDir, "v0.mp4").writeBytes(content(0))
        app.queue.add((0..2).map { Video("id$it", "content://picked/f$it", "t", 300_000, "video/mp4", deletable = true) })
        app.queue.setDeleteAfter("id0", true); app.queue.setDeleteAfter("id1", true)
        app.queue.enqueueAll()
        assertEquals(Result.success(), work())
    }

    @Test fun deletesOnlyMarkedVideosAndOnlyOnceProcessed() {
        uploadedAndMarked()
        fake.statuses += mapOf("video0" to "uploaded", "video1" to "processed", "video2" to "processed")
        assertEquals(Result.retry(), cleanup())
        assertEquals(listOf("f1"), deletions)
        app.queue.clearDone()
        assertEquals("the one still waiting is kept", listOf("id0"), videos.map { it.id })
        fake.statuses["video0"] = "processed"
        assertEquals(Result.success(), cleanup())
        assertEquals(listOf("f1", "f0"), deletions)
        assertTrue(videos.single().deleted)
    }

    @Test fun rejectedOrVanishedVideosKeepTheirOriginal() {
        uploadedAndMarked()
        fake.statuses += mapOf("video0" to "rejected")
        assertEquals(Result.success(), cleanup())
        assertTrue(deletions.isEmpty())
        assertTrue(videos.take(2).all { !it.deleted && it.error!!.contains("המקור נשמר") })
    }

    @Test fun untickedOrRequeuedFilesAreNotDeleted() {
        uploadedAndMarked()
        fake.statuses += mapOf("video0" to "processed", "video1" to "processed")
        app.queue.setDeleteAfter("id0", false)
        app.queue.add(listOf(videos[1].copy(id = "again", state = State.READY, videoId = null)))
        cleanup()
        assertTrue(deletions.isEmpty())
    }

    @Test fun failedDeletionIsReported() {
        uploadedAndMarked(); refuse = true
        fake.statuses += mapOf("video0" to "processed", "video1" to "processed")
        assertEquals(Result.success(), cleanup())
        assertTrue(videos.take(2).all { !it.deleted && it.error!!.contains("נכשלה") })
    }

    @Test fun queueSavedByVersion1StillLoads() {
        val f = File(app.cacheDir, "old.json").apply { writeText("""{"options":{"description":"","privacy":"PRIVATE","kids":false},"wifiOnly":true,"account":"a","channel":"c","videos":[{"id":"1","uri":"u","title":"t","size":1,"mime":"video/mp4","state":"READY","sent":0,"options":{"description":"","privacy":"PRIVATE","kids":false}}]}""") }
        val d = Queue(f).data.value
        assertEquals("a", d.account)
        assertFalse(d.videos.single().deleteAfter)
    }

    @Test fun titlesAreMadeValid() {
        assertEquals("ab", YouTube.cleanTitle(" <a>b "))
        assertEquals("סרטון", YouTube.cleanTitle("<>"))
        assertEquals(100, YouTube.cleanTitle("x".repeat(300)).length)
    }
}
