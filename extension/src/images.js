// Image helpers, same behaviour as the Android app.
import * as C from "./crypto.js";

/** JPEG (WebP if transparent), at most 2048 px and 600 KB. Null if it can't fit. */
export async function encodeImage(blob) {
  const bitmap = await createImageBitmap(blob);
  try {
    let scale = Math.min(1, 2048 / Math.max(bitmap.width, bitmap.height));
    const transparent = /png|webp|gif/.test(blob.type) && hasTransparency(bitmap);
    const type = transparent ? "image/webp" : "image/jpeg";
    for (let step = 0; step < 6; step++) {
      const canvas = document.createElement("canvas");
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      const ctx = canvas.getContext("2d");
      if (!transparent) { ctx.fillStyle = "#fff"; ctx.fillRect(0, 0, canvas.width, canvas.height); }
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      for (const quality of [0.85, 0.7, 0.55]) {
        const out = await new Promise((resolve) => canvas.toBlob(resolve, type, quality));
        if (out && out.size <= C.MAX_IMAGE_BYTES) return new Uint8Array(await out.arrayBuffer());
      }
      scale *= 0.75;
    }
    return null;
  } finally {
    bitmap.close();
  }
}

function hasTransparency(bitmap) {
  const size = 64;
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = size;
  const ctx = canvas.getContext("2d", { willReadFrequently: true });
  ctx.drawImage(bitmap, 0, 0, size, size);
  const data = ctx.getImageData(0, 0, size, size).data;
  for (let i = 3; i < data.length; i += 4) if (data[i] < 250) return true;
  return false;
}

/** The async clipboard API only accepts PNG images. */
export async function toPngBlob(bytes) {
  const bitmap = await createImageBitmap(new Blob([bytes], { type: C.imageMimeType(bytes) }));
  try {
    const canvas = document.createElement("canvas");
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    canvas.getContext("2d").drawImage(bitmap, 0, 0);
    return await new Promise((resolve) => canvas.toBlob(resolve, "image/png"));
  } finally {
    bitmap.close();
  }
}

/** Small JPEG thumbnail (<=256px, <=24 KB) stored inline in the clip doc. Null if it can't fit. */
export async function encodeThumbnail(bytesOrBlob, maxDimension = 256, maxBytes = 24_000) {
  let bitmap = null;
  try {
    const blob = bytesOrBlob instanceof Blob
      ? bytesOrBlob
      : new Blob([bytesOrBlob], { type: C.imageMimeType(bytesOrBlob) });
    bitmap = await createImageBitmap(blob);
    let scale = Math.min(1, maxDimension / Math.max(bitmap.width, bitmap.height));
    for (let step = 0; step < 4; step++) {
      const canvas = document.createElement("canvas");
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      const ctx = canvas.getContext("2d");
      ctx.fillStyle = "#fff";
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      for (const quality of [0.7, 0.5, 0.35]) {
        const out = await new Promise((resolve) => canvas.toBlob(resolve, "image/jpeg", quality));
        if (out && out.size <= maxBytes) return new Uint8Array(await out.arrayBuffer());
      }
      scale *= 0.7;
    }
    return null;
  } catch {
    return null;
  } finally {
    bitmap?.close();
  }
}

