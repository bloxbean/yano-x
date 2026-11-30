// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Exit, ManifestResponse } from '../lib/api';
import { toHex } from '../lib/hex';
import { accountId, PAYMENT_KEY } from '../lib/ids';
import { enterpriseAddress } from '../lib/ownership';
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
