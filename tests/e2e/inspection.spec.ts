import { expect, test, type Page } from '@playwright/test';
import { mkdir, readFile } from 'node:fs/promises';
import path from 'node:path';
import type { AuditEvent, EvidencePhoto, Task } from '../../src/domain/types';

const screenshots = path.resolve('artifacts/screenshots');
const fixture = (file: string) => path.resolve('tests/fixtures', file);
const current = (page: Page) => page.getByTestId('current-step');

async function open(page: Page) {
  await page.goto('/');
  await expect(page.getByRole('button', { name: /^下发(?:新)?任务$/ })).toBeVisible();
}
async function dispatch(page: Page) {
  await page.getByRole('button', { name: /^下发(?:新)?任务$/ }).click();
  await expect(page.getByRole('button', { name: '开始巡检', exact: true })).toBeVisible();
}
async function start(page: Page) {
  await dispatch(page);
  await page.getByRole('button', { name: '开始巡检', exact: true }).click();
  await page.getByRole('button', { name: '模拟扫描当前设备', exact: true }).click();
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page)).toContainText('检查柜门与外观');
}
async function photo(page: Page, choice?: string) {
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  if (choice) await dialog.getByRole('button', { name: choice, exact: true }).click();
  await dialog.getByRole('button', { name: '使用演示图片', exact: true }).click();
  await expect(dialog).not.toBeVisible();
}
async function completePhotoStep(page: Page, abnormal = false) {
  await photo(page, abnormal ? '指示灯异常' : undefined);
  await page.getByRole('radio', { name: abnormal ? '异常' : '正常', exact: true }).check();
  if (abnormal) await page.getByRole('textbox', { name: '异常说明（必填）', exact: true }).fill('面板故障指示灯亮，已记录并提交复核');
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
}
async function finish(page: Page) {
  await page.getByRole('checkbox', { name: '我已核对以上记录' }).check();
  await page.getByRole('button', { name: '提交巡检记录', exact: true }).click();
  await expect(page.getByRole('button', { name: '查看巡检报告', exact: true }).first()).toBeVisible();
}
async function fullTask(page: Page, abnormal = false) {
  await start(page);
  await completePhotoStep(page);
  await completePhotoStep(page, abnormal);
  await completePhotoStep(page);
  await finish(page);
}
async function shot(page: Page, name: string) {
  await mkdir(screenshots, { recursive: true });
  await page.evaluate(() => window.scrollTo(0, 0));
  await expect.poll(() => page.locator('img').evaluateAll(images => images.every(item => (item as HTMLImageElement).complete && (item as HTMLImageElement).naturalWidth > 0))).toBe(true);
  await page.screenshot({ path: path.join(screenshots, name), fullPage: true });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
}
async function db(page: Page): Promise<{ tasks: Task[]; photos: EvidencePhoto[]; events: AuditEvent[]; stores: Record<string, unknown[]> }> {
  return page.evaluate(async () => {
    const databases = await indexedDB.databases();
    const name = databases.find(item => item.name)?.name;
    if (!name) throw new Error('No inspection database found');
    const database = await new Promise<IDBDatabase>((resolve, reject) => { const request = indexedDB.open(name); request.onsuccess = () => resolve(request.result); request.onerror = () => reject(request.error); });
    const names = Array.from(database.objectStoreNames);
    const stores: Record<string, unknown[]> = {};
    await Promise.all(names.map(storeName => new Promise<void>((resolve, reject) => {
      const request = database.transaction(storeName, 'readonly').objectStore(storeName).getAll();
      request.onsuccess = () => { stores[storeName] = request.result; resolve(); }; request.onerror = () => reject(request.error);
    })));
    database.close();
    return { tasks: [...(stores.tasks ?? [])].sort((a, b) => (a as { createdAt: string }).createdAt.localeCompare((b as { createdAt: string }).createdAt)), photos: stores.photos ?? [], events: stores.events ?? [], stores };
  }) as Promise<{ tasks: Task[]; photos: EvidencePhoto[]; events: AuditEvent[]; stores: Record<string, unknown[]> }>;
}

for (const viewport of [{ width: 1366, height: 768 }, { width: 1440, height: 900 }, { width: 1920, height: 1080 }]) {
  test(`完整流程、异常、暂停恢复与报告 ${viewport.width}×${viewport.height}`, async ({ page }) => {
    await page.setViewportSize(viewport);
    const errors: string[] = [];
    const external: string[] = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => {
      if (!route.request().url().startsWith('http://127.0.0.1:5173/')) { external.push(route.request().url()); return route.abort(); }
      return route.continue();
    });
    await open(page);
    await shot(page, `${viewport.width}-01-initial.png`);
    await start(page);
    await page.getByRole('button', { name: '完成本步', exact: true }).click();
    await expect(page.getByText('请先拍摄或选择至少 1 张照片', { exact: false })).toBeVisible();
    await expect(current(page)).toContainText('检查柜门与外观');
    await shot(page, `${viewport.width}-02-missing-photo.png`);
    await expect(page.getByText('请先拍摄或选择至少 1 张照片', { exact: false })).toBeInViewport();
    await expect(page.getByRole('button', { name: '完成本步', exact: true })).toBeInViewport({ ratio: 1 });
    await completePhotoStep(page);
    await expect(current(page)).toContainText('检查设备指示灯');
    await photo(page, '指示灯异常');
    await page.getByRole('radio', { name: '异常', exact: true }).check();
    await page.getByRole('textbox', { name: '异常说明（必填）', exact: true }).fill('面板故障指示灯亮，已记录并提交复核');
    await shot(page, `${viewport.width}-03-running.png`);
    await expect(current(page).getByRole('heading', { name: '检查设备指示灯', exact: true })).toBeInViewport({ ratio: 1 });
    await expect(page.getByRole('button', { name: '完成本步', exact: true })).toBeInViewport({ ratio: 1 });
    await page.getByRole('button', { name: '暂停巡检', exact: true }).click();
    await expect(page.getByRole('button', { name: '继续巡检', exact: true })).toBeVisible();
    await page.reload();
    await expect(page.getByRole('button', { name: '继续巡检', exact: true })).toBeVisible();
    await shot(page, `${viewport.width}-04-paused-restored.png`);
    await page.getByRole('button', { name: '继续巡检', exact: true }).click();
    await expect(page.getByRole('textbox', { name: '异常说明（必填）', exact: true })).toHaveValue('面板故障指示灯亮，已记录并提交复核');
    await expect(page.getByRole('radio', { name: '异常', exact: true })).toBeChecked();
    await expect(current(page).locator('img').first()).toBeVisible();
    expect(await current(page).locator('img').first().evaluate((image: HTMLImageElement) => image.complete && image.naturalWidth > 0)).toBe(true);
    await page.getByRole('button', { name: '完成本步', exact: true }).click();
    await completePhotoStep(page);
    await expect(current(page)).toContainText('提交巡检记录');
    await page.getByRole('button', { name: '提交巡检记录', exact: true }).click();
    await expect(page.getByText('请勾选', { exact: false }).first()).toBeVisible();
    await finish(page);
    const saved = await db(page);
    expect(saved.tasks).toHaveLength(1);
    expect(saved.tasks[0].status).toBe('completed');
    expect(saved.tasks[0].stepRecords.filter(item => item.status === 'completed')).toHaveLength(5);
    expect(saved.photos).toHaveLength(3);
    expect(saved.photos.every(item => item.source === 'fixture' && item.isDemo && item.taskId === saved.tasks[0].id)).toBe(true);
    await page.getByRole('button', { name: '查看巡检报告', exact: true }).first().click();
    await expect(page.getByText('发现异常', { exact: true }).first()).toBeVisible();
    await expect(page.getByText('面板故障指示灯亮，已记录并提交复核', { exact: false }).first()).toBeVisible();
    await shot(page, `${viewport.width}-05-completed-report.png`);
    expect(external).toEqual([]);
    expect(errors).toEqual([]);
  });
}

test('校验资产、结果和异常说明，删除照片重新阻断，键盘不能跳步', async ({ page }) => {
  await open(page);
  await dispatch(page);
  await page.reload();
  await expect(page.getByRole('button', { name: '开始巡检', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '开始巡检', exact: true }).click();
  await page.getByLabel('设备资产码', { exact: true }).fill('WRONG-ASSET');
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByRole('alert').last()).toContainText('ASSET-A03');
  await expect(current(page)).toContainText('确认巡检设备');
  await page.getByRole('button', { name: '模拟扫描当前设备', exact: true }).click();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  const lockedStep = page.getByRole('button', { name: '检查控制面板 待执行', exact: true });
  await expect(lockedStep).toBeDisabled();
  await lockedStep.dispatchEvent('click');
  await page.getByLabel('眼镜执行视窗', { exact: true }).focus();
  await page.keyboard.press('ArrowDown');
  await page.keyboard.press('ArrowRight');
  await expect(current(page)).toContainText('检查柜门与外观');
  await photo(page);
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByText('请选择检查结果', { exact: false })).toBeVisible();
  await page.getByRole('radio', { name: '异常', exact: true }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByText('请填写异常说明', { exact: false })).toBeVisible();
  await page.getByRole('textbox', { name: '异常说明（必填）', exact: true }).fill('柜门边缘有划痕');
  await page.getByRole('textbox', { name: '异常说明（必填）', exact: true }).press('ArrowDown');
  await page.getByRole('textbox', { name: '异常说明（必填）', exact: true }).press('Enter');
  await expect(current(page)).toContainText('检查柜门与外观');
  await page.getByRole('button', { name: /删除照片/ }).first().click();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByText('请先拍摄或选择至少 1 张照片', { exact: false })).toBeVisible();
  await photo(page);
  const complete = page.getByRole('button', { name: '完成本步', exact: true });
  await complete.evaluate(element => { (element as HTMLButtonElement).click(); (element as HTMLButtonElement).click(); });
  await expect(current(page)).toContainText('检查设备指示灯');
  const saved = await db(page);
  expect(saved.tasks[0].stepRecords.filter(item => item.status === 'completed')).toHaveLength(2);
  expect(saved.events.filter(item => item.type === 'step_completed' && item.stepId === 'check-cabinet')).toHaveLength(1);
  await page.getByRole('button', { name: '检查柜门与外观 已完成，查看记录', exact: true }).click();
  const detail = page.getByRole('dialog', { name: '检查柜门与外观' });
  await expect(detail).toContainText('已完成 · 只读');
  await expect(detail.locator('input, textarea, select')).toHaveCount(0);
  await expect(detail.getByRole('button', { name: /删除照片/ })).toHaveCount(0);
  await expect(detail.locator('img')).toHaveCount(1);
  await page.keyboard.press('Escape');
  await expect(detail).not.toBeVisible();
});

test('上传三种图片、拒绝错误格式/损坏/超限文件，刷新后 Blob 图片可见', async ({ page }) => {
  await open(page); await start(page);
  for (const extension of ['png', 'jpg', 'webp']) {
    await page.getByRole('button', { name: '采集照片', exact: true }).click();
    const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
    await dialog.getByLabel('选择本地图片').setInputFiles(fixture(`cabinet.${extension}`));
    await expect(dialog).not.toBeVisible();
  }
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  for (const [ext, type] of [['jpg', 'jpeg'], ['png', 'png'], ['webp', 'webp']]) {
    const original = await readFile(fixture(`cabinet.${ext}`));
    await dialog.getByLabel('选择本地图片').setInputFiles({
      name: `partial.${ext}`, mimeType: `image/${type}`, buffer: original.subarray(0, -1),
    });
    await expect(dialog.getByRole('alert')).toContainText('文件不完整');
    expect((await db(page)).photos).toHaveLength(3);
  }
  await dialog.getByLabel('选择本地图片').setInputFiles(fixture('invalid.txt'));
  await expect(dialog.getByRole('alert')).toContainText('仅支持 JPEG、PNG、WebP');
  await dialog.getByLabel('选择本地图片').setInputFiles(fixture('invalid.png'));
  await expect(dialog.getByRole('alert')).toContainText(/已损坏|无法解码/);
  await dialog.getByLabel('选择本地图片').setInputFiles(fixture('undecodable.png'));
  await expect(dialog.getByRole('alert')).toContainText('图片无法解码');
  await dialog.getByLabel('选择本地图片').setInputFiles({ name: 'too-large.png', mimeType: 'image/png', buffer: Buffer.alloc(10 * 1024 * 1024 + 1) });
  await expect(dialog.getByRole('alert')).toContainText('图片不能超过 10MB');
  await dialog.getByRole('button', { name: '关闭弹窗', exact: true }).focus();
  for (let i = 0; i < 12; i++) {
    await page.keyboard.press('Tab');
    expect(await dialog.evaluate(element => element.contains(document.activeElement))).toBe(true);
  }
  await page.keyboard.press('Escape');
  await expect(dialog).not.toBeVisible();
  await expect(page.getByRole('button', { name: '采集照片', exact: true })).toBeFocused();
  await page.reload();
  await expect(current(page).locator('img')).toHaveCount(3);
  expect(await current(page).locator('img').evaluateAll(images => images.every(item => (item as HTMLImageElement).complete && (item as HTMLImageElement).naturalWidth > 0))).toBe(true);
  const saved = await db(page);
  expect(saved.photos).toHaveLength(3);
  expect(saved.photos.every(item => item.source === 'upload' && !item.isDemo)).toBe(true);
});

test('摄像头拒绝权限后保留替代入口，不重复请求权限', async ({ page }) => {
  await page.addInitScript(() => {
    let requests = 0;
    Object.defineProperty(navigator.mediaDevices, 'getUserMedia', { value: async () => { requests++; (window as unknown as { cameraRequests: number }).cameraRequests = requests; throw new DOMException('Permission denied', 'NotAllowedError'); } });
  });
  await open(page); await start(page);
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await dialog.getByRole('button', { name: '开启摄像头', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('无法访问摄像头');
  await dialog.getByRole('button', { name: '使用演示图片', exact: true }).click();
  await expect(dialog).not.toBeVisible();
  expect(await page.evaluate(() => (window as unknown as { cameraRequests: number }).cameraRequests)).toBe(1);
  await page.getByRole('radio', { name: '正常', exact: true }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page)).toContainText('检查设备指示灯');
});

test('照片及步骤写入失败不推进，重试后原子保存', async ({ page }) => {
  await open(page); await start(page);
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  await page.evaluate(() => {
    const original = IDBObjectStore.prototype.put;
    let fail = true;
    IDBObjectStore.prototype.put = function (...args) {
      if (fail && this.name === 'photos') { fail = false; throw new DOMException('Test quota exhaustion', 'QuotaExceededError'); }
      return original.apply(this, args);
    };
  });
  const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await dialog.getByRole('button', { name: '使用演示图片', exact: true }).click();
  await expect(dialog.getByRole('alert')).toContainText('保存失败');
  let saved = await db(page);
  expect(saved.photos).toHaveLength(0);
  expect(saved.tasks[0].stepRecords[1].photoIds).toHaveLength(0);
  expect(saved.events.filter(item => item.type === 'photo_added')).toHaveLength(0);
  await dialog.getByRole('button', { name: '重试保存照片' }).click();
  await expect(dialog).not.toBeVisible();
  await page.getByRole('radio', { name: '正常', exact: true }).check();
  await expect.poll(async () => (await db(page)).tasks[0].stepRecords[1].draft.result).toBe('normal');
  await page.evaluate(() => {
    const resume = new Promise<void>(resolve => window.addEventListener('resume-validation', () => resolve(), { once: true }));
    window.createImageBitmap = new Proxy(window.createImageBitmap, {
      async apply(decode, receiver, args) {
        await resume;
        return Reflect.apply(decode, receiver, args);
      },
    });
    const original = IDBObjectStore.prototype.put;
    let fail = true;
    IDBObjectStore.prototype.put = function (...args) {
      if (fail && this.name === 'events') { fail = false; throw new DOMException('Test quota exhaustion', 'QuotaExceededError'); }
      return original.apply(this, args);
    };
  });
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  const form = current(page).locator('.execution-scroll');
  await expect(form).toHaveJSProperty('inert', true);
  await page.evaluate(() => window.dispatchEvent(new Event('resume-validation')));
  await expect(page.getByRole('alert').last()).toContainText('保存失败');
  await expect(form).toHaveJSProperty('inert', false);
  await expect(current(page)).toContainText('检查柜门与外观');
  saved = await db(page);
  expect(saved.tasks[0].currentStepId).toBe('check-cabinet');
  expect(saved.tasks[0].stepRecords[1].status).toBe('current');
  expect(saved.events.filter(item => item.type === 'step_completed' && item.stepId === 'check-cabinet')).toHaveLength(0);
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page)).toContainText('检查设备指示灯');
  saved = await db(page);
  expect(saved.photos).toHaveLength(1);
  expect(saved.events.filter(item => item.type === 'step_completed' && item.stepId === 'check-cabinet')).toHaveLength(1);
});

test('关闭采集后迟到图片不写入新步骤，迟到相机授权释放 tracks', async ({ page }) => {
  await page.addInitScript(() => {
    const testWindow = window as unknown as { delayPhoto: boolean; releasePhoto?: () => void; resolveCamera?: (value: MediaStream) => void; stopped: number };
    testWindow.stopped = 0;
    const original = HTMLCanvasElement.prototype.toBlob;
    HTMLCanvasElement.prototype.toBlob = function (callback, type, quality) {
      if (testWindow.delayPhoto) {
        testWindow.delayPhoto = false;
        return original.call(this, blob => { testWindow.releasePhoto = () => callback(blob); }, type, quality);
      }
      return original.call(this, callback, type, quality);
    };
    Object.defineProperty(navigator.mediaDevices, 'getUserMedia', { value: () => new Promise<MediaStream>(resolve => { testWindow.resolveCamera = resolve; }) });
  });
  await open(page); await start(page);
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  let dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await page.evaluate(() => { (window as unknown as { delayPhoto: boolean }).delayPhoto = true; });
  await dialog.getByRole('button', { name: '使用演示图片', exact: true }).click();
  await expect.poll(() => page.evaluate(() => !!(window as unknown as { releasePhoto?: () => void }).releasePhoto)).toBe(true);
  await page.keyboard.press('Escape');
  await expect(dialog).not.toBeVisible();
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await dialog.getByLabel('选择本地图片').setInputFiles(fixture('cabinet.png'));
  await expect(dialog).not.toBeVisible();
  await page.getByRole('radio', { name: '正常', exact: true }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page)).toContainText('检查设备指示灯');
  await page.evaluate(() => (window as unknown as { releasePhoto: () => void }).releasePhoto());
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await dialog.getByRole('button', { name: '开启摄像头', exact: true }).click();
  await expect(dialog.getByRole('button', { name: '等待摄像头授权…', exact: true })).toBeVisible();
  await page.keyboard.press('Escape');
  await page.evaluate(() => {
    const testWindow = window as unknown as { resolveCamera: (value: MediaStream) => void; stopped: number };
    testWindow.resolveCamera({ getTracks: () => [{ stop: () => { testWindow.stopped++; } }] } as unknown as MediaStream);
  });
  await expect.poll(() => page.evaluate(() => (window as unknown as { stopped: number }).stopped)).toBe(1);
  const saved = await db(page);
  expect(saved.photos).toHaveLength(1);
  expect(saved.photos[0].stepId).toBe('check-cabinet');
  expect(saved.tasks[0].stepRecords[2].photoIds).toHaveLength(0);
});

test('模拟摄像头拍照成功，保存后停止所有 tracks', async ({ page }) => {
  await page.addInitScript(() => {
    // A real MediaStream from a deterministic canvas exercises video + capture without camera hardware.
    Object.defineProperty(navigator.mediaDevices, 'getUserMedia', { value: async () => {
      const canvas = document.createElement('canvas');
      canvas.width = 640; canvas.height = 480;
      const context = canvas.getContext('2d')!;
      const stream = canvas.captureStream(10);
      context.fillStyle = '#23425f'; context.fillRect(0, 0, 640, 480);
      context.fillStyle = 'white'; context.font = '28px sans-serif'; context.fillText('CAMERA TEST FRAME', 40, 120);
      (window as unknown as { cameraStream: MediaStream }).cameraStream = stream;
      return stream;
    } });
  });
  await open(page); await start(page);
  await page.getByRole('button', { name: '采集照片', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  await dialog.getByRole('button', { name: '开启摄像头', exact: true }).click();
  await expect(dialog.locator('video')).toBeVisible();
  await expect.poll(() => dialog.locator('video').evaluate((video: HTMLVideoElement) => video.videoWidth)).toBeGreaterThan(0);
  await dialog.getByRole('button', { name: '拍照并保存', exact: true }).click();
  await expect(dialog).not.toBeVisible();
  expect(await page.evaluate(() => (window as unknown as { cameraStream: MediaStream }).cameraStream.getTracks().every(track => track.readyState === 'ended'))).toBe(true);
  const saved = await db(page);
  expect(saved.photos).toHaveLength(1);
  expect(saved.photos[0].source).toBe('camera');
  expect(saved.photos[0].isDemo).toBe(false);
});

test('模板快照、内部顺序与通用新增检查项，新任务执行新版本', async ({ page }) => {
  await open(page); await start(page);
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  await page.getByLabel('第 3 步名称', { exact: true }).fill('检查电源指示灯（新版）');
  await page.getByLabel('第 3 步照片数量', { exact: true }).fill('2');
  await page.getByRole('button', { name: '新增检查项', exact: true }).click();
  await page.getByLabel('第 5 步名称', { exact: true }).fill('检查散热通道');
  await page.getByLabel('第 5 步照片数量', { exact: true }).fill('0');
  await page.getByLabel('第 5 步必填检查结果', { exact: true }).uncheck();
  await page.getByRole('button', { name: '上移第 5 步', exact: true }).click();
  await expect(page.getByLabel('第 4 步名称', { exact: true })).toHaveValue('检查散热通道');
  await page.getByRole('button', { name: '下移第 4 步', exact: true }).click();
  await page.getByRole('button', { name: '新增检查项', exact: true }).click();
  await page.getByRole('button', { name: '删除第 6 步', exact: true }).click();
  await expect(page.getByLabel('第 1 步名称', { exact: true })).toHaveValue('确认巡检设备');
  await expect(page.getByLabel('第 6 步名称', { exact: true })).toHaveValue('提交巡检记录');
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  await completePhotoStep(page);
  await expect(current(page)).toContainText('检查设备指示灯');
  await completePhotoStep(page);
  await completePhotoStep(page);
  await finish(page);
  let saved = await db(page);
  expect(saved.tasks[0].templateSnapshot.version).toBe(1);
  expect(saved.tasks[0].templateSnapshot.steps).toHaveLength(5);
  await page.getByRole('button', { name: '查看巡检报告', exact: true }).click();
  await expect(page.getByTestId('inspection-report')).toContainText('模板 v1');
  await expect(page.getByTestId('inspection-report')).not.toContainText('检查电源指示灯（新版）');
  await page.getByRole('button', { name: '返回工作台', exact: true }).click();
  await start(page);
  await completePhotoStep(page);
  await expect(current(page)).toContainText('检查电源指示灯（新版）');
  await photo(page);
  await page.getByRole('radio', { name: '正常', exact: true }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByText('请先拍摄或选择至少 2 张照片', { exact: false })).toBeVisible();
  await photo(page);
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await completePhotoStep(page);
  await expect(current(page)).toContainText('检查散热通道');
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await finish(page);
  saved = await db(page);
  expect(saved.tasks).toHaveLength(2);
  expect(saved.tasks[1].templateSnapshot.version).toBe(2);
  expect(saved.tasks[1].templateSnapshot.steps).toHaveLength(6);
  expect(saved.photos.filter(item => item.taskId === saved.tasks[0].id)).toHaveLength(3);
  expect(saved.photos.filter(item => item.taskId === saved.tasks[1].id)).toHaveLength(4);
});

test('已完成任务的步骤清单保留快照，切换历史任务不受待下发模板影响', async ({ page }) => {
  await open(page); await fullTask(page);
  const first = (await db(page)).tasks[0];
  const checklist = page.locator('.step-section');
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  await page.getByLabel('第 3 步名称', { exact: true }).fill('新版指示灯检查');
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();

  async function expectSnapshot(task: Task) {
    await expect(checklist).toContainText(`${task.templateSnapshot.steps.length} 步 · V${task.templateSnapshot.version} 快照`);
    await expect(checklist.locator('.step-copy strong')).toHaveText(task.templateSnapshot.steps.map(step => step.title));
    await expect(checklist.locator('button:disabled')).toHaveCount(0);
  }
  await expectSnapshot(first);
  await page.reload();
  await expect(page.getByRole('button', { name: '下发新任务', exact: true })).toBeVisible();
  await expectSnapshot(first);
  await checklist.getByRole('button', { name: '检查设备指示灯 已完成，查看记录', exact: true }).click();
  const detail = page.getByRole('dialog', { name: '检查设备指示灯', exact: true });
  await expect(detail).toContainText('已完成 · 只读');
  await expect(detail.locator('img')).toHaveCount(1);
  await page.keyboard.press('Escape');

  await fullTask(page);
  const second = (await db(page)).tasks[1];
  await expectSnapshot(second);
  await page.getByRole('combobox', { name: '切换查看任务', exact: true }).selectOption(first.id);
  await expectSnapshot(first);
  await page.getByLabel('巡检模板', { exact: true }).selectOption('chiller');
  await expectSnapshot(first);
  await page.getByRole('combobox', { name: '切换查看任务', exact: true }).selectOption(second.id);
  await expectSnapshot(second);
  await page.screenshot({ path: 'artifacts/verification-20261112/web-history-snapshot.png', fullPage: true });
});

test('报告 JSON、打印、历史只读和多任务隔离', async ({ page }) => {
  await open(page); await fullTask(page, true);
  const firstSaved = await db(page);
  const first = firstSaved.tasks[0];
  const firstEvents = firstSaved.events.filter(event => event.taskId === first.id).sort((a, b) => (a.sequence ?? 0) - (b.sequence ?? 0) || a.occurredAt.localeCompare(b.occurredAt));
  await page.getByRole('button', { name: '查看巡检报告', exact: true }).first().click();
  const report = page.getByTestId('inspection-report');
  await expect(report).toContainText('机柜 A03');
  await expect(report).toContainText('张工（演示）');
  await expect(report.locator('img')).toHaveCount(3);
  await expect(report.locator('.report-step')).toHaveCount(5);
  await expect(report).toContainText('开始时间');
  await expect(report).toContainText('完成时间');
  for (const timestamp of [first.createdAt, first.startedAt!, first.completedAt!]) {
    const display = await page.evaluate(value => new Date(value).toLocaleString('zh-CN', { hour12: false }), timestamp);
    await expect(report).toContainText(display);
  }
  await expect(report.locator('.report-audit li')).toHaveCount(firstEvents.length);
  expect(await report.locator('.report-audit li span').allTextContents()).toEqual(firstEvents.map(event => event.summary));
  const downloaded = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出 JSON', exact: true }).click();
  const download = await downloaded;
  const downloadPath = await download.path();
  expect(downloadPath).not.toBeNull();
  const text = await readFile(downloadPath!, 'utf8');
  const record = JSON.parse(text);
  expect(record.task.id).toBe(first.id);
  expect(record.statistics).toEqual({ completed: 5, total: 5, photos: 3, abnormal: 1, percent: 100 });
  expect(record.conclusion).toBe('发现异常');
  expect(record.photos).toHaveLength(3);
  expect(text).not.toContain('blob:');
  expect(record.photos.every((item: { mimeType: string; size: number; taskId: string }) => item.mimeType === 'image/png' && item.size > 0 && item.taskId === first.id)).toBe(true);
  await page.evaluate(() => { window.print = () => { (window as unknown as { printed: boolean }).printed = true; }; });
  await page.getByRole('button', { name: '打印报告', exact: true }).click();
  await expect.poll(() => page.evaluate(() => (window as unknown as { printed?: boolean }).printed)).toBe(true);
  await page.emulateMedia({ media: 'print' });
  await expect(page.getByRole('button', { name: '打印报告', exact: true })).not.toBeVisible();
  await expect(page.locator('.no-print:visible')).toHaveCount(0);
  await expect(report.locator('.report-paper')).toBeVisible();
  await page.emulateMedia({ media: 'screen' });
  await page.getByRole('button', { name: '返回工作台', exact: true }).click();
  await fullTask(page);
  await page.getByRole('button', { name: /^巡检记录/ }).click();
  await page.getByRole('button', { name: '查看报告', exact: true }).last().click();
  await expect(report).toContainText(first.id);
  await expect(report).toContainText('面板故障指示灯亮，已记录并提交复核');
  expect(await report.locator('img').count()).toBe(3);
  await expect(report.locator('.report-audit li')).toHaveCount(firstEvents.length);
  expect(await report.locator('.report-audit li span').allTextContents()).toEqual(firstEvents.map(event => event.summary));
  const saved = await db(page);
  expect(saved.tasks).toHaveLength(2);
  expect(saved.events.filter(item => item.taskId === first.id).every(item => !item.summary.includes('undefined'))).toBe(true);
  expect(saved.photos.filter(item => item.taskId === first.id)).toHaveLength(3);
  expect(saved.photos.filter(item => item.taskId !== first.id)).toHaveLength(3);
});

test('管理端可导出 Android task.dispatch 任务文件', async ({ page }) => {
  await open(page);
  await dispatch(page);
  const downloaded = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出 Android task.dispatch', exact: true }).click();
  const download = await downloaded;
  const downloadPath = await download.path();
  expect(downloadPath).not.toBeNull();
  const envelope = JSON.parse(await readFile(downloadPath!, 'utf8')) as {
    type: string;
    version: number;
    taskId: string;
    payload: { template: { id: string }; steps: unknown[]; asset: { code: string } };
  };
  expect(envelope).toMatchObject({ type: 'task.dispatch', version: 1 });
  expect(envelope.taskId).toMatch(/^task-/);
  expect(envelope.payload.template.id).toBe('template-cabinet-inspection');
  expect(envelope.payload.asset.code).toBe('ASSET-A03');
  expect(envelope.payload.steps).toHaveLength(5);
});

test('重置取消保留数据，连续三轮重置不残留任务图片和事件', async ({ page }) => {
  await open(page);
  for (let round = 0; round < 3; round++) {
    await start(page); await photo(page);
    await page.getByRole('button', { name: '重新演示', exact: true }).click();
    let dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '取消', exact: true }).click();
    expect((await db(page)).photos).toHaveLength(1);
    await page.getByRole('button', { name: '重新演示', exact: true }).click();
    dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '确认重置', exact: true }).click();
    await expect(page.getByRole('button', { name: /^下发(?:新)?任务$/ })).toBeEnabled();
    const saved = await db(page);
    expect(saved.tasks).toHaveLength(0);
    expect(saved.photos).toHaveLength(0);
    expect(saved.events).toHaveLength(0);
    expect(saved.stores.configuration).toHaveLength(1);
    const config = saved.stores.configuration[0] as { template: { version: number; steps: unknown[] }; assets: unknown[] };
    expect(config.template.version).toBe(1);
    expect(config.template.steps).toHaveLength(5);
    expect(config.assets).toHaveLength(33);
    await page.reload();
    await expect(page.getByRole('button', { name: /^下发(?:新)?任务$/ })).toBeEnabled();
  }
});

test('首末固定步骤的照片与结果要求也由配置驱动', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  for (const index of [1, 5]) {
    await page.getByLabel(`第 ${index} 步照片数量`, { exact: true }).fill('1');
    await page.getByLabel(`第 ${index} 步必填检查结果`, { exact: true }).check();
  }
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  await dispatch(page);
  await page.getByRole('button', { name: '开始巡检', exact: true }).click();
  await page.getByRole('button', { name: '模拟扫描当前设备', exact: true }).click();
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(page.getByText('请先拍摄或选择至少 1 张照片', { exact: false })).toBeVisible();
  await expect(page.getByText('请选择检查结果', { exact: false })).toBeVisible();
  await completePhotoStep(page);
  await completePhotoStep(page);
  await completePhotoStep(page);
  await completePhotoStep(page);
  await expect(current(page)).toContainText('提交巡检记录');
  await page.getByRole('checkbox', { name: '我已核对以上记录' }).check();
  await page.getByRole('button', { name: '提交巡检记录', exact: true }).click();
  await expect(page.getByText('请先拍摄或选择至少 1 张照片', { exact: false })).toBeVisible();
  await photo(page);
  await page.getByRole('radio', { name: '正常', exact: true }).check();
  await page.getByRole('button', { name: '提交巡检记录', exact: true }).click();
  await expect(page.getByRole('button', { name: '查看巡检报告', exact: true })).toBeVisible();
  const saved = await db(page);
  expect(saved.tasks[0].status).toBe('completed');
  expect(saved.photos).toHaveLength(5);
  expect(saved.tasks[0].stepRecords.every(record => record.draft.result === 'normal' && record.photoIds.length === 1)).toBe(true);
});

test('非默认设备和人员下发后刷新，管理区与眼镜保持同一快照', async ({ page }) => {
  await open(page);
  await page.getByRole('combobox', { name: '目标设备', exact: true }).selectOption('asset-b01');
  await page.getByRole('combobox', { name: '执行人', exact: true }).selectOption('worker-li');
  await dispatch(page);
  await page.reload();
  await expect(page.getByRole('button', { name: '开始巡检', exact: true })).toBeVisible();
  await expect(page.getByRole('combobox', { name: '目标设备', exact: true })).toHaveValue('asset-b01');
  await expect(page.getByRole('combobox', { name: '执行人', exact: true })).toHaveValue('worker-li');
  await expect(page.getByRole('region', { name: '眼镜执行预览', exact: true })).toContainText('机柜 B01');
  await expect(page.getByRole('region', { name: '眼镜执行预览', exact: true })).toContainText('李工（演示）');
  await page.getByRole('button', { name: '开始巡检', exact: true }).click();
  await page.getByRole('button', { name: '模拟扫描当前设备', exact: true }).click();
  await expect(page.getByRole('textbox', { name: '设备资产码', exact: true })).toHaveValue('ASSET-B01');
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page)).toContainText('检查柜门与外观');
  const saved = await db(page);
  expect(saved.tasks[0].assetSnapshot.code).toBe('ASSET-B01');
  expect(saved.tasks[0].assigneeSnapshot.name).toBe('李工（演示）');
});

test('原生双击不会越过连续无必填资料的检查项', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  for (const index of [2, 3, 4]) {
    await page.getByLabel(`第 ${index} 步照片数量`, { exact: true }).fill('0');
    await page.getByLabel(`第 ${index} 步必填检查结果`, { exact: true }).uncheck();
  }
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  await start(page);
  await page.getByRole('button', { name: '完成本步', exact: true }).dblclick({ delay: 80 });
  await expect(current(page)).toContainText('检查设备指示灯');
  const saved = await db(page);
  expect(saved.tasks[0].currentStepId).toBe('check-indicators');
  expect(saved.tasks[0].stepRecords.filter(record => record.status === 'completed')).toHaveLength(2);
  expect(saved.events.filter(item => item.type === 'step_completed')).toHaveLength(2);
});

test('首末步骤只要求照片时可清理旧版草稿结果并保留备注和照片', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  for (const index of [1, 5]) {
    await page.getByLabel(`第 ${index} 步照片数量`, { exact: true }).fill('1');
    await expect(page.getByLabel(`第 ${index} 步必填检查结果`, { exact: true })).not.toBeChecked();
  }
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  await dispatch(page);
  await page.getByRole('button', { name: '开始巡检', exact: true }).click();
  await page.getByRole('button', { name: '模拟扫描当前设备', exact: true }).click();
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await photo(page);
  const [task] = (await db(page)).tasks;
  task.stepRecords[0].draft = { ...task.stepRecords[0].draft, result: 'abnormal', note: '旧版备注' };
  // The previous editor offered a result selector on photo-only asset and review steps.
  await page.evaluate(async task => {
    const database = await new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('wearable-inspection-demo');
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    await new Promise<void>((resolve, reject) => {
      const tx = database.transaction('tasks', 'readwrite');
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error);
      tx.objectStore('tasks').put(task);
    });
    database.close();
  }, task);
  await page.reload();
  await expect(current(page)).toContainText('确认巡检设备');
  expect(await current(page).getByRole('radio').count()).toBe(0);
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page).getByRole('alert')).toContainText('本步未配置检查结果');
  await current(page).getByRole('button', { name: '清除旧版检查结果' }).click();
  await expect(current(page).getByLabel('检查备注（选填）')).toHaveValue('旧版备注');
  await page.getByRole('button', { name: '完成本步', exact: true }).click();
  for (let i = 0; i < 3; i++) await completePhotoStep(page);
  await expect(current(page)).toContainText('提交巡检记录');
  await expect(current(page).getByRole('radio')).toHaveCount(0);
  await photo(page);
  await finish(page);
  const saved = await db(page);
  expect(saved.tasks[0].status).toBe('completed');
  expect(saved.tasks[0].stepRecords[0].draft.note).toBe('旧版备注');
  for (const i of [0, 4]) {
    expect(saved.tasks[0].stepRecords[i].draft.result).toBeUndefined();
    expect(saved.tasks[0].stepRecords[i].photoIds).toHaveLength(1);
  }
});

test('旧草稿中的未知读数需明确移除，保留当前项的其他原值与照片', async ({ page }) => {
  await open(page);
  await start(page);
  await photo(page);
  const [task] = (await db(page)).tasks;
  const saved = task.stepRecords[1];
  saved.draft = { result: 'normal', note: '柜门完好', readings: { unknown: ' +12.50 ' } };
  await page.evaluate(async snapshot => {
    const database = await new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('wearable-inspection-demo');
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    await new Promise<void>((resolve, reject) => {
      const tx = database.transaction('tasks', 'readwrite');
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error);
      tx.objectStore('tasks').put(snapshot);
    });
    database.close();
  }, task);
  await page.reload();
  const done = page.getByRole('button', { name: '完成本步', exact: true });
  await done.click();
  await expect(current(page).getByRole('alert')).toContainText('存在未定义的检查字段');
  expect((await db(page)).tasks[0].stepRecords[1]).toEqual(saved);
  await expect(current(page)).toContainText('unknown');
  await current(page).getByRole('button', { name: '清除未定义读数' }).click();
  await done.click();
  await expect(current(page)).toContainText('检查设备指示灯');
  const recorded = (await db(page)).tasks[0].stepRecords[1];
  expect(recorded.draft).toMatchObject({ result: 'normal', note: '柜门完好' });
  expect(recorded.draft.readings).toEqual({});
  expect(recorded.photoIds).toEqual(saved.photoIds);
});

test('机柜本地零照片模板导出时提示 Android 必拍规则', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '流程模板', exact: true }).click();
  await page.getByLabel('第 2 步照片数量', { exact: true }).fill('0');
  await page.getByRole('button', { name: '保存模板', exact: true }).click();
  await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  await dispatch(page);
  const downloads: string[] = [];
  page.on('download', item => downloads.push(item.suggestedFilename()));
  await page.getByRole('button', { name: '导出 Android task.dispatch', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('机柜检查项至少需要一张照片');
  expect(downloads).toEqual([]);
  await expect(page.getByRole('button', { name: '开始巡检', exact: true })).toBeEnabled();
});

async function removePhotoFromStorage(page: Page, id: string, reload = true) {
  await page.evaluate(async id => {
    const database = await new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open('wearable-inspection-demo');
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    await new Promise<void>((resolve, reject) => {
      const tx = database.transaction('photos', 'readwrite');
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error);
      tx.objectStore('photos').delete(id);
    });
    database.close();
  }, id);
  if (reload) await page.reload();
}

test('当前项缺图可清理失效引用并重拍，已交项缺图时终审不产生完成事件', async ({ page }) => {
  await open(page);
  await start(page);
  await photo(page);
  await removePhotoFromStorage(page, (await db(page)).photos[0].id);
  await current(page).getByRole('radio', { name: '正常', exact: true }).check();
  const done = current(page).getByRole('button', { name: '完成本步', exact: true });
  await done.click();
  await expect(current(page).getByRole('alert')).toContainText('第 2 步');
  await current(page).getByRole('button', { name: '移除本步失效引用' }).click();
  await done.click();
  await expect(current(page).getByRole('alert')).toContainText('至少 1 张照片');
  await photo(page);
  await done.click();
  for (let i = 0; i < 2; i++) await completePhotoStep(page);
  const [review] = (await db(page)).tasks;
  await removePhotoFromStorage(page, review.stepRecords[1].photoIds[0]);
  await current(page).getByRole('checkbox', { name: '我已核对以上记录' }).check();
  await current(page).getByRole('button', { name: '提交巡检记录' }).click();
  await expect(current(page).getByRole('alert')).toContainText('第 2 步 · 照片 1');
  const after = await db(page);
  expect(after.tasks[0].status).toBe('running');
  expect(after.tasks[0].stepRecords[1]).toEqual(review.stepRecords[1]);
  expect(after.events.some(e => e.type === 'completed')).toBe(false);
});

test('历史报告缺图仍可查阅，阻止当作完整报告打印和导出', async ({ page }) => {
  await open(page);
  await fullTask(page);
  const [archived] = (await db(page)).tasks;
  await removePhotoFromStorage(page, archived.stepRecords[1].photoIds[0]);
  await page.getByRole('button', { name: '查看巡检报告', exact: true }).first().click();
  const report = page.getByTestId('inspection-report');
  await expect(report.getByRole('alert')).toContainText('第 2 步 · 照片 1');
  await expect(report.getByRole('button', { name: '导出 JSON' })).toBeDisabled();
  await expect(report.getByRole('button', { name: '打印报告' })).toBeDisabled();
  expect((await db(page)).tasks[0]).toEqual(archived);
  await report.getByRole('button', { name: '保留原单并复检' }).click();
  const dialog = page.getByRole('dialog', { name: '确认复检' });
  await expect(dialog).toContainText(archived.templateSnapshot.steps[1].title);
  await dialog.getByLabel('复检执行人').selectOption('worker-li');
  await dialog.getByRole('button', { name: '确认创建复检单' }).click();
  await expect(page.getByRole('button', { name: '开始巡检' })).toBeVisible();
  const saved = await db(page);
  expect(saved.tasks).toHaveLength(2);
  expect(saved.tasks[0]).toEqual(archived);
  expect(saved.tasks[1]).toMatchObject({ reinspectionOf: archived.id, requiredPhotoStepIds: [archived.stepRecords[1].stepId] });
});

test('前项失图仅在二次确认后保留原单并复检，重启后可重新核验、采集、派单', async ({ page }) => {
  await open(page);
  await start(page);
  await completePhotoStep(page, true);
  await completePhotoStep(page);
  const [old] = (await db(page)).tasks;
  const repeat = page.getByRole('button', { name: '保留原单并复检', exact: true });
  await expect(repeat).toHaveCount(0);
  await removePhotoFromStorage(page, old.stepRecords[1].photoIds[0]);
  await expect(repeat).toBeVisible();
  await repeat.click();
  const dialog = page.getByRole('dialog', { name: '确认复检' });
  await expect(dialog).toContainText('第 2 步 · 照片 1');
  await dialog.getByRole('button', { name: '取消' }).click();
  expect((await db(page)).tasks).toEqual([old]);
  await repeat.click();
  await page.setViewportSize({ width: 1366, height: 768 });
  await expect(dialog.getByLabel('复检执行人')).toHaveValue('');
  await dialog.getByLabel('复检执行人').selectOption('worker-li');
  await dialog.getByRole('button', { name: '确认创建复检单' }).click();
  await expect(page.getByRole('button', { name: '开始巡检' })).toBeInViewport({ ratio: 1 });
  expect(await page.locator('.progress-track > span').evaluate(el => el.clientWidth)).toBe(0);
  await expect(page.getByRole('button', { name: '开始巡检' })).toBeVisible();
  await page.reload();
  const { tasks, photos, events } = await db(page);
  expect(tasks).toHaveLength(2);
  expect(tasks[0]).toMatchObject({ id: old.id, status: 'needs_review', stepRecords: old.stepRecords });
  expect(tasks[1]).toMatchObject({ status: 'assigned', reinspectionOf: old.id });
  expect(photos).toHaveLength(1);
  expect(photos[0].taskId).toBe(old.id);
  expect(events.some(e => e.type === 'completed')).toBe(false);
  const select = page.getByLabel('切换查看任务');
  await select.selectOption(old.id);
  await expect(page.getByText('原单待复查', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: /采集照片|开始巡检|提交巡检记录|查看巡检报告|导出 Android/ })).toHaveCount(0);
  await select.selectOption(tasks[1].id);
  await page.getByRole('button', { name: '开始巡检' }).click();
  await expect(current(page).getByLabel('设备资产码')).toHaveValue('');
  await page.getByRole('button', { name: '模拟扫描当前设备' }).click();
  await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
  await page.getByRole('button', { name: '完成本步' }).click();
  await expect(page.getByTestId('photo-count')).toHaveText('0');
  for (let i = 0; i < 3; i++) await completePhotoStep(page);
  await finish(page);
  await dispatch(page);
  const stored = await db(page);
  expect(stored.tasks.map(t => t.status)).toEqual(['needs_review', 'completed', 'assigned']);
  expect(stored.events.filter(e => e.type === 'completed').map(e => e.taskId)).toEqual([tasks[1].id]);
});

test('查看历史单时先切回当前任务，导出文件与表单目标一致', async ({ page }) => {
  await open(page);
  await fullTask(page);
  const exportButton = page.getByRole('button', { name: '导出 Android task.dispatch', exact: true });
  await expect(exportButton).toHaveCount(0);
  await page.getByLabel('巡检模板', { exact: true }).selectOption('diesel');
  await page.getByLabel('目标设备', { exact: true }).selectOption('diesel-west');
  await page.getByLabel('巡检时段', { exact: true }).selectOption('10:00');
  await dispatch(page);
  const [old, active] = (await db(page)).tasks;
  await page.getByLabel('切换查看任务').selectOption(old.id);
  await expect(exportButton).toHaveCount(0);
  await page.getByRole('button', { name: '返回当前任务', exact: true }).click();
  await expect(page.getByLabel('切换查看任务')).toHaveValue(active.id);
  const download = page.waitForEvent('download');
  await exportButton.click();
  const json = JSON.parse(await readFile(await (await download).path(), 'utf8'));
  expect(json).toMatchObject({ taskId: active.id, payload: {
    template: { id: 'diesel' }, asset: { id: 'diesel-west' }, schedule: { timeSlot: '10:00' },
  } });
  expect(json.payload).not.toHaveProperty('recheckOf');
});

test('四号楼复检重新排班，导出包括原单号和补拍步骤，补证后才可提交', async ({ page }) => {
  await open(page);
  await page.getByLabel('巡检模板', { exact: true }).selectOption('chiller');
  await page.getByLabel('目标设备', { exact: true }).selectOption('chiller-1');
  await page.getByLabel('巡检日期', { exact: true }).fill('2026-12-18');
  await page.getByLabel('值班工程师', { exact: true }).fill('原值班员');
  async function advance() {
    // The previous step can still show a checked 待机 while its image is being verified.
    // Wait for the new persisted step and its rendered form before checking another radio.
    const task = (await db(page)).tasks.at(-1)!;
    const steps = task.templateSnapshot.steps;
    const next = steps[steps.findIndex(step => step.id === task.currentStepId) + 1];
    await page.getByRole('button', { name: '完成本步', exact: true }).click();
    await expect.poll(async () => (await db(page)).tasks.at(-1)?.currentStepId).toBe(next.id);
    await expect(current(page).locator('.current-step-title')).toHaveText(next.title);
  }
  async function verifyAsset() {
    await page.getByRole('button', { name: '开始巡检', exact: true }).click();
    await page.getByRole('button', { name: '模拟扫描当前设备' }).click();
    await page.getByRole('checkbox', { name: '我已核对设备名称与位置' }).check();
    await advance();
  }
  async function standby(expectAdvance = true) {
    await current(page).getByRole('radio', { name: '待机' }).check();
    await current(page).getByLabel('状态原因（必填）').fill('设备备用');
    if (expectAdvance) await advance();
    else await page.getByRole('button', { name: '完成本步', exact: true }).click();
  }
  await dispatch(page);
  await verifyAsset();
  await standby();
  await standby();
  await expect(current(page)).toContainText('冷凝压力');
  await photo(page);
  await standby();
  await expect(current(page)).toContainText('蒸发压力');
  const [old] = (await db(page)).tasks;
  await removePhotoFromStorage(page, old.stepRecords[3].photoIds[0]);
  await page.getByRole('button', { name: '保留原单并复检' }).click();
  const dialog = page.getByRole('dialog', { name: '确认复检' });
  await expect(dialog).toContainText('冷凝压力');
  await expect(dialog.getByLabel('复检时段')).toHaveValue('');
  await expect(dialog.getByLabel('复检班次')).toHaveValue('');
  await expect(dialog.getByLabel('复检值班工程师')).toHaveValue('');
  await dialog.getByLabel('复检执行人').selectOption('worker-li');
  await dialog.getByLabel('复检日期').fill('2026-12-19');
  await dialog.getByLabel('复检时段').selectOption('03:00');
  await dialog.getByLabel('复检班次').selectOption('夜班');
  await dialog.getByRole('button', { name: '确认创建复检单' }).click();
  await expect(page.getByText('收到复检任务', { exact: true })).toBeVisible();
  await page.reload();
  const download = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出 Android task.dispatch', exact: true }).click();
  const json = JSON.parse(await readFile(await (await download).path(), 'utf8'));
  expect(json.taskId).not.toBe(old.id);
  expect(json.payload).toMatchObject({ recheckOf: old.id, requiredPhotoStepIds: ['chiller-03'],
    assignee: { id: 'worker-li' }, schedule: { date: '2026-12-19', timeSlot: '03:00', shift: '夜班' } });
  expect(json.payload.schedule).not.toHaveProperty('engineer');
  await verifyAsset();
  await standby();
  await standby();
  await expect(current(page)).toContainText('复检补拍');
  await standby(false);
  await expect(current(page).getByRole('alert')).toContainText('至少 1 张照片');
  await photo(page);
  await advance();
  for (let i = 4; i < old.stepRecords.length - 1; i++) await standby();
  await finish(page);
  await page.getByRole('button', { name: '查看巡检报告' }).first().click();
  const report = page.getByTestId('inspection-report');
  await expect(report).toContainText(old.id);
  await expect(report).toContainText('复检补拍项');
  await expect(report).toContainText('李工');
  await expect(report).toContainText('2026-12-19');
});

async function corruptPhoto(page: Page, id: string, damage: number | 'replacement' | 'legacy') {
  await page.evaluate(async ({id, damage}) => {
    const db = await new Promise<IDBDatabase>((resolve, reject) => {
      const open = indexedDB.open('wearable-inspection-demo');
      open.onsuccess = () => resolve(open.result);
      open.onerror = () => reject(open.error);
    });
    const tx = db.transaction('photos', 'readwrite');
    const store = tx.objectStore('photos');
    const read = store.get(id);
    read.onsuccess = () => {
      const photo = read.result as EvidencePhoto;
      if (damage === 'legacy') {
        delete photo.sha256;
        delete photo.sizeBytes;
        photo.blob = new Blob([new Uint8Array(128)], { type: photo.blob.type });
      } else if (damage === 'replacement') {
        photo.blob = new Blob([photo.blob.slice(0, -1), new Uint8Array([0])], { type: photo.blob.type });
      } else photo.blob = photo.blob.slice(0, damage, photo.blob.type);
      store.put(photo);
    };
    await new Promise<void>((resolve, reject) => {
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error);
    });
    db.close();
  }, {id, damage});
}

for (const damage of [1, 24, 'legacy', 'replacement'] as const) {
  test(`已存照片损坏后终审拒绝且保留复检入口 · ${damage}`, async ({page}) => {
    await open(page);
    await start(page);
    for (let i = 0; i < 3; i++) await completePhotoStep(page);
    const review = page.getByRole('checkbox', { name: '我已核对以上记录' });
    await expect(review).toBeVisible();
    const snapshot = await db(page);
    const id = snapshot.tasks[0].stepRecords[1].photoIds[0];
    expect(snapshot.photos.find(photo => photo.id === id)?.sha256).toMatch(/^[0-9a-f]{64}$/);
    await corruptPhoto(page, id, damage);
    await page.reload();
    await expect(page.getByRole('button', { name: '保留原单并复检' })).toBeVisible();
    await review.check();
    await page.getByRole('button', { name: '提交巡检记录', exact: true }).click();
    await expect(current(page).getByRole('alert')).toContainText('第 2 步 · 照片 1');
    const after = await db(page);
    expect(after.tasks[0].status).toBe('running');
    expect(after.events.some(event => event.type === 'completed')).toBe(false);
  });
}

for (const action of ['导出 JSON', '打印报告']) {
  test(`报告打开后原图被替换，拒绝${action}并提供复检入口`, async ({ page }) => {
    await open(page);
    await fullTask(page);
    await page.getByRole('button', { name: '查看巡检报告', exact: true }).first().click();
    const report = page.getByTestId('inspection-report');
    await expect(report).toBeVisible();
    const id = (await db(page)).tasks[0].stepRecords[1].photoIds[0];
    await corruptPhoto(page, id, 'replacement');
    const downloads: string[] = [];
    page.on('download', file => downloads.push(file.suggestedFilename()));
    await report.getByRole('button', { name: action }).click();
    await expect(report.getByRole('alert')).toContainText('第 2 步 · 照片 1');
    await expect(report.getByRole('button', { name: '导出 JSON' })).toBeDisabled();
    await expect(report.getByRole('button', { name: '打印报告' })).toBeDisabled();
    await expect(report.getByRole('button', { name: '保留原单并复检' })).toBeVisible();
    expect(downloads).toEqual([]);
  });
}

test('另一页签已登记异常，旧的正常结果不能覆盖或提交', async ({ page, context }) => {
  await open(page);
  await start(page);
  await photo(page);
  await current(page).getByRole('radio', { name: '正常', exact: true }).check();
  await expect.poll(async () => (await db(page)).tasks[0].stepRecords[1].draft.result).toBe('normal');
  const other = await context.newPage();
  await other.goto('/');
  await current(other).getByRole('radio', { name: '异常', exact: true }).check();
  await current(other).getByLabel('异常说明（必填）').fill('柜门破损');
  await expect.poll(async () => (await db(page)).tasks[0].stepRecords[1].draft.note).toBe('柜门破损');
  const saved = (await db(page)).tasks[0];
  await current(page).getByRole('button', { name: '完成本步', exact: true }).click();
  await expect(current(page).getByRole('alert')).toContainText('已过期');
  expect((await db(page)).tasks[0]).toEqual(saved);
  await page.reload();
  await expect(current(page).getByRole('radio', { name: '异常', exact: true })).toBeChecked();
  await expect(current(page).getByLabel('异常说明（必填）')).toHaveValue('柜门破损');
});

test('最终确认不能借用另一页签已勾选的草稿', async ({ page, context }) => {
  await open(page);
  await start(page);
  for (let i = 0; i < 3; i++) await completePhotoStep(page);
  await expect(current(page).getByRole('checkbox', { name: '我已核对以上记录' })).not.toBeChecked();
  const other = await context.newPage();
  await other.goto('/');
  await current(other).getByRole('checkbox', { name: '我已核对以上记录' }).check();
  await expect.poll(async () => (await db(page)).tasks[0].stepRecords.at(-1)?.draft.confirmed).toBe(true);
  await current(page).getByRole('button', { name: '提交巡检记录' }).click();
  await expect(current(page).getByRole('alert')).toContainText('已过期');
  expect((await db(page)).tasks[0].status).toBe('running');
  await finish(other);
});

test('并发保存模板拒绝旧版本，保留另一页签修改的照片数和实际版本', async ({ page, context }) => {
  const other = await context.newPage();
  for (const tab of [page, other]) {
    await open(tab);
    await tab.getByRole('button', { name: '流程模板', exact: true }).click();
  }
  await other.getByLabel('第 2 步照片数量').fill('2');
  await other.getByRole('button', { name: '保存模板' }).click();
  await expect(other.locator('.success-message')).toContainText('v2');
  await page.getByLabel('模板名称').fill('机柜巡检改名');
  await page.getByRole('button', { name: '保存模板' }).click();
  await expect(page.getByRole('alert')).toContainText('已更新至 v2');
  await expect(page.locator('.success-message')).toHaveCount(0);
  await expect(page.getByLabel('模板名称')).toHaveValue('机柜巡检改名');
  await page.reload();
  await dispatch(page);
  const template = (await db(page)).tasks[0].templateSnapshot;
  expect(template.version).toBe(2);
  expect(template.steps[1].requirements.minPhotos).toBe(2);
});

test('终审时发现先前证据丢失，无需刷新即可复检', async ({ page }) => {
  await open(page);
  await start(page);
  for (let i = 0; i < 3; i++) await completePhotoStep(page);
  await current(page).getByRole('checkbox', { name: '我已核对以上记录' }).check();
  await expect.poll(async () => (await db(page)).tasks[0].stepRecords.at(-1)?.draft.confirmed).toBe(true);
  const [task] = (await db(page)).tasks;
  await removePhotoFromStorage(page, task.stepRecords[1].photoIds[0], false);
  await current(page).getByRole('button', { name: '提交巡检记录' }).click();
  await expect(current(page).getByRole('alert')).toContainText('第 2 步 · 照片 1');
  await current(page).getByRole('button', { name: '保留原单并复检' }).click();
  await expect(page.getByRole('dialog', { name: '确认复检' })).toContainText(task.templateSnapshot.steps[1].title);
  expect((await db(page)).tasks).toEqual([task]);
});
