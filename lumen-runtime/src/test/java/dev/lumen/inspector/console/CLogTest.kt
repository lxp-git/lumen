package dev.lumen.inspector.console

import dev.lumen.inspector.jsonrpc.protocol.JsonRpcError
import dev.lumen.inspector.protocol.module.Console
import dev.lumen.json.ObjectMapper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CLogTest {

  @Test
  fun lumenMessagesAreLogEntriesChromeStillShows() {
    val entry = CLog.entryAdded(Console.MessageLevel.ERROR, Console.MessageSource.STORAGE, "Failed to remove k")
      .getJSONObject("entry")
    assertEquals("storage", entry.getString("source"))
    assertEquals("error", entry.getString("level"))
    assertEquals("Failed to remove k", entry.getString("text"))
    assertEquals(true, entry.getDouble("timestamp") > 0)
  }

  @Test
  fun levelsAndSourcesMapOntoTheLogDomain() {
    fun entry(level: Console.MessageLevel, source: Console.MessageSource) =
      CLog.entryAdded(level, source, "x").getJSONObject("entry")
    assertEquals("info", entry(Console.MessageLevel.LOG, Console.MessageSource.OTHER).getString("level"))
    assertEquals("warning", entry(Console.MessageLevel.WARNING, Console.MessageSource.NETWORK).getString("level"))
    assertEquals("verbose", entry(Console.MessageLevel.DEBUG, Console.MessageSource.OTHER).getString("level"))
    assertEquals("network", entry(Console.MessageLevel.WARNING, Console.MessageSource.NETWORK).getString("source"))
    // Console sources the Log domain does not have.
    assertEquals("other", entry(Console.MessageLevel.LOG, Console.MessageSource.CONSOLE_API).getString("source"))
    assertEquals("other", entry(Console.MessageLevel.LOG, Console.MessageSource.CSS).getString("source"))
  }

  @Test
  fun serverErrorIsTheCodeChromeQuietlyAccepts() {
    val error = JsonRpcError(JsonRpcError.ErrorCode.SERVER_ERROR, "Lumen does not emulate network conditions", null)
    val json = ObjectMapper().convertValue(error, JSONObject::class.java)
    assertEquals(-32000, json.getInt("code"))
    assertEquals("Lumen does not emulate network conditions", json.getString("message"))
  }
}
