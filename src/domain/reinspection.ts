import { photoIssue } from './evidence';
import type { AppState, EvidencePhoto, Task } from './types';

export const isActive = (task: Task) => task.status !== 'completed' && task.status !== 'needs_review';

function legacyRecheck(task: Task) {
  return task.status === 'completed' && !!task.reinspectionOf && !task.requiredPhotoStepIds?.length;
}

function missingSteps(original: Task, photos: EvidencePhoto[]) {
  return original.stepRecords.filter(record => record.status === 'completed' &&
    photoIssue(original, photos, { stepId: record.stepId })).map(record => record.stepId);
}

// Follow links, not timestamps. A damaged cycle must not trap a migration or a report.
function ancestors(tasks: Task[], task: Task) {
  const byId = new Map(tasks.map(item => [item.id, item]));
  const parents = new Set<Task>();
  let parentId = task.reinspectionOf;
  while (parentId) {
    const parent = byId.get(parentId);
    if (!parent || parent.id === task.id || parents.has(parent)) break;
    parents.add(parent);
    parentId = parent.reinspectionOf;
  }
  return [...parents];
}

function descendants(tasks: Task[], rootId: string) {
  const children = new Map<string, Task[]>();
  for (const task of tasks) {
    if (task.reinspectionOf) {
      const siblings = children.get(task.reinspectionOf) ?? [];
      siblings.push(task);
      children.set(task.reinspectionOf, siblings);
    }
  }
  const family = new Set([rootId]);
  for (const id of family) {
    for (const child of children.get(id) ?? []) family.add(child.id);
  }
  return family;
}

/** Verify only this lineage while holding the database write lock. */
export function recheckFamilyIds(tasks: Task[], id: string) {
  const task = tasks.find(item => item.id === id);
  const root = task ? ancestors(tasks, task).at(-1) : undefined;
  return descendants(tasks, root?.id ?? id);
}

/** Build 4 recorded parent links but no checklist. Infer obligations from the original evidence. */
function inheritedSteps(state: AppState, task: Task) {
  const required = new Set<string>();
  for (const parent of ancestors(state.tasks, task)) {
    for (const id of parent.requiredPhotoStepIds ?? []) required.add(id);
    for (const id of missingSteps(parent, state.photos)) required.add(id);
  }
  return required;
}

function covers(child: Task, stepId: string, photos: EvidencePhoto[]) {
  const row = child.stepRecords.find(item => item.stepId === stepId);
  return child.status === 'completed' && row?.status === 'completed' && row.photoIds.length > 0 &&
    !photoIssue(child, photos, { stepId });
}

/** A completed child can supply only the steps it actually documented. Keep the original immutable. */
export function recheckPlan(state: AppState, task: Task) {
  const issue = photoIssue(task, state.photos, 'submitted');
  const legacy = legacyRecheck(task);
  if (!issue && !legacy) return;
  const required = new Set(missingSteps(task, state.photos));
  let reason = issue?.message ?? '';
  if (legacy) {
    const inherited = inheritedSteps(state, task);
    for (const id of inherited) if (!covers(task, id, state.photos)) required.add(id);
    const result = required.size ? '本单缺少可核验的补拍照片。' :
      inherited.size ? '本单有对应照片，无法证明拍摄时的补拍要求。' : '无法从原单还原补拍要求。';
    reason = '旧版复检缺少补拍清单，' + result;
  }
  if (isActive(task)) {
    // A new attempt replaces the unfinished one and must satisfy all its obligations.
    for (const id of task.requiredPhotoStepIds ?? []) required.add(id);
  } else {
    // A build 4 omission may have been repaired through the original record instead.
    const family = legacy ? recheckFamilyIds(state.tasks, task.id) : descendants(state.tasks, task.id);
    for (const child of state.tasks) {
      if (!family.has(child.id) || child.id === task.id || child.status !== 'completed') continue;
      for (const id of required) {
        if ((child.requiredPhotoStepIds?.includes(id) || legacyRecheck(child)) && covers(child, id, state.photos)) {
          required.delete(id);
        }
      }
    }
  }
  const steps = task.templateSnapshot.steps.filter(step => required.has(step.id)).map(step => step.id);
  const canStart = !!steps.length && !state.tasks.some(t => t.id !== task.id && isActive(t));
  return { reason, steps, canStart };
}

export function needsRecheckMigration(task: Task) {
  return !!task.reinspectionOf && !task.requiredPhotoStepIds?.length && isActive(task);
}

export function restoreRecheckSteps(state: AppState): AppState {
  const active = state.tasks.find(needsRecheckMigration);
  if (!active) return state;
  const required = inheritedSteps(state, active);
  if (!required.size) return state;
  return { ...state, tasks: state.tasks.map(task => task === active ? { ...task, requiredPhotoStepIds: [...required] } : task) };
}
