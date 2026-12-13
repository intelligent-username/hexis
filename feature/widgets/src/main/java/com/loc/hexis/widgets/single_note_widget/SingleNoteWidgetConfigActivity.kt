/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.widgets.single_note_widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.lifecycle.lifecycleScope
import com.loc.hexis.core.interfaces.BiometricUtils
import com.loc.hexis.core.interfaces.SettingsDatastore
import com.loc.hexis.core.note.Note
import com.loc.hexis.core.note.NoteRepo
import com.loc.hexis.core.note.NoteType
import com.loc.hexis.core.theme.Theme
import com.loc.hexis.shared.ui.note.getContentPreview
import com.loc.hexis.shared.ui.theme.HexisTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

class SingleNoteWidgetConfigActivity : ComponentActivity(), KoinComponent {

    private val noteRepo: NoteRepo by lazy { get() }
    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private val authenticationCancellation = CancellationSignal()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        appWidgetId =
            intent
                ?.extras
                ?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (
            appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID ||
                AppWidgetManager.getInstance(this).getAppWidgetInfo(appWidgetId)?.provider !=
                    ComponentName(this, SingleNoteWidgetReceiver::class.java)
        ) {
            finish()
            return
        }

        lifecycleScope.launch {
            try {
                if (get<SettingsDatastore>().getBiometricLockPref().first()) {
                    authenticate()
                } else {
                    showNotePicker()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SingleNoteWidgetConfig", "Failed to unlock configuration", e)
                finish()
            }
        }
    }

    private fun authenticate() {
        val builder = BiometricPrompt.Builder(this).setTitle("Biometric Lock")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(get<BiometricUtils>().getAuthenticators())
        } else {
            builder.setNegativeButton(getString(android.R.string.cancel), mainExecutor) { _, _ ->
                finish()
            }
        }
        builder.build().authenticate(
            authenticationCancellation,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!isFinishing && !isDestroyed) showNotePicker()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    finish()
                }
            },
        )
    }

    override fun onDestroy() {
        authenticationCancellation.cancel()
        super.onDestroy()
    }

    private fun showNotePicker() {
        setContent {
            HexisTheme(theme = Theme()) {
                SingleNoteConfigScreen(
                    noteRepo = noteRepo,
                    onNoteSelected = { note -> saveWidgetStateAndFinish(note.id) },
                    onDismiss = { finish() },
                )
            }
        }
    }

    private fun saveWidgetStateAndFinish(noteId: Long) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val glanceId = GlanceAppWidgetManager(applicationContext).getGlanceIdBy(appWidgetId)
                updateAppWidgetState(applicationContext, glanceId) { prefs ->
                    prefs[noteIdPrefKey] = noteId
                }
                SingleNoteWidget().update(applicationContext, glanceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("SingleNoteWidgetConfig", "Failed to configure widget", e)
                withContext(Dispatchers.Main) { finish() }
                return@launch
            }

            withContext(Dispatchers.Main) {
                val resultValue =
                    Intent().apply { putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId) }
                setResult(Activity.RESULT_OK, resultValue)
                finish()
            }
        }
    }
}

@Composable
private fun SingleNoteConfigScreen(
    noteRepo: NoteRepo,
    onNoteSelected: (Note) -> Unit,
    onDismiss: () -> Unit,
) {
    val notes by noteRepo.getNotesFlow().collectAsState(initial = emptyList())
    val eligibleNotes = notes.filter { it.type != NoteType.VAULT }

    Box(
        modifier =
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f))
                .clickable { onDismiss() },
        contentAlignment = Alignment.Center,
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(0.9f).padding(16.dp).clickable(enabled = false) {},
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Select Note to Preview",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Box(
                        modifier =
                            Modifier.size(32.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { onDismiss() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "✕",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                if (eligibleNotes.isEmpty()) {
                    Text(
                        text = "No available notes found. Create a note in the app first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(eligibleNotes) { note ->
                            NoteSelectorItem(note = note, onClick = { onNoteSelected(note) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoteSelectorItem(note: Note, onClick: () -> Unit) {
    val parsedContent = getContentPreview(note.content)

    Card(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Text(
                text = note.title.ifBlank { "Untitled Note" },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (parsedContent.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = parsedContent,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
