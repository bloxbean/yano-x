/**
 * Multi-signature collection (ADR-066 D2, D3). A signing request carries the exact body bytes and the signatures
 * collected so far; it travels between signers as a JSON file or a pasted text blob, so a 2-of-3 can be collected
 * across people and machines. It holds no secret: only the body (which goes on the ledger as it is) and CIP-8
 * signatures (which go on the ledger too). The reason text stays out unless the composer chooses to share it.
 *
 * Threshold tracking follows AssetControls.authorized: a role action counts when its role holder's threshold OR the
 * admin's is met; SetRole needs the admin; RotateAdmin needs the current admin's AND the new admin's.
 */
import type { AuthorityView, ControlsView } from './api';
import { checkSignature } from './cose';
import { fromHex } from './hex';
import {
  ACTION_ROLE, decodeBody, ROLE_KEYS, type Authority, type IssuerAction, type IssuerBody, type IssuerSignature
} from './issuer';

export const REQUEST_FORMAT = 'yano-x/issuer-signing-request';
export const REQUEST_VERSION = 1;
/** A pasted or loaded request larger than this is refused unread. */
export const MAX_REQUEST_CHARS = 256 * 1024;

export interface CollectedSignature extends IssuerSignature {
  /** Who added it, as typed or the wallet's name; display only. */
  label?: string;
  /** Whether this browser verified its Ed25519 signature (null: cannot verify Ed25519 here). */
  verified?: boolean | null;
}

export interface SigningRequest {
  format: typeof REQUEST_FORMAT;
  version: typeof REQUEST_VERSION;
  chainId: string;
  /** The chain's GatewayDomain id; the body names it too. */
  domainId: string;
  addressNetworkId: number;
  vaultId: string;
  commandId: string;
  notAfterMs: number;
  /** The exact IssuerBodyV1 bytes every signer signs. */
  bodyHex: string;
  /** Optional, shared only if the composer chose to: the reason text whose hash the body carries. */
  reasonText?: string;
  signatures: CollectedSignature[];
}

export function newRequest(chainId: string, addressNetworkId: number, bodyHex: string, reasonText?: string): SigningRequest {
  const body = decodeBody(fromHex(bodyHex));
  return { format: REQUEST_FORMAT, version: REQUEST_VERSION, chainId, domainId: body.domainId, addressNetworkId,
    vaultId: body.vaultId, commandId: body.commandId, notAfterMs: Number(body.notAfterMs), bodyHex,
    ...(reasonText ? { reasonText } : {}), signatures: [] };
}

export function bodyOf(request: SigningRequest): IssuerBody {
  return decodeBody(fromHex(request.bodyHex));
}

/** The request as text: what a file holds and what a signer pastes. */
export function exportRequest(request: SigningRequest, includeReason = true): string {
  const { reasonText, ...rest } = request;
  const signatures = rest.signatures.map(({ keyHash, coseSign1Hex, coseKeyHex, label }) =>
    ({ keyHash, coseSign1Hex, coseKeyHex, ...(label ? { label } : {}) }));
  return JSON.stringify({ ...rest, ...(includeReason && reasonText ? { reasonText } : {}), signatures }, null, 2);
}

export function requestFileName(request: SigningRequest): string {
  return `issuer-command-${request.commandId.slice(0, 12)}-${request.signatures.length}sig.json`;
}

function isHex(value: unknown, length?: number): value is string {
  return typeof value === 'string' && /^[0-9a-f]*$/.test(value) && value.length % 2 === 0
    && (length === undefined || value.length === 2 * length);
}

/**
 * Parses a request file or blob strictly: its shape, and that every field it states agrees with the body bytes
 * themselves (the body is what is signed; the other fields are only conveniences). Signatures are checked separately
 * ({@link verifySignatures}).
 */
export function parseRequest(text: string): SigningRequest {
  if (text.length > MAX_REQUEST_CHARS) throw new Error('the signing request is too large');
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch {
    throw new Error('not a signing request: the text is not JSON');
  }
  const value = raw as Partial<SigningRequest>;
  if (!value || typeof value !== 'object' || value.format !== REQUEST_FORMAT) {
    throw new Error(`not a signing request: the format is not ${REQUEST_FORMAT}`);
  }
  if (value.version !== REQUEST_VERSION) throw new Error(`unsupported signing request version ${String(value.version)}`);
  if (typeof value.chainId !== 'string' || !isHex(value.bodyHex) || !Number.isSafeInteger(value.addressNetworkId)
    || !Array.isArray(value.signatures)) {
    throw new Error('the signing request is malformed');
  }
  let body: IssuerBody;
  try {
    body = decodeBody(fromHex(value.bodyHex));
  } catch (error) {
    throw new Error(`the signing request's body does not decode: ${(error as Error).message}`);
  }
  if (value.domainId !== body.domainId || value.vaultId !== body.vaultId || value.commandId !== body.commandId
    || value.notAfterMs !== Number(body.notAfterMs)) {
    throw new Error('the signing request\'s fields disagree with its body bytes; refusing it');
  }
  const signatures: CollectedSignature[] = value.signatures.map((entry, i) => {
    const signature = entry as Partial<CollectedSignature>;
    if (!isHex(signature.keyHash, 28) || !isHex(signature.coseSign1Hex) || !isHex(signature.coseKeyHex)) {
      throw new Error(`signature ${i + 1} is malformed`);
    }
    return { keyHash: signature.keyHash, coseSign1Hex: signature.coseSign1Hex, coseKeyHex: signature.coseKeyHex,
      ...(typeof signature.label === 'string' ? { label: signature.label.slice(0, 64) } : {}) };
  });
  return { format: REQUEST_FORMAT, version: REQUEST_VERSION, chainId: value.chainId, domainId: body.domainId,
    addressNetworkId: value.addressNetworkId!, vaultId: body.vaultId, commandId: body.commandId,
    notAfterMs: Number(body.notAfterMs), bodyHex: value.bodyHex,
    ...(typeof value.reasonText === 'string' ? { reasonText: value.reasonText } : {}), signatures };
}

/** Checks each signature against the body and network; a signature whose stated key hash is not its key is refused. */
export async function verifySignature(request: SigningRequest, entry: IssuerSignature): Promise<CollectedSignature> {
  const check = await checkSignature(entry.coseSign1Hex, entry.coseKeyHex, fromHex(request.bodyHex),
    request.addressNetworkId);
  if (check.keyHash !== entry.keyHash) throw new Error('the signature\'s key is not the key hash it names');
  return { ...entry, verified: check.verified };
}

export interface MergeResult {
  request: SigningRequest;
  added: string[];
  duplicates: string[];
  rejected: { keyHash: string; reason: string }[];
}

/**
 * Adds the signatures of {@code incoming} (another signer's copy of the same request) to {@code current}. Refuses a
 * request over other body bytes; checks each new signature; keeps one signature per key.
 */
export async function mergeRequest(current: SigningRequest, incoming: SigningRequest): Promise<MergeResult> {
  if (incoming.bodyHex !== current.bodyHex || incoming.chainId !== current.chainId) {
    throw new Error('this request is for another command (its body bytes differ); open it instead of merging');
  }
  return addSignatures(current, incoming.signatures);
}

export async function addSignatures(current: SigningRequest, entries: CollectedSignature[]): Promise<MergeResult> {
  const signatures = [...current.signatures];
  const result: MergeResult = { request: current, added: [], duplicates: [], rejected: [] };
  for (const entry of entries) {
    if (signatures.some((known) => known.keyHash === entry.keyHash)) {
      result.duplicates.push(entry.keyHash);
      continue;
    }
    try {
      signatures.push({ ...await verifySignature(current, entry), ...(entry.label ? { label: entry.label } : {}) });
      result.added.push(entry.keyHash);
    } catch (error) {
      result.rejected.push({ keyHash: entry.keyHash, reason: (error as Error).message });
    }
  }
  result.request = { ...current, signatures };
  return result;
}

export function removeSignature(request: SigningRequest, keyHash: string): SigningRequest {
  return { ...request, signatures: request.signatures.filter((entry) => entry.keyHash !== keyHash) };
}

// ------------------------------------------------------------------ thresholds

export interface AuthorityProgress {
  label: string;
  authority: Authority;
  signed: string[];
  met: boolean;
}

/** One way to authorize the action: every authority in it must meet its threshold. */
export interface AuthorizationPath {
  label: string;
  authorities: AuthorityProgress[];
  met: boolean;
}

export interface Progress {
  paths: AuthorizationPath[];
  met: boolean;
  /** Every key that can count toward some path. */
  keys: string[];
  /** Collected signatures whose key counts for no path. */
  irrelevant: string[];
}

function asAuthority(view: AuthorityView | Authority): Authority {
  return { threshold: view.threshold, keys: [...view.keys] };
}

function progressOf(label: string, value: Authority, signers: string[]): AuthorityProgress {
  const signed = value.keys.filter((key) => signers.includes(key));
  return { label, authority: value, signed, met: signed.length >= value.threshold };
}

/** The authorization paths of an action against the vault's current controls. */
export function authorizationPaths(action: IssuerAction, controls: Pick<ControlsView, 'admin' | 'roles'>):
  { label: string; authorities: { label: string; authority: Authority }[] }[] {
  const admin = { label: `Issuer admin (${controls.admin.mOfN})`, authority: asAuthority(controls.admin) };
  if (action.type === 'ROTATE_ADMIN') {
    const next = action.newAdmin;
    return [{ label: 'Current admin and new admin', authorities: [admin,
      { label: `New admin (${next.threshold}-of-${next.keys.length})`, authority: next }] }];
  }
  const role = ACTION_ROLE[action.type];
  const paths = [];
  const holder = role ? controls.roles[ROLE_KEYS[role]]?.holder : null;
  if (role && holder) {
    paths.push({ label: `${role.toLowerCase().replace('_', ' ')} role holder`,
      authorities: [{ label: `Role holder (${holder.mOfN})`, authority: asAuthority(holder) }] });
  }
  paths.push({ label: 'Issuer admin', authorities: [admin] });
  return paths;
}

/** Which keys have signed, and whether some path meets every threshold it needs. */
export function thresholdProgress(action: IssuerAction, controls: Pick<ControlsView, 'admin' | 'roles'>,
                                  signers: string[]): Progress {
  const paths = authorizationPaths(action, controls).map((path) => {
    const authorities = path.authorities.map((entry) => progressOf(entry.label, entry.authority, signers));
    return { label: path.label, authorities, met: authorities.every((entry) => entry.met) };
  });
  const keys = [...new Set(paths.flatMap((path) => path.authorities.flatMap((entry) => entry.authority.keys)))];
  return { paths, met: paths.some((path) => path.met), keys, irrelevant: signers.filter((key) => !keys.includes(key)) };
}

/** The signatures to submit: only keys that count (extra valid signatures are harmless but cost bytes). */
export function signaturesToSubmit(request: SigningRequest, progress: Progress): IssuerSignature[] {
  return request.signatures.filter((entry) => progress.keys.includes(entry.keyHash))
    .map(({ keyHash, coseSign1Hex, coseKeyHex }) => ({ keyHash, coseSign1Hex, coseKeyHex }));
}
