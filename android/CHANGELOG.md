# Oryxis for Android: changes

The release workflow takes the notes of a release from here: a version needs a
heading with exactly its number.

## 0.10.1

- The app asks to show notifications when it is first opened, so that the island works from the start on every screen

## 0.10.0

- No app password any more: Oryxis opens with your fingerprint, face or phone PIN. The phone needs a screen lock.
- A vault from an older version keeps its password as an emergency way in, behind "Cannot unlock?"
- The app warns you while there is no backup. **Without one, everything is lost if the phone is lost or reset, or its screen lock is removed.**
- If the screen lock was removed, the app says so and offers to restore your backup
- A temporary error of the phone's key storage no longer deletes the saved unlock

## 0.9.0

- Haptic feedback, with a switch under Settings, Appearance
- The app is now called Oryxis
- Fixes from a security review of the code: jump hosts cannot use a forwarded agent key, hostile servers cannot crash the app in the ways that were found, open sync connections end with the lock, other apps cannot use the actions of the notifications
