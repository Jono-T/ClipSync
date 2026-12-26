// End-to-end encryption for ClipBridge rooms. A byte-for-byte port of the Android app's
// RoomCrypto.kt, so the Chrome extension and the phones can read each other's clips:
//
//   master  = PBKDF2-HMAC-SHA256(code, "clipbridge_e2e_v2", 300k iterations)
//   roomKey = HMAC(master, "room-id")   -> Firestore path
//   encKey  = HMAC(master, "clip-enc")  -> AES-256-GCM key, AAD = roomKey
//   hashKey = HMAC(master, "clip-hash") -> keyed dedupe hash
//
// Text is stored as "e2:" + base64(iv || ciphertext || tag), images as "e2b:" + the same.

const encoder = new TextEncoder();
const decoder = new TextDecoder();

export const KDF_ITERATIONS = 300_000;
const KDF_SALT = "clipbridge_e2e_v2";
const ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const TEXT_PREFIX = "e2:";
const BINARY_PREFIX = "e2b:";
const THUMBNAIL_PREFIX = "e2t:";
const IV_BYTES = 12;

/** Largest text (UTF-8 bytes) the app sends; matches ClipCipher.MAX_PLAINTEXT_BYTES. */
export const MAX_TEXT_BYTES = 74_000;
/** Largest encoded image; matches ImageClipCodec.MAX_ENCODED_BYTES. */
export const MAX_IMAGE_BYTES = 600_000;

// ---------- pairing codes ----------

export function normalizeCode(input) {
  const cleaned = String(input ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  return /^[A-Z0-9]{6,16}$/.test(cleaned) ? cleaned : null;
}

export function formatDisplay(code) {
  const cleaned = String(code ?? "").toUpperCase().replace(/[^A-Z0-9]/g, "");
  return cleaned.length === 8 ? `${cleaned.slice(0, 4)}-${cleaned.slice(4)}` : cleaned;
}

export function generateCode() {
  const out = [];
  const random = new Uint32Array(8);
  crypto.getRandomValues(random);
  for (const n of random) out.push(ALPHABET[n % ALPHABET.length]); // 32 divides 2^32: unbiased
  return formatDisplay(out.join(""));
}

/** The text inside a pairing QR code. Matches PairingLink.kt. */
export function pairingLink(code) {
  return `clipbridge://pair?code=${formatDisplay(code)}`;
}

/** A pairing code from a link or a bare code, or null. */
export function parsePairingText(text) {
  const trimmed = String(text ?? "").trim();
  let candidate = trimmed;
  if (/^clipbridge:\/\//i.test(trimmed)) {
    const match = trimmed.match(/[?&]code=([^&#]+)/);
    if (!match) return null;
    try {
      candidate = decodeURIComponent(match[1]);
    } catch {
      return null;
    }
  }
  // A bare code is letters/digits with optional dashes or spaces; anything else (a URL) isn't.
  if (!/^[A-Za-z0-9\- ]+$/.test(candidate)) return null;
  const normalized = normalizeCode(candidate);
  return normalized ? formatDisplay(normalized) : null;
}

// ---------- byte helpers ----------

export function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

export function fromHex(hex) {
  if (hex.length % 2 !== 0) throw new Error("Invalid hex");
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.substr(i * 2, 2), 16);
  return out;
}

export function toBase64(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export function fromBase64(text) {
  const binary = atob(text);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
  return out;
}

/** Cuts text to at most maxBytes of UTF-8 without splitting a character. */
export function truncateUtf8(text, maxBytes = MAX_TEXT_BYTES) {
  if (text.length * 3 <= maxBytes) return text;
  let bytes = 0;
  let end = 0;
  for (const ch of text) {
    const size = encoder.encode(ch).length;
    if (bytes + size > maxBytes) break;
    bytes += size;
    end += ch.length;
  }
  return text.slice(0, end);
}

export async function sha256Hex(data) {
  const bytes = typeof data === "string" ? encoder.encode(data) : data;
  return toHex(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)));
}

async function hmac(keyBytes, data) {
  const key = await crypto.subtle.importKey("raw", keyBytes, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(await crypto.subtle.sign("HMAC", key, data));
}

// ---------- room secrets ----------

/** Derives the room from a normalized pairing code. Takes a moment (300k PBKDF2 rounds). */
export async function deriveRoom(normalizedCode, iterations = KDF_ITERATIONS) {
  const base = await crypto.subtle.importKey("raw", encoder.encode(normalizedCode), "PBKDF2", false, ["deriveBits"]);
  const master = new Uint8Array(
    await crypto.subtle.deriveBits(
      { name: "PBKDF2", hash: "SHA-256", salt: encoder.encode(KDF_SALT), iterations },
      base,
      256
    )
  );
  const roomKey = toHex(await hmac(master, encoder.encode("room-id")));
  return { roomKey, masterHex: toHex(master) };
}

export async function createCipher({ roomKey, masterHex }) {
  const master = fromHex(masterHex);
  const aesKey = await crypto.subtle.importKey(
    "raw",
    await hmac(master, encoder.encode("clip-enc")),
    { name: "AES-GCM" },
    false,
    ["encrypt", "decrypt"]
  );
  const hashKey = await crypto.subtle.importKey(
    "raw",
    await hmac(master, encoder.encode("clip-hash")),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const aad = encoder.encode(roomKey);

  async function seal(bytes) {
    const iv = crypto.getRandomValues(new Uint8Array(IV_BYTES));
    const sealed = new Uint8Array(
      await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: aad, tagLength: 128 }, aesKey, bytes)
    );
    const out = new Uint8Array(iv.length + sealed.length);
    out.set(iv);
    out.set(sealed, iv.length);
    return toBase64(out);
  }

  async function open(encoded) {
    try {
      const raw = fromBase64(encoded);
      if (raw.length <= IV_BYTES) return null;
      const plain = await crypto.subtle.decrypt(
        { name: "AES-GCM", iv: raw.subarray(0, IV_BYTES), additionalData: aad, tagLength: 128 },
        aesKey,
        raw.subarray(IV_BYTES)
      );
      return new Uint8Array(plain);
    } catch {
      return null;
    }
  }

  return {
    roomKey,
    encryptText: async (text) => TEXT_PREFIX + (await seal(encoder.encode(text))),
    encryptBytes: async (bytes) => BINARY_PREFIX + (await seal(bytes)),
    encryptThumbnail: async (bytes) => THUMBNAIL_PREFIX + (await seal(bytes)),
    /** Returns {kind:"text", text} or {kind:"image", bytes, isThumbnail?}, or null if it isn't ours. */
    async decrypt(payload) {
      if (typeof payload !== "string") return null;
      if (payload.startsWith(THUMBNAIL_PREFIX)) {
        const bytes = await open(payload.slice(THUMBNAIL_PREFIX.length));
        return bytes ? { kind: "image", bytes, isThumbnail: true } : null;
      }
      if (payload.startsWith(BINARY_PREFIX)) {
        const bytes = await open(payload.slice(BINARY_PREFIX.length));
        return bytes ? { kind: "image", bytes, isThumbnail: false } : null;
      }
      if (payload.startsWith(TEXT_PREFIX)) {
        const bytes = await open(payload.slice(TEXT_PREFIX.length));
        return bytes ? { kind: "text", text: decoder.decode(bytes) } : null;
      }
      return null;
    },
    async contentHash(data) {
      const bytes = typeof data === "string" ? encoder.encode(data) : data;
      return toHex(new Uint8Array(await crypto.subtle.sign("HMAC", hashKey, bytes)));
    },
  };
}

// ---------- content type (matches ClipClassifier.kt) ----------

export function classify(text) {
  const t = text.trim();
  if (/^https?:\/\/\S+$/i.test(t)) return "URL";
  if (/^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$/.test(t)) return "EMAIL";
  if (/^\d{4,8}$/.test(t)) return "OTP";
  if (
    (t.includes("{") && t.includes("}")) ||
    t.includes("fun ") ||
    t.includes("const ") ||
    t.includes("import ") ||
    t.includes("adb ") ||
    /SELECT /i.test(t) ||
    (t.split("\n").length >= 3 && (t.includes(";") || t.includes("=>")))
  ) {
    return "CODE";
  }
  return "TEXT";
}

export function imageMimeType(bytes) {
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) return "image/jpeg";
  if (bytes.length >= 4 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) return "image/png";
  if (bytes.length >= 12 && decoder.decode(bytes.subarray(0, 4)) === "RIFF" && decoder.decode(bytes.subarray(8, 12)) === "WEBP") return "image/webp";
  if (bytes.length >= 4 && decoder.decode(bytes.subarray(0, 4)) === "GIF8") return "image/gif";
  return "application/octet-stream";
}
