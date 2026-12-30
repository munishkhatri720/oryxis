# Oryxis Mobile (unofficial)

An Android client for Oryxis vaults. The interface is Kotlin and Compose;
the vault, the crypto and SSH are the desktop's own Rust crates, reached
through `crates/oryxis-mobile` (UniFFI). Not an official Oryxis release.

**State:** hosts with groups, search, jump hosts, keys, identities and
snippets; a terminal with tabs, an extra key row, selection and pinch zoom;
shells that stay open in the background; unlock by fingerprint, face or phone PIN and
automatic locking; a dark and a light theme; an encrypted backup in a private GitHub repository, Google
Drive, OneDrive or Dropbox, with restore on a new phone and a recovery sheet; sync with other devices, over the
local network or a relay; encrypted `.oryxis` files. A file browser
(SFTP) with a transfer queue, folder downloads and
copying between hosts; local, remote and SOCKS port forwards. Remote desktops
over VNC and RDP, directly or through an SSH host.

## Install

Needs Android 10 or newer on an arm64 phone. From a release of this repository
whose name starts with *Oryxis Mobile*, take the `.apk` and the `.sha256` next
to it, and check one against the other with `sha256sum -c *.sha256`. Open the
APK on the phone; Android asks once whether the browser or file manager may
install apps.

Android updates an app only with one signed by the same key. A debug build, or
an app that somebody else built, does not update to a release: the phone says
that the app was not installed, or that it conflicts with another package. To
change over:

1. In the app, *Back up now* and keep the recovery sheet, or export an
   encrypted `.oryxis` file and store it outside the app. Without either, the
   next step deletes the only copy of the vault.
2. Uninstall the app.
3. Install the release.
4. Restore the backup on the first screen, or create a vault and import the
   file.

App settings, the fingerprint unlock and paired devices have to be set up
again.

## Remote desktops

Fingers work as on a touchpad, or touch the desktop directly; *Gestures* in
the menu of an open one explains both. Most VNC servers do not encrypt, and the
app asks before it uses one: choose an SSH host to go through instead. What only
the desktop app can do: sound, shared folders, file transfer, H.264, a Remote
Desktop Gateway, and logins with Kerberos or Microsoft Entra ID.

## Backup and sync

The backup is the desktop's own cloud sync format, encrypted with a passphrase
only you have. There is one backup at a time. Besides it, the phone can sync
with your desktops directly.

**GitHub** takes a fine-grained token for one private repository, and keeps the
history: a mistake can be undone. A desktop can join the same folder.

**Google Drive, OneDrive and Dropbox** want every app to be registered. Oryxis
Mobile brings no registration, so you make your own, once, for free, and type
its ID into the app. A desktop can only join with a build that uses the same
registration, so sync desktops with the phone directly instead.

| | Google Drive | OneDrive | Dropbox |
|---|---|---|---|
| Where | [Google Cloud](https://console.cloud.google.com/auth/clients) | [Microsoft Entra](https://entra.microsoft.com/), App registrations | [App Console](https://www.dropbox.com/developers/apps) |
| Kind | Client of the type *Desktop app* | *Mobile and desktop applications*, with personal accounts | *Scoped access*, *App folder* |
| Redirect address | none | `http://localhost` | `http://localhost:53417/` |
| Permissions | turn on the Google Drive API | none to add | `files.metadata.read`, `files.content.read`, `files.content.write` |
| Type into the app | client ID and secret | Application (client) ID | App key |

- Google ends a sign-in after 7 days while the project's audience is in
  *Testing*. Tap *Publish app*. The app only asks for files it made itself,
  which needs no review by Google. If the button stays grey, add
  your own address as a test user, and expect to sign in again every week.
- Keep the recovery sheet. A backup is only found with the client ID it was
  made with, and the sheet has it.

Sync is the desktop's too. Turn on *Sync passwords across devices* on the
desktop **before** pairing: an item that both devices already have is not sent
again just because its password is now included. When a desktop release does
not have this repository's relay fixes yet, show the code on the desktop and
scan it with the phone, not the other way round: its engine loses some of the
answers to pairings and syncs it starts over a relay itself.

For the relay, see [SELF_HOSTING.md](../SELF_HOSTING.md). On Cloudflare's free
plan the Worker's waiting requests use far more KV operations than a day
allows (`signaling-worker/wrangler.jsonc.example` says how to turn that part
off), so it takes the paid plan, or the Docker image or binary on a server of
your own.

## Build

Needs JDK 17 or newer, Rust, and the Android SDK (`ANDROID_HOME`):

```bash
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;28.2.13676358"
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --locked
cd android && ./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. Add
`-Poryxis.abis=arm64-v8a` to build for phones only.

## Release

A release is signed with a key of your own. Make it once, on your computer and
outside the repository. `keytool` comes with the JDK and asks for a password:

```bash
keytool -genkeypair -keystore ~/oryxis-mobile.jks -alias oryxis \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Oryxis Mobile (unofficial)"
```

**Keep a copy of the file and its password in a safe place.** Without them, no
later release can update the app on anybody's phone.

The workflow `android-release.yml` reads them from the repository's Actions
secrets (*Settings > Secrets and variables > Actions*, or `gh`, which asks for
each value it is not given):

```bash
base64 < ~/oryxis-mobile.jks | gh secret set ANDROID_KEYSTORE_BASE64 -R <owner>/<repository>
gh secret set ANDROID_KEYSTORE_PASSWORD -R <owner>/<repository>
gh secret set ANDROID_KEY_ALIAS -R <owner>/<repository>     # oryxis
gh secret set ANDROID_KEY_PASSWORD -R <owner>/<repository>  # only if the key has a password of its own
```

`-R` matters in a fork: without it `gh` may pick the repository it was forked
from. To try the key, run *Release the Android app* by hand under *Actions*. It
leaves the signed APK as an artifact and publishes nothing.

To cut a release, raise `versionCode` and `versionName` in
`app/build.gradle.kts`, commit and push, then tag that commit with
`android-v` and the versionName:

```bash
git tag android-v0.6.1
git push origin android-v0.6.1
```

The workflow refuses a tag that does not match, and puts the APK and its
SHA-256 on a GitHub release. Its log shows the fingerprint of the certificate,
which is the one that `keytool -list -v -keystore ~/oryxis-mobile.jks` prints.

To sign on your computer instead, name the key in the environment, or in
`~/.gradle/gradle.properties`. Without it the release comes out unsigned:

```bash
export ORYXIS_KEYSTORE=~/oryxis-mobile.jks ORYXIS_KEY_ALIAS=oryxis
read -rs ORYXIS_KEYSTORE_PASSWORD && export ORYXIS_KEYSTORE_PASSWORD
./gradlew -Poryxis.abis=arm64-v8a assembleRelease
```

A key with a password of its own needs `ORYXIS_KEY_PASSWORD` too.

## Test

```bash
cargo test -p oryxis-mobile            # the engine, against a real sshd
./gradlew testDebugUnitTest            # the app, on this computer, against a real sshd
./gradlew connectedDebugAndroidTest    # the engine, on a device or emulator
./gradlew -Poryxis.testBuildType=release connectedReleaseAndroidTest  # the same, minified as a release
```

The local tests need real servers (`apt install openssh-server openssl
tigervnc-standalone-server xterm xrdp`) and leave pictures of the screens in
`app/build/screens/`.

Licensed under AGPL-3.0-or-later, like the rest of the repository.
