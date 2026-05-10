# Publishing Checklist — Solana Mobile dApp Store + Google Play

Two-track checklist for getting kickstart-token-tracker into users' hands.

The dApp Store path is more permissive (sideload-friendly, less review friction) and is the natural fit for the Solana Mobile Seeker audience. Google Play is broader-reach but has tighter content review for crypto/wallet apps.

---

## Solana Mobile dApp Store

### Prerequisites

- [ ] Solana wallet with a tiny amount of SOL on Devnet for fee payment during publishing
- [ ] APK signed with a release keystore (see [`signing.md`](signing.md))
- [ ] App icon at 512×512 PNG (foreground + background)
- [ ] At least 4 screenshots at 1080×1920 (or device-natural ratio)
- [ ] Short description (≤80 chars), full description (≤4000 chars)
- [ ] Privacy policy URL (required even if minimal)
- [ ] Build version tagged in git, matching APK `versionName`

### Tools

The dApp Store publishing tool is `dapp-store` CLI:

```bash
# One-time install
npm install -g @solana-mobile/dapp-store-cli

# Verify
dapp-store --version
```

### Manifest

Author `dapp-store/config.yaml` at repo root:

```yaml
publisher:
  address: <publisher pubkey>           # The keypair under which this app's mint lives
  name: "EasyA Kickstart"
  website: "https://kickstart.easya.io"
  email: "support@easya.io"

app:
  android_package: "io.easya.kickstart.tokentracker"
  name: "Kickstart Token Tracker"
  short_description: "Track Kickstart launchpad tokens on Solana Mobile"
  long_description: |
    Native Android companion for the Kickstart launchpad. Live Top-100
    leaderboard, configurable home-screen widgets, and one-tap wallet
    sign-in via the embedded Kickstart site. Built for Solana Mobile
    Seeker.
  urls:
    license_url: "https://github.com/clan-world/kickstart-token-tracker/blob/main/LICENSE"
    privacy_policy_url: "<TBD — kickstart team supplies>"
    sale_address: ""

release:
  address: <release pubkey>
  apk_url: "https://github.com/clan-world/kickstart-token-tracker/releases/download/vX.Y.Z/app-release.apk"
  catalog:
    - file: "app-release.apk"
      sha256: "<computed at build time>"
```

### Publishing flow

```bash
# 1. Build signed release APK (see signing.md)
./gradlew assembleRelease

# 2. Initialize publisher mint (one-time per publisher account)
dapp-store create publisher

# 3. Initialize app mint (one-time per app)
dapp-store create app

# 4. Initialize release mint (every release)
dapp-store create release

# 5. Submit for review
dapp-store publish submit --requestor-is-authorized
```

The dApp Store team reviews submissions on a rolling cadence (typically 1-3 business days). Reviewer feedback comes via email; iterate on the manifest + APK and resubmit.

### Common rejection reasons

- **APK debuggable** — set `android:debuggable="false"` (which is the default for `release` build type — don't override it)
- **No privacy policy URL** — mandatory even for apps that don't collect data; can be a one-page Notion or kickstart.easya.io/privacy
- **Mismatched applicationId** — the manifest's `android_package` must EXACTLY match the APK's `applicationId`. Triple-check spelling.
- **Insufficient screenshots** — minimum 4, must reflect actual app screens (no marketing-only renders)
- **Release notes missing** — every release ≥ first must have what-changed text

### After approval

The app appears in the Solana Mobile dApp Store on Seeker devices. Users can install it directly without enabling sideloading.

---

## Google Play Store

### Prerequisites

- [ ] Google Play Developer account ($25 one-time)
- [ ] APK signed with the **same keystore** you'll use for life of the app — Play Store enrollment ties your app's identity to that key
- [ ] Privacy policy URL (mandatory)
- [ ] Content rating questionnaire completed (likely Teen due to crypto)
- [ ] Target API level 35 (Play requires latest-but-one; check requirements at submission time)

### Crypto-specific gotchas

Google Play has explicit crypto policies. Get ahead of these:

- **Financial Services policy**: any app that touches crypto needs a "Financial Services" declaration in the Play Console. Tick it.
- **Wallet vs. token-tracking**: kickstart-token-tracker is a token-tracking app, not a wallet. The MWA bridge calls EXISTING wallets. Be explicit about this in the description and policy form to avoid the wallet review path.
- **Real-money gambling**: tokens with launch mechanics can trigger this flag. Ensure the description does NOT promise returns or characterize tokens as investments.
- **Minimum Functionality / WebView shell**: Play penalizes apps that are "just a webview". The native top-100 leaderboard, widgets, and tabs are real native functionality — surface them in the listing screenshots.

### Submission flow

1. Create app in Play Console, fill in all required metadata
2. Upload signed AAB (App Bundle, not APK — Play prefers it):
   ```bash
   ./gradlew bundleRelease
   # AAB lands at app/build/outputs/bundle/release/app-release.aab
   ```
3. Internal testing track first — invite 5-20 testers via email
4. Closed testing → open testing → production, in order
5. First production review: 3-7 business days

---

## Track-by-track checklist

| Item | dApp Store | Play Store |
|---|---|---|
| Signed release APK | ✓ | ✓ |
| App icon (512×512) | ✓ | ✓ |
| Screenshots (≥4) | ✓ | ✓ |
| Short description | ✓ | ✓ |
| Long description | ✓ | ✓ |
| Privacy policy URL | ✓ | ✓ |
| Content rating | — | ✓ |
| Financial Services declaration | — | ✓ |
| `dapp-store/config.yaml` | ✓ | — |
| AAB build | — | ✓ |
| Publisher pubkey funded with SOL | ✓ | — |
| Internal testing track set up | — | ✓ |

---

## Pre-release smoke test

Before tagging a release, run through:

1. Install signed APK on a clean device (uninstall first)
2. Confirm versionName + versionCode display correctly in app info
3. Open app → home tab loads kickstart.easya.io in CCT
4. Open app → Top 100 tab loads + scrolls smoothly
5. Configure a widget on home screen → it pulls live data
6. Tap wallet button on Kickstart site (in CCT) → wallet handoff works
7. Force-stop app → reopen → state restored correctly
8. Run `adb shell am kill <package>` while wallet is foregrounded → reopen → no crash, no infinite spinner

If any of these fail, fix before publishing.

---

## Versioning policy

- `versionCode` is monotonic, integer. **Never decrease it.** Play and dApp Store both reject downgrades.
- `versionName` is a string, semver-style: `MAJOR.MINOR.PATCH`. Bump in `app/build.gradle.kts` when tagging.
- Tag releases as `v<versionName>` so GH Releases line up with store versions.

```bash
# Bump for next release
sed -i 's/versionCode = 1/versionCode = 2/' app/build.gradle.kts
sed -i 's/versionName = "0.1.0"/versionName = "0.1.1"/' app/build.gradle.kts
git add app/build.gradle.kts
git commit -m "chore: bump to v0.1.1"
git tag v0.1.1
git push origin main v0.1.1
```

The release workflow takes over from there.
