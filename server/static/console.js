const $ = (id) => document.getElementById(id);
let token = sessionStorage.getItem('rocked-admin') || '';
let catalog;
let reportView;
let dispatchId;

// The same unresolved POST must retain its idempotency key. Only a confirmed
// response or a server-side terminal record retires that key.
function observeDispatch(task) {
  if (task.id === dispatchId && ['returned', 'completed'].includes(task.status)) dispatchId = undefined;
}
const states = { returned: '已退回 · 未归档', queued: '等待手机领取', received: '手机已领取', completed: '已完成归档', awaiting_photos: '等待照片 / 确认', complete: '已归档' };
const results = { normal: '正常', abnormal: '异常', shutdown: '停机', standby: '待机', not_applicable: '不涉及' };
const events = { 'task.returned': '已退单并保留原记录', 'task.dispatched': '任务已下发', 'task.received': '手机已领取任务', 'report.received': '报告已接收', 'report.finalized': '报告与照片已完整归档' };

function node(tag, text, className) {
  const element = document.createElement(tag);
  if (text !== undefined) element.textContent = text;
  if (className) element.className = className;
  return element;
}

async function api(path, options = {}) {
  const response = await fetch('/api/inspection' + path, { ...options, headers: { Authorization: `Bearer ${token}`, ...options.headers } });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    const error = new Error(typeof body.detail === 'string' ? body.detail : `请求失败（${response.status}）：${JSON.stringify(body.detail || '')}`);
    error.status = response.status;
    throw error;
  }
  return response;
}

function message(error) { $('notice').textContent = error?.message || error || ''; }
function time(value) { return new Date(value).toLocaleString('zh-CN'); }
function badge(state) { return node('span', states[state] || state, `badge ${['complete', 'completed'].includes(state) ? 'complete' : 'pending'}`); }
function options(select, entries) { select.replaceChildren(...entries.map(([value, label]) => new Option(label, value))); }

function selectTemplate() {
  const template = catalog.templates.find(t => t.id === $('template').value);
  const assets = catalog.assets.filter(a => !template.assetIds?.length || template.assetIds.includes(a.id));
  options($('asset'), assets.map(a => [a.id, `${a.name} · ${a.code}`]));
  const slots = template.timeSlots || [];
  options($('slot'), slots.map(v => [v, v]));
  $('slot').parentElement.hidden = $('slot').disabled = !slots.length;
  $('custom-slot').parentElement.hidden = $('custom-slot').disabled = !!slots.length;
  $('template-summary').textContent = `${template.steps.length} 个步骤 · 模板 v${template.version} · 终端 ${catalog.deviceId}`;
}

async function returnTask(task) {
  const payload = task.envelope.payload;
  const label = `${payload.asset.name} · ${payload.assignee.name} · ${task.id}`;
  const reason = window.prompt(`退回 ${label}，请填写原因（限 200 字）`);
  if (reason === null) return;
  if (!reason.trim() || reason.trim().length > 200) throw new Error('请填写 1 至 200 字的退单原因');
  if (!window.confirm(`确认退回 ${label}？已收到的记录及照片将保留，该单无法再归档。请通知现场停止操作并在手机上重新领取。`)) return;
  const response = await api(`/tasks/${encodeURIComponent(task.id)}/return`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ reason: reason.trim() }),
  });
  observeDispatch(await response.json());
  message('服务器已退单，现场手机重新领取后同步退单状态。');
  await refresh();
}

let refreshId = 0;
async function refresh() {
  const owner = ++refreshId;
  const [tasks, reports] = await Promise.all([api('/tasks').then(r => r.json()), api('/reports').then(r => r.json())]);
  if (owner !== refreshId) return;
  tasks.forEach(observeDispatch);
  $('tasks').replaceChildren(...tasks.map(task => {
    const row = node('tr');
    const payload = task.envelope.payload;
    const title = node('td', `${payload.template.name} / ${payload.asset.name}`);
    title.append(node('small', task.id));
    const state = node('td'); state.append(badge(task.status));
    if (task.status === 'returned') {
      state.append(node('small', `${time(task.returned_at)} · ${task.returned_by} · ${task.return_reason}`));
    } else if (task.status === 'queued' || task.status === 'received') {
      const button = node('button', '退回任务', 'secondary');
      button.onclick = () => returnTask(task).catch(message);
      state.append(button);
    }
    row.append(title, node('td', payload.assignee.name), state, node('td', time(task.created_at)));
    return row;
  }));
  $('reports').replaceChildren(...reports.map(report => {
    const row = node('tr');
    const title = node('td', `${report.template.name} / ${report.asset.name}`);
    title.append(node('small', report.task_id));
    const state = node('td'); state.append(badge(report.state));
    const action = node('td'); const button = node('button', '查看报告', 'secondary');
    button.onclick = () => showReport(report.task_id).catch(message); action.append(button);
    row.append(title, node('td', report.assignee.name), state, node('td', `${report.uploaded_photo_count} / ${report.photo_count}`), node('td', report.flagged_step_count), action);
    return row;
  }));
  for (const id of ['tasks', 'reports']) {
    if (!$(id).children.length) { const row = node('tr'); const cell = node('td', '暂无记录'); cell.colSpan = 6; row.append(cell); $(id).append(row); }
  }
  const view = reportView;
  if (view) {
    const row = reports.find(item => item.task_id === view.id);
    if (row && (!view.data || row.state !== view.data.state ||
      row.photo_count - row.uploaded_photo_count !== view.data.missingPhotoIds.length)) {
      await showReport(view.id, false);
    }
  }
  $('connection').textContent = `已连接 · 更新于 ${new Date().toLocaleTimeString('zh-CN')}`;
}

async function connect() {
  catalog = await api('/catalog').then(r => r.json());
  // Verify administrator scope before displaying the workspace.
  await refresh();
  sessionStorage.setItem('rocked-admin', token);
  options($('template'), catalog.templates.map(t => [t.id, t.name]));
  selectTemplate(); $('login').hidden = true; $('workspace').hidden = false;
  message('');
}

$('login-form').onsubmit = async (event) => {
  event.preventDefault(); token = $('token').value.trim();
  try { await connect(); $('token').value = ''; } catch (error) { message(error); }
};
$('logout').onclick = () => { token = ''; sessionStorage.removeItem('rocked-admin'); location.reload(); };
$('refresh').onclick = () => refresh().then(() => message('')).catch(message);
$('template').onchange = selectTemplate;
const local = new Date();
$('custom-slot').value = local.toTimeString().slice(0, 5);
$('date').value = `${local.getFullYear()}-${String(local.getMonth()+1).padStart(2,'0')}-${String(local.getDate()).padStart(2,'0')}`;
$('dispatch-form').onsubmit = async (event) => {
  event.preventDefault(); $('dispatch-submit').disabled = true;
  const name = $('assignee').value.trim();
  if (!name) { message('请填写执行人姓名'); $('dispatch-submit').disabled = false; return; }
  const body = { templateId: $('template').value, assetId: $('asset').value,
    assignee: { id: `worker-${Array.from(new TextEncoder().encode(name)).map(b => b.toString(16).padStart(2, '0')).join('').slice(0,100)}`, name },
    schedule: { date: $('date').value, timeSlot: $('slot').disabled ? $('custom-slot').value : $('slot').value,
      shift: $('shift').value }, deviceId: catalog.deviceId };
  try {
    if (dispatchId) {
      // A retry can precede the automatic refresh, or the old task may be off-page.
      try {
        observeDispatch(await api(`/tasks/${encodeURIComponent(dispatchId)}/status`, { cache: 'no-store' }).then(r => r.json()));
      } catch (error) {
        if (error.status !== 404) throw error;
      }
    }
    dispatchId ??= `task-${crypto.randomUUID()}`;
    body.taskId = dispatchId;
    await api('/tasks', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    dispatchId = undefined;
    message('任务已保存到服务器，等待手机领取。');
    await refresh();
  } catch (error) { message(error); } finally { $('dispatch-submit').disabled = false; }
};

// A view owns its fetch, image URLs and buttons. A closed or superseded
// request must never update the new view, including via a failed image fetch.
function closeReport() {
  reportView?.urls.forEach(url => URL.revokeObjectURL(url));
  reportView = undefined;
  $('report').hidden = true;
  $('export-report').disabled = $('print-report').disabled = true;
}

async function readReport(id) {
  const response = await api(`/reports/${encodeURIComponent(id)}`, { cache: 'no-store' });
  const data = await response.json();
  if (data.task_id !== id || data.report.taskId !== id) throw new Error('任务编号有变，请重新打开报告');
  return data;
}

async function showReport(id, scroll = true, snapshot = null) {
  closeReport();
  const view = { id, urls: [] };
  reportView = view;
  const data = snapshot ?? await readReport(id);
  if (view !== reportView) return;
  view.data = data;
  const report = data.report;
  const content = $('report-content'); content.replaceChildren(node('h2', report.template.name));
  content.append(node('p', `${report.asset.name}（${report.asset.code}） · ${report.assignee.name} · 模板 v${report.template.version}`));
  content.append(node('p', `任务 ${report.taskId} · ${states[data.state]} · ${report.completedStepCount}/${report.totalStepCount} 步 · 异常 / 特殊状态 ${report.flaggedStepCount} 项`));
  if (report.schedule) content.append(node('p', `${report.schedule.date} ${report.schedule.timeSlot} ${report.schedule.shift || ''}`));
  if (report.template.source) content.append(node('p', `来源：${report.template.source.file} · 第 ${report.template.source.page} 页 · ${report.template.source.section}`));
  $('report').hidden = false;
  let failedPhotos = 0;
  for (const item of report.steps) {
    const section = node('div', undefined, 'step');
    section.append(node('h3', item.step.title), node('p', item.step.instruction));
    const done = item.completion;
    section.append(node('p', `结果：${results[done.result] || '已确认'}${done.note ? ' · ' + done.note : ''}`));
    for (const field of item.step.fields || []) section.append(node('p', `${field.label}：${done.readings[field.id] || '—'} ${field.unit || ''}`));
    if (done.faultTime) section.append(node('p', `故障发现时间：${done.faultTime}`));
    const photos = node('div', undefined, 'photos'); section.append(photos); content.append(section);
    for (const photo of item.photos) {
      try {
        const response = await api(`/reports/${encodeURIComponent(id)}/photos/${encodeURIComponent(photo.photoId)}`);
        const blob = await response.blob();
        if (view !== reportView) return;
        const url = URL.createObjectURL(blob); view.urls.push(url);
        const img = node('img'); img.alt = `${item.step.title} · ${photo.photoId}`; img.src = url;
        await img.decode();
        if (view !== reportView) return;
        photos.append(img);
      } catch {
        if (view !== reportView) return;
        photos.append(node('p', `照片 ${photo.photoId} 暂不可用`));
        failedPhotos++;
      }
    }
  }
  if (view !== reportView) return;
  content.append(node('h3', '服务器接收记录'));
  for (const entry of data.events) {
    const label = events[entry.action] || (entry.action.startsWith('photo.stored:') ? '照片已保存' : '记录已更新');
    content.append(node('p', `${time(entry.occurred_at)} · ${label}`));
  }
  if (failedPhotos) content.append(node('p', `${failedPhotos} 张照片未加载，当前报告不可打印。`));
  $('export-report').disabled = false;
  $('print-report').disabled = failedPhotos > 0 || data.state !== 'complete';
  if (scroll) $('report').scrollIntoView({ behavior: 'smooth' });
}
$('close-report').onclick = closeReport;
$('print-report').onclick = () => window.print();

async function exportReport() {
  const view = reportView;
  if (!view?.data) return;
  const fresh = await readReport(view.id);
  if (reportView !== view) return;
  if (fresh.state !== view.data.state || fresh.events.length !== view.data.events.length) {
    await showReport(view.id, false, fresh);
    if (reportView?.data !== fresh) return;
  }
  const url = URL.createObjectURL(new Blob([JSON.stringify(fresh, null, 2)], { type: 'application/json' }));
  const link = node('a'); link.href = url; link.download = `${view.id}.json`; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
$('export-report').onclick = () => exportReport().catch(message);
setInterval(() => { if (token && !$('workspace').hidden) refresh().catch(error => { $('connection').textContent = '刷新失败'; message(error); }); }, 10000);
if (token) connect().catch(message);
