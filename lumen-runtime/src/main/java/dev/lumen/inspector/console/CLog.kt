package dev.lumen.inspector.console

import dev.lumen.common.LogRedirector
import dev.lumen.inspector.helper.ChromePeerManager
import dev.lumen.inspector.jsonrpc.JsonRpcPeer
import dev.lumen.inspector.protocol.module.Console
import org.json.JSONObject

/**
 * Lumen's own messages in Chrome's Console, such as a storage edit it refused. They go out as
 * `Log.entryAdded`: current Chrome has no Console domain and drops `Console.messageAdded`.
 */
object CLog {
  private const val TAG = "CLog"

  /** `Log.LogEntry` sources; any other `Console.MessageSource` is reported as `other`. */
  private val LOG_SOURCES = setOf(
    "xml", "javascript", "network", "storage", "appcache", "rendering", "security",
    "deprecation", "worker", "violation", "intervention", "recommendation", "other",
  )

  @JvmStatic
  fun writeToConsole(
    peers: ChromePeerManager,
    level: Console.MessageLevel,
    source: Console.MessageSource,
    text: String,
  ) {
    LogRedirector.d(TAG, text) // a suppressed tag: logcat only, not Console a second time
    peers.sendNotificationToPeers("Log.entryAdded", entryAdded(level, source, text))
  }

  /** To the one peer whose request this answers. */
  @JvmStatic
  fun writeToConsole(
    peer: JsonRpcPeer,
    level: Console.MessageLevel,
    source: Console.MessageSource,
    text: String,
  ) {
    LogRedirector.d(TAG, text)
    peer.invokeMethod("Log.entryAdded", entryAdded(level, source, text), null)
  }

  @JvmStatic
  fun entryAdded(level: Console.MessageLevel, source: Console.MessageSource, text: String): JSONObject {
    val logLevel = when (level) {
      Console.MessageLevel.ERROR -> "error"
      Console.MessageLevel.WARNING -> "warning"
      Console.MessageLevel.DEBUG -> "verbose"
      Console.MessageLevel.LOG -> "info"
    }
    val entry = JSONObject()
      .put("source", source.protocolValue.takeIf { it in LOG_SOURCES } ?: "other")
      .put("level", logLevel)
      .put("text", text)
      .put("timestamp", System.currentTimeMillis().toDouble())
    return JSONObject().put("entry", entry)
  }
}
