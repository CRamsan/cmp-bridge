# Architecture

cmp-bridge drives a running Compose Multiplatform app for automation and end-to-end
testing — read its live UI tree, click/type/scroll into it, capture screenshots — the
same role Espresso, XCUITest, or Playwright play for their platforms, but for Compose
Multiplatform apps (currently desktop/JVM and wasmJs web).

It is split into a library that ships inside an app and a set of standalone tools that
drive an app from outside it. Everything is built around one shared vocabulary: a
platform-independent tree of `HierarchyNode`s and a core set of operations
(`getHierarchy`, `click`, `setText`, `scroll`, `screenshot`) defined once by the
`BridgeDriver` interface.

## Module map

```mermaid
graph TD
    bridge["cmp-bridge<br/>(embedded in the app under test)"]
    driver["cmp-bridge-driver<br/>(BridgeDriver + platform implementations)"]
    http["cmp-bridge-http-server<br/>(REST CLI)"]
    mcp["cmp-bridge-mcp-server<br/>(MCP CLI)"]
    sample["cmp-bridge-sample<br/>(demo app + E2E fixture)"]

    driver -->|api, for HierarchyNode/protocol types| bridge
    http -->|api| driver
    mcp -->|api| driver
    sample -.jvmMain depends on.-> bridge
    sample -.jvmTest depends on.-> driver
    sampleAndroid["cmp-bridge-sample-android<br/>(Android host app)"]
    sampleAndroid -.depends on.-> sample
```

| Module | Kind | Depends on | Role |
|---|---|---|---|
| `cmp-bridge` | KMP library (android, jvm, wasmJs); in-app servers on jvm and android | — | Ships inside the app under test. Defines the wire protocol and `HierarchyNode` (commonMain), the semantics-tree mapping and line-protocol loop shared by both servers (`jvmCommonMain`), and runs the in-process bridge server on desktop (`DesktopBridgeServer`) and Android (`AndroidBridgeServer`). |
| `cmp-bridge-driver` | JVM library | `cmp-bridge` | Consumed by an app's own test code. `BridgeDriver` interface plus its desktop, Android and web implementations, helpers to launch/tear down the app or dev server under test, and `BridgeTarget`/`BridgeSessionRegistry` for resolving a driver by target on demand (used by both standalone servers). |
| `cmp-bridge-http-server` | JVM application | `cmp-bridge-driver` | Standalone process exposing a `BridgeDriver` over a local REST API, for non-JVM tooling. |
| `cmp-bridge-mcp-server` | JVM application | `cmp-bridge-driver` | Standalone process exposing a `BridgeDriver` over MCP (stdio), for LLM agents. |
| `cmp-bridge-sample` | KMP application (jvm, wasmJs) + Android library target | `cmp-bridge`, `cmp-bridge-driver` (test-only) | Minimal demo screen used as the real end-to-end fixture: the same UI is driven on both platforms in `DemoScenarioTest`. The Android target only packages the shared screen as a library for the host app below. |
| `cmp-bridge-sample-android` | Android application | `cmp-bridge-sample`, `cmp-bridge` | Thin `MainActivity` hosting the shared screen on Android and arming `AndroidBridgeServer`. Split out because AGP 9 forbids `com.android.application` alongside the KMP plugin in one module. |

## The shared protocol: `HierarchyNode`, `BridgeCommand`/`BridgeResponse`

`cmp-bridge` (`HierarchyNode.kt`, `BridgeProtocol.kt`) defines the types every other
module builds on:

- **`HierarchyNode`** — one node in the app's live semantics/accessibility tree:
  `testTag`, normalized `role`, `text`, `contentDescription`, bounds (`x`/`y`/`width`/
  `height`), `enabled`, the set of supported `actions`, and `children`. `role` is
  normalized to the same vocabulary web accessibility trees use (`"button"`,
  `"checkbox"`, `"textbox"`, `"list"`, `"grid"`, ...), so desktop and web produce
  interchangeable trees despite reading from different underlying systems. `flatten()`
  and `find(tag)` (extension functions) give every driver the same tag lookup for free.
- **`BridgeCommand`/`BridgeResponse`** — the wire protocol between the in-app desktop
  bridge server and `DesktopBridgeDriver`: one JSON-encoded command per line in, one
  JSON-encoded response per line out, over a plain TCP socket. Not used by the web path
  at all (see below).

## Getting into a running app: two different mechanisms per platform

The platforms expose their live UI differently, and cmp-bridge does not
try to paper over that at the transport level — it only unifies the *result*
(`HierarchyNode`) and the *driver API* (`BridgeDriver`).

### Desktop (JVM): an in-app socket server

`DesktopBridgeServer` (in `cmp-bridge`, jvmMain-only) is object code linked into the
app itself. `startIfEnabled(window, scope)` is a no-op unless the app is launched with
`CMP_BRIDGE_ENABLED=true` or `-DcmpBridge.enabled=true`. The env var is inherited by a
forked child process by default (Gradle's `JavaExec`, an IDE run configuration, ...),
so it works through something like `./gradlew :app:run` with no changes needed on that
app's end; the system property covers callers that construct the process directly
(`DesktopAppProcess`) or invoke `java` themselves.

- **Reads** come from `ComposeWindow.semanticsOwners` — the real semantics tree,
  queried fresh on every request, never cached.
- **Writes** (click, type, scroll) are synthesized as real AWT `MouseEvent`/
  `MouseWheelEvent`/`KeyEvent`s posted onto the app's own `EventQueue`, targeting
  whichever component in the window actually has mouse listeners registered (found by
  walking the AWT component tree, since that internal nesting is version-dependent).
  Never `java.awt.Robot`, which drives the OS input queue rather than the app and
  doesn't work in headless/CI environments. Pointer events are posted in AWT's logical
  (density-independent) coordinates, converted from the semantics tree's physical-pixel
  bounds via the window's `GraphicsConfiguration` scale — without that, every click on a
  HiDPI display lands at twice the intended offset. Multi-character text entry goes
  through the system clipboard + paste, preceded by a select-all so it replaces the
  field's existing content rather than inserting at the cursor on top of it; both chords
  use the platform's menu-shortcut modifier (Cmd on macOS, Ctrl elsewhere), and
  per-character key simulation doesn't reliably handle unicode/locale-specific input.
- **Screenshots** come from `SkiaLayer.screenshot()` — Compose Desktop renders through
  Skia directly, bypassing the standard AWT/Swing paint chain, so `Component.paint()`
  into an off-screen image only ever captures a blank background. Not
  `Robot.createScreenCapture`, which reads real screen pixels and needs an actual
  mapped, unoccluded window plus X11 permission — unreliable in the sandboxed/CI
  environments this bridge targets.

`DesktopBridgeServer` accepts one connection per client and speaks the
`BridgeCommand`/`BridgeResponse` line protocol described above. `DesktopBridgeDriver`
(in `cmp-bridge-driver`) is the client side: `connect(host, port)` waits for the socket
to become connectable, then opens a fresh `Socket` per command — it owns no persistent
connection or process (see "Connecting vs. launching" below).

### Android: the same in-app socket server, reached through `adb forward`

`AndroidBridgeServer` (in `cmp-bridge`, androidMain) is the desktop server's sibling and
shares its semantics-tree mapping, tag lookup and per-connection protocol loop through the
`jvmCommonMain` source set, so both report the same `HierarchyNode` tree for the same UI.
`startIfEnabled(activity, scope)` is a no-op unless the activity's launch intent carries the
`cmpBridge.enabled` boolean extra — an Android process inherits nothing from the `adb`
shell's environment, so the intent is the explicit opt-in (`adb shell am start ... --ez
cmpBridge.enabled true`). It binds to loopback only; the host reaches it through an
`adb forward`, which `AndroidBridgeDriver.connect` sets up (to a free host port, so parallel
drivers never collide) and `close()` removes again. Over that forward it is the desktop line
protocol, so `AndroidBridgeDriver` is a thin delegate around `DesktopBridgeDriver` — with one
twist: adb accepts the host-side connection even when nothing listens on the device yet, so a
connectable port proves nothing and `connect` instead polls a real `getHierarchy` round trip
until the server answers with a tree (a freshly launched activity first answers "no semantics
owner yet", which counts as not-ready too).

- **Reads** come from Compose's `ViewRootForTest` roots — the public testing hook that
  `compose-ui-test` itself uses to reach `SemanticsOwner`. Roots are tracked through
  `ViewRootForTest.onViewCreatedCallback` (installed at start, hence "before
  `setContent`") rather than by walking the activity's view tree alone, because popups
  and dialogs get their own `Window` outside the decor view and would otherwise be
  invisible to the bridge. Several live roots are wrapped under a synthetic tag-less
  root exactly as on desktop.
- **Writes** are real `MotionEvent`s/`KeyEvent`s dispatched into the owning root's own
  `View` on the main thread (`dispatchTouchEvent`, `dispatchGenericMotionEvent` for a
  mouse-wheel `ACTION_SCROLL`, `dispatchKeyEvent` for clipboard-backed Ctrl+A / Ctrl+V
  text entry) — never `Instrumentation` or `UiAutomation`, which need a test APK or
  shell privileges and inject at the system level rather than into the app. Semantics
  bounds are window-relative, so they're translated into the target view's own
  coordinates first.
- **Screenshots** come from `PixelCopy` of the activity window — the composited frame,
  since Compose's hardware-accelerated rendering bypasses `View.draw`.

### Web (wasmJs): Compose Multiplatform's built-in accessibility DOM

There is no equivalent in-app server for web, and no wasmJs code in `cmp-bridge` at
all. Compose Multiplatform's web target already renders a hidden accessibility DOM
(`#cmp_a11y_root`, inside a shadow root) for screen readers, and `WebBridgeDriver` (in
`cmp-bridge-driver`) reads and drives that directly:

- **Reads**: a Playwright `page.evaluate()` call runs a small JS tree-walker
  (`WALK_ACCESSIBILITY_TREE_JS`) over `#cmp_a11y_root`, shaping each DOM element into
  the same `HierarchyNode` JSON shape the desktop bridge produces.
- **Writes**: real Playwright `page.mouse()`/`page.keyboard()` calls — genuine browser
  input, not DOM event dispatch.
- **Screenshots**: `page.screenshot()`.

Because this path rides on the browser's accessibility tree rather than Compose's
internal semantics tree, its `HierarchyNode`s are a strictly smaller, best-effort
subset of desktop's: `enabled` is always `true`, `actions` can only infer `"OnClick"`
from ARIA role, and a couple of known gaps are called out where they bite (see
"Known platform gaps" below).

### `BridgeDriver`: the common interface

`BridgeDriver` (`cmp-bridge-driver/BridgeDriver.kt`) is the seam everything above the
transport layer is written against: `getHierarchy`, `getBounds`/`waitForTagVisibility`/
`waitForText` (default methods built on `getHierarchy`; `waitForTagVisibility` takes a
`TagVisibility` — `VISIBLE`/`GONE` — and `waitForText` takes a `TextComparator` —
`Present`/`Empty`/`Equals`/`StartsWith` — matched against a tag's settled text), `click`,
`setText`, `scroll`, `screenshot`, and `close` (`AutoCloseable`). `DesktopBridgeDriver`
and `WebBridgeDriver` are its only two
implementations. Everything downstream — the HTTP server, the MCP server, an app's own
test code — is written against this interface, not against either platform's transport.

`waitForTagVisibility`/`waitForText` are `suspend fun`s — they poll via
`kotlinx.coroutines.withTimeout`/`delay` rather than a hand-rolled `Thread.sleep` loop, and
their timeout/poll-interval parameters (`timeout`, `defaultTimeout`, `pollInterval`,
`BridgeDriver.DEFAULT_TIMEOUT`/`DEFAULT_POLL_INTERVAL`) are `kotlin.time.Duration`, not raw
`Long` millis. The other five core operations stay plain blocking functions — only the
polling wait helpers, and the `connect`/`launch` factories below (which have their own
polling wait loops), are suspend.

### Connecting vs. launching

`cmp-bridge-driver` separates *attaching to an already-running app* from *launching
one*:

- `DesktopBridgeDriver.connect` / `AndroidBridgeDriver.connect` / `WebBridgeDriver.connect`
  only ever attach — `close()` never touches a process (Android's removes its own
  `adb forward`, nothing more). All are `suspend fun`s.
- `DesktopAppProcess.launch(mainClass)`, `AndroidAppProcess.launch(component)` and
  `WasmDevServerProcess.launch(command, workingDir)` — also `suspend fun`s — own the app
  under test (a subprocess, an activity on a device, or a wasmJs dev server) and tear it
  down on `close()`. `DesktopAppProcess` is opinionated (runs `mainClass` via `java -cp`,
  with an isolated `user.home`); `WasmDevServerProcess` isn't — it has no notion of Gradle
  or a repo root, and just runs whatever `command` it's handed, since only the caller knows
  its own repo layout. `AndroidAppProcess` sits in between: it doesn't build an APK
  (`install(apk)` takes an already-built file), and `launch` is `am start -S` with the
  opt-in extras — deliberately not `-W`, which has been seen to block for many minutes on an
  emulator; readiness is `AndroidBridgeDriver.connect`'s job anyway.
- `ManagedBridgeDriver(resource, driver)` composes the two by delegation (`BridgeDriver
  by driver`) so a caller that launched its own app gets single-call teardown (driver
  first, then the process) instead of managing both lifecycles by hand.

The http/mcp servers only ever attach to an app someone else already started (see
below); `cmp-bridge-sample`'s own tests launch a disposable instance per test run. The
same `BridgeDriver` implementations serve both.

## Standalone servers: exposing a `BridgeDriver` to the outside world

`cmp-bridge-http-server` and `cmp-bridge-mcp-server` are structurally identical: each
is one long-running process that resolves its target app instance **per
request/tool-call**, so a single running instance can drive any number of apps over its
lifetime. Both adapt the same `BridgeDriver` core operations, plus the
`waitForTagVisibility`/`waitForText` convenience helpers and a `disconnect` operation, to
a different transport. Neither ever launches an app — both only attach to one that's
already running with the bridge armed (or a wasmJs dev server already up).

### `BridgeSessionRegistry`: resolving a target per call

Both servers hold one `BridgeSessionRegistry` (`cmp-bridge-driver/BridgeSessionRegistry.kt`)
for their whole lifetime and resolve every request's/tool-call's target through it,
rather than connecting a `BridgeDriver` directly:

- **`BridgeTarget`** (`platform`, plus `host`/`port` for desktop, `port`/`serial` for
  android, or `url` for web) is the plain-data key identifying which app instance to attach
  to.
- **`resolve(target)`** (`suspend fun`, since connecting is now suspend too) connects
  and caches a driver for `target` on first use, and touches its last-used timestamp on
  every subsequent call. `DesktopBridgeDriver.connect` is a cheap reachability poll;
  `WebBridgeDriver.connect` launches a real headless Chromium via Playwright — caching
  is what keeps a web target's per-call cost down to the actual driver operation.
  Internally the cache is `ConcurrentHashMap<BridgeTarget, CompletableDeferred<Session>>`,
  not a plain `Session` map — `ConcurrentHashMap.computeIfAbsent`'s lambda can't call a
  suspend `connect`, so a `putIfAbsent`-based retry loop is used instead: exactly one
  racer wins the atomic insert and actually connects, every other concurrent first call
  for the same never-seen target `await()`s the winner's `CompletableDeferred` rather
  than connecting a second time. A `disconnect()`/`close()` racing a fresh in-flight
  connect for the same target is an accepted edge case — it's left to finish on its own
  rather than being closed.
- A background sweep (a plain `ScheduledExecutorService`) evicts a session once it's
  been idle past `maxIdle` or alive past `maxSession`, whichever comes first;
  `disconnect(target)` ends one immediately instead of waiting on either limit. Both
  limits are `kotlin.time.Duration` constructor params, exposed by each server as
  `--max-idle-ms`/`--max-session-ms` (still plain millisecond integers on the CLI,
  converted to `Duration` via Clikt's `.convert {}` — defaults: 5 minutes idle, 30
  minutes total).
- `driverDefaultTimeout`/`driverPollInterval` (`Duration`) are two more constructor
  params (defaults: `BridgeDriver.DEFAULT_TIMEOUT`/`DEFAULT_POLL_INTERVAL`, `15s`/`200ms`),
  exposed as `--default-timeout-ms`/`--poll-interval-ms`. They become every connected
  driver's own `defaultTimeout`/`pollInterval`, so a call that omits `timeoutMs` honors
  the server's configured value instead of always falling back to a hardcoded `15s`.
  Deliberately scoped to the registry, not `BridgeTarget` — `BridgeTarget` is a
  `data class` used as the session cache's key, so adding fields there would fragment the
  cache (two requests for the same app, differing only in timeout config, would open two
  redundant sessions).
- `connect`/`nowMs` are constructor-injectable seams for tests
  (`BridgeSessionRegistryTest`); production code uses the default `when (platform) {
  "desktop" -> ...; "web" -> ... }` dispatch and the real clock.

This sits in front of `BridgeDriver` as a resolution/caching layer without changing the
interface itself, and is shared identically by both servers.

- **`cmp-bridge-http-server`**: Ktor + Netty, a single `POST /bridge` endpoint. The
  request body is an envelope, `{"target": {...}, "operation": "...", "payload": {...}}`,
  dispatched in `Routes.kt` on `operation` to the matching `BridgeDriver` call (resolved
  from `target` via the registry) with `payload` decoded into that operation's own
  argument type. `Routes.kt` is a thin adapter only; every branch calls straight into
  the driver, and `BridgeDriver`/`BridgeSessionRegistry` failures — including an
  unrecognized `operation` — are surfaced as `400` with the exception's message via a
  `StatusPages` handler, not a generic `500`. CLI options are just `--server-port` plus
  the session-limit flags (`SessionOptions`, duplicated verbatim in `cmp-bridge-mcp-server`).
- **`cmp-bridge-mcp-server`**: MCP over stdio (`kotlin-sdk`), one tool per driver
  operation (`get_hierarchy`, `click`, `set_text`, `scroll`, `screenshot`,
  `wait_for_tag_visibility`, `wait_for_text`) plus `disconnect`, registered in
  `Tools.kt`. Every
  tool's input schema carries the target fields (`platform`/`host`/`port`/`url`)
  alongside its own arguments — `safeCall` resolves a driver from them via the registry
  before doing anything else. Because the MCP JSON-RPC stream *is* stdout, `main`
  captures the real `System.out` before anything else runs and redirects `System.out`
  to stderr for the rest of the process — any stray print from a dependency lands
  somewhere harmless instead of corrupting the wire protocol. Driver/registry failures
  are caught per-tool-call (`safeCall`) and turned into an MCP tool-level error rather
  than crashing the session; the same `safeCall` also logs each call's operation,
  arguments (target included), and outcome to stderr.

## `cmp-bridge-sample`: the real fixture

`cmp-bridge-sample` is a minimal Compose app (a counter, a text field, a scrollable
list) whose composable (`App.kt`) is shared verbatim between the jvm and wasmJs entry
points, each element carrying a stable `testTag`. `DemoScenarioTest` drives that exact
UI through `BridgeDriver` on both platforms in the same test class — desktop via
`DesktopAppProcess` + `DesktopBridgeDriver`, web via `WasmDevServerProcess` +
`WebBridgeDriver` — which makes it the project's end-to-end proof that the whole stack
(in-app server or accessibility DOM → driver → real input/read) actually works, not
just that the pieces compile. It's also the best reference for how a consuming app
wires the bridge in (`Main.kt` on both platforms) and drives it from a test.

## Known platform gaps

The web path's `HierarchyNode`s are a best-effort subset of desktop's, and a couple of
gaps are tracked rather than silently swallowed:

- Password fields aren't masked in the web accessibility walk the way
  `DesktopBridgeServer` masks them (also tracked there).
- A `BasicTextField`'s bounds can permanently read as zero in the web accessibility DOM
  even though its live text is still correct — `DemoScenarioTest`'s web case documents
  exactly which core operations it does and doesn't exercise as a result.
- `ExposedDropdownMenu` options are readable on web but not clickable — the click lands
  on the right element, Compose just never registers it. `DemoScenarioTest`'s web case
  only checks the field's default state as a result.
- On Compose Multiplatform 1.11.1 the accessibility DOM stops updating for good once any popup
  (dropdown, dialog) closes, because Compose only tracks the most recently opened one. Nothing
  short of reloading the page recovers it; 1.13.0 fixed it.

Callers driving both platforms with the same test code should treat these as platform
capability differences to poll/branch around, not as bugs in the caller's own test.

## Design invariants worth preserving

- **Debug/test only, always opt-in.** `DesktopBridgeServer` never starts unless
  `CMP_BRIDGE_ENABLED=true` or `-DcmpBridge.enabled=true` is set explicitly, and
  `AndroidBridgeServer` never starts without the `cmpBridge.enabled` intent extra; there
  is no way for either to activate in a normal run of a consuming app.
- **Real tree, real input, never a platform input-injection API.** Reads always come
  from the platform's own live semantics/accessibility tree (never cached, never
  reconstructed from a snapshot); writes always go through real input events on the
  app's own event queue/browser input, never `java.awt.Robot` or raw DOM event
  dispatch. This is what makes the bridge exercise the same code paths a real user
  would, rather than bypassing them.
- **`BridgeDriver` is the only shared surface above the transport.** Desktop and web
  stay free to diverge in how they read/write (socket protocol vs. Playwright) as long
  as both produce `HierarchyNode` and implement the same core operations. Don't
  smuggle platform-specific concepts up through the interface.
- **Connect and launch are separate concerns.** `*BridgeDriver.connect` never owns an app
  (an `adb forward` it set up itself is the one resource it does own); `*Process.launch`
  never speaks the bridge protocol. `ManagedBridgeDriver` is
  the only place the two are composed. New driver/process pairs should keep that split.
- **Tag-only lookups, deliberately no coordinate/text-based fallback.** Coordinates are
  brittle across locale/layout/theme changes, and text is ambiguous (duplicate labels)
  and localization-fragile. A stable `testTag` keeps the semantics tree the single
  source of truth for what can be driven — at the cost of up-front instrumentation on a
  previously-untagged app (see the README's "Using it in your own app").
