import clsx from 'clsx';
import { Download, ShieldCheck, ShieldX } from 'lucide-react';
import { useState } from 'react';
import type { ReceiptView } from '../lib/api';
import { explorerLink } from '../lib/display';
import { bundleFileName, checkReceipt, receiptBundle, rootText, type ReceiptCheck } from '../lib/receipts';
import { usePayments } from '../state';
import { Badge, Button } from '../ui';

/** Hands the browser a JSON file to save. */
export function downloadJson(name: string, data: unknown): void {
  const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

/**
 * "Verify receipt" and "Save proof" (ADR-059 D14): checks the receipt's outcome proof in this browser, for this
 * chain's receipt source and the intent id, under the root the answer names, and shows the outcome from the verified
 * ReceiptV1 body. The root is labelled as the node reports it: anchored (with the anchor transaction, which this
 * client does not read on L1) or "committed, not anchored". "Save proof" downloads the record and its proof as JSON,
 * public data only, which verifies later against its own anchor.
 */
export function ReceiptProof({ intentId, source, view, compact }: { intentId: string; source: string;
  view: ReceiptView; compact?: boolean }) {
  const { api, config } = usePayments();
  const [check, setCheck] = useState<ReceiptCheck | null>(null);
  const verified = check?.ok ? check : null;
  const template = config?.explorerTxUrl ?? '';
  const anchorTx = verified?.root.anchor?.transactionHash;
  return (
    <div className={clsx('flex flex-col gap-1.5', compact && 'gap-1')} aria-live="polite">
      <div className="flex flex-wrap items-center gap-2">
        <Button variant="ghost" className={compact ? 'px-2 py-0.5 text-[11px]' : 'px-2.5 py-1 text-xs'}
          onClick={() => setCheck(checkReceipt(intentId, source, view))} data-testid="receipt-verify"
          title="Check the receipt's outcome proof in this browser">
          <ShieldCheck size={compact ? 12 : 13} /> {check ? (compact ? 'Again' : 'Verify again') : compact ? 'Verify'
            : 'Verify receipt'}
        </Button>
        {verified && api && (
          <Button variant="ghost" className={compact ? 'px-2 py-0.5 text-[11px]' : 'px-2.5 py-1 text-xs'}
            data-testid="receipt-save" title="Download the receipt and its proof as JSON (public data only)"
            onClick={() => {
              const bundle = receiptBundle(api.chainId, source, view, verified);
              downloadJson(bundleFileName(bundle), bundle);
            }}>
            <Download size={compact ? 12 : 13} /> Save proof
          </Button>
        )}
        {check && (
          <Badge tone={check.ok ? (check.root.kind === 'anchored' ? 'accent' : 'amber') : 'rose'}
            data-testid="receipt-verdict" title={check.text}
            className={compact ? undefined : 'max-w-full whitespace-normal'}>
            {check.ok ? <ShieldCheck size={12} /> : <ShieldX size={12} />}
            {compact ? (check.ok ? (check.root.kind === 'anchored' ? 'Verified, anchored' : 'Verified, not anchored')
              : 'Not verified') : check.text}
          </Badge>
        )}
      </div>
      {verified && !compact && (
        <div className="space-y-1 text-[11px] text-faint" data-testid="receipt-root">
          <p data-testid="receipt-root-kind" data-kind={verified.root.kind}>
            {verified.root.kind === 'anchored' ? 'Anchored' : 'Committed, not anchored'}: {rootText(verified.root)}
          </p>
          {anchorTx && (explorerLink(template, anchorTx)
            ? <a className="text-accent underline-offset-2 hover:underline" href={explorerLink(template, anchorTx)!}
              target="_blank" rel="noreferrer" data-testid="receipt-anchor-link">Open the anchor transaction</a>
            : <span>Anchor transaction <span className="font-mono">{anchorTx}</span> (set explorerTxUrl to link it).</span>)}
          <p data-testid="receipt-body">Verified record: {verified.receipt.action}, {verified.receipt.outcome}
            {verified.receipt.reason ? ` (${verified.receipt.reason})` : ''}, amount {verified.receipt.amount.toString()}
            , decided at height {verified.receipt.height}; record {verified.position.height}/{verified.position.ordinal}.
          </p>
        </div>
      )}
    </div>
  );
}
