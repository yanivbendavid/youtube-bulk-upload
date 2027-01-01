package app.bulkupload

import android.Manifest
import android.accounts.AccountManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val queue get() = app.queue

    private val pick = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) lifecycleScope.launch {
            val videos = withContext(Dispatchers.IO) { app.describe(uris) }
            queue.add(videos)
            if (videos.size < uris.size) notice("${uris.size - videos.size} קבצים לא נפתחו ולא נוספו.")
        }
    }

    private val chooseAccount = registerForActivityResult(StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return@registerForActivityResult
        queue.update { d ->
            if (d.account == name) d.copy(channel = null, notice = null)
            // Sessions belong to the account that opened them.
            else d.copy(account = name, channel = null, notice = null, limit = d.limit?.takeIf { it.kind == LimitKind.PROJECT }, videos = d.videos.map {
                if (it.state == State.DONE) it else it.copy(session = null, sent = 0)
            })
        }
        signIn {
            app.google.authorize(name)?.let { consent.launch(IntentSenderRequest.Builder(it).build()) } ?: loadChannel()
        }
    }

    private val consent = registerForActivityResult(StartIntentSenderForResult()) { result ->
        signIn {
            app.google.finishConsent(result.data)
            loadChannel()
        }
    }

    private val askNotifications = registerForActivityResult(RequestPermission()) { startUpload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val fingerprint = Google.fingerprint(this)
        setContent {
            val data by queue.data.collectAsStateWithLifecycle()
            Screen(
                data, packageName, fingerprint,
                Actions(
                    pick = { launching("לא נמצא בורר קבצים במכשיר.") { pick.launch(arrayOf("video/*")) } },
                    account = {
                        launching("במכשיר הזה אין Google Play Services, ובלעדיו אי אפשר להתחבר.") { chooseAccount.launch(
                            AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null)
                        ) }
                    },
                    upload = {
                        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else startUpload()
                    },
                    stop = app::stop,
                    rename = queue::rename,
                    remove = { id -> queue.update { d -> d.copy(videos = d.videos.filter { it.id != id }) } },
                    clearDone = queue::clearDone,
                    deleteAfter = { id, on ->
                        queue.setDeleteAfter(id, on)
                        app.startCleanup()
                    },
                    deleteAfterAll = { on ->
                        queue.setDeleteAfterAll(on)
                        app.startCleanup()
                    },
                    options = { o -> queue.update { it.copy(options = o) } },
                    wifiOnly = { on ->
                        queue.update { it.copy(wifiOnly = on) }
                        if (queue.data.value.videos.any { it.active }) app.startWorker()
                    },
                    open = { videoId ->
                        launching("אין אפליקציה שיכולה לפתוח את הקישור.") {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://youtu.be/$videoId")))
                        }
                    },
                ),
            )
        }
    }

    private fun launching(missing: String, launch: () -> Unit) = try {
        launch()
    } catch (_: ActivityNotFoundException) {
        notice(missing)
    }

    private fun startUpload() {
        queue.enqueueAll()
        app.startWorker()
    }

    private suspend fun loadChannel() {
        val name = app.youtube.channelName()
            ?: throw HaltException("לחשבון הזה אין ערוץ יוטיוב. צור ערוץ או בחר חשבון אחר.")
        queue.update { it.copy(channel = name, notice = null) }
    }

    private fun signIn(step: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                notice("אין חיבור לאינטרנט. נסה להתחבר שוב.")
            } catch (e: Exception) {
                notice(e.message ?: e.toString())
            }
        }
    }

    private fun notice(text: String) = queue.update { it.copy(notice = text) }
}
