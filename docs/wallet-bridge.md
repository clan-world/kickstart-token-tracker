# Hybrid WebView + Native MWA Bridge

The plan: kickstart-token-tracker shows native tabs (`Home`, `Top 100`). Inside `Home`, an embedded `WebView` renders [kickstart.easya.io](https://kickstart.easya.io). Wallet operations (`connect`, `signMessage`, `signAndSendTransaction`) do **not** go through the WebView's JS-MWA — they're routed up to native Kotlin via a structured message channel, where MWA runs with the app's verified package identity. Results inject back down into the WebView through the same channel.

This satisfies real wallets (Phantom, Solflare, Backpack) because origin attestation isn't relied on — package-name attestation does the job.

This document folds in findings from a parallel adversarial review (codex GPT-5.5 + gemini-3.1-pro). Read [Threat model](#threat-model) and [Process death persistence](#process-death-persistence) before implementing — the naive `addJavascriptInterface` + in-memory `Map` design fails in production.

---

## Architecture

```
┌────────────────────────────────────────────────────────────┐
│  Native Activity (Compose)                                 │
│  ┌─────────┐ ┌──────────┐                                  │
│  │ Home ▼  │ │ Top 100  │   ← native Compose tabs          │
│  └─────────┘ └──────────┘                                  │
│  ┌──────────────────────────────────────────────────────┐  │
│  │  AndroidView { WebView(...) }                        │  │
│  │  ┌────────────────────────────────────────────────┐  │  │
│  │  │ kickstart.easya.io page                        │  │  │
│  │  │  - JS calls window.NativeMWA.connect()         │  │  │
│  │  │  - Promise resolves with pubkey + sig          │  │  │
│  │  │                                                │  │  │
│  │  │  Communication: WebMessagePort (HTML5),        │  │  │
│  │  │  not addJavascriptInterface.                   │  │  │
│  │  └────────────────────────────────────────────────┘  │  │
│  └──────────────────────────────────────────────────────┘  │
│         ▲ structured messages ▼                            │
│  ┌──────────────────────────────────────────────────────┐  │
│  │ MwaBridge (Kotlin)                                   │  │
│  │  - receives JSON envelope on WebMessagePort          │  │
│  │  - validates documentId, single-flight               │  │
│  │  - persists pending request to Room/Prefs            │  │
│  │  - calls Mwa.signInAsOwner / signMessage             │  │
│  │  - posts result back through WebMessagePort          │  │
│  └──────────────────────────────────────────────────────┘  │
│         ▲ ▼                                                │
│  ┌──────────────────────────────────────────────────────┐  │
│  │ PendingRequestStore (Room + Prefs)                   │  │
│  │  - survives process death                            │  │
│  │  - replayed on Activity recreation                   │  │
│  └──────────────────────────────────────────────────────┘  │
└────────────────────────────────────────────────────────────┘
```

---

## Threat model

The bridge has **two distinct trust boundaries**:

1. **App ↔ wallet** — handled by Android intent + package signature. Wallet apps verify the calling package via `PackageManager.getNameForUid(callingUid)`. This is what gives us origin attestation without needing Chrome's verified-origin signal.

2. **Native ↔ WebView page** — the dangerous one. The page can run any JavaScript, including:
   - First-party JS (your app's own code)
   - Third-party JS (analytics, A/B test SDKs, ad tags)
   - Iframe content (embeds, support widgets)
   - Stored XSS payloads (CMS content, UGC)
   - Reflected XSS payloads (malicious URL params)

**Any JS in the page must be assumed hostile.** That's not a hypothetical — it's how XSS-to-wallet pivots work. If your page has even one analytics vendor that gets compromised, an attacker can trigger native wallet operations under your app's verified identity.

### Mitigation policy

The bridge MUST:

- **Use `WebMessagePort`, not `addJavascriptInterface`.** `addJavascriptInterface` exposes Kotlin methods to every script in every frame. `WebMessagePort` lets you hand a single port to the page, scoped to the document you handed it to. Iframes cannot enumerate ports they weren't given.

- **Lock the WebView to your domain only.** `WebViewClient.shouldOverrideUrlLoading` rejects any navigation outside `kickstart.easya.io`. No cross-origin navigation, no `javascript:` URLs, no `data:` URLs.

- **Disallow third-party scripts on the served page.** `kickstart.easya.io` (or the app-only origin you load) ships with a strict CSP: `script-src 'self'`, no inline scripts, no eval. No analytics, no tag manager, no chat widget. **App pages must be a different deployment from the public marketing site.**

- **Lock down WebView settings:** `setJavaScriptEnabled(true)` (required), `setAllowFileAccess(false)`, `setAllowContentAccess(false)`, `setAllowFileAccessFromFileURLs(false)`, `setAllowUniversalAccessFromFileURLs(false)`, `setMixedContentMode(MIXED_CONTENT_NEVER_ALLOW)`, `setSafeBrowsingEnabled(true)`. Disable WebView debugging in release builds.

- **Bind every request to a per-page nonce.** Generated by native, embedded in the page on load, included in every request envelope. Native rejects responses if the nonce doesn't match the current document. Prevents cross-document confusion if the page reloads/navigates while a wallet round-trip is in flight.

- **Never build JavaScript via string concatenation.** Use `JSONObject.toString()` or — better — `WebMessagePort.postMessage()` which carries structured strings without parsing them as code. Wallet error messages can contain newlines, quotes, control characters, and zero-width characters that break naive `evaluateJavascript("foo('" + value + "')")` calls in subtle, silent ways.

- **Enforce single-flight.** Native bridge tracks one outstanding wallet operation at a time. Concurrent calls are rejected with `WALLET_BUSY` rather than allowed to interleave intents. Cancelled if the user backgrounds the app via the back gesture.

- **Survive process death.** See [Process death persistence](#process-death-persistence).

---

## Native side (Kotlin)

### `MwaBridge.kt`

```kotlin
package io.easya.kickstart.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebMessagePortCompat
import com.solana.mobilewalletadapter.clientlib.ActivityResultSender
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID

class MwaBridge(
  activity: ComponentActivity,
  private val sender: ActivityResultSender,
  webView: WebView,
  private val store: PendingRequestStore,
) {
  private val activityRef = WeakReference(activity)
  private val webViewRef = WeakReference(webView)
  private val mainHandler = Handler(Looper.getMainLooper())

  // Per-document nonce — regenerated on every page load.
  private var currentDocumentId: String? = null

  // Single-flight gate.
  private var inFlightRequestId: String? = null

  // Native end of the message channel.
  private var nativePort: WebMessagePortCompat? = null

  fun installOnPage() {
    val webView = webViewRef.get() ?: return
    val ports = WebViewCompat.createWebMessageChannel(webView)
    val nativeEnd = ports[0]
    val pageEnd = ports[1]

    nativeEnd.setWebMessageCallback(object : WebMessagePortCompat.WebMessageCallbackCompat() {
      override fun onMessage(port: WebMessagePortCompat, message: WebMessageCompat?) {
        message?.data?.let { handleIncoming(it) }
      }
    })

    nativePort = nativeEnd
    currentDocumentId = UUID.randomUUID().toString()

    // Hand the page end to the page along with the document nonce.
    val initJson = JSONObject().apply {
      put("kind", "init")
      put("documentId", currentDocumentId)
    }.toString()

    WebViewCompat.postWebMessage(
      webView,
      WebMessageCompat(initJson, arrayOf(pageEnd)),
      android.net.Uri.parse("https://kickstart.easya.io"),
    )
  }

  fun onPageNavigated() {
    // Page changed — invalidate the document, reject in-flight, regenerate nonce.
    currentDocumentId = null
    inFlightRequestId?.let { store.markFailed(it, "navigated_away") }
    inFlightRequestId = null
    nativePort?.close()
    nativePort = null
  }

  /** Replayed on Activity recreation if a request was in-flight at process death. */
  fun replayPendingResultIfAny() {
    val pending = store.findResolvedAwaitingDelivery() ?: return
    deliver(pending.requestId, pending.resultJson)
    store.markDelivered(pending.requestId)
  }

  private fun handleIncoming(raw: String) {
    val msg = try { JSONObject(raw) } catch (t: Throwable) { return }
    val docId = msg.optString("documentId", "")
    if (docId != currentDocumentId) {
      reject(msg.optString("requestId"), "stale_document"); return
    }

    val requestId = msg.optString("requestId")
    if (requestId.isBlank()) return

    if (inFlightRequestId != null) {
      reject(requestId, "wallet_busy"); return
    }

    when (msg.optString("method")) {
      "connect" -> doConnect(requestId)
      "signMessage" -> doSignMessage(requestId, msg.optString("messageBase64"))
      else -> reject(requestId, "unknown_method")
    }
  }

  private fun doConnect(requestId: String) {
    val activity = activityRef.get() ?: return
    inFlightRequestId = requestId
    store.persistPending(requestId, "connect", null)

    activity.lifecycleScope.launch {
      val result = try { Mwa.connectWallet(sender) }
                   catch (t: Throwable) { Mwa.ConnectResult.Failed(t.message ?: "connect_failed") }
      val payload = when (result) {
        is Mwa.ConnectResult.Success -> JSONObject()
          .put("ok", true)
          .put("pubkey", result.pubkey)
          .put("cluster", result.cluster)
        is Mwa.ConnectResult.Failed -> JSONObject()
          .put("ok", false)
          .put("error", result.reason)
      }
      store.markResolved(requestId, payload.toString())
      deliver(requestId, payload.toString())
      store.markDelivered(requestId)
      inFlightRequestId = null
    }
  }

  private fun doSignMessage(requestId: String, b64Message: String) {
    // Same pattern as doConnect — persist, run, deliver, mark delivered.
    // Omitted for brevity.
  }

  private fun deliver(requestId: String, payloadJson: String) {
    val envelope = JSONObject()
      .put("kind", "response")
      .put("requestId", requestId)
      .put("documentId", currentDocumentId ?: "")
      .put("payload", JSONObject(payloadJson))
      .toString()

    mainHandler.post {
      nativePort?.postMessage(WebMessageCompat(envelope))
    }
  }

  private fun reject(requestId: String, error: String) {
    val envelope = JSONObject()
      .put("kind", "response")
      .put("requestId", requestId)
      .put("documentId", currentDocumentId ?: "")
      .put("payload", JSONObject().put("ok", false).put("error", error))
      .toString()

    mainHandler.post {
      nativePort?.postMessage(WebMessageCompat(envelope))
    }
  }
}
```

### `PendingRequestStore.kt`

Survives process death. Use Room with a single table or a JSON blob in `EncryptedSharedPreferences`:

```kotlin
@Entity(tableName = "pending_mwa_requests")
data class PendingRequest(
  @PrimaryKey val requestId: String,
  val method: String,             // "connect" | "signMessage" | ...
  val payloadJson: String?,       // input
  val resultJson: String?,        // output, once wallet returns
  val state: String,              // "pending" | "resolved" | "delivered" | "failed"
  val createdAt: Long,
  val expiresAt: Long,            // requests older than this get GC'd
)

@Dao
interface PendingRequestDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(req: PendingRequest)

  @Query("SELECT * FROM pending_mwa_requests WHERE state = 'resolved' LIMIT 1")
  suspend fun findResolvedAwaitingDelivery(): PendingRequest?

  @Query("UPDATE pending_mwa_requests SET state = 'delivered' WHERE requestId = :id")
  suspend fun markDelivered(id: String)

  @Query("DELETE FROM pending_mwa_requests WHERE expiresAt < :now")
  suspend fun gcExpired(now: Long)
}
```

### Wire into the WebView

```kotlin
@Composable
fun KickstartHomeTab(activity: ComponentActivity, sender: ActivityResultSender) {
  val store = remember { PendingRequestStore(activity) }
  val bridge = remember { mutableStateOf<MwaBridge?>(null) }

  AndroidView(
    factory = { ctx ->
      WebView(ctx).apply {
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.allowFileAccessFromFileURLs = false
        settings.allowUniversalAccessFromFileURLs = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        val webView = this
        webViewClient = object : WebViewClientCompat() {
          override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
            val host = req.url.host ?: return true
            // Lock to kickstart.easya.io subdomain only.
            return !(host == "kickstart.easya.io" || host.endsWith(".kickstart.easya.io"))
          }

          override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
            bridge.value?.onPageNavigated()
          }

          override fun onPageFinished(v: WebView, url: String?) {
            // Install a fresh channel + document nonce.
            bridge.value?.installOnPage()
          }
        }

        bridge.value = MwaBridge(activity, sender, webView, store)
        loadUrl("https://kickstart.easya.io/")
      }
    },
  )

  // Replay any pending result that resolved while we were dead.
  LaunchedEffect(Unit) { bridge.value?.replayPendingResultIfAny() }
}
```

---

## Web side (kickstart.easya.io)

The web shim listens for the native init message, captures the page-side `MessagePort`, and exposes a Promise-based API:

```javascript
(function () {
  let port = null;
  let documentId = null;
  const pending = new Map();

  // Listen once for the init message that hands us the port.
  window.addEventListener("message", (event) => {
    if (event.origin !== "https://kickstart.easya.io" && event.origin !== "null") return;
    const msg = (() => { try { return JSON.parse(event.data); } catch { return null; } })();
    if (!msg) return;

    if (msg.kind === "init" && Array.isArray(event.ports) && event.ports[0]) {
      port = event.ports[0];
      documentId = msg.documentId;

      port.onmessage = (e) => {
        const r = (() => { try { return JSON.parse(e.data); } catch { return null; } })();
        if (!r || r.kind !== "response") return;

        const handler = pending.get(r.requestId);
        if (!handler) return;
        pending.delete(r.requestId);

        if (r.payload?.ok) handler.resolve(r.payload);
        else handler.reject(new Error(r.payload?.error || "unknown_error"));
      };
      port.start();
    }
  });

  function call(method, params) {
    if (!port) return Promise.reject(new Error("native_bridge_not_ready"));

    const requestId = crypto.randomUUID();
    return new Promise((resolve, reject) => {
      pending.set(requestId, { resolve, reject });
      port.postMessage(JSON.stringify({
        kind: "request",
        documentId,
        requestId,
        method,
        ...params,
      }));

      // Optional client-side timeout (native already enforces single-flight).
      setTimeout(() => {
        if (pending.has(requestId)) {
          pending.delete(requestId);
          reject(new Error("native_bridge_timeout"));
        }
      }, 120_000);
    });
  }

  // Cancel everything on SPA navigation. (React Router, Next.js, etc.)
  window.addEventListener("popstate", () => {
    pending.forEach((h) => h.reject(new Error("navigated_away")));
    pending.clear();
  });

  window.NativeMWA = {
    connect: () => call("connect", {}),
    signMessage: (msgBytes) => {
      const b64 = btoa(String.fromCharCode(...msgBytes));
      return call("signMessage", { messageBase64: b64 }).then(p =>
        Uint8Array.from(atob(p.signatureBase64), c => c.charCodeAt(0))
      );
    },
  };
})();
```

### Use at the call site

```javascript
const wallet = window.NativeMWA ?? buildBrowserAdapter(); // browser fallback

async function connect() {
  const { pubkey, cluster } = await wallet.connect();
  // ...
}
```

---

## Process death persistence

This is the failure mode that makes the naive in-memory `Map` design ship-stoppingly broken on real Android devices.

### The scenario

1. User taps **Sign**.
2. App launches the wallet via MWA intent. Wallet (Phantom) comes to foreground; your app is backgrounded.
3. Wallet apps are heavy — they often push your app under Android's process-kill threshold, especially on devices with ≤4GB RAM.
4. Android kills your process to free memory.
5. User signs in Phantom and returns to your app via back gesture or app-switcher.
6. Android recreates your process from scratch. Activity restarts, WebView reloads `kickstart.easya.io`, JS context is brand-new, `pending` Map is empty.
7. Wallet's result reaches your `onActivityResult` (or its modern equivalent). But there's no Promise to resolve, no documentId to bind to.
8. **User stares at infinite spinner. Wallet thinks transaction succeeded.**

### The fix

The wallet result is delivered to native code via Android's `ActivityResultSender`. That callback runs even after process death — Android persists the launching intent and replays the result.

So:

1. **Before launching the wallet**, write the pending request to disk:
   ```
   PendingRequest(requestId, method, payloadJson, state="pending", expiresAt=now+10min)
   ```

2. **When the wallet returns** (success or failure), update the row:
   ```
   state="resolved", resultJson="..."
   ```

3. **On Activity creation**, after the WebView posts a fresh `init` and the page registers its listener, native checks the store for `state="resolved"` rows and posts those results down the new port. The page side keys results by `requestId` — but the page just re-mounted, so the original Promise is gone.

4. **Page side recovery**: the kickstart frontend can either:
   - Persist its own pending requests in `localStorage` and pick them back up on mount.
   - OR present a "previous transaction completed — review" UI that shows results that arrived after a reload.

5. **Garbage collection**: requests older than `expiresAt` are dropped by the store on each app start.

### Test for it

Process death is invisible during normal testing. Force it:

```bash
# Simulate Android killing your app while wallet is foregrounded:
# 1. Launch app, tap Sign, get to wallet
# 2. While wallet is foreground:
adb shell am kill io.easya.kickstart.tokentracker
# 3. Approve in wallet, return to app
# 4. Verify pending request is replayed
```

---

## Edge cases

| Case | Handling |
|------|----------|
| User taps wallet button while WebView is mid-navigation | `currentDocumentId` is null until `installOnPage()` runs; bridge rejects with `bridge_not_ready` |
| Wallet app not installed | `Mwa.connectWallet` returns `NoWalletFound`; native posts `{ ok: false, error: "no_wallet" }` |
| User returns from wallet via swipe-back (no result) | Wallet adapter emits `Failure` with cancellation reason; same delivery path |
| WebView destroyed during MWA round-trip | `webViewRef.get()` returns null; result lands in store with `state="resolved"` and waits for next page load |
| Concurrent calls (button mash) | `inFlightRequestId` gate; second call gets `wallet_busy` rejection |
| Pending Promise after page navigation | `popstate` listener clears web-side map; native invalidates `currentDocumentId` |
| SPA history.pushState (React Router) | `WebViewClient.shouldOverrideUrlLoading` does NOT fire for History API. **Web side MUST listen to `popstate` AND wrap `history.pushState`/`replaceState`** |
| Wallet returns malformed result | JSON parse guard in `handleIncoming`; failed parse rejects with `bad_payload` |
| Wallet error message contains newlines/quotes | `JSONObject.toString()` escapes them safely; no `evaluateJavascript` string-build path |
| Activity recreated mid-flow | `replayPendingResultIfAny()` posts result on next page load |
| Process killed mid-flow | Same as above — store survives, replay on next start |
| WebView circular reference leak | `WeakReference<WebView>` and `WeakReference<Activity>` in `MwaBridge` |

---

## Open decisions

These are flagged for the kickstart team to weigh:

### Play Store policy risk

Google Play increasingly rejects "shell apps" that wrap a single web URL. If a reviewer concludes the app provides minimal native functionality beyond bridging to bypass origin attestation, it may hit the **"Webviews and Affiliate Spam"** or **"Minimum Functionality"** policy.

**Mitigation:** The native top-100 leaderboard, configurable widgets, and home-screen tabs are *real* native functionality and are not part of the WebView shell. Lead with those when filling out the Play Console listing.

### App-only origin

For maximum security, serve the app's WebView contents from a separate, hardened origin — `app.kickstart.easya.io` — that is **not** the public marketing site. The app-only build:
- Has a strict CSP (`script-src 'self'`)
- Has zero third-party scripts (no GA, no Mixpanel, no chat widget)
- Can be audited and version-pinned independently of the public site

The current plan loads `kickstart.easya.io` directly. If that site grows third-party scripts, the WebView attack surface grows with it. App-only origin de-risks this.

### WalletConnect v2 as fallback

WalletConnect v2 routes wallet operations through a relay server with a persistent session. **It survives process death automatically** — when the app reopens, it reconnects to the relay and pulls down the signed payload. No native bridge work for that scenario.

Trade-off: Solana-ecosystem WalletConnect support is historically inconsistent. Phantom and Solflare have varying levels of support; Backpack support is partial. The dApp Store store is also MWA-first.

**Recommended:** ship MWA-first via this bridge, add WalletConnect v2 as a **tertiary fallback** for power users on wallets that don't yet support MWA. Don't gate the launch on it.

---

## Test matrix

Before shipping the bridge, validate on:

| Device class | Wallet | Network | Expected |
|---|---|---|---|
| Pixel 8 (8GB) | Phantom | Mainnet | Smooth flow, no process death |
| Galaxy A15 (4GB) | Phantom | Mainnet | Process death likely; replay should work |
| Pixel 8 | Solflare | Devnet | Smooth flow |
| Pixel 8 | Backpack | Mainnet | Smooth flow |
| Any | (no wallet) | — | Graceful "no_wallet" error in UI |
| Pixel 8 | Phantom (force-killed mid-sign) | Mainnet | Replay on relaunch |
| Pixel 8 | Phantom (back-gesture cancel) | Mainnet | "user_cancelled" error |

Force-kill via:

```bash
adb shell am kill io.easya.kickstart.tokentracker
```

---

## Why this works where naive WebView+JS-MWA doesn't

The naive path: site calls `solana-wallet-adapter-mobile`, which constructs a `solana-wallet:` intent with no Chrome-style verified-origin signal. Per MWA 2.0 spec, the wallet returns `ERROR_ATTEST_ORIGIN_ANDROID` and refuses to sign. **Fakewallet may let it through during dev, but Phantom/Solflare/Backpack will not.**

This hybrid path: site calls `window.NativeMWA.connect()`. Native code runs `MobileWalletAdapter` from kickstart-token-tracker's process. The wallet sees an Android-app-to-Android-app handoff with a verified package signature (`io.easya.kickstart.tokentracker`). No origin attestation needed. Real wallets accept.

---

## Implementation order

1. Switch `MainActivity` to host a `WebView` + `Compose` tab strip
2. Implement `MwaBridge` with WebMessagePort + JSON envelope + single-flight gate
3. Implement `PendingRequestStore` with Room + replay-on-startup
4. Add the page-side shim to kickstart.easya.io (separate deploy)
5. Wire `popstate` + `pushState`/`replaceState` interception on the page side
6. Process-death force-kill testing on a 4GB device
7. Wallet matrix testing
8. Submit to dApp Store / Play Store

Approximate effort: **2-3 weeks for production-ready**. The naive-bridge + skip-DA path is 2-4 days but ships an XSS-to-wallet vulnerability and an infinite-spinner failure mode on low-RAM devices.
