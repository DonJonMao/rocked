import { readFileSync } from 'node:fs';
import { gunzipSync } from 'node:zlib';
import { describe, expect, it } from 'vitest';
import { createInitialState, defaultAssigneeId } from '../../src/data/seed';
import { applyCommand, validateStep } from '../../src/domain/commands';
import type { AppState, CheckResult, Draft } from '../../src/domain/types';
import { IndexedDbRepository } from '../../src/repositories/indexedDb';
import { InspectionService } from '../../src/services/inspectionService';
import edges from '../fixtures/Glass3_Edges.json';

interface Case extends Draft {
  id: string;
  templateId: string;
  stepId: string;
  kind: string;
  expectedAccepted: boolean;
}
const fixture = gunzipSync(readFileSync('android/protocol/src/test/resources/Glass3_Building4_Cases.json.gz'));
const cases: Case[] = JSON.parse(fixture.toString()).cases;
const normal = new Map(cases.filter(c => c.kind === 'normal').map(c => [c.stepId, c.readings]));
const current = new Map<string, AppState>();
for (const template of createInitialState().templates.filter(t => t.source)) {
  let state = applyCommand(createInitialState(), {
    type: 'dispatch', commandId: template.id, assetId: template.assetIds![0], templateId: template.id,
    assigneeId: defaultAssigneeId, schedule: { date: '2026-12-18', time: '03:00', shift: '夜班' },
  });
  const taskId = state.tasks[0].id;
  state = applyCommand(state, { type: 'start', commandId: 'start', taskId });
  for (const step of template.steps.slice(0, -1)) {
    const draft: Draft = step.type === 'asset_check'
      ? { assetCode: state.tasks[0].assetSnapshot.code, confirmed: true }
      : { result: 'normal', readings: normal.get(step.id) };
    if (step.type === 'photo_check') current.set(step.id, state);
    state = applyCommand(state, { type: 'complete', commandId: step.id, taskId, expectedStepId: step.id, draft });
  }
}

describe('Web completion mirrors the shared inspection rules', () => {
  it('checks all 1,184 frozen inputs, including why each invalid submission is blocked', () => {
    const reasons: Record<string, string> = {
      'abnormal-missing-note': '异常说明', 'shutdown-missing-reason': '原因',
      'not-applicable-by-category': '模板不支持', 'required-field': '请填写',
      'non-finite': '有效数字', 'invalid-option': '选项无效', 'unexpected-normal': '登记异常',
      'exceed-normal': '登记异常', 'boundary-normal': '登记异常', 'exceed-no-note': '异常说明',
    };
    expect(current.size).toBe(135);
    expect(cases).toHaveLength(1184);
    let accepted = 0;
    for (const { id, stepId, templateId, note, result, readings, kind, expectedAccepted } of cases) {
      const state = current.get(stepId)!;
      const task = state.tasks[0];
      expect(task.templateSnapshot.id, id).toBe(templateId);
      const index = task.stepRecords.findIndex(r => r.stepId === stepId);
      const draft = { result, readings, note, confirmed: true };
      const errors = validateStep(task, task.templateSnapshot.steps[index], { ...task.stepRecords[index], draft });
      const complete = () => applyCommand(state, { type: 'complete', taskId: task.id, commandId: id, expectedStepId: stepId, draft });
      if (expectedAccepted) {
        expect(errors, id).toEqual([]);
        expect(complete().tasks[0].stepRecords[index].status, id).toBe('completed');
        accepted++;
      } else {
        expect(errors.join(' '), id).toContain(reasons[kind]);
        expect(complete, id).toThrow(reasons[kind]);
      }
    }
    expect(accepted).toBe(547);
  });

  const reasons: Record<string, string> = {
    X01: '有效数字', X02: '有效数字', X03: '有效数字', X04: '选项无效',
    X05: '仅异常项', X06: '未定义', X10: '登记异常',
  };
  it.each(edges)('checks $id via IndexedDB and restores original values after reopening', async edge => {
    const { id, value, stepId, result, note, faultTime, expected } = edge;
    const name = 'report-edge-' + id;
    const repo = new IndexedDbRepository(name);
    const state = await repo.mutate(() => current.get(stepId)!);
    const task = state.tasks[0];
    const draft: Draft = { result: (result ?? 'normal') as CheckResult, note, faultTime,
      readings: { 'value-1': value, ...(edge.extra ? { undocumented: 'x' } : {}) } };
    const command = { type: 'complete' as const, commandId: id, taskId: task.id, expectedStepId: stepId, draft };
    const service = new InspectionService(repo);
    if (expected) await service.execute(command);
    else await expect(service.execute(command)).rejects.toThrow(reasons[id]);
    await repo.close();
    const reopened = new IndexedDbRepository(name);
    const recovered = await reopened.load();
    await reopened.close();
    if (expected) {
      expect(recovered.tasks[0].stepRecords.find(r => r.stepId === stepId))
        .toMatchObject({ status: 'completed', draft: { ...draft, confirmed: true } });
      expect(applyCommand(recovered, command)).toBe(recovered);
    } else {
      expect(recovered.tasks).toEqual(state.tasks);
      expect(recovered.processedCommandIds).not.toContain(id);
    }
  });
});

it('rejects results on an asset-only step and out-of-template keys even when stopped', () => {
  const source = createInitialState();
  const assigned = applyCommand(source, { type: 'dispatch', commandId: 'start-cabinet', assetId: 'asset-a03', assigneeId: defaultAssigneeId });
  const taskId = assigned.tasks[0].id;
  const started = applyCommand(assigned, { type: 'start', commandId: 'start', taskId });
  expect(() => applyCommand(started, {
    type: 'complete', commandId: 'unexpected', taskId, expectedStepId: 'verify-asset',
    draft: { assetCode: 'ASSET-A03', confirmed: true, result: 'normal' },
  })).toThrow('未配置检查结果');
  const state = current.get('chiller-03')!;
  expect(() => applyCommand(state, {
    type: 'complete', commandId: 'unknown', taskId: state.tasks[0].id, expectedStepId: 'chiller-03',
    draft: { result: 'standby', note: '备用', readings: { stale: 'old' } },
  })).toThrow('未定义');
});

it('the default cabinet cannot be dispatched to an asset from another template', () => {
  expect(() => applyCommand(createInitialState(), {
    type: 'dispatch', commandId: 'wrong-cabinet', assetId: 'chiller-1', assigneeId: defaultAssigneeId,
  })).toThrow('不属于');
});
