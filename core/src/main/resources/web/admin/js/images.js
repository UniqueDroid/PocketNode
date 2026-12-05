// Chat images: picked, dropped or pasted files are decoded, scaled to at most 1600 px on the long side and encoded
// again in the browser, then hashed. Re-encoding every image also applies the EXIF orientation and drops metadata
// (such as the location of a photo). The result is what is stored (imageStore.js) and sent, byte for byte.
import { sha256Hex } from './sha256.js';

/** Most images in one request, history included (the server's limit). */
export const MAX_IMAGES = 4;
/** The server's limit per image. */
export const MAX_IMAGE_BYTES = 10 * 1024 * 1024;
export const MAX_SIDE = 1600;
export const IMAGE_TYPES = ['image/jpeg', 'image/png', 'image/webp', 'image/gif'];
/** For the file picker. */
export const IMAGE_ACCEPT = IMAGE_TYPES.join(',');

const QUALITY = 0.9;

/** An image that cannot be used; code: unsupported, unreadable, too_large. */
export class ImageError extends Error {
  constructor(code, name) {
    super(code);
    this.name = 'ImageError';
    this.code = code;
    this.fileName = name;
  }
}

export function isImage(file) {
  return IMAGE_TYPES.includes(file.type);
}

/** Image files of a drop or a paste (DataTransfer). */
export function imageFiles(dataTransfer) {
  if (!dataTransfer) return [];
  const items = [...(dataTransfer.items || [])].filter((item) => item.kind === 'file' && IMAGE_TYPES.includes(item.type));
  if (items.length > 0) return items.map((item) => item.getAsFile()).filter(Boolean);
  return [...(dataTransfer.files || [])].filter(isImage);
}

/** The first frame of the image, oriented as the camera saw it. */
async function decode(file) {
  try {
    return await createImageBitmap(file, { imageOrientation: 'from-image' });
  } catch {
    throw new ImageError('unreadable', file.name);
  }
}

function canvasBlob(canvas, type, quality) {
  return new Promise((resolve) => { canvas.toBlob(resolve, type, quality); });
}

/**
 * Encodes the canvas: PNG stays PNG (screenshots: sharp text) while it is under the limit, GIF becomes a PNG of its
 * first frame, WebP stays WebP where the browser can write it; everything else is JPEG.
 */
async function encode(canvas, sourceType) {
  if (sourceType === 'image/png' || sourceType === 'image/gif') {
    const png = await canvasBlob(canvas, 'image/png');
    if (png && png.size <= MAX_IMAGE_BYTES) return png;
  } else if (sourceType === 'image/webp') {
    const webp = await canvasBlob(canvas, 'image/webp', QUALITY);
    // A browser without a WebP encoder returns a PNG instead.
    if (webp?.type === 'image/webp') return webp;
  }
  return canvasBlob(jpegCanvas(canvas), 'image/jpeg', QUALITY);
}

/** JPEG has no transparency: transparent parts become white instead of black. */
function jpegCanvas(source) {
  const canvas = document.createElement('canvas');
  canvas.width = source.width;
  canvas.height = source.height;
  const context = canvas.getContext('2d');
  context.fillStyle = '#ffffff';
  context.fillRect(0, 0, canvas.width, canvas.height);
  context.drawImage(source, 0, 0);
  return canvas;
}

/** Reads one file into { name, blob, mime, sha256, width, height }; rejects with ImageError. */
export async function prepareImage(file) {
  if (!isImage(file)) throw new ImageError('unsupported', file.name);
  const bitmap = await decode(file);
  try {
    const scale = Math.min(1, MAX_SIDE / Math.max(bitmap.width, bitmap.height));
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(bitmap.width * scale));
    canvas.height = Math.max(1, Math.round(bitmap.height * scale));
    const context = canvas.getContext('2d');
    context.imageSmoothingQuality = 'high';
    context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
    const blob = await encode(canvas, file.type);
    if (!blob) throw new ImageError('unreadable', file.name);
    if (blob.size > MAX_IMAGE_BYTES) throw new ImageError('too_large', file.name);
    const sha256 = await sha256Hex(new Uint8Array(await blob.arrayBuffer()));
    return { name: file.name, blob, mime: blob.type, sha256, width: canvas.width, height: canvas.height };
  } finally {
    bitmap.close();
  }
}

/** The bytes of blob as a data URL for an image_url part. */
export function dataUrl(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(blob);
  });
}
