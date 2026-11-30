import { useQuery, useQueryClient } from '@tanstack/react-query';
import { LogOut, Wallet } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { ActionSheet } from './components/ActionSheet';
import { DeploymentPanel, TrustPanel } from './components/DeploymentPanel';
import { ExitsPanel, HelpVaultPanel } from './components/Exits';
import { ForcedPanel, type WalletKeys } from './components/ForcedPanel';
import { SnapshotPanel, type LoadedSnapshot } from './components/SnapshotPanel';
import { WalletPicker } from './components/WalletPicker';
import { useNow } from './hooks';
import { paymentKeyHash } from './lib/address';
import { createBuilder, type Exit } from './lib/api';
import { loadConfig, normalizeBuilderUrl, saveBuilder, type AppConfig } from './lib/config';
import { deploymentOf } from './lib/deployment';
import type { FlowInput, FlowOptions } from './lib/flow';
import { fromHex, toHex } from './lib/hex';
import { KIND_LABELS } from './lib/kinds';
import { ownershipOf } from './lib/ownership';
import { connectWallet, installedWallets, readWalletView, type ConnectedWallet } from './lib/wallet';
import { Button, Card, ErrorBox, Field, inputClass, Logo, Skeleton } from './ui';

interface WalletState {
  wallet: ConnectedWallet;
  /** Addresses sent to discovery: used, change and reward (hex). */
  discoveryAddresses: string[];
  keys: WalletKeys;
}

function errorText(error: unknown): string | null {
  return error ? (error instanceof Error ? error.message : String(error)) : null;
}

export default function App({ initialConfig }: { initialConfig?: AppConfig }) {
  const [config, setConfig] = useState<AppConfig | null>(initialConfig ?? null);
  useEffect(() => {
    if (!config) void loadConfig(window.location).then(setConfig);
  }, [config]);
  if (!config) return <div className="mx-auto max-w-5xl p-4"><Skeleton className="h-24" /></div>;
  return <Main config={config} onBuilderUrl={(builderUrl) => setConfig({ ...config, builderUrl })} />;
}

function Main({ config, onBuilderUrl }: { config: AppConfig; onBuilderUrl: (url: string) => void }) {
  const builder = useMemo(() => createBuilder(config.builderUrl), [config.builderUrl]);
  const queryClient = useQueryClient();
  const now = useNow();
  const [state, setState] = useState<WalletState | null>(null);
  const [picking, setPicking] = useState(false);
  const [snapshot, setSnapshot] = useState<LoadedSnapshot | null>(null);
  const [accountIds, setAccountIds] = useState<string[]>([]);
  const [flow, setFlow] = useState<FlowInput | null>(null);

  const manifest = useQuery({ queryKey: ['manifest', config.builderUrl], queryFn: builder.manifest, staleTime: 60_000 });
  const status = useQuery({ queryKey: ['status', config.builderUrl], queryFn: builder.status, refetchInterval: 15_000 });
  const deployment = useMemo(() => {
    try {
      return manifest.data ? deploymentOf(manifest.data) : null;
    } catch {
      return null;
    }
  }, [manifest.data]);
  const discover = useQuery({
    queryKey: ['discover', config.builderUrl, state?.discoveryAddresses, accountIds, snapshot?.name, snapshot?.size],
    enabled: !!state && !!deployment,
    queryFn: () => builder.discover({ addresses: state!.discoveryAddresses,
      ...(accountIds.length ? { accountIds } : {}), ...(snapshot ? { snapshot: snapshot.data } : {}) }),
    refetchInterval: 60_000
  });

  const connect = async (descriptor: { key: string; name: string; icon: string }) => {
    if (!deployment) throw new Error('The deployment is not loaded yet.');
    const wallet = await connectWallet(descriptor, deployment.networkId);
    const view = await readWalletView(wallet.api);
    const ownership = ownershipOf(view, deployment.networkId, deployment.plbScriptHash);
    const change = view.changeAddress;
    const payable = [change, ...view.addresses.map(toHex)]
      .filter((hex, i, all) => all.indexOf(hex) === i && paymentKeyHash(fromHex(hex)) !== null);
    const changeKey = paymentKeyHash(fromHex(change));
    const paymentKeys = [...ownership.paymentKeys].sort((a, b) => (a === changeKey ? -1 : b === changeKey ? 1 : 0));
    setState({ wallet, discoveryAddresses: view.addressHex,
      keys: { addresses: payable, paymentKeys, stakeKeys: [...ownership.stakeKeys] } });
  };

  const options: FlowOptions | null = state && deployment && manifest.data ? {
    builder, wallet: state.wallet, deployment, manifest: manifest.data, snapshot: snapshot?.data ?? null,
    maxFeeLovelace: config.maxFeeLovelace
  } : null;
  const exits = discover.data?.exits;
  const mode = discover.data?.mode ?? status.data?.mode;

  return (
    <div className="mx-auto max-w-5xl space-y-4 px-4 py-5">
      <header className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <Logo size={34} />
          <div>
            <h1 className="text-xl font-semibold">Exit</h1>
            <p className="text-xs text-muted">Take your funds out with your own wallet, from Cardano and saved data.</p>
          </div>
        </div>
        {state ? (
          <div className="flex items-center gap-2 text-sm" data-testid="wallet-connected">
            <Wallet size={16} className="text-accent" /> {state.wallet.name}
            <Button variant="subtle" onClick={() => setState(null)} aria-label="Disconnect"><LogOut size={15} /></Button>
          </div>
        ) : (
          <Button onClick={() => setPicking(true)} disabled={!deployment} data-testid="connect-wallet">
            <Wallet size={15} /> Connect wallet</Button>
        )}
      </header>

      <BuilderSetting config={config} onChange={onBuilderUrl} />
      <TrustPanel />

      {manifest.error ? <ErrorBox data-testid="manifest-error">Cannot load the deployment from the builder:{' '}
        {errorText(manifest.error)}</ErrorBox>
        : manifest.data && !deployment ? <ErrorBox>The builder's manifest has no usable network id.</ErrorBox>
          : !manifest.data || !deployment ? <Skeleton className="h-40" />
            : (
              <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1fr)]">
                <div className="space-y-4">
                  <DeploymentPanel manifest={manifest.data} status={status.data} statusError={errorText(status.error)}
                    deployment={deployment} builderUrl={config.builderUrl} now={now} />
                  <SnapshotPanel snapshot={snapshot} onSnapshot={setSnapshot} accountIds={accountIds}
                    onAccountIds={setAccountIds} />
                </div>
                <div className="space-y-4">
                  <ExitsPanel exits={exits} loading={discover.isLoading} error={errorText(discover.error)}
                    connected={!!state} now={now} onAct={(exit: Exit) => setFlow({ action: exit.action, exit,
                      title: `Exit: ${KIND_LABELS[exit.kind] ?? exit.kind}` })} />
                  <HelpVaultPanel exits={exits} status={status.data} connected={!!state} now={now}
                    onAct={(exit) => setFlow({ action: exit.action, exit, title: `Help the vault: ${KIND_LABELS[exit.kind] ?? exit.kind}` })} />
                  {mode !== 'EXIT' || (exits ?? []).some((e) => e.kind === 'FORCED_BURN') ? (
                    <ForcedPanel manifest={manifest.data} networkId={deployment.networkId} keys={state?.keys ?? null}
                      extraAccountIds={accountIds} now={now} onAct={setFlow}
                      releases={mode === 'EXIT' ? [] : (exits ?? []).filter((e) => e.kind === 'FORCED_RELEASE')}
                      burns={(exits ?? []).filter((e) => e.kind === 'FORCED_BURN')} />
                  ) : null}
                </div>
              </div>
            )}

      {picking && <WalletPicker wallets={installedWallets()} onConnect={connect} onClose={() => setPicking(false)} />}
      {flow && options && <ActionSheet input={flow} options={options} onClose={() => setFlow(null)}
        onDone={() => void queryClient.invalidateQueries({ queryKey: ['discover'] })} />}
      <footer className="pb-6 text-center text-[11px] text-faint">No analytics. Nothing leaves this page except calls to
        the builder and your wallet.</footer>
    </div>
  );
}

function BuilderSetting({ config, onChange }: { config: AppConfig; onChange: (url: string) => void }) {
  const [value, setValue] = useState(config.builderUrl);
  const [error, setError] = useState<string | null>(null);
  return (
    <Card className="p-3">
      <form className="flex flex-wrap items-end gap-2" onSubmit={(event) => {
        event.preventDefault();
        try {
          const url = normalizeBuilderUrl(value);
          saveBuilder(url || null);
          setError(null);
          onChange(url);
        } catch (failure) {
          setError(errorText(failure));
        }
      }}>
        <Field label="Builder" className="min-w-0 flex-1" hint={`Any exit builder for this deployment; empty means this
          site. From: ${config.builderSource === 'url' ? '?builder=' : config.builderSource === 'saved'
            ? 'your saved choice' : 'exit-app.json'}.`}>
          <input className={inputClass} value={value} placeholder="https://builder.example" data-testid="builder-url"
            onChange={(event) => setValue(event.target.value)} />
        </Field>
        <Button type="submit" variant="ghost" data-testid="builder-apply">Use</Button>
      </form>
      {error && <div className="mt-2"><ErrorBox>{error}</ErrorBox></div>}
    </Card>
  );
}
