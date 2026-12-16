package com.xiaomei.assistant.data

import android.annotation.SuppressLint
import android.content.Context
import com.xiaomei.assistant.bridge.ModuleSyncServiceClient
import com.xiaomei.assistant.host.HostSettingsNavigation
import com.xiaomei.assistant.model.ConversationMessageRecord
import com.xiaomei.assistant.model.ConversationMessageRole
import com.xiaomei.assistant.model.ConversationRecord
import com.xiaomei.assistant.model.ConversationState
import com.xiaomei.assistant.model.SessionRecord
import com.xiaomei.assistant.runtime.StartupInfo
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@SuppressLint("UnsafeOptInUsageError")
@Serializable
private data class LegacyHistorySnapshot(
  val records: List<SessionRecord> = emptyList()
)

class ConversationRepository(
  context: Context,
  appScope: CoroutineScope
) {
  private val appContext = context.applicationContext
  private val file = File(appContext.filesDir, REMOTE_CONVERSATIONS_FILE)
  private val legacyHistoryFile = File(appContext.filesDir, SessionHistoryRepository.REMOTE_HISTORY_FILE)

  /**
   * 同一进程内的所有仓库实例共享同一份状态与锁。
   *
   * 宿主进程里至少有两个 RuntimeContainer（Hook 侧与设置页侧），它们会指向同一个
   * assistant-conversations.json。若各自持有内存快照，语音链路就会用启动时读到的旧
   * 快照改写文件，把设置页刚新建并切换的会话直接抹掉。这里收敛为进程内唯一实例。
   */
  private val shared = sharedStateFor(appContext)
  private val mutex = shared.mutex
  private val _state = shared.state

  /**
   * 会话只在宿主进程持久化。
   *
   * 模块进程不写 assistant-conversations.json：宿主的 filesDir 才是唯一权威，
   * 模块侧只保留宿主推送过来的内存快照。历史上模块会根据服务绑定时的镜像还原写一份
   * 本地文件，那既是第二份副本，也会在宿主清空后把旧数据顶回去。
   */
  private val persistsToDisk = isInHostProcess()

  val state: StateFlow<ConversationState> = _state.asStateFlow()

  init {
    appScope.launch {
      mutex.withLock {
        if (shared.initialized) {
          return@withLock
        }
        if (persistsToDisk) {
          val initial = readLocalState()
          // 期间可能已有其他实例写入过更新状态，这里只在仍为空时才落值。
          if (!_state.value.hasConversationData()) {
            _state.value = initial
          }
          if (!file.exists() || initial.migratedLegacyHistory) {
            writeLocalState(_state.value)
          }
        } else {
          _state.value = normalizeState(_state.value)
        }
        shared.initialized = true
      }
    }
  }

  suspend fun stateSnapshot(): ConversationState {
    return mutex.withLock { currentLocalStateLocked() }
  }

  suspend fun refreshFromStorage(): ConversationState {
    return mutex.withLock {
      if (!persistsToDisk) return@withLock _state.value
      readLocalState().also { _state.value = it }
    }
  }

  suspend fun ensureActiveConversation(): ConversationRecord {
    val updated = mutateLocal { normalizeState(it) }
    return updated.activeConversation() ?: error("active conversation is unavailable")
  }

  suspend fun createConversation(title: String? = null): ConversationRecord {
    val now = System.currentTimeMillis()
    val record = ConversationRecord(
      id = UUID.randomUUID().toString(),
      title = title?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_CONVERSATION_TITLE,
      createdAt = now,
      updatedAt = now
    )
    val updated = mutateLocal { current ->
      val prepared = normalizeState(current)
      val activeId = prepared.activeConversationId.ifBlank { record.id }
      normalizeState(
        prepared.copy(
          activeConversationId = activeId,
          activeConversationUpdatedAt = if (prepared.activeConversationId.isBlank()) now else prepared.activeConversationUpdatedAt,
          conversations = listOf(record) + prepared.conversations
        )
      )
    }
    if (isInHostProcess()) {
      reportSyncResult(
        ModuleSyncServiceClient.upsertConversation(appContext, record) &&
          if (updated.activeConversationId == record.id) {
            ModuleSyncServiceClient.setActiveConversation(appContext, record.id)
          } else {
            true
          },
        "create_conversation"
      )
    }
    return record
  }

  suspend fun upsertConversation(record: ConversationRecord) {
    if (record.id.isBlank()) return
    val normalized = record.copy(
      title = record.title.trim().ifBlank { DEFAULT_CONVERSATION_TITLE },
      createdAt = record.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
      updatedAt = record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
    )
    mutateLocal { current ->
      normalizeState(
        current.copy(
          conversations = listOf(normalized) + current.conversations.filterNot { it.id == normalized.id }
        )
      )
    }
    if (isInHostProcess()) {
      reportSyncResult(ModuleSyncServiceClient.upsertConversation(appContext, normalized), "upsert_conversation")
    }
  }

  suspend fun renameConversation(conversationId: String, title: String) {
    val normalizedTitle = title.trim()
    if (conversationId.isBlank() || normalizedTitle.isBlank()) return
    var updatedRecord: ConversationRecord? = null
    mutateLocal { current ->
      normalizeState(
        current.copy(
          conversations = current.conversations.map { conversation ->
            if (conversation.id == conversationId) {
              conversation.copy(title = normalizedTitle, updatedAt = System.currentTimeMillis()).also {
                updatedRecord = it
              }
            } else {
              conversation
            }
          }
        )
      )
    }
    val record = updatedRecord ?: return
    if (isInHostProcess()) {
      reportSyncResult(ModuleSyncServiceClient.upsertConversation(appContext, record), "rename_conversation")
    }
  }

  suspend fun setActiveConversation(conversationId: String) {
    if (conversationId.isBlank()) return
    val now = System.currentTimeMillis()
    mutateLocal { current ->
      if (current.conversations.none { it.id == conversationId }) {
        normalizeState(current)
      } else {
        normalizeState(
          current.copy(
            activeConversationId = conversationId,
            activeConversationUpdatedAt = now
          )
        )
      }
    }
    if (isInHostProcess()) {
      reportSyncResult(ModuleSyncServiceClient.setActiveConversation(appContext, conversationId), "set_active_conversation")
    }
  }

  suspend fun deleteConversation(conversationId: String) {
    if (conversationId.isBlank()) return
    val now = System.currentTimeMillis()
    mutateLocal { current ->
      val conversations = current.conversations.filterNot { it.id == conversationId }
      val messages = current.messages.filterNot { it.conversationId == conversationId }
      val nextActive = if (current.activeConversationId == conversationId) {
        conversations.maxByOrNull { it.updatedAt }?.id.orEmpty()
      } else {
        current.activeConversationId
      }
      normalizeState(
        current.copy(
          activeConversationId = nextActive,
          activeConversationUpdatedAt = if (current.activeConversationId == conversationId) now else current.activeConversationUpdatedAt,
          conversations = conversations,
          messages = messages,
          deletedConversationIds = (current.deletedConversationIds + conversationId).distinct()
        )
      )
    }
    if (isInHostProcess()) {
      reportSyncResult(ModuleSyncServiceClient.deleteConversation(appContext, conversationId), "delete_conversation")
    }
  }

  suspend fun clearMessages(conversationId: String) {
    if (conversationId.isBlank()) return
    var updatedRecord: ConversationRecord? = null
    mutateLocal { current ->
      val now = System.currentTimeMillis()
      normalizeState(
        current.copy(
          messages = current.messages.filterNot { it.conversationId == conversationId },
          conversations = current.conversations.map { conversation ->
            if (conversation.id == conversationId) {
              conversation.copy(updatedAt = now, messageCount = 0, lastMessagePreview = "").also {
                updatedRecord = it
              }
            } else {
              conversation
            }
          }
        )
      )
    }
    if (isInHostProcess()) {
      reportSyncResult(
        ModuleSyncServiceClient.clearConversationMessages(appContext, conversationId) &&
          (updatedRecord?.let { ModuleSyncServiceClient.upsertConversation(appContext, it) } ?: true),
        "clear_conversation_messages"
      )
    }
  }

  /**
   * 以下 applyHostPushedXxx 供模块进程接收宿主推送使用：只更新内存快照，
   * 不写磁盘、也不回推宿主，避免模块侧再次产生副本。
   */
  suspend fun applyHostPushedActiveConversation(conversationId: String) {
    if (conversationId.isBlank()) return
    mutateMemoryOnly { current ->
      if (current.conversations.none { it.id == conversationId }) {
        normalizeState(current)
      } else {
        normalizeState(
          current.copy(
            activeConversationId = conversationId,
            activeConversationUpdatedAt = System.currentTimeMillis()
          )
        )
      }
    }
  }

  suspend fun applyHostPushedConversation(record: ConversationRecord) {
    if (record.id.isBlank()) return
    val normalized = record.copy(
      title = record.title.trim().ifBlank { DEFAULT_CONVERSATION_TITLE },
      createdAt = record.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
      updatedAt = record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
    )
    mutateMemoryOnly { current ->
      normalizeState(
        current.copy(
          conversations = listOf(normalized) + current.conversations.filterNot { it.id == normalized.id }
        )
      )
    }
  }

  suspend fun applyHostPushedMessages(messages: List<ConversationMessageRecord>) {
    val normalizedMessages = normalizeIncomingMessages(messages)
    if (normalizedMessages.isEmpty()) return
    mutateMemoryOnly { current -> applyMessages(normalizeState(current), normalizedMessages) }
  }

  suspend fun applyHostPushedDeletedConversation(conversationId: String) {
    if (conversationId.isBlank()) return
    mutateMemoryOnly { current ->
      val conversations = current.conversations.filterNot { it.id == conversationId }
      val messages = current.messages.filterNot { it.conversationId == conversationId }
      val nextActive = if (current.activeConversationId == conversationId) {
        conversations.maxByOrNull { it.updatedAt }?.id.orEmpty()
      } else {
        current.activeConversationId
      }
      normalizeState(
        current.copy(
          activeConversationId = nextActive,
          conversations = conversations,
          messages = messages,
          deletedConversationIds = (current.deletedConversationIds + conversationId).distinct()
        )
      )
    }
  }

  suspend fun applyHostPushedClearedMessages(conversationId: String) {
    if (conversationId.isBlank()) return
    mutateMemoryOnly { current ->
      val now = System.currentTimeMillis()
      normalizeState(
        current.copy(
          messages = current.messages.filterNot { it.conversationId == conversationId },
          conversations = current.conversations.map { conversation ->
            if (conversation.id == conversationId) {
              conversation.copy(updatedAt = now, messageCount = 0, lastMessagePreview = "")
            } else {
              conversation
            }
          }
        )
      )
    }
  }

  private fun normalizeIncomingMessages(messages: List<ConversationMessageRecord>): List<ConversationMessageRecord> {
    return messages.mapNotNull { message ->
      val content = message.content.trim()
      val role = normalizeRole(message.role) ?: return@mapNotNull null
      val conversationId = message.conversationId.trim()
      if (conversationId.isBlank() || content.isBlank()) return@mapNotNull null
      message.copy(
        conversationId = conversationId,
        role = role,
        content = content,
        createdAt = message.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
      )
    }
  }

  private suspend fun mutateMemoryOnly(transform: (ConversationState) -> ConversationState): ConversationState {
    return mutex.withLock {
      val updated = normalizeState(transform(currentLocalStateLocked()))
      _state.value = updated
      updated
    }
  }

  suspend fun recentMessages(limit: Int): List<ConversationMessageRecord> {    val snapshot = stateSnapshot()
    val activeId = snapshot.activeConversationId
    if (activeId.isBlank()) return emptyList()
    return snapshot.messages
      .filter { it.conversationId == activeId && it.content.isNotBlank() }
      .sortedBy { it.createdAt }
      .takeLast(limit.coerceAtLeast(0))
  }

  suspend fun appendExchange(question: String, answer: String): ConversationRecord {
    val normalizedQuestion = question.trim()
    val normalizedAnswer = answer.trim()
    require(normalizedQuestion.isNotBlank()) { "question is blank" }
    require(normalizedAnswer.isNotBlank()) { "answer is blank" }

    lateinit var appendedMessages: List<ConversationMessageRecord>
    lateinit var activeConversation: ConversationRecord
    val now = System.currentTimeMillis()
    val updated = mutateLocal { current ->
      val prepared = normalizeState(current)
      activeConversation = prepared.activeConversation() ?: createDefaultConversation(now)
      appendedMessages = listOf(
        ConversationMessageRecord(
          id = UUID.randomUUID().toString(),
          conversationId = activeConversation.id,
          role = ConversationMessageRole.USER,
          content = normalizedQuestion,
          createdAt = now
        ),
        ConversationMessageRecord(
          id = UUID.randomUUID().toString(),
          conversationId = activeConversation.id,
          role = ConversationMessageRole.ASSISTANT,
          content = normalizedAnswer,
          createdAt = now + 1
        )
      )
      applyMessages(prepared, appendedMessages)
    }
    activeConversation = updated.conversations.first { it.id == activeConversation.id }

    if (isInHostProcess()) {
      reportSyncResult(
        ModuleSyncServiceClient.appendConversationMessages(appContext, appendedMessages) &&
          ModuleSyncServiceClient.setActiveConversation(appContext, activeConversation.id),
        "append_conversation_messages"
      )
    }
    return activeConversation
  }

  suspend fun appendMessages(messages: List<ConversationMessageRecord>) {
    val normalizedMessages = normalizeIncomingMessages(messages)
    if (normalizedMessages.isEmpty()) return
    mutateLocal { current -> applyMessages(normalizeState(current), normalizedMessages) }
    if (isInHostProcess()) {
      reportSyncResult(ModuleSyncServiceClient.appendConversationMessages(appContext, normalizedMessages), "append_conversation_messages")
    }
  }

  private suspend fun mutateLocal(transform: (ConversationState) -> ConversationState): ConversationState {
    return mutex.withLock {
      val base = currentLocalStateLocked()
      val updated = normalizeState(transform(base))
      if (persistsToDisk) {
        writeLocalState(updated)
      }
      _state.value = updated
      updated
    }
  }

  private suspend fun currentLocalStateLocked(): ConversationState {
    if (_state.value.conversations.isEmpty() && persistsToDisk && file.exists()) {
      _state.value = readLocalState()
    } else if (_state.value.conversations.isEmpty()) {
      _state.value = normalizeState(_state.value)
    }
    return _state.value
  }

  private suspend fun readLocalState(): ConversationState = withContext(Dispatchers.IO) {
    val stored = if (file.exists()) {
      decodeState(file.readText())
    } else {
      ConversationState()
    }
    val migrated = if (!stored.migratedLegacyHistory) {
      migrateLegacyHistory(stored)
    } else {
      stored
    }
    normalizeState(migrated)
  }

  private suspend fun writeLocalState(state: ConversationState) {
    withContext(Dispatchers.IO) {
      file.parentFile?.takeIf { !it.exists() }?.mkdirs()
      file.writeText(encodeState(state))
    }
  }

  private fun migrateLegacyHistory(state: ConversationState): ConversationState {
    if (state.deletedConversationIds.contains(LEGACY_IMPORT_CONVERSATION_ID)) {
      return state.copy(migratedLegacyHistory = true)
    }
    if (!legacyHistoryFile.exists()) {
      return state.copy(migratedLegacyHistory = true)
    }
    val legacyRecords = runCatching {
      json.decodeFromString(LegacyHistorySnapshot.serializer(), legacyHistoryFile.readText()).records
        .sortedBy { it.createdAt }
    }.getOrDefault(emptyList())
    if (legacyRecords.isEmpty()) {
      return state.copy(migratedLegacyHistory = true)
    }
    val now = System.currentTimeMillis()
    val conversationId = LEGACY_IMPORT_CONVERSATION_ID
    val importedMessages = legacyRecords.flatMap { record ->
      listOf(
        ConversationMessageRecord(
          id = "${record.sessionId}-user",
          conversationId = conversationId,
          role = ConversationMessageRole.USER,
          content = record.question,
          createdAt = record.createdAt
        ),
        ConversationMessageRecord(
          id = "${record.sessionId}-assistant",
          conversationId = conversationId,
          role = ConversationMessageRole.ASSISTANT,
          content = record.answer,
          createdAt = record.createdAt + 1
        )
      )
    }.filter { it.content.isNotBlank() }
    val latest = legacyRecords.maxOfOrNull { it.updatedAt } ?: now
    val importedConversation = ConversationRecord(
      id = conversationId,
      title = "历史导入",
      createdAt = legacyRecords.minOfOrNull { it.createdAt } ?: now,
      updatedAt = latest,
      messageCount = importedMessages.size,
      lastMessagePreview = importedMessages.maxByOrNull { it.createdAt }?.content.orEmpty().preview()
    )
    return state.copy(
      activeConversationId = state.activeConversationId.ifBlank { conversationId },
      activeConversationUpdatedAt = state.activeConversationUpdatedAt.takeIf { it > 0L } ?: latest,
      conversations = listOf(importedConversation) + state.conversations.filterNot { it.id == conversationId },
      messages = importedMessages + state.messages.filterNot { it.conversationId == conversationId },
      migratedLegacyHistory = true
    )
  }

  private fun applyMessages(
    state: ConversationState,
    appendedMessages: List<ConversationMessageRecord>
  ): ConversationState {
    val existingIds = state.messages.mapTo(HashSet()) { it.id }
    val mergedMessages = (state.messages + appendedMessages.filter { existingIds.add(it.id) })
      .sortedBy { it.createdAt }
      .takeLast(MAX_MESSAGES)
    val touchedConversationIds = appendedMessages.mapTo(HashSet()) { it.conversationId }
    val existingConversations = state.conversations.associateBy { it.id }
    val updatedConversations = (state.conversations + touchedConversationIds.mapNotNull { conversationId ->
      if (existingConversations.containsKey(conversationId)) return@mapNotNull null
      val firstMessage = appendedMessages.firstOrNull { it.conversationId == conversationId }
      ConversationRecord(
        id = conversationId,
        title = DEFAULT_CONVERSATION_TITLE,
        createdAt = firstMessage?.createdAt ?: System.currentTimeMillis(),
        updatedAt = firstMessage?.createdAt ?: System.currentTimeMillis()
      )
    }).distinctBy { it.id }.map { conversation ->
      if (!touchedConversationIds.contains(conversation.id)) return@map conversation
      val messages = mergedMessages.filter { it.conversationId == conversation.id }
      conversation.copy(
        title = conversation.title.ifBlank { DEFAULT_CONVERSATION_TITLE },
        updatedAt = messages.maxOfOrNull { it.createdAt } ?: conversation.updatedAt,
        messageCount = messages.size,
        lastMessagePreview = messages.maxByOrNull { it.createdAt }?.content.orEmpty().preview()
      )
    }
    val activeId = state.activeConversationId.ifBlank { appendedMessages.firstOrNull()?.conversationId.orEmpty() }
    return state.copy(
      activeConversationId = activeId,
      conversations = updatedConversations,
      messages = mergedMessages
    )
  }

  private fun normalizeState(raw: ConversationState): ConversationState {
    val deletedIds = raw.deletedConversationIds
      .map { it.trim() }
      .filter { it.isNotBlank() }
      .distinct()
      .take(MAX_DELETED_CONVERSATIONS)
    val deletedIdSet = deletedIds.toHashSet()
    val normalizedMessages = raw.messages
      .mapNotNull { message ->
        val role = normalizeRole(message.role) ?: return@mapNotNull null
        val content = message.content.trim()
        val conversationId = message.conversationId.trim()
        if (conversationId.isBlank() || content.isBlank()) return@mapNotNull null
        if (deletedIdSet.contains(conversationId)) return@mapNotNull null
        message.copy(conversationId = conversationId, role = role, content = content)
      }
      .distinctBy { it.id }
      .sortedBy { it.createdAt }
      .takeLast(MAX_MESSAGES)

    val messageConversationIds = normalizedMessages.mapTo(HashSet()) { it.conversationId }
    val conversationIds = raw.conversations
      .filterNot { deletedIdSet.contains(it.id) }
      .mapTo(HashSet()) { it.id }
    val generatedConversations = messageConversationIds
      .filterNot { conversationIds.contains(it) }
      .map { conversationId ->
        val messages = normalizedMessages.filter { it.conversationId == conversationId }
        createConversationFromMessages(conversationId, messages)
      }

    var conversations = (raw.conversations.filterNot { deletedIdSet.contains(it.id) } + generatedConversations)
      .filter { it.id.isNotBlank() }
      .distinctBy { it.id }
      .map { conversation ->
        val messages = normalizedMessages.filter { it.conversationId == conversation.id }
        if (messages.isEmpty()) {
          conversation.copy(
            title = conversation.title.ifBlank { DEFAULT_CONVERSATION_TITLE },
            messageCount = 0,
            lastMessagePreview = conversation.lastMessagePreview.preview()
          )
        } else {
          conversation.copy(
            title = conversation.title.ifBlank { DEFAULT_CONVERSATION_TITLE },
            updatedAt = maxOf(conversation.updatedAt, messages.maxOf { it.createdAt }),
            messageCount = messages.size,
            lastMessagePreview = messages.maxBy { it.createdAt }.content.preview()
          )
        }
      }
      .sortedByDescending { it.updatedAt }
      .take(MAX_CONVERSATIONS)

    if (conversations.isEmpty()) {
      conversations = listOf(createDefaultConversation(System.currentTimeMillis()))
    }
    val activeId = raw.activeConversationId.takeIf { candidate -> conversations.any { it.id == candidate } }
      ?: conversations.maxBy { it.updatedAt }.id
    val activeUpdatedAt = raw.activeConversationUpdatedAt.takeIf { it > 0L }
      ?: conversations.firstOrNull { it.id == activeId }?.updatedAt
      ?: System.currentTimeMillis()
    return raw.copy(
      activeConversationId = activeId,
      activeConversationUpdatedAt = activeUpdatedAt,
      conversations = conversations,
      messages = normalizedMessages,
      deletedConversationIds = deletedIds
    )
  }

  private fun createConversationFromMessages(
    conversationId: String,
    messages: List<ConversationMessageRecord>
  ): ConversationRecord {
    val now = System.currentTimeMillis()
    return ConversationRecord(
      id = conversationId,
      title = DEFAULT_CONVERSATION_TITLE,
      createdAt = messages.minOfOrNull { it.createdAt } ?: now,
      updatedAt = messages.maxOfOrNull { it.createdAt } ?: now,
      messageCount = messages.size,
      lastMessagePreview = messages.maxByOrNull { it.createdAt }?.content.orEmpty().preview()
    )
  }

  private fun createDefaultConversation(now: Long): ConversationRecord {
    return ConversationRecord(
      id = UUID.randomUUID().toString(),
      title = DEFAULT_CONVERSATION_TITLE,
      createdAt = now,
      updatedAt = now
    )
  }

  private fun ConversationState.activeConversation(): ConversationRecord? {
    return conversations.firstOrNull { it.id == activeConversationId }
  }

  private fun ConversationState.hasConversationData(): Boolean {
    return conversations.isNotEmpty() || messages.isNotEmpty()
  }

  private fun normalizeRole(role: String): String? {
    return when (role.trim().lowercase()) {
      ConversationMessageRole.USER -> ConversationMessageRole.USER
      ConversationMessageRole.ASSISTANT -> ConversationMessageRole.ASSISTANT
      else -> null
    }
  }

  private fun isInHostProcess(): Boolean {
    return resolveInHostProcess(appContext)
  }

  /**
   * 判定当前是否跑在宿主进程。
   *
   * 不能只依赖 StartupInfo 的静态标记：Hook 宿主与模块 App 各有一份类，模块进程拿到的
   * 那份可能被误判成宿主，从而写成第二份会话文件。这里以真实进程名为准，静态标记兜底。
   */
  private fun resolveInHostProcess(context: Context): Boolean {
    val processName = currentProcessName()
    val hostPackage = HostSettingsNavigation.hostPackageName
    if (!processName.isNullOrBlank()) {
      return processName == hostPackage || processName.startsWith("$hostPackage:")
    }
    val packageName = runCatching { context.packageName }.getOrNull()
    val modulePackage = HostSettingsNavigation.modulePackageName
    if (!packageName.isNullOrBlank()) {
      return packageName != modulePackage
    }
    return runCatching { StartupInfo.isInHostProcess() }.getOrDefault(false)
  }

  /** 宿主与模块的进程名都是真实包名，据此判断代码跑在谁的沙箱里。 */
  private fun currentProcessName(): String? {
    return runCatching {
      val clazz = Class.forName("android.app.ActivityThread")
      val activityThread = clazz.getMethod("currentActivityThread").invoke(null)
      val application = clazz.getMethod("getApplication").invoke(activityThread)
      (application as? Context)?.packageName
    }.getOrNull()
      ?: runCatching {
        val clazz = Class.forName("android.app.Application")
        clazz.getMethod("getProcessName").invoke(null) as? String
      }.getOrNull()
  }

  private fun reportSyncResult(success: Boolean, action: String) {
    if (!success) {
      StartupInfo.log("Module conversation sync best-effort failed action=$action")
    }
  }

  companion object {
    const val REMOTE_CONVERSATIONS_FILE = "assistant-conversations.json"
    const val LEGACY_IMPORT_CONVERSATION_ID = "__legacy_history_import__"
    private const val DEFAULT_CONVERSATION_TITLE = "默认会话"
    private const val MAX_CONVERSATIONS = 80
    private const val MAX_MESSAGES = 800
    private const val MAX_DELETED_CONVERSATIONS = 200

    /** 进程内共享的状态容器：状态、锁与初始化标记必须一起共享，否则会出现两份快照互相覆盖。 */
    private class SharedState {
      val state = MutableStateFlow(ConversationState())
      val mutex = Mutex()

      @Volatile
      var initialized = false
    }

    private val sharedStates =
      java.util.concurrent.ConcurrentHashMap<String, SharedState>()

    private fun sharedStateFor(context: Context): SharedState {
      return sharedStates.computeIfAbsent(context.packageName) { SharedState() }
    }

    private val json = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
      prettyPrint = true
    }

    private fun encodeState(state: ConversationState): String {
      return json.encodeToString(ConversationState.serializer(), state)
    }

    private fun decodeState(snapshotJson: String): ConversationState {
      return runCatching {
        json.decodeFromString(ConversationState.serializer(), snapshotJson)
      }.getOrDefault(ConversationState())
    }

    private fun String.preview(maxLength: Int = 80): String {
      val normalized = replace('\n', ' ').trim()
      return if (normalized.length <= maxLength) normalized else normalized.take(maxLength - 3) + "..."
    }
  }
}
