package com.xiaomei.assistant.settings

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.xiaomei.assistant.R
import com.xiaomei.assistant.host.HostSettingsNavigation
import com.xiaomei.assistant.data.CustomCommandHistoryRecord
import com.xiaomei.assistant.data.OfficialReplyHistoryRecord
import com.xiaomei.assistant.homeassistant.HaClient
import com.xiaomei.assistant.homeassistant.HaEntity
import com.xiaomei.assistant.model.AivsAsrBlacklistMatcher
import com.xiaomei.assistant.model.AivsAsrBlacklistRule
import com.xiaomei.assistant.model.CustomCommandMatcher
import com.xiaomei.assistant.model.CustomCommandRule
import com.xiaomei.assistant.model.CustomCommandType
import com.xiaomei.assistant.model.ConversationMessageRecord
import com.xiaomei.assistant.model.ConversationMessageRole
import com.xiaomei.assistant.model.ConversationRecord
import com.xiaomei.assistant.model.ConversationState
import com.xiaomei.assistant.model.LlmConfig
import com.xiaomei.assistant.model.MemoryRecord
import com.xiaomei.assistant.model.MemorySource
import com.xiaomei.assistant.model.MemoryToolAction
import com.xiaomei.assistant.model.MemoryToolActionType
import com.xiaomei.assistant.runtime.RuntimeContainer
import com.xiaomei.assistant.settings.dsl.DescriptionItem
import com.xiaomei.assistant.settings.dsl.HeaderItem
import com.xiaomei.assistant.settings.dsl.SettingsListAdapter
import com.xiaomei.assistant.settings.dsl.SettingsListItem
import com.xiaomei.assistant.settings.dsl.SpacerItem
import com.xiaomei.assistant.settings.dsl.TextListItem
import com.xiaomei.assistant.settings.dsl.createSettingsRecyclerView
import com.xiaomei.assistant.status.AivsDebugSnapshot
import com.xiaomei.assistant.status.AivsDebugSnapshotStore
import com.xiaomei.assistant.status.ModuleProcessStatus
import com.xiaomei.assistant.status.ModuleRuntimeStatusStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.UUID

internal class EmbeddedSettingsViewController(
  private val context: Context,
  private val moduleContext: Context,
  private val hostActivity: Activity,
  extras: Bundle?,
  private val dismissHost: () -> Unit
) {
  val rootView: FrameLayout = FrameLayout(context)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val runtime = RuntimeContainer(hostActivity)
  private val diagnosticsContext = hostActivity.applicationContext ?: hostActivity
  private val container = FrameLayout(context)
  private val topBar = FrameLayout(context)
  private val titleView = TextView(context)
  private lateinit var titleLayoutParams: FrameLayout.LayoutParams
  private val backButton = TextView(context)
  private val topActionButton = ImageView(context)
  private val stack = ArrayList<Page>()
  private var latestLlmConfig = LlmConfig()

  init {
    buildRootView()
    backButton.setOnClickListener {
      if (!popBackStack()) dismissHost()
    }
    val entrySource = extras?.getString(HostSettingsNavigation.extraEntrySource) ?: HostSettingsNavigation.sourceHostHook
    when (extras?.getString(HostSettingsNavigation.extraEntryTarget)) {
      HostSettingsNavigation.targetLlmConfig -> showLlmConfigPage(entrySource, replace = true)
      HostSettingsNavigation.targetAivsRules -> showAivsRulesPage(replace = true)
      HostSettingsNavigation.targetCustomCommand -> showCustomCommandPage(replace = true)
      HostSettingsNavigation.targetRuntimeStatus -> showStatusPage(HostSettingsNavigation.targetRuntimeStatus, replace = true)
      HostSettingsNavigation.targetAivsStatus -> showStatusPage(HostSettingsNavigation.targetAivsStatus, replace = true)
      HostSettingsNavigation.targetSessionHistory -> showHistoryPage(replace = true)
      HostSettingsNavigation.targetTroubleshoot -> showTroubleshootPage(replace = true)
      else -> showMainPage(entrySource, replace = true)
    }
  }

  fun destroy() {
    scope.cancel()
  }

  fun popBackStack(): Boolean {
    if (stack.size <= 1) {
      return false
    }
    stack.removeAt(stack.lastIndex)
    renderTopPage()
    return true
  }

  private fun showMainPage(entrySource: String, replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(
      listOf(
        SpacerItem(8),
        HeaderItem("核心配置"),
        TextListItem("LLM 配置", "配置模型、密钥、端点与提示词") {
          showLlmConfigPage(entrySource)
        },
        TextListItem("自定义指令", "配置自定义指令, 命中后执行", divider = false) {
          showCustomCommandPage()
        },
        TextListItem("接管规则", "配置 ASR 黑名单, 命中后放行官方 reply", divider = false) {
          showAivsRulesPage()
        },
        HeaderItem("运行状态"),
        TextListItem("运行状态", "查看主进程、device 进程与 Hook 回执") {
          showStatusPage(HostSettingsNavigation.targetRuntimeStatus)
        },
        TextListItem("AIVS 接管状态", "查看 ASR、LLM、reply 替换与回退结果") {
          showStatusPage(HostSettingsNavigation.targetAivsStatus)
        },
        HeaderItem("调试与数据"),
        TextListItem("会话管理", "选择当前会话, 隔离短期上下文") {
          showHistoryPage()
        },
        TextListItem("记忆管理", "管理长期偏好、事实与自动抽取结果") {
          showMemoryPage()
        },
        TextListItem("故障排查", "刷新状态、测试 LLM 与查看最近错误", divider = false) {
          showTroubleshootPage()
        },
        SpacerItem(24)
      )
    )
    pushPage(Page("小美助手", view), replace)
  }

  private fun showStatusPage(section: String, replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val title = if (section == HostSettingsNavigation.targetAivsStatus) "AIVS 接管状态" else "运行状态"
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取状态..."), SpacerItem(24)))
    pushPage(Page(title, view), replace)
    scope.launch {
      while (stack.lastOrNull()?.view === view) {
        val diagnostics = withContext(Dispatchers.IO) { buildDiagnosticsSafely() }
        adapter.submitList(
          if (section == HostSettingsNavigation.targetAivsStatus) {
            buildAivsItems(diagnostics)
          } else {
            buildRuntimeItems(diagnostics)
          }
        )
        delay(STATUS_REFRESH_INTERVAL_MS)
      }
    }
  }

  private fun showHistoryPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取会话..."), SpacerItem(24)))
    pushPage(
      Page(
        title = "会话管理",
        view = view,
        onVisible = { renderConversationList(adapter) }
      ),
      replace
    )
  }

  private fun renderConversationList(adapter: SettingsListAdapter) {
    scope.launch {
      val state = withContext(Dispatchers.IO) {
        runCatching { runtime.conversationRepository.stateSnapshot() }.getOrDefault(ConversationState())
      }
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))
      items.add(HeaderItem("操作"))
      items.add(
        TextListItem("新建会话", "创建新的短期上下文, 不自动切换", divider = false) {
          showConversationEditor(null) { renderConversationList(adapter) }
        }
      )
      items.add(HeaderItem("会话"))
      if (state.conversations.isEmpty()) {
        items.add(DescriptionItem("暂无会话"))
      } else {
        state.conversations.forEachIndexed { index, conversation ->
          val active = conversation.id == state.activeConversationId
          items.add(
            TextListItem(
              title = if (active) "当前 · ${conversation.title}" else conversation.title,
              summary = "${conversation.messageCount} 条 / ${formatTimestamp(conversation.updatedAt, "MM-dd HH:mm")} / ${conversation.lastMessagePreview.ifBlank { "暂无消息" }}",
              divider = index != state.conversations.lastIndex
            ) {
              showConversationDetail(conversation.id)
            }
          )
        }
      }
      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showConversationDetail(conversationId: String, replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取消息..."), SpacerItem(24)))
    pushPage(Page("会话详情", view), replace)
    renderConversationDetail(adapter, conversationId)
  }

  private fun renderConversationDetail(adapter: SettingsListAdapter, conversationId: String) {
    scope.launch {
      val state = withContext(Dispatchers.IO) {
        runCatching { runtime.conversationRepository.stateSnapshot() }.getOrDefault(ConversationState())
      }
      val conversation = state.conversations.firstOrNull { it.id == conversationId }
      if (conversation == null) {
        adapter.submitList(listOf(SpacerItem(8), DescriptionItem("会话不存在"), SpacerItem(24)))
        return@launch
      }
      val messages = state.messages.filter { it.conversationId == conversationId }.sortedBy { it.createdAt }
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))
      items.add(HeaderItem(conversation.title))
      items.add(
        TextListItem("切换为当前会话", if (conversation.id == state.activeConversationId) "已是当前会话" else "后续 AIVS 将使用这个会话") {
          scope.launch {
            withContext(Dispatchers.IO) {
              runtime.conversationRepository.setActiveConversation(conversation.id)
            }
            renderConversationDetail(adapter, conversationId)
          }
        }
      )
      items.add(TextListItem("重命名", "修改会话标题") { showConversationEditor(conversation) { renderConversationDetail(adapter, conversationId) } })
      items.add(TextListItem("清空消息", "保留会话, 但移除短期上下文") { confirmClearConversation(conversation) { renderConversationDetail(adapter, conversationId) } })
      items.add(TextListItem("删除会话", "删除标题和所有消息", divider = false) { confirmDeleteConversation(conversation) })
      items.add(HeaderItem("消息"))
      if (messages.isEmpty()) {
        items.add(DescriptionItem("暂无消息"))
      } else {
        messages.forEachIndexed { index, message ->
          items.add(
            TextListItem(
              title = conversationRoleTitle(message),
              summary = message.content.takeWithEllipsis(160),
              value = formatTimestamp(message.createdAt, "MM-dd HH:mm"),
              divider = index != messages.lastIndex
            )
          )
        }
      }
      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showConversationEditor(record: ConversationRecord?, onChanged: () -> Unit) {
    val input = EditText(context).apply {
      setText(record?.title.orEmpty())
      setSelection(text.length)
      hint = "会话标题"
    }
    AlertDialog.Builder(context)
      .setTitle(if (record == null) "新建会话" else "重命名会话")
      .setView(input)
      .setPositiveButton("保存") { _, _ ->
        val title = input.text?.toString().orEmpty()
        scope.launch {
          withContext(Dispatchers.IO) {
            if (record == null) {
              runtime.conversationRepository.createConversation(title)
            } else {
              runtime.conversationRepository.renameConversation(record.id, title)
            }
          }
          onChanged()
        }
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun confirmClearConversation(record: ConversationRecord, onChanged: () -> Unit) {
    AlertDialog.Builder(context)
      .setTitle("清空消息")
      .setMessage("确定清空「${record.title}」里的所有消息？")
      .setPositiveButton("清空") { _, _ ->
        scope.launch {
          withContext(Dispatchers.IO) { runtime.conversationRepository.clearMessages(record.id) }
          onChanged()
        }
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun confirmDeleteConversation(record: ConversationRecord) {
    AlertDialog.Builder(context)
      .setTitle("删除会话")
      .setMessage("确定删除「${record.title}」？")
      .setPositiveButton("删除") { _, _ ->
        scope.launch {
          withContext(Dispatchers.IO) { runtime.conversationRepository.deleteConversation(record.id) }
          popBackStack()
        }
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun conversationRoleTitle(message: ConversationMessageRecord): String {
    return when (message.role) {
      ConversationMessageRole.USER -> "用户"
      ConversationMessageRole.ASSISTANT -> "小美"
      else -> message.role
    }
  }

  private fun showMemoryPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取记忆..."), SpacerItem(24)))
    pushPage(Page("记忆管理", view), replace)
    renderMemoryPage(adapter)
  }

  private fun renderMemoryPage(adapter: SettingsListAdapter) {
    scope.launch {
      val config = withContext(Dispatchers.IO) {
        runCatching { runtime.configRepository.snapshot() }.getOrDefault(LlmConfig())
      }
      latestLlmConfig = config
      val memories = withContext(Dispatchers.IO) {
        runCatching { runtime.memoryRepository.enabledSnapshot(100) }.getOrDefault(emptyList())
      }
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))
      items.add(
        TextListItem(
          title = "记忆维护总开关",
          summary = if (config.memoryEnabled) {
            "已开启, 对话结束后自动抽取并更新记忆"
          } else {
            "已关闭, 不进行记忆维护"
          },
          hasSwitch = true,
          checked = config.memoryEnabled,
          divider = false
        ) {
          saveMemoryConfig(config.copy(memoryEnabled = !config.memoryEnabled)) {
            renderMemoryPage(adapter)
          }
        }
      )
      items.add(HeaderItem("操作"))
      items.add(
        TextListItem("新增记忆", "手动写入长期偏好或事实", divider = false) {
          showMemoryEditor(null) { renderMemoryPage(adapter) }
        }
      )
      items.add(HeaderItem("启用记忆"))
      if (memories.isEmpty()) {
        items.add(DescriptionItem("暂无记忆"))
      } else {
        memories.forEachIndexed { index, record ->
          items.add(
            TextListItem(
              title = record.content,
              summary = "${if (record.source == MemorySource.AUTO) "自动" else "手动"} / ${formatTimestamp(record.updatedAt, "MM-dd HH:mm")}",
              hasSwitch = true,
              checked = record.enabled,
              divider = index != memories.lastIndex,
              onClick = { showMemoryActions(record) { renderMemoryPage(adapter) } }
            )
          )
        }
      }
      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showCustomCommandPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取自定义指令..."), SpacerItem(24)))
    pushPage(
      Page(
        title = "自定义指令",
        view = view,
        topActionIcon = R.drawable.ic_history,
        topActionDescription = "命中历史",
        topAction = { showCustomCommandHistoryPage() }
      ),
      replace
    )
    renderCustomCommandPage(adapter)
  }

  private fun renderCustomCommandPage(adapter: SettingsListAdapter) {
    scope.launch {
      val config = withContext(Dispatchers.IO) {
        runCatching { runtime.configRepository.snapshot() }.getOrDefault(LlmConfig())
      }
      latestLlmConfig = config
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))

      // =========================
      // 自定义指令
      // =========================

      items.add(SpacerItem(16))

      items.add(
        HeaderItem("自定义指令")
      )

      items.add(
        TextListItem(
          title = "启用自定义指令",
          summary = "命中 final ASR 后执行对应指令, 不请求 LLM",
          hasSwitch = true,
          checked = config.customCommandEnabled
        ) {
          saveAivsRulesConfig(
            config.copy(
              customCommandEnabled =
                !config.customCommandEnabled
            )
          ) {
            renderCustomCommandPage(adapter)
          }
        }
      )

      items.add(
        TextListItem(
          title = "Home Assistant 配置",
          summary = haConfigSummary(config),
          divider = true
        ) {
          showHomeAssistantConfigPage {
            renderCustomCommandPage(adapter)
          }
        }
      )

      items.add(
        TextListItem(
          title = "新增指令",
          summary = "支持 Home Assistant 操作与任意 shell 指令",
          divider = false
        ) {
          showCustomCommandTypePicker(null) {
            renderCustomCommandPage(adapter)
          }
        }
      )

      items.add(
        HeaderItem("指令")
      )

      if (config.customCommandRules.isEmpty()) {

        items.add(
          DescriptionItem("暂无自定义指令")
        )

      } else {

        config.customCommandRules.forEachIndexed { index, rule ->

          items.add(
            TextListItem(
              title = rule.name.ifBlank {
                rule.pattern
              },
              summary = buildString {
                if (rule.type == CustomCommandType.HOME_ASSISTANT) {
                  append("HA ")
                  append(
                    if (rule.haReadState) {
                      if (rule.haEntityId.contains(".")) {
                        rule.haEntityId.split(".")[0]
                      } else {
                        rule.haEntityId
                      }
                    } else {
                      rule.haDomain
                    }
                  )
                  append(" · ")
                }
                append(
                  if (rule.regex) {
                    if (rule.contains) {
                      "正则包含"
                    } else {
                      "正则全匹配"
                    }
                  } else {
                    if (rule.contains) {
                      "关键词包含"
                    } else {
                      "关键词等于"
                    }
                  }
                )
                if (rule.pattern.isNotBlank()) {
                  append(" · ")
                  append(rule.pattern)
                }
              },
              value = if (rule.enabled) "启用" else "停用",
              hasSwitch = true,
              checked = rule.enabled,
              divider =
                index != config.customCommandRules.lastIndex
            ) {
              showCustomCommandActions(rule) {
                renderCustomCommandPage(adapter)
              }
            }
          )
        }
      }

      items.add(
        SpacerItem(24)
      )

      adapter.submitList(items)
    }
  }

  private fun showCustomCommandActions(
    rule: CustomCommandRule,
    onChanged: () -> Unit
  ) {
    val nextEnabled = if (rule.enabled) "停用" else "启用"
    val actionText = if (rule.type == CustomCommandType.HOME_ASSISTANT) {
      if (rule.haReadState) {
        "读取对象: ${rule.haEntityId}"
      } else {
        "调用动作: ${rule.haDomain}.${rule.haService}\n" +
        "调用对象: ${rule.haEntityId}"
      }
    } else {
      "执行指令: ${rule.command}"
    }

    AlertDialog.Builder(context)
      .setTitle("自定义指令")
      .setMessage(buildString {
        append("规则名称: ${rule.name}\n")
        append("规则类型: ${if (rule.type == CustomCommandType.HOME_ASSISTANT) "Home Assistant" else "任意指令"}\n")
        append("匹配方式: " +
          if (rule.regex) {
            if (rule.contains) {
              "正则包含"
            } else {
              "正则全匹配"
            }
          } else {
            if (rule.contains) {
              "关键词包含"
            } else {
              "关键词等于"
            }
          }
          + "\n"
        )
        append("匹配规则: ${rule.pattern}\n")
        append(actionText)
      })
      .setPositiveButton("编辑") { _, _ ->
        if (rule.type == CustomCommandType.HOME_ASSISTANT) {
          showHomeAssistantRuleEditor(rule, onChanged)
        } else {
          showCustomCommandEditor(rule, onChanged)
        }
      }
      .setNeutralButton(nextEnabled) { _, _ ->
        upsertCustomCommand(
          rule.copy(
            enabled = !rule.enabled,
            updatedAt = System.currentTimeMillis()
          ),
          onChanged
        )
      }
      .setNegativeButton("删除") { _, _ ->
        confirmDeleteCustomCommand(rule, onChanged)
      }
      .show()
  }

  private fun upsertCustomCommand(
    rule: CustomCommandRule,
    onChanged: () -> Unit
  ) {
    val rules = latestLlmConfig.customCommandRules.toMutableList()
    val index = rules.indexOfFirst { it.id == rule.id }

    if (index >= 0) {
      rules[index] = rule
    } else {
      rules.add(rule)
    }

    saveAivsRulesConfig(
      latestLlmConfig.copy(customCommandRules = rules),
      onChanged
    )
  }

  private fun confirmDeleteCustomCommand(
    rule: CustomCommandRule,
    onChanged: () -> Unit
  ) {
    AlertDialog.Builder(context)
      .setTitle("删除自定义指令")
      .setMessage(
        "${rule.name}\n${rule.pattern}\n\n执行: ${rule.command}"
      )
      .setPositiveButton("删除") { _, _ ->
        saveAivsRulesConfig(
          latestLlmConfig.copy(
            customCommandRules =
              latestLlmConfig.customCommandRules.filterNot { it.id == rule.id }
          ),
          onChanged
        )
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun showCustomCommandEditor(
    rule: CustomCommandRule?,
    onChanged: () -> Unit
  ) {
    val nameInput = EditText(context).apply {
      minLines = 1
      setText(rule?.name.orEmpty())
      setSelection(text.length)
      hint = "例如: 打开客厅灯"
    }

    val patternInput = EditText(context).apply {
      minLines = 2
      setText(rule?.pattern.orEmpty())
      setSelection(text.length)
      hint = "关键词或正则表达式"
    }

    val commandInput = EditText(context).apply {
      minLines = 3
      setText(rule?.command.orEmpty())
      setSelection(text.length)
      hint = "例如: curl http://127.0.0.1:8080/light"
    }

    val regexCheck = CheckBox(context).apply {
      text = "使用正则表达式"
      isChecked = rule?.regex ?: false
    }

    val containsCheck = CheckBox(context).apply {
      text = "包含匹配"
      isChecked = rule?.contains ?: true
    }

    val enabledCheck = CheckBox(context).apply {
      text = "启用规则"
      isChecked = rule?.enabled ?: true
    }

    val content = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL

      val padding = context.dp(20)

      setPadding(
        padding,
        padding / 2,
        padding,
        0
      )

      addView(nameInput)
      addView(patternInput)
      addView(regexCheck)
      addView(containsCheck)

      addView(commandInput)
      addView(enabledCheck)
    }

    AlertDialog.Builder(context)
      .setTitle(
        if (rule == null) {
          "新增指令"
        } else {
          "编辑指令"
        }
      )
      .setView(content)
      .setPositiveButton("保存", null)
      .setNegativeButton("取消", null)
      .create()
      .apply {
        setOnShowListener {

          getButton(
            AlertDialog.BUTTON_POSITIVE
          ).setOnClickListener {

            val name =
              nameInput.text
                ?.toString()
                .orEmpty()
                .trim()

            val pattern =
              patternInput.text
                ?.toString()
                .orEmpty()
                .trim()

            val command =
              commandInput.text
                ?.toString()
                .orEmpty()
                .trim()

            if (name.isBlank()) {
              Toast.makeText(
                context,
                "请输入指令名称",
                Toast.LENGTH_SHORT
              ).show()

              return@setOnClickListener
            }

            if (pattern.isBlank()) {
              Toast.makeText(
                context,
                "请输入匹配规则",
                Toast.LENGTH_SHORT
              ).show()

              return@setOnClickListener
            }

            if (command.isBlank()) {
              Toast.makeText(
                context,
                "请输入执行指令",
                Toast.LENGTH_SHORT
              ).show()

              return@setOnClickListener
            }

            val error =
              CustomCommandMatcher.validate(
                pattern,
                regexCheck.isChecked
              )

            if (error != null) {
              Toast.makeText(
                context,
                error,
                Toast.LENGTH_SHORT
              ).show()

              return@setOnClickListener
            }

            val now =
              System.currentTimeMillis()

            upsertCustomCommand(
              CustomCommandRule(
                id = rule?.id
                  ?: UUID.randomUUID().toString(),

                name = name,

                pattern = pattern,

                command = command,

                enabled =
                  enabledCheck.isChecked,

                regex =
                  regexCheck.isChecked,

                contains =
                  containsCheck.isChecked,

                createdAt =
                  rule?.createdAt ?: now,

                updatedAt = now
              ),
              onChanged
            )

            dismiss()
          }
        }
      }
      .show()
  }

  private fun haConfigSummary(config: LlmConfig): String {
    val base = HaClient.normalizeBaseUrl(config.homeAssistantBaseUrl)
    return when {
      base.isBlank() -> "未配置, 点击填写地址与长期访问令牌"
      config.homeAssistantToken.isBlank() -> "$base（缺少令牌）"
      else -> base
    }
  }

  // =========================
  // Home Assistant
  // =========================

  private fun showHomeAssistantConfigPage(onChanged: () -> Unit) {
    scope.launch {
      val config = withContext(Dispatchers.IO) {
        runCatching { runtime.configRepository.snapshot() }.getOrDefault(LlmConfig())
      }
      latestLlmConfig = config

      val urlInput = EditText(context).apply {
        setText(config.homeAssistantBaseUrl)
        setSelection(text.length)
        hint = "例如 http://192.168.10.225:8123"
      }

      val tokenInput = EditText(context).apply {
        setText(config.homeAssistantToken)
        setSelection(text.length)
        hint = "令牌（个人资料 → 安全 → 创建令牌）"
      }

      val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padding = context.dp(20)
        setPadding(padding, padding / 2, padding, 0)
        addView(TextView(context).apply { text = "地址" })
        addView(urlInput)
        addView(TextView(context).apply { text = "令牌" })
        addView(tokenInput)
      }

      val dialog = AlertDialog.Builder(context)
        .setTitle("Home Assistant")
        .setView(content)
        .setPositiveButton("保存", null)
        .setNeutralButton("测试连接", null)
        .setNegativeButton("取消", null)
        .create()

      dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
          val url = HaClient.normalizeBaseUrl(urlInput.text?.toString().orEmpty())
          val token = tokenInput.text?.toString().orEmpty().trim()
          saveAivsRulesConfig(
            config.copy(
              homeAssistantBaseUrl = url,
              homeAssistantToken = token
            )
          ) {
            onChanged()
          }
          dialog.dismiss()
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
          val probeConfig = config.copy(
            homeAssistantBaseUrl = HaClient.normalizeBaseUrl(urlInput.text?.toString().orEmpty()),
            homeAssistantToken = tokenInput.text?.toString().orEmpty().trim()
          )
          val button = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
          button.isEnabled = false
          scope.launch {
            val message = HaClient.probe(probeConfig)
            button.isEnabled = true
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
          }
        }
      }

      dialog.show()
    }
  }

  /** 新建指令时先选类型, 避免在同一个编辑器里塞两套字段。 */
  private fun showCustomCommandTypePicker(
    existing: CustomCommandRule?,
    onChanged: () -> Unit
  ) {
    AlertDialog.Builder(context)
      .setTitle("指令类型")
      .setItems(
        arrayOf("Home Assistant 操作", "任意指令（shell）")
      ) { _, which ->
        if (which == 0) {
          showHomeAssistantRuleEditor(existing, onChanged)
        } else {
          showCustomCommandEditor(existing, onChanged)
        }
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun showHomeAssistantRuleEditor(
    rule: CustomCommandRule?,
    onChanged: () -> Unit
  ) {
    val config = latestLlmConfig
    if (!HaClient.isConfigured(config)) {
      Toast.makeText(context, "请先配置 Home Assistant 地址与令牌", Toast.LENGTH_SHORT).show()
      showHomeAssistantConfigPage(onChanged)
      return
    }

    val nameInput = EditText(context).apply {
      minLines = 1
      setText(rule?.name.orEmpty())
      setSelection(text.length)
      hint = "例如: 喂猫"
    }

    val patternInput = EditText(context).apply {
      minLines = 2
      setText(rule?.pattern.orEmpty())
      setSelection(text.length)
      hint = "关键词或正则表达式"
    }

    val regexCheck = CheckBox(context).apply {
      text = "使用正则表达式"
      isChecked = rule?.regex ?: false
    }

    val containsCheck = CheckBox(context).apply {
      text = "包含匹配"
      isChecked = rule?.contains ?: true
    }

    val readCheck = CheckBox(context).apply {
      text = "读取数据（显示结果）"
      isChecked = rule?.haReadState ?: false
    }

    val entityLabel = TextView(context).apply {
      text = rule?.haEntityId?.ifBlank { "未选择对象" } ?: "未选择对象"
      setPadding(0, context.dp(6), 0, context.dp(6))
    }

    val serviceLabel = TextView(context).apply {
      text = formatHaAction(rule)
      setPadding(0, context.dp(6), 0, context.dp(6))
    }

    // 记录用户在选择器里选中的目标, 保存时使用
    var selectedEntityId = rule?.haEntityId.orEmpty()
    var selectedDomain = rule?.haDomain.orEmpty()
    var selectedService = rule?.haService.orEmpty()

    val templateInput = EditText(context).apply {
      setText(rule?.replyTemplate.orEmpty())
      setSelection(text.length)
      hint = "回复模板, 留空则用「名称 数值」"
    }

    val enabledCheck = CheckBox(context).apply {
      text = "启用规则"
      isChecked = rule?.enabled ?: true
    }

    val content = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      val padding = context.dp(20)
      setPadding(padding, padding / 2, padding, 0)
      addView(nameInput)
      addView(patternInput)
      addView(regexCheck)
      addView(containsCheck)
      addView(readCheck)
      addView(entityLabel)
      addView(serviceLabel)
      addView(templateInput)
      addView(enabledCheck)
    }

    val dialog = AlertDialog.Builder(context)
      .setTitle(if (rule == null) "新增 Home Assistant 指令" else "编辑 Home Assistant 指令")
      .setView(content)
      .setPositiveButton("保存", null)
      .setNeutralButton("选择对象", null)
      .setNegativeButton("取消", null)
      .create()

    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
        showHaEntityPicker(config) { selection ->
          selectedEntityId = selection.entityId
          selectedDomain = selection.domain
          selectedService = selection.service
          entityLabel.text = selection.entityId
          serviceLabel.text = if (selection.service.isBlank()) {
            "仅读取"
          } else {
            "${selection.domain}.${selection.service}"
          }
        }
      }

      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val name = nameInput.text?.toString().orEmpty().trim()
        val pattern = patternInput.text?.toString().orEmpty().trim()

        if (name.isBlank()) {
          Toast.makeText(context, "请输入指令名称", Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }
        if (pattern.isBlank()) {
          Toast.makeText(context, "请输入匹配规则", Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }
        if (selectedEntityId.isBlank()) {
          Toast.makeText(context, "请选择要操作或读取的对象", Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }

        val isRead = readCheck.isChecked
        if (!isRead && (selectedDomain.isBlank() || selectedService.isBlank())) {
          Toast.makeText(context, "请为对象选择一个动作", Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }

        val error = CustomCommandMatcher.validate(pattern, regexCheck.isChecked)
        if (error != null) {
          Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
          return@setOnClickListener
        }

        val now = System.currentTimeMillis()
        upsertCustomCommand(
          CustomCommandRule(
            id = rule?.id ?: UUID.randomUUID().toString(),
            name = name,
            pattern = pattern,
            command = "",
            enabled = enabledCheck.isChecked,
            regex = regexCheck.isChecked,
            contains = containsCheck.isChecked,
            createdAt = rule?.createdAt ?: now,
            updatedAt = now,
            type = CustomCommandType.HOME_ASSISTANT,
            haDomain = if (isRead) "" else selectedDomain,
            haService = if (isRead) "" else selectedService,
            haEntityId = selectedEntityId,
            haServiceData = rule?.haServiceData.orEmpty(),
            haReadState = isRead,
            replyTemplate = templateInput.text?.toString().orEmpty().trim()
          ),
          onChanged
        )
        dialog.dismiss()
      }
    }

    dialog.show()
  }

  private fun formatHaAction(rule: CustomCommandRule?): String {
    if (rule == null) {
      return "未选择动作"
    }
    if (rule.haReadState) {
      return "仅读取"
    }
    return "${rule.haDomain}.${rule.haService}"
  }

  /** 选择器结果: 实体 + 要调用的动作（读取类动作留空）。 */
  private data class HaSelection(
    val entityId: String,
    val domain: String,
    val service: String,
    val label: String
  )

  private fun showHaEntityPicker(
    config: LlmConfig,
    onSelected: (HaSelection) -> Unit
  ) {
    Toast.makeText(context, "正在读取 Home Assistant 对象...", Toast.LENGTH_SHORT).show()
    scope.launch {
      val result = HaClient.listEntities(config)
      val entities = result.getOrNull()
      if (entities == null) {
        val message = result.exceptionOrNull()?.message ?: "读取失败"
        Toast.makeText(context, "获取对象失败: $message", Toast.LENGTH_LONG).show()
        return@launch
      }
      if (entities.isEmpty()) {
        Toast.makeText(context, "没有可用对象", Toast.LENGTH_SHORT).show()
        return@launch
      }

      val labels = entities.map { "${it.displayName}（${it.entityId}）" }.toTypedArray()
      AlertDialog.Builder(context)
        .setTitle("选择对象")
        .setItems(labels) { _, index ->
          val entity = entities[index]
          val actions = haActionsFor(entity)
          if (actions.isEmpty()) {
            onSelected(
              HaSelection(
                entityId = entity.entityId,
                domain = "",
                service = "",
                label = entity.displayName
              )
            )
            Toast.makeText(context, "该对象仅支持读取", Toast.LENGTH_SHORT).show()
          } else {
            val actionLabels = actions.map { it.label }.toTypedArray()
            AlertDialog.Builder(context)
              .setTitle("${entity.displayName} 的动作")
              .setItems(actionLabels) { _, actionIndex ->
                val action = actions[actionIndex]
                onSelected(
                  HaSelection(
                    entityId = entity.entityId,
                    domain = action.domain,
                    service = action.service,
                    label = entity.displayName
                  )
                )
              }
              .setNegativeButton("取消", null)
              .show()
          }
        }
        .setNegativeButton("取消", null)
        .show()
    }
  }

  private data class HaAction(
    val label: String,
    val domain: String,
    val service: String
  )

  /** 按实体所属 domain 给出可用动作, 与 Home Assistant 官方服务命名一致。 */
  private fun haActionsFor(entity: HaEntity): List<HaAction> {
    val domain = entity.domain
    return when (domain) {
      "button" -> listOf(HaAction("按下", "button", "press"))
      "input_button" -> listOf(HaAction("按下", "input_button", "press"))
      "switch" -> listOf(
        HaAction("打开", "switch", "turn_on"),
        HaAction("关闭", "switch", "turn_off"),
        HaAction("切换", "switch", "toggle")
      )
      "light" -> listOf(
        HaAction("打开", "light", "turn_on"),
        HaAction("关闭", "light", "turn_off"),
        HaAction("切换", "light", "toggle")
      )
      "fan" -> listOf(
        HaAction("打开", "fan", "turn_on"),
        HaAction("关闭", "fan", "turn_off"),
        HaAction("切换", "fan", "toggle")
      )
      "cover" -> listOf(
        HaAction("打开", "cover", "open_cover"),
        HaAction("关闭", "cover", "close_cover"),
        HaAction("停止", "cover", "stop_cover")
      )
      "lock" -> listOf(
        HaAction("上锁", "lock", "lock"),
        HaAction("解锁", "lock", "unlock")
      )
      "media_player" -> listOf(
        HaAction("播放", "media_player", "media_play"),
        HaAction("暂停", "media_player", "media_pause"),
        HaAction("停止", "media_player", "media_stop")
      )
      "input_boolean" -> listOf(
        HaAction("打开", "input_boolean", "turn_on"),
        HaAction("关闭", "input_boolean", "turn_off")
      )
      "scene" -> listOf(HaAction("激活", "scene", "turn_on"))
      "script" -> listOf(HaAction("执行", "script", "turn_on"))
      "automation" -> listOf(
        HaAction("启用", "automation", "turn_on"),
        HaAction("停用", "automation", "turn_off"),
        HaAction("触发", "automation", "trigger")
      )
      "shell_command" -> listOf(HaAction("执行", "shell_command", entity.entityId.substringAfter('.', "")))
      "rest_command" -> listOf(HaAction("执行", "rest_command", entity.entityId.substringAfter('.', "")))
      else -> emptyList()
    }
  }

  private fun showCustomCommandHistoryPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取命中历史..."), SpacerItem(24)))
    pushPage(
      Page(
        title = "命中历史",
        view = view,
        topActionIcon = R.drawable.ic_delete,
        topActionDescription = "清空历史",
        topAction = { confirmClearCustomCommandHistory(adapter) }
      ),
      replace
    )
    renderCustomCommandHistoryPage(adapter)
  }

  private fun confirmClearCustomCommandHistory(adapter: SettingsListAdapter) {
    scope.launch {
      val current = runtime.customCommandHistoryRepository.records()
      if (current.isEmpty()) {
        Toast.makeText(context, "暂无命中记录", Toast.LENGTH_SHORT).show()
        return@launch
      }
      AlertDialog.Builder(context)
        .setTitle("清空历史")
        .setMessage("将删除全部命中记录, 无法恢复。")
        .setPositiveButton("清空") { _, _ ->
          scope.launch {
            runtime.customCommandHistoryRepository.clear()
            renderCustomCommandHistoryPage(adapter)
          }
        }
        .setNegativeButton("取消", null)
        .show()
    }
  }

  private fun renderCustomCommandHistoryPage(adapter: SettingsListAdapter) {
    scope.launch {
      val records = runtime.customCommandHistoryRepository.records()
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))

      if (records.isEmpty()) {
        items.add(DescriptionItem("暂无命中记录"))
      } else {
        items.add(HeaderItem("最近 ${records.size} 条"))
        records.forEachIndexed { index, record ->
          items.add(
            TextListItem(
              title = record.ruleName.ifBlank { record.ruleId },
              summary = buildString {
                append(if (record.success) "执行成功" else "执行失败")
                append(" · ")
                append(DateFormat.format("yyyy-MM-dd HH:mm", Date(record.createdAt)))
                append("\n输入: ${record.input}")
                append("\n动作: ${record.action.take(500)}")
              },
              singleLine = if (record.result.isNotBlank()) "结果: ${record.result.trim()}" else null,
              divider = index != records.lastIndex
            ) {
              showHistoryRecordActions(record) {
                renderCustomCommandHistoryPage(adapter)
              }
            }
          )
        }
      }

      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showHistoryRecordActions(
    record: CustomCommandHistoryRecord,
    onChanged: () -> Unit
  ) {
    AlertDialog.Builder(context)
      .setTitle(record.ruleName.ifBlank { record.ruleId })
      .setMessage(
        "类型: ${if (record.ruleType == CustomCommandType.HOME_ASSISTANT) "Home Assistant" else "任意指令"}\n" +
        "输入: ${record.input}\n" +
        "动作: ${record.action}\n" +
        "结果: ${record.result}\n" + record.error
      )
      .setPositiveButton("删除这条") { _, _ ->
        scope.launch {
          runtime.customCommandHistoryRepository.delete(record.id)
          onChanged()
        }
      }
      .setNegativeButton("关闭", null)
      .show()
  }

  private fun showAivsRulesPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取接管规则..."), SpacerItem(24)))
    pushPage(
      Page(
        title = "接管规则",
        view = view,
        topActionIcon = R.drawable.ic_history,
        topActionDescription = "官方回复历史",
        topAction = { showOfficialReplyHistoryPage() }
      ),
      replace
    )
    renderAivsRulesPage(adapter)
  }

  private fun showOfficialReplyHistoryPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    adapter.submitList(listOf(SpacerItem(8), DescriptionItem("正在读取官方回复历史..."), SpacerItem(24)))
    pushPage(
      Page(
        title = "官方回复历史",
        view = view,
        topActionIcon = R.drawable.ic_delete,
        topActionDescription = "清空官方回复历史",
        topAction = { confirmClearOfficialReplyHistory(adapter) }
      ),
      replace
    )
    renderOfficialReplyHistoryPage(adapter)
  }

  private fun confirmClearOfficialReplyHistory(adapter: SettingsListAdapter) {
    scope.launch {
      val current = runtime.officialReplyHistoryRepository.records()
      if (current.isEmpty()) {
        Toast.makeText(context, "暂无官方回复记录", Toast.LENGTH_SHORT).show()
        return@launch
      }
      AlertDialog.Builder(context)
        .setTitle("清空官方回复历史")
        .setMessage("将删除全部走官方的对话记录, 无法恢复。")
        .setPositiveButton("清空") { _, _ ->
          scope.launch {
            runtime.officialReplyHistoryRepository.clear()
            renderOfficialReplyHistoryPage(adapter)
          }
        }
        .setNegativeButton("取消", null)
        .show()
    }
  }

  private fun renderOfficialReplyHistoryPage(adapter: SettingsListAdapter) {
    scope.launch {
      val records = runtime.officialReplyHistoryRepository.records()
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))
      items.add(DescriptionItem("包含命中接管规则放行的对话，以及未命中规则但 LLM 未接管、回退官方的对话"))

      if (records.isEmpty()) {
        items.add(DescriptionItem("暂无官方回复记录"))
      } else {
        items.add(HeaderItem("最近 ${records.size} 条"))
        records.forEachIndexed { index, record ->
          val hitRule = record.matchedRule.isNotBlank()
          items.add(
            TextListItem(
              title = record.question.ifBlank { "（无语音输入）" },
              summary = buildString {
                append(if (hitRule) "命中接管规则" else "未命中接管规则")
                append(" · ")
                append(officialReplyReasonLabel(record.reason))
                if (hitRule) {
                  append("\n规则: ${record.matchedRule}")
                }
                append("\n官方回复: ${record.reply.ifBlank { "无" }}")
              },
              value = formatTimestamp(record.createdAt, "MM-dd HH:mm"),
              divider = index != records.lastIndex
            ) {
              showOfficialReplyRecordActions(record) {
                renderOfficialReplyHistoryPage(adapter)
              }
            }
          )
        }
      }

      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showOfficialReplyRecordActions(
    record: OfficialReplyHistoryRecord,
    onChanged: () -> Unit
  ) {
    AlertDialog.Builder(context)
      .setTitle(record.question.ifBlank { "官方回复记录" })
      .setMessage(
        buildString {
          append("用户: ${record.question.ifBlank { "无" }}\n")
          append("官方回复: ${record.reply.ifBlank { "无" }}\n")
          append("原因: ${officialReplyReasonLabel(record.reason)}\n")
          if (record.matchedRule.isNotBlank()) {
            append("命中规则: ${record.matchedRule}\n")
          }
          append("时间: ${formatTimestamp(record.createdAt)}")
        }
      )
      .setPositiveButton("删除这条") { _, _ ->
        scope.launch {
          runtime.officialReplyHistoryRepository.delete(record.id)
          onChanged()
        }
      }
      .setNegativeButton("关闭", null)
      .show()
  }

  private fun officialReplyReasonLabel(reason: String): String = when {
    reason == "asr_blacklist" -> "规则放行"
    reason.startsWith("llm_") -> "LLM 未接管，回退官方"
    reason.contains("no_mutated_text_payload") || reason.contains("no_replaceable") -> "无可替换文本"
    reason.startsWith("blocked_") -> "指令被拦截"
    reason.startsWith("already_replaced") -> "已替换过"
    reason == "host_method_threw" || reason == "host_low_level_method_threw" -> "宿主异常"
    reason.isBlank() -> "未知"
    else -> reason
  }

  private fun renderAivsRulesPage(adapter: SettingsListAdapter) {
    scope.launch {
      val config = withContext(Dispatchers.IO) {
        runCatching { runtime.configRepository.snapshot() }.getOrDefault(LlmConfig())
      }
      latestLlmConfig = config
      val items = ArrayList<SettingsListItem>()
      items.add(SpacerItem(8))
      items.add(HeaderItem("ASR 黑名单"))
      items.add(
        TextListItem(
          title = "启用黑名单",
          summary = "命中 final ASR 后放行官方 reply, 不请求 LLM",
          hasSwitch = true,
          checked = config.asrBlacklistEnabled
        ) {
          saveAivsRulesConfig(config.copy(asrBlacklistEnabled = !config.asrBlacklistEnabled)) {
            renderAivsRulesPage(adapter)
          }
        }
      )
      items.add(
        TextListItem(
          title = "新增规则",
          summary = "支持关键词包含、关键词等于、正则包含、正则全匹配",
          divider = false
        ) {
          showAivsRuleEditor(null) { renderAivsRulesPage(adapter) }
        }
      )
      items.add(HeaderItem("规则"))
      if (config.asrBlacklistRules.isEmpty()) {
        items.add(DescriptionItem("暂无规则"))
      } else {
        config.asrBlacklistRules.forEachIndexed { index, rule ->
          items.add(
            TextListItem(
              title = rule.pattern,
              summary = ruleMode(rule),
              value = if (rule.enabled) "启用" else "停用",
              hasSwitch = true,
              checked = rule.enabled,
              divider = index != config.asrBlacklistRules.lastIndex
            ) {
              showAivsRuleActions(rule) { renderAivsRulesPage(adapter) }
            }
          )
        }
      }
      items.add(SpacerItem(24))
      adapter.submitList(items)
    }
  }

  private fun showTroubleshootPage(replace: Boolean = false) {
    val adapter = SettingsListAdapter()
    val view = createPaddedList(adapter)
    pushPage(Page("故障排查", view), replace)
    renderTroubleshoot(adapter)
  }

  private fun renderTroubleshoot(adapter: SettingsListAdapter, testStatus: String? = null) {
    scope.launch {
      val diagnostics = withContext(Dispatchers.IO) { buildDiagnosticsSafely() }
      adapter.submitList(
        listOf(
          SpacerItem(8),
          HeaderItem("操作"),
          TextListItem("刷新状态", "重新读取本地状态快照") {
            renderTroubleshoot(adapter)
          },
          TextListItem("测试 LLM", "使用当前配置测试模型连通性", testStatus) {
            testLlm(adapter)
          },
          TextListItem("打开运动健康", "回到当前宿主应用") {
            openHostApp()
          },
          HeaderItem("最近状态"),
          TextListItem("最近事件", diagnostics.aivsEvent.ifBlank { "无" }),
          TextListItem("最近回退", diagnostics.fallbackReason.ifBlank { "无" }),
          TextListItem("最近错误", diagnostics.lastError.ifBlank { "无" }),
          TextListItem("记忆维护", memoryStatus(diagnostics), diagnostics.lastMemoryUpdateText, divider = false),
          SpacerItem(24)
        )
      )
    }
  }

  private fun showLlmConfigPage(entrySource: String, replace: Boolean = false) {
    val view = android.view.LayoutInflater.from(context).inflate(R.layout.fragment_llm_config, container, false)
    applyContentPadding(view)
    LlmProviderUi.setup(view)
    pushPage(Page("LLM 配置", view), replace)
    scope.launch {
      val config = withContext(Dispatchers.IO) {
        runCatching { runtime.configRepository.snapshot() }.getOrDefault(LlmConfig())
      }
      latestLlmConfig = config
      bindConfig(view, config)
      bindLlmState(view, "入口: ${sourceLabel(entrySource)}")
    }
    view.findViewById<View>(R.id.action_save_config).setOnClickListener {
      val config = readConfigFromInputs(view) ?: return@setOnClickListener
      scope.launch {
        bindLlmState(view, "保存中...")
        val success = saveConfigBlocking(config)
        if (success) {
          bindLlmState(view, "配置已保存")
          Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
        } else {
          val message = saveFailureText("配置保存失败")
          bindLlmState(view, message)
          Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
      }
    }
    view.findViewById<View>(R.id.action_test_config).setOnClickListener {
      val config = readConfigFromInputs(view) ?: return@setOnClickListener
      scope.launch {
        bindLlmState(view, "保存中...")
        val saved = saveConfigBlocking(config)
        if (!saved) {
          val message = saveFailureText("配置保存失败")
          bindLlmState(view, message)
          Toast.makeText(context, message, Toast.LENGTH_LONG).show()
          return@launch
        }
        bindLlmState(view, "测试中...")
        val result = withContext(Dispatchers.IO) {
          runCatching { runtime.llmClient.probe(config) }
        }
        bindLlmState(
          view,
          result.fold(
            onSuccess = { it.ifBlank { "LLM 连接正常" } },
            onFailure = { "失败: ${it.message ?: it.javaClass.simpleName}" }
          )
        )
      }
    }
  }

  private fun pushPage(page: Page, replace: Boolean) {
    if (replace) {
      stack.clear()
    }
    stack.add(page)
    renderTopPage()
  }

  private fun renderTopPage() {
    val page = stack.lastOrNull() ?: return
    container.removeAllViews()
    container.addView(page.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    titleView.text = page.title
    backButton.visibility = View.VISIBLE

    val hasTopAction = page.topActionIcon != null && page.topAction != null
    topActionButton.visibility = if (hasTopAction) View.VISIBLE else View.GONE
    if (hasTopAction) {
      topActionButton.setImageResource(page.topActionIcon!!)
      topActionButton.contentDescription = page.topActionDescription
      topActionButton.setOnClickListener { page.topAction?.invoke() }
    } else {
      topActionButton.setOnClickListener(null)
    }
    titleLayoutParams.marginEnd = if (hasTopAction) context.dp(70) else context.dp(21)
    titleView.layoutParams = titleLayoutParams

    page.onVisible?.invoke()
  }

  private fun createPaddedList(adapter: SettingsListAdapter): View {
    return createSettingsRecyclerView(context, adapter).also(::applyContentPadding)
  }

  private fun applyContentPadding(view: View) {
    val fallbackTop = context.dp(56)
    view.setPadding(view.paddingLeft, topBar.height.takeIf { it > 0 } ?: fallbackTop, view.paddingRight, view.paddingBottom)
    topBar.post {
      val top = topBar.height.takeIf { it > 0 } ?: fallbackTop
      view.setPadding(view.paddingLeft, top, view.paddingRight, view.paddingBottom)
    }
  }

  private fun buildRootView() {
    rootView.setBackgroundColor(context.getColor(R.color.xiaomei_host_background))
    rootView.addView(
      container,
      FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    )
    val topBarHeight = statusBarHeight() + context.dp(56)
    topBar.setBackgroundColor(context.getColor(R.color.xiaomei_host_background))
    topBar.elevation = context.dp(1).toFloat()
    rootView.addView(
      topBar,
      FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, topBarHeight, Gravity.TOP)
    )
    backButton.apply {
      text = "‹"
      applyTopBarTextStyle(gravity = Gravity.CENTER, textSizeSp = 28f)
      visibility = View.VISIBLE
      isClickable = true
      isFocusable = true
    }
    topBar.addView(
      backButton,
      FrameLayout.LayoutParams(context.dp(56), context.dp(56), Gravity.START or Gravity.BOTTOM)
    )
    titleView.apply {
      applyTopBarTextStyle(gravity = Gravity.CENTER_VERTICAL, textSizeSp = 20f)
    }
    titleLayoutParams = FrameLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT,
      context.dp(56),
      Gravity.BOTTOM
    ).apply {
      marginStart = context.dp(56)
      marginEnd = context.dp(21)
    }
    topBar.addView(titleView, titleLayoutParams)

    topActionButton.apply {
      visibility = View.GONE
      isClickable = true
      isFocusable = true
      scaleType = ImageView.ScaleType.CENTER_INSIDE
      setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
    }
    topBar.addView(
      topActionButton,
      FrameLayout.LayoutParams(context.dp(56), context.dp(56), Gravity.END or Gravity.BOTTOM)
    )
  }

  private fun TextView.applyTopBarTextStyle(gravity: Int, textSizeSp: Float) {
    textSize = textSizeSp
    this.gravity = gravity
    setTextColor(context.getColor(R.color.firstTextColor))
    includeFontPadding = false
    maxLines = 1
  }

  private fun buildRuntimeItems(diagnostics: SettingsDiagnostics) = listOf(
    SpacerItem(8),
    HeaderItem("宿主"),
    TextListItem("宿主版本", diagnostics.hostPackage, diagnostics.hostVersion),
    TextListItem("入口策略", diagnostics.hostEntry),
    HeaderItem("进程状态"),
    TextListItem("主进程", diagnostics.mainProcessSummary.takeWithEllipsis(80), diagnostics.mainLastHookTimeText),
    TextListItem(":device", diagnostics.deviceProcessSummary.takeWithEllipsis(80), diagnostics.deviceLastHookTimeText),
    TextListItem("忽略进程", diagnostics.ignoredProcessSummary.ifBlank { "无" }),
    HeaderItem("诊断"),
    TextListItem("最近注入时间", diagnostics.lastHookTimeText),
    TextListItem("最近错误", diagnostics.lastError.ifBlank { "无" }, divider = false),
    SpacerItem(24)
  )

  private fun buildAivsItems(diagnostics: SettingsDiagnostics) = listOf(
    SpacerItem(8),
    HeaderItem("AIVS 链路"),
    TextListItem("最近事件", diagnostics.aivsEvent.ifBlank { "无" }, diagnostics.aivsLastUpdatedText),
    TextListItem("最近 Hook", diagnostics.aivsHookPoint.ifBlank { "尚未命中" }),
    TextListItem("Hook 命中", diagnostics.aivsHookHits.ifBlank { "无" }),
    TextListItem("send 指令", diagnostics.aivsLastSendInstruction.ifBlank { "尚未捕获" }),
    TextListItem("Hook 错误", diagnostics.aivsHookError.ifBlank { "无" }),
    TextListItem("Final ASR", diagnostics.finalAsr.ifBlank { "尚未捕获" }),
    HeaderItem("模型与回复"),
    TextListItem("LLM 状态", diagnostics.llmStatus.ifBlank { "未开始" }),
    TextListItem("回答摘要", diagnostics.llmAnswerPreview.ifBlank { "无" }),
    TextListItem("回退原因", diagnostics.fallbackReason.ifBlank { "无" }),
    HeaderItem("提交状态"),
    TextListItem("当前会话", diagnostics.activeConversationTitle, "${diagnostics.activeConversationMessageCount} 条"),
    TextListItem("会话更新", diagnostics.activeConversationUpdatedText),
    TextListItem("Reply 策略", diagnostics.replyPipeline),
    TextListItem("历史落库", diagnostics.lastHistoryPersistText.ifBlank { "未落库" }),
    TextListItem("记忆维护", memoryStatus(diagnostics), diagnostics.lastMemoryUpdateText, divider = false),
    SpacerItem(24)
  )

  private suspend fun buildDiagnosticsSafely(): SettingsDiagnostics {
    return runCatching {
      val runtimeSnapshot = ModuleRuntimeStatusStore.read(diagnosticsContext)
      val aivs = AivsDebugSnapshotStore.read(diagnosticsContext)
      val conversationState = runtime.conversationRepository.stateSnapshot()
      val conversation = conversationState.conversations.firstOrNull { it.id == conversationState.activeConversationId }
      val conversationMessages = conversationState.messages
        .filter { it.conversationId == conversation?.id }
        .sortedBy { it.createdAt }
      val latestUserMessage = conversationMessages.lastOrNull { it.role == ConversationMessageRole.USER }
      val latestAssistantMessage = conversationMessages.lastOrNull { it.role == ConversationMessageRole.ASSISTANT }
      val finalAsr = aivs.finalAsr.ifBlank { latestUserMessage?.content.orEmpty() }
      val llmAnswerPreview = aivs.llmAnswerPreview.ifBlank { latestAssistantMessage?.content?.takeWithEllipsis(160).orEmpty() }
      val historyPersistTime = maxOf(aivs.lastHistoryPersistTimeMillis, latestAssistantMessage?.createdAt ?: 0L)
      val aivsEvent = when {
        aivs.lastEvent.isNotBlank() && aivs.lastEvent != "等待语音链路验证" -> aivs.lastEvent
        latestUserMessage != null -> "已从当前会话恢复最近 ASR"
        else -> aivs.lastEvent
      }
      val hostVersion = resolveHostVersion(runtimeSnapshot.hostPackage)
      SettingsDiagnostics(
        hostPackage = runtimeSnapshot.hostPackage.ifBlank { HostSettingsNavigation.hostPackageName },
        hostVersion = hostVersion,
        hookStatus = if (runtimeSnapshot.isActivated) "已进入 modern 101 主链" else "等待注入回执",
        hostEntry = "Mine RN + AboutActivity",
        aivsStatus = when {
          aivs.replacementConsumed -> "AIVS reply 已替换"
          finalAsr.isNotBlank() -> "已读取当前会话最近语音上下文"
          else -> "等待语音链路验证"
        },
        mainProcessSummary = formatProcessStatus(runtimeSnapshot.mainProcess, "主进程未命中"),
        deviceProcessSummary = formatProcessStatus(runtimeSnapshot.deviceProcess, "设备进程未命中"),
        ignoredProcessSummary = formatProcessStatus(runtimeSnapshot.ignoredProcess, ""),
        mainLastHookTimeText = formatTimestamp(runtimeSnapshot.mainProcess.lastHookTimeMillis),
        deviceLastHookTimeText = formatTimestamp(runtimeSnapshot.deviceProcess.lastHookTimeMillis),
        aivsEvent = aivsEvent,
        finalAsr = finalAsr,
        llmStatus = describeLlmStatus(aivs),
        llmAnswerPreview = llmAnswerPreview,
        fallbackReason = aivs.lastFallbackReason,
        lastHistoryPersistText = formatTimestamp(historyPersistTime),
        aivsLastUpdatedText = formatTimestamp(aivs.lastUpdatedTimeMillis),
        lastError = listOf(runtimeSnapshot.deviceProcess.message, runtimeSnapshot.mainProcess.message, aivs.lastError)
          .firstOrNull { it.isNotBlank() }
          .orEmpty(),
        memoryState = aivs.memoryState,
        memoryActionCount = aivs.memoryActionCount,
        memoryError = aivs.memoryError,
        lastMemoryUpdateText = formatTimestamp(aivs.lastMemoryUpdateTimeMillis),
        aivsHookPoint = aivs.lastHookPoint,
        aivsHookHits = aivs.hookHitSummary,
        aivsHookError = aivs.hookLastError,
        aivsLastSendInstruction = aivs.lastSendInstructionSummary,
        activeConversationTitle = conversation?.title ?: "默认会话",
        activeConversationMessageCount = conversation?.messageCount ?: 0,
        activeConversationUpdatedText = formatTimestamp(conversation?.updatedAt ?: 0L),
        lastHookTimeText = formatTimestamp(
          maxOf(
            runtimeSnapshot.mainProcess.lastHookTimeMillis,
            runtimeSnapshot.deviceProcess.lastHookTimeMillis,
            runtimeSnapshot.ignoredProcess.lastHookTimeMillis
          )
        )
      )
    }.getOrElse {
      SettingsDiagnostics(lastError = it.message ?: it.javaClass.simpleName)
    }
  }

  /** 最近一次保存失败的真实原因, 供界面直接展示, 避免只能靠抓 logcat 定位。 */
  private var lastSaveFailure: String? = null

  private suspend fun saveConfigBlocking(config: LlmConfig): Boolean {
    Log.w("config", "saveConfigBlocking LlmConfig: $config")
    lastSaveFailure = null
    return withContext(NonCancellable + Dispatchers.IO) {
      runCatching {
        runtime.configRepository.save(config)
      }.onFailure {
        val detail = "${it.javaClass.simpleName}: ${it.message ?: "无详细信息"}"
        lastSaveFailure = detail
        Log.e("config", "saveConfigBlocking failed: $detail", it)
      }.isSuccess
    }
  }

  private fun saveFailureText(fallback: String): String {
    val detail = lastSaveFailure
    return if (detail.isNullOrBlank()) fallback else "$fallback（$detail）"
  }

  private fun bindConfig(root: View, config: LlmConfig) {
    latestLlmConfig = config
    root.findViewById<EditText>(R.id.input_base_url).setText(config.baseUrl)
    root.findViewById<EditText>(R.id.input_api_key).setText(config.apiKey)
    root.findViewById<EditText>(R.id.input_model).setText(config.model)
    LlmProviderUi.bind(root, config)
    root.findViewById<EditText>(R.id.input_system_prompt).setText(config.systemPrompt)
    root.findViewById<EditText>(R.id.input_temperature).setText(config.temperature.toString())
    root.findViewById<EditText>(R.id.input_max_tokens).setText(config.maxTokens.toString())
  }

  private fun bindLlmState(root: View, value: String) {
    root.findViewById<TextView>(R.id.text_runtime_state).text = value
  }

  private fun readConfigFromInputs(root: View): LlmConfig? {
    val temperature = root.findViewById<EditText>(R.id.input_temperature).text.toString().trim().toFloatOrNull()
    val maxTokens = root.findViewById<EditText>(R.id.input_max_tokens).text.toString().trim().toIntOrNull()
    if (temperature == null || maxTokens == null) {
      Toast.makeText(context, "Temperature 或 Max Tokens 格式无效", Toast.LENGTH_SHORT).show()
      return null
    }
    return latestLlmConfig.copy(
      baseUrl = root.findViewById<EditText>(R.id.input_base_url).text.toString().trim(),
      apiKey = root.findViewById<EditText>(R.id.input_api_key).text.toString().trim(),
      model = root.findViewById<EditText>(R.id.input_model).text.toString().trim(),
      provider = LlmProviderUi.selectedProvider(root),
      apiMode = LlmProviderUi.selectedApiMode(root),
      systemPrompt = root.findViewById<EditText>(R.id.input_system_prompt).text.toString(),
      temperature = temperature,
      maxTokens = maxTokens
    )
  }

  private fun showAivsRuleActions(rule: AivsAsrBlacklistRule, onChanged: () -> Unit) {
    val nextEnabled = if (rule.enabled) "停用" else "启用"
    AlertDialog.Builder(context)
      .setTitle("ASR 黑名单规则")
      .setMessage("${ruleMode(rule)}\n${rule.pattern}")
      .setPositiveButton("编辑") { _, _ -> showAivsRuleEditor(rule, onChanged) }
      .setNeutralButton(nextEnabled) { _, _ ->
        upsertAivsRule(rule.copy(enabled = !rule.enabled, updatedAt = System.currentTimeMillis()), onChanged)
      }
      .setNegativeButton("删除") { _, _ -> confirmDeleteAivsRule(rule, onChanged) }
      .show()
  }

  private fun showAivsRuleEditor(rule: AivsAsrBlacklistRule?, onChanged: () -> Unit) {
    val patternInput = EditText(context).apply {
      minLines = 2
      setText(rule?.pattern.orEmpty())
      setSelection(text.length)
      hint = "关键词或正则表达式"
    }
    val regexCheck = CheckBox(context).apply {
      text = "使用正则表达式"
      isChecked = rule?.regex ?: false
    }
    val containsCheck = CheckBox(context).apply {
      text = "包含匹配"
      isChecked = rule?.contains ?: true
    }
    val enabledCheck = CheckBox(context).apply {
      text = "启用规则"
      isChecked = rule?.enabled ?: true
    }
    val content = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      val padding = context.dp(20)
      setPadding(padding, padding / 2, padding, 0)
      addView(patternInput)
      addView(regexCheck)
      addView(containsCheck)
      addView(enabledCheck)
    }
    AlertDialog.Builder(context)
      .setTitle(if (rule == null) "新增规则" else "编辑规则")
      .setView(content)
      .setPositiveButton("保存", null)
      .setNegativeButton("取消", null)
      .create()
      .apply {
        setOnShowListener {
          getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pattern = patternInput.text?.toString().orEmpty()
            val error = AivsAsrBlacklistMatcher.validate(pattern, regexCheck.isChecked)
            if (error != null) {
              Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
              return@setOnClickListener
            }
            val now = System.currentTimeMillis()
            upsertAivsRule(
              AivsAsrBlacklistRule(
                id = rule?.id ?: UUID.randomUUID().toString(),
                pattern = pattern.trim(),
                enabled = enabledCheck.isChecked,
                regex = regexCheck.isChecked,
                contains = containsCheck.isChecked,
                createdAt = rule?.createdAt ?: now,
                updatedAt = now
              ),
              onChanged
            )
            dismiss()
          }
        }
      }
      .show()
  }

  private fun upsertAivsRule(rule: AivsAsrBlacklistRule, onChanged: () -> Unit) {
    val rules = latestLlmConfig.asrBlacklistRules.toMutableList()
    val index = rules.indexOfFirst { it.id == rule.id }
    if (index >= 0) {
      rules[index] = rule
    } else {
      rules.add(rule)
    }
    saveAivsRulesConfig(latestLlmConfig.copy(asrBlacklistRules = rules), onChanged)
  }

  private fun confirmDeleteAivsRule(rule: AivsAsrBlacklistRule, onChanged: () -> Unit) {
    AlertDialog.Builder(context)
      .setTitle("删除规则")
      .setMessage(rule.pattern)
      .setPositiveButton("删除") { _, _ ->
        saveAivsRulesConfig(
          latestLlmConfig.copy(asrBlacklistRules = latestLlmConfig.asrBlacklistRules.filterNot { it.id == rule.id }),
          onChanged
        )
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun saveAivsRulesConfig(config: LlmConfig, onChanged: () -> Unit) {
    latestLlmConfig = config
    scope.launch {
      val success = saveConfigBlocking(config)
      Toast.makeText(
        context,
        if (success) "规则已保存" else saveFailureText("规则保存失败"),
        if (success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
      ).show()
      onChanged()
    }
  }

  private fun saveMemoryConfig(config: LlmConfig, onChanged: () -> Unit) {
    latestLlmConfig = config
    scope.launch {
      val success = saveConfigBlocking(config)
      Toast.makeText(
        context,
        if (success) {
          if (config.memoryEnabled) "记忆维护已开启" else "记忆维护已关闭"
        } else {
          saveFailureText("记忆设置保存失败")
        },
        if (success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
      ).show()
      onChanged()
    }
  }

  private fun ruleMode(rule: AivsAsrBlacklistRule): String {
    return if (rule.regex) {
      if (rule.contains) "正则包含" else "正则全匹配"
    } else {
      if (rule.contains) "关键词包含" else "关键词等于"
    }
  }

  private fun showMemoryActions(record: MemoryRecord, onChanged: () -> Unit) {
    AlertDialog.Builder(context)
      .setTitle("记忆")
      .setMessage(record.content)
      .setPositiveButton("编辑") { _, _ -> showMemoryEditor(record, onChanged) }
      .setNeutralButton("停用") { _, _ ->
        scope.launch {
          withContext(Dispatchers.IO) {
            runtime.memoryRepository.upsert(record.copy(enabled = false, updatedAt = System.currentTimeMillis()))
          }
          onChanged()
        }
      }
      .setNegativeButton("删除") { _, _ ->
        scope.launch {
          withContext(Dispatchers.IO) {
            runtime.memoryRepository.applyToolActions(
              listOf(MemoryToolAction(MemoryToolActionType.DELETE, id = record.id)),
              record.sourceSessionId
            )
          }
          onChanged()
        }
      }
      .show()
  }

  private fun showMemoryEditor(record: MemoryRecord?, onChanged: () -> Unit) {
    val input = EditText(context).apply {
      minLines = 3
      setText(record?.content.orEmpty())
      setSelection(text.length)
    }
    AlertDialog.Builder(context)
      .setTitle(if (record == null) "新增记忆" else "编辑记忆")
      .setView(input)
      .setPositiveButton("保存") { _, _ ->
        val content = input.text?.toString().orEmpty().trim()
        if (content.isBlank()) return@setPositiveButton
        val now = System.currentTimeMillis()
        val updated = record?.copy(content = content, source = MemorySource.MANUAL, updatedAt = now)
          ?: MemoryRecord(
            id = UUID.randomUUID().toString(),
            content = content,
            enabled = true,
            source = MemorySource.MANUAL,
            createdAt = now,
            updatedAt = now
          )
        scope.launch {
          withContext(Dispatchers.IO) {
            runtime.memoryRepository.upsert(updated)
          }
          onChanged()
        }
      }
      .setNegativeButton("取消", null)
      .show()
  }

  private fun testLlm(adapter: SettingsListAdapter) {
    renderTroubleshoot(adapter, "测试中")
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        runCatching {
          val config = runtime.configRepository.snapshot()
          runtime.llmClient.probe(config)
        }
      }
      renderTroubleshoot(adapter, result.fold({ it.ifBlank { "正常" } }, { "失败" }))
    }
  }

  private fun openHostApp() {
    val launchIntent = hostActivity.packageManager.getLaunchIntentForPackage(HostSettingsNavigation.hostPackageName)
    if (launchIntent != null) {
      hostActivity.startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
  }

  private fun memoryStatus(diagnostics: SettingsDiagnostics): String {
    return when (diagnostics.memoryState) {
      "started" -> "进行中"
      "success" -> "完成 ${diagnostics.memoryActionCount} 项"
      "skipped" -> "无变更"
      "disabled" -> "已关闭"
      "failed" -> diagnostics.memoryError.ifBlank { "失败" }
      else -> "未开始"
    }
  }

  private fun formatProcessStatus(status: ModuleProcessStatus, emptyLabel: String): String {
    if (!status.hasSignal) return emptyLabel
    val process = status.processName.ifBlank { "未知进程" }
    val message = status.message.ifBlank { "无附加消息" }
    return "$process / hooks=${status.installedHooks} / $message"
  }

  private fun describeLlmStatus(snapshot: AivsDebugSnapshot): String {
    return when (snapshot.llmState) {
      "started" -> "LLM 请求中"
      "success" -> "LLM 成功"
      "timeout" -> "LLM 超时, 已回退官方"
      "exception" -> "LLM 异常, 已回退官方"
      "runtime_unavailable" -> "运行时未就绪, 已回退官方"
      "empty_final_asr" -> "ASR 为空, 未触发接管"
      else -> "未开始"
    }
  }

  private fun resolveHostVersion(packageName: String): String {
    return runCatching {
      val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
        hostActivity.packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        hostActivity.packageManager.getPackageInfo(packageName, 0)
      }
      "${info.versionName} (${info.longVersionCode})"
    }.getOrDefault("未知")
  }

  private fun sourceLabel(source: String): String = when (source) {
    HostSettingsNavigation.sourceHostHookMine -> "我的页"
    HostSettingsNavigation.sourceHostHookAbout -> "关于页"
    HostSettingsNavigation.sourceLsposed -> "LSPosed"
    HostSettingsNavigation.sourceModuleApp -> "模块 App"
    else -> source
  }

  private fun formatTimestamp(value: Long, pattern: String = "yyyy-MM-dd HH:mm:ss"): String {
    if (value <= 0L) return "从未"
    return DateFormat.format(pattern, Date(value)).toString()
  }

  private fun statusBarHeight(): Int {
    val resourceId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (resourceId > 0) context.resources.getDimensionPixelSize(resourceId) else 0
  }

  private fun String.takeWithEllipsis(maxLength: Int): String {
    return if (length <= maxLength) this else take(maxLength) + "..."
  }

  private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

  private companion object {
    const val STATUS_REFRESH_INTERVAL_MS = 1_000L
  }

  private data class Page(
    val title: String,
    val view: View,
    val onVisible: (() -> Unit)? = null,
    val topActionIcon: Int? = null,
    val topActionDescription: String = "",
    val topAction: (() -> Unit)? = null
  )
}
