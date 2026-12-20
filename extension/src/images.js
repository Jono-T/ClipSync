// Image helpers, same behaviour as the Android app and the web companion.
import { C } from "./core.js";

/** JPEG (WebP if transparent), at most 2048 px and 600 KB. Null if it can't fit. */
export async function encodeImage(blob) {
  const bitmap = await createImageBitmap(blob);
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
  const canvas = document.createElement("canvas");
  canvas.width = bitmap.width;
  canvas.height = bitmap.height;
  canvas.getContext("2d").drawImage(bitmap, 0, 0);
  return new Promise((resolve) => canvas.toBlob(resolve, "image/png"));
}
