package com.xiaomei.assistant.data

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * 一条“走了官方”的语音对话记录。
 *
 * 覆盖两类场景：
 * - 命中 ASR 黑名单（接管规则）后放行官方 reply；
 * - 未命中任何规则，但 LLM 超时/异常/空答案等原因回退到官方 reply。
 */
@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class OfficialReplyHistoryRecord(
  val id: String = UUID.randomUUID().toString(),
  /** 触发本轮的 final ASR 原文。 */
  val question: String = "",
  /** 官方下发的回复文本（从指令摘要中提取，提取不到时保留摘要）。 */
  val reply: String = "",
  /** 走官方的原因，例如 asr_blacklist / llm_timeout_before_reply。 */
  val reason: String = "",
  /** 命中的接管规则描述；未命中规则时为空。 */
  val matchedRule: String = "",
  val did: String = "",
  val sessionId: Int = -1,
  val createdAt: Long = System.currentTimeMillis()
)

/**
 * 官方回复历史的本地存储。
 *
 * 与 [CustomCommandHistoryRepository] 相同的单文件 JSON 方案：device 进程写入、
 * 宿主进程设置界面读取，同一 App 沙箱共享 filesDir，因此始终以磁盘为准。
 */
@OptIn(ExperimentalSerializationApi::class)
@SuppressLint("UnsafeOptInUsageError")
class OfficialReplyHistoryRepository(
  context: Context,
  appScope: CoroutineScope
) {
  private val appContext = context.applicationContext
  private val file = File(appContext.filesDir, HISTORY_FILE)
  private val mutex = Mutex()
  private val _state = MutableStateFlow<List<OfficialReplyHistoryRecord>>(emptyList())

  val state: StateFlow<List<OfficialReplyHistoryRecord>> = _state.asStateFlow()

  init {
    appScope.launch {
      refresh()
    }
  }

  suspend fun refresh(): List<OfficialReplyHistoryRecord> {
    val loaded = mutex.withLock { readFromDisk() }
    _state.value = loaded
    return loaded
  }

  suspend fun append(record: OfficialReplyHistoryRecord) {
    val trimmed = record.copy(
      question = record.question.take(500),
      reply = record.reply.take(1000),
      reason = record.reason.take(120),
      matchedRule = record.matchedRule.take(240)
    )
    mutex.withLock {
      val existing = readFromDisk()
      val updated = (listOf(trimmed) + existing).take(MAX_RECORDS)
      writeToDisk(updated)
      _state.value = updated
    }
  }

  suspend fun records(): List<OfficialReplyHistoryRecord> = refresh()

  suspend fun clear() {
    mutex.withLock {
      writeToDisk(emptyList())
      _state.value = emptyList()
    }
  }

  suspend fun delete(recordId: String) {
    mutex.withLock {
      val updated = readFromDisk().filterNot { it.id == recordId }
      writeToDisk(updated)
      _state.value = updated
    }
  }

  private suspend fun readFromDisk(): List<OfficialReplyHistoryRecord> = withContext(Dispatchers.IO) {
    runCatching {
      if (!file.exists()) {
        return@runCatching emptyList()
      }
      val raw = file.readText()
      if (raw.isBlank()) {
        return@runCatching emptyList()
      }
      json.decodeFromString(HistoryFile.serializer(), raw).records
    }.getOrDefault(emptyList())
  }

  private suspend fun writeToDisk(records: List<OfficialReplyHistoryRecord>) = withContext(Dispatchers.IO) {
    runCatching {
      file.writeText(
        json.encodeToString(
          HistoryFile.serializer(),
          HistoryFile(updatedAt = System.currentTimeMillis(), records = records)
        )
      )
    }
  }

  @Serializable
  private data class HistoryFile(
    val updatedAt: Long = 0L,
    val records: List<OfficialReplyHistoryRecord> = emptyList()
  )

  companion object {
    const val HISTORY_FILE = "official-reply-history.json"

    /** 保留最近 200 条，避免文件无限增长。 */
    const val MAX_RECORDS = 200

    private val json = Json {
      ignoreUnknownKeys = true
      prettyPrint = true
      explicitNulls = false
    }
  }
}
