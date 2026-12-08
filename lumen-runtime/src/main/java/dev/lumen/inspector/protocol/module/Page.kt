package dev.lumen.inspector.protocol.module

import android.os.Process
import dev.lumen.common.ProcessUtil
import dev.lumen.inspector.console.CLog
import dev.lumen.inspector.jsonrpc.JsonRpcPeer
import dev.lumen.inspector.jsonrpc.JsonRpcResult
import dev.lumen.inspector.jsonrpc.RawJsonResult
import dev.lumen.inspector.protocol.ChromeDevtoolsDomain
import dev.lumen.inspector.protocol.ChromeDevtoolsMethod
import dev.lumen.json.annotation.JsonValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * CDP `Page`: one synthetic `lumen://<process>` frame so the frontend's init path (resource
 * tree, navigation history, storage key) resolves. Emulation / screencast calls fall through
 * to the dispatcher's stub ack. Class simple name must stay `Page`.
 */
class Page : ChromeDevtoolsDomain {

  @ChromeDevtoolsMethod
  fun enable(peer: JsonRpcPeer, params: JSONObject?) {
    // Under lumen-proxy.sh each app restart replays Page.enable to the new process, and the
    // window still has the old process's context: drop it first, or the Console's context
    // menu gains another "top" per restart. Chrome ignores an id it does not have. Not
    // Runtime.executionContextsCleared: unless Preserve log is on, that clears the Console,
    // and the old process's logs with it.
    peer.invokeMethod(
      "Runtime.executionContextDestroyed",
      JSONObject().put("executionContextId", CONTEXT_ID).put("executionContextUniqueId", CONTEXT_UNIQUE_ID),
      null,
    )
    // The Console's execution context, shaped like V8's. Chrome parses `origin` as a URL and
    // drops the context when it is missing, and then Console input is never evaluated (no
    // ws commands). auxData ties it to the lumen:// frame as that frame's default context.
    val context = JSONObject()
      .put("id", CONTEXT_ID)
      .put("origin", selfUrl())
      .put("name", "")
      .put("uniqueId", CONTEXT_UNIQUE_ID)
      .put("auxData", JSONObject().put("isDefault", true).put("type", "default").put("frameId", FRAME_ID))
    peer.invokeMethod("Runtime.executionContextCreated", JSONObject().put("context", context), null)
    // Which process this window shows; under lumen-proxy.sh it repeats for each restart.
    val banner = "Lumen attached to ${ProcessUtil.getProcessName()} (pid ${Process.myPid()})"
    peer.invokeMethod(
      "Log.entryAdded",
      CLog.entryAdded(Console.MessageLevel.LOG, Console.MessageSource.OTHER, banner),
      null,
    )
  }

  @ChromeDevtoolsMethod
  fun getResourceTree(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    // One lumen:// frame so storageKey matches Storage.getStorageKeyForFrame.
    val url = selfUrl()
    val frame = JSONObject()
      .put("id", FRAME_ID)
      .put("loaderId", "1")
      .put("name", "Lumen")
      .put("url", url)
      .put("securityOrigin", url)
      .put("mimeType", "text/plain")
    return result("frameTree", JSONObject().put("frame", frame).put("resources", JSONArray()))
  }

  /** Live preview is unsupported: JPEG encoding every frame races Compose / hardware bitmaps. */
  @ChromeDevtoolsMethod
  fun canScreencast(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult =
    result("result", false)

  @ChromeDevtoolsMethod
  fun hasTouchInputs(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult =
    result("result", false)

  /** Chrome fills the back/forward buttons from this on every session start. */
  @ChromeDevtoolsMethod
  fun getNavigationHistory(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val entry = JSONObject()
      .put("id", 0)
      .put("url", selfUrl())
      .put("userTypedURL", selfUrl())
      .put("title", ProcessUtil.getProcessName())
      .put("transitionType", "typed")
    return RawJsonResult(JSONObject().put("currentIndex", 0).put("entries", JSONArray().put(entry)))
  }

  /** Acknowledged with a fixed id; there is no JS context to run init scripts in. */
  @ChromeDevtoolsMethod
  fun addScriptToEvaluateOnNewDocument(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult =
    result("identifier", "lumen-noop-script")

  enum class ResourceType(private val protocolValue: String) {
    DOCUMENT("Document"),
    STYLESHEET("Stylesheet"),
    IMAGE("Image"),
    FONT("Font"),
    SCRIPT("Script"),
    XHR("XHR"),
    WEBSOCKET("WebSocket"),
    OTHER("Other");

    @JsonValue
    fun getProtocolValue(): String = protocolValue
  }

  private companion object {
    const val FRAME_ID = "1"
    const val CONTEXT_ID = 1
    const val CONTEXT_UNIQUE_ID = "lumen-1"

    fun selfUrl(): String = "lumen://" + ProcessUtil.getProcessName()

    fun result(key: String, value: Any): JsonRpcResult = RawJsonResult(JSONObject().put(key, value))
  }
}
