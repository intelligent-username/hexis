
package com.loc.hexis.tasks.data.repository

import com.loc.hexis.core.data.notification.HexisNotificationManager
import com.loc.hexis.core.interfaces.WidgetRefresher
import com.loc.hexis.core.tasks.Category
import com.loc.hexis.core.tasks.Task
import com.loc.hexis.core.tasks.TaskRepo
import com.loc.hexis.tasks.data.database.CategoryDao
import com.loc.hexis.tasks.data.database.TasksDao
import com.loc.hexis.tasks.data.toCategory
import com.loc.hexis.tasks.data.toCategoryEntity
import com.loc.hexis.tasks.data.toTask
import com.loc.hexis.tasks.data.toTaskEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.koin.core.annotation.Provided
import org.koin.core.annotation.Single

@Single(binds = [TaskRepo::class])
class TasksRepository(
    private val tasksDao: TasksDao,
    private val categoryDao: CategoryDao,
    @Provided private val notificationManager: HexisNotificationManager,
    @Provided private val widgetRefresher: WidgetRefresher? = null,
) : TaskRepo {

    private val tasksFlow =
        tasksDao
            .getTasksFlow()
            .map { entities -> entities.map { it.toTask() }.sortedBy { it.index } }
            .flowOn(Dispatchers.IO)

    val categoriesFlow =
        categoryDao
            .getCategoriesFlow()
            .map { entities -> entities.map { it.toCategory() }.sortedBy { it.index } }
            .flowOn(Dispatchers.IO)

    override fun getTasksFlow(): Flow<Map<Category, List<Task>>> {
        return tasksFlow
            .combine(categoriesFlow) { tasks, categories ->
                val tasksByCategory = tasks.groupBy { it.categoryId }
                categories.associateWith { category ->
                    tasksByCategory[category.id].orEmpty()
                }
            }
            .flowOn(Dispatchers.Default)
    }

    override fun getCompletedTasksFlow(): Flow<List<Task>> {
        return tasksFlow.map { tasks -> tasks.filter { it.status } }.flowOn(Dispatchers.IO)
    }

    override suspend fun getTasks(): List<Task> {
        return tasksDao.getTasks().map { it.toTask() }
    }

    override suspend fun getTaskById(id: Long): Task? {
        return tasksDao.getTaskById(id)?.toTask()
    }

    override suspend fun getCategories(): List<Category> {
        return categoryDao.getCategories().map { it.toCategory() }
    }

    override suspend fun updateTaskIndexById(id: Long, index: Int) {
        tasksDao.updateTaskIndexById(id, index)
        widgetRefresher?.refreshTaskWidgets()
    }

    override suspend fun upsertTask(task: Task) {
        tasksDao.upsertTask(task.toTaskEntity())

        if (task.status) {
            notificationManager.cancelNotification(task)
        }
        widgetRefresher?.refreshTaskWidgets()
    }

    override suspend fun deleteTask(task: Task) {
        tasksDao.deleteTask(task.toTaskEntity())
        widgetRefresher?.refreshTaskWidgets()
    }

    override suspend fun upsertCategory(category: Category) {
        categoryDao.upsertCategory(category.toCategoryEntity())
        widgetRefresher?.refreshTaskWidgets()
    }

    override suspend fun deleteCategory(category: Category) {
        categoryDao.deleteCategory(category.toCategoryEntity())
        widgetRefresher?.refreshTaskWidgets()
    }

    override suspend fun importTasks(tasks: List<Task>): List<Long> {
        val ids = tasksDao.upsertTasks(tasks.map { it.toTaskEntity() })
        widgetRefresher?.refreshTaskWidgets()
        return ids
    }

    override suspend fun deleteTasksByIds(ids: List<Long>) {
        tasksDao.deleteTasksByIds(ids)
        widgetRefresher?.refreshTaskWidgets()
    }
}
