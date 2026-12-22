// The ClipBridge popup: pairing, history, sending, settings. Background syncing and the single
// Firestore connection live in offscreen.js; this page connects to it over a runtime port.
import qrcode from "./vendor/qrcode.mjs";
import * as C from "./crypto.js";
import { withDefaults } from "./settings.js";
import { encodeImage, toPngBlob } from "./images.js";

const $ = (id) => document.getElementById(id);
const state = {
  settings: null, paired: false, port: null, clips: [], devices: [], filter: "all", search: "",
  messages: [], replies: [],
  replyOpen: new Set(),    // message ids with the inline reply box open
  replyDrafts: new Map(),  // message id -> text typed so far
};
let roomToken = 0;

if (new URLSearchParams(location.search).has("tab")) {
  document.documentElement.classList.add("tab");
  document.body.classList.add("tab");
  $("open-tab").hidden = true;
}

async function saveSettings(patch) {
  state.settings = { ...state.settings, ...patch };
  await chrome.storage.local.set({ settings: state.settings });
}

async function sendToEngine(msg) {
  const res = await chrome.runtime.sendMessage({ target: "offscreen", ...msg });
  if (!res?.ok) throw new Error(res?.error || "Sync engine unavailable");
  return res;
}

function show(view) {
  for (const id of ["view-pair", "view-main", "view-settings"]) $(id).hidden = id !== view;
  const paired = !!state.settings.roomKey;
  $("show-qr").hidden = !paired;
  const gear = $("open-settings");
  const inSettings = view === "view-settings";
  gear.hidden = !paired;
  gear.title = inSettings ? "Close settings" : "Settings";
  gear.setAttribute("aria-expanded", String(inSettings));
}

function toast(message) {
  const el = $("toast");
  el.textContent = message;
  el.hidden = false;
  clearTimeout(toast.t);
  toast.t = setTimeout(() => { el.hidden = true; }, 2400);
}

async function start() {
  const { settings } = await chrome.storage.local.get("settings");
  state.settings = withDefaults(settings);
  if (!settings?.deviceId) await saveSettings({});
  wire();
  if (state.settings.roomKey && state.settings.masterHex) await enterRoom();
  else show("view-pair");
}

// ---------- pairing ----------

async function joinCode(raw) {
  const normalized = C.normalizeCode(C.parsePairingText(raw) || raw);
  if (!normalized) {
    $("pair-error").textContent = "Enter a pairing code with at least 6 letters or numbers.";
    $("pair-error").hidden = false;
    return;
  }
  $("pair-error").hidden = true;
  $("pair-join").disabled = $("pair-create").disabled = true;
  $("pair-join").textContent = "Joining…";
  try {
    const { roomKey, masterHex } = await C.deriveRoom(normalized);
    await saveSettings({ code: C.formatDisplay(normalized), roomKey, masterHex });
    await enterRoom(true);
  } finally {
    $("pair-join").disabled = $("pair-create").disabled = false;
    $("pair-join").textContent = "Join";
  }
}

function leaveRoom() {
  roomToken++;
  if (state.port) {
    const port = state.port;
    state.port = null;
    port.disconnect();
  }
  state.paired = false;
  state.clips = [];
  state.messages = [];
  state.replies = [];
  state.devices = [];
  clearImageUrls();
}

function deserializeClips(rawClips) {
  const prevByKey = new Map();
  for (const c of state.clips) {
    if (c.kind === "image" && c.bytes) prevByKey.set(`${c.id}:${c.contentHash}`, c.bytes);
  }
  return rawClips.flatMap((clip) => {
    if (clip.kind !== "image") return [clip];
    const key = `${clip.id}:${clip.contentHash}`;
    if (clip.bytesBase64) {
      const { bytesBase64, ...rest } = clip;
      return [{ ...rest, bytes: C.fromBase64(bytesBase64) }];
    }
    const bytes = prevByKey.get(key);
    return bytes ? [{ ...clip, bytes }] : [];
  });
}

async function enterRoom(pushSettings = false) {
  leaveRoom();
  const token = roomToken;
  state.paired = true;
  $("show-qr").textContent = `▦ ${state.settings.code}`;
  show("view-main");
  await chrome.runtime.sendMessage({ target: "background", type: "ensure-offscreen" }).catch(() => {});
  if (token !== roomToken) return;
  if (pushSettings) {
    await sendToEngine({ type: "settings", settings: state.settings }).catch((err) => toast(`Sync error: ${err.message}`));
    if (token !== roomToken) return;
  }
  const port = chrome.runtime.connect({ name: "popup" });
  state.port = port;
  port.onMessage.addListener((msg) => {
    if (state.port !== port) return;
    if (msg.type === "state") {
      if (msg.roomKey && msg.roomKey !== state.settings.roomKey) return;
      state.clips = deserializeClips(msg.clips || []);
      state.messages = msg.messages || [];
      state.replies = msg.replies || [];
      state.devices = msg.devices || [];
      pruneImageUrls();
      renderClips();
      renderDevices();
    } else if (msg.type === "clips") {
      state.clips = deserializeClips(msg.clips || []);
      pruneImageUrls();
      renderClips();
    } else if (msg.type === "messages") {
      state.messages = msg.messages || [];
      renderClips();
    } else if (msg.type === "replies") {
      state.replies = msg.replies || [];
      renderClips();
    } else if (msg.type === "devices") {
      state.devices = msg.devices || [];
      renderDevices();
    } else if (msg.type === "error") {
      toast(msg.message);
    }
  });
  port.onDisconnect.addListener(() => {
    if (state.port === port) state.port = null;
  });
  $("compose-text").focus();
}

function showQr() {
  const qr = qrcode(0, "M");
  qr.addData(C.pairingLink(state.settings.code));
  qr.make();
  $("qr-image").src = qr.createDataURL(8, 2);
  $("qr-code").textContent = state.settings.code;
  $("qr-dialog").showModal();
}

// ---------- sending ----------

async function send(text) {
  try {
    const res = await sendToEngine({ type: "send-text", text });
    if (res.sent) {
      toast("Sent to your devices");
      return true;
    }
  } catch (err) {
    toast(`Couldn't send: ${err.message}`);
  }
  return false;
}

async function sendImage(blob) {
  if (!blob) return;
  toast("Sending image…");
  try {
    const bytes = await encodeImage(blob);
    if (!bytes) return toast("That image is too large to send");
    await sendToEngine({ type: "send-image", bytesBase64: C.toBase64(bytes) });
    toast("Image sent to your devices");
  } catch (err) {
    toast(`Couldn't send image: ${err.message}`);
  }
}

async function sendClipboard() {
  try {
    for (const item of await navigator.clipboard.read()) {
      const imageType = item.types.find((t) => t.startsWith("image/"));
      if (imageType) return sendImage(await item.getType(imageType));
      if (item.types.includes("text/plain")) return send(await (await item.getType("text/plain")).text());
    }
    toast("Your clipboard is empty");
  } catch (err) {
    toast(`Couldn't read the clipboard: ${err.message}`);
  }
}

// ---------- clip actions ----------

async function copyClip(clip) {
  try {
    if (clip.kind === "image") {
      await navigator.clipboard.write([new ClipboardItem({ "image/png": await toPngBlob(clip.bytes) })]);
    } else {
      await navigator.clipboard.writeText(clip.text);
    }
    toast(`Copied from ${clip.sourceDeviceName}`);
  } catch (err) {
    toast(`Couldn't copy: ${err.message}`);
  }
}

// ---------- wiring ----------

function wire() {
  $("pair-form").addEventListener("submit", (e) => { e.preventDefault(); joinCode($("pair-code").value); });
  $("pair-create").addEventListener("click", async () => { await joinCode(C.generateCode()); showQr(); });
  $("show-qr").addEventListener("click", showQr);
  $("open-tab").addEventListener("click", () => chrome.tabs.create({ url: chrome.runtime.getURL("popup.html?tab=1") }));

  $("send-text").addEventListener("click", async () => { if (await send($("compose-text").value)) $("compose-text").value = ""; });
  $("compose-text").addEventListener("keydown", async (e) => {
    if (e.key === "Enter" && (e.ctrlKey || e.metaKey) && await send($("compose-text").value)) $("compose-text").value = "";
  });
  $("paste-send").addEventListener("click", sendClipboard);
  $("image-input").addEventListener("change", async (e) => {
    const file = e.target.files?.[0];
    e.target.value = "";
    if (file) await sendImage(file);
  });
  // Pasting an image anywhere in the popup sends it.
  document.addEventListener("paste", async (e) => {
    if (!state.paired) return;
    const image = [...(e.clipboardData?.items || [])].find((i) => i.type.startsWith("image/"));
    if (image) { e.preventDefault(); await sendImage(image.getAsFile()); }
  });
  document.addEventListener("dragover", (e) => { if (state.paired) e.preventDefault(); });
  document.addEventListener("drop", async (e) => {
    if (!state.paired) return;
    e.preventDefault();
    const file = [...(e.dataTransfer?.files || [])].find((f) => f.type.startsWith("image/"));
    if (file) await sendImage(file);
  });

  $("search").addEventListener("input", (e) => { state.search = e.target.value.trim().toLowerCase(); renderClips(); });
  $("filter").addEventListener("change", (e) => { state.filter = e.target.value; renderClips(); });

  $("open-settings").addEventListener("click", () => {
    // The icon toggles: pressing it again while settings are open goes back, same as Done.
    if (!$("view-settings").hidden) return show("view-main");
    $("opt-autosend").checked = state.settings.autoSend;
    $("opt-autocopy").checked = state.settings.autoCopy;
    $("opt-notify").checked = state.settings.notify;
    $("device-name").value = state.settings.deviceName;
    renderDevices();
    show("view-settings");
  });
  $("opt-autosend").addEventListener("change", (e) => saveSettings({ autoSend: e.target.checked }));
  $("opt-autocopy").addEventListener("change", (e) => saveSettings({ autoCopy: e.target.checked }));
  $("opt-notify").addEventListener("change", (e) => saveSettings({ notify: e.target.checked }));
  $("device-name").addEventListener("change", (e) => {
    const name = e.target.value.trim().slice(0, 100);
    if (name) saveSettings({ deviceName: name });
  });
  $("settings-done").addEventListener("click", () => show("view-main"));
  $("unpair").addEventListener("click", async () => {
    if (!confirm("Unpair this computer? Your clips stay on your phones.")) return;
    await sendToEngine({ type: "unpair" }).catch(() => {});
    leaveRoom();
    await saveSettings({ code: undefined, roomKey: undefined, masterHex: undefined });
    location.reload();
  });
  window.addEventListener("pagehide", (e) => {
    if (!e.persisted) leaveRoom();
  });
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

const imageUrls = new Map();
function imageUrl(clip) {
  const key = `${clip.id}:${clip.contentHash}`;
  if (!imageUrls.has(key)) imageUrls.set(key, URL.createObjectURL(new Blob([clip.bytes], { type: C.imageMimeType(clip.bytes) })));
  return imageUrls.get(key);
}

function pruneImageUrls() {
  const keep = new Set();
  for (const c of state.clips) {
    if (c.kind === "image") keep.add(`${c.id}:${c.contentHash}`);
  }
  for (const [key, url] of imageUrls) {
    if (!keep.has(key)) {
      URL.revokeObjectURL(url);
      imageUrls.delete(key);
    }
  }
}

function clearImageUrls() {
  for (const url of imageUrls.values()) URL.revokeObjectURL(url);
  imageUrls.clear();
}

function matchesSearch(text) {
  return !state.search || text.toLowerCase().includes(state.search);
}

function messageSourceLabel(message) {
  return message.sourceLabel || message.appLabel || message.app || "App";
}

/** Clips and forwarded messages in one feed: pinned clips first, then newest first. */
function renderClips() {
  const clipFilters = ["pinned", "image", "URL", "CODE"];
  const showClips = state.filter !== "messages";
  const showMessages = state.filter === "all" || state.filter === "messages";
  const clips = !showClips ? [] : state.clips.filter((c) => {
    if (state.filter === "pinned" && !c.pinned) return false;
    if (state.filter === "image" && c.kind !== "image") return false;
    if ((state.filter === "URL" || state.filter === "CODE") && c.type !== state.filter) return false;
    return matchesSearch(`${c.text || ""} ${c.sourceDeviceName || ""}`);
  });
  const messages = !showMessages || clipFilters.includes(state.filter) ? [] : state.messages.filter((m) =>
    matchesSearch(`${m.text} ${m.title} ${m.sender} ${messageSourceLabel(m)}`));
  const feed = [
    ...clips.map((c) => ({ pinned: c.pinned, at: c.updatedAt, node: () => renderClip(c) })),
    ...messages.map((m) => ({ pinned: false, at: m.postedAt, node: () => renderMessage(m) })),
  ].sort((a, b) => (b.pinned - a.pinned) || (b.at - a.at));

  // Re-rendering replaces the list, so keep the focused reply box (and its caret) alive.
  const active = document.activeElement;
  const focusedReply = active?.dataset?.replyFor;
  const caret = focusedReply ? [active.selectionStart, active.selectionEnd] : null;
  $("clips").replaceChildren(...feed.map((f) => f.node()));
  if (focusedReply) {
    const box = document.querySelector(`[data-reply-for="${CSS.escape(focusedReply)}"]`);
    if (box) { box.focus(); box.setSelectionRange(...caret); }
  }
  $("empty").hidden = state.clips.length + state.messages.length > 0;
}

const replyStatusText = (r) => ({
  QUEUED: "Sending…",
  SENDING: "Sending…",
  SENT: "Sent",
  FAILED: `Failed: ${r.error || "unknown error"}`,
}[r.status] || r.status);

async function sendReply(message, input) {
  const text = input.value;
  if (!text.trim()) return;
  input.disabled = true;
  try {
    const res = await sendToEngine({
      type: "queue-reply",
      messageId: message.id,
      sourceDeviceId: message.sourceDeviceId,
      text,
    });
    if (res.sent) {
      state.replyDrafts.delete(message.id);
      state.replyOpen.delete(message.id);
      renderClips();
    } else {
      input.disabled = false;
    }
  } catch (err) {
    toast(`Couldn't queue reply: ${err.message}`);
    input.disabled = false;
  }
}

function renderMessage(message) {
  const label = messageSourceLabel(message);
  const sourceClass = { SMS: "sms", WHATSAPP: "whatsapp" }[message.source] || "app";
  const item = el("li", { class: "clip message" });
  const replies = state.replies.filter((r) => r.messageId === message.id);
  const open = state.replyOpen.has(message.id);
  const toggle = () => item.classList.toggle("expanded");

  const replyList = replies.length
    ? el("ul", { class: "replies" }, replies.map((r) => el("li", { class: `reply status-${r.status.toLowerCase()}` }, [
        el("span", { class: "reply-text", text: `You: ${r.text}` }),
        el("span", { class: "reply-status", text: replyStatusText(r) }),
      ])))
    : null;

  let replyBox = null;
  if (open) {
    replyBox = el("input", {
      type: "text",
      class: "reply-input",
      maxlength: "4000",
      placeholder: `Reply to ${message.title || label} · Enter to send`,
      "data-reply-for": message.id,
    });
    replyBox.value = state.replyDrafts.get(message.id) || "";
    replyBox.addEventListener("input", () => state.replyDrafts.set(message.id, replyBox.value));
    replyBox.addEventListener("keydown", (e) => {
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing) { e.preventDefault(); sendReply(message, replyBox); }
      if (e.key === "Escape") { state.replyOpen.delete(message.id); renderClips(); }
    });
  }

  // append() would turn a null into the text "null", so drop the parts this message doesn't have.
  item.append(...[
    el("div", { class: "meta" }, [
      el("span", { class: `badge src-${sourceClass}`, text: label }),
      el("span", { class: "title", text: message.title || label }),
      el("span", { class: "time", text: relativeTime(message.postedAt) }),
    ]),
    message.isGroup && message.sender ? el("div", { class: "sender", text: message.sender }) : null,
    el("div", { class: "content", text: message.text, onclick: toggle }),
    replyList,
    replyBox,
    el("div", { class: "actions" }, [
      message.canReply
        ? el("button", {
            type: "button",
            text: open ? "Cancel" : "Reply",
            onclick: () => {
              if (open) state.replyOpen.delete(message.id); else state.replyOpen.add(message.id);
              renderClips();
              if (!open) document.querySelector(`[data-reply-for="${CSS.escape(message.id)}"]`)?.focus();
            },
          })
        : null,
      el("button", { type: "button", text: "Copy", onclick: () => copyText(message.text) }),
      // Only messages that came from a real notification could ever be answered.
      message.canReply || !message.fromNotification
        ? null
        : el("small", { class: "muted", text: "Can't reply: notification is gone on the phone" }),
    ]),
  ].filter(Boolean));
  return item;
}

async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text);
    toast("Copied");
  } catch (err) {
    toast(`Couldn't copy: ${err.message}`);
  }
}

function renderClip(clip) {
  const mine = clip.sourceDeviceId === state.settings.deviceId;
  const item = el("li", { class: `clip${clip.pinned ? " pinned" : ""}` });
  const toggle = () => item.classList.toggle("expanded");
  const content = clip.kind === "image"
    ? el("img", { src: imageUrl(clip), alt: "Copied image", onclick: toggle })
    : el("div", { class: `content${["CODE", "URL", "OTP"].includes(clip.type) ? " code" : ""}`, text: clip.text, onclick: toggle });
  const typeLabel = { TEXT: "Text", URL: "Link", CODE: "Code", OTP: "OTP", EMAIL: "Email", IMAGE: "Image" }[clip.type];
  item.append(
    el("div", { class: "meta" }, [
      el("span", { text: mine ? `${clip.sourceDeviceName} (this computer)` : clip.sourceDeviceName }),
      el("span", { class: "type", text: typeLabel }),
      el("span", { class: "time", text: relativeTime(clip.updatedAt) }),
    ]),
    content,
    el("div", { class: "actions" }, [
      el("button", { type: "button", text: "Copy", onclick: () => copyClip(clip) }),
      clip.type === "URL" ? el("button", { type: "button", text: "Open", onclick: () => chrome.tabs.create({ url: clip.text.trim() }) }) : null,
      el("button", {
        type: "button",
        text: clip.pinned ? "Unpin" : "Pin",
        onclick: () => sendToEngine({ type: "pin-clip", clipId: clip.id, pinned: !clip.pinned }).catch((e) => toast(e.message)),
      }),
      el("button", {
        type: "button",
        text: "Delete",
        onclick: () => sendToEngine({ type: "delete-clip", clipId: clip.id }).catch((e) => toast(e.message)),
      }),
    ]),
  );
  return item;
}

function renderDevices() {
  const label = { STANDARD: "Foreground", SHIZUKU: "Shizuku", ADB: "ADB", WEB: "Web / Chrome" };
  $("devices").replaceChildren(...[...state.devices]
    .sort((a, b) => (b.lastSeenAtMs || 0) - (a.lastSeenAtMs || 0))
    .map((d) => el("li", {}, [
      el("span", { text: d.id === state.settings.deviceId ? `${d.deviceName} (this computer)` : d.deviceName }),
      el("small", { text: `${label[d.backgroundMode] || d.backgroundMode} · seen ${relativeTime(d.lastSeenAtMs || 0)}` }),
    ])));
}

start().catch((err) => toast(`Couldn't start: ${err.message}`));
