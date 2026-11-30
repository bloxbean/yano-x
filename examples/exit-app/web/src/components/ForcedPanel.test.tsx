// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Exit, ManifestResponse } from '../lib/api';
import { toHex } from '../lib/hex';
import { accountId, PAYMENT_KEY, STAKE_KEY } from '../lib/ids';
import { enterpriseAddress, smartWalletAddress } from '../lib/ownership';
import { manifest } from '../test/scenario';
import { ForcedPanel } from './ForcedPanel';

const KEY = 'ab'.repeat(28);
const DEPOSIT = 'da'.repeat(32);
const ADDRESS = toHex(enterpriseAddress(KEY, 0));

function releaseCard(requester: string, account = accountId(PAYMENT_KEY, KEY)): Exit {
  return { id: 'FORCED_RELEASE:ff#0', kind: 'FORCED_RELEASE', state: 'READY', signer: requester,
    amount: { unit: 'lovelace', quantity: '2000000', lovelace: '2000000' },
    action: { kind: 'FORCED_RELEASE', accountId: account, depositId: DEPOSIT, requesterKeyHash: requester } };
}

function panel(release: Exit, onAct = vi.fn()) {
  render(<ForcedPanel manifest={manifest() as unknown as ManifestResponse} networkId={0}
    keys={{ addresses: [ADDRESS], paymentKeys: [KEY], stakeKeys: [] }} extraAccountIds={[]} releases={[release]}
    burns={[]} now={Date.now()} onAct={onAct} />);
  return onAct;
}

afterEach(() => cleanup());

describe('the forced panel', () => {
  it('offers a discovered held deposit for a forced release, with the request the datum is checked against', () => {
    const onAct = panel(releaseCard(KEY));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(onAct).toHaveBeenCalledWith({
      action: { kind: 'FORCED_RELEASE', accountId: accountId(PAYMENT_KEY, KEY), depositId: DEPOSIT,
        requesterKeyHash: KEY },
      request: { accountId: accountId(PAYMENT_KEY, KEY), vaultId: DEPOSIT, amount: null, requesterKeyHash: KEY,
        recipient: ADDRESS },
      title: 'Forced deposit release'
    });
  });

  it('does not take a card whose requester or account is not the wallet\'s', () => {
    const onAct = panel(releaseCard('cd'.repeat(28)));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(screen.getByText(/not this wallet's/)).toBeTruthy();
    cleanup();
    const other = panel(releaseCard(KEY, 'ee'.repeat(28)));
    fireEvent.click(screen.getByTestId('exit-FORCED_RELEASE:ff#0').querySelector('[data-testid="exit-act"]')!);
    expect(screen.getByText(/account that is not this wallet's/)).toBeTruthy();
    expect(onAct).not.toHaveBeenCalled();
    expect(other).not.toHaveBeenCalled();
  });
});

describe('the forced request form binds the requester to the account (item 8)', () => {
  const OTHER = 'cd'.repeat(28);
  const STAKE = 'ef'.repeat(28);
  const PLB = 'f0'.repeat(28);
  const CIP113_VAULT = '9c'.repeat(32);
  const withCip113 = { ...manifest(), vaults: [...manifest().vaults, { kind: 'CIP113', vaultId: CIP113_VAULT,
    unit: 'ab'.repeat(28) + '01' }] } as unknown as ManifestResponse;

  function form(extraAccountIds: string[] = [], onAct = vi.fn(), accounts = [] as { accountId: string;
    credentialKind: string; reason?: string }[]) {
    render(<ForcedPanel manifest={withCip113} networkId={0} plbScriptHash={PLB} accounts={accounts}
      keys={{ addresses: [ADDRESS], paymentKeys: [KEY, OTHER], stakeKeys: [STAKE] }} extraAccountIds={extraAccountIds}
      burns={[]} now={Date.now()} onAct={onAct} />);
    return onAct;
  }

  const fill = (vault: string) => {
    fireEvent.change(screen.getByTestId('forced-vault'), { target: { value: vault } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '5' } });
  };

  it('requests with the key that owns the selected payment-key account, not the first key', () => {
    const onAct = form();
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: accountId(PAYMENT_KEY, OTHER) } });
    fill(DEPOSIT);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: accountId(PAYMENT_KEY, OTHER),
      requesterKeyHash: OTHER });
    expect(onAct.mock.calls[0][0].action).toMatchObject({ requesterKeyHash: OTHER });
  });

  it('disables a stake-key account with discovery\'s reason', () => {
    const onAct = form([], vi.fn(), [{ accountId: accountId(STAKE_KEY, STAKE), credentialKind: 'STAKE_KEY',
      reason: 'funded at the stake key, which a wallet cannot hold' }]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: accountId(STAKE_KEY, STAKE) } });
    expect(screen.getByTestId('forced-submit').hasAttribute('disabled')).toBe(true);
    expect(screen.getByTestId('forced').textContent).toMatch(/which a wallet cannot hold/);
    expect(onAct).not.toHaveBeenCalled();
  });

  it('asks which payment key requests for an entered (rotated) account', () => {
    const rotated = '77'.repeat(28);
    const onAct = form([rotated]);
    fireEvent.change(screen.getByTestId('forced-account'), { target: { value: rotated } });
    fireEvent.change(screen.getByTestId('forced-requester'), { target: { value: OTHER } });
    fill(DEPOSIT);
    fireEvent.click(screen.getByTestId('forced-submit'));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ accountId: rotated, requesterKeyHash: OTHER });
  });

  it('pays a CIP-113 withdrawal to the requester\'s smart wallet and hides "Pay to"', () => {
    const onAct = form();
    fill(CIP113_VAULT);
    expect(screen.queryByTestId('forced-recipient')).toBeNull();
    expect(screen.getByTestId('forced-smart-wallet')).toBeTruthy();
    fireEvent.click(screen.getByTestId('forced-submit'));
    const recipient = toHex(smartWalletAddress(PLB, KEY, 0));
    expect(onAct.mock.calls[0][0].request).toMatchObject({ recipient, requesterKeyHash: KEY, amount: 5n });
    expect(onAct.mock.calls[0][0].action).toMatchObject({ recipient });
  });
});
