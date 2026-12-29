/* global document, window, console */
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import { chromium } from '@playwright/test';

// Test only against this deployment; all created records are explicitly labelled simulated.
const env = Object.fromEntries((await fs.readFile('deploy/.env', 'utf8')).trim().split('\n').map(line => line.split(/=(.*)/s).slice(0, 2)));
const browser = await chromium.launch();
const context = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 900 } });
const page = await context.newPage();
const errors = [];
page.on('pageerror', error => errors.push(error.message));
await fs.mkdir('artifacts/screenshots/server', { recursive: true });
try {
  await page.goto('https://127.0.0.1:8443');
  await page.getByLabel('管理员访问令牌').fill(env.ADMIN_TOKEN);
  await page.getByRole('button', { name: '连接', exact: true }).click();
  await page.locator('#workspace').waitFor({ state: 'visible' });
  for (const [width, height] of [[1366, 768], [1440, 900], [1920, 1080]]) {
    await page.setViewportSize({ width, height });
    await page.screenshot({ path: `artifacts/screenshots/server/${width}-console.png`, fullPage: true });
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
  }
  await page.getByLabel('巡检模板').selectOption('ahu');
  assert(await page.locator('#slot').isVisible());
  assert(await page.locator('#custom-slot').isDisabled());
  await page.getByLabel('巡检模板').selectOption('template-cabinet-inspection');
  assert(await page.locator('#slot').isDisabled());
  await page.locator('#custom-slot').fill('21:30');
  await page.getByLabel('班次').selectOption('夜班');
  await page.getByLabel('执行人').fill('管理台模拟联调（非真机记录）');
  await page.getByRole('button', { name: '下发到手机', exact: true }).click();
  await page.getByRole('status').filter({ hasText: '任务已保存到服务器' }).waitFor();
  const device = { Authorization: `Bearer ${env.DEVICE_TOKEN}` };
  const base = 'https://127.0.0.1:8443/api/inspection';
  const taskResponse = await context.request.get(`${base}/tasks/next`, { headers: device });
  assert.equal(taskResponse.status(), 200);
  const task = await taskResponse.json();
  assert.equal(task.payload.schedule.timeSlot, '21:30');
  assert.equal(task.payload.schedule.shift, '夜班');
  assert.equal(task.payload.assignee.name, '管理台模拟联调（非真机记录）');
  assert.equal((await context.request.post(`${base}/tasks/${task.taskId}/ack`, { headers: device })).status(), 200);
  const bytes = await fs.readFile('tests/fixtures/cabinet.png');
  const width = bytes.readUInt32BE(16), height = bytes.readUInt32BE(20);
  const sha = crypto.createHash('sha256').update(bytes).digest('hex');
  const { steps, ...snapshot } = task.payload;
  const report = { ...snapshot, schemaVersion: 1, taskId: task.taskId, generatedAt: new Date().toISOString(), status: 'completed',
    completedStepCount: steps.length, totalStepCount: steps.length, flaggedStepCount: 0,
    steps: steps.map((step, index) => {
      const photos = Array.from({ length: step.requirements.minPhotos }, (_, n) => ({ photoId: `ui-photo-${index}-${n}`, stepId: step.id,
        fileName: 'fixture.png', mimeType: 'image/png', width, height, sha256: sha, sizeBytes: bytes.length }));
      return { step, completion: { expectedStepId: step.id, revision: index + 1, confirmed: true, readings: {},
        ...(step.type === 'asset_check' ? { assetCode: snapshot.asset.code } : {}),
        ...(step.requirements.resultRequired ? { result: 'normal' } : {}), photoIds: photos.map(p => p.photoId) }, photos };
    }) };
  const received = await context.request.post(`${base}/reports`, { headers: { ...device, 'Idempotency-Key': task.taskId }, data: report });
  assert.equal(received.status(), 201, await received.text());
  for (const step of report.steps) for (const photo of step.photos) {
    assert.equal((await context.request.put(`${base}/reports/${task.taskId}/photos/${photo.photoId}`, { headers: { ...device, 'Content-Type': 'image/png' }, data: bytes })).status(), 200);
  }
  assert.equal((await context.request.post(`${base}/reports/${task.taskId}/finalize`, { headers: device })).status(), 200);
  await page.getByRole('button', { name: '刷新记录', exact: true }).click();
  const row = page.locator('#reports tr').filter({ hasText: task.taskId });
  await row.getByRole('button', { name: '查看报告' }).click();
  await page.waitForFunction(() => document.querySelectorAll('#report-content img').length === 3 && !document.querySelector('#print-report').disabled);
  assert.equal(await page.locator('#report-content img').count(), 3);
  const downloadPromise = page.waitForEvent('download');
  await page.getByRole('button', { name: '导出 JSON' }).click();
  const download = await downloadPromise;
  assert.equal(download.suggestedFilename(), `${task.taskId}.json`);
  await page.screenshot({ path: 'artifacts/screenshots/server/completed-report.png', fullPage: true });
  await page.reload();
  await page.locator('#workspace').waitFor({ state: 'visible' });
  assert.equal(await page.locator('#reports tr').filter({ hasText: task.taskId }).count(), 1);
  assert.equal(await page.locator('#tasks tr').filter({hasText: task.taskId}).getByRole('button', {name:'退回任务'}).count(), 0);
  const testAssignee = '模拟退单-' + crypto.randomUUID();
  await page.getByLabel('执行人').fill(testAssignee);
  await page.getByRole('button', { name: '下发到手机', exact: true }).click();
  const wrongTask = page.locator('#tasks tr').filter({hasText: testAssignee});
  const dialogs = [];
  page.on('dialog', async dialog => {
    dialogs.push(dialog.type());
    if (dialog.type() === 'prompt') await dialog.accept('选错设备');
    else await dialog.accept();
  });
  await wrongTask.getByRole('button', {name: '退回任务'}).click();
  await wrongTask.getByText('已退回 · 未归档').waitFor();
  assert.deepEqual(dialogs, ['prompt', 'confirm']);
  assert((await wrongTask.innerText()).includes('选错设备'));
  assert.equal((await context.request.get(`${base}/tasks/next`, {headers: device})).status(), 204);
  // Simulate a committed dispatch whose HTTP response never reaches the page.
  await page.locator('#template').selectOption('template-cabinet-inspection');
  await page.locator('#custom-slot').fill('21:30');
  await page.locator('#shift').selectOption('夜班');
  await page.locator('#assignee').fill('丢回执模拟-' + crypto.randomUUID());
  const dropDispatchResponse = async () => {
    let id;
    const intercept = async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      const result = await route.fetch();
      assert.equal(result.status(), 201);
      id = route.request().postDataJSON().taskId;
      await route.abort('failed');
    };
    await page.route('**/api/inspection/tasks', intercept);
    await page.locator('#dispatch-submit').click();
    await page.locator('#notice').filter({hasText: /Failed to fetch|NetworkError/}).waitFor();
    await page.unroute('**/api/inspection/tasks', intercept);
    assert(id);
    return id;
  };
  const lostId = await dropDispatchResponse();
  assert.equal((await context.request.post(`${base}/tasks/${lostId}/ack`, {headers: device})).status(), 200);
  assert.equal((await context.request.post(`${base}/tasks/${lostId}/return`, {
    headers: device, data: {reason: '选错终端'}
  })).status(), 200);
  await page.locator('#refresh').click();
  await page.locator('#tasks tr').filter({hasText: lostId}).filter({hasText: '已退回'}).waitFor();
  await page.locator('#assignee').fill('重派模拟-' + crypto.randomUUID());
  const retriedId = await dropDispatchResponse();
  assert.notEqual(retriedId, lostId);
  await page.locator('#dispatch-submit').click();
  await page.locator('#notice').filter({hasText: '任务已保存到服务器'}).waitFor();
  const next = await (await context.request.get(`${base}/tasks/next`, {headers: device})).json();
  assert.equal(next.taskId, retriedId);
  assert.equal((await context.request.post(`${base}/tasks/${next.taskId}/ack`, {headers: device})).status(), 200);

  // A returned partial report must change in the open view and its exported history.
  const partial = { ...report, taskId: next.taskId, assignee: next.payload.assignee, schedule: next.payload.schedule };
  const response = await context.request.post(`${base}/reports`, {
    headers: {...device, 'Idempotency-Key': next.taskId}, data: partial
  });
  assert.equal(response.status(), 201, await response.text());
  await page.locator('#refresh').click();
  await page.locator('#reports tr').filter({hasText: next.taskId}).getByRole('button', {name: '查看报告'}).click();
  await page.locator('#report-content').filter({hasText: '等待照片'}).waitFor();
  await page.locator('#tasks tr').filter({hasText: next.taskId}).getByRole('button', {name: '退回任务'}).click();
  await page.locator('#report-content').filter({hasText: '已退回 · 未归档'}).waitFor();
  const returnedDownload = page.waitForEvent('download');
  await page.locator('#export-report').click();
  const file = await returnedDownload;
  assert.equal(file.suggestedFilename(), `${next.taskId}.json`);
  const exported = JSON.parse(await fs.readFile(await file.path(), 'utf8'));
  assert.equal(exported.state, 'returned');
  assert(exported.events.some(event => event.action === 'task.returned'));
  assert(await page.locator('#print-report').isDisabled());
  assert.deepEqual(errors, []);
  console.log(JSON.stringify({ console: 'passed', taskId: task.taskId, photos: 3, viewports: 3, reload: 'passed', pageErrors: 0 }));
} finally { await browser.close(); }
