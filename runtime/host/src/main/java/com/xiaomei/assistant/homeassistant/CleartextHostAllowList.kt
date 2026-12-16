package com.xiaomei.assistant.homeassistant

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 明文 HTTP 主机白名单。
 *
 * 宿主应用未在 manifest 中开启 usesCleartextTraffic，默认禁止明文 HTTP 连接；
 * Home Assistant 通常部署在局域网 `http://` 地址上，请求会被
 * `android.security.NetworkSecurityPolicy` 拦下。
 *
 * 这里只登记 HaClient 真正请求过的主机，由 [com.xiaomei.assistant.xposed.CleartextTrafficHook]
 * 对这些主机放行，宿主自身的其它明文请求不受影响。
 */
object CleartextHostAllowList {
  private val hosts: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

  /** 登记一个即将请求的主机，需在发起请求前调用。 */
  fun allow(host: String?) {
    normalize(host)?.let { hosts.add(it) }
  }

  /** 该主机是否属于本模块需要放行的范围。 */
  fun isAllowed(host: String?): Boolean {
    val normalized = normalize(host) ?: return false
    return hosts.contains(normalized)
  }

  /** 是否已有登记主机，供无法取得主机名的兜底判断使用。 */
  fun hasAny(): Boolean = hosts.isNotEmpty()

  private fun normalize(host: String?): String? {
    return host?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
  }
}
