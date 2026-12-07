/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.shared.ui.task

import com.loc.hexis.core.habits.HabitRepo
import com.loc.hexis.core.interfaces.ActivePomodoroSessionData
import com.loc.hexis.core.interfaces.PomodoroAlarm
import com.loc.hexis.core.interfaces.SettingsDatastore
import com.loc.hexis.core.interfaces.VibratorUtil
import com.loc.hexis.core.interfaces.WidgetRefresher
import com.loc.hexis.core.now
import com.loc.hexis.core.tasks.PomodoroRepo
import com.loc.hexis.core.tasks.PomodoroSession
import com.loc.hexis.core.tasks.PomodoroSettings
import com.loc.hexis.core.tasks.PomodoroStats
import kotlin.math.max
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDateTime
import org.koin.core.annotation.Provided
import org.koin.core.annotation.Single

enum class PomodoroPhase {
    FOCUS,
    SHORT_BREAK,
    LONG_BREAK,
}

data class ActivePomodoroState(
    val phase: PomodoroPhase = PomodoroPhase.FOCUS,
    val isRunning: Boolean = false,
    val targetEndTimeMillis: Long? = null,
    val durationSeconds: Int = 25 * 60,
    val secondsRemaining: Int = 25 * 60,
    val cyclesCompleted: Int = 0,
    val currentSessionInBatch: Int = 1,
    val currentSessionId: Long? = null,
    val sessionStartTimeMillis: Long? = null,
    val linkedHabitId: Long? = null,
    val settings: PomodoroSettings = PomodoroSettings(),
    val todayStats: PomodoroStats? = null,
)

@Single
class PomodoroManager(
    @Provided private val repo: PomodoroRepo,
    @Provided private val habitRepo: HabitRepo,
    @Provided private val settingsDatastore: SettingsDatastore,
    @Provided private val pomodoroAlarm: PomodoroAlarm,
    @Provided private val vibrator: VibratorUtil,
    @Provided private val widgetRefresher: WidgetRefresher? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(ActivePomodoroState())
    val state: StateFlow<ActivePomodoroState> = _state.asStateFlow()
    private val actionMutex = Mutex()

    private val initialized =
        scope.launch {
            val loadedSettings =
                settingsDatastore.getPomodoroSettings().first().takeIf { it.isValid }
                    ?: PomodoroSettings()
            _state.update {
                it.copy(
                    settings = loadedSettings,
                    durationSeconds = (loadedSettings.focusMinutes * 60).toInt(),
                    secondsRemaining = (loadedSettings.focusMinutes * 60).toInt(),
                )
            }
            restoreAndSyncActiveSession()
            startTickerLoop()
        }

    init {
        repo
            .getTodayStatsFlow()
            .onEach { stats -> _state.update { it.copy(todayStats = stats) } }
            .launchIn(scope)
    }

    private suspend fun restoreAndSyncActiveSession() {
        val activeData = settingsDatastore.getActivePomodoroSessionData().first() ?: return
        val restoredPhase =
            runCatching { PomodoroPhase.valueOf(activeData.phase) }
                .getOrDefault(PomodoroPhase.FOCUS)
        _state.update {
            it.copy(
                cyclesCompleted = activeData.cyclesCompleted,
                currentSessionInBatch = activeData.currentSessionInBatch.coerceAtLeast(1),
                linkedHabitId = activeData.linkedHabitId,
            )
        }
        val settings = _state.value.settings
        val fallbackMinutes =
            when (restoredPhase) {
                PomodoroPhase.FOCUS -> settings.focusMinutes
                PomodoroPhase.SHORT_BREAK -> settings.shortBreakMinutes
                PomodoroPhase.LONG_BREAK -> settings.longBreakMinutes
            }
        val totalDuration =
            activeData.totalDurationSeconds.takeIf { it in 1..86400 }
                ?: (fallbackMinutes * 60).toInt()

        if (activeData.isPaused) {
            val remaining =
                if (activeData.totalDurationSeconds > 0) activeData.pausedSecondsRemaining.coerceIn(0, totalDuration)
                else totalDuration
            _state.update {
                it.copy(
                    phase = restoredPhase,
                    isRunning = false,
                    targetEndTimeMillis = null,
                    durationSeconds = totalDuration,
                    secondsRemaining = remaining,
                    currentSessionId =
                        activeData.sessionId.takeIf { restoredPhase == PomodoroPhase.FOCUS && it > 0 },
                    sessionStartTimeMillis = null,
                    linkedHabitId = activeData.linkedHabitId,
                )
            }
            return
        }

        val nowMs = Clock.System.now().toEpochMilliseconds()

        val remaining =
            ((activeData.targetEndTimeMillis - nowMs + 999) / 1000).coerceIn(0, totalDuration.toLong()).toInt()
        _state.update {
            it.copy(
                phase = restoredPhase,
                isRunning = true,
                targetEndTimeMillis = activeData.targetEndTimeMillis,
                durationSeconds = totalDuration,
                secondsRemaining = remaining,
                currentSessionId =
                    activeData.sessionId.takeIf { restoredPhase == PomodoroPhase.FOCUS && it > 0 },
                sessionStartTimeMillis = nowMs,
                linkedHabitId = activeData.linkedHabitId,
            )
        }
        if (nowMs >= activeData.targetEndTimeMillis) completePhase()
        else pomodoroAlarm.schedule(activeData.targetEndTimeMillis)
    }

    private fun startTickerLoop() {
        scope.launch {
            while (true) {
                delay(1000L)
                actionMutex.withLock {
                    val currentState = _state.value
                    if (currentState.isRunning && currentState.targetEndTimeMillis != null) {
                        val nowMs = Clock.System.now().toEpochMilliseconds()
                        val remaining =
                            max(0, ((currentState.targetEndTimeMillis - nowMs + 999) / 1000).toInt())
                        _state.update { it.copy(secondsRemaining = remaining) }
                        if (nowMs >= currentState.targetEndTimeMillis) {
                            completePhase()
                        }
                    }
                }
            }
        }
    }

    fun setLinkedHabit(linkedHabitId: Long?) {
        launchAction {
            _state.update { it.copy(linkedHabitId = linkedHabitId) }
            persistTimerState()
        }
    }

    fun pauseSession() {
        launchAction {
            val before = _state.value
            if (!before.isRunning) return@launchAction
            if (Clock.System.now().toEpochMilliseconds() >= (before.targetEndTimeMillis ?: Long.MAX_VALUE)) {
                completePhase()
                return@launchAction
            }
            pomodoroAlarm.cancel()
            val remaining =
                before.targetEndTimeMillis?.let {
                    ((it - Clock.System.now().toEpochMilliseconds() + 999) / 1000)
                        .toInt().coerceIn(0, before.durationSeconds)
                } ?: before.secondsRemaining
            _state.update {
                it.copy(isRunning = false, targetEndTimeMillis = null, secondsRemaining = remaining)
            }
            savePartialSessionIfActive(closeSession = false)
            persistTimerState()
            refreshTodayStats()
            _state.update {
                it.copy(
                    isRunning = false,
                    targetEndTimeMillis = null,
                    sessionStartTimeMillis = null,
                )
            }
            widgetRefresher?.refreshPomodoroWidgets()
        }
    }

    fun startOrResume(linkedHabitId: Long? = null) {
        launchAction {
            val currentState = _state.value
            if (currentState.isRunning) return@launchAction
            val nowMs = Clock.System.now().toEpochMilliseconds()
            val targetEndMs = nowMs + currentState.secondsRemaining * 1000L

            var sessionId = currentState.currentSessionId
            val nw = LocalDateTime.now()

            if (sessionId == null && currentState.phase == PomodoroPhase.FOCUS) {
                sessionId =
                    repo.insertSession(
                        PomodoroSession(
                            goalDurationMinutes = currentState.durationSeconds / 60f,
                            timeStarted = nw,
                            linkedHabitId = linkedHabitId ?: currentState.linkedHabitId,
                        )
                    )
            }

            _state.update {
                it.copy(
                    isRunning = true,
                    targetEndTimeMillis = targetEndMs,
                    currentSessionId = sessionId,
                    sessionStartTimeMillis = nowMs,
                    linkedHabitId = linkedHabitId ?: currentState.linkedHabitId,
                )
            }

            persistTimerState()
            pomodoroAlarm.schedule(targetEndMs)
            widgetRefresher?.refreshPomodoroWidgets()
        }
    }

    suspend fun onAlarmFired() {
        initialized.join()
        actionMutex.withLock {
            val currentState = _state.value
            if (
                currentState.isRunning &&
                    Clock.System.now().toEpochMilliseconds() >=
                        (currentState.targetEndTimeMillis ?: Long.MAX_VALUE)
            ) {
                completePhase()
            }
        }
    }

    private suspend fun completePhase() {
        val currentState = _state.value
        if (!currentState.isRunning) return
        pomodoroAlarm.cancel()
        vibrator.buzz()

        if (currentState.phase == PomodoroPhase.FOCUS) {
            val sessionId = currentState.currentSessionId
            val focusMins = currentState.durationSeconds / 60f
            val linkedHabit = currentState.linkedHabitId

            if (sessionId != null) {
                finalizeCompletedSession(sessionId, focusMins, linkedHabit)
            }
            refreshTodayStats()

            val nextCycles = currentState.cyclesCompleted + 1
            val nextBatchCount: Int
            val nextPhase: PomodoroPhase
            val nextDurationSec: Int

            if (
                currentState.settings.longBreakInterval > 0 &&
                    currentState.currentSessionInBatch >= currentState.settings.longBreakInterval
            ) {
                nextBatchCount = 1
                nextPhase = PomodoroPhase.LONG_BREAK
                nextDurationSec = (currentState.settings.longBreakMinutes * 60).toInt()
            } else {
                nextBatchCount = currentState.currentSessionInBatch + 1
                nextPhase = PomodoroPhase.SHORT_BREAK
                nextDurationSec = (currentState.settings.shortBreakMinutes * 60).toInt()
            }

            _state.update {
                it.copy(
                    phase = nextPhase,
                    isRunning = false,
                    targetEndTimeMillis = null,
                    durationSeconds = nextDurationSec,
                    secondsRemaining = nextDurationSec,
                    cyclesCompleted = nextCycles,
                    currentSessionInBatch = nextBatchCount,
                    currentSessionId = null,
                    sessionStartTimeMillis = null,
                )
            }
        } else {
            val focusSec = (currentState.settings.focusMinutes * 60).toInt()
            val resetCycles =
                if (currentState.phase == PomodoroPhase.LONG_BREAK) 0
                else currentState.cyclesCompleted
            _state.update {
                it.copy(
                    phase = PomodoroPhase.FOCUS,
                    isRunning = false,
                    targetEndTimeMillis = null,
                    durationSeconds = focusSec,
                    secondsRemaining = focusSec,
                    cyclesCompleted = resetCycles,
                    currentSessionId = null,
                    sessionStartTimeMillis = null,
                )
            }
        }
        persistTimerState()
        widgetRefresher?.refreshPomodoroWidgets()
    }

    private suspend fun finalizeCompletedSession(
        sessionId: Long,
        focusMinutes: Float,
        linkedHabitId: Long?,
    ) {
        val allSessions = repo.getAllSessions()
        val existingSession = allSessions.find { it.id == sessionId }

        if (existingSession != null && !existingSession.completed) {
            val now = LocalDateTime.now()
            repo.finishSession(sessionId, now, completed = true, focusMinutes)

            if (linkedHabitId != null) {
                val habit = habitRepo.getHabitById(linkedHabitId)
                if (habit != null) {
                    habitRepo.incrementHabitProgress(
                        linkedHabitId,
                        existingSession.timeStarted.date,
                        habit.incrementBy,
                    )
                }
            }
        }
    }

    fun resetTimer() {
        launchAction {
            pomodoroAlarm.cancel()
            savePartialSessionIfActive(closeSession = true)
            refreshTodayStats()
            val currentSettings = _state.value.settings
            val durationSec =
                when (_state.value.phase) {
                    PomodoroPhase.FOCUS -> (currentSettings.focusMinutes * 60).toInt()
                    PomodoroPhase.SHORT_BREAK -> (currentSettings.shortBreakMinutes * 60).toInt()
                    PomodoroPhase.LONG_BREAK -> (currentSettings.longBreakMinutes * 60).toInt()
                }
            _state.update {
                it.copy(
                    isRunning = false,
                    targetEndTimeMillis = null,
                    durationSeconds = durationSec,
                    secondsRemaining = durationSec,
                    currentSessionId = null,
                    sessionStartTimeMillis = null,
                )
            }
            persistTimerState()
            widgetRefresher?.refreshPomodoroWidgets()
        }
    }

    fun skipBreak() {
        launchAction {
            if (_state.value.phase == PomodoroPhase.FOCUS) return@launchAction
            pomodoroAlarm.cancel()
            val focusSec = (_state.value.settings.focusMinutes * 60).toInt()
            _state.update {
                it.copy(
                    phase = PomodoroPhase.FOCUS,
                    isRunning = false,
                    targetEndTimeMillis = null,
                    durationSeconds = focusSec,
                    secondsRemaining = focusSec,
                    currentSessionId = null,
                    sessionStartTimeMillis = null,
                    cyclesCompleted =
                        if (it.phase == PomodoroPhase.LONG_BREAK) 0 else it.cyclesCompleted,
                )
            }
            persistTimerState()
            widgetRefresher?.refreshPomodoroWidgets()
        }
    }

    private suspend fun savePartialSessionIfActive(closeSession: Boolean = true) {
        val currentState = _state.value
        val id = currentState.currentSessionId
        if (id != null && currentState.phase == PomodoroPhase.FOCUS) {
            val currentRemaining =
                if (currentState.isRunning && currentState.targetEndTimeMillis != null) {
                    val nowMs = Clock.System.now().toEpochMilliseconds()
                    max(0, ((currentState.targetEndTimeMillis - nowMs) / 1000).toInt())
                } else {
                    currentState.secondsRemaining
                }
            val completedSeconds =
                (currentState.durationSeconds - currentRemaining).coerceAtLeast(0)
            val completedMinutes = completedSeconds / 60f
            if (completedMinutes > 0.1f) {
                repo.finishSession(
                    id,
                    LocalDateTime.now(),
                    completed = false,
                    timeCompletedMinutes = completedMinutes,
                )
                refreshTodayStats()
            }
        }
        if (closeSession) {
            _state.update { it.copy(currentSessionId = null, sessionStartTimeMillis = null) }
        }
    }

    fun applyPomodoroSettings(newSettings: PomodoroSettings) {
        if (!newSettings.isValid) return
        launchAction {
            settingsDatastore.setPomodoroSettings(newSettings)
            val isFocus = _state.value.phase == PomodoroPhase.FOCUS
            val isIdle =
                !_state.value.isRunning && _state.value.currentSessionId == null &&
                    _state.value.secondsRemaining == _state.value.durationSeconds
            val focusSec = (newSettings.focusMinutes * 60).toInt()
            _state.update {
                it.copy(
                    settings = newSettings,
                    durationSeconds = if (isIdle && isFocus) focusSec else it.durationSeconds,
                    secondsRemaining = if (isIdle && isFocus) focusSec else it.secondsRemaining,
                )
            }
            persistTimerState()
            widgetRefresher?.refreshPomodoroWidgets()
        }
    }

    fun updateHistorySettings(streak: Boolean? = null, total: Boolean? = null) {
        launchAction {
            val current = settingsDatastore.getPomodoroSettings().first()
            val updated =
                current.copy(
                    countIncompleteTowardsStreak = streak ?: current.countIncompleteTowardsStreak,
                    countIncompleteTowardsTotal = total ?: current.countIncompleteTowardsTotal,
                )
            settingsDatastore.setPomodoroSettings(updated)
            _state.update { it.copy(settings = updated) }
        }
    }

    private fun launchAction(action: suspend () -> Unit) =
        scope.launch {
            initialized.join()
            actionMutex.withLock { action() }
        }

    private suspend fun persistTimerState() {
        val current = _state.value
        settingsDatastore.setActivePomodoroSessionData(
            ActivePomodoroSessionData(
                sessionId = current.currentSessionId ?: 0L,
                startTimeIso = LocalDateTime.now().toString(),
                targetEndTimeMillis = current.targetEndTimeMillis ?: 0L,
                focusMinutes = if (current.phase == PomodoroPhase.FOCUS) current.durationSeconds / 60f else 0f,
                linkedHabitId = current.linkedHabitId,
                phase = current.phase.name,
                isPaused = !current.isRunning,
                pausedSecondsRemaining = current.secondsRemaining,
                totalDurationSeconds = current.durationSeconds,
                cyclesCompleted = current.cyclesCompleted,
                currentSessionInBatch = current.currentSessionInBatch,
            )
        )
    }

    private suspend fun refreshTodayStats() {
        val stats = repo.getTodayStats()
        _state.update { it.copy(todayStats = stats) }
    }
}
