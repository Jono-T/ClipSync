// Settings defaults shared by popup.js and core.js without pulling Firebase into the popup.
import * as C from "./crypto.js";

/** Settings kept in chrome.storage.local under "settings". */
export function withDefaults(s = {}) {
  return {
    deviceId: s.deviceId || "web_" + C.toHex(crypto.getRandomValues(new Uint8Array(8))),
    deviceName: s.deviceName || defaultDeviceName(),
    autoSend: s.autoSend ?? true,   // send what you copy on this computer
    autoCopy: s.autoCopy ?? true,   // put incoming text clips on this computer's clipboard
    notify: s.notify ?? true,
    code: s.code, roomKey: s.roomKey, masterHex: s.masterHex,
    emulator: s.emulator, // "127.0.0.1:8085" for local testing only
  };
}

function defaultDeviceName() {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? "Edge" : "Chrome";
  const os = /Windows/.test(ua) ? "Windows" : /Mac OS X/.test(ua) ? "Mac" : /CrOS/.test(ua) ? "ChromeOS" : /Linux/.test(ua) ? "Linux" : "";
  return os ? `${browser} on ${os}` : browser;
}
