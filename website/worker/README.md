# Sonata Anonymous Active User Counter (Cloudflare Worker + D1)

Minimal zero-PII backend for Sonata's GMS & FOSS active-user counter, hardened for 100% Cloudflare Free Tier operation with zero surprise billing risk.

## Live Deployment

- Base URL: `https://sonata-stats.trwinner9.workers.dev`
- D1 Database: `sonata-active-users` (`4c7c9c08-b072-4812-8d50-abe20c68bb0d`, `EEUR`)
- `POST https://sonata-stats.trwinner9.workers.dev/v1/heartbeat` — called at most once every 24h by Android GMS & FOSS when enabled (`512`-byte body cap, strict 64-hex SHA-256 `device_hash` validation, `PRIMARY KEY (device_hash)` upsert).
- `GET https://sonata-stats.trwinner9.workers.dev/v1/stats` — JSON telemetry consumed by `website/src/lib/stats.ts` (5-minute Cloudflare Edge Cache `caches.default`, `s-maxage=300` -> at most ~288 D1 reads/day regardless of traffic).
- `GET https://sonata-stats.trwinner9.workers.dev/v1/badge.json` — Shields.io endpoint JSON for the live auto-updating `README.md` Active Users badge (5-minute Edge Cache).

## Self-Hosting Setup & Deploy (2 minutes)

```bash
cd website/worker
npx wrangler d1 create sonata-active-users
# Paste the returned database_id into wrangler.toml
npx wrangler deploy
```

Each physical device is keyed by a one-way salted SHA-256 `device_hash` (`PRIMARY KEY`), so repeated pings or reinstalls never double-count a device.
