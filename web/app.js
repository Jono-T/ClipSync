// ClipBridge Web: a browser companion for the ClipBridge Android app.
// Same Firestore room, same end-to-end encryption (see crypto.js). Nothing readable leaves the browser.
import { initializeApp } from "firebase/app";
import {
  getFirestore, connectFirestoreEmulator, collection, doc, onSnapshot, query, where, limit,
  getDocs, getDoc, setDoc, updateDoc, deleteDoc, serverTimestamp,
} from "firebase/firestore";
import qrcode from "./vendor/qrcode.mjs";
import * as C from "./crypto.js";
import { FIREBASE_CONFIG, FIRESTORE_DATABASE_ID } from "./config.js";

const STORE_KEY = "clipbridge.web.v1";
const CONFIG_KEY = "clipbridge.web.firebase";
const HEARTBEAT_MS = 15 * 60 * 1000;
const APP_VERSION = "web-1";

const $ = (id) => document.getElementById(id);
const state = {
  db: null,
  cipher: null,
  settings: loadSettings(),
  clips: [],          // decrypted, newest first
  decrypted: new Map(), // docId -> { payload, value } cache so snapshots don't re-decrypt everything
  devices: [],
  filter: "all",
  search: "",
  lastIncomingHash: null,
  initialSnapshot: true,
  unsubscribers: [],
  heartbeat: null,
};

// ---------- settings ----------

function loadSettings() {
  let s = {};
  try { s = JSON.parse(localStorage.getItem(STORE_KEY) || "{}"); } catch { /* fresh start */ }
  if (!s.deviceId) {
    s.deviceId = "web_" + C.toHex(crypto.getRandomValues(new Uint8Array(8)));
  }
  if (!s.deviceName) s.deviceName = defaultDeviceName();
  s.autoCopy ??= false;
  s.notify ??= true;
  return s;
}

function saveSettings() {
  localStorage.setItem(STORE_KEY, JSON.stringify(state.settings));
}

function defaultDeviceName() {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  const os = /Windows/.test(ua) ? "Windows" : /Mac OS X/.test(ua) ? "Mac" : /CrOS/.test(ua) ? "ChromeOS" : /Android/.test(ua) ? "Android" : /Linux/.test(ua) ? "Linux" : "";
  return os ? `${browser} on ${os}` : browser;
}

// ---------- Firebase ----------

function resolveFirebase() {
  const params = new URLSearchParams(location.search);
  const emulator = params.get("emulator"); // e.g. ?emulator=127.0.0.1:8085 for local testing
  if (emulator) {
    return { config: { apiKey: "demo", projectId: params.get("project") || "demo-no-project", appId: "demo" }, databaseId: "(default)", emulator };
  }
  if (FIREBASE_CONFIG) return { config: FIREBASE_CONFIG, databaseId: FIRESTORE_DATABASE_ID };
  try {
    const saved = JSON.parse(localStorage.getItem(CONFIG_KEY) || "null");
    if (saved?.config?.apiKey && saved?.config?.projectId) return saved;
  } catch { /* ignore */ }
  return null;
}

/** Pulls apiKey/projectId/... out of a pasted firebaseConfig snippet or JSON. */
function parseFirebaseSnippet(text) {
  const config = {};
  for (const key of ["apiKey", "authDomain", "projectId", "storageBucket", "messagingSenderId", "appId"]) {
    const m = text.match(new RegExp(`["']?${key}["']?\\s*:\\s*["']([^"']+)["']`));
    if (m) config[key] = m[1];
  }
  return config.apiKey && config.projectId ? config : null;
}

function connect(fb) {
  const app = initializeApp(fb.config);
  state.db = fb.databaseId && fb.databaseId !== "(default)" ? getFirestore(app, fb.databaseId) : getFirestore(app);
  if (fb.emulator) {
    const [host, port] = fb.emulator.split(":");
    connectFirestoreEmulator(state.db, host, Number(port));
  }
}

// ---------- views ----------

function show(view) {
  for (const id of ["view-setup", "view-pair", "view-main"]) $(id).hidden = id !== view;
  $("room-info").hidden = view !== "view-main";
}

function toast(message) {
  const el = $("toast");
  el.textContent = message;
  el.hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { el.hidden = true; }, 2600);
}

async function start() {
  wireStaticHandlers();
  const fb = resolveFirebase();
  if (!fb) {
    $("setup-db").value = FIRESTORE_DATABASE_ID;
    show("view-setup");
    return;
  }
  connect(fb);
  // A pairing link opened in the browser (…/#code=K7M9-P4X2 or ?code=…) pre-fills the code.
  const linkCode = C.parsePairingText(new URLSearchParams(location.hash.slice(1)).get("code") || new URLSearchParams(location.search).get("code") || "");
  if (state.settings.roomKey && state.settings.masterHex) {
    await enterRoom();
  } else {
    show("view-pair");
    if (linkCode) $("pair-code").value = linkCode;
  }
}

function wireStaticHandlers() {
  $("setup-save").addEventListener("click", () => {
    const config = parseFirebaseSnippet($("setup-config").value);
    if (!config) {
      $("setup-error").textContent = "Couldn't find apiKey and projectId in that config.";
      $("setup-error").hidden = false;
      return;
    }
    const databaseId = $("setup-db").value.trim() || "(default)";
    localStorage.setItem(CONFIG_KEY, JSON.stringify({ config, databaseId }));
    location.reload();
  });

  $("pair-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    await joinCode($("pair-code").value);
  });
  $("pair-create").addEventListener("click", async () => {
    await joinCode(C.generateCode());
    showQr();
  });

  $("unpair").addEventListener("click", async () => {
    if (!confirm("Unpair this browser? Your clips stay on your phones.")) return;
    await deleteDoc(deviceRef()).catch(() => {});
    leaveRoom();
    for (const k of ["code", "roomKey", "masterHex"]) delete state.settings[k];
    saveSettings();
    show("view-pair");
  });
  $("rename").addEventListener("click", async () => {
    const name = prompt("Name this browser", state.settings.deviceName)?.trim();
    if (!name) return;
    state.settings.deviceName = name.slice(0, 100);
    saveSettings();
    renderHeader();
    await registerDevice();
  });
  $("show-qr").addEventListener("click", showQr);

  $("send-text").addEventListener("click", sendComposer);
  $("compose-text").addEventListener("keydown", (e) => {
    if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) sendComposer();
  });
  $("paste-send").addEventListener("click", pasteAndSend);
  $("image-input").addEventListener("change", async (e) => {
    const file = e.target.files?.[0];
    e.target.value = "";
    if (file) await sendImage(file);
  });

  $("opt-autocopy").addEventListener("change", (e) => { state.settings.autoCopy = e.target.checked; saveSettings(); });
  $("opt-notify").addEventListener("change", async (e) => {
    state.settings.notify = e.target.checked;
    saveSettings();
    if (e.target.checked && "Notification" in window && Notification.permission === "default") {
      await Notification.requestPermission();
    }
  });

  $("search").addEventListener("input", (e) => { state.search = e.target.value.trim().toLowerCase(); renderClips(); });
  for (const btn of document.querySelectorAll(".filter")) {
    btn.addEventListener("click", () => {
      state.filter = btn.dataset.filter;
      for (const b of document.querySelectorAll(".filter")) b.classList.toggle("active", b === btn);
      renderClips();
    });
  }

  // Ctrl+V anywhere outside a text field sends what's pasted (text or images).
  document.addEventListener("paste", async (e) => {
    if (!state.cipher || e.target.closest?.("textarea, input")) return;
    const items = [...(e.clipboardData?.items || [])];
    const imageItem = items.find((i) => i.type.startsWith("image/"));
    if (imageItem) {
      e.preventDefault();
      await sendImage(imageItem.getAsFile());
      return;
    }
    const text = e.clipboardData?.getData("text/plain");
    if (text?.trim()) {
      e.preventDefault();
      await sendText(text);
    }
  });

  // Drag and drop images.
  let dragDepth = 0;
  document.addEventListener("dragenter", (e) => {
    if (!state.cipher || ![...(e.dataTransfer?.types || [])].includes("Files")) return;
    dragDepth++;
    $("drop-overlay").hidden = false;
  });
  document.addEventListener("dragleave", () => { if (--dragDepth <= 0) { dragDepth = 0; $("drop-overlay").hidden = true; } });
  document.addEventListener("dragover", (e) => { if (state.cipher) e.preventDefault(); });
  document.addEventListener("drop", async (e) => {
    if (!state.cipher) return;
    e.preventDefault();
    dragDepth = 0;
    $("drop-overlay").hidden = true;
    const file = [...(e.dataTransfer?.files || [])].find((f) => f.type.startsWith("image/"));
    if (file) await sendImage(file);
  });

  document.addEventListener("visibilitychange", () => { if (!document.hidden && state.cipher) registerDevice(); });
}

// ---------- pairing ----------

async function joinCode(raw) {
  const normalized = C.normalizeCode(raw);
  const error = $("pair-error");
  if (!normalized) {
    error.textContent = "Enter a pairing code with at least 6 letters or numbers.";
    error.hidden = false;
    return;
  }
  error.hidden = true;
  $("pair-join").disabled = $("pair-create").disabled = true;
  $("pair-join").textContent = "Joining…";
  try {
    const { roomKey, masterHex } = await C.deriveRoom(normalized);
    Object.assign(state.settings, { code: C.formatDisplay(normalized), roomKey, masterHex });
    saveSettings();
    await enterRoom();
  } finally {
    $("pair-join").disabled = $("pair-create").disabled = false;
    $("pair-join").textContent = "Join";
  }
}

async function enterRoom() {
  state.cipher = await C.createCipher(state.settings);
  state.initialSnapshot = true;
  state.lastIncomingHash = null;
  $("opt-autocopy").checked = state.settings.autoCopy;
  $("opt-notify").checked = state.settings.notify && (!("Notification" in window) || Notification.permission !== "denied");
  renderHeader();
  show("view-main");

  const clipsRef = collection(state.db, "syncRooms", state.cipher.roomKey, "clips");
  state.unsubscribers.push(onSnapshot(clipsRef, onClipsSnapshot, (err) => toast(`Sync error: ${err.message}`)));
  const devicesRef = collection(state.db, "syncRooms", state.cipher.roomKey, "devices");
  state.unsubscribers.push(onSnapshot(devicesRef, (snap) => {
    state.devices = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    renderDevices();
  }));
  await registerDevice();
  state.heartbeat = setInterval(registerDevice, HEARTBEAT_MS);
}

function leaveRoom() {
  for (const unsub of state.unsubscribers.splice(0)) unsub();
  clearInterval(state.heartbeat);
  state.cipher = null;
  state.clips = [];
  state.decrypted.clear();
}

function deviceRef() {
  return doc(state.db, "syncRooms", state.cipher.roomKey, "devices", state.settings.deviceId);
}

async function registerDevice() {
  if (!state.cipher) return;
  const ref = deviceRef();
  const fields = {
    deviceName: state.settings.deviceName.slice(0, 100),
    syncEnabled: true,
    backgroundMode: "WEB",
    appVersion: APP_VERSION,
    lastSeenAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
  };
  try {
    const existing = await getDoc(ref);
    if (existing.exists()) await updateDoc(ref, fields);
    else await setDoc(ref, { roomKey: state.cipher.roomKey, ...fields, createdAt: serverTimestamp() });
  } catch (err) {
    console.warn("Device heartbeat failed", err);
  }
}

function showQr() {
  const qr = qrcode(0, "M");
  qr.addData(C.pairingLink(state.settings.code));
  qr.make();
  $("qr-image").src = qr.createDataURL(8, 2);
  $("qr-code").textContent = state.settings.code;
  $("qr-dialog").showModal();
}

// ---------- receiving ----------

function millis(ts) {
  return ts?.toMillis ? ts.toMillis() : 0;
}

async function onClipsSnapshot(snap) {
  const clips = [];
  for (const d of snap.docs) {
    const data = d.data({ serverTimestamps: "estimate" });
    let cached = state.decrypted.get(d.id);
    if (!cached || cached.payload !== data.content) {
      cached = { payload: data.content, value: await state.cipher.decrypt(data.content) };
      state.decrypted.set(d.id, cached);
    }
    if (!cached.value) continue; // not ours (old plaintext clips, other keys)
    const value = cached.value;
    clips.push({
      id: d.id,
      pinned: !!data.pinned,
      sourceDeviceId: data.sourceDeviceId,
      sourceDeviceName: data.sourceDeviceName,
      contentHash: data.contentHash,
      updatedAt: millis(data.updatedAt) || millis(data.createdAt),
      kind: value.kind,
      text: value.text,
      bytes: value.bytes,
      type: value.kind === "image" ? "IMAGE" : C.classify(value.text),
    });
  }
  for (const id of state.decrypted.keys()) if (!snap.docs.some((d) => d.id === id)) state.decrypted.delete(id);
  clips.sort((a, b) => (b.pinned - a.pinned) || (b.updatedAt - a.updatedAt));
  state.clips = clips;
  renderClips();

  const latest = clips.reduce((best, c) => (!best || c.updatedAt > best.updatedAt ? c : best), null);
  if (state.initialSnapshot) {
    state.initialSnapshot = false;
    state.lastIncomingHash = latest?.contentHash ?? null;
    return;
  }
  if (!latest || latest.sourceDeviceId === state.settings.deviceId || latest.contentHash === state.lastIncomingHash) return;
  state.lastIncomingHash = latest.contentHash;
  await onIncoming(latest);
}

async function onIncoming(clip) {
  let copied = false;
  if (state.settings.autoCopy && document.hasFocus()) {
    copied = await copyClip(clip, { quiet: true });
  }
  if (state.settings.notify && document.hidden && "Notification" in window && Notification.permission === "granted") {
    const body = clip.kind === "image" ? "Image" : clip.type === "OTP" ? "One-time code" : clip.text.slice(0, 200);
    const n = new Notification(`${copied ? "Copied" : "New clip"} from ${clip.sourceDeviceName}`, { body, tag: "clipbridge-incoming" });
    // Browsers only allow clipboard writes from a focused page, so clicking focuses and copies.
    n.onclick = () => { window.focus(); copyClip(clip); n.close(); };
  } else if (!document.hidden && !copied) {
    toast(`New clip from ${clip.sourceDeviceName}`);
  }
}

// ---------- sending ----------

async function writeClip(encrypted, hash) {
  const clipsRef = collection(state.db, "syncRooms", state.cipher.roomKey, "clips");
  const fields = {
    content: encrypted,
    contentHash: hash,
    contentType: "TEXT", // the real type is only known after decryption
    sourceDeviceId: state.settings.deviceId,
    sourceDeviceName: state.settings.deviceName.slice(0, 100),
    updatedAt: serverTimestamp(),
  };
  const existing = await getDocs(query(clipsRef, where("contentHash", "==", hash), limit(1)));
  if (!existing.empty) {
    await updateDoc(existing.docs[0].ref, fields);
  } else {
    await setDoc(doc(clipsRef), { roomKey: state.cipher.roomKey, ...fields, pinned: false, createdAt: serverTimestamp() });
  }
}

async function sendText(raw) {
  const text = C.truncateUtf8(raw.trim());
  if (!text) return false;
  try {
    await writeClip(await state.cipher.encryptText(text), await state.cipher.contentHash(text));
    toast("Sent to your devices");
    return true;
  } catch (err) {
    toast(`Couldn't send: ${err.message}`);
    return false;
  }
}

async function sendComposer() {
  const box = $("compose-text");
  if (await sendText(box.value)) box.value = "";
}

async function pasteAndSend() {
  try {
    if (navigator.clipboard.read) {
      for (const item of await navigator.clipboard.read()) {
        const imageType = item.types.find((t) => t.startsWith("image/"));
        if (imageType) return sendImage(await item.getType(imageType));
        if (item.types.includes("text/plain")) return sendText(await (await item.getType("text/plain")).text());
      }
      toast("Your clipboard is empty");
    } else {
      await sendText(await navigator.clipboard.readText());
    }
  } catch (err) {
    toast("Clipboard access was blocked. Press Ctrl+V on the page instead.");
  }
}

/** Re-encodes an image like the Android app: JPEG (WebP if transparent), ≤2048px, ≤600 KB. */
async function encodeImage(blob) {
  const bitmap = await createImageBitmap(blob);
  let scale = Math.min(1, 2048 / Math.max(bitmap.width, bitmap.height));
  const transparent = /png|webp|gif/.test(blob.type) && hasTransparency(bitmap);
  const type = transparent ? "image/webp" : "image/jpeg";
  for (let step = 0; step < 6; step++) {
    const canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(bitmap.width * scale));
    canvas.height = Math.max(1, Math.round(bitmap.height * scale));
    const ctx = canvas.getContext("2d");
    if (!transparent) { ctx.fillStyle = "#fff"; ctx.fillRect(0, 0, canvas.width, canvas.height); }
    ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    for (const quality of [0.85, 0.7, 0.55]) {
      const out = await new Promise((resolve) => canvas.toBlob(resolve, type, quality));
      if (out && out.size <= C.MAX_IMAGE_BYTES) return new Uint8Array(await out.arrayBuffer());
    }
    scale *= 0.75;
  }
  return null;
}

function hasTransparency(bitmap) {
  const size = 64;
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = size;
  const ctx = canvas.getContext("2d", { willReadFrequently: true });
  ctx.drawImage(bitmap, 0, 0, size, size);
  const data = ctx.getImageData(0, 0, size, size).data;
  for (let i = 3; i < data.length; i += 4) if (data[i] < 250) return true;
  return false;
}

async function sendImage(blob) {
  if (!blob) return;
  toast("Sending image…");
  try {
    const bytes = await encodeImage(blob);
    if (!bytes) { toast("That image is too large to send"); return; }
    await writeClip(await state.cipher.encryptBytes(bytes), await state.cipher.contentHash(bytes));
    toast("Image sent to your devices");
  } catch (err) {
    toast(`Couldn't send image: ${err.message}`);
  }
}

// ---------- actions ----------

async function copyClip(clip, { quiet = false } = {}) {
  try {
    if (clip.kind === "image") {
      // The async clipboard API only accepts PNG images.
      const bitmap = await createImageBitmap(new Blob([clip.bytes], { type: C.imageMimeType(clip.bytes) }));
      const canvas = document.createElement("canvas");
      canvas.width = bitmap.width;
      canvas.height = bitmap.height;
      canvas.getContext("2d").drawImage(bitmap, 0, 0);
      const png = await new Promise((resolve) => canvas.toBlob(resolve, "image/png"));
      await navigator.clipboard.write([new ClipboardItem({ "image/png": png })]);
    } else {
      await navigator.clipboard.writeText(clip.text);
    }
    state.lastIncomingHash = clip.contentHash;
    if (!quiet) toast(`Copied from ${clip.sourceDeviceName}`);
    return true;
  } catch (err) {
    if (!quiet) toast(`Couldn't copy: ${err.message}`);
    return false;
  }
}

async function togglePin(clip) {
  await updateDoc(doc(state.db, "syncRooms", state.cipher.roomKey, "clips", clip.id), {
    pinned: !clip.pinned,
    updatedAt: serverTimestamp(),
  }).catch((err) => toast(err.message));
}

async function removeClip(clip) {
  await deleteDoc(doc(state.db, "syncRooms", state.cipher.roomKey, "clips", clip.id)).catch((err) => toast(err.message));
}

function download(clip) {
  const mime = C.imageMimeType(clip.bytes);
  const url = URL.createObjectURL(new Blob([clip.bytes], { type: mime }));
  const a = document.createElement("a");
  a.href = url;
  a.download = `clipbridge-${clip.id.slice(0, 6)}.${mime.split("/")[1] || "img"}`;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

// ---------- rendering (textContent only: clip content is never parsed as HTML) ----------

function el(tag, props = {}, children = []) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k === "class") node.className = v;
    else if (k === "text") node.textContent = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v);
  }
  for (const child of children) if (child) node.append(child);
  return node;
}

function relativeTime(ms) {
  if (!ms) return "just now";
  const s = Math.round((Date.now() - ms) / 1000);
  if (s < 60) return "just now";
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ago`;
  return new Date(ms).toLocaleDateString();
}

function renderHeader() {
  $("show-qr").textContent = `▦ ${state.settings.code}`;
  $("rename").textContent = `✎ ${state.settings.deviceName}`;
}

const imageUrls = new Map(); // clip id + hash -> object URL

function imageUrl(clip) {
  const key = `${clip.id}:${clip.contentHash}`;
  if (!imageUrls.has(key)) imageUrls.set(key, URL.createObjectURL(new Blob([clip.bytes], { type: C.imageMimeType(clip.bytes) })));
  return imageUrls.get(key);
}

function renderClips() {
  const list = $("clips");
  const visible = state.clips.filter((c) => {
    if (state.filter === "pinned" && !c.pinned) return false;
    if (state.filter === "image" && c.kind !== "image") return false;
    if ((state.filter === "URL" || state.filter === "CODE") && c.type !== state.filter) return false;
    if (state.search) {
      const hay = `${c.text || ""} ${c.sourceDeviceName || ""}`.toLowerCase();
      if (!hay.includes(state.search)) return false;
    }
    return true;
  });
  list.replaceChildren(...visible.map(renderClip));
  $("empty").hidden = state.clips.length > 0;
}

function renderClip(clip) {
  const mine = clip.sourceDeviceId === state.settings.deviceId;
  const item = el("li", { class: `clip${clip.pinned ? " pinned" : ""}` });
  const content = clip.kind === "image"
    ? el("img", { src: imageUrl(clip), alt: "Copied image", onclick: () => item.classList.toggle("expanded") })
    : el("div", {
      class: `content${["CODE", "URL", "OTP"].includes(clip.type) ? " code" : ""}`,
      text: clip.text,
      onclick: () => item.classList.toggle("expanded"),
    });
  const typeLabel = { TEXT: "Text", URL: "Link", CODE: "Code", OTP: "OTP", EMAIL: "Email", IMAGE: "Image" }[clip.type];
  item.append(
    el("div", { class: "meta" }, [
      el("span", { text: mine ? `${clip.sourceDeviceName} (this browser)` : clip.sourceDeviceName }),
      el("span", { class: "type", text: typeLabel }),
      el("span", { class: "time", text: relativeTime(clip.updatedAt) }),
    ]),
    content,
    el("div", { class: "actions" }, [
      el("button", { type: "button", text: "Copy", onclick: () => copyClip(clip) }),
      clip.kind === "image" ? el("button", { type: "button", text: "Download", onclick: () => download(clip) }) : null,
      clip.type === "URL" ? el("button", { type: "button", text: "Open", onclick: () => window.open(clip.text.trim(), "_blank", "noopener") }) : null,
      el("button", { type: "button", text: clip.pinned ? "Unpin" : "Pin", onclick: () => togglePin(clip) }),
      el("button", { type: "button", text: "Delete", onclick: () => removeClip(clip) }),
    ]),
  );
  return item;
}

function renderDevices() {
  const modeLabel = { STANDARD: "Foreground", SHIZUKU: "Shizuku", ADB: "ADB", WEB: "Web" };
  const sorted = [...state.devices].sort((a, b) => millis(b.lastSeenAt) - millis(a.lastSeenAt));
  $("devices").replaceChildren(...sorted.map((d) => el("li", {}, [
    el("span", { text: d.id === state.settings.deviceId ? `${d.deviceName} (this browser)` : d.deviceName }),
    el("small", { text: `${modeLabel[d.backgroundMode] || d.backgroundMode} · seen ${relativeTime(millis(d.lastSeenAt))}` }),
  ])));
}

start().catch((err) => {
  console.error(err);
  toast(`Couldn't start: ${err.message}`);
});
