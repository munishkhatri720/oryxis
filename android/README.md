# Oryxis Mobile (unofficial)

An Android client for Oryxis vaults. The interface is Kotlin and Compose;
the vault, the crypto and SSH are the desktop's own Rust crates, reached
through `crates/oryxis-mobile` (UniFFI). Not an official Oryxis release.

**State:** hosts with groups, search, jump hosts, keys, identities and
snippets; a terminal with tabs, an extra key row, selection and pinch zoom;
shells that stay open in the background; fingerprint or face unlock and
automatic locking; an encrypted backup in a private GitHub repository, Google
Drive, OneDrive or Dropbox, with restore on a new phone and a recovery sheet; sync with other devices, over the
local network or a relay; encrypted `.oryxis` files. A file browser
(SFTP) with a transfer queue, folder downloads and
copying between hosts; local, remote and SOCKS port forwards.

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

## Test

```bash
cargo test -p oryxis-mobile            # the engine, against a real sshd
./gradlew testDebugUnitTest            # the app, on this computer, against a real sshd
./gradlew connectedDebugAndroidTest    # the engine, on a device or emulator
```

The local tests need `sshd` (`apt install openssh-server`) and leave pictures
of the screens in `app/build/screens/`.

Licensed under AGPL-3.0-or-later, like the rest of the repository.
