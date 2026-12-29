import { describe, expect, it } from 'vitest';
import { createInitialState } from '../../src/data/seed';
import { applyCommand } from '../../src/domain/commands';
import { toAndroidTaskDispatch, toAndroidTaskDispatchJson } from '../../src/services/androidTask';

describe('Android task.dispatch export', () => {
  it('maps a building task to the shared envelope, including readings and schedule', () => {
    const state = applyCommand(createInitialState(), {
      type: 'dispatch',
      commandId: 'android-export-1',
      templateId: 'chiller',
      assetId: 'chiller-1',
      assigneeId: 'worker-zhang',
      schedule: { date: '2026-11-06', time: '09:30', shift: '白班', engineer: '王工' },
    });
    const envelope = toAndroidTaskDispatch(state.tasks[0], { sentAt: '2026-11-06T01:00:00.000Z', messageId: 'web-message-1' });
    expect(envelope.type).toBe('task.dispatch');
    expect(envelope.taskId).toBe(state.tasks[0].id);
    expect(envelope.commandId).toBe(`cmd-dispatch-${state.tasks[0].id}`);
    expect(envelope.payload.template.source?.file).toContain('暖通');
    expect(envelope.payload.asset.code).toBe('B4-CHILLER-1');
    expect(envelope.payload.steps).toHaveLength(state.tasks[0].templateSnapshot.steps.length);
    expect(envelope.payload.steps.flatMap(step => step.fields ?? []).length).toBeGreaterThan(0);
    expect(envelope.payload.schedule).toEqual({ date: '2026-11-06', timeSlot: '09:30', shift: '白班', engineer: '王工' });
    expect(JSON.parse(toAndroidTaskDispatchJson(state.tasks[0])).payload.schedule.engineer).toBe('王工');
    const withoutEngineer = { ...state.tasks[0], schedule: { ...state.tasks[0].schedule!, engineer: undefined } };
    expect(JSON.parse(toAndroidTaskDispatchJson(withoutEngineer)).payload.schedule).not.toHaveProperty('engineer');
    const snapshot = state.tasks[0];
    const blank = { ...snapshot, schedule: { ...snapshot.schedule!, engineer: '   ' } };
    expect(toAndroidTaskDispatch(blank).payload.schedule).not.toHaveProperty('engineer');
    const otherSheet = { ...snapshot.templateSnapshot, source: { ...snapshot.templateSnapshot.source!, page: 2 } };
    expect(toAndroidTaskDispatch({ ...snapshot, templateSnapshot: otherSheet }).payload.schedule).not.toHaveProperty('engineer');
  });

  it('emits valid JSON without browser-only task fields', () => {
    const state = createInitialState();
    const stateWithTask = applyCommand(state, { type: 'dispatch', commandId: 'android-export-2', assetId: 'asset-a03', assigneeId: 'worker-zhang' });
    const parsed = JSON.parse(toAndroidTaskDispatchJson(stateWithTask.tasks[0], { sentAt: '2026-11-06T01:00:00.000Z', messageId: 'web-message-2' })) as Record<string, unknown>;
    expect(parsed).toMatchObject({ type: 'task.dispatch', version: 1, messageId: 'web-message-2' });
    expect(parsed).not.toHaveProperty('task.stepRecords');
    expect((parsed.payload as Record<string, unknown>).schedule).toBeUndefined();
  });
});

it('keeps browser-only zero-photo checks local instead of exporting a rejected Android cabinet', () => {
  const initial = createInitialState();
  const template = structuredClone(initial.template);
  template.steps[1].requirements.minPhotos = 0;
  const edited = applyCommand(initial, { type: 'saveTemplate', commandId: 'browser-only', template });
  const local = applyCommand(edited, {
    type: 'dispatch', commandId: 'browser-only-task', assetId: 'asset-a03', assigneeId: 'worker-zhang',
  });
  expect(() => toAndroidTaskDispatchJson(local.tasks[0])).toThrow('机柜');
  expect(local.tasks[0].templateSnapshot.steps[1].requirements.minPhotos).toBe(0);
});

it('refuses to dispatch a held record to Android', () => {
  const original = applyCommand(createInitialState(), {
    type: 'dispatch', commandId: 'original', assetId: 'asset-a03', assigneeId: 'worker-zhang',
  }).tasks[0];
  expect(() => toAndroidTaskDispatchJson({ ...original, status: 'needs_review' })).toThrow('待复查');
});

it('refuses historical dispatch and invalid reinspection links rather than silently dropping them', () => {
  const [task] = applyCommand(createInitialState(), {
    type: 'dispatch', commandId: 'current', assetId: 'asset-a03', assigneeId: 'worker-zhang',
  }).tasks;
  expect(() => toAndroidTaskDispatch({ ...task, status: 'completed' })).toThrow('历史任务');
  const valid = { ...task, reinspectionOf: 'task-origin', requiredPhotoStepIds: [task.templateSnapshot.steps[1].id] };
  expect(toAndroidTaskDispatch(task).version).toBe(1);
  expect(toAndroidTaskDispatch(valid)).toMatchObject({
    version: 2, payload: { recheckOf: 'task-origin', requiredPhotoStepIds: valid.requiredPhotoStepIds },
  });
  for (const bad of [{ reinspectionOf: task.id }, { reinspectionOf: '' }, { requiredPhotoStepIds: [] },
    { requiredPhotoStepIds: ['unknown'] }, { requiredPhotoStepIds: undefined }, { reinspectionOf: undefined },
    { requiredPhotoStepIds: [...valid.requiredPhotoStepIds, ...valid.requiredPhotoStepIds] }]) {
    expect(() => toAndroidTaskDispatch({ ...valid, ...bad })).toThrow('复检');
  }
});
