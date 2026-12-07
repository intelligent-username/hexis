package com.loc.hexis.widgets

import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import com.loc.hexis.core.interfaces.WidgetRefresher
import com.loc.hexis.widgets.all_tasks_widget.AllTasksWidget
import com.loc.hexis.widgets.habit_overview_widget.HabitOverviewWidget
import com.loc.hexis.widgets.habit_streak_widget.HabitStreakWidget
import com.loc.hexis.widgets.habit_week_chart_widget.HabitWeekChartWidget
import com.loc.hexis.widgets.notes_shortcut_widget.NotesShortcutWidget
import com.loc.hexis.widgets.pomodoro_widget.PomodoroWidget
import com.loc.hexis.widgets.progress_widget.ProgressWidget
import com.loc.hexis.widgets.single_note_widget.SingleNoteWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.annotation.Provided
import org.koin.core.annotation.Single

@Single(binds = [WidgetRefresher::class])
class GlanceWidgetRefresher(@Provided private val context: Context) : WidgetRefresher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun refreshHabitWidgets() {
        scope.launch {
            refresh { ProgressWidget().updateAll(context) }
            refresh { HabitOverviewWidget().updateAll(context) }
            refresh { HabitStreakWidget().updateAll(context) }
            refresh { HabitWeekChartWidget().updateAll(context) }
            refresh { PomodoroWidget().updateAll(context) }
        }
    }

    override fun refreshTaskWidgets() {
        scope.launch { refresh { AllTasksWidget().updateAll(context) } }
    }

    override fun refreshNoteWidgets() {
        scope.launch {
            refresh { NotesShortcutWidget().updateAll(context) }
            refresh { SingleNoteWidget().updateAll(context) }
        }
    }

    override fun refreshPomodoroWidgets() {
        scope.launch {
            refresh { PomodoroWidget().updateAll(context) }
        }
    }

    private suspend fun refresh(update: suspend () -> Unit) {
        try {
            update()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("GlanceWidgetRefresher", "Widget refresh failed", e)
        }
    }
}
