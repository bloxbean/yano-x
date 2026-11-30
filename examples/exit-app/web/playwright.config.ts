import { defineConfig, devices } from '@playwright/test';

// E2E against a mocked builder (route interception) and an injected fake CIP-30 wallet: no chain, no node.
const port = Number(process.env.EXIT_APP_PORT ?? 5189);

export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  expect: { timeout: 10_000 },
  workers: 1,
  reporter: [['list']],
  use: { baseURL: `http://localhost:${port}`, trace: 'retain-on-failure', ...devices['Desktop Chrome'] },
  webServer: {
    command: 'npx vite',
    port,
    reuseExistingServer: false,
    // The proxy target is never reached: every /api call is intercepted by the spec.
    env: { EXIT_APP_PORT: String(port), EXIT_BUILDER_URL: 'http://127.0.0.1:9' }
  }
});
