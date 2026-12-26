// The ClipBridge popup: pairing, history, sending, settings. Background syncing and the single
// Firestore connection live in offscreen.js; this page connects to it over a runtime port.
import qrcode from "./vendor/qrcode.mjs";
import * as C from "./crypto.js";
import { withDefaults } from "./settings.js";
import { encodeImage, encodeThumbnail, toPngBlob } from "./images.js";

const $ = (id) => document.getElementById(id);
const state = {
  settings: null, paired: false, port: null, clips: [], devices: [], filter: "all", search: "",
  syncStatus: "paused",
  messages: [], replies: [],
  lastSeenMessageAt: 0,
  selectedIndex: -1,
  replyOpen: new Set(),    // message ids with the inline reply box open
  replyDrafts: new Map(),  // message id -> text typed so far
  fullImages: new Map(),   // clipId -> Uint8Array (fetched on demand from clipBlobs)
};
let roomToken = 0;
let currentFeed = [];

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

function updateSyncDot() {
  const dot = $("sync-dot");
  dot.hidden = !state.settings?.roomKey;
  dot.dataset.status = state.syncStatus;
  const labels = {
    live: "Live sync connected",
    connecting: "Connecting…",
    paused: "Sync paused",
    error: "Sync error — check connection",
  };
  dot.title = labels[state.syncStatus] || state.syncStatus;
}

function show(view) {
  for (const id of ["view-pair", "view-main", "view-settings"]) $(id).hidden = id !== view;
  const paired = !!state.settings.roomKey;
  $("show-qr").hidden = !paired;
  updateSyncDot();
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
  const { settings, lastSeenMessageAt } = await chrome.storage.local.get(["settings", "lastSeenMessageAt"]);
  state.settings = withDefaults(settings);
  state.lastSeenMessageAt = Number(lastSeenMessageAt) || 0;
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
  state.syncStatus = "paused";
  state.clips = [];
  state.messages = [];
  state.replies = [];
  state.devices = [];
  state.selectedIndex = -1;
  state.fullImages.clear();
  clearImageUrls();
  updateSyncDot();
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
      state.syncStatus = msg.syncStatus || state.syncStatus;
      updateSyncDot();
      state.clips = deserializeClips(msg.clips || []);
      state.messages = msg.messages || [];
      state.replies = msg.replies || [];
      state.devices = msg.devices || [];
      if (state.filter === "messages") markMessagesSeen();
      pruneImageUrls();
      renderClips();
      renderDevices();
    } else if (msg.type === "status") {
      state.syncStatus = msg.syncStatus || "paused";
      updateSyncDot();
    } else if (msg.type === "clips") {
      state.clips = deserializeClips(msg.clips || []);
      pruneImageUrls();
      renderClips();
    } else if (msg.type === "messages") {
      state.messages = msg.messages || [];
      if (state.filter === "messages") markMessagesSeen();
      renderClips();
    } else if (msg.type === "replies") {
      state.replies = msg.replies || [];
      renderClips();
    } else if (msg.type === "devices") {
      state.devices = msg.devices || [];
      renderDevices();
    } else if (msg.type === "error") {
      state.syncStatus = "error";
      updateSyncDot();
      toast(msg.message);
    }
  });
  port.onDisconnect.addListener(() => {
    if (state.port === port) {
      state.port = null;
      state.syncStatus = "paused";
      updateSyncDot();
    }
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
    const thumb = await encodeThumbnail(bytes);
    const payload = { type: "send-image", bytesBase64: C.toBase64(bytes) };
    if (thumb) payload.thumbnailBase64 = C.toBase64(thumb);
    await sendToEngine(payload);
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

async function resolveFullImageBytes(clip) {
  if (!clip.isThumbnail) return clip.bytes;
  const cached = state.fullImages.get(clip.id);
  if (cached) return cached;
  const res = await sendToEngine({ type: "get-full-image", clipId: clip.id });
  const full = C.fromBase64(res.bytesBase64);
  state.fullImages.set(clip.id, full);
  return full;
}

async function copyClip(clip) {
  try {
    if (clip.kind === "image") {
      if (clip.isThumbnail) toast("Loading full image…");
      const bytes = await resolveFullImageBytes(clip);
      await navigator.clipboard.write([new ClipboardItem({ "image/png": await toPngBlob(bytes) })]);
    } else {
      await navigator.clipboard.writeText(clip.text);
    }
    toast(`Copied from ${clip.sourceDeviceName}`);
  } catch (err) {
    toast(`Couldn't copy: ${err.message}`);
  }
}

function markMessagesSeen() {
  const maxAt = state.messages.reduce((m, msg) => Math.max(m, msg.postedAt || 0), state.lastSeenMessageAt);
  if (maxAt > state.lastSeenMessageAt) {
    state.lastSeenMessageAt = maxAt;
    chrome.storage.local.set({ lastSeenMessageAt: maxAt }).catch(() => {});
  }
}

function setFilter(next) {
  state.filter = next;
  state.selectedIndex = -1;
  for (const btn of $("filter-tabs").querySelectorAll(".pill")) {
    const active = btn.dataset.filter === next;
    btn.classList.toggle("active", active);
    btn.setAttribute("aria-selected", String(active));
  }
  if (next === "messages") markMessagesSeen();
  renderClips();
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

  $("search").addEventListener("input", (e) => {
    state.search = e.target.value.trim().toLowerCase();
    state.selectedIndex = -1;
    renderClips();
  });
  $("filter-tabs").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-filter]");
    if (btn) setFilter(btn.dataset.filter);
  });
  $("clear-filters").addEventListener("click", () => {
    $("search").value = "";
    state.search = "";
    setFilter("all");
  });
  $("clear-unpinned").addEventListener("click", async () => {
    const unpinnedCount = state.clips.filter((c) => !c.pinned).length;
    if (unpinnedCount === 0) return toast("No unpinned clips to clear");
    if (!confirm(`Delete ${unpinnedCount} unpinned clip${unpinnedCount === 1 ? "" : "s"}? Pinned clips stay.`)) return;
    try {
      const res = await sendToEngine({ type: "clear-unpinned" });
      toast(`Cleared ${res.deleted ?? unpinnedCount} clip${(res.deleted ?? unpinnedCount) === 1 ? "" : "s"}`);
    } catch (err) {
      toast(`Couldn't clear: ${err.message}`);
    }
  });
  document.addEventListener("keydown", (e) => {
    if ($("view-main").hidden || $("qr-dialog").open) return;
    const tag = document.activeElement?.tagName;
    const editing = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || document.activeElement?.isContentEditable;
    if (e.key === "/" && !editing && !e.ctrlKey && !e.metaKey && !e.altKey) {
      e.preventDefault();
      $("search").focus();
      $("search").select();
      return;
    }
    if (editing || currentFeed.length === 0) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      state.selectedIndex = Math.min(currentFeed.length - 1, state.selectedIndex + 1);
      updateSelectionHighlight();
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      state.selectedIndex = Math.max(0, state.selectedIndex <= 0 ? 0 : state.selectedIndex - 1);
      updateSelectionHighlight();
    } else if (e.key === "Enter" && state.selectedIndex >= 0 && state.selectedIndex < currentFeed.length) {
      e.preventDefault();
      currentFeed[state.selectedIndex].onCopy();
    }
  });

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
function imageUrl(clip, overrideBytes = null) {
  const key = overrideBytes ? `full:${clip.id}:${clip.contentHash}` : `${clip.id}:${clip.contentHash}`;
  const bytes = overrideBytes || clip.bytes;
  if (!imageUrls.has(key)) imageUrls.set(key, URL.createObjectURL(new Blob([bytes], { type: C.imageMimeType(bytes) })));
  return imageUrls.get(key);
}

function pruneImageUrls() {
  const keep = new Set();
  const keepIds = new Set();
  for (const c of state.clips) {
    keepIds.add(c.id);
    if (c.kind === "image") {
      keep.add(`${c.id}:${c.contentHash}`);
      keep.add(`full:${c.id}:${c.contentHash}`);
    }
  }
  for (const id of state.fullImages.keys()) if (!keepIds.has(id)) state.fullImages.delete(id);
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

function updateUnreadBadge() {
  const unread = state.filter === "messages"
    ? 0
    : state.messages.filter((m) => (m.postedAt || 0) > state.lastSeenMessageAt).length;
  const badge = $("msg-badge");
  badge.hidden = unread === 0;
  badge.textContent = unread > 99 ? "99+" : String(unread);
}

function groupMessageThreads(messages) {
  const byKey = new Map();
  for (const m of messages) {
    const key = `${m.source}|${m.title || messageSourceLabel(m)}|${m.sourceDeviceId || ""}`;
    if (!byKey.has(key)) byKey.set(key, []);
    byKey.get(key).push(m);
  }
  return [...byKey.values()].map((msgs) => {
    msgs.sort((a, b) => a.postedAt - b.postedAt);
    return { messages: msgs, latestAt: msgs[msgs.length - 1].postedAt };
  });
}

function updateSelectionHighlight() {
  const items = $("clips").children;
  for (let i = 0; i < items.length; i++) {
    items[i].classList.toggle("selected", i === state.selectedIndex);
    if (i === state.selectedIndex) items[i].scrollIntoView({ block: "nearest" });
  }
}

function formatOtp(text) {
  const digits = text.trim();
  if (digits.length === 6) return `${digits.slice(0, 3)} ${digits.slice(3)}`;
  if (digits.length === 8) return `${digits.slice(0, 4)} ${digits.slice(4)}`;
  return digits;
}

/** Clips and grouped message threads in one feed: pinned clips first, then newest first. */
function renderClips() {
  updateUnreadBadge();
  const clipFilters = ["pinned", "image", "TEXT", "URL", "CODE", "OTP"];
  const showClips = state.filter !== "messages";
  const showMessages = state.filter === "all" || state.filter === "messages";
  const clips = !showClips ? [] : state.clips.filter((c) => {
    if (state.filter === "pinned" && !c.pinned) return false;
    if (state.filter === "image" && c.kind !== "image") return false;
    if (["TEXT", "URL", "CODE", "OTP"].includes(state.filter) && c.type !== state.filter) return false;
    return matchesSearch(`${c.text || ""} ${c.sourceDeviceName || ""}`);
  });
  const messages = !showMessages || clipFilters.includes(state.filter) ? [] : state.messages.filter((m) =>
    matchesSearch(`${m.text} ${m.title} ${m.sender} ${messageSourceLabel(m)}`));
  const threads = groupMessageThreads(messages);

  currentFeed = [
    ...clips.map((c) => ({ pinned: c.pinned, at: c.updatedAt, node: () => renderClip(c), onCopy: () => copyClip(c) })),
    ...threads.map((t) => {
      const latest = t.messages[t.messages.length - 1];
      return { pinned: false, at: t.latestAt, node: () => renderThread(t), onCopy: () => copyText(latest.text) };
    }),
  ].sort((a, b) => (b.pinned - a.pinned) || (b.at - a.at));

  if (state.selectedIndex >= currentFeed.length) state.selectedIndex = currentFeed.length - 1;

  // Re-rendering replaces the list, so keep the focused reply box (and its caret) alive.
  const active = document.activeElement;
  const focusedReply = active?.dataset?.replyFor;
  const caret = focusedReply ? [active.selectionStart, active.selectionEnd] : null;
  $("clips").replaceChildren(...currentFeed.map((f) => f.node()));
  if (focusedReply) {
    const box = document.querySelector(`[data-reply-for="${CSS.escape(focusedReply)}"]`);
    if (box) { box.focus(); box.setSelectionRange(...caret); }
  }
  updateSelectionHighlight();

  const totalItems = state.clips.length + state.messages.length;
  const hasFilter = state.filter !== "all" || state.search.length > 0;
  $("empty").hidden = currentFeed.length > 0;
  if (currentFeed.length === 0) {
    $("empty-text").textContent = totalItems > 0 && hasFilter
      ? "No items match your current filter."
      : "No clips or messages yet. Copy something here or on your phone.";
    $("clear-filters").hidden = !(totalItems > 0 && hasFilter);
  }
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

function renderThread(thread) {
  const msgs = thread.messages;
  const latest = msgs[msgs.length - 1];
  const replyTarget = [...msgs].reverse().find((m) => m.canReply) || null;
  const label = messageSourceLabel(latest);
  const sourceClass = { SMS: "sms", WHATSAPP: "whatsapp" }[latest.source] || "app";
  const item = el("li", { class: "clip message" });
  const toggle = () => item.classList.toggle("expanded");

  const open = replyTarget ? state.replyOpen.has(replyTarget.id) : false;
  let replyBox = null;
  if (open && replyTarget) {
    replyBox = el("input", {
      type: "text",
      class: "reply-input",
      maxlength: "4000",
      placeholder: `Reply to ${replyTarget.title || label} · Enter to send`,
      "data-reply-for": replyTarget.id,
    });
    replyBox.value = state.replyDrafts.get(replyTarget.id) || "";
    replyBox.addEventListener("input", () => state.replyDrafts.set(replyTarget.id, replyBox.value));
    replyBox.addEventListener("keydown", (e) => {
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing) { e.preventDefault(); sendReply(replyTarget, replyBox); }
      if (e.key === "Escape") { state.replyOpen.delete(replyTarget.id); renderClips(); }
    });
  }

  const msgNodes = msgs.map((m) => {
    const replies = state.replies.filter((r) => r.messageId === m.id);
    const replyList = replies.length
      ? el("ul", { class: "replies" }, replies.map((r) => el("li", { class: `reply status-${r.status.toLowerCase()}` }, [
          el("span", { class: "reply-text", text: `You: ${r.text}` }),
          el("span", { class: "reply-status", text: replyStatusText(r) }),
        ])))
      : null;
    const head = (m.isGroup && m.sender) || msgs.length > 1
      ? el("div", { class: "thread-msg-head" }, [
          m.isGroup && m.sender ? el("span", { class: "sender", text: m.sender }) : null,
          msgs.length > 1 ? el("span", { class: "thread-msg-time", text: relativeTime(m.postedAt) }) : null,
        ])
      : null;
    return el("div", { class: "thread-msg" }, [
      head,
      el("div", { class: "content", text: m.text, onclick: toggle }),
      replyList,
    ]);
  });

  item.append(
    el("div", { class: "meta" }, [
      el("span", { class: `badge src-${sourceClass}`, text: label }),
      el("span", { class: "title", text: latest.title || label }),
      msgs.length > 1 ? el("span", { class: "thread-count", text: String(msgs.length) }) : null,
      el("span", { class: "time", text: relativeTime(latest.postedAt) }),
    ]),
    el("div", { class: "thread-messages" }, msgNodes),
    replyBox,
    el("div", { class: "actions" }, [
      replyTarget
        ? el("button", {
            type: "button",
            text: open ? "Cancel" : "Reply",
            onclick: () => {
              if (open) state.replyOpen.delete(replyTarget.id); else state.replyOpen.add(replyTarget.id);
              renderClips();
              if (!open) document.querySelector(`[data-reply-for="${CSS.escape(replyTarget.id)}"]`)?.focus();
            },
          })
        : null,
      el("button", { type: "button", text: "Copy", onclick: () => copyText(latest.text) }),
      replyTarget ? null : el("small", { class: "muted", text: "Can't reply: notification is gone on the phone" }),
    ]),
  );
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
  let content;
  if (clip.kind === "image") {
    const imgEl = el("img", {
      src: imageUrl(clip, state.fullImages.get(clip.id) || null),
      alt: "Copied image",
      onclick: async () => {
        const expanded = item.classList.toggle("expanded");
        if (expanded && clip.isThumbnail && !state.fullImages.has(clip.id)) {
          try {
            const full = await resolveFullImageBytes(clip);
            imgEl.src = imageUrl(clip, full);
          } catch (err) {
            toast(`Couldn't load full image: ${err.message}`);
          }
        }
      },
    });
    content = imgEl;
  } else if (clip.type === "OTP") {
    content = el("div", { class: "content otp", text: formatOtp(clip.text), onclick: toggle });
  } else {
    content = el("div", { class: `content${["CODE", "URL"].includes(clip.type) ? " code" : ""}`, text: clip.text, onclick: toggle });
  }
  const typeLabel = { TEXT: "Text", URL: "Link", CODE: "Code", OTP: "OTP", EMAIL: "Email", IMAGE: "Image" }[clip.type];
  item.append(
    el("div", { class: "meta" }, [
      el("span", { text: mine ? `${clip.sourceDeviceName} (this computer)` : clip.sourceDeviceName }),
      el("span", { class: "type", text: typeLabel }),
      el("span", { class: "time", text: relativeTime(clip.updatedAt) }),
    ]),
    content,
    el("div", { class: "actions" }, [
      el("button", { type: "button", class: clip.type === "OTP" ? "primary" : "", text: clip.type === "OTP" ? "Copy code" : "Copy", onclick: () => copyClip(clip) }),
      clip.type === "URL" ? el("button", { type: "button", text: "Open", onclick: () => chrome.tabs.create({ url: clip.text.trim() }) }) : null,
      clip.type === "EMAIL" ? el("button", { type: "button", text: "Email", onclick: () => chrome.tabs.create({ url: `mailto:${clip.text.trim()}` }) }) : null,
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
