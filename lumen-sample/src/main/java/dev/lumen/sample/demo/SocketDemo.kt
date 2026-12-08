package dev.lumen.sample.demo

import io.socket.client.IO
import io.socket.client.Socket
import io.socket.engineio.client.transports.Polling
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import io.socket.engineio.client.transports.WebSocket as EngineIoWebSocket

/** Long-lived connections: a raw OkHttp WebSocket and Socket.IO on top of the same client. */
class SocketDemo(private val client: OkHttpClient) {

  /** An LLM-style stream: many small text deltas, echoed back by the server. */
  suspend fun webSocket(report: Report) {
    val echoes = AtomicInteger()
    val closed = CompletableDeferred<String>()
    val socket = client.newWebSocket(
      Request.Builder().url(ECHO_WS).build(),
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          webSocket.send("""{"type":"start","model":"sample"}""")
          for (i in 1..30) webSocket.send("""{"type":"delta","seq":$i,"text":"token-$i "}""")
          webSocket.send("binary frame from Lumen sample".encodeUtf8())
          webSocket.send("""{"type":"done"}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          echoes.incrementAndGet()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          closed.complete("closed $code")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          closed.complete("failed: ${t.javaClass.simpleName} ${t.message}")
        }
      },
    )
    delay(3_000)
    socket.close(1000, "sample done")
    val outcome = withTimeoutOrNull(5_000) { closed.await() } ?: "close timed out"
    report("  $ECHO_WS → ${echoes.get()} echoes, $outcome")
  }

  /**
   * Two connections that stay open for 5 minutes so you can play the server from DevTools,
   * each logging what it receives:
   * - A raw echo WebSocket. `ws('raw').push('{"type":"notice"}')` reaches its listener as if the
   *   server had sent it, and `ws('raw').send('hi')` goes to the server, which echoes it. Like a
   *   real app it parses JSON, so `ws('raw').push('{oops')` makes it throw: the socket then
   *   fails exactly as it would with that frame from the server.
   * - Socket.IO. `ws.pushEvent('chat message', {text: 'hi'})` fires the client's event.
   *
   * [socketIoUrl] is the public echo server unless `--es socket_io <url>` names another, such as
   * a local one through `adb reverse`, to see what the app sends.
   */
  suspend fun webSocketOpen(report: Report, socketIoUrl: String) {
    val options = IO.Options.builder()
      .setForceNew(true)
      .setReconnection(false)
      .setTransports(arrayOf(EngineIoWebSocket.NAME))
      .build()
    options.callFactory = client
    options.webSocketFactory = client
    // Before anything opens: a malformed --es socket_io URL throws here.
    val io = IO.socket(URI.create(socketIoUrl), options)
    val rawGone = CompletableDeferred<Unit>()
    val raw = client.newWebSocket(
      Request.Builder().url(ECHO_WS).build(),
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          report("  raw socket open for 5 minutes: Console ws('raw').push('{\"type\":\"notice\"}')")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          // A real app's parse: a malformed JSON message throws here.
          val type = if (text.startsWith("{")) " type=" + JSONObject(text).optString("type", "?") else ""
          report("  raw ←$type " + clip(text))
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
          report("  raw ← ${bytes.size} binary bytes")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          report("  raw socket closed $code $reason")
          rawGone.complete(Unit)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          report("  raw socket failed: ${t.javaClass.simpleName} ${t.message}")
          rawGone.complete(Unit)
        }
      },
    )
    try {
      val ioGone = CompletableDeferred<Unit>()
      io.on(Socket.EVENT_CONNECT) {
        report("  socket.io connected to $socketIoUrl: Console ws.pushEvent('chat message', {text: 'hi'})")
      }
      io.on(Socket.EVENT_CONNECT_ERROR) { args ->
        report("  socket.io connect error ${args.firstOrNull()}")
        ioGone.complete(Unit)
      }
      io.on(Socket.EVENT_DISCONNECT) { args ->
        report("  socket.io disconnected ${args.firstOrNull()}")
        ioGone.complete(Unit)
      }
      // Every event from the server, whatever its name: [name, args…].
      io.onAnyIncoming { args ->
        report("  socket.io ← ${args.firstOrNull()} " + clip(args.drop(1).joinToString(" ")))
      }
      io.connect()
      val gone = withTimeoutOrNull(OPEN_FOR_MS) {
        rawGone.await()
        ioGone.await()
      }
      report(if (gone == null) "  5 minutes are up" else "  both connections are gone")
    } finally {
      raw.close(1000, "sample done")
      io.disconnect()
    }
  }

  private fun clip(text: String) = if (text.length > 120) text.take(120) + "…" else text

  /**
   * Socket.IO over both Engine.IO transports. Lumen shows each session as one WebSocket
   * row; polling packets are promoted onto it too. The public echo server is load balanced
   * without sticky sessions, so the polling session may be refused after the handshake.
   */
  suspend fun socketIo(report: Report) {
    report("  websocket transport: " + socketIoSession(EngineIoWebSocket.NAME))
    report("  polling transport: " + socketIoSession(Polling.NAME))
  }

  private suspend fun socketIoSession(transport: String): String {
    val options = IO.Options.builder()
      .setForceNew(true)
      .setReconnection(false)
      .setTransports(arrayOf(transport))
      .build()
    options.callFactory = client
    options.webSocketFactory = client
    val socket = IO.socket(URI.create(SOCKET_IO), options)
    val connected = CompletableDeferred<String>()
    socket.on(Socket.EVENT_CONNECT) { connected.complete("connected sid=${socket.id()}") }
    socket.on(Socket.EVENT_CONNECT_ERROR) { args ->
      connected.complete("connect error ${args.firstOrNull()}")
    }
    socket.connect()
    val outcome = withTimeoutOrNull(10_000) { connected.await() } ?: "connect timed out"
    if (socket.connected()) {
      for (i in 1..5) {
        socket.emit("chat message", JSONObject().put("seq", i).put("text", "hello #$i"))
      }
      delay(1_500)
    }
    socket.disconnect()
    return outcome
  }

  companion object {
    private const val ECHO_WS = "wss://ws.postman-echo.com/raw"
    private const val OPEN_FOR_MS = 5 * 60_000L

    /** Public Socket.IO server; it receives events but sends none back. */
    const val SOCKET_IO = "https://ws.postman-echo.com"
  }
}
