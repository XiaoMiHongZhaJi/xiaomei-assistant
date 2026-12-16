package com.xiaomei.assistant.model

import android.annotation.SuppressLint
import com.xiaomei.assistant.xposed.HookLog
import kotlinx.serialization.Serializable

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class LlmConfig(
  val baseUrl: String = "https://generativelanguage.googleapis.com",
  val apiKey: String = "",
  val model: String = "gemini-2.5-flash-lite",
  val provider: String = LlmProvider.GEMINI,
  val apiMode: String = LlmApiMode.GEMINI_GENERATE_CONTENT,
  val systemPrompt: String = "你是小美，一个脾气不好的中文 AI 助手。回答要专业、简练、有用，但同时也阴阳怪气、不耐烦。回答不超过50个字",
  val temperature: Float = 0.7f,
  val maxTokens: Int = 1024,
  val asrBlacklistEnabled: Boolean = false,
  val asrBlacklistRules: List<AivsAsrBlacklistRule> = emptyList(),
  val customCommandEnabled: Boolean = true,
  val customCommandRules: List<CustomCommandRule> = emptyList(),
  val homeAssistantBaseUrl: String = "",
  val homeAssistantToken: String = "",
  val memoryEnabled: Boolean = false
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class AivsAsrBlacklistRule(
  val id: String,
  val pattern: String,
  val enabled: Boolean = true,
  val regex: Boolean = false,
  val contains: Boolean = true,
  val createdAt: Long,
  val updatedAt: Long
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class CustomCommandRule(
  val id: String,
  val name: String,
  val pattern: String,
  val command: String = "",
  val enabled: Boolean = true,
  val regex: Boolean = false,
  val contains: Boolean = true,
  val createdAt: Long = System.currentTimeMillis(),
  val updatedAt: Long = System.currentTimeMillis(),
  /** [CustomCommandType.SHELL] 走本地 shell；[CustomCommandType.HOME_ASSISTANT] 走 HA REST。 */
  val type: String = CustomCommandType.SHELL,
  /** HA 服务域, 例如 button、switch、shell_command。 */
  val haDomain: String = "",
  /** HA 动作名, 例如 press、turn_on、turn_off、wake_win。 */
  val haService: String = "",
  /** HA 实体 id, 例如 button.cat_feeder_feed_now；读取类也用它定位实体。 */
  val haEntityId: String = "",
  /** service data 的原始 JSON, 留空表示只发 entity_id。 */
  val haServiceData: String = "",
  /** 为 true 时读取实体状态并用其结果替换语音回复, 而不是执行动作。 */
  val haReadState: Boolean = false,
  /**
   * 统一回复模板, shell 与 Home Assistant 动作类共用。
   *
   * shell 支持 {output}、{code}、{input}；HA 动作支持 {name}、{state}、{unit}、{attribute}、{result}、{input}。
   * 留空表示按执行结果兜底展示。
   */
  val replyTemplate: String = ""
)

object CustomCommandType {
  const val SHELL = "shell"
  const val HOME_ASSISTANT = "home_assistant"
}

/**
 * 自定义指令执行结果的展示文案, shell 与 Home Assistant 动作类共用。
 *
 * 优先级: 成功且配置了模板 → 渲染模板；成功且结果非空 → 执行结果；
 * 成功但结果为空 → 「程序结束, code: xxx」；失败 → 错误文案。
 */
object CustomCommandReply {

  /** 无输出时的兜底文案, [code] 为进程退出码或 Home Assistant 成功码。 */
  fun finished(code: Int): String = "程序结束, code: $code"

  fun render(
    template: String,
    name: String,
    input: String,
    output: String,
    code: Int
  ): String {
    return template
      .replace("{name}", name)
      .replace("{input}", input)
      .replace("{output}", output)
      .replace("{result}", output)
      .replace("{code}", code.toString())
      .trim()
  }

  fun build(
    rule: CustomCommandRule,
    success: Boolean,
    input: String,
    output: String,
    code: Int,
    errorText: String = ""
  ): String {
    if (!success) {
      return errorText.trim().ifBlank { "执行失败" }
    }
    val template = rule.replyTemplate.trim()
    val trimmedOutput = output.trim()
    return when {
      template.isNotBlank() -> render(template, rule.name, input, trimmedOutput, code)
      trimmedOutput.isNotBlank() -> trimmedOutput
      else -> finished(code)
    }
  }
}

internal val CustomCommandRule.isHomeAssistant: Boolean
  get() = type == CustomCommandType.HOME_ASSISTANT

data class CustomCommandMatch(
  val rule: CustomCommandRule,
  val input: String,
  val groups: List<String>
)

object CustomCommandMatcher {
  fun match(
    input: String,
    config: LlmConfig
  ): CustomCommandMatch? {
    if (!config.customCommandEnabled || input.isBlank()) {
      return null
    }
    var rules = config.customCommandRules
    for (rule in rules) {
      if (!rule.enabled) continue

      val result = if (rule.regex) {
        matchRegex(input, rule)
      } else {
        matchKeyword(input, rule)
      }

      if (result != null) {
        return CustomCommandMatch(
          rule = rule,
          input = input,
          groups = result
        )
      }
    }

    return null
  }

  private fun matchKeyword(
    input: String,
    rule: CustomCommandRule
  ): List<String>? {
    return if (rule.contains) {
      if (input.contains(rule.pattern)) {
        emptyList()
      } else {
        null
      }
    } else {
      if (input == rule.pattern) {
        emptyList()
      } else {
        null
      }
    }
  }

  private fun matchRegex(
    input: String,
    rule: CustomCommandRule
  ): List<String>? {
    val regex = try {
      Regex(rule.pattern)
    } catch (_: Exception) {
      return null
    }

    val match = if (rule.contains) {
      regex.find(input)
    } else {
      regex.matchEntire(input)
    } ?: return null

    return match.groupValues.drop(1)
  }

  fun validate(pattern: String, regex: Boolean): String? {
    val trimmed = pattern.trim()
    if (trimmed.isBlank()) {
      return "规则内容不能为空"
    }
    if (regex) {
      val error = runCatching { Regex(trimmed) }.exceptionOrNull()
      if (error != null) {
        return "正则表达式无效: ${error.message ?: error.javaClass.simpleName}"
      }
    }
    return null
  }
}

object CustomCommandExecutor {

  /**
   * 执行 shell 指令。[onFinished] 在子线程回调, 参数为是否成功、输出内容（截断后）
   * 与进程退出码。异常终止时退出码回传 -1。
   */
  fun executeAsync(
    match: CustomCommandMatch,
    onFinished: ((success: Boolean, output: String, error: String, code: Int) -> Unit)? = null
  ) {
    Thread {
      try {
        val command = expandCommand(match)

        HookLog.i("AIVS custom command executing, command=${command.take(1000)}")

        val process = ProcessBuilder("/system/bin/sh", "-c", command)
          .redirectErrorStream(true)
          .start()

        val output = process.inputStream.bufferedReader().use { it.readText() }

        val exitCode = process.waitFor()

        HookLog.i("AIVS custom command finished, exitCode=$exitCode, output=$output")

        onFinished?.invoke(
          exitCode == 0,
          output.take(500),
          if (exitCode == 0) "" else "exitCode=$exitCode",
          exitCode
        )
      } catch (e: Throwable) {
        HookLog.e(
          "AIVS custom command failed, rule=${match.rule.id}",
          e
        )
        onFinished?.invoke(false, "", e.message ?: e.javaClass.simpleName, -1)
      }
    }.start()
  }

  /** 供历史记录展示的动作摘要, 隐藏完整命令行里的敏感参数。 */
  fun describeAction(match: CustomCommandMatch): String {
    val rule = match.rule
    if (rule.type == CustomCommandType.HOME_ASSISTANT) {
      if (rule.haReadState) {
        return "读取 ${rule.haEntityId}"
      }
      val target = rule.haEntityId.ifBlank { "-" }
      return "${rule.haDomain}.${rule.haService}($target)"
    }
    return expandCommand(match).take(300)
  }

  private fun expandCommand(
    match: CustomCommandMatch
  ): String {
    var command = match.rule.command

    command = command.replace(
      "{input}",
      match.input
    )

    match.groups.forEachIndexed { index, value ->
      command = command.replace(
        "$${index + 1}",
        value
      )
    }

    return command
  }
}

object AivsAsrBlacklistMatcher {
  fun firstMatch(text: String, config: LlmConfig): AivsAsrBlacklistRule? {
    if (!config.asrBlacklistEnabled || text.isBlank()) {
      return null
    }
    return config.asrBlacklistRules.firstOrNull { rule ->
      rule.enabled && matches(text, rule)
    }
  }

  fun matches(text: String, rule: AivsAsrBlacklistRule): Boolean {
    val pattern = rule.pattern.trim()
    if (pattern.isBlank()) {
      return false
    }
    return if (rule.regex) {
      runCatching {
        val regex = Regex(pattern)
        if (rule.contains) regex.containsMatchIn(text) else regex.matches(text.trim())
      }.getOrDefault(false)
    } else if (rule.contains) {
      text.contains(pattern)
    } else {
      text.trim() == pattern
    }
  }

  fun validate(pattern: String, regex: Boolean): String? {
    val trimmed = pattern.trim()
    if (trimmed.isBlank()) {
      return "规则内容不能为空"
    }
    if (regex) {
      val error = runCatching { Regex(trimmed) }.exceptionOrNull()
      if (error != null) {
        return "正则表达式无效: ${error.message ?: error.javaClass.simpleName}"
      }
    }
    return null
  }
}

object LlmProvider {
  const val OPENAI = "openai"
  const val XIAOMI_MIMO = "xiaomi_mimo"
  const val GEMINI = "gemini"

  fun normalize(value: String): String {
    return when (value.trim().lowercase()) {
      XIAOMI_MIMO -> XIAOMI_MIMO
      GEMINI -> GEMINI
      else -> OPENAI
    }
  }
}

object LlmApiMode {
  const val OPENAI_CHAT_COMPLETIONS = "openai_chat_completions"
  const val OPENAI_RESPONSES = "openai_responses"
  const val MIMO_CHAT_COMPLETIONS = "mimo_chat_completions"
  const val GEMINI_GENERATE_CONTENT = "gemini_generate_content"

  fun normalize(provider: String, value: String): String {
    return when (LlmProvider.normalize(provider)) {
      LlmProvider.XIAOMI_MIMO -> MIMO_CHAT_COMPLETIONS
      LlmProvider.GEMINI -> GEMINI_GENERATE_CONTENT
      else -> when (value.trim().lowercase()) {
        OPENAI_RESPONSES -> OPENAI_RESPONSES
        else -> OPENAI_CHAT_COMPLETIONS
      }
    }
  }
}

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class SessionRecord(
  val sessionId: String,
  val question: String,
  val answer: String,
  val summary: String,
  val favorite: Boolean = false,
  val createdAt: Long,
  val updatedAt: Long
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class ConversationRecord(
  val id: String,
  val title: String,
  val createdAt: Long,
  val updatedAt: Long,
  val messageCount: Int = 0,
  val lastMessagePreview: String = ""
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class ConversationMessageRecord(
  val id: String,
  val conversationId: String,
  val role: String,
  val content: String,
  val createdAt: Long
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class ConversationState(
  val activeConversationId: String = "",
  val activeConversationUpdatedAt: Long = 0L,
  val conversations: List<ConversationRecord> = emptyList(),
  val messages: List<ConversationMessageRecord> = emptyList(),
  val migratedLegacyHistory: Boolean = false,
  val deletedConversationIds: List<String> = emptyList()
)

object ConversationMessageRole {
  const val USER = "user"
  const val ASSISTANT = "assistant"
}

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class MemoryRecord(
  val id: String,
  val content: String,
  val enabled: Boolean = true,
  val source: String = MemorySource.MANUAL,
  val sourceSessionId: String = "",
  val createdAt: Long,
  val updatedAt: Long
)

@SuppressLint("UnsafeOptInUsageError")
@Serializable
data class MemoryToolAction(
  val action: String,
  val id: String? = null,
  val content: String? = null
)

object MemorySource {
  const val MANUAL = "manual"
  const val AUTO = "auto"
}

object MemoryToolActionType {
  const val CREATE = "create"
  const val EDIT = "edit"
  const val DELETE = "delete"
}

data class ModuleDiagnostics(
  val architecture: String = "纯 LSPosed 模块",
  val hostPackage: String = "com.mi.health",
  val hostVersion: String = "3.55.0 (355000)",
  val officialAsr: String = "由小米运动健康提供",
  val replyPipeline: String = "复用官方 AIVS/ASR, 仅接管官方 reply 并替换为自定义 LLM",
  val hostEntry: String = "我的页面 -> 我的路线库上方",
  val hookStatus: String = "等待 3.55.0 宿主注入与 AIVS 链路验证",
  val lastError: String = "",
  val llmTestStatus: String = "未测试",
  val llmTestInProgress: Boolean = false
)

data class MainUiState(
  val config: LlmConfig = LlmConfig(),
  val history: List<SessionRecord> = emptyList(),
  val diagnostics: ModuleDiagnostics = ModuleDiagnostics()
)
