# ClipBridge Web

A browser companion for the ClipBridge Android app. It joins the same pairing room and uses the
same end-to-end encryption (`crypto.js` is a port of `RoomCrypto.kt`), so text and images move
between your computer and your phones. Nothing readable leaves the browser.

## What it does

- Join with your phone's pairing code, or create a new code and scan its QR code with the app.
- Live clip history (text and images) with search, filters, pin and delete.
- Send text, paste with Ctrl+V anywhere on the page, use **Paste & send**, pick an image, or drag one in.
- Copy any clip back to your computer's clipboard (images are copied as PNG).
- Optional desktop notifications for incoming clips, and auto-copy while the tab is focused.
  Browsers only allow clipboard writes from a focused page, so a notification click focuses and copies.
- Shows up in the phones' Devices list as "Web".

## Setup

1. **Add a web app to the Firebase project.** In the Firebase console: Project settings → Your apps →
   Add app → Web. Copy the `firebaseConfig` it shows.
2. **Give the page the config**, either way:
   - paste it into `FIREBASE_CONFIG` in `config.js` (these values identify the project; they aren't secrets), or
   - leave `config.js` alone and paste the config into the page the first time you open it.
3. **Host it.** The `Web companion` workflow publishes `web/` to GitHub Pages on every push to `main`
   that touches it. Turn it on once: repo Settings → Pages → Source: **GitHub Actions**.
   Any static host works too, and so does `python3 -m http.server --directory web`.
4. Make sure the Firestore rules from this repo are deployed. The web app registers as a `WEB` device,
   which older rules reject.

## Development

- `node --test web/crypto.test.mjs` checks the crypto against the same fixed vectors as the Android tests.
- Open `index.html?emulator=127.0.0.1:8085` to use a local Firestore emulator instead of the real project.
