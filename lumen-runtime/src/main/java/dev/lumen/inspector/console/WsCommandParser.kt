package dev.lumen.inspector.console

import java.math.BigDecimal
import java.math.BigInteger

/**
 * One Console statement: `[window.]ws[('selector')][.method(args)]`. [method] is null for a
 * bare `ws` or `ws('…')`.
 */
internal class WsCommand(
  val selector: String?,
  val method: String?,
  val args: List<JsValue>,
)

/** A JavaScript literal, the only kind of argument the Console takes. */
internal sealed class JsValue {
  class Str(val value: String) : JsValue()

  /** [raw] is the literal as typed, so `ws(4242.170)` keeps its trailing zero. */
  class Num(val value: BigDecimal, val raw: String) : JsValue()

  class Bool(val value: Boolean) : JsValue()

  object Null : JsValue()

  class Obj(val entries: Map<String, JsValue>) : JsValue()

  class Arr(val items: List<JsValue>) : JsValue()

  /** `new Uint8Array([…])`, `Uint8Array.fromBase64('…')` or `Uint8Array.fromHex('…')`. */
  class Bytes(val value: ByteArray) : JsValue()
}

/** The input is not a `ws` command at all; the caller answers it some other way. */
internal class NotWsCommand : Exception()

/** [offset] is where in the input it went wrong, 0-based. */
internal class WsParseError(message: String, val offset: Int) : Exception(message)

/**
 * Parses what the Console runs. Lumen has no JavaScript engine, so this is a small
 * JavaScript-shaped language: `ws` commands whose arguments are literals (strings with JS
 * escapes, template strings without `${}`, numbers, objects, arrays, `JSON.stringify(…)`,
 * `Uint8Array`). Statements are separated by `;` or line breaks. Input is parsed whole
 * before anything runs, so a typo never leaves half the commands sent.
 */
internal class WsCommandParser(private val src: String) {
  private var pos = 0

  fun parse(): List<WsCommand> {
    val commands = ArrayList<WsCommand>()
    skipSpace()
    while (pos < src.length) {
      if (eat(';')) {
        skipSpace()
        continue
      }
      commands += statement(first = commands.isEmpty())
      val newline = skipSpace()
      if (pos >= src.length) break
      if (!eat(';') && !newline) fail("expected ';' or the end of the input")
      skipSpace()
    }
    if (commands.isEmpty()) throw NotWsCommand()
    return commands
  }

  private fun statement(first: Boolean): WsCommand {
    val start = pos
    var name = identifier()
    if (name == "window" || name == "globalThis") {
      skipSpace()
      if (eat('.')) {
        skipSpace()
        name = identifier()
      } else {
        name = null
      }
    }
    if (name != "ws") {
      if (first) throw NotWsCommand()
      pos = start
      fail("only ws commands can follow ws commands")
    }
    skipSpace()
    var selector: String? = null
    if (eat('(')) {
      val args = arguments()
      selector = when (val arg = args.singleOrNull()) {
        is JsValue.Str -> arg.value
        is JsValue.Num -> arg.raw
        else -> fail("ws(…) takes one id or URL part, e.g. ws('4242.17') or ws('chat')")
      }
      skipSpace()
    }
    if (!eat('.')) return WsCommand(selector, null, emptyList())
    skipSpace()
    val methodAt = pos
    val method = identifier() ?: fail("expected a method name after 'ws.'")
    skipSpace()
    if (!eat('(')) fail("ws.$method is a method; call it, e.g. ws.$method(…)", methodAt)
    val args = arguments()
    check(selector, method, args, methodAt)
    return WsCommand(selector, method, args)
  }

  /** Arity and argument types, so nothing runs when a later statement is wrong. */
  private fun check(selector: String?, method: String, args: List<JsValue>, at: Int) {
    when (method) {
      "list", "help" -> {
        if (selector != null) fail("ws.$method() lists every socket; drop the ws('…') in front", at)
        if (args.isNotEmpty()) fail("ws.$method() takes no arguments", at)
      }
      "send", "push" -> {
        val arg = args.singleOrNull()
          ?: fail("ws.$method(…) takes one argument: a string, object, array or Uint8Array", at)
        if ((arg is JsValue.Obj || arg is JsValue.Arr) && Json.stringify(arg) == null) {
          fail("a Uint8Array can only be a frame on its own, not inside an object or array", at)
        }
      }
      "sendEvent", "pushEvent" -> {
        val name = args.firstOrNull() as? JsValue.Str
          ?: fail("ws.$method('name', …args) takes the Socket.IO event name first", at)
        if (name.value in RESERVED_EVENTS) {
          fail("'${name.value}' is reserved: Socket.IO clients and servers cannot emit it", at)
        }
        if (args.drop(1).any { it is JsValue.Bytes || Json.stringify(it) == null }) {
          fail("Socket.IO binary attachments are not supported; push or send the packets yourself", at)
        }
      }
      "emit" -> fail(
        "ws.emit would mean opposite things for a Socket.IO client and server: " +
          "ws.pushEvent('name', …) makes the app receive an event as if the server emitted it, " +
          "ws.sendEvent('name', …) sends one from the app to the server",
        at,
      )
      "receive", "recv", "inject", "mock", "fake" -> fail(
        "to make the app receive a frame as if the server sent it, use ws.push(…)",
        at,
      )
      "close" -> {
        if (args.size > 2) fail("ws.close(code?, reason?) takes at most two arguments", at)
        val code = args.getOrNull(0)
        if (code != null && (code as? JsValue.Num)?.intIn(0, 65535) == null) {
          fail("ws.close's code is a number such as 1000", at)
        }
        val reason = args.getOrNull(1)
        if (reason != null && reason !is JsValue.Str) fail("ws.close's reason is a string", at)
      }
      else -> fail("ws has no method '$method'; it has push, send, pushEvent, sendEvent, list, close and help", at)
    }
  }


  private fun arguments(): List<JsValue> = sequence(')')

  /** Comma-separated values up to [close], which is consumed. Trailing commas are fine. */
  private fun sequence(close: Char): List<JsValue> {
    val items = ArrayList<JsValue>()
    skipSpace()
    if (eat(close)) return items
    while (true) {
      if (peek() == ',') fail("empty slots are not supported")
      items += value()
      skipSpace()
      if (eat(close)) return items
      if (!eat(',')) fail("expected ',' or '$close'")
      skipSpace()
      if (eat(close)) return items
    }
  }

  private fun value(): JsValue {
    skipSpace()
    val c = peek() ?: fail("expected a value")
    if (src.startsWith("...", pos)) fail("spread is not supported")
    return when {
      c == '\'' || c == '"' -> JsValue.Str(string(c))
      c == '`' -> JsValue.Str(template())
      c == '{' -> obj()
      c == '[' -> {
        pos++
        JsValue.Arr(sequence(']'))
      }
      c == '-' || c == '+' -> {
        pos++
        skipSpace()
        val n = peek()
        if (n == null || !(n.isAsciiDigit() || n == '.')) fail("'$c' only goes before a number")
        val num = number()
        if (c == '-') JsValue.Num(num.value.negate(), "-" + num.raw) else num
      }
      c.isAsciiDigit() || c == '.' -> number()
      else -> named()
    }
  }

  /** `true`, `false`, `null`, `JSON.stringify(…)` and the `Uint8Array` forms. */
  private fun named(): JsValue {
    val start = pos
    val name = identifier() ?: fail("unexpected '${peek()}'")
    when (name) {
      "true" -> return JsValue.Bool(true)
      "false" -> return JsValue.Bool(false)
      "null" -> return JsValue.Null
      "JSON" -> {
        member("stringify", start)
        val args = callArgs()
        val arg = args.singleOrNull() ?: fail("only JSON.stringify(value) is supported", start)
        return JsValue.Str(Json.stringify(arg) ?: fail("JSON.stringify cannot encode a Uint8Array here", start))
      }
      "new" -> {
        skipSpace()
        if (identifier() != "Uint8Array") fail("only new Uint8Array([…]) can be constructed", start)
        val arg = callArgs().singleOrNull() as? JsValue.Arr
          ?: fail("write new Uint8Array([1, 2, 3])", start)
        return JsValue.Bytes(bytesOf(arg, start))
      }
      "Uint8Array" -> {
        skipSpace()
        if (!eat('.')) fail("write new Uint8Array([…]) or Uint8Array.fromBase64('…')", start)
        skipSpace()
        val method = identifier()
        val arg = (callArgs().singleOrNull() as? JsValue.Str)?.value
        return when (method) {
          "fromBase64" -> JsValue.Bytes(
            Base64Codec.decode(arg ?: fail("Uint8Array.fromBase64 takes one string", start))
              ?: fail("Uint8Array.fromBase64: not valid base64", start),
          )
          "fromHex" -> JsValue.Bytes(
            hexBytes(arg ?: fail("Uint8Array.fromHex takes one string", start))
              ?: fail("Uint8Array.fromHex: not an even number of hex digits", start),
          )
          else -> fail("Uint8Array.$method is not supported; use fromBase64 or fromHex", start)
        }
      }
      "undefined", "NaN", "Infinity" -> fail("$name cannot be sent as JSON", start)
      else -> fail("'$name' is not a literal; Lumen runs no JavaScript, so variables and calls are not available", start)
    }
  }

  private fun member(name: String, start: Int) {
    skipSpace()
    if (!eat('.')) fail("expected '.$name'", start)
    skipSpace()
    if (identifier() != name) fail("expected '.$name'", start)
  }

  private fun callArgs(): List<JsValue> {
    skipSpace()
    if (!eat('(')) fail("expected '('")
    return arguments()
  }

  private fun bytesOf(arr: JsValue.Arr, at: Int): ByteArray {
    val out = ByteArray(arr.items.size)
    arr.items.forEachIndexed { i, item ->
      val n = (item as? JsValue.Num)?.intIn(0, 255) ?: fail("Uint8Array values are integers from 0 to 255", at)
      out[i] = n.toByte()
    }
    return out
  }

  private fun obj(): JsValue {
    pos++ // {
    val entries = LinkedHashMap<String, JsValue>()
    skipSpace()
    if (eat('}')) return JsValue.Obj(entries)
    while (true) {
      val keyAt = pos
      val c = peek() ?: fail("unterminated object")
      val key = when {
        src.startsWith("...", pos) -> fail("spread is not supported")
        c == '\'' || c == '"' -> string(c)
        c.isAsciiDigit() || c == '.' -> Json.number(number().value)
        c == '[' -> fail("computed keys are not supported")
        else -> identifier() ?: fail("expected a property name")
      }
      skipSpace()
      if (!eat(':')) {
        val next = peek()
        if (next == ',' || next == '}') fail("'$key' needs a value: write $key: …", keyAt)
        fail("expected ':' after '$key'")
      }
      entries[key] = value()
      skipSpace()
      if (eat('}')) break
      if (!eat(',')) fail("expected ',' or '}'")
      skipSpace()
      if (eat('}')) break
    }
    return JsValue.Obj(entries)
  }

  private fun number(): JsValue.Num {
    val start = pos
    val c = src[pos]
    if (c == '0' && pos + 1 < src.length && src[pos + 1].lowercaseChar() in "xob") {
      val radix = when (src[pos + 1].lowercaseChar()) {
        'x' -> 16
        'o' -> 8
        else -> 2
      }
      pos += 2
      val digits = digitsWhile { it < '\u0080' && Character.digit(it, radix) >= 0 }
      if (digits.isEmpty()) fail("expected digits after '${src.substring(start, pos)}'", start)
      endOfNumber(start)
      return JsValue.Num(BigDecimal(BigInteger(digits, radix)), src.substring(start, pos))
    }
    val text = StringBuilder()
    val intPart = digitsWhile { it.isAsciiDigit() }
    if (intPart.length > 1 && intPart[0] == '0') fail("legacy octal numbers are not supported", start)
    text.append(intPart)
    if (eat('.')) {
      text.append('.').append(digitsWhile { it.isAsciiDigit() })
    }
    if (intPart.isEmpty() && text.length <= 1) fail("expected a number", start)
    if (peek() == 'e' || peek() == 'E') {
      pos++
      text.append('e')
      if (peek() == '+' || peek() == '-') text.append(src[pos++])
      val exp = digitsWhile { it.isAsciiDigit() }
      if (exp.isEmpty()) fail("expected an exponent", start)
      text.append(exp)
    }
    endOfNumber(start)
    val literal = text.toString().let { if (it.endsWith(".")) it + "0" else it }
    return JsValue.Num(BigDecimal(literal), src.substring(start, pos))
  }

  /** Digits with `_` separators (`1_000`), separators dropped. */
  private inline fun digitsWhile(accept: (Char) -> Boolean): String {
    val out = StringBuilder()
    while (pos < src.length) {
      val c = src[pos]
      if (accept(c)) {
        out.append(c)
      } else if (c == '_' && out.isNotEmpty() && pos + 1 < src.length && accept(src[pos + 1])) {
        // separator
      } else {
        break
      }
      pos++
    }
    return out.toString()
  }

  private fun endOfNumber(start: Int) {
    val c = peek() ?: return
    if (c == 'n') fail("BigInt literals are not supported", start)
    if (c.isJsIdentifierPart()) fail("unexpected '$c' after a number", pos)
  }

  private fun string(quote: Char): String {
    val start = pos
    pos++ // opening quote
    val out = StringBuilder()
    while (true) {
      if (pos >= src.length) fail("unterminated string", start)
      val c = src[pos++]
      when {
        c == quote -> return out.toString()
        c == '\\' -> escape(out, start)
        // U+2028 / U+2029 are allowed in string literals since ES2019; CR and LF are not.
        c == '\n' || c == '\r' -> fail("line break inside a string; use \\n or a `template`", start)
        else -> out.append(c)
      }
    }
  }

  private fun template(): String {
    val start = pos
    pos++ // `
    val out = StringBuilder()
    while (true) {
      if (pos >= src.length) fail("unterminated template string", start)
      val c = src[pos++]
      when {
        c == '`' -> return out.toString()
        c == '\\' -> escape(out, start)
        c == '$' && peek() == '{' -> fail("template substitutions (\${…}) are not supported", pos - 1)
        c == '\r' -> {
          // Template literals normalise CRLF and CR to LF.
          eat('\n')
          out.append('\n')
        }
        else -> out.append(c)
      }
    }
  }

  /** After a backslash: the JavaScript escapes, including `\x`, `\u{…}` and line continuations. */
  private fun escape(out: StringBuilder, start: Int) {
    if (pos >= src.length) fail("unterminated string", start)
    when (val e = src[pos++]) {
      'n' -> out.append('\n')
      't' -> out.append('\t')
      'r' -> out.append('\r')
      'b' -> out.append('\b')
      'f' -> out.append('\u000C')
      'v' -> out.append('\u000B')
      '0' -> {
        if (peek()?.isAsciiDigit() == true) fail("octal escapes are not supported", pos - 2)
        out.append('\u0000')
      }
      'x' -> out.append(hex(2, pos - 2).toChar())
      'u' -> {
        if (eat('{')) {
          val digitsAt = pos
          while (pos < src.length && src[pos] != '}') pos++
          val digits = src.substring(digitsAt, pos)
          if (!eat('}') || digits.isEmpty() || digits.length > 6 || digits.any { Character.digit(it, 16) < 0 }) {
            fail("bad \\u{…} escape", digitsAt - 3)
          }
          val cp = digits.toInt(16)
          if (cp > 0x10FFFF) fail("\\u{$digits} is past U+10FFFF", digitsAt - 3)
          out.appendCodePoint(cp)
        } else {
          out.append(hex(4, pos - 2).toChar())
        }
      }
      '\r' -> eat('\n') // line continuation
      '\n', '\u2028', '\u2029' -> Unit
      in '1'..'9' -> fail("octal escapes are not supported", pos - 2)
      else -> out.append(e)
    }
  }

  private fun hex(count: Int, at: Int): Int {
    if (pos + count > src.length) fail("bad hex escape", at)
    var v = 0
    repeat(count) {
      val d = Character.digit(src[pos++], 16)
      if (d < 0) fail("bad hex escape", at)
      v = v * 16 + d
    }
    return v
  }

  private fun identifier(): String? {
    if (pos >= src.length || !src[pos].isJsIdentifierStart()) return null
    val start = pos
    pos++
    while (pos < src.length && src[pos].isJsIdentifierPart()) pos++
    return src.substring(start, pos)
  }

  /** Skips whitespace and comments; true if it crossed a line break. */
  private fun skipSpace(): Boolean {
    var newline = false
    while (pos < src.length) {
      val c = src[pos]
      when {
        c == '\n' || c == '\r' || c == '\u2028' || c == '\u2029' -> {
          newline = true
          pos++
        }
        c.isWhitespace() || c == '\uFEFF' -> pos++
        c == '/' && src.startsWith("//", pos) -> {
          while (pos < src.length && src[pos] != '\n' && src[pos] != '\r') pos++
        }
        c == '/' && src.startsWith("/*", pos) -> {
          val end = src.indexOf("*/", pos + 2)
          if (end < 0) fail("unterminated comment")
          if (src.substring(pos, end).any { it == '\n' || it == '\r' }) newline = true
          pos = end + 2
        }
        else -> return newline
      }
    }
    return newline
  }

  private fun peek(): Char? = if (pos < src.length) src[pos] else null

  private fun eat(c: Char): Boolean {
    if (pos < src.length && src[pos] == c) {
      pos++
      return true
    }
    return false
  }

  private fun fail(message: String, at: Int = pos): Nothing = throw WsParseError(message, at)

  private companion object {
    /** Event names the Socket.IO protocol keeps for itself; emitting one throws. */
    val RESERVED_EVENTS =
      setOf("connect", "connect_error", "disconnect", "disconnecting", "newListener", "removeListener")

    fun Char.isAsciiDigit() = this in '0'..'9'

    fun Char.isJsIdentifierStart() = this == '$' || this == '_' || Character.isLetter(this)

    fun Char.isJsIdentifierPart() = isJsIdentifierStart() || Character.isDigit(this)

    fun hexBytes(text: String): ByteArray? {
      if (text.length % 2 != 0) return null
      val out = ByteArray(text.length / 2)
      for (i in out.indices) {
        val hi = Character.digit(text[2 * i], 16)
        val lo = Character.digit(text[2 * i + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = (hi * 16 + lo).toByte()
      }
      return out
    }
  }
}

internal fun JsValue.Num.isInt(): Boolean = value.signum() == 0 || value.stripTrailingZeros().scale() <= 0

/** The value as an Int when it is a whole number in [min]..[max], else null. */
internal fun JsValue.Num.intIn(min: Int, max: Int): Int? {
  if (!isInt() || value < BigDecimal(min) || value > BigDecimal(max)) return null
  return value.toInt()
}

/** `JSON.stringify` for [JsValue]s, matching JavaScript's output. */
internal object Json {
  /** Null for a value JSON cannot hold here (a Uint8Array). */
  fun stringify(value: JsValue): String? {
    val out = StringBuilder()
    return if (write(value, out)) out.toString() else null
  }

  private fun write(value: JsValue, out: StringBuilder): Boolean {
    when (value) {
      is JsValue.Str -> quote(value.value, out)
      is JsValue.Num -> out.append(number(value.value))
      is JsValue.Bool -> out.append(value.value)
      JsValue.Null -> out.append("null")
      is JsValue.Bytes -> return false
      is JsValue.Arr -> {
        out.append('[')
        value.items.forEachIndexed { i, item ->
          if (i > 0) out.append(',')
          if (!write(item, out)) return false
        }
        out.append(']')
      }
      is JsValue.Obj -> {
        out.append('{')
        // JavaScript lists array-index keys first, ascending, then the rest as written.
        val (indexKeys, others) = value.entries.keys.partition(::isArrayIndex)
        val keys = indexKeys.sortedBy { it.toLong() } + others
        keys.forEachIndexed { i, key ->
          if (i > 0) out.append(',')
          quote(key, out)
          out.append(':')
          if (!write(value.entries.getValue(key), out)) return false
        }
        out.append('}')
      }
    }
    return true
  }

  /** JavaScript's Number-to-string for a literal: plain from 1e-6 up to 1e21, exponent outside. */
  fun number(value: BigDecimal): String {
    if (value.signum() == 0) return "0"
    val v = value.stripTrailingZeros()
    val abs = v.abs()
    if (abs >= PLAIN_MIN && abs < PLAIN_MAX) return v.toPlainString()
    val digits = v.unscaledValue().abs().toString()
    val exponent = digits.length - 1 - v.scale()
    val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
    val sign = if (v.signum() < 0) "-" else ""
    return sign + mantissa + "e" + (if (exponent >= 0) "+" else "-") + Math.abs(exponent)
  }

  /** JSON.stringify's string quoting, lone surrogates escaped as well-formed JSON. */
  fun quote(s: String, out: StringBuilder) {
    out.append('"')
    var i = 0
    while (i < s.length) {
      val c = s[i]
      when {
        c == '"' -> out.append("\\\"")
        c == '\\' -> out.append("\\\\")
        c == '\b' -> out.append("\\b")
        c == '\u000C' -> out.append("\\f")
        c == '\n' -> out.append("\\n")
        c == '\r' -> out.append("\\r")
        c == '\t' -> out.append("\\t")
        c < ' ' -> out.append(String.format(java.util.Locale.ROOT, "\\u%04x", c.code))
        Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
          out.append(c).append(s[i + 1])
          i++
        }
        Character.isSurrogate(c) -> out.append(String.format(java.util.Locale.ROOT, "\\u%04x", c.code))
        else -> out.append(c)
      }
      i++
    }
    out.append('"')
  }

  private fun isArrayIndex(key: String): Boolean {
    if (key.isEmpty() || key.length > 10 || key.any { it !in '0'..'9' }) return false
    if (key.length > 1 && key[0] == '0') return false
    return key.toLong() < 4294967295L
  }

  private val PLAIN_MIN = BigDecimal("1e-6")
  private val PLAIN_MAX = BigDecimal("1e21")
}

/** Standard and URL-safe base64, padding optional, whitespace ignored (android.util.Base64 is not on the JVM test classpath). */
internal object Base64Codec {
  fun decode(text: String): ByteArray? {
    val out = java.io.ByteArrayOutputStream(text.length * 3 / 4)
    var buffer = 0
    var bits = 0
    var padding = 0
    for (c in text) {
      val v = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+', '-' -> 62
        '/', '_' -> 63
        '=' -> {
          padding++
          continue
        }
        else -> if (c.isWhitespace()) continue else return null
      }
      if (padding > 0) return null // data after '='
      buffer = ((buffer shl 6) or v) and 0xFFFFFF
      bits += 6
      if (bits >= 8) {
        bits -= 8
        out.write((buffer shr bits) and 0xFF)
      }
    }
    // Leftover bits must be zero padding: 2 or 4 bits, never 6 (a lone final character).
    if (bits >= 6 || padding > 2) return null
    return out.toByteArray()
  }
}
