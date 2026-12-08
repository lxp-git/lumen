package dev.lumen.inspector.network

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Delivers frames DevTools pushes (simulated server messages) to an app's WebSocket listener
 * with the guarantees OkHttp gives real ones, without changing how real callbacks run.
 *
 * OkHttp calls `onOpen`, `onMessage` and `onClosing` on one reader thread, one at a time. A
 * push runs on its own thread (one per socket, in order), so those callbacks and pushes share
 * a lane: a push waits for a reader callback in progress, and the reader waits for a push.
 * Nobody pushing, the lane is never contended. `onClosed` and `onFailure` stay outside it:
 * OkHttp may call them from its writer or ping thread while the reader is still in
 * `onMessage`, and a debug build must not serialize what a release build runs in parallel.
 *
 * When the app throws from `onMessage` on a real frame, OkHttp fails the socket and calls
 * `onFailure` with that exception, and nothing else follows. [push] reproduces that for a
 * pushed frame, and [terminal] then swallows OkHttp's own reaction to the teardown, so the
 * app still gets exactly one terminal callback.
 */
class ListenerGate(private val pushThreadName: () -> String) {
  private val lane = Any()

  /** Guards the terminal decision between OkHttp's callbacks and a failing push. */
  private val terminalLock = Any()

  /** The server's close arrived (`onClosing`): no frame can follow it. */
  @Volatile
  private var peerClosed = false

  /** A pushed frame made the app throw: OkHttp's reader would have stopped there. */
  @Volatile
  private var failedByPush = false

  /** The app got `onClosed` or `onFailure`. Guarded by [terminalLock] for writes. */
  @Volatile
  private var terminated = false

  private var executor: ThreadPoolExecutor? = null // guarded by this
  private var shutDown = false // guarded by this

  /** Whether a frame pushed now would reach the app. */
  val isOpen: Boolean get() = !peerClosed && !failedByPush && !terminated

  /** `onOpen` and `onMessage`, which OkHttp calls on its reader thread. */
  fun reader(callback: () -> Unit) {
    synchronized(lane) {
      if (failedByPush) return
      callback()
    }
  }

  /** `onClosing`: the server's close frame, after which the server sends nothing more. */
  fun closing(callback: () -> Unit) {
    synchronized(lane) {
      peerClosed = true
      if (failedByPush) return
      callback()
    }
  }

  /**
   * Call before delivering `onClosed` or `onFailure`; deliver only when it returns true.
   * False means a pushed frame already failed the socket and the app got its `onFailure`:
   * this callback is OkHttp reacting to that teardown.
   */
  fun terminal(): Boolean {
    synchronized(terminalLock) {
      if (failedByPush) return false
      terminated = true
    }
    shutdown()
    return true
  }

  /**
   * Runs [deliver] on this socket's push thread inside the lane and waits up to [waitMs].
   * If it throws an Exception, [fail] runs right away, still inside the lane, with the
   * exception and whether the app still needs its `onFailure` (false when OkHttp delivered a
   * terminal callback meanwhile); it should tear the socket down.
   */
  fun push(waitMs: Long, deliver: () -> Unit, fail: (Exception, Boolean) -> Unit): LiveWebSockets.Delivery {
    if (!isOpen) return LiveWebSockets.Delivery.CLOSED
    val pushes = pushExecutor() ?: return LiveWebSockets.Delivery.CLOSED
    val task = Callable {
      synchronized(lane) {
        if (!isOpen) return@Callable LiveWebSockets.Delivery.CLOSED
        try {
          deliver()
          LiveWebSockets.Delivery.DELIVERED
        } catch (e: Exception) {
          val needsFailure: Boolean
          synchronized(terminalLock) {
            failedByPush = true
            needsFailure = !terminated
            terminated = true
          }
          try {
            fail(e, needsFailure)
          } catch (t: Throwable) {
            e.addSuppressed(t) // the app's onFailure threw too
          } finally {
            shutdown()
          }
          LiveWebSockets.Delivery.threw(e)
        } catch (t: Throwable) {
          // An Error. OkHttp would let it crash the app; here the app keeps running.
          LiveWebSockets.Delivery.threw(t)
        }
      }
    }
    val future = try {
      pushes.submit(task)
    } catch (e: RejectedExecutionException) {
      return LiveWebSockets.Delivery.CLOSED
    }
    return try {
      future.get(waitMs, TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
      LiveWebSockets.Delivery.RUNNING
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      LiveWebSockets.Delivery.RUNNING
    } catch (e: ExecutionException) {
      LiveWebSockets.Delivery.threw(e.cause ?: e)
    }
  }

  /** One thread per socket keeps pushes in order; it ends after a minute without pushes. */
  @Synchronized
  private fun pushExecutor(): ThreadPoolExecutor? {
    if (shutDown) return null
    executor?.let { return it }
    val created = ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
      Thread(r, pushThreadName()).apply { isDaemon = true }
    }
    created.allowCoreThreadTimeOut(true)
    executor = created
    return created
  }

  /** Queued pushes still run, and find the socket closed. */
  @Synchronized
  private fun shutdown() {
    shutDown = true
    executor?.shutdown()
  }
}
