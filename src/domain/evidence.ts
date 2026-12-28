import type { EvidencePhoto, Task, StepDefinition } from './types';

export function minimumPhotos(task: Task | undefined, step: StepDefinition): number {
  return task?.requiredPhotoStepIds?.includes(step.id)
    ? Math.max(1, step.requirements.minPhotos) : step.requirements.minPhotos;
}

export function usablePhoto(photo: EvidencePhoto) {
  // Stored File and Blob objects can come from another realm. A size/type pair is not enough.
  return !photo.integrityError && ['[object Blob]', '[object File]'].includes(Object.prototype.toString.call(photo.blob)) &&
    typeof photo.blob.slice === 'function' && photo.blob.size >= (photo.blob.type === 'image/png' ? 57 : 26) &&
    (photo.sizeBytes === undefined || photo.sizeBytes === photo.blob.size) && photo.blob.size <= 10 * 1024 * 1024 &&
    ['image/jpeg', 'image/png', 'image/webp'].includes(photo.blob.type) &&
    Number.isSafeInteger(photo.width) && photo.width > 0 && Number.isSafeInteger(photo.height) && photo.height > 0;
}

/** Keep damaged rows visible for explicit removal, but never show other tasks' or orphaned files. */
export function linkedPhotos(task: Task, photos: EvidencePhoto[]) {
  const refs = new Map(task.stepRecords.map(record => [record.stepId, new Set(record.photoIds)]));
  return photos.filter(photo => photo.taskId === task.id && refs.get(photo.stepId)?.has(photo.id));
}

/** Inspect actual IndexedDB rows, not just the count of references in a snapshot. */
export function photoIssue(task: Task, photos: EvidencePhoto[], scope?: { stepId: string } | 'submitted') {
  const byId = new Map(photos.map(photo => [photo.id, photo]));
  for (const [index, record] of task.stepRecords.entries()) {
    if (scope === 'submitted' ? record.status !== 'completed' : scope && record.stepId !== scope.stepId) continue;
    const step = task.templateSnapshot.steps[index];
    const label = `第 ${index + 1} 步`;
    const seen = new Set<string>();
    for (const [position, id] of record.photoIds.entries()) {
      const photo = byId.get(id);
      const bound = photo?.taskId === task.id && photo.stepId === record.stepId;
      if (!bound || !usablePhoto(photo) || seen.has(id)) {
        const hint = record.status === 'current' ? '请移除失效引用或删除后重新采集' : '已提交项只读';
        return { id, missing: !bound, message: `${label} · 照片 ${position + 1} 尚未成功保存、已损坏或归属不符。${hint}` };
      }
      seen.add(id);
    }
    if (record.status === 'completed' && record.photoIds.length < minimumPhotos(task, step)) {
      return { message: `${label} 的照片数量不足，请从原备份恢复` };
    }
  }
}
