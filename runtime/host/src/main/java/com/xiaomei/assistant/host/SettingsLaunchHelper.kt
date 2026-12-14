package com.xiaomei.assistant.host

import android.content.Context
import android.content.Intent
import android.os.Bundle

object SettingsLaunchHelper {
  fun createHostSettingsContainerIntent(
    context: Context,
    entrySource: String = HostSettingsNavigation.sourceHostHook,
    entryTarget: String = HostSettingsNavigation.targetSettingsMain,
    sessionId: String? = null
  ): Intent {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(HostSettingsNavigation.hostPackageName)
      ?: Intent(Intent.ACTION_MAIN).setPackage(HostSettingsNavigation.hostPackageName).addCategory(Intent.CATEGORY_LAUNCHER)
    return launchIntent
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      .putExtra(HostSettingsNavigation.extraOpenEmbeddedSettings, true)
      .putNavigationExtras(entrySource, entryTarget, sessionId)
  }

  fun createHostSettingsContainerIntent(context: Context, extras: Bundle?): Intent {
    val entrySource = extras?.getString(HostSettingsNavigation.extraEntrySource) ?: HostSettingsNavigation.sourceModuleApp
    val entryTarget = extras?.getString(HostSettingsNavigation.extraEntryTarget) ?: HostSettingsNavigation.targetSettingsMain
    val sessionId = extras?.getString(HostSettingsNavigation.extraSessionId)
    return createHostSettingsContainerIntent(context, entrySource, entryTarget, sessionId)
  }

  private fun Intent.putNavigationExtras(entrySource: String, entryTarget: String, sessionId: String?): Intent {
    putExtra(HostSettingsNavigation.extraEntrySource, entrySource)
    putExtra(HostSettingsNavigation.extraEntryTarget, entryTarget)
    if (!sessionId.isNullOrBlank()) {
      putExtra(HostSettingsNavigation.extraSessionId, sessionId)
    }
    return this
  }
}
