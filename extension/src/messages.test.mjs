// node --test extension/src/messages.test.mjs (after npm install in extension/)
import { test } from "node:test";
import assert from "node:assert/strict";
import * as C from "./crypto.js";
import { decodeMessages, decodeReplies, sourceLabel } from "./core.js";

const fakeSnap = (docs) => ({
  docs: docs.map(([id, data]) => ({ id, data: () => data })),
});

test("forwarded messages decrypt, skip foreign payloads and sort newest first", async () => {
  const room = await C.deriveRoom("K7M9P4X2", 1000);
  const cipher = await C.createCipher(room);
  const other = await C.createCipher(await C.deriveRoom("ZZZZ9999", 1000));
  const payload = async (c, m) => c.encryptText(JSON.stringify(m));
  const snap = fakeSnap([
    ["a", { payload: await payload(cipher, { v: 1, app: "com.whatsapp", source: "WHATSAPP", title: "Family", sender: "Mum", isGroup: true, text: "Dinner?", postedAt: 1000, key: "k1" }), sourceDeviceId: "android_1", canReply: true }],
    ["b", { payload: await payload(cipher, { v: 1, app: "com.google.android.apps.messaging", source: "SMS", title: "Bob", sender: "Bob", text: "Hi", postedAt: 2000 }), sourceDeviceId: "android_1", canReply: false }],
    ["c", { payload: await payload(other, { text: "not ours", postedAt: 3000 }), sourceDeviceId: "x", canReply: true }],
    ["d", { payload: await cipher.encryptText("not json"), sourceDeviceId: "x", canReply: true }],
  ]);
  const cache = new Map();
  const messages = await decodeMessages(snap, cipher, cache);
  assert.deepEqual(messages.map((m) => m.id), ["b", "a"]);
  assert.equal(messages[1].sender, "Mum");
  assert.equal(messages[1].isGroup, true);
  assert.equal(messages[1].canReply, true);
  assert.equal(messages[1].fromNotification, true);
  assert.equal(messages[0].fromNotification, false);
  assert.equal(sourceLabel(messages[0]), "SMS");
  assert.equal(sourceLabel(messages[1]), "WhatsApp");
  assert.equal(sourceLabel({ source: "APP", appLabel: "Telegram" }), "Telegram");

  // Removed docs leave the cache.
  await decodeMessages(fakeSnap([]), cipher, cache);
  assert.equal(cache.size, 0);
});

test("replies decrypt with their status, oldest first", async () => {
  const cipher = await C.createCipher(await C.deriveRoom("K7M9P4X2", 1000));
  const snap = fakeSnap([
    ["r2", { messageId: "a", payload: await cipher.encryptText("On my way"), status: "FAILED", error: "notification expired", createdAt: { toMillis: () => 20 } }],
    ["r1", { messageId: "a", payload: await cipher.encryptText("Yes"), status: "SENT", error: "", createdAt: { toMillis: () => 10 } }],
  ]);
  const replies = await decodeReplies(snap, cipher, new Map());
  assert.deepEqual(replies.map((r) => [r.id, r.text, r.status]), [["r1", "Yes", "SENT"], ["r2", "On my way", "FAILED"]]);
  assert.equal(replies[1].error, "notification expired");
});
