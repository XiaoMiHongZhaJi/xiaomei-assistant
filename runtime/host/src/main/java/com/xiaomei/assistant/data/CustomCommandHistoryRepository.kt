package com.xiaomei.assistant.data

import android.annotation.SuppressLint
import android.content.Context
import com.xiaomei.assistant.model.CustomCommandType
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

/** 一条自定义指令命中记录。 */
@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class CustomCommandHistoryRecord(
  val id: String = UUID.randomUUID().toString(),
  val ruleId: String = "",
  val ruleName: String = "",
  val ruleType: String = CustomCommandType.SHELL,
  /** 触发的 final ASR 原文。 */
  val input: String = "",
  /** 指令摘要，例如 button.press(button.xxx) 或 shell 命令行。 */
  val action: String = "",
  val success: Boolean = false,
  /** 实际返回或朗读的文本。 */
  val result: String = "",
  val error: String = "",
  val createdAt: Long = System.currentTimeMillis()
)

/**
 * 自定义指令命中历史的本地存储。
 *
 * 与 `assistant-conversations.json` 同一套路：单文件 JSON，落在宿主沙箱的 filesDir。
 *
 * 写入方是 device 进程（语音链路在 `com.mi.health:device` 里执行），读取方是宿主进程的
 * 设置界面，同一 App 沙箱共享文件，因此这里不做进程区分、始终落盘；
 * 读取一律以磁盘为准，避免两个进程各持一份内存快照互相看不见。
 */
@OptIn(ExperimentalSerializationApi::class)
@SuppressLint("UnsafeOptInUsageError")
class CustomCommandHistoryRepository(
  context: Context,
  appScope: CoroutineScope
) {
  private val appContext = context.applicationContext
  private val file = File(appContext.filesDir, HISTORY_FILE)
  private val mutex = Mutex()
  private val _state = MutableStateFlow<List<CustomCommandHistoryRecord>>(emptyList())

  val state: StateFlow<List<CustomCommandHistoryRecord>> = _state.asStateFlow()

  init {
    appScope.launch {
      refresh()
    }
  }

  /** 从磁盘重新加载，供设置界面进入页面时刷新。 */
  suspend fun refresh(): List<CustomCommandHistoryRecord> {
    val loaded = mutex.withLock { readFromDisk() }
    _state.value = loaded
    return loaded
  }

  /** 追加一条记录，超上限时裁掉最旧的。 */
  suspend fun append(record: CustomCommandHistoryRecord) {
    val trimmed = record.copy(
      input = record.input.take(500),
      result = record.result.take(1000),
      error = record.error.take(500)
    )
    mutex.withLock {
      val existing = readFromDisk()
      val updated = (listOf(trimmed) + existing).take(MAX_RECORDS)
      writeToDisk(updated)
      _state.value = updated
    }
  }

  suspend fun records(): List<CustomCommandHistoryRecord> = refresh()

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

  private suspend fun readFromDisk(): List<CustomCommandHistoryRecord> = withContext(Dispatchers.IO) {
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

  private suspend fun writeToDisk(records: List<CustomCommandHistoryRecord>) = withContext(Dispatchers.IO) {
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
    val records: List<CustomCommandHistoryRecord> = emptyList()
  )

  companion object {
    const val HISTORY_FILE = "custom-command-history.json"

    /** 保留最近 200 条，避免文件无限增长。 */
    const val MAX_RECORDS = 200

    private val json = Json {
      ignoreUnknownKeys = true
      prettyPrint = true
      explicitNulls = false
    }
  }
}
