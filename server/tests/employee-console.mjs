/* global console, document, window */
// Synthetic end-to-end test. Only run with a disposable database and an explicit test CA.
import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { consoleTest } from './console-test.mjs';

const { base, admin, folder, browser } = await consoleTest();
const api = '/api/inspection';
const mount = 'g-' + randomBytes(5).toString('hex');
const user = 'E' + randomBytes(3).toString('hex');
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  page.setDefaultTimeout(9000);
  const byId = id => page.locator('#' + id);
  const button = name => page.getByRole('button', { name, exact: true });
  await page.goto(base);
  await byId('token').fill(admin);
  await button('连接').click();
  await byId('workspace').waitFor();
  await button('员工与终端').click();
  for (const [kind, id, name] of [['employees',user,'模拟员工甲'], ['terminals',mount,'巡检测试眼镜']]) {
    const form = byId(kind + '-form');
    await form.locator('[name=id]').fill(id);
    await form.locator('[name=name]').fill(name);
    await form.locator('button').click();
    await byId(kind).getByText(id, { exact: true }).waitFor();
  }
  const signIn = async () => {
    await byId('pair-device').selectOption(mount);
    await byId('pair-employee').selectOption(user);
    await button('签发登录码').click();
    await byId('pair-result').waitFor();
    const code = await byId('pair-code').textContent();
    const reply = await page.request.post(base + api + '/sessions', { data: { deviceId: mount, code } });
    assert.equal(reply.status(), 200);
    await button('隐藏').click();
    return { Authorization: 'Bearer ' + (await reply.json()).token };
  };
  const headers = await signIn();
  await button('任务与报告').click();
  await byId('template').selectOption('template-cabinet-inspection');
  await byId('target-device').selectOption(mount);
  await byId('task-employee').selectOption(user);
  await byId('custom-slot').fill('20:30');
  await byId('shift').selectOption('夜班');
  await byId('dispatch-submit').click();
  const row = byId('tasks').locator('tr').filter({hasText: mount}).first();
  await row.waitFor();
  const task = await (await page.request.get(base + api + '/tasks/next', { headers })).json();
  assert.equal(task.payload.assignee.id, user);
  const prefix = base + api + '/tasks/' + task.taskId;
  const request = (suffix, data) => page.request.post(prefix + suffix, { headers, data });
  assert.equal((await request('/ack')).status(), 200);
  assert.equal((await request('/progress',{completedSteps: 1, lastStepId: task.payload.steps[0].id})).status(), 200);
  await button('刷新记录').click();
  await row.getByText('已报进度 1 / 5').waitFor();
  if (folder) {
    for (const width of [1366, 1440, 1920, 390]) {
      await page.setViewportSize({width, height:width === 1366 ? 768 : 900});
      assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
      await page.screenshot({ path: folder + '/console-' + width + '.png' });
    }
    await page.setViewportSize({width:1440,height:900});
  }
  assert.equal((await request('/return-request', { reason:'轮班调整' })).status(), 200);
  await button('刷新记录').click();
  page.on('dialog', d => d.type() === 'prompt' ? d.accept('演练审批') : d.accept());
  await row.getByText('驳回申请').click();
  await row.getByText(/已驳回/).waitFor();
  assert.equal((await request('/return-request', {reason:'本班已结束'})).status(), 200);
  await button('刷新记录').click();
  await row.getByText('批准退单').click();
  await row.getByText('已退回 · 未归档').waitFor();
  assert.equal((await page.request.get(prefix + '/status', {headers})).status(),200);
  await button('员工与终端').click();
  await byId('terminals').getByText(user, {exact:false}).first().waitFor();
  if (folder) await page.screenshot({path:folder+'/roster.png'});
  const device = byId('terminals').locator('tr').filter({hasText: mount});
  await device.getByText('停用', {exact:true}).click();
  await device.getByText('已停用').waitFor();
  assert.equal((await page.request.get(prefix + '/status', {headers})).status(),401);
  await button('操作记录').click();
  await byId('audit-body').getByText('管理员已退单').first().waitFor();
  assert.deepEqual(errors, []);
  console.log('PASS: enrollment, code, named dispatch, status, reject/approve, revoke, audit');
} finally { await browser.close(); }
