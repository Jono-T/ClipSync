// Firestore + crypto plumbing shared by the background engine (offscreen.js) and the popup.
import { initializeApp, deleteApp } from "firebase/app";
import {
  getFirestore, connectFirestoreEmulator, collection, doc, query, where, limit,
  getDocs, getDoc, setDoc, updateDoc, serverTimestamp,
} from "firebase/firestore";
import * as C from "../../web/crypto.js";
import { FIREBASE_CONFIG, FIRESTORE_DATABASE_ID } from "../../web/config.js";

export { C };
export const APP_VERSION = "ext-1";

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

let appCounter = 0;

/** Opens Firestore for these settings. Returns { db, close }. */
export function openDb(settings) {
  const config = settings.emulator
    ? { apiKey: "demo", projectId: "demo-no-project", appId: "demo" }
    : FIREBASE_CONFIG;
  if (!config) throw new Error("Firebase isn't configured: fill in web/config.js and rebuild.");
  const app = initializeApp(config, `clipbridge-${++appCounter}`);
  const db = !settings.emulator && FIRESTORE_DATABASE_ID ? getFirestore(app, FIRESTORE_DATABASE_ID) : getFirestore(app);
  if (settings.emulator) {
    const [host, port] = settings.emulator.split(":");
    connectFirestoreEmulator(db, host, Number(port));
  }
  return { db, close: () => deleteApp(app).catch(() => {}) };
}

export function clipsRef(db, roomKey) {
  return collection(db, "syncRooms", roomKey, "clips");
}

/** Writes a clip, or bumps the existing one with the same keyed hash (same as the Android app). */
export async function writeClip(db, settings, cipher, encrypted, hash) {
  const ref = clipsRef(db, cipher.roomKey);
  const fields = {
    content: encrypted,
    contentHash: hash,
    contentType: "TEXT", // real type is only known after decryption
    sourceDeviceId: settings.deviceId,
    sourceDeviceName: settings.deviceName.slice(0, 100),
    updatedAt: serverTimestamp(),
  };
  const existing = await getDocs(query(ref, where("contentHash", "==", hash), limit(1)));
  if (!existing.empty) await updateDoc(existing.docs[0].ref, fields);
  else await setDoc(doc(ref), { roomKey: cipher.roomKey, ...fields, pinned: false, createdAt: serverTimestamp() });
}

export async function sendText(db, settings, cipher, raw) {
  const text = C.truncateUtf8(raw.trim());
  if (!text) return null;
  await writeClip(db, settings, cipher, await cipher.encryptText(text), await cipher.contentHash(text));
  return text;
}

export async function registerDevice(db, settings, cipher) {
  const ref = doc(db, "syncRooms", cipher.roomKey, "devices", settings.deviceId);
  const fields = {
    deviceName: settings.deviceName.slice(0, 100),
    syncEnabled: !!settings.autoSend,
    backgroundMode: "WEB",
    appVersion: APP_VERSION,
    lastSeenAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
  };
  const existing = await getDoc(ref);
  if (existing.exists()) await updateDoc(ref, fields);
  else await setDoc(ref, { roomKey: cipher.roomKey, ...fields, createdAt: serverTimestamp() });
}

const millis = (ts) => (ts?.toMillis ? ts.toMillis() : 0);

/** Decrypts a clips snapshot. cache: Map(docId -> {payload, value}) to skip unchanged docs. */
export async function decodeClips(snap, cipher, cache) {
  const clips = [];
  const seen = new Set();
  for (const d of snap.docs) {
    seen.add(d.id);
    const data = d.data({ serverTimestamps: "estimate" });
    let cached = cache.get(d.id);
    if (!cached || cached.payload !== data.content) {
      cached = { payload: data.content, value: await cipher.decrypt(data.content) };
      cache.set(d.id, cached);
    }
    if (!cached.value) continue;
    const v = cached.value;
    clips.push({
      id: d.id,
      pinned: !!data.pinned,
      sourceDeviceId: data.sourceDeviceId,
      sourceDeviceName: data.sourceDeviceName,
      contentHash: data.contentHash,
      updatedAt: millis(data.updatedAt) || millis(data.createdAt),
      kind: v.kind,
      text: v.text,
      bytes: v.bytes,
      type: v.kind === "image" ? "IMAGE" : C.classify(v.text),
    });
  }
  for (const id of [...cache.keys()]) if (!seen.has(id)) cache.delete(id);
  clips.sort((a, b) => (b.pinned - a.pinned) || (b.updatedAt - a.updatedAt));
  return clips;
}

export function newest(clips) {
  return clips.reduce((best, c) => (!best || c.updatedAt > best.updatedAt ? c : best), null);
}
