// Service worker: keeps the offscreen sync engine running, relays settings to it, and shows
// notifications (offscreen documents can't use chrome.notifications or chrome.storage).
const OFFSCREEN_URL = "offscreen.html";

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

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.target !== "background") return;
  if (msg.type === "engine-ready") {
    // The engine (re)started and needs settings.
    loadSettings().then((settings) => sendResponse({ settings }));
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
    // Open the feed in a tab so the message can be answered.
    chrome.tabs.create({ url: chrome.runtime.getURL("popup.html?tab=1") });
    chrome.notifications.clear(notificationId);
    return;
  }
  if (!notificationId.startsWith("clip:")) return;
  chrome.runtime.sendMessage({ target: "offscreen", type: "copy-clip", clipId: notificationId.slice(5) }).catch(() => {});
  chrome.notifications.clear(notificationId);
}
chrome.notifications.onButtonClicked.addListener((id) => copyFromNotification(id));
chrome.notifications.onClicked.addListener((id) => copyFromNotification(id));

ensureOffscreen();
