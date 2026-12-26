// The background sync engine. Runs in an offscreen document (reason CLIPBOARD) because that is
// the only place an extension can read the clipboard without a focused page: execCommand("paste")
// into a textarea, which the "clipboardRead" permission allows.
//
// - Every second, reads the clipboard and sends new text to the room (if auto-send is on).
// - Listens to the room; new clips from other devices are put on the clipboard (auto-copy)
//   and/or shown as a notification with a Copy button.
// - Shows a notification for each message forwarded from a phone (SMS, WhatsApp, ...).
import { onSnapshot, collection, doc, updateDoc, deleteDoc, serverTimestamp } from "firebase/firestore";
import {
  C, withDefaults, openDb, clipsRef, sendText, writeClip, registerDevice, decodeClips, newest,
  loadFullImage, deleteClipWithBlob, clearUnpinnedClips,
  messagesRef, repliesRef, decodeMessages, decodeReplies, queueReply, sourceLabel,
} from "./core.js";

const POLL_ACTIVE_MS = 1000;
const POLL_WARM_MS = 2000;
const POLL_IDLE_MS = 3000;
const HEARTBEAT_MS = 15 * 60 * 1000;
const MAX_FULL_IMAGE_CACHE = 12;
const box = document.getElementById("clip");

let settings = null;
let session = null;
let lastLocalHash = null;    // hash of the clipboard text we last saw/sent/wrote
let lastIncomingHash = null; // contentHash of the newest clip we've handled
let idleState = "active";
let syncStatus = "paused";   // "live" | "connecting" | "paused" | "error"
let pollTimer = null;
let unchangedPolls = 0;
let busy = false;
let settingsQueue = Promise.resolve();
const uiPorts = new Map(); // Port -> Set<string> of image keys ("id:contentHash") already sent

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

function setSyncStatus(next) {
  if (syncStatus === next) return;
  syncStatus = next;
  if (uiPorts.size > 0) broadcast({ type: "status", syncStatus });
}

function nextPollDelayMs() {
  if (uiPorts.size > 0 || unchangedPolls < 10) return POLL_ACTIVE_MS;
  if (unchangedPolls < 30) return POLL_WARM_MS;
  return POLL_IDLE_MS;
}

function clearPollTimer() {
  if (pollTimer) {
    clearTimeout(pollTimer);
    pollTimer = null;
  }
}

function scheduleNextPoll(reset = false) {
  clearPollTimer();
  if (reset) unchangedPolls = 0;
  if (idleState !== "active" || !session || !settings?.autoSend) return;
  pollTimer = setTimeout(async () => {
    pollTimer = null;
    await poll();
    scheduleNextPoll(false);
  }, nextPollDelayMs());
}

function syncPolling(reset = false) {
  const shouldPoll = idleState === "active" && !!session && !!settings?.autoSend;
  if (shouldPoll) {
    if (!pollTimer || reset) scheduleNextPoll(reset);
  } else {
    clearPollTimer();
  }
}

function setIdleState(next) {
  const normalized = next || "active";
  const wasPaused = idleState !== "active";
  idleState = normalized;
  if (wasPaused && idleState === "active" && session && settings?.autoSend) {
    unchangedPolls = 0;
    poll().finally(() => syncPolling(false));
  } else {
    syncPolling(false);
  }
}

function enqueueSettings(raw) {
  settingsQueue = settingsQueue
    .then(() => applySettings(raw))
    .catch((err) => console.warn("ClipBridge settings error", err));
  return settingsQueue;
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
  syncPolling();
  toBackground({ type: "badge", text: settings.roomKey ? "" : "!", color: "#d33" });
}

// ---------- UI port streaming ----------

function postToPort(port, msg) {
  try {
    port.postMessage(msg);
  } catch {
    uiPorts.delete(port);
    if (uiPorts.size === 0 && session) closeUiListeners(session);
  }
}

function serializeClipsForPort(s, sentImages) {
  const keepImages = new Set();
  const out = s.clips.map((clip) => {
    if (clip.kind !== "image") return clip;
    const key = `${clip.id}:${clip.contentHash}`;
    keepImages.add(key);
    const { bytes: _bytes, ...rest } = clip;
    if (sentImages.has(key)) return rest;
    let bytesBase64 = s.imageB64.get(key);
    if (!bytesBase64) {
      bytesBase64 = C.toBase64(clip.bytes);
      s.imageB64.set(key, bytesBase64);
    }
    sentImages.add(key);
    return { ...rest, bytesBase64 };
  });
  for (const key of sentImages) if (!keepImages.has(key)) sentImages.delete(key);
  return out;
}

function pruneImageB64(s) {
  const keep = new Set();
  for (const c of s.clips) {
    if (c.kind === "image") keep.add(`${c.id}:${c.contentHash}`);
  }
  for (const key of s.imageB64.keys()) if (!keep.has(key)) s.imageB64.delete(key);
}

function serializeMessages(messages) {
  return messages.map((m) => ({ ...m, sourceLabel: sourceLabel(m) }));
}

function broadcast(msg) {
  for (const port of [...uiPorts.keys()]) postToPort(port, msg);
}

function broadcastClips(s) {
  for (const [port, sentImages] of [...uiPorts.entries()]) {
    postToPort(port, { type: "clips", clips: serializeClipsForPort(s, sentImages) });
  }
}

function sendStateToPort(port, sentImages) {
  sentImages.clear();
  if (!session) {
    postToPort(port, {
      type: "state",
      roomKey: null,
      syncStatus,
      clips: [],
      messages: [],
      replies: [],
      devices: [],
    });
    return;
  }
  postToPort(port, {
    type: "state",
    roomKey: session.cipher.roomKey,
    syncStatus,
    clips: serializeClipsForPort(session, sentImages),
    messages: serializeMessages(session.messages),
    replies: session.replies,
    devices: session.devices,
  });
}

function broadcastState() {
  for (const [port, sentImages] of [...uiPorts.entries()]) sendStateToPort(port, sentImages);
}

function openUiListeners(s) {
  if (s.unsubscribeReplies || s.unsubscribeDevices) return;
  s.replyCache = new Map();
  s.unsubscribeReplies = onSnapshot(repliesRef(s.db, s.cipher.roomKey), async (snap) => {
    if (s !== session || uiPorts.size === 0) return;
    s.replies = await decodeReplies(snap, s.cipher, s.replyCache);
    if (s !== session || uiPorts.size === 0) return;
    broadcast({ type: "replies", replies: s.replies });
  }, (err) => console.warn("ClipBridge replies error", err));
  s.unsubscribeDevices = onSnapshot(collection(s.db, "syncRooms", s.cipher.roomKey, "devices"), (snap) => {
    if (s !== session || uiPorts.size === 0) return;
    s.devices = snap.docs.map((d) => {
      const data = d.data();
      return {
        id: d.id,
        deviceName: data.deviceName || "",
        backgroundMode: data.backgroundMode || "",
        lastSeenAtMs: data.lastSeenAt?.toMillis ? data.lastSeenAt.toMillis() : 0,
      };
    });
    broadcast({ type: "devices", devices: s.devices });
  }, (err) => console.warn("ClipBridge devices error", err));
}

function closeUiListeners(s) {
  s.unsubscribeReplies?.();
  s.unsubscribeReplies = null;
  s.unsubscribeDevices?.();
  s.unsubscribeDevices = null;
  s.replyCache?.clear();
  s.replies = [];
  s.devices = [];
}

// ---------- room lifecycle ----------

async function closeRoom() {
  if (!session) return;
  const old = session;
  session = null;
  old.unsubscribe?.();
  old.unsubscribeMessages?.();
  closeUiListeners(old);
  old.cache?.clear();
  old.messageCache?.clear();
  old.imageB64?.clear();
  old.fullImageB64?.clear();
  clearInterval(old.heartbeat);
  setSyncStatus("paused");
  syncPolling();
  await old.close();
}

async function openRoom() {
  await closeRoom();
  if (!settings.roomKey || !settings.masterHex) {
    setSyncStatus("paused");
    broadcastState();
    return;
  }
  setSyncStatus("connecting");
  const cipher = await C.createCipher(settings);
  const { db, close } = openDb(settings);
  const s = {
    db, close, cipher,
    cache: new Map(), clips: [], imageB64: new Map(), fullImageB64: new Map(),
    messageCache: new Map(), messages: [], notifiedMessages: null,
    replyCache: new Map(), replies: [],
    devices: [],
    initial: true,
    unsubscribe: null, unsubscribeMessages: null,
    unsubscribeReplies: null, unsubscribeDevices: null,
    heartbeat: null,
  };
  session = s;
  // Don't send whatever was already on the clipboard before the extension started.
  lastLocalHash = await C.sha256Hex(readClipboardText());
  if (s !== session) return;
  s.unsubscribe = onSnapshot(clipsRef(db, cipher.roomKey), (snap) => onClips(s, snap), (err) => {
    console.warn("ClipBridge sync error", err);
    if (s === session) {
      setSyncStatus("error");
      if (uiPorts.size > 0) broadcast({ type: "error", message: `Sync error: ${err.message}` });
    }
  });
  s.unsubscribeMessages = onSnapshot(messagesRef(db, cipher.roomKey), (snap) => onMessages(s, snap), (err) => {
    console.warn("ClipBridge message sync error", err);
    if (s === session && uiPorts.size > 0) broadcast({ type: "error", message: `Message sync error: ${err.message}` });
  });
  if (uiPorts.size > 0) openUiListeners(s);
  const beat = () => registerDevice(db, settings, cipher).catch((e) => console.warn("heartbeat", e));
  beat();
  s.heartbeat = setInterval(beat, HEARTBEAT_MS);
  syncPolling(true);
  broadcastState();
}

async function onClips(s, snap) {
  if (s !== session) return;
  const clips = await decodeClips(snap, s.cipher, s.cache);
  if (s !== session) return;
  setSyncStatus("live");
  s.clips = clips;
  pruneImageB64(s);
  const keepIds = new Set(s.clips.map((c) => c.id));
  for (const id of s.fullImageB64.keys()) if (!keepIds.has(id)) s.fullImageB64.delete(id);
  if (uiPorts.size > 0) broadcastClips(s);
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
  s.messages = messages;
  if (uiPorts.size > 0) broadcast({ type: "messages", messages: serializeMessages(messages) });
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
  let bitmap = null;
  try {
    bitmap = await createImageBitmap(new Blob([bytes], { type: C.imageMimeType(bytes) }));
    const scale = Math.min(1, 360 / Math.max(bitmap.width, bitmap.height));
    const canvas = document.createElement("canvas");
    canvas.width = Math.round(bitmap.width * scale);
    canvas.height = Math.round(bitmap.height * scale);
    canvas.getContext("2d").drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    return canvas.toDataURL("image/jpeg", 0.8);
  } catch {
    return undefined;
  } finally {
    bitmap?.close();
  }
}

async function poll() {
  if (busy || idleState !== "active" || !session || !settings?.autoSend) return;
  busy = true;
  try {
    const text = readClipboardText();
    if (!text.trim()) {
      unchangedPolls++;
      return;
    }
    const hash = await C.sha256Hex(text);
    if (hash === lastLocalHash) {
      unchangedPolls++;
      return;
    }
    unchangedPolls = 0;
    // Skip text that just arrived from a peer (it's already in the room).
    const keyed = await session.cipher.contentHash(C.truncateUtf8(text.trim()));
    if (keyed === lastIncomingHash) {
      lastLocalHash = hash;
      return;
    }
    await sendText(session.db, settings, session.cipher, text);
    lastLocalHash = hash;
    lastIncomingHash = keyed;
  } catch (err) {
    console.warn("ClipBridge send failed", err);
  } finally {
    busy = false;
  }
}

// ---------- UI RPC actions ----------

function cacheFullImage(s, clipId, b64) {
  if (s.fullImageB64.has(clipId)) s.fullImageB64.delete(clipId);
  s.fullImageB64.set(clipId, b64);
  while (s.fullImageB64.size > MAX_FULL_IMAGE_CACHE) {
    const oldestKey = s.fullImageB64.keys().next().value;
    s.fullImageB64.delete(oldestKey);
  }
}

async function handleAction(msg) {
  if (msg.type === "settings") {
    await enqueueSettings(msg.settings);
    return { ok: true };
  }
  if (!session) throw new Error("Not paired yet");
  if (msg.type === "send-text") {
    const sent = await sendText(session.db, settings, session.cipher, msg.text);
    return { ok: true, sent: !!sent };
  }
  if (msg.type === "send-image") {
    const bytes = C.fromBase64(msg.bytesBase64);
    const hash = await session.cipher.contentHash(bytes);
    if (msg.thumbnailBase64) {
      const thumbBytes = C.fromBase64(msg.thumbnailBase64);
      const encryptedThumb = await session.cipher.encryptThumbnail(thumbBytes);
      const encryptedFull = await session.cipher.encryptBytes(bytes);
      await writeClip(session.db, settings, session.cipher, encryptedThumb, hash, encryptedFull);
      cacheFullImage(session, hash, msg.bytesBase64);
    } else {
      await writeClip(session.db, settings, session.cipher, await session.cipher.encryptBytes(bytes), hash);
    }
    return { ok: true };
  }
  if (msg.type === "get-full-image") {
    const cached = session.fullImageB64.get(msg.clipId);
    if (cached) {
      cacheFullImage(session, msg.clipId, cached);
      return { ok: true, bytesBase64: cached };
    }
    const bytes = await loadFullImage(session.db, session.cipher, msg.clipId);
    if (!bytes) {
      const clip = session.clips.find((c) => c.id === msg.clipId);
      if (clip?.kind === "image" && clip.bytes) {
        return { ok: true, bytesBase64: C.toBase64(clip.bytes) };
      }
      throw new Error("Full image not found");
    }
    const b64 = C.toBase64(bytes);
    cacheFullImage(session, msg.clipId, b64);
    return { ok: true, bytesBase64: b64 };
  }
  if (msg.type === "pin-clip") {
    await updateDoc(doc(session.db, "syncRooms", session.cipher.roomKey, "clips", msg.clipId), {
      pinned: !!msg.pinned,
      updatedAt: serverTimestamp(),
    });
    return { ok: true };
  }
  if (msg.type === "delete-clip") {
    await deleteClipWithBlob(session.db, session.cipher.roomKey, msg.clipId);
    session.fullImageB64.delete(msg.clipId);
    return { ok: true };
  }
  if (msg.type === "clear-unpinned") {
    const deleted = await clearUnpinnedClips(session.db, session.cipher.roomKey);
    session.fullImageB64.clear();
    return { ok: true, deleted };
  }
  if (msg.type === "queue-reply") {
    const sent = await queueReply(session.db, settings, session.cipher, { id: msg.messageId, sourceDeviceId: msg.sourceDeviceId }, msg.text);
    return { ok: true, sent: !!sent };
  }
  if (msg.type === "unpair") {
    await deleteDoc(doc(session.db, "syncRooms", session.cipher.roomKey, "devices", settings.deviceId)).catch(() => {});
    return { ok: true };
  }
  return { ok: false, error: `Unknown action: ${msg.type}` };
}

chrome.runtime.onConnect.addListener((port) => {
  if (port.name !== "popup") return;
  const sentImages = new Set();
  uiPorts.set(port, sentImages);
  syncPolling(true);
  if (uiPorts.size === 1 && session) openUiListeners(session);
  sendStateToPort(port, sentImages);
  port.onDisconnect.addListener(() => {
    uiPorts.delete(port);
    if (uiPorts.size === 0 && session) closeUiListeners(session);
  });
});

const ASYNC_ACTIONS = new Set([
  "settings", "send-text", "send-image", "get-full-image",
  "pin-clip", "delete-clip", "clear-unpinned", "queue-reply", "unpair",
]);

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.target !== "offscreen") return;
  if (msg.type === "idle-state") {
    setIdleState(msg.state);
    return;
  }
  if (msg.type === "copy-clip" && session) {
    const clip = session.clips.find((c) => c.id === msg.clipId);
    if (clip?.kind === "text" && writeClipboardText(clip.text)) {
      C.sha256Hex(clip.text).then((h) => { lastLocalHash = h; });
    }
    return;
  }
  if (ASYNC_ACTIONS.has(msg.type)) {
    handleAction(msg).then(sendResponse, (err) => sendResponse({ ok: false, error: String(err?.message || err) }));
    return true;
  }
});

chrome.runtime.sendMessage({ target: "background", type: "engine-ready" })
  .then((res) => {
    idleState = res?.idleState || "active";
    return enqueueSettings(res?.settings || {});
  })
  .catch((err) => console.warn("ClipBridge engine couldn't get settings", err));
