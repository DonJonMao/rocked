import { photoIssue } from './evidence';
import type { AppState, EvidencePhoto, Task } from './types';

/** Record the obligations separately so the original catalog and its snapshot stay unchanged. */
export function requiredRecheckSteps(original: Task, photos: EvidencePhoto[]): string[] {
  const required = new Set(original.requiredPhotoStepIds);
  for (const { stepId, status } of original.stepRecords) {
    if (status === 'completed' && photoIssue(original, photos, { stepId })) required.add(stepId);
  }
  return original.templateSnapshot.steps.filter(step => required.has(step.id)).map(step => step.id);
}

/** Build 4 stored the parent link but did not record which steps needed fresh evidence. */
export function restoreRecheckSteps(state: AppState): AppState {
  const active = state.tasks.find(task => task.reinspectionOf && !task.requiredPhotoStepIds &&
    task.status !== 'completed' && task.status !== 'needs_review');
  if (!active) return state;
  const byId = new Map(state.tasks.map(task => [task.id, task]));
  const seen = new Set<string>([active.id]);
  const required = new Set<string>();
  let parentId = active.reinspectionOf;
  while (parentId && !seen.has(parentId)) {
    seen.add(parentId);
    const parent = byId.get(parentId);
    if (!parent) break;
    for (const id of requiredRecheckSteps(parent, state.photos)) required.add(id);
    parentId = parent.reinspectionOf;
  }
  if (!required.size) return state;
  return { ...state, tasks: state.tasks.map(task => task === active ? { ...task, requiredPhotoStepIds: [...required] } : task) };
}
