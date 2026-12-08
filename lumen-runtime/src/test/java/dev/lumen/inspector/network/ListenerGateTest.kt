package dev.lumen.inspector.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ListenerGateTest {

  private val gate = ListenerGate { "Lumen push 7.1" }
  private val events: MutableList<String> = Collections.synchronizedList(ArrayList())

  private fun deliver(name: String): () -> Unit = { events += name }

  private val noFailure: (Exception, Boolean) -> Unit = { e, _ -> throw AssertionError("unexpected failure", e) }

  /** A reader callback (OkHttp's onMessage) that stays inside until [release] opens. */
  private fun readerInProgress(release: CountDownLatch): Thread {
    val entered = CountDownLatch(1)
    val thread = Thread {
      gate.reader {
        events += "real start"
        entered.countDown()
        release.await()
        events += "real end"
      }
    }
    thread.start()
    assertTrue(entered.await(5, TimeUnit.SECONDS))
    return thread
  }

  private fun awaitEvents(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (events.size < count && System.nanoTime() < deadline) Thread.sleep(5)
    assertEquals(count, events.size)
  }

  @Test
  fun pushedFramesRunOnTheirOwnThread() {
    var thread = ""
    val delivery = gate.push(1_000, { thread = Thread.currentThread().name }, noFailure)
    assertSame(LiveWebSockets.Delivery.DELIVERED, delivery)
    assertEquals("Lumen push 7.1", thread)
  }

  @Test
  fun pushesWaitForTheReaderAndKeepTheirOrder() {
    val release = CountDownLatch(1)
    val reader = readerInProgress(release)
    // The reader is inside onMessage: pushes queue behind it instead of running beside it.
    assertSame(LiveWebSockets.Delivery.RUNNING, gate.push(100, deliver("push 1"), noFailure))
    assertSame(LiveWebSockets.Delivery.RUNNING, gate.push(100, deliver("push 2"), noFailure))
    assertEquals(listOf("real start"), events.toList())
    release.countDown()
    reader.join(5_000)
    awaitEvents(4)
    assertEquals(listOf("real start", "real end", "push 1", "push 2"), events.toList())
  }

  @Test
  fun terminalCallbacksAreNotHeldBackByTheReader() {
    // OkHttp may deliver onFailure from its ping thread while the reader is in onMessage.
    val release = CountDownLatch(1)
    val reader = readerInProgress(release)
    val terminal = Thread { if (gate.terminal()) events += "onFailure" }
    terminal.start()
    terminal.join(5_000)
    assertEquals(listOf("real start", "onFailure"), events.toList())
    release.countDown()
    reader.join(5_000)
  }

  @Test
  fun nothingIsPushedAfterTheServerClosedOrTheAppGotItsLastCallback() {
    gate.closing { events += "onClosing" }
    assertSame(LiveWebSockets.Delivery.CLOSED, gate.push(1_000, deliver("push"), noFailure))
    val other = ListenerGate { "Lumen push 7.2" }
    assertTrue(other.terminal())
    assertSame(LiveWebSockets.Delivery.CLOSED, other.push(1_000, deliver("push"), noFailure))
    assertEquals(listOf("onClosing"), events.toList())
  }

  @Test
  fun anAppThatThrowsOnAPushedFrameGetsExactlyOneOnFailure() {
    val boom = IllegalStateException("bad message")
    val delivery = gate.push(1_000, { throw boom }, { e, needsFailure ->
      if (needsFailure) events += "onFailure($e)"
    })
    assertEquals(LiveWebSockets.Delivery.State.THREW, delivery.state)
    assertSame(boom, delivery.error)
    // OkHttp then notices the cancel: its onFailure and anything the reader had left are dropped.
    assertFalse(gate.terminal())
    gate.reader { events += "late onMessage" }
    gate.closing { events += "late onClosing" }
    assertSame(LiveWebSockets.Delivery.CLOSED, gate.push(1_000, deliver("push"), noFailure))
    assertEquals(listOf("onFailure($boom)"), events.toList())
  }

  @Test
  fun whenOkHttpFailedTheSocketMeanwhileThePushAddsNoSecondOnFailure() {
    val inDeliver = CountDownLatch(1)
    val okHttpDone = CountDownLatch(1)
    var needs: Boolean? = null
    val pusher = Thread {
      gate.push(5_000, {
        inDeliver.countDown()
        okHttpDone.await()
        throw IllegalStateException("bad message")
      }, { _, needsFailure -> needs = needsFailure })
    }
    pusher.start()
    assertTrue(inDeliver.await(5, TimeUnit.SECONDS))
    // A ping timeout fails the socket while the app is still in the pushed onMessage.
    assertTrue(gate.terminal())
    okHttpDone.countDown()
    pusher.join(5_000)
    assertEquals(false, needs)
  }

  @Test
  fun anErrorIsReportedWithoutFailingTheSocket() {
    val error = StackOverflowError()
    val delivery = gate.push(1_000, { throw error }, noFailure)
    assertEquals(LiveWebSockets.Delivery.State.THREW, delivery.state)
    assertTrue(gate.isOpen)
    assertSame(LiveWebSockets.Delivery.DELIVERED, gate.push(1_000, deliver("push"), noFailure))
  }
}
