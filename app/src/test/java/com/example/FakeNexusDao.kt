package com.example

import com.example.data.ActionLogEntity
import com.example.data.AgentTaskEntity
import com.example.data.ChatMessageEntity
import com.example.data.LearnedPatternEntity
import com.example.data.NexusDao
import com.example.data.ProviderConfigEntity
import com.example.data.TaskStepEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/**
 * In-memory NexusDao for JVM tests.
 * IMPORTANT: every suspend method hops through withContext(Dispatchers.IO) exactly like Room-generated DAOs do
 * (CoroutinesRoom.execute -> withContext). That means a CANCELLED caller gets CancellationException instead of a write,
 * which is the real-device behaviour that matters for the Emergency Stop finalisation tests.
 */
class FakeNexusDao : NexusDao {
    val chat = MutableStateFlow<List<ChatMessageEntity>>(emptyList())
    val tasks = MutableStateFlow<List<AgentTaskEntity>>(emptyList())
    val steps = MutableStateFlow<List<TaskStepEntity>>(emptyList())
    val logs = MutableStateFlow<List<ActionLogEntity>>(emptyList())
    val patterns = MutableStateFlow<List<LearnedPatternEntity>>(emptyList())
    val providers = MutableStateFlow<List<ProviderConfigEntity>>(emptyList())
    private var nextId = 1L
    private val lock = Any()

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { synchronized(lock) { block() } }

    fun taskStatus(id: Long): String? = tasks.value.firstOrNull { it.id == id }?.status
    fun lastTask(): AgentTaskEntity? = tasks.value.maxByOrNull { it.id }

    override fun observeChatMessages(): Flow<List<ChatMessageEntity>> = chat
    override suspend fun insertChatMessage(message: ChatMessageEntity): Long = io {
        val id = nextId++; chat.value = chat.value + message.copy(id = id); id
    }
    override suspend fun updateChatMessage(id: Long, content: String, toolSummary: String?, isError: Boolean) = io {
        chat.value = chat.value.map { if (it.id == id) it.copy(content = content, toolCallSummary = toolSummary, isError = isError) else it }
    }
    override suspend fun clearChatMessages() = io { chat.value = emptyList() }
    override suspend fun getRecentChatMessagesDesc(limit: Int): List<ChatMessageEntity> = io { chat.value.asReversed().take(limit) }

    override fun observeTasks(): Flow<List<AgentTaskEntity>> = tasks
    override suspend fun insertTask(task: AgentTaskEntity): Long = io {
        val id = nextId++; tasks.value = tasks.value + task.copy(id = id); id
    }
    override suspend fun updateTaskStatus(taskId: Long, status: String, updatedAt: Long) = io {
        tasks.value = tasks.value.map { if (it.id == taskId) it.copy(status = status, updatedAtMillis = updatedAt) else it }
    }
    override suspend fun markUnfinishedTasks(newStatus: String, updatedAt: Long): Int = io {
        var n = 0
        tasks.value = tasks.value.map {
            if (it.status == "RUNNING" || it.status == "PAUSED") { n++; it.copy(status = newStatus, updatedAtMillis = updatedAt) } else it
        }
        n
    }

    override fun observeAllSteps(): Flow<List<TaskStepEntity>> = steps
    override fun observeStepsForTask(taskId: Long): Flow<List<TaskStepEntity>> = steps
    override suspend fun insertStep(step: TaskStepEntity): Long = io {
        val id = nextId++; steps.value = steps.value + step.copy(id = id); id
    }
    override suspend fun updateStepStatus(stepId: Long, status: String, note: String?, updatedAt: Long) = io {
        steps.value = steps.value.map { if (it.id == stepId) it.copy(status = status, verificationNote = note, updatedAtMillis = updatedAt) else it }
    }

    override fun observeActionLogs(): Flow<List<ActionLogEntity>> = logs
    override suspend fun insertActionLog(log: ActionLogEntity): Long = io {
        val id = nextId++; logs.value = logs.value + log.copy(id = id); id
    }
    override suspend fun clearActionLogs() = io { logs.value = emptyList() }

    override fun observeLearnedPatterns(): Flow<List<LearnedPatternEntity>> = patterns
    override suspend fun findPatternsForPackage(packageName: String) = io { patterns.value.filter { it.packageName == packageName } }
    override suspend fun findExactPattern(packageName: String, label: String) = io {
        patterns.value.firstOrNull { it.packageName == packageName && it.elementLabel == label }
    }
    override suspend fun insertOrUpdatePattern(pattern: LearnedPatternEntity) = io {
        val id = if (pattern.id == 0L) nextId++ else pattern.id
        patterns.value = patterns.value.filter { it.id != id } + pattern.copy(id = id)
    }
    override suspend fun clearLearnedPatterns() = io { patterns.value = emptyList() }
    override suspend fun clearTasks() = io { tasks.value = emptyList() }
    override suspend fun clearSteps() = io { steps.value = emptyList() }

    override fun observeProviderConfigs(): Flow<List<ProviderConfigEntity>> = providers
    override suspend fun getProviderConfig(providerKey: String) = io { providers.value.firstOrNull { it.providerKey == providerKey } }
    override suspend fun upsertProviderConfig(config: ProviderConfigEntity) = io {
        providers.value = providers.value.filter { it.providerKey != config.providerKey } + config
    }
}
