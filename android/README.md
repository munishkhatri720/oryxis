# Oryxis for Android

An Android client for Oryxis vaults. The interface is Kotlin and Compose;
the vault, the crypto and SSH are the desktop's own Rust crates, reached
through `crates/oryxis-mobile` (UniFFI). Not an official Oryxis release.
[What changed](CHANGELOG.md)

<p>
  <img src="screenshots/hosts.png" width="200" alt="The list of hosts, in groups, with the logos of their systems">
  <img src="screenshots/containers.png" width="200" alt="The containers of a server, by project">
  <img src="screenshots/storage.png" width="200" alt="The buckets of an object storage">
  <img src="screenshots/locked.png" width="200" alt="The locked app, with one button to unlock">
</p>

**State:** hosts with groups, search, jump hosts, keys, identities and
snippets; a terminal with tabs, an extra key row, selection and pinch zoom;
shells that stay open in the background; no password of its own: it opens with the
fingerprint, face or PIN of the phone, and locks by itself; a dark and a light theme; an encrypted backup in a private GitHub repository, Google
Drive, OneDrive or Dropbox, with restore on a new phone and a recovery sheet; sync with other devices, over the
local network or a relay; encrypted `.oryxis` files. A file browser
(SFTP) with a transfer queue, folder downloads and
copying between hosts; local, remote and SOCKS port forwards. Shells over SSH,
Mosh or Telnet; remote desktops over VNC and RDP, directly or through an SSH
host; live numbers of a server; its Docker or Podman containers, with live
logs that can be filtered; per-host startup command, variables, agent
forwarding and proxy; the desktop's terminal themes; snippets with variables,
on several shells at once; hosts from an `~/.ssh/config` or a tailnet; the
buckets and files of your S3 object storage; a service of a server shared for a
while through `cloudflared`. Open connections and
copies show around the camera, on phones that do that.

## Install

Needs Android 10 or newer on an arm64 phone. From a release of this repository
whose name starts with *Oryxis for Android*, take the `.apk` and the `.sha256` next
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

App settings and paired devices have to be set up again.

## The lock

The app has no password. A new vault gets a random secret of 256 bits, which a
key in the phone's secure hardware seals: it opens only after a fingerprint, a
face that the phone counts as secure, or the phone's PIN, pattern or password.
So the phone needs a screen lock, and whoever can unlock the phone can open the
app.

**Set up the backup.** Only this phone can open its vault. When the phone is
lost, broken or reset, or its screen lock is removed, the vault is gone for
good, and only a backup brings it back. The app says so when a vault is made
and once a week for as long as there is no backup. The passphrase of the backup
stays, since another phone does not have this phone's key.

A vault from before version 0.10 keeps its password as a way out. Where the
screen lock did not open it yet, the app asks for that password one last time;
after that only when the screen lock is gone, or behind *Cannot unlock?*.

## Remote desktops

Fingers work as on a touchpad, or touch the desktop directly; *Gestures* in
the menu of an open one explains both. Most VNC servers do not encrypt, and the
app asks before it uses one: choose an SSH host to go through instead. What only
the desktop app can do: sound, shared folders, file transfer, H.264, a Remote
Desktop Gateway, and logins with Kerberos or Microsoft Entra ID.

## Containers

*Containers* in the menu of a host that is reached over SSH shows what Docker,
or Podman where there is no Docker, runs there: grouped by compose project, with
processor and memory while the page is on the screen. It starts, stops, restarts,
pauses and removes them, opens a shell in one as a normal tab, and shows and
removes images and volumes. Nothing is installed on the server; the page has an
SSH connection of its own, which ends with it.

- **Rights.** The commands run as the host's user. Where Docker refuses that
  user, the page says so and offers `sudo`, which is only ever used after that
  tap, for as long as the page is open, and only where it asks for no password.
  With Podman, *Use sudo* in the menu shows root's containers instead.
- **Logs** are followed live, of one container or of a compose project as one
  (eight containers at most). The level of a line is read from JSON, `level=`,
  brackets and the usual formats; the lines of a stack trace belong to the line
  before them, and a line without a level is shown as such. Filters: levels,
  text or regular expression, text to leave out, output and error output, age
  and number of lines. Scrolling back pauses; hold a line to select from there.
- **Limits.** The phone keeps the newest 10 000 lines, 16 MB at most, and 8 KB
  of a line. The filters search these, not the whole log on the server.
- **What stays.** Logs and variables are held in memory only, until the page
  closes or the vault locks. A log is written to a file only by *Save the shown
  lines*, where the system's picker says. Values of variables are hidden until
  they are tapped.
- Podman does not tell the sizes of volumes, so they are not shown there.

## Backup and sync

The backup is the desktop's own cloud sync format, encrypted with a passphrase
only you have. There is one backup at a time. Besides it, the phone can sync
with your desktops directly.

**GitHub** takes a fine-grained token for one private repository, and keeps the
history: a mistake can be undone. A desktop can join the same folder.

**Google Drive, OneDrive and Dropbox** want every app to be registered. This
app brings no registration, so you make your own, once, for free, and type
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

## Mosh and Telnet

The protocol is chosen at the top of a host's form, and is the desktop's own
setting: a synced host opens the same way on both.

**Mosh** logs in over SSH, starts `mosh-server` on the host and goes on over
UDP. The shell stays through sleep and a change between Wi-Fi and mobile data;
while nothing comes from the host, the terminal says for how long. The host
needs the package `mosh`, and its firewall must let the UDP ports through
(60000 to 61000, or the ones set in the form). UDP does not go through a jump
host or a proxy, so the phone has to reach the host's address by itself. With
both kinds of address, the phone takes IPv4, because a session cannot change
from one to the other. Files and port forwards of the host run over SSH.

**Telnet** is not encrypted, and the form says so. With TLS on, the
certificate has to be one that a public authority signed, unless the host is
set to accept any. That exception is never synced. Telnet has no files, no
port forwards and no jump hosts.

## Object storage

*Object storage* in the menu keeps accounts of Amazon S3, Cloudflare R2,
Backblaze B2, Wasabi, DigitalOcean Spaces, and of MinIO or anything else that
speaks S3. It browses, searches, uploads and downloads files and folders,
copies and moves them inside the storage, shares links that run out, and shows
what a bucket holds and how it is set up.

- **Keys.** Make an access key at the provider that may do no more than it has
  to. One that may not list the buckets works with the bucket's name under
  *Advanced*. For R2 make an *S3 API token*; for B2 an application key, as the
  master key does not speak S3.
- **Size.** S3 does not say how much a bucket holds, so *Measure* lists all of
  it: a request for every 1000 objects. The last result stays on this phone.
- **Large files** go up in parts, and a retry goes on with the missing ones.
  Parts of an upload you give up are deleted. If the app is ended in the
  middle, they stay: *Size and settings* shows them, and deletes those older
  than a day.
- **Links** last seven days at most, and nothing but a new key ends one sooner.
- **Encryption.** An `http://` address works only after you agree to it. A
  certificate has to be one that a public authority signed.
- **Copies** keep the type, the metadata and the tags, but not permissions set
  on a single object.
- **Public or private** is told as far as the storage's S3 interface tells it.
  R2 does not say there that a bucket is public through `r2.dev` or a domain.

The accounts are sealed in the vault, and are part of its backup and sync. The
desktop app does not show them, and passes them on unchanged. Their keys go to
other devices only where the sync of secrets is on, as with passwords.

## Sharing a service

*Share a service* in a host's menu puts one port of that server on the
internet for a while: pick one that listens there or type an address, choose
how long, and send the link or show it as a QR code. The server runs
Cloudflare's `cloudflared` for it (a "quick tunnel" to an address under
`trycloudflare.com`); no Cloudflare account is needed. If the program is
missing, the app shows how to install it, or has the server download it into
`~/.oryxis-shares/` after a yes, and uses it only if it matches the checksum
published with the release.

* Anyone with the link reaches the service, and Cloudflare carries the
  traffic. Quick tunnels are meant for tests and come without a guarantee.
* The end is kept by the server itself, also when the phone is off: by a small
  script beside `cloudflared`. Should somebody kill only that one, the share
  ends when the app next looks, or after a week.
  The end can be moved, which keeps the link. No share lasts longer than a week without
  being started again.
* The page lists every share of the login user on that server, whichever
  device started it. A restart of the server ends them all. So does a logout
  where systemd is set to end what a user leaves running
  (`KillUserProcesses=yes`; Debian, Ubuntu and Fedora leave it off).
* A tunnel under a domain of your own is made in Cloudflare's dashboard, not
  here.

## Tailscale

*Tailscale* behind the three dots lists the devices of a tailnet and adds the
chosen ones as hosts. It only reads the list: to reach the devices, the phone
needs the Tailscale app, connected. When a host with a tailnet address (100.64.0.0/10,
`fd7a:115c:a1e0::/48` or `*.ts.net`) cannot be reached and no VPN is on, the app
says so and offers to open Tailscale.

The list needs a credential, which stays encrypted in the vault on the phone
and is never synced or exported. With the least rights:

1. In Tailscale's admin console open *Settings*, *Trust credentials* and add an
   OAuth credential (this takes an Owner, Admin, Network admin or IT admin).
2. Give it one scope: *Devices*, *Core*, *Read* (`devices:core:read`). It needs
   no tags.
3. Copy the client ID and the secret into the app. The secret is shown once.

It does not expire; revoke it on the same page. An API access token (*Settings*,
*Keys*) works too, but has all the rights of the person who made it and ends
after at most 90 days.

**Tailscale SSH** needs no key or password: a host that is added in this app
tries that first. Where the tailnet's policy asks for a check, the app shows the page
to log in on; a tap opens it, and the shell opens once Tailscale is content.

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
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=Oryxis for Android"
```

**Keep a copy of the file and its password in a safe place.** Without them, no
later release can update the app on anybody's phone.

The workflow *Release the Android app* reads them from the repository's Actions
secrets: *Settings > Secrets and variables > Actions > New repository secret*,
or `gh`, which asks for each value it is not given:

```bash
base64 -w0 < ~/oryxis-mobile.jks | gh secret set ANDROID_KEYSTORE_BASE64 -R <owner>/<repository>
gh secret set ANDROID_KEYSTORE_PASSWORD -R <owner>/<repository>
gh secret set ANDROID_KEY_ALIAS -R <owner>/<repository>     # oryxis
gh secret set ANDROID_KEY_PASSWORD -R <owner>/<repository>  # only if the key has a password of its own
```

`-R` matters in a fork: without it `gh` may pick the repository it was forked
from. With a key of your own, put the SHA-256 of its certificate (`keytool -list
-v -keystore ~/oryxis-mobile.jks`) into `CERTIFICATE` at the top of the
workflow. It refuses every other key, since phones would refuse the update.

To cut a release:

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts`, and write
   what is new under that version in `CHANGELOG.md`.
2. Under *Actions > Release the Android app*, choose *Run workflow*. It builds
   and signs the APK, makes the tag `android-v<version>`, and publishes both the
   APK and its SHA-256. With *Publish* off it leaves the signed APK as an artifact
   of the run, and publishes nothing.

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
cargo test -p oryxis-s3                # object storage
cargo test -p oryxis-mobile --test containers -- --ignored --test-threads 1  # containers, needs root and dockerd
./gradlew testDebugUnitTest            # the app, on this computer, against a real sshd
./gradlew connectedDebugAndroidTest    # the engine, on a device or emulator
./gradlew -Poryxis.testBuildType=release connectedReleaseAndroidTest  # the same, minified as a release
```

The local tests need real servers (`apt install openssh-server mosh openssl
tigervnc-standalone-server xterm xrdp xdotool
x11-utils docker.io sudo`), those of the containers also root, and leave pictures of the screens in
`app/build/screens/`. The app's test of object storage starts a MinIO: put it on
the `PATH` with `go install github.com/minio/minio@latest`. With one running, the
engine is tested against it too:

```bash
ORYXIS_TEST_S3=http://127.0.0.1:9000 cargo test -p oryxis-s3 -p oryxis-mobile --test against_minio --test storage -- --include-ignored
```

Licensed under AGPL-3.0-or-later, like the rest of the repository.
