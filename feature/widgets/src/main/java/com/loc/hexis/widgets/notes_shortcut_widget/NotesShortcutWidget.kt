/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.widgets.notes_shortcut_widget

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceComposable
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.GridCells
import androidx.glance.appwidget.lazy.LazyVerticalGrid
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.loc.hexis.core.data.AppIntents
import com.loc.hexis.core.interfaces.ThemeDatastore
import com.loc.hexis.core.interfaces.WidgetActions
import com.loc.hexis.core.note.CounterRow
import com.loc.hexis.core.note.CountingTableData
import com.loc.hexis.core.note.Note
import com.loc.hexis.core.note.NoteRepo
import com.loc.hexis.core.note.NoteType
import com.loc.hexis.core.now
import com.loc.hexis.shared.ui.note.getContentPreview
import com.loc.hexis.shared.ui.note.getNoteColor
import com.loc.hexis.widgets.R
import com.loc.hexis.widgets.rememberWidgetColorProviders
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

private data class NoteCardColors(
    val background: ColorProvider,
    val onSurface: ColorProvider,
    val onSurfaceVariant: ColorProvider,
    val primary: ColorProvider,
)

@Composable
private fun getNoteCardColors(note: Note, isDark: Boolean): NoteCardColors {
    val customColor = getNoteColor(note.getColorHex(), isDark)
    return if (customColor != Color.Unspecified) {
        val luminance =
            customColor
                .compositeOver(GlanceTheme.colors.widgetBackground.getColor(LocalContext.current))
                .luminance()
        val isDarkBg = 1.05f / (luminance + 0.05f) > (luminance + 0.05f) / 0.05f
        val textColor = if (isDarkBg) Color.White else Color.Black
        NoteCardColors(
            background = ColorProvider(customColor),
            onSurface = ColorProvider(textColor),
            onSurfaceVariant = ColorProvider(textColor),
            primary = ColorProvider(textColor),
        )
    } else {
        NoteCardColors(
            background = GlanceTheme.colors.surface,
            onSurface = GlanceTheme.colors.onSurface,
            onSurfaceVariant = GlanceTheme.colors.onSurfaceVariant,
            primary = GlanceTheme.colors.primary,
        )
    }
}

class RefreshNotesShortcutWidgetActionCallback : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        NotesShortcutWidget().update(context, glanceId)
    }
}

class NotesShortcutWidget : GlanceAppWidget(), KoinComponent {

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val repo = get<NoteRepo>()
        val themeDatastore = get<ThemeDatastore>()
        val notesFlow = repo.getNotesFlow()
        val initialNotes = notesFlow.first()

        provideContent {
            val scope = rememberCoroutineScope()
            val notes by notesFlow.collectAsState(initialNotes)

            val appTheme by
                themeDatastore
                    .getAppThemeFlow()
                    .collectAsState(com.loc.hexis.core.theme.AppTheme.SYSTEM)
            val seedColor by themeDatastore.getSeedColorFlow().collectAsState(0xFFFFFF)
            val isAmoled by themeDatastore.getAmoledPref().collectAsState(false)
            val paletteStyle by
                themeDatastore
                    .getPaletteStyle()
                    .collectAsState(com.loc.hexis.core.theme.PaletteStyle.TONALSPOT)
            val isMaterialYou by themeDatastore.getMaterialYouFlow().collectAsState(false)

            val isDark =
                when (appTheme) {
                    com.loc.hexis.core.theme.AppTheme.DARK -> true
                    com.loc.hexis.core.theme.AppTheme.LIGHT -> false
                    com.loc.hexis.core.theme.AppTheme.SYSTEM ->
                        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                            Configuration.UI_MODE_NIGHT_YES
                }

            val colors =
                rememberWidgetColorProviders(
                    appTheme = appTheme,
                    seedColor = seedColor,
                    isAmoled = isAmoled,
                    paletteStyle = paletteStyle,
                    isMaterialYou = isMaterialYou,
                )

            GlanceTheme(colors = colors) {
                NotesWidgetContent(
                    notes = notes,
                    isDark = isDark,
                    onCounterAction = { noteId, rowId, isIncrement ->
                        scope.launch {
                            val note = repo.getNoteById(noteId) ?: return@launch
                            val tableData = note.parseCountingTable()
                            val updatedRows =
                                tableData.rows.map { r ->
                                    if (r.id == rowId) {
                                        if (isIncrement) r.copy(value = r.value + r.step)
                                        else
                                            r.copy(
                                                value = (r.value - r.step).coerceAtLeast(0.0)
                                            )
                                    } else r
                                }
                            repo.upsertNote(
                                note
                                    .withCountingTable(CountingTableData(updatedRows))
                                    .copy(updatedAt = LocalDateTime.now())
                            )
                        }
                    },
                )
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        val now = LocalDateTime.now()
        val sampleNotes =
            listOf(
                Note(
                    id = 1,
                    title = "Shopping List",
                    content = "# Groceries\n- Apples\n- Almond Milk\n- Whole Wheat Bread",
                    type = NoteType.MARKDOWN,
                    createdAt = now,
                    updatedAt = now,
                ),
                Note(
                    id = 2,
                    title = "Daily Workout Tracker",
                    type = NoteType.COUNTING_TABLE,
                    createdAt = now,
                    updatedAt = now,
                ),
                Note(
                    id = 3,
                    title = "Private Vault",
                    type = NoteType.VAULT,
                    createdAt = now,
                    updatedAt = now,
                ),
            )

        provideContent {
            val colors =
                rememberWidgetColorProviders(
                    appTheme = com.loc.hexis.core.theme.AppTheme.LIGHT,
                    seedColor = 0xFFFFFF,
                    isAmoled = false,
                    paletteStyle = com.loc.hexis.core.theme.PaletteStyle.TONALSPOT,
                    isMaterialYou = false,
                )
            GlanceTheme(colors = colors) {
                NotesWidgetContent(
                    notes = sampleNotes,
                    isDark = false,
                    onCounterAction = { _, _, _ -> },
                )
            }
        }
    }
}

@GlanceComposable
@Composable
private fun NotesWidgetContent(
    notes: List<Note>,
    isDark: Boolean,
    onCounterAction: (noteId: Long, rowId: String, isIncrement: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val size = LocalSize.current
    val openNotesAction =
        actionStartActivity(
            AppIntents.openMain(context, WidgetActions.OPEN_NOTES)
        )

    val useTwoColumns = size.width >= 220.dp

    Column(
        modifier =
            GlanceModifier.fillMaxSize()
                .background(GlanceTheme.colors.widgetBackground)
                .clickable(openNotesAction)
                .padding(12.dp)
    ) {
        Row(
            modifier = GlanceModifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_shortcut_notes),
                contentDescription = "Notes",
                modifier = GlanceModifier.padding(end = 6.dp),
            )
            Text(
                text = "Notes",
                style =
                    TextStyle(
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = GlanceTheme.colors.onSurface,
                    ),
            )
            Spacer(modifier = GlanceModifier.defaultWeight())
            Box(
                modifier =
                    GlanceModifier.cornerRadius(8.dp)
                        .background(GlanceTheme.colors.surfaceVariant)
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                        .clickable(actionRunCallback<RefreshNotesShortcutWidgetActionCallback>()),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    provider = ImageProvider(R.drawable.refresh),
                    contentDescription = "Refresh",
                    colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurface),
                    modifier = GlanceModifier.width(12.dp).height(12.dp),
                )
            }
            Spacer(modifier = GlanceModifier.width(8.dp))
            Text(
                text = "${notes.size} ${if (notes.size == 1) "note" else "notes"}",
                style = TextStyle(fontSize = 12.sp, color = GlanceTheme.colors.outline),
            )
        }

        if (notes.isEmpty()) {
            Box(modifier = GlanceModifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "No notes yet",
                        style =
                            TextStyle(
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.sp,
                                color = GlanceTheme.colors.onSurfaceVariant,
                            ),
                    )
                    Spacer(modifier = GlanceModifier.height(2.dp))
                    Text(
                        text = "Tap to open Notes tab",
                        style = TextStyle(fontSize = 11.sp, color = GlanceTheme.colors.outline),
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                gridCells = GridCells.Fixed(if (useTwoColumns) 2 else 1),
                modifier = GlanceModifier.fillMaxSize(),
            ) {
                items(notes, itemId = { it.id }) { note ->
                    Column(
                        modifier =
                            GlanceModifier.padding(
                                start = if (useTwoColumns) 4.dp else 0.dp,
                                end = if (useTwoColumns) 4.dp else 0.dp,
                                bottom = 6.dp,
                            )
                    ) {
                        NoteCardItem(note = note, isDark = isDark, onCounterAction = onCounterAction)
                    }
                }
            }
        }
    }
}

@GlanceComposable
@Composable
private fun NoteCardItem(
    note: Note,
    isDark: Boolean,
    onCounterAction: (noteId: Long, rowId: String, isIncrement: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val titleText = note.title.ifBlank { "Untitled Note" }
    val openNoteAction =
        actionStartActivity(
            AppIntents.openMain(context, WidgetActions.OPEN_NOTE).apply {
                putExtra("note_id", note.id)
            }
        )

    val cardColors = getNoteCardColors(note, isDark)

    when (note.type) {
        NoteType.COUNTING_TABLE -> {
            val tableData = note.parseCountingTable()

            Box(
                modifier =
                    GlanceModifier.fillMaxWidth()
                        .cornerRadius(12.dp)
                        .background(cardColors.background)
                        .padding(10.dp)
            ) {
                Column(modifier = GlanceModifier.fillMaxWidth()) {
                    Row(
                        modifier = GlanceModifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = titleText,
                            style =
                                TextStyle(
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = cardColors.onSurface,
                                ),
                            maxLines = 1,
                            modifier = GlanceModifier.defaultWeight().clickable(openNoteAction),
                        )
                    }

                    Spacer(modifier = GlanceModifier.height(4.dp))

                    if (tableData.rows.isEmpty()) {
                        Text(
                            text = "No counters added yet",
                            style =
                                TextStyle(fontSize = 11.sp, color = cardColors.onSurfaceVariant),
                            modifier = GlanceModifier.clickable(openNoteAction),
                        )
                    } else {
                        CounterRows(tableData.rows) { index, row ->
                            val actionKey = "note_${note.id}_counter_${row.id}_${LocalSize.current}"
                            val valText =
                                if (row.value % 1.0 == 0.0) row.value.toLong().toString()
                                else row.value.toString()
                            val labelText = row.label.ifBlank { "Item ${index + 1}" }

                            Row(
                                modifier =
                                    GlanceModifier.fillMaxWidth()
                                        .padding(top = if (index > 0) 3.dp else 0.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = labelText,
                                    style =
                                        TextStyle(
                                            fontSize = 11.sp,
                                            color = cardColors.onSurfaceVariant,
                                        ),
                                    maxLines = 1,
                                    modifier =
                                        GlanceModifier.defaultWeight().clickable(openNoteAction),
                                )

                                Spacer(modifier = GlanceModifier.width(6.dp))

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    // Minus Button
                                    Box(
                                        modifier =
                                            GlanceModifier.cornerRadius(6.dp)
                                                .background(GlanceTheme.colors.secondaryContainer)
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                                .clickable(key = "${actionKey}_decrement") {
                                                    onCounterAction(note.id, row.id, false)
                                                },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "−",
                                            style =
                                                TextStyle(
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 12.sp,
                                                    color = GlanceTheme.colors.onSecondaryContainer,
                                                ),
                                        )
                                    }

                                    Box(
                                        modifier = GlanceModifier.padding(horizontal = 6.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = valText,
                                            style =
                                                TextStyle(
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 11.sp,
                                                    color = cardColors.primary,
                                                ),
                                        )
                                    }

                                    // Plus Button
                                    Box(
                                        modifier =
                                            GlanceModifier.cornerRadius(6.dp)
                                                .background(GlanceTheme.colors.primary)
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                                .clickable(key = "${actionKey}_increment") {
                                                    onCounterAction(note.id, row.id, true)
                                                },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "+",
                                            style =
                                                TextStyle(
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 12.sp,
                                                    color = GlanceTheme.colors.onPrimary,
                                                ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        else -> {
            val previewText =
                when (note.type) {
                    NoteType.MARKDOWN -> {
                        val parsed = getContentPreview(note.content)
                        parsed.ifBlank { "No content" }
                    }
                    NoteType.JOURNAL -> {
                        val entries = note.parseJournal().entries
                        if (entries.isEmpty()) "Journal entry"
                        else
                            entries.lastOrNull()?.let { "${it.mood ?: ""} ${it.text}".trim() }
                                ?: "Journal entry"
                    }
                    NoteType.VAULT -> "Vault Note (Protected)"
                    else -> ""
                }

            Box(
                modifier =
                    GlanceModifier.fillMaxWidth()
                        .cornerRadius(12.dp)
                        .background(cardColors.background)
                        .padding(10.dp)
                        .clickable(openNoteAction)
            ) {
                Column(modifier = GlanceModifier.fillMaxWidth()) {
                    Text(
                        text = titleText,
                        style =
                            TextStyle(
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = cardColors.onSurface,
                            ),
                        maxLines = 1,
                        modifier = GlanceModifier.fillMaxWidth(),
                    )

                    Spacer(modifier = GlanceModifier.height(2.dp))

                    Text(
                        text = previewText,
                        style = TextStyle(fontSize = 11.sp, color = cardColors.onSurfaceVariant),
                        maxLines = 2,
                    )
                }
            }
        }
    }
}

// Glance truncates each Column after 10 children, including spacers.
@GlanceComposable
@Composable
private fun CounterRows(
    rows: List<CounterRow>,
    startIndex: Int = 0,
    content: @Composable (Int, CounterRow) -> Unit,
) {
    Column {
        if (rows.size <= 10) {
            rows.forEachIndexed { index, row -> content(startIndex + index, row) }
        } else {
            val chunkSize = (rows.size + 9) / 10
            rows.chunked(chunkSize).forEachIndexed { index, chunk ->
                CounterRows(chunk, startIndex + index * chunkSize, content)
            }
        }
    }
}
