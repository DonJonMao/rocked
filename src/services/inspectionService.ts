import { preparePhoto } from './photoIntegrity';
import { applyCommand } from '../domain/commands';
import type { AppState, Command } from '../domain/types';
import { IndexedDbRepository, type StateRepository } from '../repositories/indexedDb';

/** One command queue per editor. Checking an export must never advance its editing baseline. */
export class InspectionService {
  private tail: Promise<void> = Promise.resolve();
  private displayed?: AppState;

  private readonly repository: StateRepository;

  constructor(repository: StateRepository = new IndexedDbRepository()) { this.repository = repository; }

  init(): Promise<AppState> {
    return this.queue(async () => this.displayed = await this.repository.load());
  }

  snapshot(): Promise<AppState> {
    return this.queue(() => this.repository.load());
  }

  execute(command: Command): Promise<AppState> {
    // Capture caller-owned objects so later editing cannot mutate an enqueued command.
    const captured: Command = command.type === 'addPhoto'
      ? { ...command, photo: { ...command.photo } }
      : structuredClone(command);
    return this.queue(async () => {
      if (captured.type === 'addPhoto') captured.photo = await preparePhoto(captured.photo);
      // A reinspection may rely on photos from a parent or another completed recheck.
      const verify = captured.type === 'reinspect' || captured.type === 'complete'
        ? { taskId: captured.taskId, includeRechecks: captured.type === 'reinspect' } : undefined;
      // Compare inside the transaction. Rapid local edits build on the previous successful
      // write, never a predicted counter that could be advanced by another connection.
      const data = await this.repository.mutate(
        state => applyCommand(state, captured, undefined, this.displayed), verify);
      this.displayed = data;
      return data;
    });
  }

  private queue(operation: () => Promise<AppState>): Promise<AppState> {
    const result = this.tail.then(operation);
    this.tail = result.then(() => undefined, () => undefined);
    return result;
  }
}

export const inspectionService = new InspectionService();
