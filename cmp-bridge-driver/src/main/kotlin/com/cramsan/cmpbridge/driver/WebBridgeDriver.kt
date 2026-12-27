package com.cramsan.cmpbridge.driver

import com.cramsan.cmpbridge.HierarchyNode
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.PlaywrightException
import com.microsoft.playwright.TimeoutError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

private val json = Json { ignoreUnknownKeys = true }

/**
 * Finds Compose Web's accessibility root, or `null` before the app has mounted. It sits inside a
 * shadow root, which a plain `document.getElementById` can't see into. Which element hosts that
 * shadow root depends on the Compose version — the viewport container itself (normally `<body>`)
 * up to 1.10, a `<div>` nested inside it from 1.11 — so every open shadow root is searched.
 */
private const val FIND_ACCESSIBILITY_ROOT_JS = """
    function findAccessibilityRoot(scope) {
        const root = scope.querySelector('#cmp_a11y_root');
        if (root) return root;
        for (const element of scope.querySelectorAll('*')) {
            const nested = element.shadowRoot && findAccessibilityRoot(element.shadowRoot);
            if (nested) return nested;
        }
        return null;
    }
"""

private const val ACCESSIBILITY_TREE_READY_JS = """
() => {
    $FIND_ACCESSIBILITY_ROOT_JS
    return findAccessibilityRoot(document)?.children.length > 0;
}
"""

/** The element that currently receives keystrokes, looked up through shadow roots like the above. */
private const val FIND_FOCUSED_ELEMENT_JS = """
    function findFocusedElement() {
        let element = document.activeElement;
        while (element?.shadowRoot?.activeElement) element = element.shadowRoot.activeElement;
        return element;
    }
"""

private const val FOCUSED_ELEMENT_JS = """
() => {
    $FIND_FOCUSED_ELEMENT_JS
    return findFocusedElement();
}
"""

private const val TWO_ANIMATION_FRAMES_JS =
    "() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(() => done())))"

private const val EDITABLE_FOCUS_MOVED_JS = """
previous => {
    $FIND_FOCUSED_ELEMENT_JS
    const focused = findFocusedElement();
    return focused !== previous && (focused?.isContentEditable || focused?.matches('input, textarea'));
}
"""

/**
 * Walks Compose Web's built-in accessibility DOM (`#cmp_a11y_root`) into the same [HierarchyNode]
 * shape the desktop bridge produces.
 *
 * `enabled` is always `true` (Compose Web doesn't mark disabled elements); `actions` only infers
 * `"OnClick"` from an interactive ARIA role; `text` reports `""` rather than `null` for elements
 * with no textual content. Bounds are clipped to the browser window, so a node scrolled out of it
 * reports zero bounds like it does on desktop, instead of a position no click can reach.
 *
 * Known gap: password fields aren't masked here — see
 * https://github.com/CRamsan/cmp-bridge/issues/2.
 */
private const val WALK_ACCESSIBILITY_TREE_JS = """
() => {
    $FIND_ACCESSIBILITY_ROOT_JS
    const INTERACTIVE_ROLES = ['button', 'checkbox', 'switch', 'radio', 'tab'];
    function visibleBounds(el) {
        const rect = el.getBoundingClientRect();
        const left = Math.max(rect.left, 0);
        const top = Math.max(rect.top, 0);
        const width = Math.min(rect.right, window.innerWidth) - left;
        const height = Math.min(rect.bottom, window.innerHeight) - top;
        return width > 0 && height > 0 ? { left, top, width, height } : { left: 0, top: 0, width: 0, height: 0 };
    }
    function walk(el) {
        const rect = visibleBounds(el);
        const role = el.getAttribute('role');
        return {
            testTag: el.id || null,
            role: role,
            text: el.innerText,
            contentDescription: el.getAttribute('aria-label'),
            x: rect.left,
            y: rect.top,
            width: rect.width,
            height: rect.height,
            enabled: true,
            actions: INTERACTIVE_ROLES.includes(role) ? ['OnClick'] : [],
            children: Array.from(el.children).map(walk),
        };
    }
    const root = findAccessibilityRoot(document);
    const children = root ? Array.from(root.children).map(walk) : [];
    return JSON.stringify({
        testTag: null, role: null, text: null, contentDescription: null,
        x: 0, y: 0, width: 0, height: 0, enabled: true, actions: [], children: children,
    });
}
"""

/**
 * Drives a real browser instance (Playwright) against a live wasmJs app. Connection-only — never
 * launches a dev server, so [close] never touches one. Pair [connect] with
 * [WasmDevServerProcess.launch] (optionally via [ManagedBridgeDriver]) for a disposable instance.
 */
class WebBridgeDriver private constructor(
    private val playwright: Playwright,
    private val browser: Browser,
    private val page: Page,
    override val defaultTimeout: Duration,
    override val pollInterval: Duration,
) : BridgeDriver {
    /** Runs [block], rethrowing any [PlaywrightException] (a dead page/browser) as [BridgeConnectionException]. */
    private inline fun <T> playwrightCall(block: () -> T): T = try {
        block()
    } catch (e: PlaywrightException) {
        throw BridgeConnectionException(e.message ?: "Playwright call failed", e)
    }

    override fun getHierarchy(): HierarchyNode = playwrightCall {
        val response = page.evaluate(WALK_ACCESSIBILITY_TREE_JS) as String
        json.decodeFromString(response)
    }

    override fun click(tag: String) = playwrightCall {
        val node = requireInteractableNode(tag, "click")
        page.mouse().click(node.x + node.width / 2.0, node.y + node.height / 2.0)
    }

    override fun setText(tag: String, text: String) {
        clickAndAwaitFocus(tag)
        // Select all existing content first so writing replaces it rather than inserting at the
        // cursor on top of it. Inserting a non-empty string over a selection replaces it as a
        // matter of course, but an empty string inserts nothing, so clearing needs an
        // explicit Delete or it'd be a no-op. Compose binds select-all to the browser platform's
        // menu modifier — Cmd on a macOS host, Ctrl elsewhere — so the chord must be portable too,
        // or it's silently ignored on a Mac and the new text lands on top of the old.
        playwrightCall {
            page.keyboard().press("ControlOrMeta+A")
            awaitInputProcessed()
            if (text.isEmpty()) {
                page.keyboard().press("Delete")
            } else {
                // One insertion, not a keystroke per character: Compose Web drops and reorders
                // characters whose keystrokes arrive a few milliseconds apart.
                page.keyboard().insertText(text)
            }
            awaitInputProcessed()
        }
    }

    /**
     * Compose Web queues input events and applies them on the next animation frame, then writes the
     * result back to its hidden input. Input that arrives in between can be overwritten and lost.
     */
    private fun awaitInputProcessed() {
        page.evaluate(TWO_ANIMATION_FRAMES_JS)
    }

    /**
     * Clicks [tag] and waits for the browser's focus to follow. Compose Web gives each focused text
     * field a hidden input of its own, created and focused a few frames after the click; anything
     * typed before then is lost or lands in the previously focused field. Focus doesn't move when
     * [tag] already had it, so running out of time here isn't an error.
     */
    private fun clickAndAwaitFocus(tag: String) = playwrightCall {
        val previous = page.evaluateHandle(FOCUSED_ELEMENT_JS)
        click(tag)
        try {
            page.waitForFunction(
                EDITABLE_FOCUS_MOVED_JS,
                previous,
                Page.WaitForFunctionOptions().setTimeout(FOCUS_TIMEOUT.toDouble(DurationUnit.MILLISECONDS)),
            )
        } catch (_: TimeoutError) {
            // Already focused.
        }
        previous.dispose()
        awaitInputProcessed()
    }

    override fun scroll(anchorTag: String, deltaY: Int) = playwrightCall {
        val node = requireInteractableNode(anchorTag, "scroll at")
        val x = node.x + node.width / 2.0
        val y = node.y + node.height / 2.0
        page.mouse().move(x, y)
        page.mouse().wheel(0.0, deltaY.toDouble())
    }

    override fun screenshot(): ByteArray = playwrightCall { page.screenshot(Page.ScreenshotOptions()) }

    override fun close() {
        page.close()
        browser.close()
        playwright.close()
    }

    companion object {
        // connect()'s own accessibility-root-ready probe timeout — unrelated to BridgeDriver's
        // own waitForTagVisibility/waitForText polling (defaultTimeout/pollInterval below).
        private val BRIDGE_TIMEOUT: Duration = 30.seconds
        private val FOCUS_TIMEOUT: Duration = 500.milliseconds
        private val CHROMIUM_INSTALL_TIMEOUT: Duration = 600.seconds
        private val OUTPUT_DRAIN_TIMEOUT: Duration = 2.seconds

        // Tracks a single install across every target/thread in the process — see
        // ensureChromiumInstalled(). installFuture is only ever written inside installLock.
        private val installLock = Any()

        @Volatile
        private var installFuture: Future<*>? = null
        private val installExecutor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "cmp-bridge-playwright-install").apply { isDaemon = true }
            }

        /**
         * Attaches to a wasmJs app that's already running at [url]. [defaultTimeout]/
         * [pollInterval] become this driver's [BridgeDriver.defaultTimeout]/
         * [BridgeDriver.pollInterval] — override for a slower app/CI environment. The connect
         * itself runs on [Dispatchers.IO], since Playwright's Java API is fully synchronous/blocking.
         */
        suspend fun connect(
            url: String,
            defaultTimeout: Duration = BridgeDriver.DEFAULT_TIMEOUT,
            pollInterval: Duration = BridgeDriver.DEFAULT_POLL_INTERVAL,
        ): WebBridgeDriver = withContext(Dispatchers.IO) {
            try {
                ensureChromiumInstalled()
                // Playwright.create() would otherwise install its whole default browser set
                // (Chromium, Firefox, WebKit) on first use — this driver only ever launches Chromium.
                val createOptions =
                    Playwright.CreateOptions().setEnv(mapOf("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1"))
                val playwright = Playwright.create(createOptions)
                val launchOptions = BrowserType.LaunchOptions().setHeadless(true)
                resolveCachedChromiumExecutable()?.let { launchOptions.setExecutablePath(it) }
                val browser = playwright.chromium().launch(launchOptions)
                val page = browser.newPage()
                page.navigate(url)
                // The accessibility root exists once ComposeViewport starts, but only gets children
                // after the first semantics sync — wait for that before treating the app as ready.
                page.waitForFunction(
                    ACCESSIBILITY_TREE_READY_JS,
                    null,
                    Page.WaitForFunctionOptions().setTimeout(BRIDGE_TIMEOUT.toDouble(DurationUnit.MILLISECONDS)),
                )
                WebBridgeDriver(playwright, browser, page, defaultTimeout, pollInterval)
            } catch (e: PlaywrightException) {
                throw BridgeConnectionException(e.message ?: "Could not connect to a web app at $url", e)
            }
        }

        /**
         * Installs Chromium alone via Playwright's CLI if not already cached, avoiding a full
         * browser-family download (pairs with `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD` in [connect]).
         * Shares one background install across every concurrent [connect] call rather than
         * racing separate downloads; a caller never blocks on it, failing fast instead — a web
         * target's first connect on a fresh machine is expected to need a retry or two.
         */
        private fun ensureChromiumInstalled() {
            if (resolveCachedChromiumExecutable() != null) return

            val future = installFuture ?: synchronized(installLock) { installFuture ?: startChromiumInstall() }

            if (!future.isDone) {
                throw BridgeConnectionException(
                    "Chromium isn't installed yet — a first-time install (~500 MiB) just started " +
                        "in the background; see server logs for progress. Try this request again " +
                        "in a few minutes.",
                )
            }
            try {
                future.get()
            } catch (e: ExecutionException) {
                synchronized(installLock) { installFuture = null } // let the next caller retry
                throw (e.cause ?: e)
            }
        }

        /** Starts the background install (assumes [installLock] is held) and records its [Future]. */
        @Suppress("TooGenericExceptionCaught")
        private fun startChromiumInstall(): Future<*> {
            System.err.println(
                "[cmp-bridge-driver] Chromium not found — installing in the background (first web " +
                    "request only, ~500 MiB, can take several minutes on a slow connection)...",
            )
            return installExecutor.submit {
                try {
                    runChromiumInstallProcess()
                    System.err.println("[cmp-bridge-driver] Chromium install finished — ready for use.")
                } catch (e: Exception) {
                    System.err.println("[cmp-bridge-driver] Chromium install failed: ${e.message}")
                    throw e
                }
            }.also { installFuture = it }
        }

        private fun runChromiumInstallProcess() {
            val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
            val classpath = System.getProperty("java.class.path")
            val process =
                ProcessBuilder(javaBin, "-cp", classpath, "com.microsoft.playwright.CLI", "install", "chromium")
                    .redirectErrorStream(true)
                    .start()
            // The CLI's own progress bar prints as plain lines (not carriage-return redraws) once
            // it detects its output isn't a TTY, which is exactly this case — stream them straight
            // to stderr as they arrive so download progress is visible while it's happening, not
            // just a start/finish line. Runs on its own thread so it can't itself block the
            // waitFor/timeout logic below if the process hangs without producing more output.
            val outputThread =
                Thread({
                    process.inputStream.bufferedReader().forEachLine { line ->
                        System.err.println("[cmp-bridge-driver] $line")
                    }
                }, "cmp-bridge-playwright-install-output").apply {
                    isDaemon = true
                    start()
                }

            val finished = process.waitFor(CHROMIUM_INSTALL_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            if (!finished) {
                // The CLI shells out to a bundled Node.js process to do the actual download;
                // destroying just this JVM leaves that child running unsupervised in the
                // background indefinitely. Kill the whole descendant tree, not just this process.
                process.toHandle().descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
            outputThread.join(OUTPUT_DRAIN_TIMEOUT.inWholeMilliseconds)

            if (finished && process.exitValue() == 0) return
            throw BridgeConnectionException(
                "Failed to install Chromium for Playwright within $CHROMIUM_INSTALL_TIMEOUT",
            )
        }

        /**
         * Resolves an already-cached Chromium executable directly, bypassing Playwright's own
         * host-OS check (which can reject newer OS releases it doesn't recognize yet). Falls back
         * to Playwright's normal resolution if nothing is cached. Also doubles as the
         * "is Chromium installed?" probe in [ensureChromiumInstalled], so it must understand every
         * host OS's cache layout — a Linux-only lookup made every macOS/Windows connect re-trigger
         * an install and fail fast forever, even with Chromium fully downloaded.
         */
        private fun resolveCachedChromiumExecutable(): Path? {
            val cacheDir = playwrightBrowsersDir()
            return cacheDir
                .listFiles { file -> file.isDirectory && file.name.startsWith("chromium-") }
                ?.sortedByDescending { it.name }
                ?.asSequence()
                ?.flatMap { revision -> CHROMIUM_EXECUTABLE_CANDIDATES.asSequence().map { File(revision, it) } }
                ?.firstOrNull { it.exists() }
                ?.toPath()
        }

        /**
         * Where Playwright's CLI puts downloaded browsers: `PLAYWRIGHT_BROWSERS_PATH` if set,
         * otherwise the per-OS default cache directory.
         */
        private fun playwrightBrowsersDir(): File {
            System.getenv("PLAYWRIGHT_BROWSERS_PATH")?.takeIf { it.isNotBlank() && it != "0" }?.let { return File(it) }
            val home = System.getProperty("user.home")
            val os = System.getProperty("os.name").lowercase()
            val windowsLocalAppData = System.getenv("LOCALAPPDATA") ?: File(home, "AppData/Local").path
            return when {
                os.contains("mac") -> File(home, "Library/Caches/ms-playwright")
                os.contains("win") -> File(windowsLocalAppData, "ms-playwright")
                else -> File(home, ".cache/ms-playwright")
            }
        }

        /** Executable locations inside a `chromium-<revision>` directory, across host OS/arch and Playwright eras. */
        private val CHROMIUM_EXECUTABLE_CANDIDATES =
            listOf(
                "chrome-linux64/chrome",
                "chrome-linux/chrome",
                "chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing",
                "chrome-mac/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing",
                "chrome-mac-arm64/Chromium.app/Contents/MacOS/Chromium",
                "chrome-mac/Chromium.app/Contents/MacOS/Chromium",
                "chrome-win64/chrome.exe",
                "chrome-win/chrome.exe",
            )
    }
}
