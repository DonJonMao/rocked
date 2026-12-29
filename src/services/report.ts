import { linkedPhotos, photoIssue, usablePhoto } from '../domain/evidence';
import { recheckPlan } from '../domain/reinspection';
import { isInactive } from '../domain/readings';
import type { AppState, EvidencePhoto, Task } from '../domain/types';

export function stats(task: Task, rows?: EvidencePhoto[]) {
  const completed = task.stepRecords.filter((record) => record.status === 'completed').length;
  const total = task.stepRecords.length;
  const photos = rows ? linkedPhotos(task, rows).filter(usablePhoto).length :
    task.stepRecords.reduce((sum, record) => sum + record.photoIds.length, 0);
  const abnormal = task.stepRecords.filter((record) => record.status === 'completed' && record.draft.result === 'abnormal').length;
  return { completed, total, photos, abnormal, percent: total ? Math.round(completed / total * 100) : 0 };
}

/** Count internal checks only, excluding device verification and final submission. */
export function inspectionCoverage(task: Task) {
  const checks = task.stepRecords.filter((record, index) =>
    record.status === 'completed' && task.templateSnapshot.steps[index]?.type === 'photo_check');
  const exempt = checks.filter(record => isInactive(record.draft.result)).length;
  return { checked: checks.length - exempt, exempt };
}

export function reportConclusion(task: Task): string {
  if (stats(task).abnormal > 0) return '发现异常';
  if (task.status !== 'completed') return '巡检尚未完成';
  const { checked, exempt } = inspectionCoverage(task);
  if (exempt && !checked) return '全部免测，未作判定';
  return exempt ? '已检项未发现异常' : '未发现异常';
}

/** Export durable data only. Blob bytes stay in IndexedDB; URLs are never persisted. */
export function exportRecord(state: AppState, task: Task) {
  if (task.status === 'needs_review') throw new Error('原单待复查，不能导出报告');
  const plan = recheckPlan(state, task);
  if (plan) throw new Error(plan.reason);
  const issue = photoIssue(task, state.photos);
  if (issue) throw new Error(issue.message);
  return {
    schemaVersion: 1,
    task: structuredClone(task),
    statistics: stats(task, state.photos),
    coverage: inspectionCoverage(task),
    conclusion: reportConclusion(task),
    photos: linkedPhotos(task, state.photos).map((photo) => ({
      id: photo.id, taskId: photo.taskId, stepId: photo.stepId,
      source: photo.source, isDemo: photo.isDemo, name: photo.name,
      width: photo.width, height: photo.height, addedAt: photo.addedAt,
      mimeType: photo.blob.type, size: photo.blob.size, sha256: photo.sha256,
    })),
    events: state.events.filter((event) => event.taskId === task.id).map((event) => ({ ...event })),
  };
}
