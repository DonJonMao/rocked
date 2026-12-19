import { linkedPhotos, photoIssue, usablePhoto } from '../domain/evidence';
import type { AppState, EvidencePhoto, Task } from '../domain/types';

export function stats(task: Task, rows?: EvidencePhoto[]) {
  const completed = task.stepRecords.filter((record) => record.status === 'completed').length;
  const total = task.stepRecords.length;
  const photos = rows ? linkedPhotos(task, rows).filter(usablePhoto).length :
    task.stepRecords.reduce((sum, record) => sum + record.photoIds.length, 0);
  const abnormal = task.stepRecords.filter((record) => record.status === 'completed' && record.draft.result === 'abnormal').length;
  return { completed, total, photos, abnormal, percent: total ? Math.round(completed / total * 100) : 0 };
}

export function reportConclusion(task: Task): string {
  if (stats(task).abnormal > 0) return '发现异常';
  return task.status === 'completed' ? '未发现异常' : '巡检尚未完成';
}

/** Export durable data only. Blob bytes stay in IndexedDB; URLs are never persisted. */
export function exportRecord(state: AppState, task: Task) {
  if (task.status === 'needs_review') throw new Error('原单待复查，不能导出报告');
  const issue = photoIssue(task, state.photos);
  if (issue) throw new Error(issue.message);
  return {
    schemaVersion: 1,
    task: structuredClone(task),
    statistics: stats(task, state.photos),
    conclusion: reportConclusion(task),
    photos: linkedPhotos(task, state.photos).map((photo) => ({
      id: photo.id, taskId: photo.taskId, stepId: photo.stepId,
      source: photo.source, isDemo: photo.isDemo, name: photo.name,
      width: photo.width, height: photo.height, addedAt: photo.addedAt,
      mimeType: photo.blob.type, size: photo.blob.size,
    })),
    events: state.events.filter((event) => event.taskId === task.id).map((event) => ({ ...event })),
  };
}
