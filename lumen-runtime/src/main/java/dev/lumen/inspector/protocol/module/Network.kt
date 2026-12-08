package dev.lumen.inspector.protocol.module

import dev.lumen.common.LogRedirector
import dev.lumen.inspector.jsonrpc.DisconnectReceiver
import dev.lumen.inspector.jsonrpc.JsonRpcException
import dev.lumen.inspector.jsonrpc.JsonRpcPeer
import dev.lumen.inspector.jsonrpc.JsonRpcResult
import dev.lumen.inspector.jsonrpc.protocol.JsonRpcError
import dev.lumen.inspector.network.NetworkPeerManager
import dev.lumen.inspector.network.WsFrameNetworkRows
import dev.lumen.inspector.protocol.ChromeDevtoolsDomain
import dev.lumen.inspector.protocol.ChromeDevtoolsMethod
import dev.lumen.json.annotation.JsonProperty
import dev.lumen.store.EventStore
import dev.lumen.store.NetworkRecord
import dev.lumen.store.WsFrame
import org.json.JSONObject
import java.io.IOException
import java.nio.channels.NotYetConnectedException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * CDP Network domain driven by [EventStore].
 * On enable, replays this launch in the background ([dev.lumen.store.NetworkArchive.replay])
 * while live events stream (live push still originates from
 * [dev.lumen.inspector.network.NetworkEventReporterImpl] and [dev.lumen.okhttp.LumenInterceptor]).
 */
class Network(
  private val store: EventStore,
) : ChromeDevtoolsDomain {

  private val peerManager: NetworkPeerManager = NetworkPeerManager.getOrCreateInstance()

  /**
   * Replays run here, not on the connection's read loop: a long launch takes seconds, and
   * every other DevTools request on the connection would wait behind it.
   */
  private val replayExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "lumen-net-replay").apply { isDaemon = true }
  }

  /** Cancel flag of each peer's replay that has not finished yet. */
  private val replays = ConcurrentHashMap<JsonRpcPeer, AtomicBoolean>()

  @ChromeDevtoolsMethod
  fun enable(peer: JsonRpcPeer, params: JSONObject?) {
    // Chrome re-calls Network.enable during Target attach on the same connection.
    // Replay only on a peer's first enable: a second pass would duplicate every
    // row, and a second webSocketCreated resets the Messages tab. Network.disable
    // unregisters the peer, so a later enable replays again.
    val firstPeer = peerManager.addPeer(peer)
    dev.lumen.common.LogRedirector.i(
      "LumenCDP",
      "Network.enable firstPeer=$firstPeer session=${peer.sessionId} peers=${peerManager.copyReceivingPeers().size}",
    )
    if (!firstPeer) {
      return
    }
    startReplay(peer)
  }

  @ChromeDevtoolsMethod
  fun disable(peer: JsonRpcPeer, params: JSONObject?) {
    replays.remove(peer)?.set(true)
    peerManager.removePeer(peer)
  }

  @ChromeDevtoolsMethod
  fun setUserAgentOverride(peer: JsonRpcPeer, params: JSONObject?) {
  }

  @ChromeDevtoolsMethod
  fun setCacheDisabled(peer: JsonRpcPeer, params: JSONObject?) {
  }

  @ChromeDevtoolsMethod
  fun setBypassServiceWorker(peer: JsonRpcPeer, params: JSONObject?) {
  }

  @ChromeDevtoolsMethod
  fun emulateNetworkConditions(peer: JsonRpcPeer, params: JSONObject?) {
  }

  /**
   * Chrome's throttling menu, also sent on attach. Lumen does not slow OkHttp down, so it says
   * so: the frontend reads `ruleIds` from a success reply (an empty `{}` made it throw) and
   * quietly skips this error.
   */
  @ChromeDevtoolsMethod
  fun emulateNetworkConditionsByRule(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    throw JsonRpcException(
      JsonRpcError(JsonRpcError.ErrorCode.SERVER_ERROR, "Lumen does not emulate network conditions", null),
    )
  }

  @ChromeDevtoolsMethod
  fun setAcceptedEncodings(peer: JsonRpcPeer, params: JSONObject?) {
  }

  @ChromeDevtoolsMethod
  fun canEmulateNetworkConditions(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    return BooleanResult(false)
  }

  @ChromeDevtoolsMethod
  fun canClearBrowserCache(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    return BooleanResult(false)
  }

  @ChromeDevtoolsMethod
  fun canClearBrowserCookies(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    return BooleanResult(false)
  }

  @ChromeDevtoolsMethod
  fun getRequestPostData(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val requestId = params?.optString("requestId").orEmpty()
    val rec = store.network.find(requestId)
    return PostDataResult(rec?.let { store.network.requestBody(it) } ?: "")
  }

  class BooleanResult(
    @JvmField @JsonProperty val result: Boolean,
  ) : JsonRpcResult

  class PostDataResult(
    @JvmField @JsonProperty val postData: String,
  ) : JsonRpcResult

  @ChromeDevtoolsMethod
  fun getResponseBody(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val requestId = params?.optString("requestId").orEmpty()
    transcriptBody(requestId)?.let { payload ->
      return GetResponseBodyResponse().also {
        it.body = payload
        it.base64Encoded = false
      }
    }
    // Never throw — Chrome's Network panel calls this optimistically and a
    // JSON-RPC error is noisy. find() also covers rows memory has dropped and,
    // with the adb sidecar, rows an earlier launch left in the window.
    store.network.find(requestId)?.let { store.network.readBody(it) }?.let { body ->
      return GetResponseBodyResponse().also {
        it.body = body.first
        it.base64Encoded = body.second
      }
    }
    return GetResponseBodyResponse().also {
      it.body = ""
      it.base64Encoded = false
    }
  }

  /**
   * Network panel Search (Ctrl/Cmd+F) calls this once per request. A stub `{}`
   * makes Chrome treat every body as a non-match, so "find this field in all
   * responses" appears broken.
   */
  @ChromeDevtoolsMethod
  fun searchInResponseBody(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val requestId = params?.optString("requestId").orEmpty()
    val query = params?.optString("query").orEmpty()
    val caseSensitive = params?.optBoolean("caseSensitive", false) ?: false
    val isRegex = params?.optBoolean("isRegex", false) ?: false
    val result = SearchInResponseBodyResponse()
    if (requestId.isEmpty() || query.isEmpty()) {
      return result
    }
    val haystack = collectSearchableText(requestId)
    result.result = findMatches(haystack, query, caseSensitive, isRegex)
    return result
  }

  private fun transcriptBody(requestId: String): String? {
    val parentId = WsFrameNetworkRows.parentRequestId(requestId) ?: return null
    val record = store.network.get(parentId) ?: return null
    return WsFrameNetworkRows.buildTranscript(record).takeIf { it.isNotEmpty() }
  }

  private fun collectSearchableText(requestId: String): String {
    transcriptBody(requestId)?.let { return it }
    val record = store.network.find(requestId) ?: return ""
    val chunks = ArrayList<String>()
    // Binary bodies come back base64; searching their encoding finds nothing useful.
    store.network.readBody(record)?.let { (body, base64) ->
      if (!base64 && body.isNotEmpty()) chunks.add(body)
    }
    store.network.requestBody(record)?.takeIf { it.isNotEmpty() }?.let { chunks.add(it) }
    record.wsFrames.snapshot().forEach { frame ->
      if (frame.payload.isNotEmpty()) {
        chunks.add(frame.payload)
      }
    }
    return chunks.joinToString("\n")
  }

  private fun findMatches(
    text: String,
    query: String,
    caseSensitive: Boolean,
    isRegex: Boolean,
  ): List<SearchMatch> {
    if (text.isEmpty()) return emptyList()
    val matcher: (String) -> Boolean = if (isRegex) {
      val flags = if (caseSensitive) 0 else Pattern.CASE_INSENSITIVE
      val pattern = try {
        Pattern.compile(query, flags)
      } catch (_: PatternSyntaxException) {
        return emptyList()
      }
      ({ line -> pattern.matcher(line).find() })
    } else if (caseSensitive) {
      ({ line -> line.contains(query) })
    } else {
      ({ line -> line.contains(query, ignoreCase = true) })
    }
    val matches = ArrayList<SearchMatch>()
    val lines = text.split('\n')
    for (i in lines.indices) {
      val line = lines[i]
      if (matcher(line)) {
        val match = SearchMatch()
        match.lineNumber = i.toDouble()
        match.lineContent = if (line.length > 1_000) line.substring(0, 1_000) + "…" else line
        matches.add(match)
        if (matches.size >= 200) break
      }
    }
    return matches
  }

  /** Replays this launch to [peer] in the background; live events keep flowing meanwhile. */
  private fun startReplay(peer: JsonRpcPeer) {
    val cancelled = AtomicBoolean(false)
    replays.put(peer, cancelled)?.set(true)
    peer.registerDisconnectReceiver(DisconnectReceiver { cancelled.set(true) })
    try {
      replayExecutor.execute {
        try {
          store.network.replay { record ->
            if (cancelled.get()) throw ReplayCancelled()
            replayRecord(peer, record)
          }
        } catch (_: ReplayCancelled) {
        } catch (_: NotYetConnectedException) {
          // DevTools went away mid-replay.
        } catch (t: Throwable) {
          LogRedirector.w("LumenCDP", "network replay failed", t)
        } finally {
          replays.remove(peer, cancelled)
        }
      }
    } catch (_: RejectedExecutionException) {
    }
  }

  /** Unwinds a replay whose peer disabled Network or disconnected. */
  private class ReplayCancelled : RuntimeException() {
    override fun fillInStackTrace(): Throwable = this
  }

  private fun replayRecord(peer: JsonRpcPeer, record: NetworkRecord) {
    if (record.isWebSocket || record.resourceType.equals("WebSocket", ignoreCase = true)) {
      // Skip handshake attempts that never opened — they used to flood
      // Chrome's Network list with empty WebSocket rows. A socket read back
      // from disk has no frames left, only their count (Socket.IO polling
      // sessions never get a 101).
      if (record.statusCode == 101 || !record.wsFrames.isEmpty() || record.wsFrameCount > 0) {
        emitWebSocketReplay(peer, record)
      }
      return
    }
    emitRequestWillBeSent(peer, record)
    if (record.statusCode != null) {
      emitResponseReceived(peer, record)
      if (record.failedReason != null) {
        emitLoadingFailed(peer, record)
      } else if (record.finishedAtMs != null) {
        emitLoadingFinished(peer, record)
      }
    } else if (record.failedReason != null) {
      emitLoadingFailed(peer, record)
    }
  }

  /** Replay handshake plus archived frames (same payloads the live panel would have shown). */
  private fun emitWebSocketReplay(peer: JsonRpcPeer, record: NetworkRecord) {
    val ts = record.startedAtMonotonicMs / 1000.0
    // Skip a second webSocketCreated: Chrome 151 always constructs a fresh
    // NetworkRequest and the Messages tab stays bound to the empty one.
    if (peer.markWsCreated(record.requestId)) {
      peer.invokeMethod(
        "Network.webSocketCreated",
        WebSocketCreatedParams().also {
          it.requestId = record.requestId
          it.url = record.url
        },
        null,
      )
      peer.invokeMethod(
        "Network.webSocketWillSendHandshakeRequest",
        WebSocketWillSendHandshakeRequestParams().also {
          it.requestId = record.requestId
          it.timestamp = ts
          it.wallTime = record.startedAtMs / 1000.0
          it.request = WebSocketRequest().also { req ->
            req.headers = headersJson(record.requestHeaders)
          }
        },
        null,
      )
      if (record.statusCode != null) {
        peer.invokeMethod(
          "Network.webSocketHandshakeResponseReceived",
          WebSocketHandshakeResponseReceivedParams().also {
            it.requestId = record.requestId
            it.timestamp = ts + 0.001
            it.response = WebSocketResponse().also { resp ->
              resp.status = record.statusCode ?: 0
              resp.statusText = record.statusText ?: ""
              resp.headers = headersJson(record.responseHeaders)
            }
          },
          null,
        )
      }
    }
    val frames = record.wsFrames.snapshot()
    if (frames.isNotEmpty()) {
      for ((index, archived) in frames.withIndex()) {
        val payload = if (archived.truncated) {
          archived.payload + "…[truncated]"
        } else {
          archived.payload
        }
        val params = JSONObject()
          .put("requestId", record.requestId)
          .put("timestamp", archived.timestampMonoMs / 1000.0 + index * 0.000001)
          .put(
            "response",
            JSONObject()
              .put("opcode", archived.opcode)
              .put("mask", archived.outgoing)
              .put("payloadData", payload),
          )
        val method = if (archived.outgoing) {
          "Network.webSocketFrameSent"
        } else {
          "Network.webSocketFrameReceived"
        }
        peer.invokeMethod(method, params, null)
      }
      emitTranscriptRow(peer, record, frames)
    } else if (record.wsFrameCount > 0) {
      peer.invokeMethod(
        "Network.webSocketFrameReceived",
        WebSocketFrameReceivedParams().also {
          it.requestId = record.requestId
          it.timestamp = ts + 0.002
          it.response = WebSocketFrame().also { frame ->
            frame.opcode = 1
            frame.mask = false
            frame.payloadData = "[replay] ${record.wsFrameCount} frames (payloads not retained)"
          }
        },
        null,
      )
    }
    if (record.finishedAtMs != null || record.failedReason != null) {
      if (record.failedReason != null) {
        peer.invokeMethod(
          "Network.webSocketFrameError",
          WebSocketFrameErrorParams().also {
            it.requestId = record.requestId
            it.timestamp = ts + 0.003
            it.errorMessage = record.failedReason
          },
          null,
        )
      }
      peer.invokeMethod(
        "Network.webSocketClosed",
        WebSocketClosedParams().also {
          it.requestId = record.requestId
          it.timestamp = ts + 0.004
        },
        null,
      )
    }
  }

  /**
   * Chrome Search skips WebSocket bodies (`isTextType == false`). One XHR per
   * socket holds the frame transcript so Search / Response still work.
   */
  private fun emitTranscriptRow(peer: JsonRpcPeer, record: NetworkRecord, frames: List<WsFrame>) {
    val ts = frames.firstOrNull { frame ->
      WsFrameNetworkRows.shouldIndex(frame.opcode, frame.binary, frame.payload)
    }?.timestampMonoMs?.div(1000.0) ?: (record.startedAtMonotonicMs / 1000.0)
    WsFrameNetworkRows.emit(peer, record, ts)
  }

  private fun emitRequestWillBeSent(peer: JsonRpcPeer, record: NetworkRecord) {
    val request = Request().also {
      it.url = record.url
      it.method = record.method
      it.headers = headersJson(record.requestHeaders)
      // A record read back from disk has its body in a file, not in memory.
      it.postData = store.network.requestBody(record)
    }
    val initiator = Initiator().also {
      it.type = InitiatorType.OTHER
    }
    val params = RequestWillBeSentParams().also {
      it.requestId = record.requestId
      it.frameId = "1"
      it.loaderId = "1"
      it.documentURL = record.url
      it.request = request
      it.timestamp = record.startedAtMonotonicMs / 1000.0
      it.initiator = initiator
      it.type = resourceType(record)
    }
    peer.invokeMethod("Network.requestWillBeSent", params, null)
  }

  private fun emitResponseReceived(peer: JsonRpcPeer, record: NetworkRecord) {
    val response = Response().also {
      it.url = record.url
      it.status = record.statusCode ?: 0
      it.statusText = record.statusText ?: ""
      it.headers = headersJson(record.responseHeaders)
      it.mimeType = record.mimeType ?: "application/octet-stream"
      it.connectionReused = record.connectionReused
      it.connectionId = 0
      it.fromDiskCache = record.fromDiskCache
    }
    val params = ResponseReceivedParams().also {
      it.requestId = record.requestId
      it.frameId = "1"
      it.loaderId = "1"
      it.timestamp = (record.finishedAtMs ?: record.startedAtMs).let {
        // Use monotonic-ish seconds for CDP; wall delta is fine for replay.
        record.startedAtMonotonicMs / 1000.0 +
          ((record.finishedAtMs ?: record.startedAtMs) - record.startedAtMs) / 1000.0
      }
      it.type = resourceType(record)
      it.response = response
    }
    peer.invokeMethod("Network.responseReceived", params, null)
  }

  private fun emitLoadingFinished(peer: JsonRpcPeer, record: NetworkRecord) {
    val params = LoadingFinishedParams().also {
      it.requestId = record.requestId
      it.timestamp = record.startedAtMonotonicMs / 1000.0 +
        ((record.finishedAtMs ?: record.startedAtMs) - record.startedAtMs) / 1000.0
      it.encodedDataLength = record.encodedDataLength
    }
    peer.invokeMethod("Network.loadingFinished", params, null)
  }

  private fun emitLoadingFailed(peer: JsonRpcPeer, record: NetworkRecord) {
    val params = LoadingFailedParams().also {
      it.requestId = record.requestId
      // When it failed, not now: the replay clock would stretch the row to the attach time.
      it.timestamp = record.startedAtMonotonicMs / 1000.0 +
        ((record.finishedAtMs ?: record.startedAtMs) - record.startedAtMs) / 1000.0
      it.errorText = record.failedReason ?: "failed"
      it.type = resourceType(record)
    }
    peer.invokeMethod("Network.loadingFailed", params, null)
  }

  private fun headersJson(headers: Map<String, String>): JSONObject {
    val o = JSONObject()
    for ((k, v) in headers) o.put(k, v)
    return o
  }

  private fun resourceType(record: NetworkRecord): Page.ResourceType {
    if (record.isWebSocket || record.resourceType.equals("WebSocket", ignoreCase = true)) {
      return Page.ResourceType.WEBSOCKET
    }
    // Archived rows default to "Other". Chrome Search only calls
    // searchInResponseBody when isTextType is true (XHR/Fetch/Document/…),
    // so a JSON body typed Other is invisible to Ctrl+F even though
    // the CDP method itself works.
    val stored = record.resourceType
    if (stored.isNotBlank() && !stored.equals("Other", ignoreCase = true)) {
      try {
        return Page.ResourceType.valueOf(stored.uppercase())
      } catch (_: Exception) {
      }
    }
    return mimeResourceType(record.mimeType)
  }

  private fun mimeResourceType(mimeType: String?): Page.ResourceType {
    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase() ?: return Page.ResourceType.OTHER
    return when {
      mime.startsWith("image/") -> Page.ResourceType.IMAGE
      mime == "application/json" || mime.endsWith("+json") -> Page.ResourceType.XHR
      mime == "text/javascript" || mime == "application/javascript" ||
        mime == "application/x-javascript" -> Page.ResourceType.SCRIPT
      mime.startsWith("text/") -> Page.ResourceType.DOCUMENT
      else -> Page.ResourceType.OTHER
    }
  }

  // --- CDP DTOs kept as nested types so ObjectMapper + existing reporter keep working ---

  class GetResponseBodyResponse : JsonRpcResult {
    @JvmField @JsonProperty(required = true) var body: String? = null
    @JvmField @JsonProperty(required = true) var base64Encoded: Boolean = false
  }

  class SearchInResponseBodyResponse : JsonRpcResult {
    @JvmField @JsonProperty(required = true) var result: List<SearchMatch> = emptyList()
  }

  class SearchMatch {
    @JvmField @JsonProperty(required = true) var lineNumber: Double = 0.0
    @JvmField @JsonProperty(required = true) var lineContent: String? = null
  }

  class RequestWillBeSentParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var frameId: String? = null
    @JvmField @JsonProperty(required = true) var loaderId: String? = null
    @JvmField @JsonProperty(required = true) var documentURL: String? = null
    @JvmField @JsonProperty(required = true) var request: Request? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var initiator: Initiator? = null
    @JvmField @JsonProperty var redirectResponse: Response? = null
    @JvmField @JsonProperty var type: Page.ResourceType? = null
  }

  class ResponseReceivedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var frameId: String? = null
    @JvmField @JsonProperty(required = true) var loaderId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var type: Page.ResourceType? = null
    @JvmField @JsonProperty(required = true) var response: Response? = null
  }

  class LoadingFinishedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    /** Chrome uses this for the Network "transferred" column. Missing ⇒ 0 B. */
    @JvmField @JsonProperty var encodedDataLength: Long = 0
  }

  class LoadingFailedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var errorText: String? = null
    @JvmField @JsonProperty var type: Page.ResourceType? = null
  }

  class DataReceivedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var dataLength: Int = 0
    @JvmField @JsonProperty(required = true) var encodedDataLength: Int = 0
  }

  class Request {
    @JvmField @JsonProperty(required = true) var url: String? = null
    @JvmField @JsonProperty(required = true) var method: String? = null
    @JvmField @JsonProperty(required = true) var headers: JSONObject? = null
    @JvmField @JsonProperty var postData: String? = null
  }

  class Initiator {
    @JvmField @JsonProperty(required = true) var type: InitiatorType? = null
    @JvmField @JsonProperty var stackTrace: MutableList<Console.CallFrame>? = null
  }

  enum class InitiatorType(private val protocolValue: String) {
    PARSER("parser"),
    SCRIPT("script"),
    OTHER("other");

    @dev.lumen.json.annotation.JsonValue
    fun getProtocolValue(): String = protocolValue
  }

  class Response {
    @JvmField @JsonProperty(required = true) var url: String? = null
    @JvmField @JsonProperty(required = true) var status: Int = 0
    @JvmField @JsonProperty(required = true) var statusText: String? = null
    @JvmField @JsonProperty(required = true) var headers: JSONObject? = null
    @JvmField @JsonProperty var headersText: String? = null
    @JvmField @JsonProperty(required = true) var mimeType: String? = null
    @JvmField @JsonProperty var requestHeaders: JSONObject? = null
    @JvmField @JsonProperty var requestHeadersText: String? = null
    @JvmField @JsonProperty(required = true) var connectionReused: Boolean = false
    @JvmField @JsonProperty(required = true) var connectionId: Int = 0
    @JvmField @JsonProperty(required = true) var fromDiskCache: Boolean? = false
    @JvmField @JsonProperty var timing: ResourceTiming? = null
  }

  class ResourceTiming {
    @JvmField @JsonProperty(required = true) var requestTime: Double = 0.0
    @JvmField @JsonProperty(required = true) var proxyStart: Double = 0.0
    @JvmField @JsonProperty(required = true) var proxyEnd: Double = 0.0
    @JvmField @JsonProperty(required = true) var dnsStart: Double = 0.0
    @JvmField @JsonProperty(required = true) var dnsEnd: Double = 0.0
    @JvmField @JsonProperty(required = true) var connectionStart: Double = 0.0
    @JvmField @JsonProperty(required = true) var connectionEnd: Double = 0.0
    @JvmField @JsonProperty(required = true) var sslStart: Double = 0.0
    @JvmField @JsonProperty(required = true) var sslEnd: Double = 0.0
    @JvmField @JsonProperty(required = true) var sendStart: Double = 0.0
    @JvmField @JsonProperty(required = true) var sendEnd: Double = 0.0
    @JvmField @JsonProperty(required = true) var receivedHeadersEnd: Double = 0.0
  }

  class WebSocketCreatedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var url: String? = null
  }

  class WebSocketClosedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
  }

  class WebSocketWillSendHandshakeRequestParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var wallTime: Double = 0.0
    @JvmField @JsonProperty(required = true) var request: WebSocketRequest? = null
  }

  class WebSocketRequest {
    @JvmField @JsonProperty(required = true) var headers: JSONObject? = null
  }

  class WebSocketHandshakeResponseReceivedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var response: WebSocketResponse? = null
  }

  class WebSocketResponse {
    @JvmField @JsonProperty(required = true) var status: Int = 0
    @JvmField @JsonProperty(required = true) var statusText: String? = null
    @JvmField @JsonProperty(required = true) var headers: JSONObject? = null
    @JvmField @JsonProperty var headersText: String? = null
    @JvmField @JsonProperty var requestHeaders: JSONObject? = null
    @JvmField @JsonProperty var requestHeadersText: String? = null
  }

  class WebSocketFrameReceivedParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var response: WebSocketFrame? = null
  }

  class WebSocketFrame {
    @JvmField @JsonProperty(required = true) var opcode: Int = 0
    @JvmField @JsonProperty(required = true) var mask: Boolean = false
    @JvmField @JsonProperty(required = true) var payloadData: String? = null
  }

  class WebSocketFrameErrorParams {
    @JvmField @JsonProperty(required = true) var requestId: String? = null
    @JvmField @JsonProperty(required = true) var timestamp: Double = 0.0
    @JvmField @JsonProperty(required = true) var errorMessage: String? = null
  }
}
