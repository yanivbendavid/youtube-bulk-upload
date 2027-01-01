package app.bulkupload

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var clicked = false

    private fun show(name: String, data: Data) {
        rule.setContent { Screen(data, "app.bulkupload", "AA:BB:CC", Actions(upload = { clicked = true })) }
        rule.waitForIdle()
        val v = rule.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { v.draw(Canvas(b)) }
        File("build/shots").mkdirs()
        File("build/shots/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun v(i: Int, s: State, t: String = "VID_2026123$i", sent: Long = 0, e: String? = null) =
        Video("$i", "content://x/$i", t, 184_000_000L * (i + 1), "video/mp4", s, sent, error = e, videoId = if (s == State.DONE) "x" else null, deletable = i != 2, deleteAfter = i == 0)
    private val signedIn = Data(account = "me@example.com", channel = "הערוץ שלי")

    @Test fun empty() {
        show("empty", Data())
        rule.onNodeWithText("העלאה").assertIsNotEnabled()
        rule.onNodeWithText("הגדרה ראשונית").performClick()
        rule.onNodeWithText("AA:BB:CC").assertExists()
    }

    @Test fun ready() {
        show("ready", signedIn.copy(videos = listOf(v(0, State.READY, "יום הולדת בגן"), v(1, State.READY), v(2, State.READY))))
        rule.onNodeWithText("העלאת 3 סרטונים").assertIsEnabled().performClick()
        assertTrue(clicked)
    }

    @Test fun tickingAsksToDelete() {
        var asked: Pair<String, Boolean>? = null
        rule.setContent { Screen(signedIn.copy(videos = listOf(v(1, State.READY))), "p", "f", Actions(deleteAfter = { id, on -> asked = id to on })) }
        rule.onNodeWithText("למחוק מהנייד אחרי ההעלאה").performClick()
        org.junit.Assert.assertEquals("1" to true, asked)
    }

    @Test fun markAllTicksWhenOnlySomeAreMarked() {
        var asked: Boolean? = null
        rule.setContent { Screen(signedIn.copy(videos = listOf(v(0, State.READY), v(1, State.READY))), "p", "f", Actions(deleteAfterAll = { asked = it })) }
        rule.onNodeWithText("למחוק את כולם מהנייד אחרי ההעלאה").performClick()
        org.junit.Assert.assertEquals(true, asked)
    }

    @Test fun running() = show("running", signedIn.copy(videos = listOf(
        v(0, State.DONE, "יום הולדת בגן"), v(1, State.UPLOADING, sent = 160_000_000), v(2, State.WAITING))))

    @Test @Config(sdk = [35], qualifiers = "w400dp-h860dp-night-xhdpi")
    fun problemsDark() = show("dark", signedIn.copy(
        limit = Limit.starting(LimitKind.CHANNEL, java.time.Instant.now()),
        videos = listOf(v(0, State.FAILED, e = "הקובץ נמחק או שאין אליו גישה. בחר אותו מחדש."), v(1, State.READY, sent = 100_000_000))))
}
