import { readFileSync } from 'node:fs';
import { Blob as NodeBlob } from 'node:buffer';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Modal } from '../../src/features/Modal';
import { Photo } from '../../src/features/Photo';
import { TemplateEditor } from '../../src/features/TemplateEditor';
import { CaptureDialog } from '../../src/features/CaptureDialog';
import { Report } from '../../src/features/Report';
import { validateImage } from '../../src/features/captureImage';
import { createInitialState } from '../../src/data/seed';
import { applyCommand } from '../../src/domain/commands';
import type { EvidencePhoto } from '../../src/domain/types';
import App from '../../src/app/App';
import * as InspectionContext from '../../src/app/InspectionContext';

function assigned() {
  const seed = createInitialState();
  return applyCommand(seed, { type: 'dispatch', commandId: 'test-dispatch', assetId: seed.assets[0].id, assigneeId: seed.assignees[0].id });
}
const photo: EvidencePhoto = { id: 'p1', taskId: 'task-test-dispatch', stepId: 'check-cabinet', source: 'fixture', isDemo: true, blob: new Blob([new Uint8Array(readFileSync('protocol/photo-0001.png'))], { type: 'image/png' }), width: 24, height: 16, name: '机柜外观（演示素材）.png', addedAt: '2026-10-28T08:00:00.000Z' };

beforeEach(() => {
  Object.defineProperty(URL, 'createObjectURL', { configurable: true, value: vi.fn(() => 'blob:local-preview') });
  Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, value: vi.fn() });
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.unstubAllGlobals(); });

describe('reusable inspection components', () => {
  it('closes native dialog through cancel and restores focus', () => {
    const previous = document.createElement('button'); document.body.append(previous); previous.focus();
    const onClose = vi.fn();
    const { unmount } = render(<Modal title="测试弹层" onClose={onClose}><input aria-label="测试字段"/></Modal>);
    const dialog = screen.getByRole('dialog', { name: '测试弹层' });
    fireEvent(dialog, new Event('cancel', { cancelable: true }));
    expect(onClose).toHaveBeenCalledTimes(1);
    unmount();
    expect(document.activeElement).toBe(previous);
    previous.remove();
  });

  it('wraps Tab in both directions and skips disabled or nonvisible controls', () => {
    vi.spyOn(HTMLElement.prototype, 'getClientRects').mockImplementation(function (this: HTMLElement) { return { length: this.dataset.nonvisible ? 0 : 1 } as DOMRectList; });
    render(<Modal title="焦点约束" onClose={vi.fn()}><input aria-label="照片名称"/><button disabled>不可用</button><button data-nonvisible>不可见</button><button>最后一个操作</button></Modal>);
    const close = screen.getByRole('button', { name: '关闭弹窗' });
    const last = screen.getByRole('button', { name: '最后一个操作' });
    expect(document.activeElement).toBe(close);
    fireEvent.keyDown(close, { key: 'Tab', shiftKey: true });
    expect(document.activeElement).toBe(last);
    fireEvent.keyDown(last, { key: 'Tab' });
    expect(document.activeElement).toBe(close);
    fireEvent.keyDown(close, { key: 'Tab' });
    expect(document.activeElement).toBe(screen.getByRole('textbox', { name: '照片名称' }));
    fireEvent.keyDown(document.activeElement!, { key: 'Tab' });
    expect(document.activeElement).toBe(last);
  });

  it('creates previews from Blobs, labels fixtures and releases object URLs', () => {
    const onOpen = vi.fn();
    const { unmount } = render(<Photo photo={photo} onOpen={onOpen}/>);
    expect(screen.getByRole('img')).toHaveAttribute('src', 'blob:local-preview');
    expect(screen.getByText('演示素材 · 已保存')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: `查看照片：${photo.name}` }));
    expect(onOpen).toHaveBeenCalledOnce();
    unmount();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-preview');
  });

  it('rejects empty template fields and preserves fixed endpoint order when reordering', async () => {
    const template = createInitialState().template;
    const onSave = vi.fn().mockResolvedValue(3);
    const { rerender } = render(<TemplateEditor template={template} busy={false} onSave={onSave}/>);
    fireEvent.change(screen.getByLabelText('模板名称'), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: '保存模板' }));
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('请填写模板名称'));
    expect(onSave).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('模板名称'), { target: { value: '新巡检模板' } });
    fireEvent.click(screen.getByRole('button', { name: '上移第 3 步' }));
    fireEvent.click(screen.getByRole('button', { name: '新增检查项' }));
    // A later snapshot cannot silently rebase an open, edited draft.
    rerender(<TemplateEditor template={{ ...template, version: 2 }} busy={false} onSave={onSave}/>);
    fireEvent.click(screen.getByRole('button', { name: '保存模板' }));
    await waitFor(() => expect(onSave).toHaveBeenCalledOnce());
    expect(onSave.mock.calls[0][1]).toBe(1);
    expect(await screen.findByText('模板已本地保存为 v3，只影响后续下发任务。')).toBeInTheDocument();
    const saved = onSave.mock.calls[0][0];
    expect(saved.steps[0].id).toBe('verify-asset');
    expect(saved.steps[1].id).toBe('check-indicators');
    expect(saved.steps.at(-1).id).toBe('submit-report');
    expect(saved.steps).toHaveLength(6);
    expect(template.steps).toHaveLength(5);
  });

  it('shows camera refusal without disabling fixture and file fallback', async () => {
    Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia: vi.fn().mockRejectedValue(new DOMException('denied', 'NotAllowedError')) } });
    const state = assigned(); const task = state.tasks[0];
    render(<CaptureDialog task={task} step={task.templateSnapshot.steps[1]} onClose={vi.fn()} onSave={vi.fn()}/>);
    fireEvent.click(screen.getByRole('button', { name: '开启摄像头' }));
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('无法访问摄像头'));
    expect(screen.getByRole('button', { name: '使用演示图片' })).toBeEnabled();
    expect(screen.getByLabelText('选择本地图片')).toBeEnabled();
    expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledOnce();
  });

  it('stops a camera stream that resolves after the capture dialog closes', async () => {
    let resolve!: (value: MediaStream) => void;
    const stop = vi.fn();
    Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia: vi.fn(() => new Promise<MediaStream>(value => { resolve = value; })) } });
    const state = assigned(); const task = state.tasks[0];
    const { unmount } = render(<CaptureDialog task={task} step={task.templateSnapshot.steps[1]} onClose={vi.fn()} onSave={vi.fn()}/>);
    fireEvent.click(screen.getByRole('button', { name: '开启摄像头' }));
    unmount();
    resolve({ getTracks: () => [{ stop }] } as unknown as MediaStream);
    await waitFor(() => expect(stop).toHaveBeenCalledOnce());
  });

  it('stops active camera tracks when leaving the preview', async () => {
    const stop = vi.fn();
    vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'mediaDevices', { configurable: true, value: { getUserMedia: vi.fn().mockResolvedValue({ getTracks: () => [{ stop }] }) } });
    const state = assigned(); const task = state.tasks[0];
    const { unmount } = render(<CaptureDialog task={task} step={task.templateSnapshot.steps[1]} onClose={vi.fn()} onSave={vi.fn()}/>);
    fireEvent.click(screen.getByRole('button', { name: '开启摄像头' }));
    await waitFor(() => expect(screen.getByRole('button', { name: '摄像头已开启' })).toBeDisabled());
    unmount();
    expect(stop).toHaveBeenCalledOnce();
  });

  it('renders archived step records as read-only and separates completion from abnormal results', () => {
    const state = assigned(); const task = state.tasks[0];
    task.status = 'completed'; task.completedAt = '2026-10-28T08:00:00.000Z';
    task.stepRecords.forEach(record => { record.status = 'completed'; record.draft.confirmed = true; record.confirmedAt = task.completedAt; });
    task.stepRecords[1].draft = { result: 'abnormal', note: '柜门松动' };
    task.stepRecords[1].photoIds = [photo.id]; state.photos = [photo];
    render(<Report state={state} task={task} onClose={vi.fn()}/>);
    expect(screen.getByText('已完成')).toBeInTheDocument();
    expect(screen.getByText('发现异常')).toBeInTheDocument();
    expect(screen.getByText('柜门松动')).toBeInTheDocument();
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /删除/ })).not.toBeInTheDocument();
    expect(screen.getByRole('img')).toHaveAttribute('src', 'blob:local-preview');
  });

  it('keeps archived execution steps on their snapshot when the next task uses another template', () => {
    const seed = createInitialState();
    const template = seed.templates.find(item => item.id === 'diesel')!;
    const state = applyCommand(seed, {
      type: 'dispatch', commandId: 'catalog-history', templateId: template.id,
      assetId: template.assetIds![0], assigneeId: seed.assignees[0].id,
      schedule: { date: '2026-11-12', time: template.timeSlots![0], shift: '白班' },
    });
    const task = state.tasks[0];
    task.status = 'completed';
    task.completedAt = '2026-11-12T08:00:00.000Z';
    task.stepRecords.forEach(record => { record.status = 'completed'; record.confirmedAt = task.completedAt; });
    const step = task.templateSnapshot.steps[1];
    task.stepRecords[1].draft = { result: 'normal', note: '已归档的原任务记录' };
    template.steps[1].title = '修改后的新任务检查项';
    template.version = 2;
    vi.spyOn(InspectionContext, 'useInspection').mockReturnValue({ state, pending: 0, refreshPhotos: vi.fn(), execute: vi.fn() });

    render(<App/>);
    // A fresh page starts the dispatch form on the cabinet template while showing the latest task.
    expect(screen.getByLabelText('巡检模板')).toHaveValue(seed.template.id);
    const archivedStep = screen.getByRole('button', { name: `${step.title} 已完成，查看记录` });
    expect(archivedStep).toBeEnabled();
    expect(screen.getByText(`${task.templateSnapshot.steps.length} 步 · V1 快照`)).toBeInTheDocument();
    fireEvent.click(archivedStep);
    expect(screen.getByRole('dialog', { name: step.title })).toHaveTextContent('已归档的原任务记录');
    fireEvent.click(screen.getByRole('button', { name: '关闭弹窗' }));

    fireEvent.change(screen.getByLabelText('巡检模板'), { target: { value: template.id } });
    expect(screen.getByRole('button', { name: `${step.title} 已完成，查看记录` })).toBeEnabled();
    expect(screen.queryByRole('button', { name: /修改后的新任务检查项/ })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: '下发新任务' })).toBeEnabled();
  });
});

describe('uploaded image boundary', () => {
  it('rejects SVG and oversized images before decode', async () => {
    await expect(validateImage(new NodeBlob(['<svg/>'], { type: 'image/svg+xml' }) as unknown as Blob)).rejects.toThrow('仅支持 JPEG、PNG、WebP');
    await expect(validateImage(new NodeBlob([new Uint8Array(10 * 1024 * 1024 + 1)], { type: 'image/png' }) as unknown as Blob)).rejects.toThrow('不能超过 10MB');
  });
  it('rejects an SVG disguised with an allowed MIME type', async () => {
    await expect(validateImage(new NodeBlob(['<svg xmlns="http://www.w3.org/2000/svg"/>'], { type: 'image/png' }) as unknown as Blob)).rejects.toThrow('内容与格式不符');
  });
});

it('never creates object URLs for plain objects that resemble Blobs', () => {
  const fake = { type: 'image/png', size: 1234 } as Blob;
  render(<Photo photo={{ ...photo, blob: fake }} />);
  expect(URL.createObjectURL).not.toHaveBeenCalled();
  expect(screen.getByText('照片缺失或损坏')).toBeInTheDocument();
});

it('never displays or counts an unlinked photo as evidence in the workbench or step detail', () => {
  const state = assigned();
  const task = state.tasks[0];
  task.status = 'completed';
  task.stepRecords.forEach(record => { record.status = 'completed'; });
  task.stepRecords[1].photoIds = ['missing'];
  state.photos = [photo];
  vi.spyOn(InspectionContext, 'useInspection').mockReturnValue({ state, pending: 0, refreshPhotos: vi.fn(), execute: vi.fn() });
  render(<App/>);
  expect(screen.queryByRole('img')).not.toBeInTheDocument();
  expect(screen.getByTestId('photo-count')).toHaveTextContent('0');
  fireEvent.click(screen.getByRole('button', { name: '检查柜门与外观 已完成，查看记录' }));
  expect(screen.queryByRole('img')).not.toBeInTheDocument();
  expect(screen.getByRole('dialog')).toHaveTextContent('第 2 步 · 照片 1');
});
