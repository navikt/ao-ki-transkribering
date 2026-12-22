import { defineConfig, devices } from "@playwright/test";

// Run through scripts/e2e-kotlin.sh, which starts the API against a fake model API and sets API_URL.
const port = Number(process.env.WEB_PORT ?? 3100);

export default defineConfig({
  testDir: "./e2e",
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    baseURL: `http://localhost:${port}`,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
  webServer: {
    command: `npx next dev --port ${port}`,
    url: `http://localhost:${port}/isAlive`,
    reuseExistingServer: false,
    timeout: 120_000,
    env: { BACKEND_URL: process.env.API_URL ?? "http://localhost:18080" },
  },
});
