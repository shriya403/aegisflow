# Browser verification

Start the complete local stack with demo workspaces enabled and at least one worker online. Use a disposable database. Each browser scenario creates an isolated tenant and leaves its workflows, attempts and audit records available for inspection.

Run from `frontend/` after installing Node dependencies with `npm ci`.

```sh
npx playwright install chromium
npm run e2e
```

The runner uses the Chromium installation at `/usr/bin/chromium` when available. Set `PLAYWRIGHT_CHROMIUM_EXECUTABLE` to select a different binary. The default application origin is `http://127.0.0.1:3000`. Override it with `AEGIS_E2E_URL` for an alternate port or a local Vite server with its API proxy enabled.

Set `AEGIS_SCREENSHOTS=1` to refresh the reference images stored in `docs/screenshots/`. Screenshot capture uses an isolated browser context with reduced motion. Captured worker IDs, timestamps, task durations and queue depths come from the running stack.

```sh
AEGIS_SCREENSHOTS=1 npm run e2e
```

In PowerShell:

```powershell
$env:AEGIS_SCREENSHOTS = "1"
npm run e2e
Remove-Item Env:AEGIS_SCREENSHOTS
```

Playwright saves failure screenshots and traces in the ignored `test-results/` directory. A trace can contain test-session cookies. Keep traces private.
