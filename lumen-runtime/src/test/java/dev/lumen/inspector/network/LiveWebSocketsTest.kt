package dev.lumen.inspector.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LiveWebSocketsTest {

  private class Socket(override val requestId: String, override val url: String) : LiveWebSockets.Socket {
    override fun sendText(text: String) = true

    override fun sendBinary(bytes: ByteArray) = true

    override fun close(code: Int, reason: String?) = true

    override fun pushText(text: String) = LiveWebSockets.Delivery.DELIVERED

    override fun pushBinary(bytes: ByteArray) = LiveWebSockets.Delivery.DELIVERED
  }

  private val chat = Socket("4242.17", "wss://ws.example.com/chat")
  private val feed = Socket("4242.170", "wss://ws.example.com/feed")

  @Test
  fun requestIdMatchesExactlyNeverAsAPrefix() {
    assertSame(chat, LiveWebSockets.pick("4242.17", null, listOf(chat, feed)).socket)
    assertSame(feed, LiveWebSockets.pick("4242.170", null, listOf(chat, feed)).socket)
    val missing = LiveWebSockets.pick("4242.1", null, listOf(chat))
    assertNull(missing.socket)
    assertEquals("no open WebSocket has id 4242.1; open: 4242.17 wss://ws.example.com/chat", missing.error)
  }

  @Test
  fun urlContainsIsCaseInsensitiveAndMustBeUnique() {
    assertSame(feed, LiveWebSockets.pick(null, "/FEED", listOf(chat, feed)).socket)
    assertEquals(
      "2 open WebSockets match 'example', pick one by id: 4242.17 wss://ws.example.com/chat, " +
        "4242.170 wss://ws.example.com/feed",
      LiveWebSockets.pick(null, "example", listOf(chat, feed)).error,
    )
  }

  @Test
  fun urlSchemesMatchInEitherSpelling() {
    // OkHttp reports wss://host as https://host.
    val okhttp = Socket("7.1", "https://ws.example.com/chat")
    assertSame(okhttp, LiveWebSockets.pick(null, "wss://ws.example.com/chat", listOf(okhttp)).socket)
    assertSame(okhttp, LiveWebSockets.pick(null, "WSS://ws.example.com/chat", listOf(okhttp, feed)).socket)
    // chat is spelled wss://, okhttp https://: one needle matches both, so neither is picked.
    assertNull(LiveWebSockets.pick(null, "https://ws.example.com/chat", listOf(chat, okhttp)).socket)
    val plain = Socket("7.2", "http://10.0.2.2:8080/socket")
    assertSame(plain, LiveWebSockets.pick(null, "ws://10.0.2.2", listOf(okhttp, plain)).socket)
    assertEquals(
      "no open WebSocket URL contains 'wss://10.0.2.2'; open: 7.1 https://ws.example.com/chat, " +
        "7.2 http://10.0.2.2:8080/socket",
      LiveWebSockets.pick(null, "wss://10.0.2.2", listOf(okhttp, plain)).error,
    )
  }

  @Test
  fun socketIoPicksAmongSocketIoConnectionsOnly() {
    val io = Socket("5.1", "https://ws.example.com/socket.io/?EIO=4&transport=websocket")
    val io2 = Socket("5.2", "https://other.example.com/socket.io/?EIO=3&transport=websocket")
    assertSame(io, LiveWebSockets.pick(null, null, listOf(chat, io), socketIo = true).socket)
    assertSame(io2, LiveWebSockets.pick(null, "other", listOf(chat, io, io2), socketIo = true).socket)
    assertEquals(
      "2 open Socket.IO connections, pick one: 5.1 https://ws.example.com/socket.io/?EIO=4&transport=websocket, " +
        "5.2 https://other.example.com/socket.io/?EIO=3&transport=websocket",
      LiveWebSockets.pick(null, null, listOf(chat, io, io2), socketIo = true).error,
    )
    // "example" matches chat too, but chat is not Socket.IO.
    assertEquals(
      "no open Socket.IO connection URL contains '/chat'; open: 4242.17 wss://ws.example.com/chat, " +
        "5.1 https://ws.example.com/socket.io/?EIO=4&transport=websocket",
      LiveWebSockets.pick(null, "/chat", listOf(chat, io), socketIo = true).error,
    )
    assertEquals(
      "4242.17 wss://ws.example.com/chat is not a Socket.IO connection (its URL has no EIO=); " +
        "push or send raw frames on it instead",
      LiveWebSockets.pick("4242.17", null, listOf(chat, io), socketIo = true).error,
    )
  }

  @Test
  fun withoutCriteriaOnlyASingleSocketIsPicked() {
    assertSame(chat, LiveWebSockets.pick(null, null, listOf(chat)).socket)
    assertEquals("no open WebSocket", LiveWebSockets.pick(null, null, emptyList()).error)
    assertEquals(
      "2 open WebSockets, pick one: 4242.17 wss://ws.example.com/chat, 4242.170 wss://ws.example.com/feed",
      LiveWebSockets.pick(null, null, listOf(chat, feed)).error,
    )
  }

  @Test
  fun longUrlsAreClippedInMessages() {
    val long = Socket("1.2", "wss://example.com/" + "x".repeat(200))
    val described = LiveWebSockets.describe(listOf(long))
    assertEquals("1.2 ".length + 100, described.length)
    assertEquals('…', described.last())
  }

  @Test
  fun registryKeepsOpenSocketsInOrder() {
    LiveWebSockets.register(chat)
    LiveWebSockets.register(feed)
    try {
      assertEquals(listOf(chat, feed), LiveWebSockets.list().filter { it === chat || it === feed })
      LiveWebSockets.unregister(chat.requestId)
      assertEquals(listOf(feed), LiveWebSockets.list().filter { it === chat || it === feed })
    } finally {
      LiveWebSockets.unregister(chat.requestId)
      LiveWebSockets.unregister(feed.requestId)
    }
  }
}
