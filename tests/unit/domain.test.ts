import { readFileSync } from 'node:fs';
import { Blob as NodeBlob } from 'node:buffer';
import { describe, expect, it } from 'vitest';
import { createInitialState, migrateCatalog } from '../../src/data/seed';
import { applyCommand, validateStep, validateTemplate } from '../../src/domain/commands';
import type { AppState, Command, EvidencePhoto, Task } from '../../src/domain/types';
import { toAndroidTaskDispatch } from '../../src/services/androidTask';
import { exportRecord, reportConclusion, stats } from '../../src/services/report';

type Input = Command extends infer C ? C extends Command ? Omit<C, 'commandId'> : never : never;
let sequence = 0;
const now = '2026-10-28T08:00:00.000Z';
const command = (input: Input): Command => ({ ...input, commandId: `unit-${++sequence}` });
const run = (state: AppState, input: Input) => applyCommand(state, command(input), now);
const taskOf = (state: AppState) => state.tasks.at(-1)!;
const current = (state: AppState) => ({ taskId: taskOf(state).id, expectedStepId: taskOf(state).currentStepId });
function started(): AppState {
  const state = run(createInitialState(), { type: 'dispatch', assetId: 'asset-a03', assigneeId: 'worker-zhang' });
  return run(state, { type: 'start', taskId: taskOf(state).id });
}
function photoStep(): AppState {
  const state = started();
  return run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A03', confirmed: true } });
}
function photo(state: AppState): EvidencePhoto {
  return { id: `photo-${++sequence}`, taskId: taskOf(state).id, stepId: taskOf(state).currentStepId,
    source: 'fixture', isDemo: true, blob: new NodeBlob([readFileSync('protocol/photo-0001.png')], { type: 'image/png' }) as unknown as Blob,
    width: 24, height: 16, addedAt: now, name: '演示素材.png' };
}
function addPhoto(state: AppState): AppState { return run(state, { type: 'addPhoto', ...current(state), photo: photo(state) }); }
function finishCheck(state: AppState, abnormal = false): AppState {
  const withPhoto = addPhoto(state);
  return run(withPhoto, { type: 'complete', ...current(withPhoto), draft: { result: abnormal ? 'abnormal' : 'normal', note: abnormal ? '故障灯亮，请复核' : '' } });
}
function finishTask(state: AppState): AppState {
  let next = state;
  while (taskOf(next).templateSnapshot.steps.find((step) => step.id === taskOf(next).currentStepId)?.type === 'photo_check') next = finishCheck(next);
  return run(next, { type: 'complete', ...current(next), draft: { confirmed: true } });
}

describe('task command transitions and field rules', () => {
  it('seeds are independent and dispatch saves separate snapshots, awaiting an explicit start', () => {
    const state = createInitialState();
    const next = run(state, { type: 'dispatch', assetId: 'asset-a03', assigneeId: 'worker-zhang' });
    expect(taskOf(next).status).toBe('assigned');
    expect(taskOf(next).startedAt).toBeUndefined();
    state.template.steps[1].title = '被改动';
    state.assets[0].name = '被改动';
    expect(taskOf(next).templateSnapshot.steps[1].title).toBe('检查柜门与外观');
    expect(taskOf(next).assetSnapshot.name).toBe('机柜 A03');
    expect(createInitialState().template.steps[1].title).toBe('检查柜门与外观');
    expect(() => run(next, { type: 'dispatch', assetId: 'asset-a04', assigneeId: 'worker-li' })).toThrow('先完成当前任务');
    expect(() => run(next, { type: 'complete', ...current(next) })).toThrow('尚未开始');
  });

  it('rejects invalid target/person and duplicate start', () => {
    expect(() => run(createInitialState(), { type: 'dispatch', assetId: 'missing', assigneeId: 'worker-zhang' })).toThrow('有效');
    const state = started();
    expect(taskOf(state).startedAt).toBe(now);
    expect(() => run(state, { type: 'start', taskId: taskOf(state).id })).toThrow('不能重复开始');
  });

  it('requires the exact assigned asset and worker confirmation without advancing on error', () => {
    const state = started();
    expect(() => run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A04', confirmed: true } })).toThrow('ASSET-A03');
    expect(() => run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A03' } })).toThrow('确认设备');
    expect(taskOf(state).currentStepId).toBe('verify-asset');
    const next = run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A03', confirmed: true } });
    expect(taskOf(next).currentStepId).toBe('check-cabinet');
    expect(taskOf(next).stepRecords[0].confirmedAt).toBe(now);
    expect(taskOf(next).stepRecords[2].status).toBe('locked');
  });

  it('reports specific missing photos, result and abnormal note and preserves the original state', () => {
    let state = photoStep();
    const before = taskOf(state);
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('请先拍摄或选择至少 1 张照片');
    expect(taskOf(state)).toBe(before);
    expect(taskOf(state).stepRecords[1].draft).toEqual({});
    state = addPhoto(state);
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('请选择检查结果');
    expect(() => run(state, { type: 'complete', ...current(state), draft: { result: 'abnormal', note: '  ' } })).toThrow('请填写异常说明');
    const next = run(state, { type: 'complete', ...current(state), draft: { result: 'abnormal', note: '灯罩破损' } });
    expect(taskOf(next).currentStepId).toBe('check-indicators');
    expect(stats(taskOf(next)).abnormal).toBe(1);
  });

  it('honors configurable multi-photo and optional-result requirements using the generic step', () => {
    let state = createInitialState();
    state.template.steps[1].requirements = { minPhotos: 2, resultRequired: false, abnormalNoteRequired: true, confirmationRequired: true };
    state = run(state, { type: 'dispatch', assetId: 'asset-a03', assigneeId: 'worker-zhang' });
    state = run(state, { type: 'start', taskId: taskOf(state).id });
    state = run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A03', confirmed: true } });
    state = addPhoto(state);
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('至少 2 张照片');
    state = addPhoto(state);
    state = run(state, { type: 'complete', ...current(state) });
    expect(taskOf(state).currentStepId).toBe('check-indicators');
  });

  it('replaying commandId does not advance or add another completion event', () => {
    const state = addPhoto(photoStep());
    const completion = command({ type: 'complete', ...current(state), draft: { result: 'normal' } });
    const next = applyCommand(state, completion, now);
    const replay = applyCommand(next, completion, now);
    expect(replay).toBe(next);
    expect(replay.events.filter((event) => event.commandId === completion.commandId)).toHaveLength(1);
    expect(taskOf(replay).currentStepId).toBe('check-indicators');
  });

  it('rejects a late completion with an old expectedStepId and any future step', () => {
    const state = finishCheck(photoStep());
    expect(() => run(state, { type: 'complete', taskId: taskOf(state).id, expectedStepId: 'check-cabinet' })).toThrow('已过期');
    expect(() => run(state, { type: 'complete', taskId: taskOf(state).id, expectedStepId: 'check-panel' })).toThrow('已过期');
    expect(taskOf(state).currentStepId).toBe('check-indicators');
  });

  it('saves drafts and photos through pause/resume while disallowing paused mutations', () => {
    let state = addPhoto(photoStep());
    state = run(state, { type: 'draft', ...current(state), draft: { result: 'abnormal', note: '待复核' } });
    const before = structuredClone(taskOf(state).stepRecords);
    state = run(state, { type: 'pause', taskId: taskOf(state).id });
    expect(taskOf(state).stepRecords).toEqual(before);
    expect(() => run(state, { type: 'draft', ...current(state), draft: { note: '修改' } })).toThrow('已暂停');
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: photo(state) })).toThrow('已暂停');
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('已暂停');
    state = run(state, { type: 'resume', taskId: taskOf(state).id });
    expect(taskOf(state).stepRecords).toEqual(before);
    expect(taskOf(state).status).toBe('running');
  });

  it('rejects wrong photo bindings and late photos, and recalculates validation after deletion', () => {
    let state = photoStep();
    const wrong = { ...photo(state), stepId: 'check-panel' };
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: wrong })).toThrow('不一致');
    const late = photo(state);
    state = addPhoto(state);
    const id = taskOf(state).stepRecords[1].photoIds[0];
    state = run(state, { type: 'deletePhoto', ...current(state), photoId: id });
    expect(state.photos).toHaveLength(0);
    expect(() => run(state, { type: 'complete', ...current(state), draft: { result: 'normal' } })).toThrow('至少 1 张');
    state = finishCheck(state);
    expect(() => run(state, { type: 'addPhoto', taskId: late.taskId, expectedStepId: late.stepId, photo: late })).toThrow('已过期');
    expect(() => run(state, { type: 'deletePhoto', taskId: late.taskId, expectedStepId: late.stepId, photoId: id })).toThrow('已过期');
  });

  it('refuses metadata pretending to represent a saved photo when its Blob association is absent', () => {
    const state = photoStep();
    taskOf(state).stepRecords[1].photoIds.push('missing-blob');
    expect(() => run(state, { type: 'complete', ...current(state), draft: { result: 'normal' } })).toThrow('尚未成功保存');
  });

  it('validates photo size, MIME and decoded dimensions at command boundary', () => {
    const state = photoStep();
    const original = photo(state);
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: { ...original, blob: new NodeBlob([], { type: 'image/png' }) as unknown as Blob } })).toThrow('不能为空');
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: { ...original, blob: new NodeBlob(['svg'], { type: 'image/svg+xml' }) as unknown as Blob } })).toThrow('仅支持');
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: { ...original, width: 0 } })).toThrow('无法解码');
  });

  it('requires review confirmation, reaches 100%, and separates completion from abnormal conclusion', () => {
    let state = finishCheck(photoStep(), true);
    state = finishCheck(state);
    state = finishCheck(state);
    expect(stats(taskOf(state))).toEqual({ completed: 4, total: 5, photos: 3, abnormal: 1, percent: 80 });
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('我已核对以上记录');
    state = run(state, { type: 'complete', ...current(state), draft: { confirmed: true } });
    expect(taskOf(state).status).toBe('completed');
    expect(taskOf(state).completedAt).toBe(now);
    expect(stats(taskOf(state)).percent).toBe(100);
    expect(reportConclusion(taskOf(state))).toBe('发现异常');
    expect(() => run(state, { type: 'draft', ...current(state), draft: {} })).toThrow('已完成');
    expect(() => run(state, { type: 'addPhoto', ...current(state), photo: photo(state) })).toThrow('已完成');
  });
});

describe('templates, history, reporting and reset', () => {
  it('validates template names, titles, IDs, minimum items, anchors, photos and versions', () => {
    const template = createInitialState().template;
    expect(validateTemplate(template)).toEqual([]);
    expect(validateTemplate({ ...template, name: ' ' })).toContain('请填写模板名称');
    expect(validateTemplate({ ...template, version: 1.2 })).toContain('版本号必须为正整数');
    const invalid = structuredClone(template);
    invalid.steps[1].id = invalid.steps[0].id;
    invalid.steps[1].title = ' ';
    invalid.steps[1].requirements.minPhotos = -1;
    expect(validateTemplate(invalid).join('\n')).toMatch(/ID.*重复/);
    expect(validateTemplate(invalid).join('\n')).toContain('照片数量必须为非负整数');
    expect(validateTemplate({ ...template, steps: [template.steps[0], template.steps.at(-1)!] })).toContain('至少保留一个内部检查项');
    expect(validateTemplate({ ...template, steps: [...template.steps].reverse() }).join('\n')).toContain('必须位于首项');
  });

  it('saving template creates a higher version and does not alter dispatched task snapshots', () => {
    let state = photoStep();
    const old = taskOf(state);
    const revised = structuredClone(state.template);
    revised.steps[2].title = '新指示灯项目';
    revised.steps[2].requirements.minPhotos = 2;
    state = run(state, { type: 'saveTemplate', template: revised });
    expect(state.template.version).toBe(2);
    expect(taskOf(state)).toBe(old);
    expect(old.templateSnapshot.steps[2].title).toBe('检查设备指示灯');
    state = finishTask(state);
    state = run(state, { type: 'dispatch', assetId: 'asset-a04', assigneeId: 'worker-li' });
    expect(taskOf(state).templateSnapshot.version).toBe(2);
    expect(taskOf(state).templateSnapshot.steps[2].requirements.minPhotos).toBe(2);
    expect(state.tasks[0].templateSnapshot.version).toBe(1);
  });

  it('newly configured steps execute through the same rule and preserve anchor positions', () => {
    let state = createInitialState();
    const template = structuredClone(state.template);
    template.steps.splice(2, 0, { ...structuredClone(template.steps[1]), id: 'new-check', title: '新增检查' });
    state = run(state, { type: 'saveTemplate', template });
    state = run(state, { type: 'dispatch', assetId: 'asset-a03', assigneeId: 'worker-zhang' });
    state = run(state, { type: 'start', taskId: taskOf(state).id });
    state = run(state, { type: 'complete', ...current(state), draft: { assetCode: 'ASSET-A03', confirmed: true } });
    state = finishCheck(state);
    expect(taskOf(state).currentStepId).toBe('new-check');
    state = finishTask(state);
    expect(stats(taskOf(state))).toEqual({ completed: 6, total: 6, photos: 4, abnormal: 0, percent: 100 });
  });

  it('exports durable photo metadata with correctly isolated history and no object URLs or Blobs', () => {
    let state = finishTask(photoStep());
    const first = taskOf(state);
    state = run(state, { type: 'dispatch', assetId: 'asset-a04', assigneeId: 'worker-li' });
    const exported = exportRecord(state, first);
    expect(exported.photos).toHaveLength(3);
    expect(exported.events.every((event) => event.taskId === first.id)).toBe(true);
    expect(exported.photos.every((entry) => entry.taskId === first.id && entry.source === 'fixture' && entry.isDemo)).toBe(true);
    expect(JSON.stringify(exported)).not.toContain('blob:');
    expect(exported.photos[0]).not.toHaveProperty('blob');
    expect(exported.photos[0]).toMatchObject({ width: 24, height: 16, mimeType: 'image/png', size: 101 });
    expect(stats(taskOf(state)).photos).toBe(0);
    expect(reportConclusion(first)).toBe('未发现异常');
  });

  it('reset clears tasks, photos, events and edits, cancels late photo commands, and is repeatable', () => {
    for (let round = 0; round < 3; round++) {
      let state = addPhoto(photoStep());
      const pending = command({ type: 'addPhoto', ...current(state), photo: photo(state) });
      state = run(state, { type: 'reset' });
      expect(state.tasks).toEqual([]);
      expect(state.photos).toEqual([]);
      expect(state.events).toEqual([]);
      expect(state.template.version).toBe(1);
      expect(state.assets).toHaveLength(33);
      expect(() => applyCommand(state, pending)).toThrow('任务已不存在');
    }
  });

  it('never allows final submission if any previous step is incomplete', () => {
    const state = started();
    const task: Task = taskOf(state);
    const step = task.templateSnapshot.steps.at(-1)!;
    const record = { ...task.stepRecords.at(-1)!, draft: { confirmed: true } };
    expect(validateStep(task, step, record)).toContain('请先完成前面的全部步骤');
  });
});

describe('stored evidence and final review', () => {
  it('never treats non-boolean confirmation as an explicit check', () => {
    const state = started();
    const draft = { assetCode: 'ASSET-A03', confirmed: 'false' as unknown as boolean };
    expect(() => run(state, { type: 'complete', ...current(state), draft })).toThrow('确认');
    taskOf(state).stepRecords[0].draft = draft;
    expect(() => run(state, { type: 'complete', ...current(state) })).toThrow('确认');
  });

  it.each(['missing', 'empty', 'wrong-step', 'repeated'])('refuses %s photo evidence from step 2 at final review', kind => {
    const review = finishCheck(finishCheck(finishCheck(photoStep())));
    const damaged = structuredClone(review);
    if (kind === 'missing') damaged.photos.shift();
    if (kind === 'empty') damaged.photos[0].blob = new NodeBlob([], { type: 'image/png' }) as unknown as Blob;
    if (kind === 'wrong-step') damaged.photos[0].stepId = 'check-indicators';
    if (kind === 'repeated') taskOf(damaged).stepRecords[1].photoIds.push(damaged.photos[0].id);
    const command = { type: 'complete' as const, ...current(review), draft: { confirmed: true } };
    expect(() => run(damaged, command)).toThrow(/第 2 步.*照片/);
    expect(taskOf(damaged).status).toBe('running');
    expect(damaged.events.some(e => e.type === 'completed')).toBe(false);
    expect(taskOf(run(review, command)).status).toBe('completed');
  });

  it('does not export a completed report with missing original evidence', () => {
    const state = finishTask(photoStep());
    const damaged = { ...state, photos: state.photos.slice(1) };
    expect(() => exportRecord(damaged, taskOf(damaged))).toThrow(/第 2 步.*照片/);
    expect(exportRecord(state, taskOf(state)).photos).toHaveLength(3);
  });
});

it('removing a broken current reference must not delete the earlier step’s own photo', () => {
  const state = finishCheck(photoStep());
  const earlier = state.photos[0];
  taskOf(state).stepRecords[2].photoIds.push(earlier.id);
  const next = run(state, { type: 'deletePhoto', ...current(state), photoId: earlier.id });
  expect(next.photos).toEqual([earlier]);
  expect(taskOf(next).stepRecords[1].photoIds).toEqual([earlier.id]);
  expect(taskOf(next).stepRecords[2].photoIds).toEqual([]);
});

it('keeps an orphan row local without exporting it as an inspection photo', () => {
  const state = finishTask(photoStep());
  const orphan = { ...state.photos[0], id: 'unreferenced' };
  const recovered = { ...state, photos: [...state.photos, orphan] };
  expect(exportRecord(recovered, taskOf(recovered)).photos.map(p => p.id)).toEqual(state.photos.map(p => p.id));
  expect(recovered.photos).toContain(orphan);
});

describe('manual reinspection of damaged records', () => {
  it('preserves the original and creates an independent assignment even after edits to the current template', () => {
    const state = finishCheck(finishCheck(photoStep(), true));
    state.photos.shift();
    const original = taskOf(state);
    original.stepRecords[3].draft = { note: '当前草稿' };
    state.template.steps[1].title = '新模板';
    const request = command({ type: 'reinspect', assigneeId: 'worker-zhang', ...current(state), expectedRevision: original.revision, confirmed: true });
    const next = applyCommand(state, request, now);
    expect(next.tasks).toHaveLength(2);
    const [held, fresh] = next.tasks;
    expect(held).toMatchObject({ id: original.id, status: 'needs_review', stepRecords: original.stepRecords,
      review: { at: now, reason: expect.stringContaining('第 2 步'), replacementId: fresh.id } });
    expect(held.completedAt).toBeUndefined();
    expect(taskOf(state).status).toBe('running');
    expect(next.photos).toEqual(state.photos);
    expect(() => exportRecord(next, held)).toThrow('待复查');
    expect(() => run(next, { type: 'draft', ...current(state), draft: { note: '修改原单' } })).toThrow();
    expect(fresh.id).not.toEqual(held.id);
    expect(fresh).toMatchObject({ status: 'assigned', reinspectionOf: held.id, templateSnapshot: original.templateSnapshot,
      assetSnapshot: original.assetSnapshot, assigneeSnapshot: original.assigneeSnapshot, currentStepId: 'verify-asset' });
    expect(fresh.templateSnapshot).not.toBe(held.templateSnapshot);
    expect(fresh.stepRecords.every(r => !Object.keys(r.draft).length && !r.photoIds.length && !r.confirmedAt)).toBe(true);
    expect(next.events.some(e => e.type === 'completed')).toBe(false);
    expect(applyCommand(next, request, now)).toBe(next);
    const running = run(next, { type: 'start', taskId: fresh.id });
    expect(() => run(running, { type: 'complete', ...current(running) })).toThrow('资产码');
    const verified = run(running, { type: 'complete', ...current(running), draft: { assetCode: 'ASSET-A03', confirmed: true } });
    expect(() => run(verified, { type: 'complete', ...current(verified), draft: { result: 'normal' } })).toThrow('至少 1 张照片');
    const done = finishTask(verified);
    expect(run(done, { type: 'dispatch', assetId: 'asset-a03', assigneeId: 'worker-zhang' }).tasks).toHaveLength(3);
  });

  it('refuses a healthy task, a broken current photo, outdated confirmation and an unconfirmed request', () => {
    const state = addPhoto(finishCheck(photoStep()));
    const request = { type: 'reinspect' as const, assigneeId: 'worker-zhang', ...current(state), expectedRevision: taskOf(state).revision, confirmed: true };
    expect(() => run(state, request)).toThrow('已提交');
    state.photos.pop();
    expect(() => run(state, request)).toThrow('已提交');
    state.photos.shift();
    expect(() => run(state, { ...request, confirmed: false })).toThrow('确认');
    expect(() => run(state, { ...request, expectedRevision: -1 })).toThrow('过期');
    expect(() => run(run(state, { type: 'pause', taskId: request.taskId }), request)).toThrow();
  });
});

it('does not reuse the id of a missing original for another capture', () => {
  const state = finishCheck(photoStep());
  const missingId = state.photos.shift()!.id;
  expect(() => run(state, { type: 'addPhoto', ...current(state), photo: { ...photo(state), id: missingId } })).toThrow('图片编号');
});

it('requires fresh checks and omits the earlier engineer on a scheduled reinspection', () => {
  const schedule = { date: '2026-12-18', time: '10:00', shift: '白班' as const, engineer: '原值班员' };
  let state = run(createInitialState(), { type: 'dispatch', templateId: 'diesel', assetId: 'diesel-west', assigneeId: 'worker-zhang', schedule });
  state = run(state, { type: 'start', taskId: taskOf(state).id });
  state = run(state, { type: 'complete', ...current(state), draft: { confirmed: true, assetCode: taskOf(state).assetSnapshot.code } });
  state = run(addPhoto(state), { type: 'complete', ...current(state), draft: { result: 'normal', readings: { 'value-1': '自动' } } });
  state.photos.shift();
  const request = { type: 'reinspect' as const, assigneeId: 'worker-li', ...current(state), expectedRevision: taskOf(state).revision, confirmed: true };
  expect(() => run(state, request)).toThrow('巡检日期');
  const newShift = { date: '2026-12-19', time: '03:00', shift: '夜班' as const };
  expect(() => run(state, { ...request, schedule: { ...newShift, date: '2026-02-31' } })).toThrow('巡检日期');
  expect(() => run(state, { ...request, assigneeId: '', schedule: newShift })).toThrow('执行人');
  const next = run(state, { ...request, schedule: newShift });
  expect(next.tasks[0].schedule).toEqual(schedule);
  expect(next.tasks[0].assigneeSnapshot.id).toBe('worker-zhang');
  expect(next.tasks[1].assigneeSnapshot.id).toBe('worker-li');
  expect(next.tasks[1].schedule).toEqual(newShift);
  expect(next.tasks[1].requiredPhotoStepIds).toEqual(['diesel-01']);
  expect(next.tasks[1].stepRecords[1].draft).toEqual({});
});

it('refuses fake Blobs in new captures and when reviewing stored photos', () => {
  const state = photoStep();
  const fake = { size: 1234, type: 'image/png' } as Blob;
  expect(() => run(state, { type: 'addPhoto', ...current(state), photo: { ...photo(state), blob: fake } })).toThrow('图片');
  const review = finishCheck(finishCheck(finishCheck(state)));
  review.photos[0].blob = fake;
  expect(() => run(review, { type: 'complete', ...current(review), draft: { confirmed: true } })).toThrow('第 2 步');
});

it('tracks every missing step across rechecks and restores build 4 assignments without changing the catalog', () => {
  const schedule = { date: '2026-12-19', time: '03:00', shift: '夜班' as const };
  const first = run(createInitialState(), { type: 'dispatch', templateId: 'chiller', assetId: 'chiller-1', assigneeId: 'worker-zhang', schedule });
  const recheck = (state: AppState) => run(state, { type: 'reinspect', ...current(state), assigneeId: 'worker-li',
    expectedRevision: taskOf(state).revision, confirmed: true, schedule });
  const start = (state: AppState) => {
    const running = run(state, { type: 'start', taskId: taskOf(state).id });
    return run(running, { type: 'complete', ...current(running), draft: { assetCode: taskOf(state).assetSnapshot.code, confirmed: true } });
  };
  const standby = (state: AppState) => run(state, { type: 'complete', ...current(state), draft: { result: 'standby', note: '备用机' } });
  let broken = start(first);
  broken = standby(addPhoto(broken));
  broken = standby(broken);
  broken = standby(addPhoto(broken));
  broken.photos = [];
  const second = recheck(broken);
  const fresh = taskOf(second);
  expect(fresh.requiredPhotoStepIds).toEqual(['chiller-01', 'chiller-03']);
  expect(fresh.templateSnapshot).toEqual(taskOf(first).templateSnapshot);
  const payload = toAndroidTaskDispatch(fresh).payload;
  expect(payload.recheckOf).toBe(taskOf(first).id);
  expect(payload.requiredPhotoStepIds).toEqual(['chiller-01', 'chiller-03']);
  expect(payload.steps[1].requirements.minPhotos).toBe(0);
  const legacy = { ...second, tasks: [second.tasks[0], { ...fresh, requiredPhotoStepIds: undefined }] };
  const restored = migrateCatalog(legacy);
  expect(taskOf(restored).requiredPhotoStepIds).toEqual(fresh.requiredPhotoStepIds);
  expect(migrateCatalog(restored)).toBe(restored);
  const firstStep = start(restored);
  expect(() => standby(firstStep)).toThrow('至少 1 张照片');
  const thirdStep = standby(standby(addPhoto(firstStep)));
  expect(() => standby(thirdStep)).toThrow('至少 1 张照片');
  // The first image is lost again before the operator reaches the original third obligation.
  const another = recheck({ ...thirdStep, photos: [] });
  expect(taskOf(another).reinspectionOf).toBe(fresh.id);
  expect(taskOf(another).requiredPhotoStepIds).toEqual(['chiller-01', 'chiller-03']);
});

it('clearly distinguishes all-exempt and partially inspected checks in exported reports', () => {
  const schedule = { date: '2026-12-19', time: '03:00', shift: '夜班' as const };
  const issued = run(createInitialState(), { type: 'dispatch', templateId: 'chiller', assetId: 'chiller-1', assigneeId: 'worker-li', schedule });
  const running = run(issued, { type: 'start', taskId: taskOf(issued).id });
  const verified = run(running, { type: 'complete', ...current(running), draft: { assetCode: taskOf(running).assetSnapshot.code, confirmed: true } });
  function report(first: 'standby' | 'normal' | 'abnormal') {
    let state = verified;
    for (const step of taskOf(verified).templateSnapshot.steps.slice(1, -1)) {
      const result = step.id === 'chiller-01' ? first : 'standby';
      state = run(state, { type: 'complete', ...current(state), draft: {
        result, note: result === 'standby' ? '设备备用' : result === 'abnormal' ? '异响' : '',
      } });
    }
    state = run(state, { type: 'complete', ...current(state), draft: { confirmed: true } });
    return exportRecord(state, taskOf(state));
  }
  expect(report('standby')).toMatchObject({ coverage: { exempt: 9, checked: 0 }, conclusion: '全部免测，未作判定' });
  expect(report('normal')).toMatchObject({ coverage: { exempt: 8, checked: 1 }, conclusion: '已检项未发现异常' });
  expect(report('abnormal').conclusion).toBe('发现异常');
});

it('commits the confirmation shown in this form without merging a previously checked draft', () => {
  const review = finishCheck(finishCheck(finishCheck(photoStep())));
  const saved = run(review, { type: 'draft', ...current(review), draft: { confirmed: true } });
  expect(() => run(saved, { type: 'complete', ...current(saved), draft: {} })).toThrow('请勾选');
  expect(taskOf(saved).status).toBe('running');
});

it('keeps completed originals immutable and permits only new evidence gaps after linked repairs', () => {
  let state = finishTask(photoStep());
  const original = taskOf(state);
  const repair = (state: AppState) => run(state, { type: 'reinspect', taskId: original.id, expectedStepId: original.currentStepId,
    expectedRevision: original.revision, confirmed: true, assigneeId: 'worker-li' });
  state.photos = state.photos.filter(item => item.stepId !== original.stepRecords[1].stepId);
  const opened = repair(state);
  expect(opened.tasks[0]).toBe(original);
  expect(taskOf(opened).requiredPhotoStepIds).toEqual([original.stepRecords[1].stepId]);
  expect(() => repair(opened)).toThrow('已有其他未完成');
  const started = run(opened, { type: 'start', taskId: taskOf(opened).id });
  state = finishTask(run(started, { type: 'complete', ...current(started), draft: { assetCode: 'ASSET-A03', confirmed: true } }));
  expect(() => repair(state)).toThrow('没有待补拍');
  state.photos = state.photos.filter(item => item.taskId !== original.id || item.stepId !== original.stepRecords[2].stepId);
  const again = repair(state);
  expect(taskOf(again).requiredPhotoStepIds).toEqual([original.stepRecords[2].stepId]);
  expect(again.tasks[0]).toBe(original);
});

it('flags a completed build 4 recheck with no evidence and permits a traceable replacement', () => {
  const schedule = { date: '2026-12-19', time: '03:00', shift: '夜班' as const };
  const start = (state: AppState) => {
    const active = run(state, { type: 'start', taskId: taskOf(state).id });
    return run(active, { type: 'complete', ...current(active), draft: { assetCode: taskOf(active).assetSnapshot.code, confirmed: true } });
  };
  const repair = (state: AppState) => run(state, { type: 'reinspect', ...current(state), assigneeId: 'worker-li',
    expectedRevision: taskOf(state).revision, confirmed: true, schedule });
  const standby = (state: AppState) => run(state, { type: 'complete', ...current(state), draft: { result: 'standby', note: '备用' } });
  const issued = run(createInitialState(), { type: 'dispatch', templateId: 'chiller', assetId: 'chiller-1', assigneeId: 'worker-li', schedule });
  const broken = standby(addPhoto(standby(standby(start(issued)))));
  const recheck = repair({ ...broken, photos: [] });
  // Build 4 did not persist a checklist and allowed completion with no photographs.
  delete taskOf(recheck).requiredPhotoStepIds;
  let old = start(recheck);
  for (let i = 1; i < taskOf(old).stepRecords.length - 1; i++) old = standby(old);
  old = run(old, { type: 'complete', ...current(old), draft: { confirmed: true } });
  const history = taskOf(old);
  expect(migrateCatalog(old)).toBe(old);
  expect(() => exportRecord(old, history)).toThrow('旧版复检缺少补拍清单');
  const linked = repair(old);
  expect(linked.tasks[1]).toBe(history);
  expect(taskOf(linked)).toMatchObject({ reinspectionOf: history.id, requiredPhotoStepIds: ['chiller-03'] });
  expect(() => standby(standby(standby(start(linked))))).toThrow('至少 1 张照片');
});
