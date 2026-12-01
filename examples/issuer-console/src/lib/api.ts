/**
 * The node routes the console uses: the payments domain API
 * (/api/v1/plugins/org.yanoproject.x.asset-payments/chains/{chain}/payments/...) for the controls views and the
 * issuer-command encoder and assembler (ADR-066 D9), and the host's ordinary SUBMIT route. The console talks to the
 * configured node only; the domain API is read-only and never submits.
 */
export const BUNDLE = 'org.yanoproject.x.asset-payments';

export interface Committed {
  height: number;
  stateRoot: string;
}

export interface ProofRef {
  keyHex: string;
  valueHex: string | null;
  height: number;
  proofPath: string;
}

export interface AssetView {
  policyId: string;
  assetName: string;
  unit: string;
  ada: boolean;
}

export interface AuthorityView {
  threshold: number;
  keys: string[];
  mOfN: string;
}

export interface RoleView {
  enabled: boolean;
  holder: AuthorityView | null;
  heldByAdmin: boolean;
}

export type RoleKey = 'freezer' | 'forcedTransfer' | 'pauser' | 'kycManager';

export interface IssuerFlagView {
  reasonHash: string;
  commandId: string;
  height: number;
}

export interface ControlsView {
  powers: string[];
  admin: AuthorityView;
  roles: Record<RoleKey, RoleView>;
  kycPolicy: { requireSender: boolean; requireReceiver: boolean; verifiers: string[] } | null;
  trustLabels: string[];
  issuerPaused: boolean;
  issuerPause: IssuerFlagView | null;
  issuerTopic: string;
  proof: ProofRef;
  pauseProof: ProofRef;
}

export interface VaultView {
  vaultId: string;
  asset: AssetView;
  ticker: string;
  decimals: number;
  status: string;
  trustLabels?: string[];
  transfersEnabled?: boolean;
  controls?: ControlsView;
}

export interface Info {
  chainId: string;
  committed: Committed;
  intentDomain: { networkMagic: number; addressNetworkId: number; chainId: string; genesisId: string;
    applicationId: string };
  /** The chain's GatewayDomain id: the first field of every issuer body. */
  domainId?: string;
  /** Issuer commands share the intents' TTL bound (ADR-066 D3). */
  maxIntentTtlMs: number;
  vaults: VaultView[];
  exitMode?: { frozen: boolean; height?: number };
}

export interface VaultControlsView {
  committed: Committed;
  vault: VaultView;
  declared: Omit<ControlsView, 'issuerPaused' | 'issuerPause' | 'issuerTopic' | 'proof' | 'pauseProof'> | null;
  controls: ControlsView | null;
}

export interface AssetControlStatus {
  vaultId: string;
  ticker: string;
  frozen: boolean;
  freeze: IssuerFlagView | null;
  issuerPaused: boolean;
  canSend: boolean;
  canReceive: boolean;
}

export interface AccountControlsView {
  accountId: string;
  committed: Committed;
  held: boolean;
  hold: { reasonHash: string; decisionSequence: number; height: number } | null;
  assets: AssetControlStatus[];
}

export interface AccountView {
  accountId: string;
  committed: Committed;
  registered: boolean;
  balances: { vaultId: string; available: string; decimals: number; ticker: string }[];
}

export interface AddressView {
  accountId: string;
  networkMatches: boolean;
}

export interface ForcedTransferView {
  sequence: number;
  vaultId: string;
  commandId: string;
  from: string;
  to: string;
  amount: string;
  reasonHash: string;
  height: number;
  proof: ProofRef;
}

export interface ForcedTransfersPage {
  committed: Committed;
  forcedTransfers: ForcedTransferView[];
  nextBefore: number;
  scanned: number;
}

export interface IssuerReceiptView {
  vaultId: string;
  commandId: string;
  committed: Committed;
  found: boolean;
  proof: ProofRef;
  receipt?: { action: number; outcome: 'ACCEPTED' | 'REJECTED'; reason: string; reasonText?: string | null;
    height: number };
}

export interface EncodedCommand {
  vaultId: string;
  commandId: string;
  action: Record<string, unknown>;
  bodyHex: string;
}

export interface AssembledCommand {
  topic: string;
  bodyHex: string;
  vaultId: string;
  commandId: string;
  signers: string[];
  notAfterMs: number;
}

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message);
  }
}

function pageUrl(): string {
  return globalThis.location?.href ?? 'http://localhost/';
}

/** Request headers; the API key goes only to the configured node's origin. */
export function requestHeaders(url: string, nodeOrigin: string, apiKey: string, json: boolean): Record<string, string> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (json) headers['Content-Type'] = 'application/json';
  if (apiKey && new URL(url, pageUrl()).origin === nodeOrigin) headers['X-API-Key'] = apiKey;
  return headers;
}

const HEX = /^[0-9a-f]+$/;

function hexPath(value: string, length: number): string {
  if (value.length !== 2 * length || !HEX.test(value)) throw new Error(`expected ${length} bytes of hex`);
  return value;
}

export class IssuerApi {
  private readonly nodeOrigin: string;

  constructor(readonly nodeUrl: string, readonly chainId: string, private readonly apiKey = '') {
    this.nodeOrigin = new URL(nodeUrl, pageUrl()).origin;
  }

  private get base(): string {
    return `${this.nodeUrl}/plugins/${BUNDLE}/chains/${encodeURIComponent(this.chainId)}/payments/`;
  }

  info = () => this.get<Info>('info');
  vaultControls = (vaultId: string) => this.get<VaultControlsView>(`vaults/${hexPath(vaultId, 32)}/controls`);
  accountControls = (accountId: string) =>
    this.get<AccountControlsView>(`accounts/${hexPath(accountId, 28)}/controls`);
  account = (accountId: string) => this.get<AccountView>(`accounts/${hexPath(accountId, 28)}`);
  address = (addressHex: string) => this.get<AddressView>(`addresses/${addressHex}`);
  forcedTransfers = (before = 0, limit = 64) => this.get<ForcedTransfersPage>(
    `forced-transfers?limit=${limit}${before > 0 ? `&before=${before}` : ''}`);
  issuerReceipt = (vaultId: string, commandId: string) =>
    this.get<IssuerReceiptView>(`issuer-receipts/${hexPath(vaultId, 32)}/${hexPath(commandId, 32)}`);
  refusalCodes = () => this.get<{ refusals: Record<string, string> }>('refusal-codes');
  /** The node's canonical body bytes for a JSON-described command (cross-checked against the local encoding). */
  encode = (request: { vaultId: string; commandId: string; notAfterMs: number; action: Record<string, unknown> }) =>
    this.post<EncodedCommand>('issuer-commands/encode', request);
  /** Assembles the message and pre-checks it as the ledger will (signatures, threshold, expiry, replay). */
  assemble = (request: { bodyHex: string; signatures: { coseSign1Hex: string; coseKeyHex: string }[] }) =>
    this.post<AssembledCommand>('issuer-commands/message', request);

  /** The host's ordinary SUBMIT route; the ledger authenticates the command again at block time. */
  async submit(topic: string, bodyHex: string): Promise<{ messageId?: string }> {
    const url = `${this.nodeUrl}/app-chain/chains/${encodeURIComponent(this.chainId)}/messages`;
    return this.json(await fetch(url, { method: 'POST', headers: this.headers(url, true),
      body: JSON.stringify({ topic, bodyHex }) }));
  }

  private async get<T>(path: string): Promise<T> {
    return this.json<T>(await fetch(this.base + path, { headers: this.headers(this.base + path, false) }));
  }

  private async post<T>(path: string, body: unknown): Promise<T> {
    return this.json<T>(await fetch(this.base + path, { method: 'POST', headers: this.headers(this.base + path, true),
      body: JSON.stringify(body) }));
  }

  private headers(url: string, json: boolean): Record<string, string> {
    return requestHeaders(url, this.nodeOrigin, this.apiKey, json);
  }

  private async json<T>(response: Response): Promise<T> {
    const text = await response.text();
    let body: Record<string, unknown> = {};
    try {
      body = text ? JSON.parse(text) : {};
    } catch {
      // A non-JSON body is reported as text below.
    }
    if (!response.ok) {
      const error = (typeof body.error === 'object' && body.error !== null ? body.error : body) as Record<string, unknown>;
      throw new ApiError(response.status, String(error.code ?? body.code ?? body.error ?? response.status),
        String(error.message ?? body.message ?? body.details ?? text ?? response.statusText));
    }
    return body as T;
  }
}

/** The first hosted chain whose payments/info answers, when no chain id is configured. */
export async function discoverChain(nodeUrl: string, apiKey: string): Promise<string> {
  const url = `${nodeUrl}/app-chain/chains`;
  const response = await fetch(url, { headers: requestHeaders(url, new URL(nodeUrl, pageUrl()).origin, apiKey, false) });
  if (!response.ok) throw new Error(`cannot list the node's app chains (${response.status})`);
  const chains = (await response.json()) as { chainId: string }[];
  for (const chain of chains) {
    try {
      await new IssuerApi(nodeUrl, chain.chainId, apiKey).info();
      return chain.chainId;
    } catch {
      // Not a payments chain.
    }
  }
  throw new Error('no asset-payments chain is hosted by this node');
}
