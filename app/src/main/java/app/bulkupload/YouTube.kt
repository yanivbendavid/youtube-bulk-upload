package app.bulkupload

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface Tokens {
    suspend fun get(): String
    suspend fun invalidate(token: String)
}

/** The user has to do something in the app before any video can be uploaded. */
open class HaltException(message: String) : Exception(message)

/** Nothing more can be uploaded until a daily limit ends. */
class LimitException(val kind: LimitKind) : HaltException(kind.reason)

/** This video cannot be uploaded; others may. */
class VideoException(message: String) : Exception(message)

/** The picked file was deleted or can no longer be read. */
class MissingFile(cause: Throwable) : IOException(cause)

class YouTube(
    private val tokens: Tokens,
    private val base: String = "https://www.googleapis.com",
    private val retryDelayMs: Long = 2_000,
) {
    private val http = OkHttpClient.Builder()
        .followRedirects(false) // 308 means "resume" here, not a redirect
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.MINUTES)
        .build()

    private class Reply(val code: Int, val body: String, val location: String?, val range: String?)

    /** Name of the channel uploads will go to, or null if the account has none. */
    suspend fun channelName(): String? {
        repeat(2) {
            val token = tokens.get()
            val r = send(Request.Builder().url("$base/youtube/v3/channels?part=snippet&mine=true"), token)
            if (r.code == 401 && !r.body.contains("youtubeSignupRequired")) return@repeat tokens.invalidate(token)
            if (r.code != 200) throw failure(r)
            val items = JSONObject(r.body).optJSONArray("items") ?: return null
            return items.optJSONObject(0)?.getJSONObject("snippet")?.getString("title")
        }
        throw HaltException("ההתחברות לגוגל פגה. התחבר שוב.")
    }

    /** uploadStatus by video id. Ids YouTube no longer knows are absent. At most 50 ids. */
    suspend fun uploadStatus(ids: List<String>): Map<String, String> {
        repeat(2) {
            val token = tokens.get()
            val r = send(Request.Builder().url("$base/youtube/v3/videos?part=status&id=${ids.joinToString(",")}"), token)
            if (r.code == 401) return@repeat tokens.invalidate(token)
            if (r.code in RETRY) throw IOException("HTTP ${r.code}")
            if (r.code != 200) throw failure(r)
            val items = JSONObject(r.body).optJSONArray("items") ?: return emptyMap()
            return (0 until items.length()).map { items.getJSONObject(it) }
                .associate { it.getString("id") to it.getJSONObject("status").getString("uploadStatus") }
        }
        throw HaltException("ההתחברות לגוגל פגה. התחבר שוב.")
    }

    /**
     * Uploads one video and returns its YouTube id. Continues [Video.session] when there is one.
     * Throws IOException when the network keeps failing; calling again later resumes.
     */
    suspend fun upload(
        video: Video,
        open: (offset: Long) -> InputStream,
        onSession: (String?) -> Unit,
        onProgress: (Long) -> Unit,
    ): String {
        var session = video.session
        var best = 0L
        var failures = 0
        var rejectedTokens = 0
        var sessions = 0
        while (true) {
            try {
                val token = tokens.get()
                val r: Reply
                if (session == null) {
                    if (++sessions > 3) throw VideoException("יוטיוב סירב להמשיך את ההעלאה. נסה שוב.")
                    r = start(video, token)
                    if (r.code == 200 && r.location != null) {
                        session = r.location
                        onSession(session)
                        continue
                    }
                } else {
                    // Always ask how much arrived: it may be everything, if only the reply was lost.
                    val query = Request.Builder().url(session)
                        .header("Content-Range", "bytes */${video.size}").put(ByteArray(0).toRequestBody())
                    val status = send(query, token)
                    videoId(status)?.let { return it }
                    if (status.code == 308) {
                        val offset = status.range?.substringAfter('-')?.toLongOrNull()?.plus(1) ?: 0
                        if (offset > best) { best = offset; failures = 0; rejectedTokens = 0; sessions = 0 }
                        onProgress(offset)
                        r = send(put(session, video, offset, open, onProgress), token)
                        videoId(r)?.let { return it }
                        if (r.code == 308) throw IOException("incomplete")
                    } else r = status
                }
                when (r.code) {
                    401 -> {
                        if (r.body.contains("youtubeSignupRequired")) throw failure(r)
                        if (++rejectedTokens > 2) throw HaltException("ההתחברות לגוגל פגה. התחבר שוב.")
                        tokens.invalidate(token)
                    }
                    404, 410 -> if (session != null) { session = null; onSession(null) } else throw failure(r)
                    in RETRY -> throw IOException("HTTP ${r.code}")
                    else -> throw failure(r)
                }
            } catch (_: MissingFile) {
                throw VideoException("הקובץ נמחק או שאין אליו גישה. בחר אותו מחדש.")
            } catch (e: IOException) {
                if (++failures > 4) throw e
                delay(retryDelayMs shl (failures - 1))
            }
        }
    }

    private suspend fun start(video: Video, token: String): Reply {
        val body = JSONObject()
            .put("snippet", JSONObject()
                .put("title", cleanTitle(video.title))
                .put("description", video.options.description.filter { it != '<' && it != '>' })
                .put("categoryId", "22"))
            .put("status", JSONObject()
                .put("privacyStatus", video.options.privacy.api)
                .put("selfDeclaredMadeForKids", video.options.madeForKids))
        return send(
            Request.Builder().url("$base/upload/youtube/v3/videos?uploadType=resumable&part=snippet,status")
                .header("X-Upload-Content-Length", video.size.toString())
                .header("X-Upload-Content-Type", video.mime)
                .post(body.toString().toRequestBody("application/json; charset=UTF-8".toMediaTypeOrNull())),
            token,
        )
    }

    private fun put(
        session: String, video: Video, offset: Long, open: (Long) -> InputStream, onProgress: (Long) -> Unit,
    ): Request.Builder {
        val body = object : RequestBody() {
            override fun contentType() = video.mime.toMediaTypeOrNull()
            override fun contentLength() = video.size - offset
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                open(offset).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var position = offset
                    while (position < video.size) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), video.size - position).toInt())
                        if (n < 0) throw IOException("file ended early")
                        sink.write(buffer, 0, n)
                        position += n
                        onProgress(position)
                    }
                }
            }
        }
        return Request.Builder().url(session)
            .header("Content-Range", "bytes $offset-${video.size - 1}/${video.size}").put(body)
    }

    private suspend fun send(request: Request.Builder, token: String): Reply = suspendCancellableCoroutine { c ->
        val call = http.newCall(request.header("Authorization", "Bearer $token").build())
        c.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = c.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use {
                        Reply(it.code, it.body?.string().orEmpty(), it.header("Location"), it.header("Range"))
                    }
                } catch (e: IOException) {
                    return c.resumeWithException(e)
                }
                c.resume(reply)
            }
        })
    }

    private fun videoId(r: Reply): String? =
        if (r.code == 200 || r.code == 201) JSONObject(r.body).getString("id") else null

    private fun failure(r: Reply): Exception {
        val error = runCatching { JSONObject(r.body).getJSONObject("error") }.getOrNull()
        val reason = error?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty()
        val detail = error?.optString("message").orEmpty().replace(Regex("<[^>]*>"), "")
        if (reason == "rateLimitExceeded" && detail.contains("per minute", ignoreCase = true)) {
            return IOException(detail) // passes by itself; retried like a network problem
        }
        return when (reason) {
            "quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded" ->
                LimitException(LimitKind.PROJECT)
            "uploadLimitExceeded" ->
                LimitException(LimitKind.CHANNEL)
            "youtubeSignupRequired" -> HaltException("לחשבון הזה אין ערוץ יוטיוב. צור ערוץ או בחר חשבון אחר.")
            "accessNotConfigured", "SERVICE_DISABLED" ->
                HaltException("YouTube Data API v3 לא מופעל בפרויקט שלך ב-Google Cloud.")
            "insufficientPermissions" -> HaltException("חסרה הרשאה ליוטיוב. התחבר שוב וסמן את כל ההרשאות.")
            "invalidTitle" -> VideoException("יוטיוב לא קיבל את הכותרת. שנה אותה ונסה שוב.")
            "invalidDescription" -> VideoException("יוטיוב לא קיבל את התיאור. קצר אותו ונסה שוב.")
            else -> VideoException("יוטיוב דחה את הסרטון (${r.code} $reason) $detail".trim())
        }
    }

    companion object {
        private val RETRY = setOf(500, 502, 503, 504)

        /** YouTube rejects angle brackets, empty titles and titles over 100 characters. */
        fun cleanTitle(title: String) =
            title.filter { it != '<' && it != '>' }.trim().take(100).trimEnd(Char::isHighSurrogate).ifEmpty { "סרטון" }
    }
}
