# Silly

A minimalist image manager that pulls from a mosaic of sources.

Offline-first timeline across your local camera roll and one chosen cloud
(Google Drive, MEGA, or OneDrive), with an optional NAS archive as an extra
source. Google Photos without the bloat.

See [DESIGN.md](DESIGN.md) for the full design and
[ARCHIVER-DESIGN.md](ARCHIVER-DESIGN.md) for the separate NAS archiver.

## Project layout

```
photohub/
├── gradle/libs.versions.toml   Version catalog (single source of truth for deps)
├── settings.gradle.kts         Module registry
├── shared/                     Kotlin Multiplatform shared module
│   └── src/
│       ├── commonMain/
│       │   ├── kotlin/dev/photohub/shared/
│       │   │   ├── model/      Domain types (RemoteMedia, SourceType, SyncState)
│       │   │   ├── source/     MediaSource abstraction (read + optional upload)
│       │   │   ├── data/       MediaRepository — the timeline's only data entry point
│       │   │   ├── platform/   expect declarations (DB driver, local source, scheduler)
│       │   │   ├── di/         Koin modules
│       │   │   └── ui/         Compose Multiplatform UI (App, TimelineScreen, MediaCell)
│       │   └── sqldelight/     SQL schema: Source, MediaItem, UploadQueue
│       ├── androidMain/        actual impls: AndroidSqliteDriver, WorkManager, MediaStore
│       ├── desktopMain/        actual impls: JDBC SQLite, scheduled executor, file walk
│       └── desktopTest/        Unit tests (run on JVM)
├── android/                    Android application module (sideload APK)
└── desktop/                    Desktop application module (.msi/.deb/.dmg)
```

## Architecture in one paragraph

Everything the UI shows comes from the local SQLite index via `MediaRepository` —
never directly from a source. That is what makes the timeline work offline. Each
source (local, Drive, MEGA, OneDrive, Takeout, NAS) implements `MediaSource` and
is only contacted when a sync or an on-demand fetch is requested. Exactly one
source can be the camera-upload target; new photos in `DCIM/Camera` are queued in
`UploadQueue` and uploaded by a WorkManager worker as a **copy** — the local file
is never deleted.

## Building

**This machine has no JDK or Android SDK.** Source authoring happens here; builds
run in Android Studio on Windows.

Requirements:
- JDK 21
- Android Studio (Otter or newer) with Android SDK 36
- Android Gradle Plugin 9.4 support

### Desktop

```bash
./gradlew :desktop:run                      # run the app
./gradlew :desktop:packageDistributionForCurrentOS   # build installer
```

### Android

```bash
./gradlew :android:assembleDebug            # debug APK
./gradlew :android:assembleRelease          # sideload APK (needs signing config)
```

Release (and debug, when present) builds are signed with the shared
`judchiuSpecter/signing` key, a private GitHub repo — clone it to `~/signing`
on each build station (`git clone https://github.com/judchiuSpecter/signing.git ~/signing`).
See the comment at the top of `android/build.gradle.kts` for how Gradle picks
it up, and the troubleshooting table below for what happens without it.

APK output: `android/build/outputs/apk/`

### Tests

```bash
./gradlew :shared:desktopTest
```

### If the first build fails

This scaffold was authored without a local JDK/Android SDK, so the first build in
Android Studio is the real verification step. The two most likely failure points,
with fixes:

**1. `com.android.kotlin.multiplatform.library` plugin not found / incompatible**

`shared/build.gradle.kts` uses AGP 9's new KMP Android target. If your AGP is
older than 9.0, switch to the classic form:

```kotlin
// shared/build.gradle.kts
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.library")          // instead of androidKotlinMultiplatformLibrary
    // ...
}

kotlin {
    androidTarget()                    // instead of the androidLibrary { } block
    jvm("desktop")
}

android {                              // separate top-level block
    namespace = "dev.photohub.shared"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
}
```
You will also need an `androidLibrary` alias in `libs.versions.toml`:
`androidLibrary = { id = "com.android.library", version.ref = "agp" }`

**2. Dependency versions have moved on**

Everything is pinned in `gradle/libs.versions.toml`. If a version is not
resolvable, bump it there — nothing else references versions directly. The
pinned set assumes Kotlin 2.4.x, Compose Multiplatform 1.12.x, AGP 9.4.

**3. Android shows an empty timeline (`DatabaseUtils: Invalid token LIMIT`)**

Already fixed, but worth knowing. MediaStore validates the `sortOrder` string
against a strict SQL grammar on Android 8.1+, so it must be plain column names:
no `COALESCE(...)`, and no trailing `LIMIT`/`OFFSET`. Paging has to go through
`ContentResolver.QUERY_ARG_LIMIT`/`QUERY_ARG_OFFSET` in a `Bundle` instead —
see `queryPaged` in `MediaStoreSource.kt`.

The failure is easy to miss: the query throws per page, `MediaIndexer` reports
a failed `Result`, and the UI just looks like a library with no photos. Check
`adb logcat -d | grep DatabaseUtils`.

**4. SQLDelight generated code missing**

`MediaItem`, `Source`, `PhotoHubDatabase` etc. are generated from the `.sq` files.
Run `./gradlew :shared:generateCommonMainPhotoHubDatabaseInterface` once, or just
build — IDE red squiggles before the first build are expected.

## Connecting Google Drive

**Android needs no setup.** The APK already bundles an Android OAuth client
id registered against this app's package name (`dev.photohub.android`) and
the shared release signing key (see the comment at the top of
`android/build.gradle.kts`) — tap **Connect** under Google Drive and it goes
straight to Google's sign-in picker. This only breaks if the APK is signed
with a *different* key than the one registered for that client (for example
a fresh auto-generated debug keystore on a machine that has no
`~/signing/`), in which case Google rejects the sign-in with a
certificate/fingerprint error; see `android/build.gradle.kts` and the
troubleshooting table below to fix that, not this section.

**Desktop still needs its own client**, because a Desktop app OAuth client
carries a `client_secret` and has no signing certificate for Google to check
— bundling one here would hand out a shared credential to every clone of
this repo. The client ID **is not compiled in** for desktop; supply your own:

1. In the [Google Cloud console](https://console.cloud.google.com/), create a
   project and enable the **Google Drive API**.
2. Open **Google Auth Platform** in the left nav — a top-level section, *not*
   under "APIs & Services" any more. (The old single "OAuth consent screen" page
   is now split across its Branding / Audience / Data access / Clients tabs. On
   a fresh project you get a **GET STARTED** button instead of the tabs; fill in
   app name, support email, **External**, and a contact email.)
3. Under *Google Auth Platform → Audience*
   ([link](https://console.cloud.google.com/auth/audience)), leave the
   publishing status as **Testing** and add your own Google account under **Test
   users**. Sign-in fails until you do. (A personal account cannot use
   *Internal* — that needs Workspace.)
4. Under *Google Auth Platform → Clients*
   ([link](https://console.cloud.google.com/auth/clients)) — formerly *APIs &
   Services → Credentials* — create a **Desktop app** OAuth client id. (An
   **Android** client already exists for this app; you do not need to create
   one unless you are forking the project under a different package name or
   signing key — see "Forking / self-hosting the Android client" below.) Its
   redirect is `http://127.0.0.1:<ephemeral port>`; using an Android client id
   here instead fails with `Error 400: invalid_request` *before* the consent
   screen even appears, because an Android client rejects loopback redirects.
5. Write the **Desktop app** client ID where PhotoHub looks for it. Note the
   flat `clientId` key — this is *not* the file Google gives you to download, so
   copy the id across rather than saving Google's JSON as-is:

```jsonc
// Linux:   ~/.local/share/PhotoHub/google-oauth.json
// Windows: %APPDATA%\PhotoHub\google-oauth.json
// macOS:   ~/Library/Application Support/PhotoHub/google-oauth.json
{ "clientId": "123456789-abcdef.apps.googleusercontent.com" }
```

   Keep Google's downloaded `client_secret_*.json` **outside** the repo — the
   filename alone trips GitHub's secret scanning.

Or export `PHOTOHUB_GOOGLE_CLIENT_ID` for a one-off run.

Notes on the choices here:

- **Scope is `drive.file` only.** PhotoHub can see just the files it created
  itself, which is all the `PhotoHub/YYYY/MM/` upload design needs, and it keeps
  the project clear of Google's restricted-scope review.
- **PKCE, no client secret.** Installed apps cannot keep a secret, so the flow
  uses PKCE (RFC 7636) and a loopback redirect on desktop / a reverse-DNS
  custom scheme on Android.
- **Tokens are never stored in the database.** They go to
  EncryptedSharedPreferences (Android, hardware keystore) or an AES-GCM file
  (desktop). `Source.configJson` stays non-secret.
- **In Testing mode Google expires refresh tokens after 7 days**, so you will
  re-link weekly until the consent screen is published.

### Forking / self-hosting the Android client

The bundled Android client id (`Platform.android.kt`'s
`bundledGoogleClientId`) only works for a build signed with the key its
fingerprint is registered under — see the signing comment at the top of
`android/build.gradle.kts`. Forking the project,
renaming the package, or signing with your own key means Google no longer
recognizes the build, and Drive sign-in fails with a certificate/fingerprint
error at the consent screen. To register your own Android client:

1. Under *Google Auth Platform → Clients*, create an **Android** client. It
   needs the package name (`dev.photohub.android`, or your fork's) and your
   signing key's SHA-1 fingerprint:

   ```bash
   keytool -list -v -storepass android -alias androiddebugkey \
     -keystore ~/.android/debug.keystore
   ```

   (`$XDG_CONFIG_HOME/.android/debug.keystore` instead, if that env var is
   set. To read the fingerprint off a built APK directly: `apksigner verify
   --print-certs android-debug.apk`. The debug keystore regenerates with a
   new SHA-1 if deleted, which then needs updating in the console too.)
2. Open the new client and, under **Advanced Settings**, enable **"Enable
   custom URI scheme"** and save — Google disables this by default, and
   without it every sign-in attempt fails with *"Access blocked … Custom URI
   scheme is not enabled for your Android client"*. Changes take a few
   minutes to propagate.
3. Replace `bundledGoogleClientId` in `Platform.android.kt` with the new
   client id, and update the matching scheme in both
   `AndroidRedirectCapture.redirectUriFor()`'s expectations and the
   custom-scheme `intent-filter` in `AndroidManifest.xml` — a manifest cannot
   read runtime configuration, so this one has to be literal and kept in
   sync by hand.

### Sign-in troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `Error 400: invalid_request` on desktop, no consent screen | A **Desktop app** client is required; an Android client rejects the `http://127.0.0.1:<port>` loopback redirect | Create a Desktop app client and put *its* id in `google-oauth.json` |
| Consent succeeds, then "could not exchange the code" (desktop) | Desktop clients must send `client_secret` on token exchange **even with PKCE** | Add `"clientSecret"` to `google-oauth.json` |
| **Access blocked** → certificate/fingerprint error, or *"Custom URI scheme is not enabled for your Android client"* (Android) | The APK is signed with a different key than the one registered for the bundled client — e.g. a machine with no `~/signing/`, so the build fell back to an auto-generated debug keystore | Provision `~/signing/` (see `android/build.gradle.kts`), or register your own client against your key (see "Forking" above) |
| Browser opens, app waits forever (Android) | Missing redirect `intent-filter`, or the activity is not `singleTop` | Both are in `AndroidManifest.xml`; the scheme must match the Android client id |

## Connecting MEGA

Open **Sources → + Add source → MEGA** and enter the account email, password and
(optionally) the 2FA code. MEGA has no OAuth, so PhotoHub stores only the opaque
session key returned by `dumpSession()` in the encrypted credential store — the
password is never persisted. Disconnecting clears that session and disables the
source but keeps every indexed photo in the timeline; nothing is removed from
MEGA.

Several MEGA accounts can be connected at once. Each gets its own source id
(`mega_<8 hex>`), session namespace and client graph. One cloud at a time is the
camera-upload target; use **Use for uploads** on a source card to switch.

MEGA's SDK has no server-side thumbnails. PhotoHub downloads and renders a
small JPEG into the app cache on the first refresh (120 items per pass, newest
first), skipping videos over 50 MB. An account-wide storage figure is fetched
only when the Sources screen opens. HEIC/HEIF files are indexed, but desktop
thumbnail generation needs an ImageIO HEIF plugin to display them.

## Photo archival flow

iPhone → iCloud Photos and Android → Google Photos are the capture lanes.
Silly drives the rest: LOCAL sources upload/Move to MEGA
(`PhotoHub/YYYY/MM/`, capture dates kept in `photohub-dates.json` because
MEGA timestamps are immutable). The Android lane is MediaStore-direct —
Silly uploads the device's LOCAL source and never reads Google Photos
(it stays a parallel phone backup; the Drive source is not Photos either).
Gate 1 frees the phone clouds only after the MEGA copy verifies (manual
today — Silly has no iCloud/Google Photos connector; see the checklist
card in Sources), and Gate 2 moves MEGA →
QNAP NAS (explicit Move, or Sources → "Archive old photos to NAS" for bulk
cutoff runs), deleting the MEGA copy after SHA-256 verification. NAS deletes
go to `.silly-trash/` under the share root rather than being removed.
Full description: [ARCHIVER-DESIGN.md](ARCHIVER-DESIGN.md).

**Diagram (sketchy):** [`docs/photos-archival.excalidraw`](docs/photos-archival.excalidraw)
— drag it into [excalidraw.com](https://excalidraw.com) to view/edit, or use
the share link https://excalidraw.com/#json=qBEEVQsqwXBa-k9xH5X5l,6g3uKAdbRXpwdtZDCn-dGw.
Regenerate it with `python3 docs/build_photos_archival.py`.

## Milestone status

| Milestone | Scope | Status |
|---|---|---|
| **M1** | KMP scaffold, SQLDelight schema, `expect`/`actual` stubs, both apps compile with empty timeline | **done — verified on device** |
| **M2** | Local source: MediaStore (Android) + directory walk (desktop), date-grouped grid, thumbnails | **done — 1,212 items indexed on a Galaxy S21+, 22 on desktop** |
| **M3** | Google Drive source + camera-upload pipeline | **desktop verified end-to-end: real sign-in, upload, and index against a live Drive account. Phone sign-in pending a console toggle** |
| **M4** | MEGA source + multi-instance sources | **done — login, list, upload target, quota verified on a live account (916 items indexed on S21)** |
| **M5** | OneDrive source | not started |
| **M6** | Takeout import, NAS archive source, installers, polish | **NAS source + bulk archiver done** (File Station listing, SFTP writes, ~96k archive); Takeout import still planned |

## MEGA decision

The original choice was "write the MEGA protocol client by hand" vs. "shell out
to rclone on desktop only". A third option turned out to exist and win outright:
[`kmp-mega`](https://github.com/acarlsen/kmp-mega) (`dev.carlsen.mega:mega`,
MIT) — a Kotlin Multiplatform reimplementation of `go-mega`.

Verified by actually adding it to this project, not from the README:

- **Resolves and compiles** against our exact Kotlin 2.4.21 / AGP 9.4.0 toolchain.
- **Both targets build**: `:shared:compileKotlinDesktop` and
  `:android:assembleDebug` succeeded, and `dev.carlsen.mega.*` classes were
  confirmed present in the APK's dex.
- **No dependency conflicts.** It pulls Ktor, coroutines, kotlinx-serialization
  and okio — all libraries PhotoHub already uses, so they dedupe. The debug APK
  went *down* slightly (17.57 → 17.25 MB); the genuinely new weight is the
  crypto stack (`cryptography-provider-jdk`, `bignum`), ~700 KB.
- **Covers the whole feature set PhotoHub needs**: login (incl. 2FA), quota,
  list, download, upload, `createDir`, move/rename/delete.
- **`dumpSession()` / `fastLogin()` means no stored password.** This was the
  deciding detail: PhotoHub persists an opaque session token in the encrypted
  credential store rather than the user's MEGA password. MEGA has no OAuth, so
  the alternative would have been keeping a reusable password on disk.

Why not the alternatives:

- **Hand-rolled client** — MEGA's protocol is end-to-end encrypted, so this
  means implementing its key derivation and AES/CCM file encryption correctly.
  Getting it subtly wrong corrupts uploads in ways only visible much later.
- **rclone subprocess** — desktop-only by nature, and the phone is the daily
  driver, so camera upload (the point of M1/M3) could never target MEGA.

Risks accepted, with mitigation:

- **Beta, 7 stars, one maintainer.** Active (releases through Nov 2025, commits
  into Oct 2026) but not something to depend on blindly. MEGA sits behind the
  existing `MediaSource` + `UploadTarget` interfaces, so it is swappable — the
  upload queue, dedupe, retry and foldering logic are already source-agnostic
  and shared with Drive.
- Shared folders and setting a remote modified time are unimplemented upstream.
  Neither is needed: PhotoHub uploads to its own `PhotoHub/YYYY/MM/` tree and
  keeps capture time in its own database.
- The README advertises `1.0.0-beta09` but Maven Central only has **beta08**;
  pin beta08.

**Update:** `kmp-mega` is now **vendored**, not pulled as a binary dependency.
Real-account testing hit an upstream bug: MEGA's `us0` prelogin reply omits the
`s` salt for version-1 accounts, but the SDK's `PreloginResp` declared `salt`
non-null, so login failed before credentials were even checked — `field 's' is
required for type with serial name 'dev.carlsen.mega.dto.PreloginResp' but it
was missing`. No newer release fixes it (checked main and all tags through
beta08). The `1.0.0-beta08` source (MIT) was copied into
`shared/src/commonMain/kotlin/dev/carlsen/mega/` with `salt` made nullable and
the version-2-only check it guards left unchanged; see
`THIRD_PARTY_NOTICES.md` for the license text. Its transitive dependencies
(`kotlinx-io-core`, `ktor-client-logging`, `cryptography-core` +
`cryptography-provider-jdk`, `bignum`, `stately-concurrency`) were added to
`shared/build.gradle.kts` directly.

## Open decisions

- ~~**MEGA implementation**~~ — **decided: vendor the `kmp-mega` source**
  (MIT, patched for a prelogin bug). See "MEGA decision" below.
- **Drive OAuth scope:** `drive.file` (only PhotoHub's own uploads — matches the
  dedicated `PhotoHub/YYYY/MM/` folder plan) vs. full `drive`.
