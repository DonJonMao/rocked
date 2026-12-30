/** Admin-only controls. Never persist or echo a shift code in the audit log. */
export function setupRoster({ $, api, node, message, time, closeReport, refresh, events }) {
  let roster;
  let serial = 0;
  let expiry;
  let active = 'operations';
  function hideCode() {
    clearTimeout(expiry);
    $('pair-code').textContent = '';
    $('pair-result').hidden = true;
  }
  $('hide-code').onclick = hideCode;
  $('pair-form').onchange = hideCode;
  document.addEventListener('visibilitychange', () => { if (document.hidden) hideCode(); });

  function post(url, body) {
    return api(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  }

  function choices(id, list, empty) {
    const el = $(id);
    const prev = el.value;
    const entries = list.filter(item => item.enabled).map(item => new Option(`${item.name} · ${item.id}`, item.id));
    // Never silently reassign a disabled selection to the first available person.
    const legacyDefault = id === 'target-device' && !roster.managedOnly && el.options.length === 0;
    const value = legacyDefault ? roster.legacy : prev;
    const placeholder = entries.length ? (id.endsWith('employee') ? '请选择员工' : '请选择终端') : empty;
    if (entries.some(item => item.value === value) && entries.length === el.options.length - 1 &&
        entries.every((item, i) => item.value === el.options[i + 1].value && item.text === el.options[i + 1].text)) return;
    el.replaceChildren(new Option(placeholder, ''), ...entries);
    if (value && entries.some(item => item.value === value)) el.value = value;
    else if (prev && id.startsWith('pair-')) hideCode();
  }

  function target() {
    const personal = roster.managedOnly || $('target-device').value !== roster.legacy;
    $('legacy-name').hidden = $('assignee').disabled = personal;
    $('managed-name').hidden = $('task-employee').disabled = !personal;
    $('dispatch-submit').textContent = personal ? '下发到终端' : '下发到手机';
    $('dispatch-help').textContent = personal
      ? ($('target-device').value && $('task-employee').value
        ? '只有指定员工登录对应终端才能领取。每台终端同时执行一项任务。'
        : '请先在「员工与终端」登记员工和终端，并签发登录码。')
      : '兼容模式仅按手机分配任务。手机领取并连接眼镜后开始巡检。';
  }
  $('target-device').onchange = target;

  function currentEmployee() {
    return roster.employees.find(e => e.enabled && e.id === $('task-employee').value);
  }

  function draw(kind) {
    const rows = roster[kind].map(item => {
      const row = node('tr');
      const first = node('td', item.name);
      first.append(node('small', item.id));
      row.append(first);
      if (kind === 'terminals') {
        const emp = roster.employees.find(e => e.id === item.employee_id);
        const session = node('td', emp ? emp.name : '未登录');
        if (emp) session.append(node('small', `${emp.id} · 到期 ${time(item.expires_at)}`));
        row.append(session);
      }
      const status = node('td');
      status.append(node('span', item.enabled ? '已启用' : '已停用', item.enabled ? 'badge complete' : 'badge pending'));
      const action = node('td');
      const toggle = node('button', item.enabled ? '停用' : '启用', 'secondary');
      toggle.onclick = async () => {
        if (item.enabled && !window.confirm(`停用 ${item.name}（${item.id}）？现有登录码和在线会话将失效，任务与记录保留。`)) return;
        toggle.disabled = true;
        try {
          await post(`/access/${kind}/${encodeURIComponent(item.id)}/state`, { enabled: !item.enabled });
          hideCode();
          await load();
          message('状态已更新');
        } catch (error) { message(error); } finally { toggle.disabled = false; }
      };
      action.append(toggle);
      row.append(status, action);
      return row;
    });
    if (!rows.length) {
      const row = node('tr');
      const td = node('td', kind === 'terminals' ? '尚未登记终端' : '尚未登记员工');
      td.colSpan = 4;
      row.append(td);
      rows.push(row);
    }
    $(kind).replaceChildren(...rows);
  }

  async function load(legacy = roster?.legacy) {
    const id = ++serial;
    const data = await api('/access').then(r => r.json());
    if (id !== serial) return;
    roster = { ...data, legacy };
    const receivers = [...roster.terminals];
    if (!roster.managedOnly) receivers.unshift({ id: legacy, name: '兼容手机', enabled: true });
    choices('target-device', receivers, '请先登记终端');
    choices('pair-device', roster.terminals, '请先登记终端');
    choices('pair-employee', roster.employees, '请先登记员工');
    choices('task-employee', roster.employees, '请先登记员工');
    draw('employees');
    draw('terminals');
    target();
  }
  for (const kind of ['employees', 'terminals']) {
    const form = $(kind + '-form');
    form.onsubmit = async event => {
      event.preventDefault();
      const button = form.querySelector('button');
      const id = form.elements.namedItem('id').value.trim();
      const name = form.elements.namedItem('name').value.trim();
      if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(id) || !name) {
        message('编号以英文字母或数字开头，可含点号、下划线和短横线。名称不能为空。');
        return;
      }
      button.disabled = true;
      try {
        await post('/access/' + kind, { id, name });
        form.reset();
        hideCode();
        await load();
        $(kind === 'employees' ? 'pair-employee' : 'pair-device').value = id;
        message('已登记 ' + name);
      } catch (error) { message(error); } finally { button.disabled = false; }
    };
  }
  $('pair-form').onsubmit = async event => {
    event.preventDefault();
    const button = $('pair-form').querySelector('button');
    const employeeId = $('pair-employee').value;
    const deviceId = $('pair-device').value;
    button.disabled = true;
    hideCode();
    try {
      const pair = await post('/pairings', { employeeId, deviceId }).then(r => r.json());
      if (active !== 'roster' || document.hidden || employeeId !== $('pair-employee').value || deviceId !== $('pair-device').value) return;
      $('pair-summary').textContent = `工号 ${employeeId} · 终端 ${deviceId}`;
      $('pair-code').textContent = pair.code;
      $('pair-result').hidden = false;
      expiry = setTimeout(hideCode, pair.validSeconds * 1000);
      $('task-employee').value = employeeId;
      $('target-device').value = deviceId;
      target();
      message('');
    } catch (error) { message(error); } finally { button.disabled = false; }
  };

  async function log() {
    const list = await api('/audit').then(r => r.json());
    $('audit-body').replaceChildren(...list.map(entry => {
      const row = node('tr');
      const [code, value] = entry.action.split(':');
      const name = events[code] || code;
      row.append(node('td', time(entry.occurred_at)), node('td', entry.actor),
        node('td', value ? name + ' · ' + value : name), node('td', entry.task_id));
      return row;
    }));
  }
  const buttons = Array.from(document.querySelectorAll('[data-tab]'));
  for (const button of buttons) button.onclick = () => {
    active = button.dataset.tab;
    hideCode();
    closeReport();
    message('');
    for (const tab of buttons) {
      const selected = tab.dataset.tab === active;
      tab.setAttribute('aria-pressed', String(selected));
      $(tab.dataset.tab).hidden = !selected;
    }
    refresh().catch(message);
  };
  return { load, currentEmployee, update: () => active === 'audit' ? log() : load() };
}
