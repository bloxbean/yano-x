import { authorizeSession, revokeSession, sessionPay, type FlowContext } from '../src/flows';
import { formatUnits } from '../src/lib/amounts';
import { parsePayRequest, requestAsset } from '../src/lib/payrequest';
import type { StoredSession } from '../src/lib/session';

/** Browser-side example. Each billing period has a new invoice. No background key or scheduler on the merchant. */
export function subscribe(ctx: FlowContext, merchant: string, vaultId: string, perPayment: string,
                          total: string, minutes: string) {
  if (!/^[a-f0-9]{56}$/.test(merchant)) throw new Error('pick a single merchant account');
  return authorizeSession(ctx, { vaultId, perPayment, total, minutes, recipient: merchant, batches: false });
}

export async function renew(ctx: FlowContext, key: StoredSession, link: string) {
  const invoice = parsePayRequest(link, ctx.info.intentDomain.addressNetworkId);
  const now = Date.now();
  if (!invoice.checkout || !invoice.expires || invoice.expires <= now || invoice.chainId !== ctx.info.chainId
    || key.chainId !== ctx.info.chainId || key.accountId !== ctx.account.accountId || key.notAfterMs <= now) {
    throw new Error('wrong or expired subscription');
  }
  const { grants } = await ctx.api.sessions(key.accountId);
  const grant = grants.find(g => g.grantId === key.grantId);
  const vault = ctx.info.vaults.find(v => requestAsset(v.asset) === invoice.asset);
  const limit = grant?.limits.find(l => l.vaultId === vault?.vaultId);
  if (!grant || grant.notAfterMs <= now || grant.sessionKey !== key.publicKeyHex || !vault || !limit
    || grant.actions.length !== 1 || grant.actions[0] !== 'TRANSFER' || grant.limits.length !== 1
    || grant.recipients.length !== 1 || grant.recipients[0] !== invoice.to
    || invoice.amount > BigInt(limit.perPayment) || invoice.amount > BigInt(limit.remaining)) {
    throw new Error('missing, revoked or out-of-scope subscription');
  }
  return sessionPay(ctx, key, vault.vaultId, invoice.to, formatUnits(invoice.amount, vault.decimals), invoice);
}

export function unsubscribe(ctx: FlowContext, key: StoredSession) {
  return revokeSession(ctx, key.grantId);
}
