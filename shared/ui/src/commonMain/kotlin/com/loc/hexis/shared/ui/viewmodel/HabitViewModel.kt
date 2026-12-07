/*
 * Copyright (C) 2025-2026 Hexis
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.loc.hexis.shared.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.loc.hexis.core.getLogicalToday
import com.loc.hexis.core.habits.Habit
import com.loc.hexis.core.habits.HabitRepo
import com.loc.hexis.core.interfaces.AlarmScheduler
import com.loc.hexis.core.interfaces.SettingsDatastore
import com.loc.hexis.core.interfaces.WidgetRefresher
import com.loc.hexis.core.now
import com.loc.hexis.shared.ui.habit.HabitState
import com.loc.hexis.shared.ui.habit.HabitsAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.koin.core.annotation.KoinViewModel
import org.koin.core.annotation.Provided

@KoinViewModel
class HabitViewModel(
    @Provided private val scheduler: AlarmScheduler,
    @Provided private val repo: HabitRepo,
    @Provided private val datastore: SettingsDatastore,
    @Provided private val widgetRefresher: WidgetRefresher? = null,
) : ViewModel() {
    private var habitStatusJob: Job? = null
    private var overallAnalyticsJob: Job? = null
    private var observeDatastoreJob: Job? = null
    private var completedHabitsFetchJob: Job? = null
    private var pointsTrendJob: Job? = null

    private val _state = MutableStateFlow(HabitState())

    val state =
        _state
            .asStateFlow()
            .onStart {
                observeDataStore()
                observeHabitStatuses()
                observeOverallAnalytics()
                observePointsTrend()

                rescheduleAllHabits()
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HabitState())

    // handles actions from habit page
    fun onAction(action: HabitsAction) {
        viewModelScope.launch {
            when (action) {
                is HabitsAction.AddHabitWithDivision -> {
                    val logicalToday = getLogicalToday(_state.value.isDayCutoffEnabled, _state.value.dayCutoffHour)
                    val habitToSave = if (action.habit.time.date > logicalToday) {
                        action.habit.copy(time = LocalDateTime(date = logicalToday, time = action.habit.time.time))
                    } else {
                        action.habit
                    }
                    upsertHabit(habitToSave)
                    datastore.setHabitTimeDivision(action.habit.id, action.divisionId)
                }

                is HabitsAction.DeleteHabit -> deleteHabit(action.habit)

                is HabitsAction.InsertStatus -> toggleHabitProgress(action.habit, action.date)

                is HabitsAction.ToggleHabitProgress ->
                    toggleHabitProgress(action.habit, action.date)

                is HabitsAction.DecrementHabitProgress ->
                    decrementHabitProgress(action.habit, action.date)

                is HabitsAction.IncrementHabitProgress ->
                    incrementHabitProgress(action.habit, action.date)

                is HabitsAction.UpdateHabit -> upsertHabit(action.habit)

                is HabitsAction.UpdateHabitOrder -> {
                    val ordered = action.habits
                    _state.update { it.copy(habitsWithAnalytics = ordered) }
                    val updatedHabits =
                        ordered.mapIndexed { index, analytics ->
                            analytics.habit.copy(index = index)
                        }
                    launch { updatedHabits.forEach { upsertHabit(it) } }
                }

                is HabitsAction.PrepareAnalytics -> {
                    _state.update { it.copy(analyticsHabitId = action.habit?.id) }
                }

                HabitsAction.OnAddHabitClicked -> {
                    val id =
                        LocalDateTime.now()
                            .toInstant(TimeZone.currentSystemDefault())
                            .toEpochMilliseconds()
                    _state.update {
                        it.copy(showHabitAddSheet = true, newHabitId = id, errorMessage = null)
                    }
                }

                HabitsAction.DismissAddHabitDialog ->
                    _state.update { it.copy(showHabitAddSheet = false) }

                is HabitsAction.OnToggleCompactView -> datastore.setCompactView(action.pref)

                is HabitsAction.OnToggleEditState ->
                    _state.update { it.copy(editState = action.pref) }

                is HabitsAction.OnTransientHabitReorder -> {
                    if (action.from == action.to) return@launch
                    val currentState = _state.value
                    val filteredList =
                        currentState.habitsWithAnalytics.filter {
                            (it.habit.id in currentState.archivedHabitIds) ==
                                currentState.showArchivedHabits
                        }
                    if (action.from in filteredList.indices && action.to in filteredList.indices) {
                        val fromItem = filteredList[action.from]
                        val toItem = filteredList[action.to]

                        val currentList = currentState.habitsWithAnalytics.toMutableList()
                        val fromIndexUnfiltered = currentList.indexOf(fromItem)
                        currentList.removeAt(fromIndexUnfiltered)

                        val toIndexUnfiltered = currentList.indexOf(toItem)
                        val insertIndex =
                            if (action.from < action.to) toIndexUnfiltered + 1
                            else toIndexUnfiltered

                        currentList.add(insertIndex, fromItem)
                        _state.update { it.copy(habitsWithAnalytics = currentList) }
                    }
                }

                is HabitsAction.FetchCompletedHabitsForDate -> {
                    completedHabitsFetchJob?.cancel()
                    completedHabitsFetchJob = launch {
                        if (action.date == null) {
                            _state.update {
                                it.copy(
                                    overallAnalytics =
                                        it.overallAnalytics.copy(completedHabits = null)
                                )
                            }
                            return@launch
                        }

                        val completedHabits =
                            repo.getCompletedHabitsForDate(action.date).map { it.title }

                        _state.update { habitState ->
                            habitState.copy(
                                overallAnalytics =
                                    habitState.overallAnalytics.copy(
                                        completedHabits =
                                            if (completedHabits.isNotEmpty()) {
                                                action.date to completedHabits
                                            } else null
                                    )
                            )
                        }
                    }
                }

                is HabitsAction.ToggleArchiveHabit -> {
                    try {
                        val currentArchived = datastore.getArchivedHabitIds().first().toMutableSet()
                        if (action.isArchived) currentArchived.add(action.id)
                        else currentArchived.remove(action.id)
                        datastore.setArchivedHabitIds(currentArchived)
                        widgetRefresher?.refreshHabitWidgets()
                        repo.getHabitById(action.id)?.let { updateHabitReminder(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _state.update {
                            it.copy(errorMessage = e.message ?: "Failed to update habit archive")
                        }
                    }
                }

                is HabitsAction.ToggleShowArchivedHabits -> {
                    _state.update { it.copy(showArchivedHabits = action.show) }
                }

                is HabitsAction.ToggleOverallAnalytics -> {
                    _state.update { it.copy(showOverallAnalytics = action.show) }
                }

                is HabitsAction.AddTimeDivision -> {
                    val currentList = _state.value.timeDivisions.toMutableList()
                    val newDivision =
                        action.division.copy(
                            id =
                                LocalDateTime.now()
                                    .toInstant(TimeZone.currentSystemDefault())
                                    .toEpochMilliseconds()
                        )
                    currentList.add(newDivision)
                    datastore.setTimeDivisions(currentList)
                }

                is HabitsAction.UpdateTimeDivision -> {
                    val currentList = _state.value.timeDivisions.toMutableList()
                    val index = currentList.indexOfFirst { it.id == action.division.id }
                    if (index != -1) {
                        currentList[index] = action.division
                        datastore.setTimeDivisions(currentList)
                    }
                }

                is HabitsAction.DeleteTimeDivision -> {
                    val currentList = _state.value.timeDivisions.toMutableList()
                    currentList.removeAll { it.id == action.id }
                    datastore.setTimeDivisions(currentList)

                    val map = _state.value.habitTimeDivisionMap
                    val affectedHabits = map.filterValues { it == action.id }.keys
                    affectedHabits.forEach { habitId ->
                        datastore.setHabitTimeDivision(habitId, null)
                    }
                    if (_state.value.selectedTimeDivisionId == action.id) {
                        _state.update { it.copy(selectedTimeDivisionId = null) }
                    }
                }

                is HabitsAction.ReorderTimeDivisions -> {
                    val currentList = action.mapping.map { it.second }.toMutableList()
                    datastore.setTimeDivisions(currentList)
                }

                is HabitsAction.SetHabitTimeDivision -> {
                    datastore.setHabitTimeDivision(action.habitId, action.divisionId)
                }

                is HabitsAction.SelectTimeDivision -> {
                    _state.update { it.copy(selectedTimeDivisionId = action.divisionId) }
                }

                is HabitsAction.NavigateToRoot -> {
                    _state.update { it.copy(analyticsHabitId = null, showOverallAnalytics = false) }
                }

                is HabitsAction.ToggleAnalytics -> {
                    _state.update { it.copy(showOverallAnalytics = action.show) }
                }
            }
        }
    }

    private fun observeHabitStatuses() {
        habitStatusJob?.cancel()
        habitStatusJob =
            viewModelScope.launch {
                combine(repo.getHabitsWithAnalytics(), repo.getCompletedHabitIds()) {
                        habits,
                        completedHabits ->
                        _state.update {
                            if (it.isReordering) it
                            else
                                it.copy(
                                    habitsWithAnalytics = habits,
                                    completedHabitIds = completedHabits,
                                )
                        }
                    }
                    .launchIn(this)
            }
    }

    private fun observeOverallAnalytics() {
        overallAnalyticsJob?.cancel()
        overallAnalyticsJob =
            repo
                .getOverallAnalytics()
                .onEach { overallAnalytics ->
                    _state.update { it.copy(overallAnalytics = overallAnalytics) }
                }
                .launchIn(viewModelScope)
    }

    private fun observePointsTrend() {
        pointsTrendJob?.cancel()
        pointsTrendJob =
            repo
                .getPointsTrend()
                .onEach { trend -> _state.update { it.copy(pointsTrend = trend) } }
                .launchIn(viewModelScope)
    }

    private fun observeDataStore() {
        observeDatastoreJob?.cancel()
        observeDatastoreJob =
            viewModelScope.launch {
                datastore
                    .getCompactViewPref()
                    .onEach { pref -> _state.update { it.copy(compactHabitView = pref) } }
                    .launchIn(this)

                datastore
                    .getHabitReorderPref()
                    .onEach { pref -> _state.update { it.copy(reorderHabits = pref) } }
                    .launchIn(this)

                datastore
                    .getStartOfTheWeekPref()
                    .onEach { pref -> _state.update { it.copy(startingDay = pref) } }
                    .launchIn(this)

                datastore
                    .getIs24Hr()
                    .onEach { pref -> _state.update { it.copy(is24Hr = pref) } }
                    .launchIn(this)

                datastore
                    .getDayCutoffEnabledPref()
                    .onEach { pref -> _state.update { it.copy(isDayCutoffEnabled = pref) } }
                    .launchIn(this)

                datastore
                    .getDayCutoffHourPref()
                    .onEach { hour -> _state.update { it.copy(dayCutoffHour = hour) } }
                    .launchIn(this)

                datastore
                    .getArchivedHabitIds()
                    .onEach { pref -> _state.update { it.copy(archivedHabitIds = pref) } }
                    .launchIn(this)

                datastore
                    .getTimeDivisions()
                    .onEach { list -> _state.update { it.copy(timeDivisions = list) } }
                    .launchIn(this)

                datastore
                    .getHabitTimeDivisionMap()
                    .onEach { map -> _state.update { it.copy(habitTimeDivisionMap = map) } }
                    .launchIn(this)
            }
    }

    private suspend fun rescheduleAllHabits() {
        try {
            repo.getHabits().forEach { habit -> updateHabitReminder(habit) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message ?: "Failed to reschedule habits") }
        }
    }

    private suspend fun updateHabitReminder(habit: Habit) {
        try {
            if (
                !habit.reminder ||
                    habit.days.isEmpty() ||
                    habit.id in datastore.getArchivedHabitIds().first()
            ) {
                scheduler.cancel(habit)
            } else {
                scheduler.schedule(habit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    errorMessage =
                        "Failed to update reminder for ${habit.title}: ${e.message ?: "Unknown error"}"
                )
            }
        }
    }

    private suspend fun upsertHabit(habit: Habit) {
        try {
            repo.upsertHabit(habit)
            updateHabitReminder(habit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message ?: "Failed to save habit") }
        }
    }

    private suspend fun deleteHabit(habit: Habit) {
        repo.deleteHabit(habit.id)
        scheduler.cancel(habit)
    }

    private suspend fun toggleHabitProgress(habit: Habit, date: LocalDate) {
        try {
            if (habit.pomodoroLinked) return
            val currentValue = repo.getHabitProgress(habit.id, date)
            val target = (habit.targetValue ?: 1.0) - 0.001
            if (currentValue >= target) {
                repo.deleteHabitStatus(habit.id, date)
            } else {
                repo.incrementHabitProgress(habit.id, date, habit.incrementBy)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message ?: "Failed to update habit progress") }
        }
    }

    private suspend fun decrementHabitProgress(habit: Habit, date: LocalDate) {
        if (habit.pomodoroLinked) return
        repo.decrementHabitProgress(habit.id, date, habit.incrementBy)
    }

    private suspend fun incrementHabitProgress(habit: Habit, date: LocalDate) {
        if (habit.pomodoroLinked) return
        repo.incrementHabitProgress(habit.id, date, habit.incrementBy)
    }
}
