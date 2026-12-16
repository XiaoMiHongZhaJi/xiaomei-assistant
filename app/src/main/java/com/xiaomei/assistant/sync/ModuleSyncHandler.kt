package com.xiaomei.assistant.sync

import android.content.Context
import android.util.Log
import com.xiaomei.assistant.XiaoMeiApplication
import com.xiaomei.assistant.bridge.ConversationIdPayload
import com.xiaomei.assistant.bridge.ConversationMessagesPayload
import com.xiaomei.assistant.bridge.LlmConfigPayload
import com.xiaomei.assistant.bridge.MemoryToolActionsPayload
import com.xiaomei.assistant.bridge.ModuleSyncContract
import com.xiaomei.assistant.bridge.ModuleRemoteStoreBridge
import com.xiaomei.assistant.model.ConversationRecord
import com.xiaomei.assistant.model.LlmConfig
import com.xiaomei.assistant.model.MemoryRecord
import com.xiaomei.assistant.model.SessionRecord
import com.xiaomei.assistant.runtime.RuntimeContainer
import com.xiaomei.assistant.status.AivsDebugSnapshot
import com.xiaomei.assistant.status.AivsDebugSnapshotStore
import com.xiaomei.assistant.status.ModuleProcessStatus
import com.xiaomei.assistant.status.ModuleRuntimeStatusStore
import kotlinx.serialization.json.Json

internal object ModuleSyncHandler {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  suspend fun handle(context: Context, action: String, payload: String) {
    val appContext = context.applicationContext ?: context
    Log.i("XiaoMeiHook", "ModuleSyncHandler received action=$action payloadBytes=${payload.length}")
    when (action) {
      ModuleSyncContract.actionSyncRuntimeProcessStatus -> {
        val status = json.decodeFromString(ModuleProcessStatus.serializer(), payload)
        // 宿主是唯一权威：模块只刷新内存快照，不落盘，避免模块侧出现第二份副本。
        ModuleRuntimeStatusStore.applyProcessStatus(appContext, status.hostPackage, status)
        Log.i("XiaoMeiHook", "ModuleSyncHandler applied runtime status in memory process=${status.processName}")
      }

      ModuleSyncContract.actionSyncAivsDebugSnapshot -> {
        val snapshot = json.decodeFromString(AivsDebugSnapshot.serializer(), payload)
        AivsDebugSnapshotStore.write(appContext, snapshot)
        Log.i(
          "XiaoMeiHook",
          "ModuleSyncHandler applied AIVS snapshot in memory did=${snapshot.did} " +
            "session=${snapshot.sessionId} event=${snapshot.lastEvent} hook=${snapshot.lastHookPoint}"
        )
      }

      ModuleSyncContract.actionUpsertSessionRecord -> {
        val record = json.decodeFromString(SessionRecord.serializer(), payload)
        runtimeContainer(appContext).historyRepository.upsert(record)
      }

      ModuleSyncContract.actionUpsertMemoryRecord -> {
        val record = json.decodeFromString(MemoryRecord.serializer(), payload)
        val runtime = runtimeContainer(appContext)
        if (isMemoryMaintenanceEnabled(runtime)) {
          runtime.memoryRepository.upsert(record)
        } else {
          Log.i("XiaoMeiHook", "ModuleSyncHandler skipped memory record because memory maintenance is disabled")
        }
      }

      ModuleSyncContract.actionApplyMemoryToolActions -> {
        val actions = json.decodeFromString(MemoryToolActionsPayload.serializer(), payload)
        val runtime = runtimeContainer(appContext)
        if (isMemoryMaintenanceEnabled(runtime)) {
          runtime.memoryRepository.applyToolActions(actions.actions, actions.sourceSessionId)
        } else {
          Log.i("XiaoMeiHook", "ModuleSyncHandler skipped memory tool actions because memory maintenance is disabled")
        }
      }

      ModuleSyncContract.actionSaveLlmConfig -> {
        val config = decodeLlmConfigPayload(payload)
        // 宿主是唯一权威：模块只更新只读内存快照，并把这份值写进框架镜像作为跨进程恢复备份，
        // 不写本地磁盘，避免模块侧出现第二份可被误判为权威的副本。
        runtimeContainer(appContext).configRepository.applyHostPushedConfig(config)
        val mirrored = ModuleRemoteStoreBridge.writeLlmConfig(config)
        Log.i(
          "XiaoMeiHook",
          "ModuleSyncHandler applied host-pushed config provider=${config.provider} mirror=$mirrored"
        )
      }

      ModuleSyncContract.actionSetActiveConversation -> {
        val data = json.decodeFromString(ConversationIdPayload.serializer(), payload)
        runtimeContainer(appContext).conversationRepository.applyHostPushedActiveConversation(data.conversationId)
      }

      ModuleSyncContract.actionUpsertConversation -> {
        val conversation = json.decodeFromString(ConversationRecord.serializer(), payload)
        runtimeContainer(appContext).conversationRepository.applyHostPushedConversation(conversation)
      }

      ModuleSyncContract.actionAppendConversationMessages -> {
        val data = json.decodeFromString(ConversationMessagesPayload.serializer(), payload)
        runtimeContainer(appContext).conversationRepository.applyHostPushedMessages(data.messages)
      }

      ModuleSyncContract.actionDeleteConversation -> {
        val data = json.decodeFromString(ConversationIdPayload.serializer(), payload)
        runtimeContainer(appContext).conversationRepository.applyHostPushedDeletedConversation(data.conversationId)
      }

      ModuleSyncContract.actionClearConversationMessages -> {
        val data = json.decodeFromString(ConversationIdPayload.serializer(), payload)
        runtimeContainer(appContext).conversationRepository.applyHostPushedClearedMessages(data.conversationId)
      }

      else -> Log.w("XiaoMeiHook", "Unknown module sync action=$action")
    }
  }

  private fun runtimeContainer(context: Context): RuntimeContainer {
    return (context.applicationContext as? XiaoMeiApplication)?.container ?: RuntimeContainer(context)
  }

  /** 兼容旧版对端直接发送裸配置的格式。 */
  private fun decodeLlmConfigPayload(payload: String): LlmConfig {
    return runCatching {
      json.decodeFromString(LlmConfigPayload.serializer(), payload).config
    }.getOrElse {
      json.decodeFromString(LlmConfig.serializer(), payload)
    }
  }

  private suspend fun isMemoryMaintenanceEnabled(runtime: RuntimeContainer): Boolean {
    return runCatching { runtime.configRepository.snapshot().memoryEnabled }.getOrDefault(false)
  }
}
