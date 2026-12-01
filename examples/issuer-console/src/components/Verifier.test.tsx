// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fromHex, toHex } from '../lib/hex';
import { encodeAttestationBody } from '../lib/kyc';
import { INFO } from '../test/fixtures';
import { signDataWith } from '../test/testWallet';
import { V } from '../test/vectors';
import { VerifierPage } from './Verifier';

const W3 = V.wallets[2];
const ACCOUNT = '11'.repeat(28);
const api = {
  chainId: 'c',
  kycVerifiers: vi.fn(async () => ({ verifiers: [{ verifier: W3.keyHash, knownSinceHeight: 1, trustedBy: ['v'] }],
    nextBefore: null })),
  account: vi.fn(async (id: string) => ({ accountId: id, committed: INFO.committed, registered: true, balances: [] })),
  accountKyc: vi.fn(async (id: string) => ({ accountId: id, committed: INFO.committed, assets: [{ vaultId: 'v',
    ticker: 'USDM', kycEnabled: true, requireSender: false, requireReceiver: true, verified: false,
    canSendByKyc: true, canReceiveByKyc: false, attestations: [{ verifier: W3.keyHash,
      proof: { keyHex: 'aa', valueHex: null, height: 7, proofPath: '' } }] }] })),
  encodeAttestation: vi.fn(async (request: { account: string; verifier: string; seq: string; issuedAtMs: string;
    expiresAtMs: string; claimsHash: string }) => ({ revocation: false, bodyHex: toHex(encodeAttestationBody({
    domainId: INFO.domainId!, account: request.account, verifier: request.verifier, seq: BigInt(request.seq),
    issuedAtMs: BigInt(request.issuedAtMs), expiresAtMs: BigInt(request.expiresAtMs), claimsHash: request.claimsHash
  })) })),
};
const state = vi.hoisted(() => ({ api: undefined as unknown, info: undefined as unknown, wallets: [] as unknown[],
  rescanWallets: () => {}, walletSdkError: null }));
vi.mock('../state', () => ({ useConsole: () => state }));

/** A CIP-30 wallet whose signData waits until the test releases it: a prompt left open. */
let release: () => void = () => {};
beforeEach(() => {
  state.api = api;
  state.info = INFO;
  state.wallets = [{ key: 'verifier', name: 'Verifier Wallet', icon: '' }];
  (window as unknown as { cardano: unknown }).cardano = { verifier: { name: 'Verifier Wallet', enable: async () => ({
    getNetworkId: async () => 0, getUsedAddresses: async () => [W3.address], getChangeAddress: async () => W3.address,
    getRewardAddresses: async () => [],
    signData: async (_address: string, payloadHex: string) => {
      await new Promise<void>((resolve) => { release = resolve; });
      return signDataWith(W3, fromHex(payloadHex));
    },
  }) } };
});
afterEach(cleanup);

describe('the verifier page (X1)', () => {
  it('discards a signature for a body that changed during the prompt, and keeps Encode disabled meanwhile', async () => {
    render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <VerifierPage /></QueryClientProvider>);
    fireEvent.click(screen.getByTestId('verifier-connect'));
    fireEvent.click(await screen.findByTestId('wallet-verifier'));
    await screen.findByTestId('verifier-key');
    fireEvent.change(screen.getByTestId('verifier-account'), { target: { value: ACCOUNT } });
    fireEvent.change(screen.getByTestId('verifier-notes'), { target: { value: 'checked' } });
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId('verifier-encode'));
    fireEvent.click(await screen.findByTestId('verifier-sign'));
    // The prompt is open: Encode is disabled.
    await waitFor(() => expect((screen.getByTestId('verifier-encode') as HTMLButtonElement).disabled).toBe(true));
    // A signed field changes while the wallet is still signing: the review is dropped.
    fireEvent.change(screen.getByTestId('verifier-notes'), { target: { value: 'checked again' } });
    await waitFor(() => expect(screen.queryByTestId('attestation-review')).toBeNull());
    release();
    await waitFor(() => expect(screen.getByTestId('verifier-error').textContent).toMatch(/changed while the wallet/));
    expect(screen.queryByTestId('verifier-submit')).toBeNull();
  });
});
