
/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.tasks.data.repository

import com.loc.hexis.core.now
import com.loc.hexis.core.tasks.PomodoroDayCount
import com.loc.hexis.core.tasks.PomodoroRepo
import com.loc.hexis.core.tasks.PomodoroSession
import com.loc.hexis.core.tasks.PomodoroStats
import com.loc.hexis.tasks.data.database.PomodoroDao
import com.loc.hexis.tasks.data.toPomodoroSession
import com.loc.hexis.tasks.data.toPomodoroSessionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.koin.core.annotation.Single

@Single(binds = [PomodoroRepo::class])
class PomodoroRepository(private val pomodoroDao: PomodoroDao) : PomodoroRepo {

    override suspend fun insertSession(session: PomodoroSession): Long {
        return pomodoroDao.insert(session.toPomodoroSessionEntity())
    }

    override suspend fun finishSession(
        id: Long,
        timeFinished: LocalDateTime,
        completed: Boolean,
        timeCompletedMinutes: Float,
    ) {
        pomodoroDao.finish(id, timeFinished, completed, timeCompletedMinutes)
    }

    override suspend fun getTodayStats(): PomodoroStats {
        val today = LocalDate.now()
        return withContext(Dispatchers.IO) {
            val sessions = pomodoroDao.getAll().filter { it.timeStarted.date == today }
            PomodoroStats(
                sessionCount = sessions.count { it.completed },
                totalMinutes =
                    sessions.sumOf { (it.timeCompletedMinutes ?: 0f).toDouble() }.toFloat(),
            )
        }
    }

    override fun getTodayStatsFlow(): Flow<PomodoroStats> {
        return pomodoroDao
            .getAllFlow()
            .map { entities ->
                val today = LocalDate.now()
                val sessions = entities.filter { it.timeStarted.date == today }
                PomodoroStats(
                    sessionCount = sessions.count { it.completed },
                    totalMinutes =
                        sessions.sumOf { (it.timeCompletedMinutes ?: 0f).toDouble() }.toFloat(),
                )
            }
            .flowOn(Dispatchers.IO)
    }

    override fun getCompletedDates(): Flow<List<LocalDate>> {
        return pomodoroDao
            .getAllFlow()
            .map { entities ->
                entities
                    .filter { it.completed || (it.timeCompletedMinutes ?: 0f) > 0f }
                    .map { it.timeStarted.date }
                    .distinct()
            }
            .flowOn(Dispatchers.IO)
    }


    override fun getSessionCountsByDay(): Flow<List<PomodoroDayCount>> {
        return pomodoroDao
            .getAllFlow()
            .map { entities ->
                entities
                    .groupBy { it.timeStarted.date }
                    .map { (date, group) -> PomodoroDayCount(date = date, count = group.size) }
                    .sortedBy { it.date }
            }
            .flowOn(Dispatchers.IO)
    }

    override fun getSessionMinutesByDay(): Flow<List<PomodoroDayCount>> {
        return pomodoroDao
            .getAllFlow()
            .map { entities ->
                entities
                    .groupBy { it.timeStarted.date }
                    .map { (date, group) ->
                        PomodoroDayCount(
                            date = date,
                            count = group.size,
                            totalMinutes =
                                group.sumOf { (it.timeCompletedMinutes ?: 0f).toDouble() }.toFloat(),
                        )
                    }
                    .sortedBy { it.date }
            }
            .flowOn(Dispatchers.IO)
    }

    override suspend fun getSessionCountsByHabit(): List<Pair<Long?, Int>> {
        return withContext(Dispatchers.IO) {
            pomodoroDao.getSessionCountsByHabit().map { it.linkedHabitId to it.count }
        }
    }

    override suspend fun getAllSessions(): List<PomodoroSession> {
        return withContext(Dispatchers.IO) { pomodoroDao.getAll().map { it.toPomodoroSession() } }
    }

    override fun getSessionsFlow(): Flow<List<PomodoroSession>> =
        pomodoroDao.getAllFlow()
            .map { entities -> entities.map { it.toPomodoroSession() } }
            .flowOn(Dispatchers.IO)
}
