// Firestore + crypto plumbing shared by the background engine (offscreen.js) and the popup.
import { initializeApp, deleteApp } from "firebase/app";
import {
  getFirestore, connectFirestoreEmulator, collection, doc, query, where,
  getDocs, getDoc, setDoc, updateDoc, runTransaction, writeBatch, serverTimestamp,
} from "firebase/firestore";
import * as C from "./crypto.js";
import { FIREBASE_CONFIG, FIRESTORE_DATABASE_ID } from "./config.js";
import { withDefaults } from "./settings.js";

export { C, withDefaults };
export const APP_VERSION = "ext-1";

let appCounter = 0;

/** Opens Firestore for these settings. Returns { db, close }. */
export function openDb(settings) {
  const config = settings.emulator
    ? { apiKey: "demo", projectId: "demo-no-project", appId: "demo" }
    : FIREBASE_CONFIG;
  if (!config) throw new Error("Firebase isn't configured: fill in extension/src/config.js and rebuild.");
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

export function clipBlobsRef(db, roomKey) {
  return collection(db, "syncRooms", roomKey, "clipBlobs");
}

/** Writes a clip keyed by contentHash via transaction (atomic dedupe, 1 read instead of query). */
export async function writeClip(db, settings, cipher, encrypted, hash, externalBlobPayload = null) {
  const clipRef = doc(clipsRef(db, cipher.roomKey), hash);
  const blobRef = externalBlobPayload ? doc(clipBlobsRef(db, cipher.roomKey), hash) : null;
  const fields = {
    content: encrypted,
    contentHash: hash,
    contentType: "TEXT", // real type is only known after decryption
    sourceDeviceId: settings.deviceId,
    sourceDeviceName: settings.deviceName.slice(0, 100),
    updatedAt: serverTimestamp(),
  };
  await runTransaction(db, async (tx) => {
    const existing = await tx.get(clipRef);
    const existingBlob = blobRef ? await tx.get(blobRef) : null;
    if (existing.exists()) {
      tx.update(clipRef, fields);
    } else {
      tx.set(clipRef, { roomKey: cipher.roomKey, ...fields, pinned: false, createdAt: serverTimestamp() });
    }
    if (blobRef && externalBlobPayload) {
      if (existingBlob?.exists()) {
        tx.update(blobRef, { payload: externalBlobPayload, updatedAt: serverTimestamp() });
      } else {
        tx.set(blobRef, {
          roomKey: cipher.roomKey,
          payload: externalBlobPayload,
          createdAt: serverTimestamp(),
          updatedAt: serverTimestamp(),
        });
      }
    }
  });
}

export async function sendText(db, settings, cipher, raw) {
  const text = C.truncateUtf8(raw.trim());
  if (!text) return null;
  await writeClip(db, settings, cipher, await cipher.encryptText(text), await cipher.contentHash(text));
  return text;
}

/** Fetches and decrypts the full image payload from clipBlobs/{clipId}. */
export async function loadFullImage(db, cipher, clipId) {
  const snap = await getDoc(doc(clipBlobsRef(db, cipher.roomKey), clipId));
  if (!snap.exists()) return null;
  const payload = snap.data()?.payload;
  const plain = await cipher.decrypt(payload);
  return plain?.kind === "image" ? plain.bytes : null;
}

/** Deletes a clip and its optional external blob atomically. */
export async function deleteClipWithBlob(db, roomKey, clipId) {
  const batch = writeBatch(db);
  batch.delete(doc(clipsRef(db, roomKey), clipId));
  batch.delete(doc(clipBlobsRef(db, roomKey), clipId));
  await batch.commit();
}

/** Deletes all unpinned clips and matching clipBlobs in batches. */
export async function clearUnpinnedClips(db, roomKey) {
  const snap = await getDocs(query(clipsRef(db, roomKey), where("pinned", "==", false)));
  if (snap.empty) return 0;
  const docs = snap.docs;
  const chunkSize = 200; // 2 deletes per clip -> 400 ops <= 500 batch limit
  for (let i = 0; i < docs.length; i += chunkSize) {
    const batch = writeBatch(db);
    for (const d of docs.slice(i, i + chunkSize)) {
      batch.delete(d.ref);
      batch.delete(doc(clipBlobsRef(db, roomKey), d.id));
    }
    await batch.commit();
  }
  return docs.length;
}

/** Updates the device doc directly without a pre-read; falls back to setDoc if missing. */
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
  try {
    await updateDoc(ref, fields);
  } catch (err) {
    if (err?.code === "not-found") {
      await setDoc(ref, { roomKey: cipher.roomKey, ...fields, createdAt: serverTimestamp() });
    } else {
      throw err;
    }
  }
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
      isThumbnail: !!v.isThumbnail,
      type: v.kind === "image" ? "IMAGE" : C.classify(v.text),
    });
  }
  for (const id of [...cache.keys()]) if (!seen.has(id)) cache.delete(id);
  clips.sort((a, b) => (b.pinned - a.pinned) || (b.updatedAt - a.updatedAt));
  return clips;
}

// ---------- forwarded phone messages ----------

export function messagesRef(db, roomKey) {
  return collection(db, "syncRooms", roomKey, "messages");
}

export function repliesRef(db, roomKey) {
  return collection(db, "syncRooms", roomKey, "replies");
}

/** Display name of a message's source app: "SMS", "WhatsApp", or the app's own name. */
export function sourceLabel(message) {
  if (message.source === "SMS") return "SMS";
  if (message.source === "WHATSAPP") return "WhatsApp";
  return message.appLabel || message.app || "App";
}

/** Decrypts a messages snapshot (same cache contract as decodeClips), newest first. */
export async function decodeMessages(snap, cipher, cache) {
  const messages = [];
  const seen = new Set();
  for (const d of snap.docs) {
    seen.add(d.id);
    const data = d.data({ serverTimestamps: "estimate" });
    let cached = cache.get(d.id);
    if (!cached || cached.payload !== data.payload) {
      const plain = await cipher.decrypt(data.payload);
      let value = null;
      if (plain?.kind === "text") {
        try { value = JSON.parse(plain.text); } catch { value = null; }
      }
      cached = { payload: data.payload, value };
      cache.set(d.id, cached);
    }
    const v = cached.value;
    if (!v || typeof v.text !== "string") continue;
    messages.push({
      id: d.id,
      sourceDeviceId: data.sourceDeviceId,
      canReply: !!data.canReply,
      createdAt: millis(data.createdAt),
      postedAt: Number(v.postedAt) || millis(data.createdAt),
      app: String(v.app || ""),
      appLabel: String(v.appLabel || ""),
      source: String(v.source || "APP"),
      title: String(v.title || ""),
      sender: String(v.sender || ""),
      isGroup: !!v.isGroup,
      text: v.text,
      // Test messages from the phone app have no notification behind them.
      fromNotification: !!v.key,
    });
  }
  for (const id of [...cache.keys()]) if (!seen.has(id)) cache.delete(id);
  messages.sort((a, b) => b.postedAt - a.postedAt);
  return messages;
}

/** Decrypts a replies snapshot: [{id, messageId, text, status, error, createdAt}]. */
export async function decodeReplies(snap, cipher, cache) {
  const replies = [];
  const seen = new Set();
  for (const d of snap.docs) {
    seen.add(d.id);
    const data = d.data({ serverTimestamps: "estimate" });
    let cached = cache.get(d.id);
    if (!cached || cached.payload !== data.payload) {
      const plain = await cipher.decrypt(data.payload);
      cached = { payload: data.payload, value: plain?.kind === "text" ? plain.text : null };
      cache.set(d.id, cached);
    }
    replies.push({
      id: d.id,
      messageId: data.messageId,
      text: cached.value ?? "",
      status: data.status,
      error: data.error || "",
      createdAt: millis(data.createdAt),
    });
  }
  for (const id of [...cache.keys()]) if (!seen.has(id)) cache.delete(id);
  replies.sort((a, b) => a.createdAt - b.createdAt);
  return replies;
}

/** Queues a reply; the phone that forwarded the message sends it through the notification. */
export async function queueReply(db, settings, cipher, message, raw) {
  const text = C.truncateUtf8(raw.trim(), 4000);
  if (!text) return null;
  await setDoc(doc(repliesRef(db, cipher.roomKey)), {
    roomKey: cipher.roomKey,
    messageId: message.id,
    targetDeviceId: message.sourceDeviceId,
    sourceDeviceId: settings.deviceId,
    payload: await cipher.encryptText(text),
    status: "QUEUED",
    error: "",
    createdAt: serverTimestamp(),
    updatedAt: serverTimestamp(),
  });
  return text;
}

export function newest(clips) {
  return clips.reduce((best, c) => (!best || c.updatedAt > best.updatedAt ? c : best), null);
}
