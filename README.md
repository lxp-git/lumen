# Lumen

Android debug agent. The UI is Chrome DevTools (`chrome://inspect`), not a desktop app — and
the same data is scriptable from a terminal or an AI coding agent.

OkHttp and logcat are recorded from **process start**. Attach later and Network / Console
still show that history.

```kotlin
plugins {
  id("com.android.application")
  id("io.github.lxp-git.lumen") version "0.4.0"
}
```

Debug variants only. No `Lumen.initialize`, no interceptor to add: the plugin wires the agent
in and weaves OkHttp. Release builds contain no Lumen code.

## Quick start

1. Debug it the same way you debug an
   [Android WebView](https://developer.chrome.com/docs/devtools/remote-debugging/webviews#open_a_webview_in_devtools):
   USB debugging on, desktop Chrome → `chrome://inspect/#devices` → inspect
   `lumen://<package>`.

2. Once per USB session, from the **app** repo root (copy `scripts/lumen-proxy.sh` from this
   repo if needed):

   ```bash
   LUMEN_PACKAGE=com.example.app ./scripts/lumen-proxy.sh start
   ```

   As long as USB adb stays connected, restarting the app does **not** drop the inspect
   window — do not click Inspect again.

3. If something looks broken, it is probably a Lumen bug — or Chrome itself: Inspect not
   clickable, `chrome://inspect` not listing the process yet. Wait a few seconds; Chrome is
   just slow to refresh.

## Supported

| Chrome | Android |
|---|---|
| Network | OkHttp HTTP: the whole launch, including traffic from before inspect; gzip and binary bodies decoded on view. Earlier launches stay on disk (`lumen.py sessions`) |
| Network → Messages | OkHttp WebSocket; Socket.IO `transport=websocket` and OkHttp `transport=polling` |
| Console: `ws.push(…)`, `ws.send(…)` | [Play the server](#play-the-server-on-a-websocket): the app's open OkHttp WebSocket receives a frame as if the server sent it; or send one as the app |
| Console | logcat (`V`–`E`), paged; 7-day archive |
| Network → Fetch / Local Overrides | Mock OkHttp (`src/debug/assets/lumen-mocks/*.json` also works without DevTools) |
| Application → IndexedDB | SharedPreferences / DataStore / MMKV (view + delete) |
| Application → Local Storage | Same KV, editable; keys are `Engine / store / key` |
| — (CLI / CDP only) | SQLite and Room databases (`Database.*`; Chrome no longer shows Web SQL) |

Not captured: HttpURLConnection, Cronet, WebView traffic, Socket.IO polling that does not go
through OkHttp. Page screencast is not supported. Elements (the View tree) is turned off: its
UI-thread tree walk could stall large screens, and Compose content only showed up as one
`ComposeView`.

Works with AGP 8 and 9, OkHttp 4 and 5, and apps with minSdk 24+. Releases after 0.3.0 also
need AGP 8.9.1+ and compileSdk 36.

### KV in Application

| Android | IndexedDB | Local Storage key |
|---|---|---|
| SharedPreferences (`shared_prefs/*.xml`) | database `SharedPreferences`, one object store per file | `SharedPreferences / <file> / <key>` |
| Preferences DataStore (`files/datastore/*.preferences_pb`) | database `DataStore` | `DataStore / <name> / <key>` |
| Proto DataStore (other `*.pb`) | DataStore object store, one `(proto)` JSON dump (read-only) | same |
| MMKV (`files/mmkv/<mmapId>`, if the host has `com.tencent.mmkv`) | database `MMKV` | `MMKV / <id> / <key>` |

IndexedDB is the grouped view (per-store clear). Local Storage is the editable table
(double-click, Delete); types are preserved (bool/int/long/float/string/string-set).
Combined-origin Clear All and IndexedDB Delete database are disabled so they cannot wipe every
engine at once — delete a row, or clear one store under IndexedDB. SharedPreferences
live-updates via the Android listener; DataStore/MMKV rows refresh on a 1s poll while Local
Storage is open. DataStore writes go through the app's live `DataStore` instance. MMKV is
opened by reflection — Lumen does not depend on the MMKV AAR.

### Mock rules

Drop JSON files in `src/debug/assets/lumen-mocks/`; matching OkHttp requests are answered
locally, with or without DevTools:

```json
{
  "urlContains": "api.example.com/v1/profile",
  "method": "GET",
  "status": 200,
  "delayMs": 300,
  "headers": { "Content-Type": "application/json" },
  "body": "{\"name\":\"Ada\"}"
}
```

Match with `urlEquals`, `urlGlob` (`*`, `?`) or `urlContains`. Chrome's *Override content*
works too, and with `lumen { mockRecordOverrides = true }` an override keeps answering after
Chrome disconnects. All options: [setup reference](plugins/lumen/skills/lumen/references/setup.md#options).

### Play the server on a WebSocket

Chrome only shows WebSocket frames. Lumen's Console also takes a few `ws` commands that make
the app receive frames as if its server had sent them, or send frames as the app. It runs no
JavaScript, so arguments are literals:

```js
ws                                    // the open sockets, e.g. ws('4242.17') https://…/chat
ws.push('{"type":"notice"}')          // the app receives it, as if from the server
ws.push({type: 'notice'})             // objects and arrays as JSON
ws('chat').push('hi')                 // pick by request id or URL substring
ws.push(new Uint8Array([1, 2]))       // binary; also Uint8Array.fromBase64('AQI=')
ws.pushEvent('chat message', {text: 'hi'})  // Socket.IO: 42["chat message",{"text":"hi"}]
ws.send('{"action":"test"}')          // the app sends it to the server
ws.sendEvent('refresh')               // a Socket.IO event from the app
ws.close(1000, 'bye')
```

`ws.push` hands the frame to the app's own `WebSocketListener`, the way OkHttp delivers one
from the server: the server never sees it, and it never runs while the app is still handling
a frame. If the app's listener throws, the socket fails and the app gets `onFailure`, as it
would with that frame from the server. Pushed frames show up in Network → Messages
(`recv [pushed]` in `lumen.py req`). `ws.send` is the other direction: the frame goes out on
the app's socket and the server's reply reaches the app as usual.

With several sockets open, both ask which one; the event commands pick among Socket.IO
connections and use the default namespace (push a raw `42/admin,[…]` for others). While you
type, Console only previews (`would push …`); Enter acts. Polling sessions cannot push or
send. Scripts and agents use `lumen.py ws push` / `ws send`, with `--event NAME` for
Socket.IO.

## Terminal and AI agents

[`lumen.py`](plugins/lumen/skills/lumen/scripts/lumen.py) speaks the same protocol over adb,
no Chrome needed (Python 3, standard library only):

```bash
L="python3 plugins/lumen/skills/lumen/scripts/lumen.py"
$L net --failed                          # HTTP >= 400 and transport errors
$L req 4242.17                           # headers, bodies, WebSocket frames
$L sessions                              # earlier launches; net/har --session <id>
$L logs --level warning --since 10m
$L kv set "SharedPreferences / settings / onboarded" false
$L db sql app.db "SELECT * FROM users LIMIT 5"
$L mock add --url-contains /v1/orders --status 500 --body '{"error":"boom"}'
$L ws push --url chat '{"type":"notice"}' --wait 2  # the app receives it, as if from the server
$L ws send --url chat '{"action":"test"}' --wait 2  # the app sends it; prints the replies
$L ui --grep Button
```

It ships as an Agent Skill so Claude Code can debug the running app itself. Install it as a
plugin:

```text
/plugin marketplace add lxp-git/lumen
/plugin install lumen@lumen
```

(Claude Code 2.1.275+: `/plugin install lumen --marketplace lxp-git/lumen`.) Or copy
`plugins/lumen/skills/lumen` to `~/.claude/skills/lumen`. Details:
[plugins/lumen](plugins/lumen/README.md).

## Examples

- [`lumen-sample`](lumen-sample) — one screen per feature: Retrofit/OkHttp (JSON, gzip, PNG,
  404, DNS failure), asset mocks, WebSocket, Socket.IO, logcat, SharedPreferences / DataStore
  / MMKV, Room. Every scenario also runs over adb:
  `adb shell am start -n dev.lumen.sample/.MainActivity --es scenario all`.
- [`examples/pokedex`](examples/pokedex) — Lumen added to
  [skydoves/Pokedex](https://github.com/skydoves/Pokedex) (Hilt, Room, Retrofit on OkHttp 5,
  AGP 9) with two plugin lines.

## Development

```bash
./gradlew :lumen-runtime:testDebugUnitTest :lumen-sample:installDebug
./scripts/publish-local.sh        # plugin + AARs to build/maven-repo for another project
```

How the pieces fit: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Contributing:
[CONTRIBUTING.md](CONTRIBUTING.md).

## License

MIT. Lumen started from [Stetho](https://github.com/facebook/stetho) (MIT, © Facebook, Inc.
and its affiliates).
