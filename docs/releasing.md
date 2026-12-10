# Releasing and updates

Releases are built and signed by GitHub Actions and published as GitHub releases. Installed
apps find them and offer the update; KingInstaller installs it.

## Cutting a release

**Actions › Release › Run workflow** (on `main`), or:

```sh
gh workflow run release.yml --ref main
```

The workflow (`.github/workflows/release.yml`):

1. takes the version from the commit count: `versionCode` *N*, `versionName` `0.N`, tag `v0.N`.
   It stops if that tag exists (commit something first);
2. writes the release key from the repository's secrets into `signing/`;
3. runs the unit tests (with the parity suite against Stremio's `server.js`) and `assembleRelease`;
4. checks `StremioAuto.apk`: it must be signed with the release key (its certificate's SHA-256 is
   pinned in the workflow as `SIGNER_SHA256`) and carry `versionCode` *N*;
5. publishes release `v0.N` with `StremioAuto.apk` and `version.json`, and marks it latest.

`version.json`:

```json
{"versionCode":17,"versionName":"0.17","size":21600000,"sha256":"…","apk":"StremioAuto.apk","notes":["…"]}
```

`notes` are the commit subjects since the previous release.

CI (`.github/workflows/ci.yml`) runs the same unit tests and a debug build on every push to
`main` and every pull request. The emulator E2E suite (`tools/check.sh`) stays local.

## How installed apps update

```mermaid
sequenceDiagram
  participant App as Stremio Auto (phone)
  participant GH as GitHub releases
  participant King as KingInstaller
  App->>GH: GET releases/latest/download/version.json (at most every 6 h)
  GH-->>App: versionCode, sha256, size
  Note over App: newer and not skipped → banner "Stremio Auto 0.N is available"
  App->>GH: Update: GET releases/download/v0.N/StremioAuto.apk
  Note over App: size and SHA-256 must match version.json
  App->>King: open the APK (FileProvider, read-only)
  King->>King: Install as king (installer = Play Store)
```

- The app never installs the update itself. A self-install would make Stremio Auto its own
  recorded installer, and Android Auto hides navigation apps the Play Store didn't install
  (`InstallCheck.kt`). KingInstaller's **Install as king** keeps `com.android.vending`.
- Without KingInstaller, or when the download fails, **Update** opens the release page instead.
- The banner's **X** skips that version. Code: `Updates.kt`; the banner is in `MainActivity.kt`.
- `version.json` is fetched as a plain release download, not through `api.github.com`, which
  allows only 60 requests an hour per IP address.

## Secrets

| Secret | What |
| --- | --- |
| `ANDROID_KEYSTORE_B64` | `signing/release.jks`, base64 |
| `ANDROID_KEYSTORE_PASSWORD` | its `storePassword` |
| `ANDROID_KEY_ALIAS` | its `keyAlias` |
| `ANDROID_KEY_PASSWORD` | its `keyPassword` |

Keep the keystore and its passwords backed up outside GitHub: if the key is lost, installed apps
can never be updated in place. A build without the key would be signed with the debug key; the
workflow's signer check refuses to publish it.

## Building a release locally

`./gradlew :app:assembleRelease` still works with `signing/keystore.properties` and
`signing/release.jks` (both gitignored), and writes `StremioAuto.apk`.

## Testing an update

An update can only be tested end to end with two releases that both have the updater:

1. Install the older release with KingInstaller (pick the APK with its **Select APK** button: a
   `file://` path from `adb` gives "There was a problem parsing the package").
2. Publish a newer release (`gh workflow run release.yml --ref main`).
3. Open the app: the banner offers the new version (the first check runs at once after an
   install). **Update** → the download → KingInstaller opens with it → **Install as king**.
4. Compare the install source before and after:

   ```sh
   adb shell dumpsys package io.github.stremioauto | grep -E "PackageName=|packageSource="
   ```

   An update through the banner should leave the same record as a manual KingInstaller install.
   Which installer that record names depends on KingInstaller's method on that phone (its
   classic method is recorded as the Play Store only on some phones; others need Shizuku or
   root). Android Auto shows the app only when it says `com.android.vending`, which the app's
   own install warning checks too.
