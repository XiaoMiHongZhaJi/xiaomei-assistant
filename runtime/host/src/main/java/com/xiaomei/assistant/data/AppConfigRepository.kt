package com.xiaomei.assistant.data

import android.content.Context
import android.content.SharedPreferences
import com.xiaomei.assistant.bridge.ModuleSyncServiceClient
import com.xiaomei.assistant.bridge.SyncOrigin
import com.xiaomei.assistant.host.HostSettingsNavigation
import com.xiaomei.assistant.model.AivsAsrBlacklistRule
import com.xiaomei.assistant.model.CustomCommandRule
import com.xiaomei.assistant.model.LlmApiMode
import com.xiaomei.assistant.model.LlmConfig
import com.xiaomei.assistant.model.LlmProvider
import com.xiaomei.assistant.runtime.StartupInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 配置存储。
 *
 * 唯一权威：宿主进程沙箱内的 [AUTHORITATIVE_PREFERENCES_NAME]，由框架的 RemotePreferences 充当跨进程镜像。
 * 模块 App 自身界面只展示激活状态、没有设置入口，因此模块进程不再保存任何配置副本，
 * 只在内存里持有宿主推送过来的只读快照。
 *
 * 历史设计会同时写 host override / local cache / DataStore / 远程镜像四份，读取时再按 updatedAt 决胜，
 * 现在收敛为「宿主唯一权威 + 内存镜像」，并把宿主进程的读取改为内存状态，语音链路热路径不再触达磁盘或跨进程。
 */
class AppConfigRepository(
  private val context: Context
) {
  private object KeyNames {
    const val baseUrlName = "llm.baseUrl"
    const val apiKeyName = "llm.apiKey"
    const val modelName = "llm.model"
    const val providerName = "llm.provider"
    const val apiModeName = "llm.apiMode"
    const val systemPromptName = "llm.systemPrompt"
    const val temperatureName = "llm.temperature"
    const val maxTokensName = "llm.maxTokens"
    const val asrBlacklistEnabledName = "aivs.asrBlacklist.enabled"
    const val asrBlacklistRulesName = "aivs.asrBlacklist.rules"
    const val customCommandEnabledName = "aivs.customCommand.enabled"
    const val customCommandRulesName = "aivs.customCommand.rules"
    const val homeAssistantBaseUrl = "ha.baseUrl"
    const val homeAssistantToken = "ha.token"
    const val memoryEnabledName = "memory.enabled"
    const val hostOverrideEnabledName = "llm.hostOverrideEnabled"
    const val updatedAtName = "llm.updatedAt"
  }

  /**
   * 宿主判定不能只依赖 StartupInfo 的静态标记：模块代码在宿主进程里可能由另一个
   * ClassLoader 加载，读到的是尚未初始化的副本，会被兜底成「模块进程」，从而在宿主里
   * 走进 DataStore 分支导致保存失败。包名是进程级事实，这里以它为准，静态标记只做交叉校验。
   */
  private val inHostProcess: Boolean = resolveInHostProcess(context)

  /** 宿主进程的权威配置：内存即真相，保存后立即生效，同一进程内共享同一份。 */
  private val hostState: MutableStateFlow<LlmConfig> =
    if (inHostProcess) hostStateFor(context) else MutableStateFlow(LlmConfig())

  /**
   * 模块进程的只读配置快照。
   *
   * 模块 App 自身界面只展示激活状态、没有设置入口，所有配置操作都在宿主内完成，
   * 因此配置权威只有宿主一份：这里不再落盘，来源仅有宿主推送或框架镜像，进程结束即丢弃。
   */
  private val moduleState: MutableStateFlow<LlmConfig> = moduleSnapshotFor(context)

  @Volatile
  private var recoveryAttempted = false

  /**
   * 宿主进程直接暴露内存权威状态，语音链路读 [StateFlow.value] 不再有 IO；
   * 模块进程只暴露从宿主拿到的只读快照。
   */
  val config: StateFlow<LlmConfig> = if (inHostProcess) hostState else moduleState

  /**
   * @param origin 这条配置的来源，用于决定是否需要转发给对端进程，避免双向推送形成回环。
   */
  suspend fun save(config: LlmConfig, origin: String = SyncOrigin.LOCAL) {
    if (inHostProcess) {
      saveInHost(config, notifyModule = origin == SyncOrigin.LOCAL)
      return
    }
    saveInModule()
  }

  suspend fun snapshot(): LlmConfig {
    if (inHostProcess) {
      return hostSnapshot()
    }
    return moduleSnapshot(config.value)
  }

  private fun saveInHost(config: LlmConfig, notifyModule: Boolean) {
    hostState.value = config
    val written = writeAuthoritative(context, config)
    // 转发到模块属于尽力而为：模块未安装、服务未就绪都不应影响本地权威保存。
    val relayed = if (notifyModule) {
      runCatching {
        ModuleSyncServiceClient.saveLlmConfig(context, config, SyncOrigin.HOST)
      }.onFailure {
        StartupInfo.log("Config relay threw: ${it.message ?: it.javaClass.simpleName}")
        StartupInfo.log(it)
      }.getOrDefault(false)
    } else {
      false
    }
    StartupInfo.log(
      "Config saved authority=$written relay=$relayed " +
        "provider=${LlmProvider.normalize(config.provider)} " +
        "apiMode=${LlmApiMode.normalize(config.provider, config.apiMode)} ctxPkg=${context.packageName}"
    )
    if (!relayed && notifyModule) {
      StartupInfo.log("Module sync service unavailable; authority copy kept for host process")
    }
  }

  /**
   * 模块进程不再持有配置权威，也不再落盘。
   *
   * 模块界面只展示状态，所有修改都发生在宿主设置页，因此这里直接抛出明确错误：
   * 调用方会看到「请到宿主内修改」，而不是静默提示成功却什么都没保存。
   */
  private fun saveInModule() {
    StartupInfo.log("Config save rejected in module process; host is the only authority")
    throw IllegalStateException("配置只能在小美助手宿主内修改")
  }

  /**
   * 模块进程读取配置：只用宿主推送过来的内存快照，缺失时向框架镜像要一次。
   * 全程不读本地磁盘，避免模块侧出现第二份权威。
   */
  private suspend fun moduleSnapshot(cached: LlmConfig): LlmConfig {
    if (hasConfigValues(cached)) {
      return cached
    }
    val fromMirror = runCatching { readRemoteConfigSnapshot()?.config }.getOrNull()
    if (fromMirror != null) {
      moduleState.value = fromMirror
      return fromMirror
    }
    return cached
  }

  /** 宿主推送配置给模块时调用，只更新内存快照，不落盘。 */
  fun applyHostPushedConfig(config: LlmConfig) {
    moduleState.value = config
  }

  private fun hostSnapshot(): LlmConfig {
    val current = hostState.value
    if (hasConfigValues(current) || recoveryAttempted) {
      return current
    }
    recoveryAttempted = true
    val recovered = runCatching {
      readAuthoritativeSnapshot(context)?.config ?: readRemoteConfigSnapshot()?.config
    }.getOrNull()
    if (recovered == null) {
      return current
    }
    hostState.value = recovered
    writeAuthoritative(context, recovered)
    StartupInfo.log("Config recovered from mirror provider=${recovered.provider}")
    return recovered
  }

  companion object {
    const val REMOTE_PREFERENCES_GROUP = "xiaomei_config"

    /** 同一进程内所有仓库实例共享一份权威内存状态，避免设置页与 Hook 各自持有一份而读到旧值。 */
    private val hostStates = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<LlmConfig>>()

    /** 模块进程的只读快照，同样按进程包名共享一份，保证界面各处读到一致的值。 */
    private val moduleSnapshots = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<LlmConfig>>()

    private fun hostStateFor(context: Context): MutableStateFlow<LlmConfig> {
      return hostStates.computeIfAbsent(context.packageName) {
        MutableStateFlow(loadHostState(context))
      }
    }

    private fun moduleSnapshotFor(context: Context): MutableStateFlow<LlmConfig> {
      return moduleSnapshots.computeIfAbsent(context.packageName) {
        MutableStateFlow(LlmConfig())
      }
    }

    /**
     * 判定当前是否运行在被 Hook 的宿主进程。
     *
     * 不能只看 StartupInfo 的静态标记：模块代码在宿主进程里可能由另一个 ClassLoader 加载，
     * 读到未初始化的副本后被兜底成「模块进程」，就会在宿主里走进 DataStore 分支导致保存失败。
     * 也不能只看包名：设置页会传入包装过的宿主 Activity，其包名未必可信。
     * 因此以「进程名等于宿主包名」为准，静态标记作为进程内已知事实的补充，包名判定兜底。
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

    /**
     * 读取当前进程名。宿主与模块的进程名都是真实包名，因此可以据此判断代码跑在谁的沙箱里。
     */
    private fun currentProcessName(): String? {
      return runCatching {
        val clazz = Class.forName("android.app.ActivityThread")
        val activityThread = clazz.getMethod("currentActivityThread").invoke(null)
        val application = clazz.getMethod("getApplication").invoke(activityThread)
        val context = application as? android.content.Context
        context?.packageName
      }.getOrNull()
        ?: runCatching {
          // API 28+ 提供稳定的进程名获取方式。
          val clazz = Class.forName("android.app.Application")
          val method = clazz.getMethod("getProcessName")
          method.invoke(null) as? String
        }.getOrNull()
    }

    /** 宿主沙箱内的唯一权威存储。 */
    private const val AUTHORITATIVE_PREFERENCES_NAME = "xiaomei_config_authority"

    /** 模块进程本地快速缓存，只服务模块界面。 */
    private const val LOCAL_CACHE_PREFERENCES_NAME = "xiaomei_config_cache"

    /** 旧版宿主覆盖副本，仅用于一次性迁移。 */
    private const val HOST_OVERRIDE_PREFERENCES_NAME = "xiaomei_host_config_override"

    private val json = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }
    private val asrBlacklistRuleListSerializer = ListSerializer(AivsAsrBlacklistRule.serializer())
    private val customCommandRuleListSerializer = ListSerializer(CustomCommandRule.serializer())

    private data class ConfigSnapshot(
      val config: LlmConfig,
      val updatedAt: Long,
      val source: String
    )

    fun writeRemotePreferences(editor: SharedPreferences.Editor, config: LlmConfig): Boolean {
      return writeSharedPreferences(editor, config)
        .commit()
    }

    /**
     * 宿主启动时确定权威配置：在权威副本、历史副本和远程镜像里取最新的一份。
     * 只有确实更新或权威缺失时才落盘，避免每次启动无条件重写。
     */
    private fun loadHostState(context: Context): LlmConfig {
      return runCatching {
        val authority = readAuthoritativeSnapshot(context)
        val legacy = listOfNotNull(
          readHostOverrideSnapshot(context),
          readLocalCacheSnapshot(context)
        ).maxByOrNull { it.updatedAt }
        val remote = runCatching { readRemoteConfigSnapshot() }.getOrNull()

        val newest = listOfNotNull(authority, legacy, remote)
          .maxByOrNull { it.updatedAt }
          ?: return@runCatching LlmConfig()

        if (authority == null || newest.updatedAt > authority.updatedAt) {
          writeAuthoritative(context, newest.config)
          StartupInfo.log("Config adopted into authority from=${newest.source}")
        }
        newest.config
      }.getOrDefault(LlmConfig())
    }

    private fun authoritativePrefs(context: Context): SharedPreferences {
      return context.getSharedPreferences(AUTHORITATIVE_PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private fun readAuthoritativeSnapshot(context: Context): ConfigSnapshot? {
      val prefs = authoritativePrefs(context)
      if (!prefs.getBoolean(KeyNames.hostOverrideEnabledName, false)) {
        return null
      }
      return ConfigSnapshot(
        config = mapSharedPreferencesStatic(prefs),
        updatedAt = prefs.getLong(KeyNames.updatedAtName, 0L),
        source = "authority"
      )
    }

    private fun writeAuthoritative(context: Context, config: LlmConfig): Boolean {
      return writeSharedPreferences(authoritativePrefs(context).edit(), config)
        .putBoolean(KeyNames.hostOverrideEnabledName, true)
        .commit()
    }

    private fun readLocalCacheSnapshot(context: Context): ConfigSnapshot? {
      val prefs = context.getSharedPreferences(LOCAL_CACHE_PREFERENCES_NAME, Context.MODE_PRIVATE)
      if (!prefs.getBoolean(KeyNames.hostOverrideEnabledName, false)) {
        return null
      }
      return ConfigSnapshot(
        config = mapSharedPreferencesStatic(prefs),
        updatedAt = prefs.getLong(KeyNames.updatedAtName, 0L),
        source = "local cache"
      )
    }

    private fun readHostOverrideSnapshot(context: Context): ConfigSnapshot? {
      val prefs = context.getSharedPreferences(HOST_OVERRIDE_PREFERENCES_NAME, Context.MODE_PRIVATE)
      if (!prefs.getBoolean(KeyNames.hostOverrideEnabledName, false)) {
        return null
      }
      return ConfigSnapshot(
        config = mapSharedPreferencesStatic(prefs),
        updatedAt = prefs.getLong(KeyNames.updatedAtName, 0L),
        source = "host override"
      )
    }

    private fun writeSharedPreferences(
      editor: SharedPreferences.Editor,
      config: LlmConfig
    ): SharedPreferences.Editor {
      return editor
        .putString(KeyNames.baseUrlName, config.baseUrl.trim())
        .putString(KeyNames.apiKeyName, config.apiKey.trim())
        .putString(KeyNames.modelName, config.model.trim())
        .putString(KeyNames.providerName, LlmProvider.normalize(config.provider))
        .putString(KeyNames.apiModeName, LlmApiMode.normalize(config.provider, config.apiMode))
        .putString(KeyNames.systemPromptName, config.systemPrompt)
        .putFloat(KeyNames.temperatureName, config.temperature)
        .putInt(KeyNames.maxTokensName, config.maxTokens)
        .putBoolean(KeyNames.asrBlacklistEnabledName, config.asrBlacklistEnabled)
        .putString(KeyNames.asrBlacklistRulesName, encodeAsrBlacklistRules(config.asrBlacklistRules))
        .putBoolean(KeyNames.customCommandEnabledName, config.customCommandEnabled)
        .putString(KeyNames.customCommandRulesName, encodeCustomCommandRules(config.customCommandRules))
        .putString(KeyNames.homeAssistantBaseUrl, config.homeAssistantBaseUrl.trim())
        .putString(KeyNames.homeAssistantToken, config.homeAssistantToken.trim())
        .putBoolean(KeyNames.memoryEnabledName, config.memoryEnabled)
        .putLong(KeyNames.updatedAtName, System.currentTimeMillis())
    }

    private fun mapSharedPreferencesStatic(prefs: SharedPreferences): LlmConfig {
      val defaults = LlmConfig()
      return LlmConfig(
        baseUrl = prefs.getString(KeyNames.baseUrlName, defaults.baseUrl).orEmpty(),
        apiKey = prefs.getString(KeyNames.apiKeyName, "").orEmpty(),
        model = prefs.getString(KeyNames.modelName, defaults.model).orEmpty(),
        provider = LlmProvider.normalize(prefs.getString(KeyNames.providerName, defaults.provider).orEmpty()),
        apiMode = LlmApiMode.normalize(
          prefs.getString(KeyNames.providerName, defaults.provider).orEmpty(),
          prefs.getString(KeyNames.apiModeName, defaults.apiMode).orEmpty()
        ),
        systemPrompt = prefs.getString(KeyNames.systemPromptName, defaults.systemPrompt).orEmpty(),
        temperature = prefs.getFloat(KeyNames.temperatureName, defaults.temperature),
        maxTokens = prefs.getInt(KeyNames.maxTokensName, defaults.maxTokens),
        asrBlacklistEnabled = prefs.getBoolean(KeyNames.asrBlacklistEnabledName, defaults.asrBlacklistEnabled),
        asrBlacklistRules = decodeAsrBlacklistRules(prefs.getString(KeyNames.asrBlacklistRulesName, null)),
        customCommandEnabled = prefs.getBoolean(KeyNames.customCommandEnabledName, defaults.customCommandEnabled),
        customCommandRules = decodeCustomCommandRules(prefs.getString(KeyNames.customCommandRulesName, null)),
        homeAssistantBaseUrl = prefs.getString(KeyNames.homeAssistantBaseUrl, "").orEmpty(),
        homeAssistantToken = prefs.getString(KeyNames.homeAssistantToken, "").orEmpty(),
        memoryEnabled = prefs.getBoolean(KeyNames.memoryEnabledName, defaults.memoryEnabled)
      )
    }

    private fun readRemoteConfigSnapshot(): ConfigSnapshot? {
      val module = StartupInfo.getModule()
      if (module == null) {
        StartupInfo.log("Remote config unavailable because module entry is null")
        return null
      }
      return runCatching {
        val prefs = module.getRemotePreferences(REMOTE_PREFERENCES_GROUP)
        if (!hasConfigValues(prefs)) {
          return@runCatching null
        }
        ConfigSnapshot(
          config = mapSharedPreferencesStatic(prefs),
          updatedAt = prefs.getLong(KeyNames.updatedAtName, 0L),
          source = "remote store"
        )
      }.onFailure {
        StartupInfo.log("Remote config read failed: ${it.message ?: it.javaClass.simpleName}")
        StartupInfo.log(it)
      }.getOrNull()
    }

    /**
     * 模块进程从框架镜像读取宿主权威配置，写入内存快照供模块界面展示。
     *
     * 只读不落盘：模块侧不再保留第二份配置，避免出现「宿主改了、模块还是旧值」的分叉。
     */
    fun applyRemoteConfigurationToMemory(context: Context, prefs: SharedPreferences): Boolean {
      return runCatching {
        if (!hasConfigValues(prefs)) {
          return@runCatching false
        }
        val config = mapSharedPreferencesStatic(prefs)
        moduleSnapshots.computeIfAbsent(context.packageName) {
          MutableStateFlow(LlmConfig())
        }.value = config
        StartupInfo.log("Config mirrored into module memory provider=${config.provider}")
        true
      }.onFailure {
        StartupInfo.log("Config import failed: ${it.message ?: it.javaClass.simpleName}")
      }.getOrDefault(false)
    }

    private fun hasConfigValues(prefs: SharedPreferences): Boolean {
      return prefs.contains(KeyNames.baseUrlName) ||
        prefs.contains(KeyNames.apiKeyName) ||
        prefs.contains(KeyNames.modelName) ||
        prefs.contains(KeyNames.providerName) ||
        prefs.contains(KeyNames.apiModeName) ||
        prefs.contains(KeyNames.asrBlacklistEnabledName) ||
        prefs.contains(KeyNames.asrBlacklistRulesName) ||
        prefs.contains(KeyNames.customCommandEnabledName) ||
        prefs.contains(KeyNames.customCommandRulesName) ||
        prefs.contains(KeyNames.homeAssistantBaseUrl) ||
        prefs.contains(KeyNames.homeAssistantToken) ||
        prefs.contains(KeyNames.memoryEnabledName)
    }

    private fun hasConfigValues(config: LlmConfig): Boolean {
      val defaults = LlmConfig()
      return config.apiKey.isNotBlank() ||
        config.baseUrl != defaults.baseUrl ||
        config.model != defaults.model
    }

    private fun encodeAsrBlacklistRules(rules: List<AivsAsrBlacklistRule>): String {
      return json.encodeToString(asrBlacklistRuleListSerializer, rules)
    }

    private fun decodeAsrBlacklistRules(raw: String?): List<AivsAsrBlacklistRule> {
      if (raw.isNullOrBlank()) {
        return emptyList()
      }
      return runCatching {
        json.decodeFromString(asrBlacklistRuleListSerializer, raw)
      }.getOrDefault(emptyList())
    }

    private fun encodeCustomCommandRules(rules: List<CustomCommandRule>): String {
      return json.encodeToString(customCommandRuleListSerializer, rules)
    }

    private fun decodeCustomCommandRules(raw: String?): List<CustomCommandRule> {
      if (raw.isNullOrBlank()) {
        return emptyList()
      }
      return runCatching {
        json.decodeFromString(customCommandRuleListSerializer, raw)
      }.getOrDefault(emptyList())
    }
  }
}
