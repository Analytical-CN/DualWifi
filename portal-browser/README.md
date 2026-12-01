# DualWiFi Portal Browser

Standalone captive-portal Activity for the dual-WiFi module, **0.9 MB**. It renders with the
**system WebView** — the device's own Chromium (WebView 137.0.7151.115 on Android 16 here) — not
with a bundled engine, and not by handing the URL to a browser App.

## Why the system WebView

The page has to be loaded *through* the secondary Wi-Fi. GeckoView was the first choice because it
gives complete control of the network stack, but that meant shipping `libxul.so`: 148 MB, and a
195 MB module ZIP for one login screen.

Measured on TB322FC (arm64):

| | GeckoView (v1) | system WebView (v2) |
|---|---|---|
| APK | 195 MB | 0.88 MB |
| module ZIP | 195 MB | ~0.9 MB |
| native libs | 174 MB | none |

The binding is the same call: `ConnectivityManager.bindProcessToNetwork(network)` **before** the
WebView is created. WebView's requests are issued by the host process's network stack — the
sandboxed renderer has no socket permission — so process-level binding covers them. Measured with
interface counters, loading `https://myip.ipip.net/`:

| handle passed | wlan1 tx | wlan0 tx |
|---|---|---|
| secondary | **5,263 B** | 4,882 B (background) |
| primary | 84 B (noise) | **25,581 B** |

Idle baseline on the same device: wlan1 = 0 B / 5 s. So the page traffic lands on the bound link and
nowhere else.

The old GeckoView build also shipped as an uncompressed-everything APK (`extractNativeLibs=false`
kept the 154 MB `libxul.so` stored). Even keeping GeckoView, that would have been ~93 MB, not 195.
But 93 MB is still the wrong order of magnitude for a captive portal — hence the engine swap.

## Vault

Same design, shorter path. `VaultStore` (AES-GCM, key derived from `ANDROID_ID`, app-private
`portal_vault.bin`) is unchanged. The page-side script is `assets/vault.js`, injected with
`evaluateJavascript` on every `onPageFinished`; it talks to the host through
`addJavascriptInterface` (`CFPortalVault.pull/save/filled`) instead of a WebExtension
`sendNativeMessage` bridge. The host used for lookup is always taken from `webView.getUrl()`,
never from the page. Nothing is sent anywhere and the form is never submitted on the user's behalf.
The "账号" button in the title bar lists saved hosts and can forget them one by one.

Limitation of the swap: the script runs only in the main frame, so a portal that puts its login form
inside a cross-origin iframe cannot be refilled. (The WebExtension version injected into all frames.)
No portal tested here does that.

## Behaviour

- Action `dualwifi.portal.OPEN`, component `dualwifi.portal/.PortalActivity`, long extra
  `networkHandle`, string extra `probeUrl`.
- Binds the process to that `Network`, probes the HTTP captive endpoint without following
  redirects, and opens only an HTTPS redirect with normal certificate validation.
- Non-http(s) schemes are blocked; the page can never leave the bound network.
- `file://` and content access disabled, no multiple windows, no system form autofill (vault only).
- When the requested network is lost the page is torn down and the process binding is kept until
  teardown, so stale sockets cannot fall back to default Wi-Fi.
- A second open for the same handle leaves the page unchanged; a different handle is rejected.

## Build

```sh
./build.sh
```

Delegates to Gradle `assembleDebug`; output is `build/outputs/apk/debug/dualwifi-portal-debug.apk`.
No device installation/deployment is performed.
