package dev.lumen.inspector.console

import dev.lumen.inspector.network.LiveWebSockets
import dev.lumen.store.NetworkRecord
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WsConsoleTest {

  private class FakeSocket(override val requestId: String, override val url: String) : LiveWebSockets.Socket {
    var accept = true
    val texts = ArrayList<String>()
    val binaries = ArrayList<ByteArray>()
    var closed: Pair<Int, String?>? = null

    /** What the app's listener got, as if from the server. */
    val pushedTexts = ArrayList<String>()
    val pushedBinaries = ArrayList<ByteArray>()
    var delivery = LiveWebSockets.Delivery.DELIVERED

    override fun pushText(text: String): LiveWebSockets.Delivery {
      if (delivery.state != LiveWebSockets.Delivery.State.CLOSED) pushedTexts += text
      return delivery
    }

    override fun pushBinary(bytes: ByteArray): LiveWebSockets.Delivery {
      if (delivery.state != LiveWebSockets.Delivery.State.CLOSED) pushedBinaries += bytes
      return delivery
    }

    override fun sendText(text: String): Boolean {
      if (accept) texts += text
      return accept
    }

    override fun sendBinary(bytes: ByteArray): Boolean {
      if (accept) binaries += bytes
      return accept
    }

    override fun close(code: Int, reason: String?): Boolean {
      // OkHttp's own check, so the console shows its message.
      require(code in 1000..4999) { "Code must be in range [1000,5000): $code" }
      closed = code to reason
      return true
    }
  }

  private val chat = FakeSocket("4242.17", "wss://ws.example.com/chat")
  private val feed = FakeSocket("4242.30", "wss://ws.example.com/feed?token=x")
  private val io = FakeSocket("4242.40", "https://ws.example.com/socket.io/?EIO=4&transport=websocket")

  private fun run(expression: String, vararg sockets: FakeSocket, records: Map<String, NetworkRecord> = emptyMap()) =
    WsConsole.evaluate(expression, run = true, sockets = { sockets.toList() }, record = { records[it] })

  private fun preview(expression: String, vararg sockets: FakeSocket) =
    WsConsole.evaluate(expression, run = false, sockets = { sockets.toList() }, record = { null })

  private fun wsRecord(id: String, url: String) = NetworkRecord(
    requestId = id,
    url = url,
    method = "GET",
    requestHeaders = emptyMap(),
    requestBody = null,
    startedAtMs = 0,
    startedAtMonotonicMs = 0,
    isWebSocket = true,
  )

  @Test
  fun sendsTheTypedTextToTheOnlyOpenSocket() {
    assertEquals(
      "✓ sent a 17-byte text frame to 4242.17 wss://ws.example.com/chat",
      run("""window.ws.send('{"action":"test"}')""", chat),
    )
    assertEquals(listOf("""{"action":"test"}"""), chat.texts)
  }

  @Test
  fun objectsAndArraysGoOutAsJavaScriptWouldStringifyThem() {
    run(
      """ws.send({action: 'test', n: 1.50, ok: true, none: null, list: [1, "two", {}], 'quoted key': `x`, 2: 'b', 1: 'a',})""",
      chat,
    )
    // Array-index keys first and ascending, then the rest in the order written.
    assertEquals(
      """{"1":"a","2":"b","action":"test","n":1.5,"ok":true,"none":null,"list":[1,"two",{}],"quoted key":"x"}""",
      chat.texts.single(),
    )
  }

  @Test
  fun numbersPrimitivesAndJsonStringify() {
    run("ws.send(JSON.stringify({a: [1e21, 1e-7, 0x10, -0.5, 1_000, .5, 5., 100]}))", chat)
    run("ws.send(42); ws.send(true); ws.send(null); ws.send(JSON.stringify('hi'))", chat)
    assertEquals(
      listOf("""{"a":[1e+21,1e-7,16,-0.5,1000,0.5,5,100]}""", "42", "true", "null", "\"hi\""),
      chat.texts,
    )
  }

  @Test
  fun stringsKeepJavaScriptEscapes() {
    run("""ws.send('a\'b\"c\\d\n\t\x41\u0042\u{1F600}\
z')""", chat)
    run("ws.send(`two\nlines`)", chat)
    run("ws.send(\"\\u0001 \\ud800\")", chat)
    assertEquals("a'b\"c\\d\n\tAB\uD83D\uDE00z", chat.texts[0])
    assertEquals("two\nlines", chat.texts[1])
    assertEquals("\u0001 \uD800", chat.texts[2])
    // JSON escapes control characters and lone surrogates.
    assertEquals("\"\\u0001 \\ud800\"", Json.stringify(JsValue.Str("\u0001 \uD800")))
  }

  @Test
  fun uint8ArraysAreBinaryFrames() {
    assertEquals(
      "✓ sent a 3-byte binary frame to 4242.17 wss://ws.example.com/chat",
      run("ws.send(new Uint8Array([1, 2, 255]))", chat),
    )
    run("ws.send(Uint8Array.fromBase64('AQID')); ws.send(Uint8Array.fromHex('0aff'))", chat)
    assertArrayEquals(byteArrayOf(1, 2, -1), chat.binaries[0])
    assertArrayEquals(byteArrayOf(1, 2, 3), chat.binaries[1])
    assertArrayEquals(byteArrayOf(10, -1), chat.binaries[2])
    assertTrue(chat.texts.isEmpty())
  }

  @Test
  fun previewWhileTypingNeverSendsOrCloses() {
    assertEquals(
      "would send a 17-byte text frame to 4242.17 wss://ws.example.com/chat",
      preview("""ws.send('{"action":"test"}')""", chat),
    )
    assertEquals("would close 4242.17 wss://ws.example.com/chat with 1000", preview("ws.close()", chat))
    assertEquals("1 open WebSocket: ws('4242.17') wss://ws.example.com/chat", preview("ws", chat))
    // Unfinished input gets no preview at all.
    assertNull(preview("ws.send('{\"act", chat))
    assertNull(preview("ws.", chat))
    assertTrue(chat.texts.isEmpty())
    assertNull(chat.closed)
  }

  @Test
  fun onlyEnterInTheConsoleSendsOrPushes() {
    // How Chrome calls Runtime.evaluate: Enter, eager preview while typing, a live
    // expression, an argument hint, autocomplete. Only the first may act.
    fun chrome(expression: String, objectGroup: String?, throwOnSideEffect: Boolean) = WsConsole.evaluate(
      expression, objectGroup, throwOnSideEffect, sockets = { listOf(chat, io) }, record = { null },
    )
    for ((expression, wouldDo) in listOf(
      "ws('chat').send('x')" to "would send a 1-byte text frame to 4242.17 wss://ws.example.com/chat",
      "ws('chat').push('x')" to "would push a 1-byte text frame to the app on 4242.17 wss://ws.example.com/chat",
      "ws.pushEvent('chat', 1)" to "would push Socket.IO event 'chat' as 42[\"chat\",1] to the app on " +
        "4242.40 https://ws.example.com/socket.io/?EIO=4&transport=websocket",
    )) {
      assertEquals(wouldDo, chrome(expression, null, true))
      assertEquals(wouldDo, chrome(expression, "", false))
      assertEquals(wouldDo, chrome(expression, "live-expression", true))
      assertEquals(wouldDo, chrome(expression, "argumentsHint", true))
      assertEquals(wouldDo, chrome(expression, "console", true))
      assertNull(chrome(expression, "completion", false))
    }
    assertTrue(chat.texts.isEmpty() && chat.pushedTexts.isEmpty() && io.pushedTexts.isEmpty())
    assertEquals(
      "✓ sent a 1-byte text frame to 4242.17 wss://ws.example.com/chat",
      chrome("ws('chat').send('x')", "console", false),
    )
    assertEquals(
      "✓ the app received a 1-byte text frame on 4242.17 wss://ws.example.com/chat, as if from the server",
      chrome("ws('chat').push('x')", "console", false),
    )
    chrome("ws.pushEvent('chat', 1)", "console", false)
    assertEquals(listOf("x"), chat.texts)
    assertEquals(listOf("x"), chat.pushedTexts)
    assertEquals(listOf("42[\"chat\",1]"), io.pushedTexts)
  }

  @Test
  fun pushDeliversToTheAppAndNeverToTheServer() {
    assertEquals(
      "✓ the app received a 35-byte text frame on 4242.17 wss://ws.example.com/chat, as if from the server",
      run("window.ws.push({type: 'notice', text: 'hi', n: 1})", chat),
    )
    run("ws.push(new Uint8Array([1, 2, 3]))", chat)
    assertEquals(listOf("""{"type":"notice","text":"hi","n":1}"""), chat.pushedTexts)
    assertArrayEquals(byteArrayOf(1, 2, 3), chat.pushedBinaries.single())
    assertTrue(chat.texts.isEmpty() && chat.binaries.isEmpty())
    assertEquals(
      "would push a 3-byte binary frame to the app on 4242.17 wss://ws.example.com/chat",
      preview("ws.push(Uint8Array.fromHex('0a0b0c'))", chat),
    )
  }

  @Test
  fun pushSaysWhenTheAppThrewOrTheSocketWentAway() {
    chat.delivery = LiveWebSockets.Delivery.threw(IllegalStateException("bad message"))
    assertEquals(
      "✗ the app's listener threw java.lang.IllegalStateException: bad message. As OkHttp does when " +
        "that happens with a frame from the server, the socket failed and the app got onFailure",
      run("ws.push('{oops')", chat),
    )
    chat.delivery = LiveWebSockets.Delivery.CLOSED
    assertEquals("✗ 4242.17 closed before the frame reached the app", run("ws.push('x')", chat))
    chat.delivery = LiveWebSockets.Delivery.RUNNING
    assertEquals(
      "✓ pushed a 1-byte text frame to the app on 4242.17 wss://ws.example.com/chat; " +
        "its listener has not returned yet",
      run("ws.push('x')", chat),
    )
  }

  @Test
  fun socketIoEventsAreEventPacketsOnTheSocketIoConnection() {
    // With a plain socket open too, events still pick the only Socket.IO connection.
    assertEquals(
      "✓ the app received Socket.IO event 'chat message' as 42[\"chat message\",{\"text\":\"hi\"},2] on " +
        "4242.40 https://ws.example.com/socket.io/?EIO=4&transport=websocket, as if from the server",
      run("ws.pushEvent('chat message', {text: 'hi'}, 2)", chat, io),
    )
    assertEquals(
      "✓ sent Socket.IO event 'refresh' as 42[\"refresh\"] to 4242.40 " +
        "https://ws.example.com/socket.io/?EIO=4&transport=websocket",
      run("ws.sendEvent('refresh')", chat, io),
    )
    assertEquals(listOf("42[\"chat message\",{\"text\":\"hi\"},2]"), io.pushedTexts)
    assertEquals(listOf("42[\"refresh\"]"), io.texts)
    assertEquals(
      "✗ ws('4242.17') wss://ws.example.com/chat is not a Socket.IO connection (its URL has no EIO=); " +
        "push or send raw frames on it instead",
      run("ws('4242.17').pushEvent('x')", chat, io),
    )
    assertEquals("✗ no open Socket.IO connection; open: ws('4242.17') wss://ws.example.com/chat", run("ws.pushEvent('x')", chat))
    // Raw frames reach any namespace: 42/admin,[…] is the /admin namespace.
    run("ws('socket.io').push('42/admin,[\"chat\",1]')", chat, io)
    assertEquals("42/admin,[\"chat\",1]", io.pushedTexts.last())
  }

  @Test
  fun wrongVerbsPointToTheRightOnes() {
    assertTrue(run("ws.emit('chat', 1)", io)!!.contains("ws.pushEvent('name', …) makes the app receive an event"))
    assertTrue(run("ws.receive('x')", chat)!!.contains("use ws.push(…)"))
    assertTrue(run("ws.pushEvent('connect')", io)!!.contains("'connect' is reserved"))
    assertTrue(run("ws.pushEvent({a: 1})", io)!!.contains("takes the Socket.IO event name first"))
    assertTrue(run("ws.sendEvent('x', new Uint8Array([1]))", io)!!.contains("binary attachments are not supported"))
    assertTrue(io.pushedTexts.isEmpty() && io.texts.isEmpty())
  }

  @Test
  fun severalOpenSocketsMustBePicked() {
    assertEquals(
      "✗ 2 open WebSockets, pick one: ws('4242.17') wss://ws.example.com/chat, " +
        "ws('4242.30') wss://ws.example.com/feed?token=x",
      run("ws.send('x')", chat, feed),
    )
    assertTrue(chat.texts.isEmpty() && feed.texts.isEmpty())

    run("ws('FEED').send('by url')", chat, feed)
    run("ws('4242.17').send('by id'); ws(4242.17).send('by number')", chat, feed)
    assertEquals(listOf("by url"), feed.texts)
    assertEquals(listOf("by id", "by number"), chat.texts)

    assertEquals(
      "✗ 2 open WebSockets match 'example', pick one by id: ws('4242.17') wss://ws.example.com/chat, " +
        "ws('4242.30') wss://ws.example.com/feed?token=x",
      run("ws('example').send('x')", chat, feed),
    )
  }

  @Test
  fun saysWhyASocketCannotSend() {
    assertEquals("✗ no open WebSocket", run("ws.send('x')"))
    val records = mapOf(
      "4242.9" to wsRecord("4242.9", "https://ws.example.com/socket.io/?EIO=4&transport=polling&sid=a"),
      "4242.5" to wsRecord("4242.5", "wss://ws.example.com/old"),
    )
    assertEquals(
      "✗ 4242.9 is a Socket.IO polling session; only the websocket transport can push or send; " +
        "open: ws('4242.17') wss://ws.example.com/chat",
      run("ws('4242.9').send('x')", chat, records = records),
    )
    assertEquals("✗ WebSocket 4242.5 is closed", run("ws('4242.5').send('x')", records = records))
    assertEquals("✗ no open WebSocket URL contains 'nope'; open: ws('4242.17') wss://ws.example.com/chat",
      run("ws('nope').send('x')", chat))
  }

  @Test
  fun refusedFramesAreErrors() {
    chat.accept = false
    assertEquals(
      "✗ OkHttp refused the frame: 4242.17 is closing or its send queue is full",
      run("ws.send('x')", chat),
    )
  }

  @Test
  fun wholeInputParsesBeforeAnythingRuns() {
    val reply = run("ws.send('a'); ws.send(oops)", chat)!!
    assertTrue(reply, reply.startsWith("✗ 'oops' is not a literal"))
    assertTrue(reply, reply.contains("(column 23)"))
    assertTrue(chat.texts.isEmpty())

    run("ws.send('a'); ws.send('b')\nws.send('c') // done", chat)
    assertEquals(listOf("a", "b", "c"), chat.texts)
  }

  @Test
  fun previewsWithNoReplyGetTheRefusalChromeShowsNothingFor() {
    // Chrome hides an eager preview whose exceptionDetails.exception.description is not a
    // TypeError; this text is V8's own, which live expressions offer to evaluate anyway.
    val details = WsConsole.previewRefusal().getJSONObject("exceptionDetails")
    assertTrue(details.getJSONObject("exception").getString("description")
      .startsWith("EvalError: Possible side-effect in debug-evaluate"))
  }

  @Test
  fun aFailingStatementSaysWhatRanBeforeIt() {
    assertEquals(
      "✗ no open WebSocket URL contains 'nope'; open: ws('4242.17') wss://ws.example.com/chat. " +
        "Already done: ✓ the app received a 1-byte text frame on 4242.17 wss://ws.example.com/chat, as if from the server",
      run("ws('chat').push('a'); ws('nope').push('b')", chat),
    )
    assertEquals(listOf("a"), chat.pushedTexts)

    feed.accept = false
    assertEquals(
      "✗ OkHttp refused the frame: 4242.30 is closing or its send queue is full. Already done: " +
        "✓ sent a 1-byte text frame to 4242.17 wss://ws.example.com/chat · " +
        "✓ sent a 1-byte text frame to 4242.17 wss://ws.example.com/chat",
      run("ws('chat').send('a'); ws('chat').send('b'); ws('feed').send('c'); ws('chat').send('d')", chat, feed),
    )
    assertEquals(listOf("a", "b"), chat.texts) // 'd' came after the failure

    // Nothing runs in a preview, so it names only the statement that could not.
    assertEquals(
      "✗ no open WebSocket URL contains 'nope'; open: ws('4242.17') wss://ws.example.com/chat",
      preview("ws('chat').push('a'); ws('nope').push('b')", chat),
    )
  }

  @Test
  fun inputThatIsNotAWsCommandIsLeftToTheCaller() {
    for (input in listOf("1 + 1", "window.location", "window", "wss", "", "  ;  ", "navigator.userAgent")) {
      assertNull(input, run(input, chat))
    }
    val reply = run("ws.list(); 1 + 1", chat)!!
    assertTrue(reply, reply.startsWith("✗ only ws commands can follow ws commands"))
  }

  @Test
  fun listHelpAndClose() {
    assertEquals(
      "2 open WebSockets: ws('4242.17') wss://ws.example.com/chat, ws('4242.30') wss://ws.example.com/feed?token=x",
      run("ws", chat, feed),
    )
    assertEquals("no open WebSocket", run("ws.list()"))
    assertEquals(WsConsole.HELP, run("ws.help()"))
    assertEquals("ws('4242.30') wss://ws.example.com/feed?token=x", run("ws('feed')", chat, feed))

    assertEquals(
      "✓ closing 4242.17 wss://ws.example.com/chat with 4000 'bye'",
      run("ws('chat').close(4000, 'bye')", chat, feed),
    )
    assertEquals(4000 to "bye", chat.closed)
    assertEquals("✗ Code must be in range [1000,5000): 999", run("ws.close(999)", feed))
  }

  @Test
  fun parseErrorsSayWhatIsWrong() {
    fun error(input: String) = run(input, chat)!!.also { assertTrue(it, it.startsWith("✗ ")) }

    assertTrue(error("ws.sned('x')").startsWith("✗ ws has no method 'sned'; it has push, send, pushEvent, sendEvent, list, close and help (column 4)"))
    assertTrue(error("ws.send('x', 'y')").contains("ws.send(…) takes one argument"))
    assertTrue(error("ws.send").contains("ws.send is a method; call it"))
    assertTrue(error("ws.send({a})").contains("'a' needs a value"))
    assertTrue(error("ws.send(`\${x}`)").contains("template substitutions"))
    assertTrue(error("ws.send(new Uint8Array([256]))").contains("integers from 0 to 255"))
    assertTrue(error("ws.send({b: new Uint8Array([1])})").contains("only be a frame on its own"))
    assertTrue(error("ws.send('a'\nws.send('b'))").contains("(line 2, column 1)"))
    assertTrue(error("ws.close('soon')").contains("code is a number"))
    assertTrue(error("ws('a', 'b').send('x')").contains("ws(…) takes one id or URL part"))
    assertTrue(error("ws.send(0777)").contains("legacy octal"))
    assertTrue(error("ws.send(10n)").contains("BigInt"))
    assertTrue(chat.texts.isEmpty())
  }

  @Test
  fun unicodeLineSeparatorsEndStatementsButStayInsideStrings() {
    run("ws.send('a')\u2028ws.send('b\u2029c')\uFEFF", chat)
    assertEquals(listOf("a", "b\u2029c"), chat.texts)
  }

  @Test
  fun base64AcceptsPaddingVariantsAndRejectsGarbage() {
    assertArrayEquals(byteArrayOf(1), Base64Codec.decode("AQ=="))
    assertArrayEquals(byteArrayOf(1), Base64Codec.decode("AQ"))
    assertArrayEquals(byteArrayOf(-5, -1), Base64Codec.decode("-_8"))
    assertArrayEquals(byteArrayOf(), Base64Codec.decode(""))
    assertNull(Base64Codec.decode("A"))
    assertNull(Base64Codec.decode("AQ==AQ"))
    assertNull(Base64Codec.decode("A*"))
  }
}
