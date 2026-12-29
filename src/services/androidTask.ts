import { isCabinet, validateTemplate } from '../domain/commands';
import type { Task } from '../domain/types';

/**
 * JSON shape consumed by the Android phone app's task.dispatch importer.
 * Keep this mapper independent from the browser report format: a report is
 * historical evidence, while this envelope is an actionable task command.
 */
export interface AndroidTaskDispatchEnvelope {
  type: 'task.dispatch';
  version: 1 | 2;
  messageId: string;
  commandId: string;
  taskId: string;
  sentAt: string;
  payload: {
    recheckOf?: string;
    requiredPhotoStepIds?: string[];
    template: {
      id: string;
      name: string;
      version: number;
      category?: string;
      description?: string;
      source?: { file: string; page: number; section: string };
      assetIds?: string[];
      timeSlots?: string[];
    };
    asset: { id: string; code: string; name: string; location: string };
    assignee: { id: string; name: string };
    steps: Array<{
      id: string;
      type: string;
      title: string;
      instruction: string;
      requirements: {
        minPhotos: number;
        resultRequired: boolean;
        abnormalNoteRequired: boolean;
        confirmationRequired: boolean;
      };
      fields?: Array<{
        id: string;
        label: string;
        kind: string;
        unit?: string;
        options?: string[];
        expected?: string;
        min?: number;
        max?: number;
        minExclusive?: boolean;
        maxExclusive?: boolean;
      }>;
    }>;
    schedule?: { date: string; timeSlot: string; shift?: string; engineer?: string };
  };
}

function messageId(task: Task, sentAt: string, explicit?: string): string {
  if (explicit?.trim()) return explicit;
  // The fallback keeps exports usable in older WebViews without crypto.randomUUID.
  return `web-${task.id}-${sentAt.replace(/[^0-9A-Za-z]/g, '')}`;
}

/** Convert the browser task snapshot into the shared Android task.dispatch protocol. */
export function toAndroidTaskDispatch(
  task: Task,
  options: { sentAt?: string; messageId?: string } = {},
): AndroidTaskDispatchEnvelope {
  if (task.status === 'needs_review') throw new Error('原单待复查，不能再派单');
  if (task.status === 'completed') throw new Error('已完成的历史任务不能再次派单，请下发新任务');
  if (task.reinspectionOf !== undefined || task.requiredPhotoStepIds !== undefined) {
    const required = task.requiredPhotoStepIds;
    const known = new Set(task.templateSnapshot.steps.map(step => step.id));
    if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(task.reinspectionOf ?? '') || task.reinspectionOf === task.id || !required?.length ||
        new Set(required).size !== required.length || required.some(id => !known.has(id))) {
      throw new Error('复检原单或补拍步骤无效，请核对原始记录');
    }
  }
  const sentAt = options.sentAt ?? new Date().toISOString();
  const template = task.templateSnapshot;
  const errors = validateTemplate(template);
  if (errors.length) throw new Error(errors.join('\n'));
  // A browser-only rehearsal may have no photo requirement. Android cabinets cannot.
  if (isCabinet(template) && template.steps.some(step => step.type === 'photo_check' && step.requirements.minPhotos < 1)) {
    throw new Error('Android 机柜检查项至少需要一张照片。此任务仅供浏览器演练，导出请先修改模板并重新派单。');
  }
  return {
    type: 'task.dispatch',
    // Earlier clients silently discard unknown payload fields. Reject that downgrade.
    version: task.reinspectionOf ? 2 : 1,
    messageId: messageId(task, sentAt, options.messageId),
    commandId: `cmd-dispatch-${task.id}`,
    taskId: task.id,
    sentAt,
    payload: {
      ...(task.reinspectionOf ? { recheckOf: task.reinspectionOf, requiredPhotoStepIds: task.requiredPhotoStepIds?.slice() } : {}),
      template: {
        id: template.id,
        name: template.name,
        version: template.version,
        ...(template.category ? { category: template.category } : {}),
        ...(template.description ? { description: template.description } : {}),
        ...(template.source ? { source: { ...template.source } } : {}),
        ...(template.assetIds ? { assetIds: [...template.assetIds] } : {}),
        ...(template.timeSlots ? { timeSlots: [...template.timeSlots] } : {}),
      },
      asset: { ...task.assetSnapshot },
      assignee: { ...task.assigneeSnapshot },
      steps: template.steps.map((step) => ({
        id: step.id,
        type: step.type,
        title: step.title,
        instruction: step.instruction,
        requirements: { ...step.requirements },
        ...(step.fields?.length ? {
          fields: step.fields.map((field) => ({
            id: field.id,
            label: field.label,
            kind: field.kind,
            ...(field.unit ? { unit: field.unit } : {}),
            ...(field.options ? { options: [...field.options] } : {}),
            ...(field.expected !== undefined ? { expected: field.expected } : {}),
            ...(field.min !== undefined ? { min: field.min } : {}),
            ...(field.max !== undefined ? { max: field.max } : {}),
            ...(field.minExclusive !== undefined ? { minExclusive: field.minExclusive } : {}),
            ...(field.maxExclusive !== undefined ? { maxExclusive: field.maxExclusive } : {}),
          })),
        } : {}),
      })),
      ...(task.schedule ? {
        schedule: {
          date: task.schedule.date,
          timeSlot: task.schedule.time,
          shift: task.schedule.shift,
          ...(template.source?.page === 1 && task.schedule.engineer?.trim() ? { engineer: task.schedule.engineer.trim() } : {}),
        },
      } : {}),
    },
  };
}

export function toAndroidTaskDispatchJson(
  task: Task,
  options: { sentAt?: string; messageId?: string } = {},
): string {
  return JSON.stringify(toAndroidTaskDispatch(task, options), null, 2);
}
