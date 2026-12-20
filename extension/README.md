# ClipBridge for Chrome

A Chrome extension that keeps your computer's clipboard in sync with your ClipBridge phones,
end-to-end encrypted with the same pairing code. `src/crypto.js` is a port of the app's `RoomCrypto.kt`,
checked against the same test vectors (`node --test extension/src/crypto.test.mjs`).

## What it does

- **Sends what you copy.** Anything you copy on the computer, in Chrome or any other app, goes to your phones
  within about a second, while Chrome is running. No tab needs to be open.
- **Receives automatically.** Text from your phones lands on the computer's clipboard (auto-copy), with a
  notification. Turn auto-copy off to get a notification with a **Copy** button instead.
- **Popup:** pair with a code or create one and show its QR code for the phone to scan, browse and search the
  history (text and images), copy, pin, delete, send text, send an image, or send whatever is on the clipboard.
  ⤢ opens it in a tab, where you can also drag images in.
- **Messages from your phone.** SMS, WhatsApp and any other apps you pick on the phone (Shizuku tab →
  Message Forwarding) show up in the same feed with a source badge, the sender or group, the text and the time,
  plus a notification. Click **Reply**, type, and press Enter: the phone sends it through the notification's own
  reply button, and the card shows Sending… → Sent, or Failed (for example when the notification was already
  dismissed on the phone). Messages are end-to-end encrypted like clips and deleted after 3 days.
- Shows up in the phones' Devices list as "Web / Chrome".

## Chrome's limits

- Background sync only runs while Chrome is running (closing every window on Windows usually keeps it running
  if "Continue running background apps" is on).
- Chrome lets extensions read **text** from the clipboard in the background, but not images. To send an image,
  open the popup and use **Send clipboard**, **Image**, or paste it there.
- Incoming **images** can't be put on the clipboard from the background. You get a notification, and the
  popup's Copy button copies them.

## Install

1. Download the `clipbridge-chrome-extension` artifact from the latest **Chrome extension** workflow run
   on GitHub (Actions tab), or build it yourself: `cd extension && npm install && npm run build`.
2. Open `chrome://extensions`, turn on **Developer mode**, click **Load unpacked**, and pick the unzipped
   folder (or `extension/dist`).
3. Click the ClipBridge icon and enter your phone's pairing code.

The Firebase project comes from `src/config.js`; rebuild after changing it.
