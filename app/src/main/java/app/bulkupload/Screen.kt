package app.bulkupload

import android.graphics.Bitmap
import android.net.Uri
import android.text.format.Formatter
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.ui.state.ToggleableState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

class Actions(
    val pick: () -> Unit = {}, val account: () -> Unit = {}, val upload: () -> Unit = {}, val stop: () -> Unit = {},
    val rename: (String, String) -> Unit = { _, _ -> }, val remove: (String) -> Unit = {},
    val clearDone: () -> Unit = {}, val options: (Options) -> Unit = {}, val wifiOnly: (Boolean) -> Unit = {},
    val open: (String) -> Unit = {}, val deleteAfter: (String, Boolean) -> Unit = { _, _ -> },
    val deleteAfterAll: (Boolean) -> Unit = {},
)

private val Light = lightColorScheme(
    primary = Color(0xFF0B5C55), onPrimary = Color.White,
    secondaryContainer = Color(0xFFCFE6E2), onSecondaryContainer = Color(0xFF06302C),
    background = Color(0xFFF6F8F7), onBackground = Color(0xFF17201F), surface = Color(0xFFF6F8F7),
    onSurface = Color(0xFF17201F), surfaceVariant = Color(0xFFE3E9E7), onSurfaceVariant = Color(0xFF4A5654),
    surfaceContainer = Color.White, surfaceContainerHighest = Color(0xFFE3E9E7), surfaceContainerHigh = Color.White, outline = Color(0xFF74807E), outlineVariant = Color(0xFFD3DAD8),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF86D3C9), onPrimary = Color(0xFF00332E),
    secondaryContainer = Color(0xFF23443F), onSecondaryContainer = Color(0xFFCFE6E2),
    background = Color(0xFF101615), onBackground = Color(0xFFE0E6E4), surface = Color(0xFF101615),
    onSurface = Color(0xFFE0E6E4), surfaceVariant = Color(0xFF2A3331), onSurfaceVariant = Color(0xFFB0BBB8),
    surfaceContainer = Color(0xFF1A2221), surfaceContainerHighest = Color(0xFF2A3331), surfaceContainerHigh = Color(0xFF1A2221), outline = Color(0xFF85918E), outlineVariant = Color(0xFF35403E),
)

@Composable
fun Screen(data: Data, packageName: String, fingerprint: String, actions: Actions) {
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var setup by rememberSaveable { mutableStateOf(false) }
    val running = data.videos.any { it.active }
    MaterialTheme(if (isSystemInDarkTheme()) Dark else Light) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Scaffold(bottomBar = { BottomBar(data, running, actions) }) { inner ->
                LazyColumn(
                    Modifier.fillMaxSize().padding(inner).imePadding(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item { Account(data, running, actions.account) { setup = true } }
                    if (!running) data.limit?.let { item { LimitCard(it) } }
                    data.notice?.let { item { Notice(it, MaterialTheme.colorScheme.errorContainer) } }
                    item { Settings(data, running, actions) }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("סרטונים", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            if (data.videos.any { it.state == State.DONE && !it.awaitingDeletion }) {
                                TextButton(actions.clearDone) { Text("נקה את מה שהועלה") }
                            }
                        }
                    }
                    if (data.videos.isEmpty()) item {
                        Text(
                            "עדיין לא נבחרו סרטונים. כשהבורר נפתח, לחיצה ארוכה על סרטון מאפשרת לסמן כמה יחד.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val markable = data.videos.filter { it.deletable && it.state != State.DONE }
                    if (markable.size > 1) item { DeleteAll(markable, actions.deleteAfterAll) }
                    items(data.videos, key = { it.id }) { video ->
                        VideoRow(
                            video, { renaming = video.id }, { actions.remove(video.id) }, actions.open,
                        ) { actions.deleteAfter(video.id, it) }
                    }
                }
            }
            data.videos.firstOrNull { it.id == renaming }?.let { video ->
                Rename(video, { renaming = null }) { actions.rename(video.id, it); renaming = null }
            }
            if (setup) Setup(packageName, fingerprint) { setup = false }
        }
    }
}

@Composable
private fun Notice(text: String, color: Color) {
    Surface(color = color, shape = RoundedCornerShape(12.dp)) {
        Text(text, Modifier.fillMaxWidth().padding(16.dp), contentColorFor(color))
    }
}

@Composable
private fun LimitCard(limit: Limit) {
    val now by produceState(Instant.now(), limit) {
        while (true) {
            value = Instant.now()
            delay(15_000)
        }
    }
    val over = !limit.until.isAfter(now)
    val text = limit.describe(now, ZoneId.systemDefault())
    Notice(
        if (over) text else "${limit.kind.reason} $text",
        if (over) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
    )
}

@Composable
private fun DeleteAll(videos: List<Video>, change: (Boolean) -> Unit) {
    val marked = videos.count { it.deleteAfter }
    val state = when (marked) {
        0 -> ToggleableState.Off
        videos.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .triStateToggleable(state, role = Role.Checkbox) { change(state != ToggleableState.On) }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TriStateCheckbox(state, null)
        Text("למחוק את כולם מהנייד אחרי ההעלאה", Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun Account(data: Data, running: Boolean, choose: () -> Unit, setup: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    data.channel ?: if (data.account == null) "לא מחובר" else "ההתחברות לא הושלמה",
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                )
                data.account?.let {
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (data.channel == null) Button(choose) { Text("התחברות לגוגל") }
            else TextButton(choose, enabled = !running) { Text("החלפת חשבון") }
        }
        if (data.channel == null) TextButton(setup, contentPadding = PaddingValues(0.dp)) { Text("הגדרה ראשונית") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Settings(data: Data, running: Boolean, actions: Actions) {
    val o = data.options
    var description by rememberSaveable { mutableStateOf(o.description) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("לכל הסרטונים", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Privacy.entries.forEachIndexed { i, p ->
                    SegmentedButton(
                        selected = o.privacy == p, onClick = { actions.options(o.copy(privacy = p)) },
                        shape = SegmentedButtonDefaults.itemShape(i, Privacy.entries.size), enabled = !running,
                    ) { Text(p.label) }
                }
            }
            OutlinedTextField(
                description, { description = it; actions.options(o.copy(description = it)) },
                Modifier.fillMaxWidth(), label = { Text("תיאור (לא חובה)") }, maxLines = 4, enabled = !running,
            )
            Toggle("הסרטונים מיועדים לילדים", o.madeForKids, !running) { actions.options(o.copy(madeForKids = it)) }
            Toggle("להעלות רק ב-Wi-Fi", data.wifiOnly, true, actions.wifiOnly)
        }
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled, Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(on, null, enabled = enabled)
    }
}

@Composable
private fun VideoRow(
    video: Video, rename: () -> Unit, remove: () -> Unit, open: (String) -> Unit, deleteAfter: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    // Isolated so that "184 MB" keeps its order inside a Hebrew line.
    val size = "\u2066" + Formatter.formatShortFileSize(context, video.size) + "\u2069"
    val percent = (video.sent * 100 / video.size).toInt()
    val status = when (video.state) {
        State.READY -> if (video.sent > 0) "$size · נעצר ב-$percent%" else size
        State.WAITING -> "$size · בתור"
        State.UPLOADING -> "$size · $percent%"
        State.DONE -> when {
            video.error != null -> video.error
            video.deleted -> "הועלה ונמחק מהנייד"
            video.deleteAfter -> "הועלה · יימחק כשיוטיוב יסיים לעבד אותו"
            else -> "הועלה · לחיצה פותחת ביוטיוב"
        }
        State.FAILED -> video.error ?: "ההעלאה נכשלה"
    }
    val editable = video.state == State.READY || video.state == State.FAILED
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(16.dp)) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .clickable(
                        enabled = editable || video.videoId != null,
                        onClickLabel = if (editable) "עריכת כותרת" else "פתיחה ביוטיוב",
                    ) { if (editable) rename() else video.videoId?.let(open) }
                    .padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Thumbnail(video)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(
                        video.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content),
                    )
                    Text(
                        status, style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            video.error != null -> MaterialTheme.colorScheme.error
                            video.state == State.DONE -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                TextButton(remove, Modifier.semantics { contentDescription = "הסרת ${video.title} מהרשימה" }) { Text("הסרה") }
            }
            if (!video.deleted) Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(video.deleteAfter, video.deletable, Role.Checkbox, onValueChange = deleteAfter)
                    .padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(video.deleteAfter, null, enabled = video.deletable)
                Text(
                    if (video.deletable) "למחוק מהנייד אחרי ההעלאה" else "אי אפשר למחוק את הקובץ הזה מכאן",
                    Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (video.state == State.UPLOADING) {
                LinearProgressIndicator({ video.sent.toFloat() / video.size }, Modifier.fillMaxWidth(), drawStopIndicator = {})
            }
        }
    }
}

@Composable
private fun Thumbnail(video: Video) {
    val resolver = LocalContext.current.contentResolver
    val image by produceState<Bitmap?>(null, video.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { resolver.loadThumbnail(Uri.parse(video.uri), Size(256, 256), null) }.getOrNull()
        }
    }
    val shape = Modifier.size(72.dp, 48.dp).clip(RoundedCornerShape(8.dp))
    image?.let { Image(it.asImageBitmap(), null, shape, contentScale = ContentScale.Crop) }
        ?: Box(shape.background(MaterialTheme.colorScheme.surfaceVariant))
}

@Composable
private fun BottomBar(data: Data, running: Boolean, actions: Actions) {
    val ready = data.videos.count { it.state == State.READY || it.state == State.FAILED }
    val left = data.videos.count { it.active }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
            if (running && data.videos.none { it.state == State.UPLOADING }) Text(
                if (data.wifiOnly) "ממתין לחיבור Wi-Fi" else "ממתין לחיבור לאינטרנט",
                Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(actions.pick, Modifier.weight(1f).heightIn(min = 52.dp)) { Text("בחירת סרטונים") }
                if (ready > 0 || !running) Button(
                    actions.upload, Modifier.weight(1f).heightIn(min = 52.dp),
                    enabled = ready > 0 && data.channel != null,
                ) {
                    Text(when (ready) { 0 -> "העלאה"; 1 -> "העלאת סרטון אחד"; else -> "העלאת $ready סרטונים" })
                }
                else Button(actions.stop, Modifier.weight(1f).heightIn(min = 52.dp)) {
                    Text(if (left == 1) "עצירה" else "עצירה ($left נותרו)")
                }
            }
        }
    }
}

@Composable
private fun Rename(video: Video, dismiss: () -> Unit, save: (String) -> Unit) {
    var title by rememberSaveable(video.id) { mutableStateOf(video.title) }
    AlertDialog(
        dismiss, title = { Text("כותרת הסרטון") },
        text = {
            OutlinedTextField(
                title, { title = it.take(100) }, Modifier.fillMaxWidth(),
                supportingText = { Text("${title.length} מתוך 100 תווים") },
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
        },
        confirmButton = { TextButton({ save(YouTube.cleanTitle(title)) }, enabled = title.isNotBlank()) { Text("שמירה") } },
        dismissButton = { TextButton(dismiss) { Text("ביטול") } },
    )
}

@Composable
private fun Setup(packageName: String, fingerprint: String, dismiss: () -> Unit) {
    AlertDialog(
        dismiss, title = { Text("הגדרה ראשונית") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("כדי שגוגל תזהה את האפליקציה, צור ב-Google Cloud לקוח OAuth מסוג Android עם הפרטים האלה. לחיצה ארוכה מעתיקה.")
                Text("Package name", style = MaterialTheme.typography.labelLarge)
                SelectionContainer { Text(packageName) }
                Text("SHA-1", style = MaterialTheme.typography.labelLarge)
                SelectionContainer { Text(fingerprint) }
            }
        },
        confirmButton = { TextButton(dismiss) { Text("סגירה") } },
    )
}
