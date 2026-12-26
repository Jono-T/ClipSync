// Run with: node --test extension/src/crypto.test.mjs
// Uses the same fixed vectors as RoomCryptoTest.kt, so the web and Android apps provably agree.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  deriveRoom, createCipher, parsePairingText, pairingLink, generateCode, normalizeCode,
  truncateUtf8, classify, imageMimeType,
} from "./crypto.js";

const VECTOR_ROOM = "540a6a00acd005218a57abc5ef2f39bdd175ea6d77839c965d0065e9820ed595";
const VECTOR_MASTER = "44c7bcfaf86c1c981d32359bdcc1e5a6c90abd089710dfb031f56e0b3c237e9b";
const VECTOR_TEXT = "e2:AAECAwQFBgcICQoLNGha0UgPgH/YoNcVoKWWrxhRhurz3yYf+vfz8rr3P8zABdAjgPK1MuHd";
const VECTOR_IMAGE = "e2b:AAECAwQFBgcICQoLg9XJXSYt5Ql5CMVds5023K2u/6E165Kk";

test("derives the same room as the Android app", async () => {
  const room = await deriveRoom("K7M9P4X2");
  assert.equal(room.roomKey, VECTOR_ROOM);
  assert.equal(room.masterHex, VECTOR_MASTER);
});

test("decrypts clips made by the Android app", async () => {
  const cipher = await createCipher({ roomKey: VECTOR_ROOM, masterHex: VECTOR_MASTER });
  assert.deepEqual(await cipher.decrypt(VECTOR_TEXT), { kind: "text", text: "Hello from ClipBridge 👋" });
  const image = await cipher.decrypt(VECTOR_IMAGE);
  assert.equal(image.kind, "image");
  assert.deepEqual([...image.bytes], [0xff, 0xd8, 0xff, 0xe0, 1, 2, 3, 4]);
  assert.equal(
    await cipher.contentHash("Hello from ClipBridge 👋"),
    "6ad4b1a6dcaaa082045ed36f6258d3a09f57d1bf63c547fd0be0cf1ed7aa49e6"
  );
});

test("round-trips and rejects other rooms and tampering", async () => {
  const a = await createCipher(await deriveRoom("AAAA2222", 1000));
  const b = await createCipher(await deriveRoom("BBBB3333", 1000));
  const sealed = await a.encryptText("secret");
  assert.deepEqual(await a.decrypt(sealed), { kind: "text", text: "secret" });
  assert.equal(await b.decrypt(sealed), null);
  assert.equal(await a.decrypt(sealed.slice(0, -4) + "AAAA"), null);
  assert.equal(await a.decrypt("plaintext from an old client"), null);
  const img = await a.encryptBytes(new Uint8Array([1, 2, 3]));
  assert.ok(img.startsWith("e2b:"));
  assert.deepEqual([...(await a.decrypt(img)).bytes], [1, 2, 3]);
});

test("pairing codes and links match the Android format", () => {
  assert.equal(pairingLink("k7m9p4x2"), "clipbridge://pair?code=K7M9-P4X2");
  assert.equal(parsePairingText("clipbridge://pair?code=K7M9-P4X2"), "K7M9-P4X2");
  assert.equal(parsePairingText("clipbridge://pair?code=%E0%A4%A"), null);
  assert.equal(parsePairingText(" k7m9 p4x2 "), "K7M9-P4X2");
  assert.equal(parsePairingText("https://example.com"), null);
  const code = generateCode();
  assert.match(code, /^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/);
  assert.equal(normalizeCode(code).length, 8);
});

test("round-trips e2t thumbnails and rejects other rooms", async () => {
  const a = await createCipher(await deriveRoom("AAAA2222", 1000));
  const b = await createCipher(await deriveRoom("BBBB3333", 1000));
  const thumb = await a.encryptThumbnail(new Uint8Array([0xff, 0xd8, 0xff, 0xe0]));
  assert.ok(thumb.startsWith("e2t:"));
  const opened = await a.decrypt(thumb);
  assert.equal(opened.kind, "image");
  assert.equal(opened.isThumbnail, true);
  assert.deepEqual([...opened.bytes], [0xff, 0xd8, 0xff, 0xe0]);
  assert.equal(await b.decrypt(thumb), null);
});

test("helpers", () => {
  assert.equal(truncateUtf8("héllo", 3), "hé");
  assert.equal(truncateUtf8("👋👋", 5), "👋");
  assert.equal(classify("https://a.com/x"), "URL");
  assert.equal(classify("123456"), "OTP");
  assert.equal(imageMimeType(new Uint8Array([0x89, 0x50, 0x4e, 0x47])), "image/png");
});

test("matches shared classifier vectors", () => {
  const raw = readFileSync(new URL("../../shared/classifier_vectors.json", import.meta.url), "utf8");
  const vectors = JSON.parse(raw);
  assert.ok(vectors.length > 0);
  for (const { input, expected } of vectors) {
    assert.equal(classify(input), expected, `Mismatch for input: <${input}>`);
  }
});
