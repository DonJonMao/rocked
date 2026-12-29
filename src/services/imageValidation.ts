const MAX_BYTES = 10 * 1024 * 1024;
const ALLOWED = ['image/jpeg', 'image/png', 'image/webp'];

// Some decoders recover a preview from a truncated file. Verify the format's
// end marker or container length independently before accepting that preview.
async function completeFile(blob: Blob, header: Uint8Array) {
  if (blob.type === 'image/webp') return new DataView(header.buffer).getUint32(4, true) + 8 === blob.size;
  const end = blob.type === 'image/jpeg'
    ? [0xff, 0xd9]
    : [0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae, 0x42, 0x60, 0x82]; // PNG IEND
  const tail = new Uint8Array(await blob.slice(-end.length).arrayBuffer());
  return end.every((value, i) => value === tail[i]);
}

export async function validateImage(blob: Blob): Promise<{ width: number; height: number }> {
  if (!ALLOWED.includes(blob.type)) throw new Error('仅支持 JPEG、PNG、WebP 图片，请重新选择。');
  if (blob.size > MAX_BYTES) throw new Error('图片不能超过 10MB，请选择较小的图片。');
  const bytes = new Uint8Array(await blob.slice(0, 12).arrayBuffer());
  const jpeg = bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255;
  const png = bytes[0] === 137 && bytes[1] === 80 && bytes[2] === 78 && bytes[3] === 71 && bytes[4] === 13 && bytes[5] === 10 && bytes[6] === 26 && bytes[7] === 10;
  const webp = String.fromCharCode(...bytes.slice(0, 4)) === 'RIFF' && String.fromCharCode(...bytes.slice(8, 12)) === 'WEBP';
  if (!(blob.type === 'image/jpeg' ? jpeg : blob.type === 'image/png' ? png : webp)) throw new Error('图片内容与格式不符或文件已损坏，请重新选择。');
  if (!await completeFile(blob, bytes)) throw new Error('图片无法解码，文件不完整，请重新选择。');
  if (typeof createImageBitmap === 'function') {
    try {
      const image = await createImageBitmap(blob);
      try { return { width: image.width, height: image.height }; }
      finally { image.close(); }
    } catch { throw new Error('图片无法解码，请重新选择。'); }
  }
  const url = URL.createObjectURL(blob);
  try {
    const image = await loadImage(url);
    return { width: image.naturalWidth, height: image.naturalHeight };
  } finally { URL.revokeObjectURL(url); }
}

export function loadImage(src: string): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const image = new Image();
    image.onload = () => image.naturalWidth && image.naturalHeight ? resolve(image) : reject(new Error('图片无法解码，请重新选择。'));
    image.onerror = () => reject(new Error('图片无法解码，请重新选择。'));
    image.src = src;
  });
}
