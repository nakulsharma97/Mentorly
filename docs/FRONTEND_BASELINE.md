# Frontend baseline

Captured before any change in this task, on `frontend/` with Node v24.16.0 / npm 11.13.0.
Everything installed from the committed `package-lock.json` (`npm ci`).

## Commands

| Command | Result |
|---|---|
| `npm ci` | 586 packages, ~2m, no lockfile change |
| `npm run lint` | **exit 0, 0 warnings** (script limit: `--max-warnings=10`) |
| `npm test` (`vitest run`) | **exit 0 — 45 test files, 388 tests, 0 failures**, 117.74 s |
| `npm run build` | **exit 0**, built in 3.94 s |

## Build output — main chunk and largest chunks

| Asset | Raw | gzip |
|---|---|---|
| `index-1lXKlfAx.js` (**main**) | 71.55 kB | 20.65 kB |
| `exceljs-B8GwaJ-0.js` | 929.91 kB | 256.48 kB |
| `pdf-B_ydQsUr.js` | 429.98 kB | 139.31 kB |
| `admin-BzIIFRmL.js` | 301.70 kB | 98.97 kB |
| `canvas-BdU7iB32.js` | 199.57 kB | 46.78 kB |
| `vendor-DQEoYPY9.js` | 181.78 kB | 57.19 kB |
| `index.es-Dg5JT0NZ.js` | 151.42 kB | 48.91 kB |
| `landing-DosolLaP.js` | 106.63 kB | 24.26 kB |
| `chat-BNyDI2SK.js` | 71.89 kB | 19.85 kB |

`index.html` is 5.92 kB (gzip 1.79 kB).

## Notes

- The three biggest chunks (`exceljs`, `pdf`, `canvas`) are lazily loaded by admin/export
  features and are not part of the initial payload; the main chunk stays at ~72 kB.
- No test failures, so any failure after this point is mine to fix.
- Playwright specs were **not** run for this baseline (they need a running app and backend);
  see the final report.
