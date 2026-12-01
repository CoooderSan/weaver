import { useState } from 'react';
import { PlatformApiError } from './client';

// Memory only: do not persist prompts, inputs or configuration in browser storage.
// One unresolved command per form scope prevents a changed form creating a second identity.
const unresolved = new Map<string, { payload: string; key: string }>();

export function useFrozenCommand<T>(scope: string): {
  snapshot: T | undefined;
  execute: <R>(input: T, send: (input: T, key: string) => Promise<R>) => Promise<R>;
} {
  const [saved, setSaved] = useState(() => unresolved.get(scope));
  return {
    snapshot: saved ? JSON.parse(saved.payload) as T : undefined,
    execute: async (input, send) => {
      const command = unresolved.get(scope) ?? { payload: JSON.stringify(input), key: crypto.randomUUID() };
      unresolved.set(scope, command);
      setSaved(command);
      try {
        const result = await send(JSON.parse(command.payload) as T, command.key);
        unresolved.delete(scope);
        setSaved(undefined);
        return result;
      } catch (error) {
        // Only a definitive non-transient rejection permits editing/new identity.
        if (error instanceof PlatformApiError && error.status >= 400 && error.status < 500 && ![408, 429].includes(error.status)) {
          unresolved.delete(scope);
          setSaved(undefined);
        }
        throw error;
      }
    },
  };
}
