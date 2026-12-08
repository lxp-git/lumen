package dev.lumen.inspector.network

import dev.lumen.store.NetworkRecord

/**
 * The app's WebSockets that are open right now, so DevTools can play either side of them:
 * push a frame the app receives as if the server had sent it, or send one as the app would.
 * `ws.push(…)` / `ws.send(…)` in the Console ([dev.lumen.inspector.console.WsConsole]),
 * `Lumen.pushWebSocketFrame` / `Lumen.sendWebSocketFrame` for scripts.
 *
 * lumen-okhttp registers each OkHttp socket in `onOpen` and drops it on closing, close or
 * failure, so this module needs no OkHttp types. Socket.IO polling sessions never appear:
 * their synthetic rows have no socket to write to.
 */
object LiveWebSockets {
  interface Socket {
    val requestId: String
    val url: String

    /**
     * Sends a frame and reports it to Network like one the app sent. OkHttp's contract:
     * false once the socket is closing, or when its outgoing queue is full.
     */
    fun sendText(text: String): Boolean

    fun sendBinary(bytes: ByteArray): Boolean

    /** OkHttp's `WebSocket.close`; throws IllegalArgumentException for a bad code or reason. */
    fun close(code: Int, reason: String?): Boolean

    /**
     * Delivers a frame to the app's own listener (`onMessage`) as if the server had sent it,
     * and reports it to Network as received. The server never sees it.
     */
    fun pushText(text: String): Delivery

    fun pushBinary(bytes: ByteArray): Delivery
  }

  /** How a pushed frame went. */
  class Delivery private constructor(val state: State, val error: Throwable?) {
    enum class State {
      /** The app's listener took the frame and returned. */
      DELIVERED,

      /** On its way: the listener had not returned in time, or was busy with an earlier frame. */
      RUNNING,

      /** The app's listener threw [error]. */
      THREW,

      /** The socket closed, or the server closed it, before the frame got there. */
      CLOSED,
    }

    /** The error to show for [State.THREW] and [State.CLOSED], about socket [requestId]. */
    fun problem(requestId: String): String? = when (state) {
      State.THREW -> if (error is Exception) {
        "the app's listener threw $error. As OkHttp does when that happens with a frame from " +
          "the server, the socket failed and the app got onFailure"
      } else {
        "the app's listener threw $error (OkHttp does not catch Errors: a frame from the " +
          "server would have crashed the app)"
      }
      State.CLOSED -> "$requestId closed before the frame reached the app"
      else -> null
    }

    companion object {
      @JvmField val DELIVERED = Delivery(State.DELIVERED, null)

      @JvmField val RUNNING = Delivery(State.RUNNING, null)

      @JvmField val CLOSED = Delivery(State.CLOSED, null)

      @JvmStatic fun threw(error: Throwable) = Delivery(State.THREW, error)
    }
  }

  /** What [pick] found: one socket, or why there is none. */
  class Pick private constructor(val socket: Socket?, val error: String?) {
    companion object {
      fun found(socket: Socket) = Pick(socket, null)

      fun error(message: String) = Pick(null, message)
    }
  }

  private val open = LinkedHashMap<String, Socket>()

  @JvmStatic
  @Synchronized
  fun register(socket: Socket) {
    open[socket.requestId] = socket
  }

  @JvmStatic
  @Synchronized
  fun unregister(requestId: String) {
    open.remove(requestId)
  }

  /** Open sockets, oldest first. */
  @JvmStatic
  @Synchronized
  fun list(): List<Socket> = ArrayList(open.values)

  /**
   * [requestId] matches exactly, [urlContains] is a case-insensitive URL substring; with
   * neither, the only open socket. Several candidates are an error, never a guess. [record]
   * looks up a request id that is not open, to say why (closed, polling, not a WebSocket),
   * and [name] renders a socket id in messages, e.g. as `ws('4242.17')` for the Console.
   * [socketIo] picks among Socket.IO connections only, for Socket.IO events.
   */
  fun pick(
    requestId: String?,
    urlContains: String?,
    sockets: List<Socket> = list(),
    record: (String) -> NetworkRecord? = { null },
    name: (String) -> String = { it },
    socketIo: Boolean = false,
  ): Pick {
    if (requestId != null) {
      val socket = sockets.firstOrNull { it.requestId == requestId }
        ?: return Pick.error(notOpen(requestId, record(requestId)) + others(sockets, name))
      if (socketIo && !isSocketIo(socket.url)) {
        return Pick.error(
          describe(listOf(socket), name) + " is not a Socket.IO connection (its URL has no EIO=); " +
            "push or send raw frames on it instead",
        )
      }
      return Pick.found(socket)
    }
    val candidates = if (socketIo) sockets.filter { isSocketIo(it.url) } else sockets
    val kind = if (socketIo) "Socket.IO connection" else "WebSocket"
    if (urlContains != null) {
      val needles = spellings(urlContains)
      val matches = candidates.filter { s -> needles.any { s.url.contains(it, ignoreCase = true) } }
      return when (matches.size) {
        1 -> Pick.found(matches[0])
        0 -> Pick.error("no open $kind URL contains '$urlContains'" + others(sockets, name))
        else -> Pick.error(
          "${matches.size} open ${kind}s match '$urlContains', pick one by id: " + describe(matches, name),
        )
      }
    }
    return when (candidates.size) {
      1 -> Pick.found(candidates[0])
      0 -> Pick.error("no open $kind" + others(sockets, name))
      else -> Pick.error("${candidates.size} open ${kind}s, pick one: " + describe(candidates, name))
    }
  }

  /** The Console's `ws('…')`: an open socket's id exactly, otherwise a URL substring. */
  fun pickBySelector(
    selector: String,
    sockets: List<Socket> = list(),
    record: (String) -> NetworkRecord? = { null },
    name: (String) -> String = { it },
    socketIo: Boolean = false,
  ): Pick {
    if (sockets.any { it.requestId == selector }) return pick(selector, null, sockets, record, name, socketIo)
    val byUrl = pick(null, selector, sockets, record, name, socketIo)
    if (byUrl.socket != null || record(selector) == null) return byUrl
    // Not open, but a captured request id: say what it is rather than "no URL contains".
    return pick(selector, null, sockets, record, name, socketIo)
  }

  /** Engine.IO puts its protocol version (`EIO=4`) in every connection URL. */
  @JvmStatic
  fun isSocketIo(url: String): Boolean = url.contains("EIO=")

  /** `4242.17 wss://host/path, 4242.30 wss://…`, URLs clipped. */
  fun describe(sockets: List<Socket>, name: (String) -> String = { it }): String =
    sockets.joinToString(", ") { name(it.requestId) + " " + clip(it.url) }

  private fun notOpen(requestId: String, record: NetworkRecord?): String = when {
    record == null -> "no open WebSocket has id $requestId"
    record.isWebSocket && EngineIoPayload.isPollingUrl(record.url) ->
      "$requestId is a Socket.IO polling session; only the websocket transport can push or send"
    record.isWebSocket -> "WebSocket $requestId is closed"
    else -> "$requestId is not a WebSocket"
  }

  private fun others(sockets: List<Socket>, name: (String) -> String): String =
    if (sockets.isEmpty()) "" else "; open: " + describe(sockets, name)

  /**
   * [needle], plus the same text with the other spelling of its scheme: OkHttp keeps `ws://`
   * and `wss://` URLs as `http://` and `https://` (Network shows those too), and people type
   * either.
   */
  private fun spellings(needle: String): List<String> {
    val swap = SCHEME_SWAPS.firstOrNull { needle.startsWith(it.first, ignoreCase = true) } ?: return listOf(needle)
    return listOf(needle, swap.second + needle.substring(swap.first.length))
  }

  private val SCHEME_SWAPS =
    listOf("wss://" to "https://", "ws://" to "http://", "https://" to "wss://", "http://" to "ws://")

  private fun clip(url: String): String = if (url.length <= MAX_URL) url else url.take(MAX_URL - 1) + "…"

  private const val MAX_URL = 100
}
