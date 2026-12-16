package com.xiaomei.assistant.xposed

import android.annotation.SuppressLint
import android.security.NetworkSecurityPolicy
import com.xiaomei.assistant.homeassistant.CleartextHostAllowList
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers

/**
 * 放行 Home Assistant 的明文 HTTP 请求。
 *
 * 宿主应用没有开启 usesCleartextTraffic，Android 会通过
 * `android.security.NetworkSecurityPolicy#isCleartextTrafficPermitted(String)` 拒绝
 * `http://` 连接。这里只对 [CleartextHostAllowList] 登记过的主机返回 true，
 * 宿主自身的其它明文请求仍然按原策略拦截。
 */
class CleartextTrafficHook : HostHook {
  override val name: String = "CleartextTrafficHook"

  override fun install(context: HookContext): Boolean {
    if (context.processName != TargetPackages.MI_HEALTH &&
      context.processName != TargetPackages.MI_HEALTH_DEVICE
    ) {
      return false
    }
    val byHost = hookHostAwarePolicy()
    // 精确钩子可用时不再放开全局开关，避免扩大宿主自身的明文请求范围。
    val global = if (byHost) false else hookGlobalPolicy()
    HookLog.i("Install cleartext hook byHost=$byHost global=$global process=${context.processName}")
    return byHost || global
  }

  /** 主判断：OkHttp 在发起连接前会带主机名询问该策略。 */
  @SuppressLint("DiscouragedPrivateApi")
  private fun hookHostAwarePolicy(): Boolean {
    return runCatching {
      XposedHelpers.findAndHookMethod(
        NetworkSecurityPolicy::class.java,
        "isCleartextTrafficPermitted",
        String::class.java,
        object : XC_MethodHook() {
          override fun afterHookedMethod(param: MethodHookParam) {
            if (param.result == true) {
              return
            }
            val host = param.args.firstOrNull() as? String
            if (CleartextHostAllowList.isAllowed(host)) {
              param.result = true
            }
          }
        }
      )
      true
    }.onFailure {
      HookLog.w("Hook isCleartextTrafficPermitted(host) failed", it)
    }.getOrDefault(false)
  }

  /** 兜底：部分网络库只查全局开关。 */
  private fun hookGlobalPolicy(): Boolean {
    return runCatching {
      XposedHelpers.findAndHookMethod(
        NetworkSecurityPolicy::class.java,
        "isCleartextTrafficPermitted",
        object : XC_MethodHook() {
          override fun afterHookedMethod(param: MethodHookParam) {
            if (param.result == true) {
              return
            }
            if (CleartextHostAllowList.hasAny()) {
              param.result = true
            }
          }
        }
      )
      true
    }.onFailure {
      HookLog.w("Hook isCleartextTrafficPermitted() failed", it)
    }.getOrDefault(false)
  }
}
