import type { AppState, InspectionSchedule, Task } from '../domain/types';
import { recheckPlan } from '../domain/reinspection';
import { Modal } from './Modal';

export function localDate() {
  const now = new Date();
  return [now.getFullYear(), String(now.getMonth() + 1).padStart(2, '0'), String(now.getDate()).padStart(2, '0')].join('-');
}

interface Props {
  task: Task;
  state: AppState;
  reason: string;
  busy: boolean;
  onClose: () => void;
  onConfirm: (task: Task, assigneeId: string, schedule?: InspectionSchedule) => void;
}

export function RecheckDialog({ task, state, reason, busy, onClose, onConfirm }: Props) {
  const template = task.templateSnapshot;
  const required = recheckPlan(state, task)?.steps ?? [];
  return <Modal title="确认复检" onClose={onClose}>
    <form onSubmit={event => {
      event.preventDefault();
      const fields = new FormData(event.currentTarget);
      const shift = fields.get('shift');
      const engineer = String(fields.get('engineer') ?? '').trim();
      const schedule = shift === '白班' || shift === '夜班' ? {
        date: String(fields.get('date')), time: String(fields.get('time')), shift,
        ...(engineer && { engineer }),
      } satisfies InspectionSchedule : undefined;
      onConfirm(task, String(fields.get('assignee')), schedule);
    }}>
      <div className="reset-explanation">
        <h3>{task.assetSnapshot.name} · {task.assetSnapshot.code}</h3>
        <p>{reason}</p>
        <p>原单只读保留，历史完成记录不变。请重新核对设备和填写结果。</p>
        <p>必须补拍的步骤为 {template.steps.filter(step => required.includes(step.id)).map(step => step.title).join('、')}。</p>
      </div>
      <div className="schedule-grid">
        <label className="field">复检执行人<select name="assignee" defaultValue="" required>
          <option disabled value="">请选择执行人</option>
          {state.assignees.map(person => <option key={person.id} value={person.id}>{person.name}</option>)}
        </select></label>
        {template.source && <>
          <label className="field">复检日期<input name="date" type="date" defaultValue={localDate()} required /></label>
          <label className="field">复检时段<select name="time" defaultValue="" required>
            <option disabled value="">请选择时段</option>
            {template.timeSlots?.map(time => <option key={time}>{time}</option>)}
          </select></label>
          <label className="field">复检班次<select name="shift" defaultValue="" required>
            <option disabled value="">请选择班次</option><option>白班</option><option>夜班</option>
          </select></label>
          {template.source.page === 1 && <label className="field">复检值班工程师<input name="engineer" placeholder="选填" /></label>}
        </>}
      </div>
      <div className="dialog-actions">
        <button type="button" onClick={onClose}>取消</button>
        <button className="primary" type="submit" disabled={busy || !required.length}>确认创建复检单</button>
      </div>
    </form>
  </Modal>;
}
