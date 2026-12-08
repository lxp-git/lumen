# How Lumen works

Lumen is three published artifacts and one script:

| Artifact | Role |
|---|---|
| `io.github.lxp-git.lumen` Gradle plugin (`lumen-gradle-plugin/`) | Adds the runtime to debuggable variants, writes the `lumen { }` DSL into generated resources, and ASM-weaves OkHttp. |
| `lumen-okhttp` (AAR) | `LumenInterceptor`, the WebSocket listener/socket wrappers, and the `LumenOkHttp` hooks the weave calls. |
| `lumen-runtime` (AAR) | The agent: capture stores, mock engine, CDP server and domains. |
| `plugins/lumen/skills/lumen/scripts/lumen.py` | A CDP client over adb for terminals and AI agents. |

The app contributes nothing but the plugin line.

## Build time

`LumenPlugin` runs `onVariants` for application and library modules. For each debuggable
variant (unless `debugOnly = false`) it:

1. adds `lumen-okhttp` (which brings `lumen-runtime`) to `<variant>Implementation`;
2. registers `GenerateLumenConfigTask`, whose `values/lumen_config.xml` overrides the
   runtime's defaults, so `LumenConfig.from(context)` sees the DSL;
3. instruments `okhttp3.OkHttpClient$Builder.build()` to call `LumenOkHttp.install(builder)`
   first, and `OkHttpClient.newWebSocket(...)` to wrap the listener on entry and the socket on
   exit. The scope is `ALL`, so clients built in library modules and SDKs are covered.

Release variants are not touched at all.

## Process start

Manifest-merged providers run before `Application.onCreate`, in `initOrder`:

1. `LumenSocketProvider` binds the abstract socket `@lumen_<process>_devtools_remote`
   (`DevtoolsEarlyBind`). Chrome's adb `HttpUpgrade` has about a second to succeed, so the
   socket exists before anything heavy loads; a `DeferredEndpoint` accepts the WebSocket and
   parks messages until the CDP modules attach.
2. `LumenInitProvider` starts `LumenAgent`: the `EventStore` (logcat pump + network archive),
   the `MockEngine` (asset rules, recorded overrides), and the `ChromeDevtoolsServer` with its
   domains. Disk housekeeping runs on background threads.
3. `LumenAdbProvider` is exported for `adb shell content call` (shell / root uids only).

Capture is always on from here; DevTools peers only subscribe. That is why traffic and logs
from before Chrome attached are visible.

## Capture

```
OkHttp call ──▶ LumenInterceptor (application interceptor)
                 ├─ MockEngine: asset / runtime / recorded rule? ──▶ synthetic response
                 ├─ Fetch.enable active? pause until Chrome fulfils / continues / fails
                 ├─ NetworkArchive.put / update        (in memory + session jsonl; request body file)
                 ├─ CaptureInputStream ─▶ body file    (raw bytes, capped per body + quota)
                 └─ NetworkEventReporter ─▶ live CDP Network.* events, if a peer listens

logcat -v threadtime ──▶ LogArchive (pending batch ─▶ spill-NNNNNN.jsonl segments)
                          └─▶ Log domain packs lines into Log.entryAdded for live peers
```

- **Bodies** are written once, exactly as the app read them. `BodyCodec` inflates
  app-negotiated gzip / deflate and picks text vs base64 when a body is *read*
  (`Network.getResponseBody`, HAR export, `Lumen.getRequest`), never on the HTTP thread.
- **Metadata** lines for the session file are built under the archive lock and written by
  `JsonlAppender`'s thread in batches. A record writes one line per lifecycle update; header
  maps go in only when they change, and readers merge a record's lines (`NetworkRecordJson`).
- **History**: memory keeps the newest 1000 records of the launch, plus unfinished ones such
  as open WebSockets. For the rest, `NetworkSessionIndex` records where each record's lines
  start in a session file, so `NetworkArchive.replay`, `forEachInSession` and `locate` read
  records back one at a time instead of loading the file. That lets `Network.enable` replay the
  whole launch (`networkReplayLimit` caps it), and lets `Network.getResponseBody` and
  `lumen.py req` reach earlier launches. Files are keyed by launch (`<pid>-<startMs>`), not
  pid, because Android reuses pids. WebSocket frames stay in memory only.
- **WebSockets**: `LumenWebSocketListener` / `LumenWebSocket` report frames;
  `WsFrameLog` keeps the newest frames per socket (Engine.IO ping/pong evicted first) for late
  attach. `WsFrameNetworkRows` adds one searchable XHR row per socket, because Chrome's
  Network search skips WebSocket rows. Open sockets are also registered in `LiveWebSockets`
  (on open, dropped on closing / close / failure), which is how DevTools pushes frames into
  them and sends frames on them.
- **Pushed frames** (`ws.push`, `Lumen.pushWebSocketFrame`) reach the app's own listener
  through `LumenWebSocketListener.push`, as if OkHttp's reader thread had delivered them.
  `ListenerGate` keeps OkHttp's guarantees: pushes run in order on one thread per socket,
  never during `onOpen` / `onMessage` / `onClosing` (they share a lock with the reader), and
  never after the server closed or the app got its last callback. If the app throws, the
  gate does what OkHttp does with a frame from the server: it cancels the socket, gives the
  app one `onFailure` with that exception, and swallows the callbacks the cancel causes. An
  `Error` is only reported, since OkHttp would not catch it either. `onClosed` / `onFailure`
  do not take the reader lock: OkHttp also calls them from its writer and ping threads, and a
  slow pushed frame must not hold them back. The caller waits up to 3 s for the listener.
- **Socket.IO polling** (`EngineIoPolling`) decodes Engine.IO packets from polling requests
  and promotes them onto a synthetic WebSocket row per session.
- **Key-value stores** are read on demand (`inspector/kv`): SharedPreferences through the
  framework; DataStore by decoding its file, with edits sent through the app's live
  `DataStore` instance (found by reflection) so its in-memory state stays consistent; MMKV
  by reflection, without depending on the MMKV AAR.

## CDP

`LocalSocketServer` accepts a connection, `SecureSocketHandler` requires the peer to hold
`android.permission.DUMP` (adb shell and adbd do, other apps do not), and `LightHttpServer`
serves `/json*` discovery or upgrades to a WebSocket. `MethodDispatcher` maps
`Domain.method` to `@ChromeDevtoolsMethod` functions by class simple name and acknowledges
unknown methods with `{}` so Chrome's startup sequence never stalls.

Domains (`inspector/protocol/module`): `Network`, `Fetch` + `IO` (overrides / interception),
`Log`, `Runtime`, `Page`, `Target`, `Browser`, `DOMStorage` + `IndexedDB` + `Storage`
(key-value stores), `Database` (SQLite, scriptable only), and `Lumen`, a custom domain for
segment switching, export, mock rules, pushing and sending WebSocket frames (`listWebSockets`,
`pushWebSocketFrame`, `sendWebSocketFrame`, `closeWebSocket`) and the compact queries the CLI
uses (`listRequests`, `getRequest`, `getLogs`). Current Chrome has no Console domain, so
Lumen's own Console lines (a refused storage edit, the attach line) go out as `Log.entryAdded`
through `CLog`, like logcat. `Network.emulateNetworkConditionsByRule` is answered with an
error rather than `{}`: Lumen does not throttle, and Chrome reads `ruleIds` from a success.

There is no JavaScript engine. `Runtime.evaluate` answers Console input with `WsConsole`,
which parses a few `ws` commands with literal arguments (`ws.push('…')`, `ws('chat').send({…})`,
`ws.pushEvent('name', …)`, `ws.list()`, `ws.close()`) and pushes or sends through
`LiveWebSockets` too. It acts only for Enter in the Console (`objectGroup` `console`, no
`throwOnSideEffect`): Chrome also evaluates while you type, and those calls only preview.

When `scripts/lumen-proxy.sh` runs, an `app_process` sidecar (`DevtoolsProxy`) holds the
abstract socket for the whole USB session and forwards to the app's loopback port, so the
Chrome window survives app restarts.

## Where things live on the device

`files/lumen/` inside the app's private storage: `logs/spill-*.jsonl`,
`network/session-<pid>-<startMs>.jsonl`, `network/bodies/body-<launch>-<requestId>` and
`req-<launch>-<requestId>`, `mocks/` (recorded overrides), and `export-*` files from HAR / log
export. Retention is enforced at startup. The body quota, which also covers earlier launches'
session files, is enforced as bodies close.

## Code layout

```
lumen-runtime/src/main/java/dev/lumen/
  LumenAgent.kt, LumenConfig.kt   agent lifecycle and configuration
  init/      providers, early socket bind, loopback CDP for the sidecar
  store/     EventStore, NetworkArchive, LogArchive, BodyCodec, WsFrameLog
  mock/      MockEngine
  inspector/ CDP server, dispatcher, domains, KV access, network reporting
  server/, websocket/, json/   local socket + HTTP + WebSocket + JSON mapping (from Stetho)
  proxy/     adb sidecar
  ui/        debug notification and log-segment picker
```

Lumen grew out of [Stetho](https://github.com/facebook/stetho); the transport, JSON and
Elements layers keep its Java code. New code is Kotlin.
