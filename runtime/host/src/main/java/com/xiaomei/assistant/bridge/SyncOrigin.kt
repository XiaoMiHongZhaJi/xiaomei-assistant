package com.xiaomei.assistant.bridge

/**
 * 配置同步的来源标记。
 *
 * 配置是单向的：宿主是唯一权威，改完只向下推给模块做只读快照。
 * 保留来源标记是为了让接收端知道这条配置「来自本机界面」还是「来自宿主转发」，
 * 从而避免应用侧再次回推形成回环。
 */
object SyncOrigin {
  /** 当前进程内的界面或业务直接发起的保存，需要同步给对端。 */
  const val LOCAL = "local"

  /** 来自宿主进程的转发。 */
  const val HOST = "host"
}
