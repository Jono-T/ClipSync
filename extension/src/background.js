// Service worker: keeps the offscreen sync engine running, relays settings to it, and shows
// notifications (offscreen documents can't use chrome.notifications or chrome.storage).
const OFFSCREEN_URL = "offscreen.html";
const IDLE_SECONDS = 60;

async function ensureOffscreen() {
  const contexts = await chrome.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT"] });
  if (contexts.length > 0) return;
  try {
    await chrome.offscreen.createDocument({
      url: OFFSCREEN_URL,
      reasons: ["CLIPBOARD"],
      justification: "Watch the clipboard and sync it with your paired ClipBridge phones.",
    });
  } catch (err) {
    if (!String(err?.message).includes("Only a single offscreen")) throw err;
  }
}

async function loadSettings() {
  const { settings } = await chrome.storage.local.get("settings");
  return settings || {};
}

async function pushSettingsToEngine() {
  await ensureOffscreen();
  const settings = await loadSettings();
  chrome.runtime.sendMessage({ target: "offscreen", type: "settings", settings }).catch(() => {});
}

async function openOrFocusTab() {
  const url = chrome.runtime.getURL("popup.html?tab=1");
  const [existing] = await chrome.tabs.query({ url: `${chrome.runtime.getURL("popup.html")}*` });
  if (existing?.id != null) {
    try {
      await chrome.tabs.update(existing.id, { active: true });
      if (existing.windowId != null) await chrome.windows.update(existing.windowId, { focused: true });
      return;
    } catch {
      // Tab or window closed between query and update; open a new one instead.
    }
  }
  await chrome.tabs.create({ url });
}

chrome.runtime.onInstalled.addListener(() => {
  chrome.alarms.create("keepalive", { periodInMinutes: 1 });
  pushSettingsToEngine();
});
chrome.runtime.onStartup.addListener(pushSettingsToEngine);
chrome.alarms.onAlarm.addListener((alarm) => {
  // Recreates the engine if Chrome ever closed it.
  if (alarm.name === "keepalive") ensureOffscreen();
});
chrome.storage.onChanged.addListener((changes, area) => {
  if (area === "local" && changes.settings) pushSettingsToEngine();
});
chrome.idle.onStateChanged.addListener((state) => {
  chrome.runtime.sendMessage({ target: "offscreen", type: "idle-state", state }).catch(() => {});
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.target !== "background") return;
  if (msg.type === "ensure-offscreen") {
    ensureOffscreen().then(
      () => sendResponse({ ok: true }),
      (err) => sendResponse({ ok: false, error: String(err?.message || err) }),
    );
    return true;
  }
  if (msg.type === "engine-ready") {
    // The engine (re)started and needs settings and the current idle state.
    Promise.all([loadSettings(), chrome.idle.queryState(IDLE_SECONDS).catch(() => "active")])
      .then(([settings, idleState]) => sendResponse({ settings, idleState }));
    return true;
  }
  if (msg.type === "save-settings") {
    // Engine-side changes (e.g. a generated device id) are saved here.
    loadSettings().then((s) => chrome.storage.local.set({ settings: { ...s, ...msg.patch } }));
  }
  if (msg.type === "notify") {
    const buttons = msg.canCopy ? [{ title: "Copy" }] : [];
    // Message notifications arrive with clipId "msg:<id>" and get the id "msg:<id>".
    const id = String(msg.clipId).startsWith("msg:") ? msg.clipId : `clip:${msg.clipId}`;
    chrome.notifications.create(id, {
      type: msg.imageUrl ? "image" : "basic",
      iconUrl: "icons/icon128.png",
      imageUrl: msg.imageUrl,
      title: msg.title,
      message: msg.message || " ",
      buttons,
      priority: 0,
    });
  }
  if (msg.type === "badge") {
    chrome.action.setBadgeText({ text: msg.text || "" });
    chrome.action.setBadgeBackgroundColor({ color: msg.color || "#3a63d8" });
  }
});

function copyFromNotification(notificationId) {
  if (notificationId.startsWith("msg:")) {
    // Focus an existing ClipBridge tab or open one so the message can be answered.
    openOrFocusTab().catch(() => {});
    chrome.notifications.clear(notificationId);
    return;
  }
  if (!notificationId.startsWith("clip:")) return;
  chrome.runtime.sendMessage({ target: "offscreen", type: "copy-clip", clipId: notificationId.slice(5) }).catch(() => {});
  chrome.notifications.clear(notificationId);
}
chrome.notifications.onButtonClicked.addListener((id) => copyFromNotification(id));
chrome.notifications.onClicked.addListener((id) => copyFromNotification(id));

chrome.idle.setDetectionInterval(IDLE_SECONDS);
ensureOffscreen();
