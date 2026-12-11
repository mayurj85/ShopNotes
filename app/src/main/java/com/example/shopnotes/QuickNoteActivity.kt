package com.example.shopnotes

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// Choices for logging something that happened a little earlier.
private val AGO = listOf("Now" to 0L, "1m ago" to 60_000L, "2m ago" to 120_000L, "5m ago" to 300_000L)

class QuickNoteActivity : ComponentActivity() {
    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val db = Db(this)
        val activeShop = db.shop(Prefs.activeId(this))
        val presets = Prefs.presets(this, activeShop?.category ?: Category.Restaurant)
        val notes = activeShop?.let { db.notes(it.id) }.orEmpty()
        // Waits that have started but not finished, e.g. drinks ordered but not yet arrived.
        val open = activeShop?.let { s ->
            computeTimings(notes, parseRules(Prefs.timingRules(this, s.category))).filter { it.start != null && it.end == null }
        }.orEmpty()
        val last = notes.maxByOrNull { it.ts }
        setContent {
            AppTheme {
                var text by remember { mutableStateOf("") }
                var ago by remember { mutableLongStateOf(0L) }
                var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                val focus = remember { FocusRequester() }
                // No auto-focus: the keyboard stays down so the quick buttons are visible. Tap Note to type.
                LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }

                // A staff button (Server, Bartender) opens a few steps to describe the person instead of saving at once.
                var staffRole by remember { mutableStateOf<String?>(null) }
                var staffTs by remember { mutableLongStateOf(0L) }
                // "Food Arrived" opens a list of items (Main, Salad...) to pick from.
                var foodLabel by remember { mutableStateOf<String?>(null) }
                var foodTs by remember { mutableLongStateOf(0L) }

                fun save(note: String, ts: Long = System.currentTimeMillis() - ago) {
                    val t = note.trim()
                    if (t.isEmpty()) { finish(); return }
                    if (activeShop == null || db.shopName(activeShop.id) == null) {
                        Toast.makeText(this, "No active shop", Toast.LENGTH_SHORT).show()
                    } else {
                        db.addNote(activeShop.id, t, ts)
                    }
                    finish()
                }

                Box(
                    Modifier.fillMaxSize().background(Color(0x66000000))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { finish() },
                    contentAlignment = Alignment.TopCenter
                ) {
                    Surface(
                        Modifier.safeDrawingPadding().padding(16.dp).fillMaxWidth()
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                        shape = MaterialTheme.shapes.large, tonalElevation = 6.dp
                    ) {
                        val role = staffRole
                        val food = foodLabel
                        if (role != null) StaffSteps(
                            role = role, initialName = text.trim(),
                            onSave = { save(it, staffTs) }, onCancel = { staffRole = null }
                        ) else if (food != null) FoodPicker(
                            label = food, initialOther = text.trim(),
                            onSave = { save(it, foodTs) }, onCancel = { foodLabel = null }
                        ) else Column(Modifier.padding(12.dp)) {
                            Text(activeShop?.name ?: "No active shop", style = MaterialTheme.typography.titleSmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (last != null) {
                                Text("Last: ${last.text} · ${duration(now - last.ts)} ago",
                                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            open.forEach { t ->
                                Text("${t.label}: waiting ${duration(now - t.start!!.ts)}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = text, onValueChange = { text = it },
                                    modifier = Modifier.weight(1f).focusRequester(focus),
                                    placeholder = { Text("Note") }
                                )
                                Spacer(Modifier.width(8.dp))
                                Button(onClick = { save(text) }) { Text("Save") }
                            }
                            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AGO.forEach { (label, ms) ->
                                    FilterChip(selected = ago == ms, onClick = { ago = ms }, label = { Text(label) })
                                }
                            }
                            if (presets.isNotEmpty()) {
                                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    presets.forEach { p ->
                                        // One tap saves the button text; anything typed is added after it.
                                        SuggestionChip(
                                            onClick = {
                                                if (p.trim().lowercase() in STAFF_ROLES) {
                                                    // The note keeps the time the button was tapped, not when the steps finish.
                                                    staffTs = System.currentTimeMillis() - ago; staffRole = p.trim()
                                                } else if (p.trim().equals("food arrived", ignoreCase = true)) {
                                                    // Same idea: the time is when Food Arrived was tapped.
                                                    foodTs = System.currentTimeMillis() - ago; foodLabel = p.trim()
                                                } else save(if (text.isBlank()) p else "$p: ${text.trim()}")
                                            },
                                            label = { Text(p) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pick one or more items that just arrived, and optionally type one that isn't a button.
 * Saves e.g. "Food Arrived: Main, Salad, Soup", or just "Food Arrived" if nothing is picked.
 * Anything typed before tapping Food Arrived starts out in the "Other item" box.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FoodPicker(label: String, initialOther: String, onSave: (String) -> Unit, onCancel: () -> Unit) {
    var picked by remember { mutableStateOf(listOf<String>()) }
    var other by remember { mutableStateOf(initialOther) }
    Column(Modifier.padding(12.dp)) {
        Text("$label · what came out?", style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FOOD_ITEMS.forEach { f ->
                FilterChip(
                    selected = f in picked,
                    onClick = { picked = if (f in picked) picked - f else picked + f },
                    label = { Text(f) }
                )
            }
        }
        OutlinedTextField(
            other, { other = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
            label = { Text("Other item (optional)") }, singleLine = true
        )
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Spacer(Modifier.weight(1f))
            Button(onClick = {
                // Buttons in menu order (whatever order they were tapped in), then the typed item.
                val items = FOOD_ITEMS.filter { it in picked } + listOf(other.trim()).filter { it.isNotEmpty() }
                onSave(if (items.isEmpty()) label else "$label: ${items.joinToString(", ")}")
            }) { Text("Save") }
        }
    }
}

/** Quick buttons with these names ask for a name, descriptors and extra notes before saving. */
val STAFF_ROLES = setOf("server", "bartender")

// Descriptor choices. Within a single-choice group, picking one clears the others.
private class DescGroup(val options: List<String>, val single: Boolean)
private val DESCRIPTORS = listOf(
    DescGroup(listOf("Male", "Female"), single = true),
    DescGroup(listOf("Teens", "20s", "30s", "40s", "50s+"), single = true),
    DescGroup(listOf("Blonde", "Brown hair", "Black hair", "Red hair", "Gray hair"), single = true),
    DescGroup(listOf("Short hair", "Long hair", "Bald"), single = true),
    DescGroup(listOf("Glasses", "Beard", "Tattoos", "Piercings"), single = false),
)

/**
 * Three steps: name, then descriptors, then anything else. Saves e.g.
 * "Server: Sarah · Female, 30s, Blonde, Long hair, Glasses · rose tattoo on left wrist".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StaffSteps(role: String, initialName: String, onSave: (String) -> Unit, onCancel: () -> Unit) {
    var step by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf(initialName) }
    var picked by remember { mutableStateOf(listOf<String>()) }
    var extra by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(step) { if (step != 1) runCatching { focus.requestFocus() } }

    fun finish() {
        // Keep the descriptors in the order they are shown, whatever order they were tapped in.
        val order = DESCRIPTORS.flatMap { it.options }
        val desc = picked.sortedBy { order.indexOf(it) }.joinToString(", ")
        val body = listOf(name.trim(), desc, extra.trim()).filter { it.isNotEmpty() }.joinToString(" · ")
        onSave(if (body.isEmpty()) role else "$role: $body")
    }

    Column(Modifier.padding(12.dp)) {
        Text("$role · step ${step + 1} of 3", style = MaterialTheme.typography.titleSmall)
        when (step) {
            0 -> OutlinedTextField(
                name, { name = it }, Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus),
                label = { Text("Name (from name tag)") }, singleLine = true
            )
            1 -> DESCRIPTORS.forEachIndexed { i, g ->
                // A thin line between groups (gender, age, hair colour, hair length, other).
                if (i > 0) HorizontalDivider(Modifier.padding(top = 4.dp), thickness = 0.5.dp)
                FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    g.options.forEach { o ->
                        FilterChip(
                            selected = o in picked,
                            onClick = {
                                picked = when {
                                    o in picked -> picked - o
                                    g.single -> picked.filterNot { it in g.options } + o
                                    else -> picked + o
                                }
                            },
                            label = { Text(o) }
                        )
                    }
                }
            }
            else -> OutlinedTextField(
                extra, { extra = it }, Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus),
                label = { Text("Anything else (tattoo details, uniform, accent…)") }
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { if (step == 0) onCancel() else step-- }) { Text(if (step == 0) "Cancel" else "Back") }
            Spacer(Modifier.weight(1f))
            if (step < 2) {
                TextButton(onClick = { finish() }) { Text("Save now") }
                Button(onClick = { step++ }) { Text("Next") }
            } else Button(onClick = { finish() }) { Text("Save") }
        }
    }
}
