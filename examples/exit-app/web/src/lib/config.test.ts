import { describe, expect, it } from 'vitest';
import { resolveConfig } from './config';

describe('configuration', () => {
  it('takes the builder from the file, then a saved choice, then ?builder=', () => {
    expect(resolveConfig({ builderUrl: 'https://b.example/' }, '', null)).toMatchObject({ builderUrl: 'https://b.example',
      builderSource: 'file' });
    expect(resolveConfig({}, '', 'http://localhost:8790').builderSource).toBe('saved');
    expect(resolveConfig({}, '?builder=https://other.example', 'http://x.example').builderUrl)
      .toBe('https://other.example');
  });

  it('defaults the fee cap to 10 ADA and never lets the file raise it above 25 ADA', () => {
    expect(resolveConfig({}, '', null).maxFeeLovelace).toBe(10_000_000n);
    expect(resolveConfig({ maxFeeLovelace: '3000000' }, '', null).maxFeeLovelace).toBe(3_000_000n);
    expect(resolveConfig({ maxFeeLovelace: 90_000_000 }, '', null).maxFeeLovelace).toBe(25_000_000n);
  });

  it('refuses a builder URL that is not http(s)', () => {
    expect(() => resolveConfig({}, '?builder=javascript:alert(1)', null)).toThrow(/http/);
  });
});
