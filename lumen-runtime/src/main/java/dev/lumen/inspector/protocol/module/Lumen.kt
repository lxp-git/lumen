package dev.lumen.inspector.protocol.module

import dev.lumen.inspector.console.Base64Codec
import dev.lumen.inspector.jsonrpc.JsonRpcPeer
import dev.lumen.inspector.jsonrpc.JsonRpcResult
import dev.lumen.inspector.jsonrpc.RawJsonResult
import dev.lumen.inspector.network.LiveWebSockets
import dev.lumen.inspector.protocol.ChromeDevtoolsDomain
import dev.lumen.inspector.protocol.ChromeDevtoolsMethod
import dev.lumen.json.annotation.JsonProperty
import dev.lumen.mock.MockEngine
import dev.lumen.store.EventStore
import dev.lumen.store.NetworkRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * Custom CDP domain `Lumen.*` for segment switching, export, mock rules, and agent status.
 * Stock Chrome panels do not call these methods.
 *
 * Class simple name must stay `Lumen` so MethodDispatcher exposes `Lumen.method`.
 */
class Lumen(
  private val store: EventStore,
  private val mockEngine: MockEngine,
) : ChromeDevtoolsDomain {

  @ChromeDevtoolsMethod
  fun getStatus(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val sessions = store.network.listSessions()
    return StatusResult(
      retentionDays = store.config.retentionDays,
      logPageSize = store.config.logPageSize,
      networkReplayLimit = store.config.networkReplayLimit,
      networkCount = store.network.allRecords().size,
      activeLogSegment = store.logs.activeSegmentId,
      segments = store.logs.listSegments().size,
      pastNetworkSessions = sessions.count { !it.current },
      mockRuleCount = mockEngine.listRules().size,
      mockRecording = mockEngine.isRecordingOverrides(),
    )
  }

  @ChromeDevtoolsMethod
  fun getLogSegments(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val items = store.logs.listSegments().map { seg ->
      SegmentItem(
        id = seg.id,
        fileName = seg.fileName,
        path = seg.path,
        sizeBytes = seg.sizeBytes,
        modifiedAtMs = seg.modifiedAtMs,
        lineCount = seg.lineCount,
        firstTimestampMs = seg.firstTimestampMs,
        lastTimestampMs = seg.lastTimestampMs,
      )
    }
    return SegmentsResult(items)
  }

  @ChromeDevtoolsMethod
  fun setActiveLogSegment(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val raw = params?.optString("segmentId")
    val id = raw?.takeIf { it.isNotEmpty() && it != "null" }
    store.logs.setActiveSegment(id)
    return ValueResult("ok")
  }

  @ChromeDevtoolsMethod
  fun exportHar(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val includeBodies = params?.optBoolean("includeBodies", true) ?: true
    val sessionId = params?.optString("sessionId")?.takeIf { it.isNotEmpty() }
    val file = store.network.exportHarToFile(includeBodies, sessionId)
      ?: return ValueResult("unknown session $sessionId")
    return ValueResult(file.absolutePath)
  }

  @ChromeDevtoolsMethod
  fun exportLogs(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val days = params?.optInt("days", store.config.retentionDays) ?: store.config.retentionDays
    val file = store.logs.exportBundle(days)
    return ValueResult(file.absolutePath)
  }

  /** Network history per launch on disk, oldest first; `requestCount` reads every file. */
  @ChromeDevtoolsMethod
  fun listNetworkSessions(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val items = store.network.listSessions(countRequests = true).map { s ->
      SessionItem(
        id = s.id,
        pid = s.pid ?: 0,
        startedAtMs = s.startedAtMs ?: 0L,
        path = s.path,
        sizeBytes = s.sizeBytes,
        modifiedAtMs = s.modifiedAtMs,
        requestCount = s.requestCount ?: 0,
        current = s.current,
      )
    }
    return SessionListResult(items)
  }

  @ChromeDevtoolsMethod
  fun listMockRules(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val items = mockEngine.listRules().map { r ->
      MockRuleItem(
        id = r.id,
        urlContains = r.urlContains,
        urlGlob = r.urlGlob,
        urlEquals = r.urlEquals,
        method = r.method,
        status = r.status,
        delayMs = r.delayMs,
        source = r.source,
      )
    }
    return MockRuleListResult(items)
  }

  @ChromeDevtoolsMethod
  fun addMockRule(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    if (params == null) return ValueResult("missing params")
    val headers = params.optJSONObject("headers")?.let { obj ->
      obj.keys().asSequence().associateWith { obj.getString(it) }
    } ?: mapOf("Content-Type" to "application/json")
    val rule = mockEngine.addRuntimeRule(
      urlContains = params.optString("urlContains").takeIf { it.isNotEmpty() },
      urlGlob = params.optString("urlGlob").ifEmpty { params.optString("urlPattern") }.takeIf { it.isNotEmpty() },
      status = params.optInt("status", 200),
      headers = headers,
      body = params.optString("body", "{}"),
      method = params.optString("method").takeIf { it.isNotEmpty() },
      delayMs = params.optLong("delayMs", 0L),
    )
    return ValueResult(rule.id)
  }

  @ChromeDevtoolsMethod
  fun removeMockRule(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val id = params?.optString("id").orEmpty()
    val ok = id.isNotEmpty() && mockEngine.removeRule(id)
    return ValueResult(if (ok) "ok" else "not-found")
  }

  /** Toggle persisting DevTools overrides as replayable offline rules. */
  @ChromeDevtoolsMethod
  fun setMockRecording(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val enabled = params?.optBoolean("enabled", true) ?: true
    mockEngine.setRecordOverrides(enabled)
    return ValueResult(if (enabled) "recording" else "stopped")
  }

  /** Bulk-remove mock rules; optional `source` limits to "recorded" / "runtime" / "asset". */
  @ChromeDevtoolsMethod
  fun clearMockRules(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val source = params?.optString("source")?.takeIf { it.isNotEmpty() }
    return ValueResult("removed ${mockEngine.clearRules(source)}")
  }

  // ── Agent queries ─────────────────────────────────────────────────────────
  // Compact reads over the EventStore for scripts (the Lumen skill's CLI). Chrome's
  // panels never call these; they replay events instead.

  /**
   * Newest-last request summaries. Filters: `urlContains`, `method`, `status`, `failed`.
   * Without `sessionId`: what memory holds of this launch (the newest 1000 plus unfinished ones). With one (see
   * [listNetworkSessions]): that whole launch, read back from disk where needed.
   */
  @ChromeDevtoolsMethod
  fun listRequests(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val sessionId = params?.optString("sessionId")?.takeIf { it.isNotEmpty() }
    val urlContains = params?.optString("urlContains").orEmpty()
    val method = params?.optString("method").orEmpty()
    val status = params?.optInt("status", 0) ?: 0
    val failedOnly = params?.optBoolean("failed", false) ?: false
    // A whole launch read back from disk can hold far more than memory's 1000.
    val limit = (params?.optInt("limit", 50) ?: 50).coerceIn(1, 20_000)
    // Records stream past; only the newest `limit` summaries are kept.
    val newest = ArrayDeque<JSONObject>()
    var total = 0
    val collect = { r: NetworkRecord ->
      if ((urlContains.isEmpty() || r.url.contains(urlContains, ignoreCase = true)) &&
        (method.isEmpty() || r.method.equals(method, ignoreCase = true)) &&
        (status == 0 || r.statusCode == status) &&
        (!failedOnly || r.failedReason != null || (r.statusCode ?: 0) >= 400)
      ) {
        total++
        newest.addLast(summary(r))
        if (newest.size > limit) newest.removeFirst()
      }
    }
    if (sessionId == null) {
      store.network.allRecords().forEach(collect)
    } else if (!store.network.forEachInSession(sessionId, collect)) {
      return RawJsonResult(JSONObject().put("error", "unknown-session"))
    }
    val requests = JSONArray()
    for (summary in newest) requests.put(summary)
    return RawJsonResult(JSONObject().put("total", total).put("requests", requests))
  }

  /**
   * One exchange in full: headers, request body, response body (decoded; base64 when
   * binary), and the newest WebSocket frames. `maxBodyChars` caps the response body. Finds
   * earlier launches too (newest first; `sessionId` picks one), read back from disk without
   * WebSocket frames (`fromDisk`).
   */
  @ChromeDevtoolsMethod
  fun getRequest(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val id = params?.optString("requestId").orEmpty()
    val sessionId = params?.optString("sessionId")?.takeIf { it.isNotEmpty() }
    if (sessionId != null && !store.network.hasSession(sessionId)) {
      return RawJsonResult(JSONObject().put("error", "unknown-session"))
    }
    val located = store.network.locate(id, sessionId)
      ?: return RawJsonResult(JSONObject().put("error", "not-found"))
    val record = located.record
    val maxBodyChars = (params?.optInt("maxBodyChars", 200_000) ?: 200_000).coerceAtLeast(0)
    val maxFrames = (params?.optInt("maxFrames", 200) ?: 200).coerceAtLeast(0)
    val out = summary(record)
      .put("requestHeaders", JSONObject(record.requestHeaders as Map<*, *>))
      .put("responseHeaders", JSONObject(record.responseHeaders as Map<*, *>))
      .put("requestBody", store.network.requestBody(record) ?: JSONObject.NULL)
      .put("statusText", record.statusText ?: JSONObject.NULL)
      .put("note", record.note ?: JSONObject.NULL)
      .put("sessionId", located.sessionId)
      .put("currentSession", located.sessionId == store.network.currentSessionId)
      .put("fromDisk", located.fromDisk)
    store.network.readBody(record)?.let { (body, base64) ->
      out.put("responseBody", body.take(maxBodyChars))
        .put("responseBodyBase64", base64)
        .put("responseBodyTruncated", body.length > maxBodyChars)
    }
    if (record.isWebSocket) {
      val frames = JSONArray()
      for (f in record.wsFrames.snapshot().takeLast(maxFrames)) {
        frames.put(
          JSONObject()
            .put("time", f.timestampMs)
            .put("dir", if (f.outgoing) "send" else "recv")
            .put("opcode", f.opcode)
            .put("payload", f.payload)
            .put("truncated", f.truncated)
            .apply { if (f.pushed) put("pushed", true) },
        )
      }
      out.put("frames", frames)
    }
    return RawJsonResult(out)
  }

  /**
   * Logcat search over the live tail and archived segments (newest `limit` matches, oldest
   * first). Filters: `contains` / `excludes` (case-insensitive substrings), `level` (minimum:
   * verbose, info, warning, error), `sinceMs` (epoch millis).
   */
  @ChromeDevtoolsMethod
  fun getLogs(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val entries = store.logs.query(
      limit = (params?.optInt("limit", 200) ?: 200).coerceIn(1, 10_000),
      contains = params?.optString("contains")?.takeIf { it.isNotEmpty() },
      excludes = params?.optString("excludes")?.takeIf { it.isNotEmpty() },
      minLevel = params?.optString("level")?.takeIf { it.isNotEmpty() },
      sinceMs = params?.optDouble("sinceMs")?.takeUnless { it.isNaN() },
    )
    val logs = JSONArray()
    for (e in entries) {
      logs.put(JSONObject().put("time", e.timestampMs.toLong()).put("level", e.level).put("text", e.text))
    }
    return RawJsonResult(JSONObject().put("logs", logs))
  }

  // ── Live WebSockets ───────────────────────────────────────────────────────
  // Either side of the app's open sockets. A pushed frame goes to the app's own listener as
  // if the server had sent it; a sent frame goes out on the app's socket as if the app had
  // sent it. Both are captured like real frames. The Console's `ws.push(…)` / `ws.send(…)`
  // do the same for people (WsConsole).

  /** The app's open OkHttp WebSockets, oldest first. Socket.IO polling sessions cannot push or send. */
  @ChromeDevtoolsMethod
  fun listWebSockets(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val sockets = JSONArray()
    for (s in LiveWebSockets.list()) {
      val record = store.network.get(s.requestId)
      sockets.put(
        JSONObject()
          .put("id", s.requestId)
          .put("url", s.url)
          .put("startedAt", record?.startedAtMs ?: JSONObject.NULL)
          .put("frameCount", record?.wsFrameCount ?: 0),
      )
    }
    return RawJsonResult(JSONObject().put("sockets", sockets))
  }

  /**
   * Makes the app receive one frame as if the server had sent it: the app's listener gets it
   * in `onMessage`, Network shows it as received, and the server never sees it. `text`, or
   * `base64` for a binary frame; the socket is picked as for [sendWebSocketFrame]. Replies
   * with the socket, `pushedAt` (epoch millis) and `delivery`: `delivered`, or `running` when
   * the app's listener had not returned within 3 s. Or `error`, plus `appException` when the
   * app's listener threw (the socket then fails, as OkHttp fails it for a real frame).
   */
  @ChromeDevtoolsMethod
  fun pushWebSocketFrame(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val text = params?.stringOrNull("text")
    val base64 = params?.stringOrNull("base64")
    if ((text == null) == (base64 == null)) return failure("pass exactly one of text and base64")
    val bytes = base64?.let { Base64Codec.decode(it) ?: return failure("base64 is not valid") }
    val pick = pickSocket(params)
    val socket = pick.socket ?: return failure(pick.error)
    val pushedAt = System.currentTimeMillis()
    val delivery = if (bytes != null) socket.pushBinary(bytes) else socket.pushText(text!!)
    delivery.problem(socket.requestId)?.let { problem ->
      val out = JSONObject().put("error", problem)
      delivery.error?.let { out.put("appException", it.toString()) }
      return RawJsonResult(out)
    }
    return RawJsonResult(
      socketJson(socket)
        .put("binary", bytes != null)
        .put("bytes", bytes?.size ?: text!!.toByteArray(Charsets.UTF_8).size)
        .put("pushedAt", pushedAt)
        .put(
          "delivery",
          if (delivery.state == LiveWebSockets.Delivery.State.DELIVERED) "delivered" else "running",
        ),
    )
  }

  /**
   * Sends one frame on an open socket as if the app had: `text`, or `base64` for a binary
   * frame. `requestId` or `urlContains` picks the socket; with neither, the only open one.
   * `socketIo: true` picks among Socket.IO connections only (for `42[…]` event packets).
   * Replies with the socket and `sentAt` (epoch millis), or `error`.
   */
  @ChromeDevtoolsMethod
  fun sendWebSocketFrame(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val text = params?.stringOrNull("text")
    val base64 = params?.stringOrNull("base64")
    if ((text == null) == (base64 == null)) return failure("pass exactly one of text and base64")
    val bytes = base64?.let { Base64Codec.decode(it) ?: return failure("base64 is not valid") }
    val pick = pickSocket(params)
    val socket = pick.socket ?: return failure(pick.error)
    val sentAt = System.currentTimeMillis()
    val sent = if (bytes != null) socket.sendBinary(bytes) else socket.sendText(text!!)
    if (!sent) return failure("OkHttp refused the frame: ${socket.requestId} is closing or its send queue is full")
    return RawJsonResult(
      socketJson(socket)
        .put("binary", bytes != null)
        .put("bytes", bytes?.size ?: text!!.toByteArray(Charsets.UTF_8).size)
        .put("sentAt", sentAt),
    )
  }

  /** Closes an open socket from the app's side (`code` 1000 unless given, optional `reason`). */
  @ChromeDevtoolsMethod
  fun closeWebSocket(peer: JsonRpcPeer, params: JSONObject?): JsonRpcResult {
    val pick = pickSocket(params)
    val socket = pick.socket ?: return failure(pick.error)
    val code = params?.optInt("code", 1000) ?: 1000
    val closing = try {
      socket.close(code, params?.stringOrNull("reason")?.takeIf { it.isNotEmpty() })
    } catch (e: IllegalArgumentException) {
      return failure(e.message)
    }
    if (!closing) return failure("${socket.requestId} is already closing")
    LiveWebSockets.unregister(socket.requestId)
    return RawJsonResult(socketJson(socket).put("code", code))
  }

  private fun pickSocket(params: JSONObject?): LiveWebSockets.Pick = LiveWebSockets.pick(
    requestId = params?.stringOrNull("requestId")?.takeIf { it.isNotEmpty() },
    urlContains = params?.stringOrNull("urlContains")?.takeIf { it.isNotEmpty() },
    record = store.network::get,
    socketIo = params?.optBoolean("socketIo", false) ?: false,
  )

  private fun socketJson(socket: LiveWebSockets.Socket): JSONObject =
    JSONObject().put("id", socket.requestId).put("url", socket.url)

  private fun failure(message: String?): JsonRpcResult =
    RawJsonResult(JSONObject().put("error", message ?: "failed"))

  /** Null when absent or JSON null; an empty string stays (an empty frame is a frame). */
  private fun JSONObject.stringOrNull(name: String): String? = if (isNull(name)) null else optString(name)

  private fun summary(r: NetworkRecord): JSONObject = JSONObject()
    .put("id", r.requestId)
    .put("method", r.method)
    .put("url", r.url)
    .put("status", r.statusCode ?: JSONObject.NULL)
    .put("mimeType", r.mimeType ?: JSONObject.NULL)
    .put("startedAt", r.startedAtMs)
    .put("durationMs", r.finishedAtMs?.let { it - r.startedAtMs } ?: JSONObject.NULL)
    .put("size", r.encodedDataLength)
    .put("mocked", r.mocked)
    .put("failed", r.failedReason ?: JSONObject.NULL)
    .put("webSocket", r.isWebSocket)
    .put("frameCount", r.wsFrameCount)

  class StatusResult(
    @JvmField @JsonProperty val retentionDays: Int,
    @JvmField @JsonProperty val logPageSize: Int,
    @JvmField @JsonProperty val networkReplayLimit: Int,
    @JvmField @JsonProperty val networkCount: Int,
    @JvmField @JsonProperty val activeLogSegment: String?,
    @JvmField @JsonProperty val segments: Int,
    @JvmField @JsonProperty val pastNetworkSessions: Int,
    @JvmField @JsonProperty val mockRuleCount: Int,
    @JvmField @JsonProperty val mockRecording: Boolean,
  ) : JsonRpcResult

  class ValueResult(
    @JvmField @JsonProperty val value: String,
  ) : JsonRpcResult

  class SegmentItem(
    @JvmField @JsonProperty val id: String,
    @JvmField @JsonProperty val fileName: String,
    @JvmField @JsonProperty val path: String,
    @JvmField @JsonProperty val sizeBytes: Long,
    @JvmField @JsonProperty val modifiedAtMs: Long,
    @JvmField @JsonProperty val lineCount: Int,
    @JvmField @JsonProperty val firstTimestampMs: Long,
    @JvmField @JsonProperty val lastTimestampMs: Long,
  )

  class SegmentsResult(
    @JvmField @JsonProperty val segments: List<SegmentItem>,
  ) : JsonRpcResult

  class SessionItem(
    @JvmField @JsonProperty val id: String,
    @JvmField @JsonProperty val pid: Int,
    /** 0 for sessions written before launch keys (metadata only). */
    @JvmField @JsonProperty val startedAtMs: Long,
    @JvmField @JsonProperty val path: String,
    @JvmField @JsonProperty val sizeBytes: Long,
    @JvmField @JsonProperty val modifiedAtMs: Long,
    @JvmField @JsonProperty val requestCount: Int,
    @JvmField @JsonProperty val current: Boolean,
  )

  class SessionListResult(
    @JvmField @JsonProperty val sessions: List<SessionItem>,
  ) : JsonRpcResult

  class MockRuleItem(
    @JvmField @JsonProperty val id: String,
    @JvmField @JsonProperty val urlContains: String?,
    @JvmField @JsonProperty val urlGlob: String?,
    @JvmField @JsonProperty val urlEquals: String?,
    @JvmField @JsonProperty val method: String?,
    @JvmField @JsonProperty val status: Int,
    @JvmField @JsonProperty val delayMs: Long,
    @JvmField @JsonProperty val source: String,
  )

  class MockRuleListResult(
    @JvmField @JsonProperty val rules: List<MockRuleItem>,
  ) : JsonRpcResult
}
