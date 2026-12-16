package com.xiaomei.assistant.homeassistant

import android.annotation.SuppressLint
import android.net.Uri
import com.xiaomei.assistant.model.CustomCommandRule
import com.xiaomei.assistant.model.LlmConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Home Assistant 实体快照, 只保留指令执行需要的字段。 */
data class HaEntity(
  val entityId: String,
  val state: String,
  val friendlyName: String,
  val unit: String,
  val attributes: Map<String, String>,
  val lastUpdated: String = ""
) {
  val domain: String get() = entityId.substringBefore('.', "")

  /** 展示名优先用 friendly_name, 缺失时退回 entity_id。 */
  val displayName: String get() = friendlyName.ifBlank { entityId }

  /** 带单位的当前值, 例如 26 °C。 */
  val displayState: String
    get() = when {
      state.isBlank() -> ""
      unit.isBlank() -> state
      unit == "°C" || unit == "°F" -> "$state$unit"
      else -> "$state $unit"
    }
}

/** 服务调用结果。[message] 是给用户看的短句, [detail] 留给日志与历史记录。 */
data class HaCallResult(
  val success: Boolean,
  val message: String,
  val detail: String = ""
)

/** 读取实体的结果, 读取失败时 [message] 可直接作为兜底语音文案。 */
data class HaReadResult(
  val success: Boolean,
  val entity: HaEntity? = null,
  val message: String,
  val detail: String = ""
)

/**
 * Home Assistant REST API 客户端。
 *
 * 端点与认证按官方文档实现（默认端口 8123, `Authorization: Bearer <token>`）: 
 * - `GET /api/states` 列出全部实体
 * - `GET /api/states/<entity_id>` 读取单个实体
 * - `POST /api/services/<domain>/<service>` 调用动作
 */
@OptIn(ExperimentalSerializationApi::class)
@SuppressLint("UnsafeOptInUsageError")
object HaClient {

  /**
   * 超时必须短于语音侧 REPLY_DELAY_TIMEOUT_MS（6 秒）, 否则官方回复会先被放行走掉, 
   * 读取结果来不及替换。本地局域网请求通常几十毫秒即可返回。
   */
  private const val HTTP_TIMEOUT_SECONDS = 4L

  private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
  }

  private val client: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .writeTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    .build()

  private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

  /** 配置是否足以发起请求。 */
  fun isConfigured(config: LlmConfig): Boolean {
    return normalizeBaseUrl(config.homeAssistantBaseUrl).isNotBlank() && config.homeAssistantToken.isNotBlank()
  }

  /**
   * 规范化用户填写的地址: 允许只填 IP:端口, 自动补 http://, 并去掉结尾斜杠。
   */
  fun normalizeBaseUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) {
      return ""
    }
    val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
      trimmed
    } else {
      "http://$trimmed"
    }
    return withScheme.trimEnd('/')
  }

  /** 拉取全部实体, 用于设置界面的对象选择列表。 */
  suspend fun listEntities(config: LlmConfig): Result<List<HaEntity>> = withContext(Dispatchers.IO) {
    runCatching {
      val body = executeGet(config, "/api/states")
      val array = json.parseToJsonElement(body) as? JsonArray
        ?: error("响应格式不是实体数组")
      array.mapNotNull { element ->
        (element as? JsonObject)?.let { parseEntity(it) }
      }.sortedBy { it.entityId }
    }
  }

  /** 探测连接是否可用, 返回一句给用户看的结论。 */
  suspend fun probe(config: LlmConfig): String = withContext(Dispatchers.IO) {
    val base = normalizeBaseUrl(config.homeAssistantBaseUrl)
    if (base.isBlank()) {
      return@withContext "请先填写 Home Assistant 地址"
    }
    if (config.homeAssistantToken.isBlank()) {
      return@withContext "请先填写长期访问令牌"
    }
    runCatching {
      executeGet(config, "/api/")
    }.fold(
      onSuccess = { "连接成功: $base" },
      onFailure = { "连接失败: ${describeError(it)}" }
    )
  }

  /** 读取单个实体状态。 */
  suspend fun readEntity(config: LlmConfig, entityId: String): HaReadResult = withContext(Dispatchers.IO) {
    if (entityId.isBlank()) {
      return@withContext HaReadResult(false, message = "未选择要读取的对象")
    }
    runCatching {
      val body = executeGet(config, "/api/states/$entityId")
      val obj = json.parseToJsonElement(body) as? JsonObject
        ?: error("响应格式不是实体对象")
      val entity = parseEntity(obj) ?: error("实体数据缺少 entity_id")
      entity
    }.fold(
      onSuccess = { entity ->
        HaReadResult(success = true, entity = entity, message = entity.displayState, detail = entity.state)
      },
      onFailure = { error ->
        HaReadResult(success = false, message = "读取失败", detail = describeError(error))
      }
    )
  }

  /** 调用动作, 例如 button/press、switch/turn_on、shell_command/wake_win。 */
  suspend fun callService(config: LlmConfig, rule: CustomCommandRule): HaCallResult = withContext(Dispatchers.IO) {
    val domain = rule.haDomain.trim()
    val service = rule.haService.trim()
    if (domain.isBlank() || service.isBlank()) {
      return@withContext HaCallResult(false, "动作配置不完整")
    }
    runCatching {
      val payload = buildServicePayload(rule)
      val body = executePost(config, "/api/services/$domain/$service", payload)
      body
    }.fold(
      onSuccess = { body ->
        HaCallResult(success = true, message = "已执行", detail = body.take(500))
      },
      onFailure = { error ->
        HaCallResult(success = false, message = "执行失败", detail = describeError(error))
      }
    )
  }

  /**
   * 渲染读取类指令的语音文案。
   *
   * 模板支持 {name}、{state}、{unit}、{input}, 以及任意属性名占位（例如 {battery}）；
   * 模板为空时用「名称 当前值+单位」。
   */
  fun renderReadReply(rule: CustomCommandRule, entity: HaEntity, input: String): String {
    val template = rule.replyTemplate.trim()
    if (template.isBlank()) {
      return "${entity.displayName} ${entity.displayState}".trim()
    }
    var text = template
      .replace("{name}", entity.displayName)
      .replace("{state}", entity.state)
      .replace("{unit}", entity.unit)
      .replace("{input}", input)
    entity.attributes.forEach { (key, value) ->
      text = text.replace("{$key}", value)
    }
    return text.trim()
  }

  private fun buildServicePayload(rule: CustomCommandRule): String {
    val raw = rule.haServiceData.trim()
    val base = if (raw.isBlank()) {
      buildJsonObject { }
    } else {
      runCatching {
        json.parseToJsonElement(raw) as? JsonObject
      }.getOrNull() ?: buildJsonObject { }
    }
    val merged = buildJsonObject {
      base.forEach { (key, value) -> put(key, value) }
      if (rule.haEntityId.isNotBlank() && !base.containsKey("entity_id")) {
        put("entity_id", rule.haEntityId)
      }
    }
    return merged.toString()
  }

  private fun executeGet(config: LlmConfig, path: String): String {
    val url = normalizeBaseUrl(config.homeAssistantBaseUrl) + path
    CleartextHostAllowList.allow(Uri.parse(url).host)
    val request = Request.Builder()
      .url(url)
      .header("Authorization", "Bearer ${config.homeAssistantToken.trim()}")
      .header("Content-Type", "application/json")
      .get()
      .build()
    return execute(request)
  }

  private fun executePost(config: LlmConfig, path: String, payload: String): String {
    val url = normalizeBaseUrl(config.homeAssistantBaseUrl) + path
    CleartextHostAllowList.allow(Uri.parse(url).host)
    val request = Request.Builder()
      .url(url)
      .header("Authorization", "Bearer ${config.homeAssistantToken.trim()}")
      .header("Content-Type", "application/json")
      .post(payload.toRequestBody(jsonMediaType))
      .build()
    return execute(request)
  }

  private fun execute(request: Request): String {
    client.newCall(request).execute().use { response ->
      val body = response.body?.string().orEmpty()
      if (!response.isSuccessful) {
        val reason = when (response.code) {
          401 -> "令牌无效或已过期"
          404 -> "对象不存在"
          else -> "HTTP ${response.code}"
        }
        throw IOException("$reason${body.take(200).let { if (it.isBlank()) "" else ": $it" }}")
      }
      return body
    }
  }

  private fun parseEntity(obj: JsonObject): HaEntity? {
    val entityId = obj["entity_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (entityId.isBlank()) {
      return null
    }
    val state = obj["state"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val attributes = (obj["attributes"] as? JsonObject) ?: JsonObject(emptyMap())
    val flat = attributes.mapValues { (_, value) -> attributeText(value) }
    return HaEntity(
      entityId = entityId,
      state = state,
      friendlyName = flat["friendly_name"].orEmpty(),
      unit = flat["unit_of_measurement"].orEmpty(),
      attributes = flat,
      lastUpdated = obj["last_updated"]?.jsonPrimitive?.contentOrNull.orEmpty()
    )
  }

  private fun attributeText(element: JsonElement): String {
    return if (element is JsonPrimitive) {
      element.contentOrNull.orEmpty()
    } else {
      element.toString()
    }
  }

  private fun describeError(error: Throwable): String {
    val message = error.message.orEmpty()
    return when {
      message.contains("Cleartext", ignoreCase = true) ||
        message.contains("cleartext", ignoreCase = true) ->
        "宿主禁止明文 HTTP, 请确认地址为 http:// 且已重装模块后重启宿主应用"
      error is IOException -> message.ifBlank { "网络不可达" }
      else -> message.ifBlank { error.javaClass.simpleName }
    }
  }
}
