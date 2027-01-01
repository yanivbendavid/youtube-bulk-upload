package app.bulkupload

import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

enum class State { READY, WAITING, UPLOADING, DONE, FAILED }

enum class Privacy(val api: String, val label: String) {
    PRIVATE("private", "פרטי"), UNLISTED("unlisted", "לא רשום"), PUBLIC("public", "ציבורי")
}

/** Settings shared by every video in a batch. */
data class Options(
    val description: String = "",
    val privacy: Privacy = Privacy.PRIVATE,
    val madeForKids: Boolean = false,
)

data class Video(
    val id: String,
    val uri: String,
    val title: String,
    val size: Long,
    val mime: String,
    val state: State = State.READY,
    val sent: Long = 0,
    /** Resumable session; it already carries the title and options it was opened with. */
    val session: String? = null,
    val options: Options = Options(),
    val videoId: String? = null,
    val error: String? = null,
    /** Whether the picked file can be deleted at all; cloud and read-only files cannot. */
    val deletable: Boolean = false,
    val deleteAfter: Boolean = false,
    val deleted: Boolean = false,
) {
    /** On YouTube, with the original still waiting to be deleted from the phone. */
    val awaitingDeletion get() = state == State.DONE && deleteAfter && !deleted && error == null
    val active get() = state == State.WAITING || state == State.UPLOADING
}

data class Data(
    val videos: List<Video> = emptyList(),
    val options: Options = Options(),
    val wifiOnly: Boolean = true,
    val account: String? = null,
    val channel: String? = null,
    /** Why the whole queue stopped, if it did. */
    val notice: String? = null,
    /** The last daily limit that was hit, until an upload succeeds again. */
    val limit: Limit? = null,
)

/** The queue and settings, kept in one small JSON file so they survive the app being killed. */
class Queue(path: File) {
    private val file = AtomicFile(path)
    private val flow = MutableStateFlow(load())
    val data = flow.asStateFlow()

    @Synchronized
    fun update(persist: Boolean = true, change: (Data) -> Data) {
        flow.value = change(flow.value)
        if (persist) save(flow.value)
    }

    fun updateVideo(id: String, persist: Boolean = true, change: (Video) -> Video) =
        update(persist) { d -> d.copy(videos = d.videos.map { if (it.id == id) change(it) else it }) }

    fun add(new: List<Video>) = update { d ->
        val known = d.videos.filter { it.state != State.DONE }.map { it.uri }.toSet()
        d.copy(videos = d.videos + new.filter { it.uri !in known }, notice = null)
    }

    fun rename(id: String, title: String) = updateVideo(id) { it.copy(title = title, session = null, sent = 0) }

    fun setDeleteAfter(id: String, on: Boolean) = updateVideo(id) {
        if (it.deleted || !it.deletable) it
        else it.copy(deleteAfter = on, error = if (it.state == State.DONE) null else it.error)
    }

    /** Videos still waiting for deletion stay, or their originals would never be removed. */
    fun clearDone() = update { d ->
        d.copy(videos = d.videos.filter { it.state != State.DONE || it.awaitingDeletion })
    }

    /** Puts everything not yet uploaded in line, with the current shared settings. */
    fun enqueueAll() = update { d ->
        d.copy(notice = null, videos = d.videos.map {
            when {
                it.state != State.READY && it.state != State.FAILED -> it
                it.options == d.options -> it.copy(state = State.WAITING, error = null)
                else -> it.copy(state = State.WAITING, error = null, options = d.options, session = null, sent = 0)
            }
        })
    }

    /** Hitting the same limit again before it ends says nothing new about when it ends. */
    fun hitLimit(kind: LimitKind, now: Instant = Instant.now()): Limit {
        update { d ->
            val known = d.limit?.takeIf { it.kind == kind && it.until.isAfter(now) }
            d.copy(limit = known ?: Limit.starting(kind, now))
        }
        return data.value.limit!!
    }

    /** Marks or unmarks every video at once. */
    fun setDeleteAfterAll(on: Boolean) = update { d ->
        d.copy(videos = d.videos.map {
            when {
                !it.deletable || it.deleted -> it
                // Ticking all must not reach back to videos already uploaded without the mark.
                it.state == State.DONE && on -> it
                else -> it.copy(deleteAfter = on)
            }
        })
    }

    /** Takes the next video in line, including one left mid-upload by a killed process. */
    fun claimNext(): Video? {
        var claimed: Video? = null
        update { d ->
            claimed = d.videos.firstOrNull { it.state == State.UPLOADING } ?: d.videos.firstOrNull { it.active }
            d.copy(videos = d.videos.map { if (it.id == claimed?.id) it.copy(state = State.UPLOADING) else it })
        }
        return claimed
    }

    /** Stops the line; sessions are kept, so uploads continue from where they stopped. */
    fun halt(notice: String?) = update { d ->
        d.copy(notice = notice, videos = d.videos.map { if (it.active) it.copy(state = State.READY) else it })
    }

    private fun save(d: Data) {
        val json = JSONObject()
            .put("options", d.options.json()).put("wifiOnly", d.wifiOnly)
            .putOpt("account", d.account).putOpt("channel", d.channel).putOpt("notice", d.notice)
            .putOpt("limitKind", d.limit?.kind?.name).putOpt("limitUntil", d.limit?.until?.toEpochMilli())
            .put("videos", JSONArray(d.videos.map {
                JSONObject().put("id", it.id).put("uri", it.uri).put("title", it.title).put("size", it.size)
                    .put("mime", it.mime).put("state", it.state.name).put("sent", it.sent)
                    .put("options", it.options.json()).put("deletable", it.deletable)
                    .put("deleteAfter", it.deleteAfter).put("deleted", it.deleted)
                    .putOpt("session", it.session).putOpt("videoId", it.videoId).putOpt("error", it.error)
            }))
        val out = file.startWrite()
        try {
            out.write(json.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private fun load(): Data {
        if (!file.baseFile.exists()) return Data()
        return try {
            val j = JSONObject(String(file.readFully()))
            val v = j.getJSONArray("videos")
            Data(
                options = options(j.getJSONObject("options")),
                wifiOnly = j.getBoolean("wifiOnly"),
                account = j.str("account"), channel = j.str("channel"), notice = j.str("notice"),
                limit = j.str("limitKind")?.let {
                    Limit(LimitKind.valueOf(it), Instant.ofEpochMilli(j.getLong("limitUntil")))
                },
                videos = (0 until v.length()).map { v.getJSONObject(it) }.map {
                    Video(
                        it.getString("id"), it.getString("uri"), it.getString("title"), it.getLong("size"),
                        it.getString("mime"), State.valueOf(it.getString("state")), it.getLong("sent"),
                        it.str("session"), options(it.getJSONObject("options")), it.str("videoId"), it.str("error"),
                        it.optBoolean("deletable"), it.optBoolean("deleteAfter"), it.optBoolean("deleted"),
                    )
                },
            )
        } catch (_: Exception) {
            Data()
        }
    }

    private fun Options.json() = JSONObject()
        .put("description", description).put("privacy", privacy.name).put("kids", madeForKids)

    private fun options(j: JSONObject) =
        Options(j.getString("description"), Privacy.valueOf(j.getString("privacy")), j.getBoolean("kids"))

    private fun JSONObject.str(key: String) = if (has(key)) getString(key) else null
}
