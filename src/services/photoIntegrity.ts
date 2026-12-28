import type { EvidencePhoto } from '../domain/types';
import { usablePhoto } from '../domain/evidence';
import { validateImage } from '../features/captureImage';

// A Blob is immutable. Keep the original fingerprint, never sign a replacement
// encountered when reopening an old record.
async function inspect(photo: EvidencePhoto): Promise<string> {
  if (!usablePhoto(photo)) throw new Error('照片缺失或损坏，请重新采集');
  const { width, height } = await validateImage(photo.blob);
  if (width !== photo.width || height !== photo.height) throw new Error('图片尺寸与记录不符');
  if (!crypto.subtle) throw new Error('照片核验需要使用本机或 HTTPS 地址');
  const bytes = await photo.blob.arrayBuffer();
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
}

export async function preparePhoto(photo: EvidencePhoto): Promise<EvidencePhoto> {
  const sha256 = await inspect(photo);
  return { ...photo, sha256, sizeBytes: photo.blob.size };
}

export async function intact(photo: EvidencePhoto): Promise<boolean> {
  try {
    const hash = await inspect(photo);
    if (photo.sha256 === undefined && photo.sizeBytes === undefined) return true; // Legacy: verified decode and dimensions only.
    return hash === photo.sha256 && photo.sizeBytes === photo.blob.size;
  } catch {
    return false;
  }
}
