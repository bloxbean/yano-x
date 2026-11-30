/**
 * The exit builder's HTTP API (examples/exit-app/builder). The builder holds no keys and signs nothing; this page
 * treats every answer as untrusted for value and checks each transaction itself (txcheck.ts).
 */
import type { Manifest } from './deployment';
import type { ActionKind, BuildResponse } from './txcheck';

export class BuilderError extends Error {
  constructor(readonly code: string, message: string, readonly status: number) {
    super(message);
  }
}

export interface ManifestResponse extends Manifest {
  builderVersion?: string;
  l1?: { networkId?: number; tipSlot?: number; tipTimeMs?: number };
}

export interface Trigger {
  name: string;
  satisfied: boolean;
  /** When it can be satisfied, if it is not yet. */
  atMs: number | null;
  detail: string | null;
}

export interface StatusResponse {
  mode: 'NORMAL' | 'EXIT';
  frozenHeight?: number | string | null;
  frozenRoot?: string | null;
  frozenAtMs?: number | null;
  anchor?: { height?: number | string; root?: string; postedAtMs?: number } | null;
  exitModeTriggers?: unknown;
}

export type ExitState = 'READY' | 'NOT_YET' | 'BLOCKED';

export interface Action {
  kind: ActionKind;
  [field: string]: unknown;
}

export interface Exit {
  id: string;
  kind: ActionKind;
  vault?: { kind: 'DEDICATED' | 'OPEN_LANE' | 'CIP113'; index?: number; unit: string; vaultId: string } | null;
  amount?: { unit: string; quantity: string; lovelace?: string } | null;
  state: ExitState;
  readyAtMs?: number | null;
  reason?: string | null;
  signer?: string | null;
  action: Action;
}

export interface DiscoverResponse {
  mode: 'NORMAL' | 'EXIT';
  exits: Exit[];
}

export interface DiscoverRequest {
  addresses: string[];
  accountIds?: string[];
  snapshot?: unknown;
}

export interface BuildRequest {
  action: Action;
  wallet: { utxos: string[]; changeAddress: string };
  snapshot?: unknown;
}

/** exitModeTriggers as a list, from either a list or an object keyed by trigger name. */
export function triggersOf(status: StatusResponse): Trigger[] {
  const raw = status.exitModeTriggers;
  const entries: [string, unknown][] = Array.isArray(raw)
    ? raw.map((item, i) => [String((item as { name?: unknown; trigger?: unknown })?.name
      ?? (item as { trigger?: unknown })?.trigger ?? `trigger ${i + 1}`), item])
    : raw && typeof raw === 'object' ? Object.entries(raw as Record<string, unknown>) : [];
  return entries.map(([name, value]) => {
    const item = (value ?? {}) as Record<string, unknown>;
    const at = item.atMs ?? item.satisfiableAtMs ?? item.readyAtMs;
    return {
      name,
      satisfied: item.satisfied === true,
      atMs: typeof at === 'number' ? at : null,
      detail: typeof item.detail === 'string' ? item.detail : typeof item.reason === 'string' ? item.reason : null
    };
  });
}

export function createBuilder(baseUrl: string, fetcher: typeof fetch = (...args) => fetch(...args)) {
  async function call<T>(path: string, body?: unknown): Promise<T> {
    let response: Response;
    try {
      response = await fetcher(`${baseUrl}${path}`, body === undefined ? { cache: 'no-store' } : {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
      });
    } catch (error) {
      throw new BuilderError('UNREACHABLE', `The builder at ${baseUrl || 'this origin'} cannot be reached (${
        error instanceof Error ? error.message : error}).`, 0);
    }
    const text = await response.text();
    let json: unknown = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      json = null;
    }
    if (!response.ok) {
      const error = (json as { error?: { code?: string; message?: string } } | null)?.error;
      throw new BuilderError(error?.code ?? `HTTP_${response.status}`, error?.message ?? (text.slice(0, 300)
        || `HTTP ${response.status}`), response.status);
    }
    if (json === null) throw new BuilderError('BAD_RESPONSE', 'The builder returned no JSON.', response.status);
    return json as T;
  }
  return {
    baseUrl,
    manifest: () => call<ManifestResponse>('/api/manifest'),
    status: () => call<StatusResponse>('/api/status'),
    discover: (request: DiscoverRequest) => call<DiscoverResponse>('/api/discover', request),
    build: (request: BuildRequest) => call<BuildResponse>('/api/build', request),
    submit: (signedTxCborHex: string) => call<{ txId: string }>('/api/submit', { signedTxCborHex }),
    tx: (txId: string) => call<{ confirmed: boolean; slot?: number | null }>(`/api/tx/${encodeURIComponent(txId)}`)
  };
}

export type Builder = ReturnType<typeof createBuilder>;
