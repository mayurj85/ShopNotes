package com.example.shopnotes

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Goes up by one each time the app comes back on screen. Open screens watch it and reload, so notes
 * from the widget and Timestamp Camera photos taken while the app was in the background show up.
 */
val appResumes = mutableIntStateOf(0)

/** How long the app can sit in the background before it asks for the fingerprint again. */
private const val LOCK_AFTER_MS = 3 * 60_000L

class MainActivity : FragmentActivity() {
    private var unlocked by mutableStateOf(false)
    // When the app last left the screen, on a clock that keeps counting while the phone sleeps.
    private var stoppedAt = 0L
    // Screenshots stay blocked unless turned on, and are blocked again every time the app leaves the screen.
    private var allowScreenshots by mutableStateOf(false)
    private var prompting = false
    // The file picker sends the app to the background, which locks it and removes App() from the screen.
    // So the picker is registered here on the activity, and the chosen file waits until the app is unlocked again.
    private var restoreUri by mutableStateOf<Uri?>(null)
    private val pickBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { restoreUri = it }
    // The export is written as soon as a location is chosen, so it does not depend on the app being unlocked.
    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) Backup.save(this, uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Blanks the recent-apps preview and blocks screenshots of this app.
        setScreenshots(false)
        setContent {
            // Keeps App()'s saved screen (open shop, search, scroll position) while the lock screen
            // is showing, so unlocking returns to the same place instead of the shop list.
            val saved = rememberSaveableStateHolder()
            AppTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (unlocked) saved.SaveableStateProvider("app") { App(
                        restoreUri = restoreUri,
                        onSaveBackup = { saveBackup.launch(Backup.fileName()) },
                        onPickBackup = { pickBackup.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*")) },
                        onRestoreHandled = { restoreUri = null },
                        allowScreenshots = allowScreenshots,
                        onAllowScreenshots = { setScreenshots(it) }
                    ) } else Box(Modifier.fillMaxSize().safeDrawingPadding(), Alignment.Center) {
                        Button(onClick = { authenticate() }) { Text("Unlock") }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        appResumes.intValue++
        // Back within the grace period: carry on without asking. Longer away: lock first.
        if (unlocked && SystemClock.elapsedRealtime() - stoppedAt > LOCK_AFTER_MS) unlocked = false
        if (!unlocked) authenticate()
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        setScreenshots(false)
    }

    private fun setScreenshots(allow: Boolean) {
        allowScreenshots = allow
        if (allow) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun authenticate() {
        if (prompting) return
        val auth = BIOMETRIC_WEAK or DEVICE_CREDENTIAL
        if (BiometricManager.from(this).canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) {
            unlocked = true // phone has no screen lock set; nothing to check against
            return
        }
        prompting = true
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock")
            .setAllowedAuthenticators(auth)
            .build()
        BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    prompting = false; unlocked = true
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence) { prompting = false }
            }).authenticate(info)
    }
}

@Composable
fun App(
    restoreUri: Uri?, onSaveBackup: () -> Unit, onPickBackup: () -> Unit, onRestoreHandled: () -> Unit,
    allowScreenshots: Boolean, onAllowScreenshots: (Boolean) -> Unit
) {
    val ctx = LocalContext.current
    val db = remember { Db(ctx) }
    var tick by remember { mutableIntStateOf(0) }
    // The open shop is saved by id (a Shop can't be saved directly) so it survives the lock screen.
    var openId by rememberSaveable { mutableStateOf<Long?>(null) }
    var open by remember { mutableStateOf(openId?.let { db.shop(it) }) }
    SideEffect { openId = open?.id }
    var active by remember { mutableLongStateOf(Prefs.activeId(ctx)) }
    val scope = rememberCoroutineScope()
    var label by remember { mutableStateOf(Prefs.label(ctx)) }
    var query by rememberSaveable { mutableStateOf("") }
    // The Snap widget can't show a permission popup itself, so ask here while the app is open.
    // Android stops showing the popup after the user declines twice; then it's Settings > Apps > Notes.
    val askSnap = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val missing = SNAP_PERMISSIONS.filter {
            ctx.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) askSnap.launch(missing.toTypedArray())
    }
    var editingPresets by remember { mutableStateOf(false) }
    var editingTimings by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val shop = open

    BackHandler(shop != null) { open = null }
    BackHandler(shop == null && query.isNotEmpty()) { query = "" }

    if (shop == null) {
        val q = query.trim()
        val shops = remember(tick) { db.shops() }
        val shopHits = remember(q, tick) { if (q.isEmpty()) emptyList() else db.searchShops(q) }
        val noteHits = remember(q, tick) { if (q.isEmpty()) emptyList() else db.searchNotes(q) }
        var newName by remember { mutableStateOf("") }
        var newCategory by remember { mutableStateOf(Category.Restaurant) }
        val setActive = { id: Long -> Prefs.setActive(ctx, id); active = id }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            Text("Shops", style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                placeholder = { Text("Search shops and notes") }, singleLine = true,
                trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("Clear") } }
            )
            if (q.isEmpty()) {
                Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(newName, { newName = it }, Modifier.weight(1f), placeholder = { Text("New shop, e.g. Hotel A, Nov 24") })
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        if (newName.isNotBlank()) {
                            val id = db.addShop(newName.trim(), newCategory)
                            if (active == -1L) setActive(id)
                            newName = ""; tick++
                        }
                    }) { Text("Add") }
                }
                CategoryPicker(newCategory, { newCategory = it })
                LazyColumn(Modifier.weight(1f)) {
                    items(shops) { s -> ShopCard(s, s.id == active, { open = s }, { setActive(s.id) }) }
                }
            } else {
                LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
                    if (shopHits.isEmpty() && noteHits.isEmpty()) item { Text("No matches", Modifier.padding(8.dp)) }
                    if (shopHits.isNotEmpty()) item {
                        Text("Shops (${shopHits.size})", Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
                    }
                    items(shopHits) { s -> ShopCard(s, s.id == active, { open = s }, { setActive(s.id) }) }
                    if (noteHits.isNotEmpty()) item {
                        Text("Notes (${noteHits.size})", Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge)
                    }
                    items(noteHits) { h ->
                        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { open = h.shop }) {
                            Column(Modifier.padding(12.dp)) {
                                Text("${h.shop.name} · ${fmt(h.note.ts)}", style = MaterialTheme.typography.labelSmall)
                                Text(h.note.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
            OutlinedTextField(
                label, {
                    label = it; Prefs.setLabel(ctx, it.ifBlank { "Notes" })
                    scope.launch { NoteWidget().updateAll(ctx) }
                },
                Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("Widget label") }, singleLine = true
            )
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Allow screenshots until the app locks", Modifier.weight(1f))
                Switch(checked = allowScreenshots, onCheckedChange = onAllowScreenshots)
            }
            FlowRow {
                TextButton(onClick = { editingPresets = true }) { Text("Edit quick buttons") }
                TextButton(onClick = { editingTimings = true }) { Text("Edit timings") }
                TextButton(onClick = { exporting = true }) { Text("Export all") }
                TextButton(onClick = onPickBackup) { Text("Restore") }
            }
        }
        val startCat = db.shop(active)?.category ?: Category.Restaurant
        if (exporting) {
            AlertDialog(
                onDismissRequest = { exporting = false },
                title = { Text("Export all") },
                text = {
                    Text("Saves every shop, note, saved photo, quick button and timing rule in one .zip file. " +
                        "Photos are saved in the app when a shop is completed.\n\n" +
                        "Save to a folder: choose a location such as Downloads or a cloud drive.\n" +
                        "Send to an app: for apps that only appear in the share menu.")
                },
                confirmButton = { TextButton(onClick = { exporting = false; onSaveBackup() }) { Text("Save to a folder") } },
                dismissButton = { TextButton(onClick = { exporting = false; Backup.share(ctx) }) { Text("Send to an app") } }
            )
        }
        if (restoreUri != null) {
            var restoring by remember(restoreUri) { mutableStateOf(false) }
            // Reading a large export takes a moment, so it is done off the main thread.
            val backup by produceState<Result<Backup.Contents>?>(null, restoreUri) {
                value = withContext(Dispatchers.IO) { runCatching { Backup.read(ctx, restoreUri) } }
            }
            AlertDialog(
                onDismissRequest = { if (!restoring) onRestoreHandled() },
                title = { Text("Restore") },
                text = {
                    Text(when {
                        restoring -> "Restoring…"
                        backup == null -> "Reading file…"
                        else -> backup!!.fold(
                            { "Backup from ${fmt(it.created)}: ${it.shops} shops, ${it.notes} notes, ${it.photos} photos.\n\n" +
                                "This replaces ALL shops, notes, saved photos, quick buttons and timings on this phone." },
                            { it.message ?: "Could not read this file" }
                        )
                    })
                },
                confirmButton = {
                    backup?.getOrNull()?.takeIf { !restoring }?.let { b ->
                        TextButton(onClick = {
                            restoring = true
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { runCatching { Backup.restore(ctx, db, b) } }
                                r.onSuccess {
                                    if (db.shop(active) == null) { Prefs.setActive(ctx, -1L); active = -1L }
                                    label = Prefs.label(ctx)
                                    NoteWidget().updateAll(ctx)
                                    tick++
                                    Toast.makeText(ctx, "Restored ${b.shops} shops and ${b.photos} photos", Toast.LENGTH_SHORT).show()
                                }.onFailure { Toast.makeText(ctx, "Restore failed: ${it.message}", Toast.LENGTH_LONG).show() }
                                onRestoreHandled()
                            }
                        }) { Text("Replace everything") }
                    }
                },
                dismissButton = { if (!restoring) TextButton(onClick = onRestoreHandled) { Text("Cancel") } }
            )
        }
        if (editingPresets) CategoryTextEditor(
            title = "Quick buttons (one per line)", startCat = startCat,
            help = "A button named Server or Bartender asks for a name, then descriptors " +
                "(hair, age, glasses…), then extra notes before saving.\n" +
                "Not seeing it? Add a line: Server (or Bartender), or tap Reset.",
            load ={ Prefs.presets(ctx, it).joinToString("\n") },
            save = { cat, text -> Prefs.setPresets(ctx, cat, text) },
            defaults = { DEFAULT_PRESETS.getValue(it).joinToString("\n") },
            onClose = { editingPresets = false }
        )
        if (editingTimings) CategoryTextEditor(
            title = "Timings", startCat = startCat,
            help = "One per line:  Label: start -> end\n" +
                "Matches the start of a note, any capitals.\n" +
                "*  matches anything,  |  separates options.",
            load = { Prefs.timingRules(ctx, it) },
            save = { cat, text -> Prefs.setTimingRules(ctx, cat, text) },
            defaults = { DEFAULT_TIMINGS.getValue(it) },
            onClose = { editingTimings = false }
        )
    } else {
        NotesScreen(shop, db, shop.id == active,
            onSetActive = { Prefs.setActive(ctx, shop.id); active = shop.id },
            onBack = { open = null },
            onRenamed = { open = shop.copy(name = it); tick++ },
            onCategoryChanged = { db.setCategory(shop.id, it); open = shop.copy(category = it); tick++ },
            onDoneChanged = { done ->
                db.setDone(shop.id, done); open = shop.copy(done = done); tick++
                // A finished shop should not keep catching widget notes.
                if (done && active == shop.id) { Prefs.setActive(ctx, -1L); active = -1L }
            },
            onDeleted = { if (active == shop.id) { Prefs.setActive(ctx, -1L); active = -1L }; open = null; tick++ })
    }
}

@Composable
fun ShopCard(s: Shop, isActive: Boolean, onOpen: () -> Unit, onSetActive: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { onOpen() }) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s.name)
                Text(
                    listOfNotNull(s.category.name, "Active".takeIf { isActive }, "Completed".takeIf { s.done })
                        .joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            if (!isActive) TextButton(onClick = onSetActive) { Text("Set active") }
        }
    }
}

/** Buttons that move a note's time earlier or later. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TimeNudges(onNudge: (Long) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("-5m" to -300_000L, "-1m" to -60_000L, "-10s" to -10_000L,
            "+10s" to 10_000L, "+1m" to 60_000L, "+5m" to 300_000L).forEach { (label, ms) ->
            OutlinedButton(onClick = { onNudge(ms) }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text(label) }
        }
    }
}

/** Dialog for editing one block of text per category, keeping unsaved edits while switching categories. */
@Composable
fun CategoryTextEditor(
    title: String, startCat: Category, load: (Category) -> String, save: (Category, String) -> Unit,
    defaults: (Category) -> String, onClose: () -> Unit, help: String? = null
) {
    var cat by remember { mutableStateOf(startCat) }
    val drafts = remember { mutableStateMapOf<Category, String>() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column {
                CategoryPicker(cat, { cat = it })
                if (help != null) Text(help, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    drafts[cat] ?: load(cat), { drafts[cat] = it },
                    Modifier.fillMaxWidth().padding(top = 8.dp), minLines = 6, maxLines = 14
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { drafts.forEach { (c, t) -> save(c, t) }; onClose() }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { drafts[cat] = defaults(cat) }) { Text("Reset") }
                TextButton(onClick = onClose) { Text("Cancel") }
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CategoryPicker(selected: Category, onSelect: (Category) -> Unit, modifier: Modifier = Modifier) {
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Category.entries.forEach { c ->
            FilterChip(selected = c == selected, onClick = { onSelect(c) }, label = { Text(c.name) })
        }
    }
}

@Composable
fun NotesScreen(shop: Shop, db: Db, active: Boolean, onSetActive: () -> Unit, onBack: () -> Unit, onRenamed: (String) -> Unit,
                onCategoryChanged: (Category) -> Unit, onDoneChanged: (Boolean) -> Unit, onDeleted: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val notes = remember(tick) { db.notes(shop.id) }
    var editing by remember { mutableStateOf<Note?>(null) }
    var editText by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    // Saveable so a half-typed note is still there after unlocking.
    var draft by rememberSaveable { mutableStateOf("") }
    var renaming by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var showTimings by remember { mutableStateOf(false) }
    var editTs by remember { mutableLongStateOf(0L) }
    var deletingPhoto by remember { mutableStateOf<Photo?>(null) }
    var photoAccess by remember { mutableStateOf(hasPhotoAccess(ctx)) }
    val askPhotos = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        photoAccess = hasPhotoAccess(ctx); tick++
    }
    // Back from the camera, the widget or Settings: re-check photo permission and reload notes and photos.
    val resumes = appResumes.intValue
    LaunchedEffect(resumes) { photoAccess = hasPhotoAccess(ctx); tick++ }
    val photos = remember(tick, photoAccess) { shopPhotos(ctx, shop.id, notes) }
    // A completed shop should own all its photos; catch any that appeared or became readable after completing.
    LaunchedEffect(shop.done, photos) {
        if (shop.done && photos.any { it.file == null }) PhotoStore.saveShop(ctx, shop.id, notes) { tick++ }
    }
    // Notes and photos together, in time order.
    val timeline: List<Any> = remember(notes, photos) {
        (notes.map { it.ts to it } + photos.map { it.ts to it }).sortedBy { it.first }.map { it.second }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Text(shop.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { renameText = shop.name; renaming = true }) { Text("Rename") }
        }
        CategoryPicker(shop.category, onCategoryChanged)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onSetActive, enabled = !active) { Text(if (active) "Active" else "Make active") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = { share(ctx, "Export", db.exportText(shop), photos) }) { Text("Export") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
        }
        Button(onClick = { showTimings = true }, Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Text(if (shop.done) "Completed · view timings" else "Complete shop")
        }
        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), placeholder = { Text("Add note") })
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                if (draft.isNotBlank()) { db.addNote(shop.id, draft.trim()); draft = ""; tick++ }
            }) { Text("Add") }
        }
        if (!photoAccess) {
            TextButton(onClick = { askPhotos.launch(photoPermissions()) }) { Text("Show Timestamp Camera photos") }
        }
        LazyColumn {
            items(timeline) { item ->
                when (item) {
                    is Note -> Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable {
                        editing = item; editText = item.text; editTs = item.ts
                    }) {
                        Column(Modifier.padding(12.dp)) {
                            Text(fmt(item.ts), style = MaterialTheme.typography.labelSmall)
                            Text(item.text)
                        }
                    }
                    is Photo -> Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { viewPhoto(ctx, item) }) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Thumb(item)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(fmt(item.ts), style = MaterialTheme.typography.labelSmall)
                                Text("Photo", style = MaterialTheme.typography.bodyMedium)
                                // Tells the user whether the camera copy can be deleted yet.
                                Text(if (item.file != null) "Saved in app" else "In camera folder (saved when completed)",
                                    style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = { deletingPhoto = item }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }

    if (showTimings) {
        val timings = remember(tick, shop.category) {
            computeTimings(notes, parseRules(Prefs.timingRules(ctx, shop.category))) + foodItemTimings(notes)
        }
        AlertDialog(
            onDismissRequest = { showTimings = false },
            title = { Text(if (shop.done) "Timings" else "Complete shop?") },
            text = {
                LazyColumn {
                    if (timings.isEmpty()) item { Text("No timing rules for ${shop.category.name}. Add some with Edit timings.") }
                    items(timings) { t ->
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(t.label, style = MaterialTheme.typography.labelLarge)
                            Text(describe(t), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                if (shop.done) TextButton(onClick = { onDoneChanged(false); showTimings = false }) { Text("Reopen") }
                else TextButton(onClick = {
                    onDoneChanged(true); showTimings = false
                    PhotoStore.saveShop(ctx, shop.id, notes) { tick++ }
                }) { Text("Complete") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        share(ctx, "Share", db.exportText(shop) + "\n\n" + timingsText(timings), photos)
                    }) { Text("Share") }
                    TextButton(onClick = { showTimings = false }) { Text("Close") }
                }
            }
        )
    }
    editing?.let { n ->
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Edit note") },
            text = {
                Column {
                    OutlinedTextField(editText, { editText = it }, Modifier.fillMaxWidth())
                    Text(
                        "Time: ${fmt(editTs)}" + if (editTs != n.ts) "  (was ${fmt(n.ts)})" else "",
                        Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge
                    )
                    TimeNudges { editTs += it }
                }
            },
            confirmButton = { TextButton(onClick = { db.updateNote(n.id, editText.trim(), editTs); editing = null; tick++ }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { db.deleteNote(n.id); editing = null; tick++ }) { Text("Delete note") } }
        )
    }
    deletingPhoto?.let { p ->
        AlertDialog(
            onDismissRequest = { deletingPhoto = null },
            title = { Text("Delete this photo from the shop?") },
            text = { Text("It won't show here or be exported. The original in your camera folder is not touched.") },
            confirmButton = {
                TextButton(onClick = { PhotoStore.remove(ctx, shop.id, p); deletingPhoto = null; tick++ }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deletingPhoto = null }) { Text("Cancel") } }
        )
    }
    if (renaming) {
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename shop") },
            text = { OutlinedTextField(renameText, { renameText = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    val n = renameText.trim()
                    if (n.isNotEmpty()) { db.renameShop(shop.id, n); onRenamed(n) }
                    renaming = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } }
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this shop, all its notes and its saved photos?") },
            text = { Text("Photos in your camera folder are not touched.") },
            confirmButton = { TextButton(onClick = { db.deleteShop(shop.id); PhotoStore.deleteShop(ctx, shop.id); confirmDelete = false; onDeleted() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}
