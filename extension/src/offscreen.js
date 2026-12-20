// The background sync engine. Runs in an offscreen document (reason CLIPBOARD) because that is
// the only place an extension can read the clipboard without a focused page: execCommand("paste")
// into a textarea, which the "clipboardRead" permission allows.
//
// - Every second, reads the clipboard and sends new text to the room (if auto-send is on).
// - Listens to the room; new clips from other devices are put on the clipboard (auto-copy)
//   and/or shown as a notification with a Copy button.
// - Shows a notification for each message forwarded from a phone (SMS, WhatsApp, ...).
import { onSnapshot } from "firebase/firestore";
import {
  C, withDefaults, openDb, clipsRef, sendText, registerDevice, decodeClips, newest,
  messagesRef, decodeMessages, sourceLabel,
} from "./core.js";

const POLL_MS = 1000;
const HEARTBEAT_MS = 15 * 60 * 1000;
const box = document.getElementById("clip");

let settings = null;
let session = null; // { db, close, cipher, unsubscribe, cache, clips, heartbeat }
let lastLocalHash = null;    // hash of the clipboard text we last saw/sent/wrote
let lastIncomingHash = null; // contentHash of the newest clip we've handled
let pollTimer = null;
let busy = false;

function readClipboardText() {
  box.value = "";
  box.focus();
  document.execCommand("paste");
  return box.value;
}

function writeClipboardText(text) {
  box.value = text;
  box.select();
  return document.execCommand("copy");
}

function toBackground(msg) {
  return chrome.runtime.sendMessage({ target: "background", ...msg }).catch(() => {});
}

async function applySettings(raw) {
  const next = withDefaults(raw);
  if (!raw?.deviceId || !raw?.deviceName) {
    toBackground({ type: "save-settings", patch: { deviceId: next.deviceId, deviceName: next.deviceName } });
  }
  const roomChanged = !session || settings?.roomKey !== next.roomKey || settings?.masterHex !== next.masterHex ||
    settings?.emulator !== next.emulator;
  const nameChanged = settings && settings.deviceName !== next.deviceName;
  settings = next;
  if (roomChanged) await openRoom();
  else if (nameChanged && session) registerDevice(session.db, settings, session.cipher).catch(() => {});
  toBackground({ type: "badge", text: settings.roomKey ? "" : "!", color: "#d33" });
}

async function closeRoom() {
  if (!session) return;
  session.unsubscribe?.();
  session.unsubscribeMessages?.();
  clearInterval(session.heartbeat);
  await session.close();
  session = null;
}

async function openRoom() {
  await closeRoom();
  if (!settings.roomKey || !settings.masterHex) return;
  const cipher = await C.createCipher(settings);
  const { db, close } = openDb(settings);
  const s = { db, close, cipher, cache: new Map(), clips: [], initial: true };
  session = s;
  // Don't send whatever was already on the clipboard before the extension started.
  lastLocalHash = await C.sha256Hex(readClipboardText());
  s.unsubscribe = onSnapshot(clipsRef(db, cipher.roomKey), (snap) => onClips(s, snap), (err) => console.warn("ClipBridge sync error", err));
  s.messageCache = new Map();
  s.notifiedMessages = null; // ids already present, filled by the first snapshot
  s.unsubscribeMessages = onSnapshot(messagesRef(db, cipher.roomKey), (snap) => onMessages(s, snap),
    (err) => console.warn("ClipBridge message sync error", err));
  const beat = () => registerDevice(db, settings, cipher).catch((e) => console.warn("heartbeat", e));
  beat();
  s.heartbeat = setInterval(beat, HEARTBEAT_MS);
}

async function onClips(s, snap) {
  if (s !== session) return;
  s.clips = await decodeClips(snap, s.cipher, s.cache);
  const latest = newest(s.clips);
  if (s.initial) {
    s.initial = false;
    lastIncomingHash = latest?.contentHash ?? null;
    return;
  }
  if (!latest || latest.sourceDeviceId === settings.deviceId || latest.contentHash === lastIncomingHash) return;
  lastIncomingHash = latest.contentHash;

  let copied = false;
  if (settings.autoCopy && latest.kind === "text") {
    copied = writeClipboardText(latest.text);
    if (copied) lastLocalHash = await C.sha256Hex(latest.text);
  }
  if (settings.notify) await notify(latest, copied);
}

async function onMessages(s, snap) {
  if (s !== session) return;
  const messages = await decodeMessages(snap, s.cipher, s.messageCache);
  if (s !== session) return;
  if (!s.notifiedMessages) {
    s.notifiedMessages = new Set(messages.map((m) => m.id));
    return;
  }
  for (const m of messages) {
    if (s.notifiedMessages.has(m.id)) continue;
    s.notifiedMessages.add(m.id);
    // Only fresh ones: a phone catching up after being offline shouldn't flood the screen.
    if (!settings.notify || Date.now() - m.postedAt > 10 * 60 * 1000) continue;
    toBackground({
      type: "notify",
      clipId: `msg:${m.id}`,
      title: `${sourceLabel(m)} · ${m.title || sourceLabel(m)}`,
      message: (m.isGroup && m.sender ? `${m.sender}: ${m.text}` : m.text).slice(0, 300),
      canCopy: false,
    });
  }
}

async function notify(clip, copied) {
  const from = clip.sourceDeviceName || "another device";
  let message;
  let imageUrl;
  if (clip.kind === "image") {
    message = "Image · open ClipBridge to copy it";
    imageUrl = await thumbnail(clip.bytes);
  } else {
    message = clip.type === "OTP" && copied ? "One-time code copied" : clip.text.slice(0, 300);
  }
  toBackground({
    type: "notify",
    clipId: clip.id,
    title: copied ? `Copied from ${from}` : `New clip from ${from}`,
    message,
    imageUrl,
    canCopy: !copied && clip.kind === "text",
  });
}

async function thumbnail(bytes) {
  try {
    const bitmap = await createImageBitmap(new Blob([bytes], { type: C.imageMimeType(bytes) }));
    const scale = Math.min(1, 360 / Math.max(bitmap.width, bitmap.height));
    const canvas = document.createElement("canvas");
    canvas.width = Math.round(bitmap.width * scale);
    canvas.height = Math.round(bitmap.height * scale);
    canvas.getContext("2d").drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    return canvas.toDataURL("image/jpeg", 0.8);
  } catch {
    return undefined;
  }
}

async function poll() {
  if (busy || !session || !settings.autoSend) return;
  busy = true;
  try {
    const text = readClipboardText();
    if (!text.trim()) return;
    const hash = await C.sha256Hex(text);
    if (hash === lastLocalHash) return;
    lastLocalHash = hash;
    // Skip text that just arrived from a peer (it's already in the room).
    const keyed = await session.cipher.contentHash(C.truncateUtf8(text.trim()));
    if (keyed === lastIncomingHash) return;
    await sendText(session.db, settings, session.cipher, text);
    lastIncomingHash = keyed;
  } catch (err) {
    console.warn("ClipBridge send failed", err);
  } finally {
    busy = false;
  }
}

chrome.runtime.onMessage.addListener((msg) => {
  if (msg?.target !== "offscreen") return;
  if (msg.type === "settings") applySettings(msg.settings);
  if (msg.type === "copy-clip" && session) {
    const clip = session.clips.find((c) => c.id === msg.clipId);
    if (clip?.kind === "text" && writeClipboardText(clip.text)) {
      C.sha256Hex(clip.text).then((h) => { lastLocalHash = h; });
    }
  }
});

pollTimer = setInterval(poll, POLL_MS);
chrome.runtime.sendMessage({ target: "background", type: "engine-ready" })
  .then((res) => applySettings(res?.settings || {}))
  .catch((err) => console.warn("ClipBridge engine couldn't get settings", err));
