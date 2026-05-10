# Kickstart Token Tracker

Native Android companion app for [EasyA Kickstart](https://kickstart.easya.io/).

The app embeds the Kickstart token site, adds a native top-100 leaderboard, and provides configurable home-screen widgets that pull live price/sparkline data for any cached Kickstart token.

Built originally inside the [Clan World v4](https://github.com/clan-world/clan-world-game) hackathon stack, extracted here as a standalone, MIT-licensed companion app for the Kickstart team to take forward.

---

## Status

- **Current**: Chrome Custom Tabs handle the wallet flow. CCT works on every device, satisfies MWA origin attestation, but takes the user out of the app shell during sign/transact.
- **Next**: hybrid WebView + native MWA bridge — see [`docs/wallet-bridge.md`](docs/wallet-bridge.md). The full architecture, every DA-found pitfall, and the WebMessagePort + native-persistence design that fixes them.

---

## Quick start

```bash
# 1. Provide build-time env vars (see "Build configuration" below)
export KICKSTART_HOME_URL="https://kickstart.easya.io"
export CLANWORLD_CONVEX_URL="https://valuable-kudu-985.convex.cloud"

# 2. Build a debug APK
./gradlew assembleDebug

# 3. APK lands at app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/debug/app-debug.apk
```

---

## Build configuration

Two values must be supplied at build time. Either as env vars (CI) or as Gradle properties in `~/.gradle/gradle.properties` (local dev):

| Setting | Env var | Gradle property | Notes |
|---|---|---|---|
| Kickstart site URL | `KICKSTART_HOME_URL` | `kickstartHomeUrl` | The site the app loads in CCT/WebView |
| Convex backend URL | `CLANWORLD_CONVEX_URL` | `clanworldConvexUrl` | Used by the leaderboard + widget price feed |

Build fails loudly if either is unset — there is **no hardcoded fallback** because past releases silently shipped dev URLs that way.

Add to `~/.gradle/gradle.properties` for local dev:

```properties
kickstartHomeUrl=https://kickstart.easya.io
clanworldConvexUrl=https://valuable-kudu-985.convex.cloud
```

---

## Project layout

```
kickstart-token-tracker/
├── app/                       # Android application module (Compose + AppWidget)
│   ├── build.gradle.kts       # versionCode, applicationId, namespace, deps
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/io/easya/kickstart/        # Kotlin sources (namespace stays io.easya.kickstart)
│       └── res/                             # icons, drawables, layouts, strings
├── gradle/                    # Gradle wrapper distribution config
├── gradlew, gradlew.bat       # Wrapper entry points
├── settings.gradle.kts        # Single-module project
├── package.json               # npm wrapper for `pnpm android` convenience scripts
├── scripts/                   # APK install/release helpers
├── docs/                      # Architecture + publishing references
│   ├── wallet-bridge.md       # Hybrid WebView+MWA bridge (next major version)
│   ├── publishing.md          # Solana Mobile dApp Store publishing checklist
│   └── signing.md             # APK signing — what's needed and why
└── .github/workflows/release.yml  # Build APK on tag, attach to GH Release
```

---

## Android identifiers

| Field | Value | Notes |
|---|---|---|
| `applicationId` | `io.easya.kickstart.tokentracker` | Unique Play Store / dApp Store identity |
| `namespace` | `io.easya.kickstart` | Kotlin package — kept short to avoid 80-file rename refactor |

`applicationId` and `namespace` are independent in modern Android Gradle Plugin (8+). The store sees `io.easya.kickstart.tokentracker`; the source tree stays at `io.easya.kickstart`.

---

## Releasing

Push a tag matching `v*.*.*` to GitHub:

```bash
git tag v0.1.0
git push origin v0.1.0
```

The release workflow (`.github/workflows/release.yml`) builds an unsigned debug APK and attaches it to the auto-created GitHub Release. **Unsigned APKs cannot be published to Play Store or Solana dApp Store** — see [`docs/signing.md`](docs/signing.md) for the signing path.

---

## Wallet integration

Today: Chrome Custom Tabs. Works everywhere, opaque to users (sign/transact requires leaving the app shell).

Next: hybrid WebView with native MWA bridge — keeps users in the app shell, satisfies real wallets (Phantom/Solflare/Backpack) via package-name attestation. Full design at [`docs/wallet-bridge.md`](docs/wallet-bridge.md), including the security model, native-persistence-across-process-death pattern, and JSON-safe `WebMessagePort`-based bridge.

---

## License

MIT — see [`LICENSE`](LICENSE).

The kickstart-token-tracker code is offered to the EasyA Kickstart team as a goodwill contribution. Take it, fork it, ship it.

---

## Origin

Originally developed inside the Clan World v4 hackathon monorepo at `apps/kickstart-mobile`. Extracted via `git subtree split` so all 18 prior commits — themed builds, CI hardening, security audits, UX iterations — are preserved here.
