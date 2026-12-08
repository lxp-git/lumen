package dev.lumen.inspector.console

import dev.lumen.LumenAgent
import dev.lumen.inspector.network.LiveWebSockets
import dev.lumen.store.NetworkRecord
import org.json.JSONObject

/**
 * The Console's `ws` commands, which play either side of the app's open WebSockets: push a
 * frame the app receives as if the server had sent it, or send one as the app would.
 * [dev.lumen.inspector.protocol.module.Runtime.evaluate] calls this; each reply is one line
 * of text, the shape Chrome shows a string result in.
 *
 * ```
 * ws.push('{"type":"notice"}')      the app receives it; the server never sees it
 * ws.push({type: 'notice'})         objects and arrays become JSON
 * ws.send('{"action":"test"}')      the app sends it to the server
 * ws.pushEvent('chat', {text: 'hi'})   Socket.IO: 42["chat",{"text":"hi"}] to the app
 * ws.sendEvent('chat', {text: 'hi'})   Socket.IO: the same, from the app to the server
 * ws('chat').push('hi')             pick by request id or URL substring
 * ws.list()   ws.close(1000, 'bye')   ws.help()
 * ```
 *
 * Arguments are literals only: see [WsCommandParser].
 */
object WsConsole {
  private const val USAGE =
    "ws.push('text' | {json} | new Uint8Array([…])) · ws.send(…) · ws.pushEvent('name', …args) · " +
      "ws.sendEvent('name', …args) · ws.list() · ws.close(code?, reason?) · ws('id or URL part').push(…)"

  const val HELP =
    "ws.push makes the app receive a frame as if the server had sent it (the server never sees it); " +
      "ws.send sends one from the app to the server; pushEvent / sendEvent do the same with Socket.IO " +
      "events. $USAGE. Lumen runs no JavaScript: the Console shows the app's logcat and takes these ws commands"

  /** How much of a Socket.IO frame replies quote. */
  private const val QUOTE_CHARS = 120

  /**
   * The reply to Console input [expression], or null when it is not a `ws` command. Chrome
   * evaluates Console text in several ways, and only Enter may send or close: that call has
   * [objectGroup] `console` and no [throwOnSideEffect]. Eager preview while typing
   * (throwOnSideEffect), live expressions and watches only say what would happen, and
   * unfinished input gets no reply. Autocomplete probes (`completion`) get none at all.
   */
  @JvmStatic
  fun evaluate(expression: String, objectGroup: String?, throwOnSideEffect: Boolean): String? =
    evaluate(expression, objectGroup, throwOnSideEffect, LiveWebSockets::list) { id ->
      LumenAgent.store?.network?.get(id)
    }

  internal fun evaluate(
    expression: String,
    objectGroup: String?,
    throwOnSideEffect: Boolean,
    sockets: () -> List<LiveWebSockets.Socket>,
    record: (String) -> NetworkRecord?,
  ): String? {
    if (objectGroup == "completion") return null
    return evaluate(expression, objectGroup == "console" && !throwOnSideEffect, sockets, record)
  }

  /**
   * Runtime.evaluate's result for a preview (throwOnSideEffect) that [evaluate] has no reply
   * for: V8's answer to code it will not run while previewing. Chrome shows no preview for it,
   * where an `undefined` result puts the word under the prompt on every keystroke.
   */
  @JvmStatic
  fun previewRefusal(): JSONObject {
    val error = JSONObject()
      .put("type", "object")
      .put("subtype", "error")
      .put("className", "EvalError")
      .put("description", "EvalError: Possible side-effect in debug-evaluate")
    val details = JSONObject()
      .put("exceptionId", 1)
      .put("text", "Uncaught")
      .put("lineNumber", 0)
      .put("columnNumber", 0)
      .put("exception", error)
    return JSONObject().put("result", error).put("exceptionDetails", details)
  }

  /** [run] false: nothing is sent or closed (see the public [evaluate]). */
  internal fun evaluate(
    expression: String,
    run: Boolean,
    sockets: () -> List<LiveWebSockets.Socket>,
    record: (String) -> NetworkRecord?,
  ): String? {
    val commands = try {
      WsCommandParser(expression).parse()
    } catch (e: NotWsCommand) {
      return null
    } catch (e: WsParseError) {
      return if (run) "✗ ${e.message} (${where(expression, e.offset)}). Usage: $USAGE" else null
    }
    // In order, and a statement that fails stops the rest, as in JavaScript. What ran before it
    // stays done, so the reply says what that was, or a retry would push or send it again.
    val done = ArrayList<String>()
    for (command in commands) {
      val result = Execution(run, sockets(), record).execute(command)
      if (result.failed) {
        if (!run || done.isEmpty()) return result.text
        return result.text + ". Already done: " + done.joinToString(" · ")
      }
      done += result.text
    }
    return done.lastOrNull() ?: ""
  }

  private class Reply(val text: String, val failed: Boolean)

  private class Execution(
    private val run: Boolean,
    private val sockets: List<LiveWebSockets.Socket>,
    private val record: (String) -> NetworkRecord?,
  ) {
    fun execute(command: WsCommand): Reply = when (command.method) {
      null -> if (command.selector == null) ok(list()) else describe(command.selector)
      "list" -> ok(list())
      "help" -> ok(HELP)
      "send" -> transmit(command.selector, command.args[0], push = false)
      "push" -> transmit(command.selector, command.args[0], push = true)
      "sendEvent" -> event(command, push = false)
      "pushEvent" -> event(command, push = true)
      "close" -> close(command)
      else -> fail("ws has no method '${command.method}'") // the parser already rejects these
    }

    private fun list(): String = when (sockets.size) {
      0 -> "no open WebSocket"
      1 -> "1 open WebSocket: " + LiveWebSockets.describe(sockets, ::name)
      else -> "${sockets.size} open WebSockets: " + LiveWebSockets.describe(sockets, ::name)
    }

    private fun describe(selector: String): Reply {
      val pick = pick(selector)
      val socket = pick.socket ?: return fail(pick.error)
      return ok(LiveWebSockets.describe(listOf(socket), ::name))
    }

    /** ws.push / ws.send: one raw frame, text or (for a Uint8Array) binary. */
    private fun transmit(selector: String?, arg: JsValue, push: Boolean): Reply {
      val pick = pick(selector, socketIo = false)
      val socket = pick.socket ?: return fail(pick.error)
      val binary = (arg as? JsValue.Bytes)?.value
      val text = if (binary == null) frameText(arg) else null
      val frame = if (binary != null) {
        "${binary.size}-byte binary frame"
      } else {
        "${text!!.toByteArray(Charsets.UTF_8).size}-byte text frame"
      }
      return if (push) {
        deliver(socket, "a $frame") { if (binary != null) it.pushBinary(binary) else it.pushText(text!!) }
      } else {
        send(socket, "a $frame") { if (binary != null) it.sendBinary(binary) else it.sendText(text!!) }
      }
    }

    /** ws.pushEvent / ws.sendEvent: a Socket.IO EVENT packet in an Engine.IO message, 42[…]. */
    private fun event(command: WsCommand, push: Boolean): Reply {
      val pick = pick(command.selector, socketIo = true)
      val socket = pick.socket ?: return fail(pick.error)
      val name = (command.args[0] as JsValue.Str).value
      val frame = "42" + Json.stringify(JsValue.Arr(command.args))!! // the parser rejects bytes
      val quoted = if (frame.length <= QUOTE_CHARS) frame else frame.take(QUOTE_CHARS - 1) + "…"
      val what = "Socket.IO event '$name' as $quoted"
      return if (push) deliver(socket, what) { it.pushText(frame) } else send(socket, what) { it.sendText(frame) }
    }

    private fun deliver(
      socket: LiveWebSockets.Socket,
      what: String,
      action: (LiveWebSockets.Socket) -> LiveWebSockets.Delivery,
    ): Reply {
      val target = target(socket)
      if (!run) return ok("would push $what to the app on $target")
      val delivery = try {
        action(socket)
      } catch (t: Throwable) {
        return fail("push failed: $t")
      }
      delivery.problem(socket.requestId)?.let { return fail(it) }
      return if (delivery.state == LiveWebSockets.Delivery.State.DELIVERED) {
        ok("✓ the app received $what on $target, as if from the server")
      } else {
        ok("✓ pushed $what to the app on $target; its listener has not returned yet")
      }
    }

    private fun send(socket: LiveWebSockets.Socket, what: String, action: (LiveWebSockets.Socket) -> Boolean): Reply {
      val target = target(socket)
      if (!run) return ok("would send $what to $target")
      val sent = try {
        action(socket)
      } catch (t: Throwable) {
        return fail("send failed: $t")
      }
      if (!sent) return fail("OkHttp refused the frame: ${socket.requestId} is closing or its send queue is full")
      return ok("✓ sent $what to $target")
    }

    private fun close(command: WsCommand): Reply {
      val pick = pick(command.selector)
      val socket = pick.socket ?: return fail(pick.error)
      val code = (command.args.getOrNull(0) as? JsValue.Num)?.intIn(0, 65535) ?: 1000
      val reason = (command.args.getOrNull(1) as? JsValue.Str)?.value
      val target = target(socket)
      if (!run) return ok("would close $target with $code")
      val closing = try {
        socket.close(code, reason)
      } catch (e: IllegalArgumentException) {
        return fail(e.message ?: "invalid close code or reason")
      }
      if (!closing) return fail("${socket.requestId} is already closing")
      // Gone for ws.send right away; OkHttp reports onClosed only after the server answers.
      LiveWebSockets.unregister(socket.requestId)
      return ok("✓ closing $target with $code" + (reason?.let { " '$it'" } ?: ""))
    }

    private fun pick(selector: String?, socketIo: Boolean = false): LiveWebSockets.Pick =
      if (selector != null) {
        LiveWebSockets.pickBySelector(selector, sockets, record, ::name, socketIo)
      } else {
        LiveWebSockets.pick(null, null, sockets, record, ::name, socketIo)
      }

    private fun target(socket: LiveWebSockets.Socket): String =
      LiveWebSockets.describe(listOf(socket))

    private fun name(id: String) = "ws('$id')"

    private fun ok(text: String) = Reply(text, failed = false)

    private fun fail(message: String?) = Reply("✗ " + (message ?: "failed"), failed = true)

    /** The frame's text, as JavaScript would turn the value into one; objects become JSON. */
    private fun frameText(value: JsValue): String = when (value) {
      is JsValue.Str -> value.value
      is JsValue.Num -> Json.number(value.value)
      is JsValue.Bool -> value.value.toString()
      JsValue.Null -> "null"
      is JsValue.Obj, is JsValue.Arr -> Json.stringify(value)!! // the parser rejects nested bytes
      is JsValue.Bytes -> error("bytes are sent as a binary frame")
    }
  }

  /** `column 9`, or `line 2, column 3` for multi-line input. */
  private fun where(text: String, offset: Int): String {
    val before = text.substring(0, offset.coerceIn(0, text.length))
    val line = before.count { it == '\n' } + 1
    val column = offset - (before.lastIndexOf('\n') + 1) + 1
    return if (line == 1 && '\n' !in text) "column $column" else "line $line, column $column"
  }
}
