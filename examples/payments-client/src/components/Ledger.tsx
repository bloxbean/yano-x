import type { Info } from '../lib/api';
import { formatUnits } from '../lib/amounts';
import { assetIdText, factOf, laneState, listingBadge, listingText, short, vaultLabel, vaultStatus } from '../lib/display';
import { laneIdMismatch } from '../lib/lanes';
import { Badge, Facts, Mono } from '../ui';
import { ProofCheck } from './common';
import { ControlLabels, IssuerControls } from './Controls';

/** The chain this client is bound to: its intent domain and the vault registry, each vault with its proof. */
export function LedgerPanel({ info }: { info: Info }) {
  const domain = info.intentDomain;
  return (
    <div className="space-y-4" data-testid="chain-info">
      <Facts rows={[
        ['Chain id', info.chainId],
        ['Application', domain.applicationId],
        ['Genesis id', domain.genesisId],
        ['Network', `magic ${domain.networkMagic}, address network id ${domain.addressNetworkId}`],
        ['Committed height', String(info.committed.height)],
        ['State root', info.committed.stateRoot],
        ['Intent topic', info.intentTopic],
        ['Withdrawals', info.withdrawalsEnabled ? 'enabled' : 'disabled (no payout observer)'],
        ...(info.exitMode ? [['Exit mode', info.exitMode.frozen ? `frozen since height ${info.exitMode.height}`
          : 'not recorded'] as [string, string]] : []),
      ]} />
      {info.openVault && (
        <div className="space-y-2" data-testid="open-vault">
          <div className="text-sm font-semibold">Open vault</div>
          <Facts rows={[
            ['OpenVaultId', info.openVault.openVaultId],
            ['Address', info.openVault.address],
            ['Lanes', `${info.openVault.laneCount} of at most ${info.openVault.maxLanes} `
              + `(${info.openVault.genesisLanes.length} listed at genesis)`],
            ['Continuation floor', `${formatUnits(info.openVault.continuationFloor, 6)} ADA (a lane is funded once its `
              + 'top-ups reach it)'],
            ['Backend', info.openVault.backend],
            ['Shard bootstrap', info.openVault.gate.bootstrapped ? 'committed' : 'not yet'],
            ['Anchor gate', info.openVault.gate.anchored ? 'open' : 'not yet'],
          ]} />
          <ProofCheck fact={factOf(info.openVault.gate.proof, info.committed)} label="Verify gate" />
        </div>
      )}
      <div className="overflow-x-auto rounded-xl border border-line">
        <table className="w-full min-w-[520px] text-sm">
          <caption className="sr-only">Vault registry</caption>
          <thead className="bg-surface-2 text-left text-[11px] uppercase tracking-wider text-faint">
            <tr><th className="px-3 py-2">Asset</th><th className="px-3 py-2">Status</th><th className="px-3 py-2">Kind</th>
              <th className="px-3 py-2">Vault</th>
              <th className="px-3 py-2">Registry proof</th></tr>
          </thead>
          <tbody className="divide-y divide-line/70">
            {info.vaults.map((vault) => {
              const status = vaultStatus(vault.status);
              const lane = laneState(vault);
              const mismatch = laneIdMismatch(info.domainId, vault);
              return (
                <tr key={vault.vaultId} className="align-top" data-testid={`registry-${vault.vaultId}`}>
                  <td className="px-3 py-2">
                    <div className="font-medium">{vaultLabel(vault)} <span className="text-xs font-normal text-faint">{vault.decimals} dp</span></div>
                    <Mono className="block max-w-[220px] break-all text-[10px]">{assetIdText(vault)}</Mono>
                    {vault.trustLabels?.includes('ISSUER_CONTROLLED') && <Badge tone="cyan" className="mt-1">
                      Issuer-controlled</Badge>}
                    <ControlLabels labels={vault.controls?.trustLabels ?? vault.trustLabels} className="mt-1" />
                    {vault.controls && <div className="mt-1 max-w-[320px]"><IssuerControls controls={vault.controls}
                      compact /></div>}
                  </td>
                  <td className="px-3 py-2"><Badge tone={status.tone}>{status.label}</Badge></td>
                  <td className="px-3 py-2" data-testid="registry-kind">
                    <div className="flex flex-wrap gap-1">
                      <Badge tone={vault.kind === 'LANE' ? 'cyan' : 'default'} title={listingText(vault)}>
                        {vault.kind === 'LANE' ? 'Lane' : 'Dedicated'}</Badge>
                      {listingBadge(vault.listing) && <Badge>{listingBadge(vault.listing)}</Badge>}
                      {lane && <Badge tone={lane.tone} title={lane.title}>{lane.label}</Badge>}
                      {mismatch && <Badge tone="rose" title="The lane id is not laneId(domain, asset)">id mismatch</Badge>}
                    </div>
                  </td>
                  <td className="px-3 py-2">
                    <Mono className="block text-[11px]" title={vault.vaultId}>{short(vault.vaultId, 8)}</Mono>
                    <Mono className="block max-w-[220px] break-all text-[10px]">{vault.address}</Mono>
                  </td>
                  <td className="px-3 py-2"><ProofCheck fact={factOf(vault.proof, info.committed)} label="Verify" /></td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}
