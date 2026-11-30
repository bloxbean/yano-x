import { describe, expect, it } from 'vitest';
import { resolveConfig } from './config';

describe('configuration', () => {
  const PIN = 'AB'.repeat(32);

  it('takes the builder from the file, then a saved choice, then ?builder= when the site pins the manifest', () => {
    expect(resolveConfig({ builderUrl: 'https://b.example/' }, '', null)).toMatchObject({ builderUrl: 'https://b.example',
      builderSource: 'file', manifestPin: null });
    expect(resolveConfig({}, '', 'http://localhost:8787').builderSource).toBe('saved');
    expect(resolveConfig({ manifestPin: PIN }, '?builder=https://other.example', 'http://x.example'))
      .toMatchObject({ builderUrl: 'https://other.example', builderSource: 'url', manifestPin: PIN.toLowerCase() });
  });

  it('ignores ?builder= when the site pins no manifest, and remembers it was asked for', () => {
    const config = resolveConfig({ builderUrl: 'https://b.example' }, '?builder=https://evil.example', null);
    expect(config).toMatchObject({ builderUrl: 'https://b.example', builderSource: 'file',
      ignoredBuilderUrl: 'https://evil.example' });
    // A saved or typed override is still used (the page shows a warning for it).
    expect(resolveConfig({}, '?builder=https://evil.example', 'https://mine.example')).toMatchObject({
      builderUrl: 'https://mine.example', builderSource: 'saved', ignoredBuilderUrl: 'https://evil.example' });
  });

  it('defaults the fee cap to 10 ADA and never lets the file raise it above 25 ADA', () => {
    expect(resolveConfig({}, '', null).maxFeeLovelace).toBe(10_000_000n);
    expect(resolveConfig({ maxFeeLovelace: '3000000' }, '', null).maxFeeLovelace).toBe(3_000_000n);
    expect(resolveConfig({ maxFeeLovelace: 90_000_000 }, '', null).maxFeeLovelace).toBe(25_000_000n);
  });

  it('refuses a builder URL that is not http(s)', () => {
    expect(() => resolveConfig({ manifestPin: PIN }, '?builder=javascript:alert(1)', null)).toThrow(/http/);
    expect(() => resolveConfig({}, '', 'javascript:alert(1)')).toThrow(/http/);
  });
});
