// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ISSUER_VECTORS } from '../test/issuerVectors';
import { RECEIPT_VECTORS as V } from '../test/receiptVectors';
import type { Info } from '../lib/api';
import { TrustPanel } from './Ledger';
import { ReceiptProof } from './ReceiptProof';

const payments = vi.hoisted(() => ({
  api: { chainId: 'payments-1' } as unknown, config: { explorerTxUrl: 'https://l1.example/tx/{tx}' } as unknown,
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value)) as T;

describe('Verify receipt and Save proof (ADR-059 D14)', () => {
  it('shows the verified record, labels the root anchored without claiming an L1 check, and saves the proof', () => {
    const entry = V.receipts[5];
    render(<ReceiptProof intentId={entry.intentId} source={V.source} view={entry.response} />);
    expect(screen.queryByTestId('receipt-save')).toBeNull();
    fireEvent.click(screen.getByTestId('receipt-verify'));
    expect(screen.getByTestId('receipt-verdict').textContent).toMatch(/Verified in this browser: rejected/);
    expect(screen.getByTestId('receipt-root-kind').getAttribute('data-kind')).toBe('anchored');
    expect(screen.getByTestId('receipt-root').textContent).toMatch(/does not read L1/);
    expect(screen.getByTestId('receipt-anchor-link').getAttribute('href')).toBe(`https://l1.example/tx/${V.anchorTx}`);
    expect(screen.getByTestId('receipt-body').textContent).toContain(entry.receipt.reason);
    const created: Blob[] = [];
    URL.createObjectURL = vi.fn((blob: Blob) => { created.push(blob); return 'blob:x'; });
    URL.revokeObjectURL = vi.fn();
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    fireEvent.click(screen.getByTestId('receipt-save'));
    expect(click).toHaveBeenCalled();
    expect(created[0].type).toBe('application/json');
  });

  it('labels a committed root "committed, not anchored"', () => {
    const entry = V.receipts[0];
    const view = clone(entry.response);
    view.root = { kind: 'committed', label: 'committed, not anchored', height: view.root!.height,
      stateRoot: view.root!.stateRoot };
    render(<ReceiptProof intentId={entry.intentId} source={V.source} view={view} />);
    fireEvent.click(screen.getByTestId('receipt-verify'));
    expect(screen.getByTestId('receipt-root-kind').textContent).toMatch(/^Committed, not anchored/);
  });

  it('refuses a proof of another source, and offers no save', () => {
    const entry = V.receipts[1];
    render(<ReceiptProof intentId={entry.intentId} source="payments" view={entry.response} />);
    fireEvent.click(screen.getByTestId('receipt-verify'));
    expect(screen.getByTestId('receipt-verdict').textContent).toMatch(/source/);
    expect(screen.queryByTestId('receipt-save')).toBeNull();
  });
});

describe('the trust label (D18)', () => {
  it('shows the data-availability mode, its meaning and the node\'s notices', () => {
    const info = clone(ISSUER_VECTORS.responses.info) as Info;
    info.trust = { label: 'FEDERATED_COSIGNED_WITH_ESCAPE_HATCH', dataAvailability: { mode: 'published',
      label: 'PUBLISHED', meaning: 'Exits work with every operator gone.', notices: ['local files only (demo)',
        'no independent store declared'], checkpointIntervalBlocks: 86_400, receiptsRetention: '365' } };
    render(<TrustPanel info={info} />);
    expect(screen.getByTestId('trust-label').textContent).toBe('FEDERATED_COSIGNED_WITH_ESCAPE_HATCH');
    expect(screen.getByTestId('trust-da').textContent).toMatch(/PUBLISHED/);
    expect(screen.getByTestId('trust-da-meaning').textContent).toMatch(/every operator gone/);
    expect(screen.getByTestId('trust-notices').textContent).toMatch(/local files only \(demo\)/);
  });

  it('renders the node\'s real info answer, and nothing without a label', () => {
    const info = clone(ISSUER_VECTORS.responses.info) as Info;
    const { unmount } = render(<TrustPanel info={info} />);
    expect(screen.getByTestId('trust-da').textContent).toMatch(/MEMBER_RETENTION/);
    unmount();
    delete info.trust;
    render(<TrustPanel info={info} />);
    expect(screen.queryByTestId('trust')).toBeNull();
  });
});
