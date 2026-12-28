import { useSyncExternalStore } from 'react';
import { lastCommand, onCommandUpdate, type CommandResource } from '../api/versionCommands';

export function useVersionReceipt(resource: CommandResource) {
  return useSyncExternalStore(onCommandUpdate, () => lastCommand(resource));
}
