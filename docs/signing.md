# APK Signing — What's Needed and Why

The v0.1.0 release builds an **unsigned debug APK** because we don't yet hold a release keystore. This doc explains:

1. What "unsigned" means in practice
2. What you need to ship a signed release
3. How to generate + safeguard the keystore
4. How to wire it into CI without leaking the key

---

## What unsigned means

Android requires every APK to be signed before it can be installed. There's no such thing as a "totally unsigned" APK that runs on a real device.

What we ship as v0.1.0 is a **debug-signed APK** — signed with a per-machine debug keystore that Android Studio auto-generates. It installs fine on a device for testing, but:

- **Cannot be published to Play Store or Solana dApp Store.** Both reject debug-signed APKs.
- **Cannot be sideloaded as an "official" build.** A user installing the debug APK gets the standard "Install from unknown sources" warning, plus the install fails entirely if a release-signed version is already installed.
- **Different developers/CI machines produce APKs that won't install over each other.** Debug keystores are unique per machine, so a CI-built APK can't replace your locally-built APK on the same device — Android sees them as different apps cryptographically.

Useful for: side-channel testing, sharing a build with a friend who'll wipe-install it, internal demos.

Not useful for: publishing.

---

## What you need to ship signed

### A release keystore

A `.jks` (Java KeyStore) file that holds the cryptographic key Google/dApp Store uses to verify your app's identity across releases.

Critical properties:

- **Persistent**: same keystore signs every release of the app, forever. Lose it and you cannot ship updates — you'd have to publish a new app under a different applicationId.
- **Secret**: anyone with the keystore + passwords can sign updates impersonating your app.
- **Password-protected**: two passwords — one for the keystore, one for the key inside it. Store both in a password manager.

### Recommended approach: a stable release keystore

```bash
# Generate once. Use a strong password (1Password, Bitwarden — store both passwords).
keytool -genkey -v \
  -keystore kickstart-release.jks \
  -keyalg RSA \
  -keysize 4096 \
  -validity 10000 \
  -alias kickstart-token-tracker
```

It'll prompt for:
- Keystore password (≥6 chars, ideally 20+)
- Distinguished name fields (Common Name, Org, City, State, Country) — these go in the cert that users implicitly accept on install. Use real values that won't embarrass the publisher.
- Key alias password (can be the same as the keystore password)

Output: `kickstart-release.jks`. Back it up to **at least three locations**:

1. Encrypted vault (1Password attachments, Bitwarden secure files)
2. Encrypted USB key in a safe
3. The CI secret store (GitHub Actions secrets, see below)

If you lose all three, you cannot ship updates. Treat it like a master key.

### Google Play App Signing (recommended for Play Store)

Play offers an alternative model where Google holds the actual signing key, and you upload using a separate "upload key" that Google re-signs with the real key.

Benefits:
- If you lose the upload key, Google can issue a new one — you don't lose the app
- Upload key can be rotated independently of the app's identity
- Smaller keystore footprint in CI (only the upload key)

Trade-off: you trust Google with the master key. Most teams accept this trade-off for the recovery story.

To opt in, check "Use Google Play App Signing" during first upload to Play Console. **Cannot be undone** for that app's lifetime.

dApp Store has no equivalent — you hold the keystore yourself.

---

## Wiring CI for signed releases

The release workflow is at `.github/workflows/release.yml`. Out of the box it builds **unsigned**. To enable signed builds, add four GitHub secrets and the workflow auto-flips to signed mode.

### GitHub secrets to set

In repo Settings → Secrets and variables → Actions → New repository secret:

| Secret name | Value | Notes |
|---|---|---|
| `RELEASE_KEYSTORE_BASE64` | base64-encoded contents of `kickstart-release.jks` | `base64 -w0 kickstart-release.jks` |
| `RELEASE_KEYSTORE_PASSWORD` | keystore password | Plain string |
| `RELEASE_KEY_ALIAS` | `kickstart-token-tracker` | The alias used in `keytool -genkey` |
| `RELEASE_KEY_PASSWORD` | key password | Same as keystore password if you used the default |

### How the workflow detects them

```yaml
- name: Decode keystore
  if: ${{ env.RELEASE_KEYSTORE_BASE64 != '' }}
  env:
    RELEASE_KEYSTORE_BASE64: ${{ secrets.RELEASE_KEYSTORE_BASE64 }}
  run: |
    echo "$RELEASE_KEYSTORE_BASE64" | base64 -d > "$RUNNER_TEMP/kickstart-release.jks"
    echo "RELEASE_KEYSTORE_PATH=$RUNNER_TEMP/kickstart-release.jks" >> "$GITHUB_ENV"
```

When the secret is missing, the decode step skips, `RELEASE_KEYSTORE_PATH` stays unset, and `app/build.gradle.kts` falls back to debug-signed:

```kotlin
val hasStableSigning = releaseKeystorePath != null &&
  !releaseKeystorePassword.isNullOrBlank() &&
  !releaseKeyAlias.isNullOrBlank() &&
  !releaseKeyPassword.isNullOrBlank()
```

When all four secrets are present, `hasStableSigning` is true and Gradle uses the release keystore.

### Verifying the produced APK is signed

```bash
$ANDROID_HOME/build-tools/35.0.0/apksigner verify --print-certs app-release.apk
```

Output should show your DN fields and SHA-256 fingerprint. **Save that fingerprint** — Play Console will display it post-upload, and dApp Store binds it to the publisher pubkey.

---

## Benefits of signing — concrete list

| Benefit | Unsigned (debug) | Signed (release) |
|---|---|---|
| Installable on any Android device | ✓ | ✓ |
| Publishable to Play Store | ✗ | ✓ |
| Publishable to Solana dApp Store | ✗ | ✓ |
| Survives factory reset → restore (Google Backup respects sig) | ✗ | ✓ |
| Stable identity across builds (CI A == CI B == local) | ✗ | ✓ |
| Auto-update from Play Store | ✗ | ✓ |
| User trust (no "from unknown sources" friction) | ✗ | ✓ |
| ProGuard/R8 obfuscation matches across releases | partial | ✓ |
| Crash reports (Firebase Crashlytics, Sentry) cluster by version | partial | ✓ |

The "publishability" rows are the operational reason to sign. Everything else is downstream of that.

---

## When NOT to sign yet

While iterating on UI/native code without publishing, debug-signed is faster:

- No keystore loading on every build (~2-3s saved per build)
- No CI secrets needed
- Faster install (no full re-verification)

Switch to signed for release branches only. The workflow handles this automatically — push a `v*` tag and you get a release build; merge to main and you get a debug build.

---

## What if you've already shipped unsigned and want to switch?

Two options:

1. **Burn the unsigned identity.** Bump `applicationId` to a new value (e.g. add a `.v2` suffix), publish as a new app. Users on the old debug version uninstall + reinstall. Works for a small testing audience.

2. **Don't.** If unsigned has been on real users' devices, you cannot upgrade them to signed without uninstall+reinstall. The signed APK has a different cert, Android refuses to install it over the existing one. Plan to ship signed BEFORE any user installs.

For kickstart-token-tracker at v0.1.0: nobody has installed yet, so option 2 is fine. The first version any external user installs should be signed.
