/*
 * Sonata Anonymous Active User Counter — Cloudflare Worker + D1 (Free-Tier Hardened).
 *
 * Strictly deduplicates devices by one-way salted SHA-256 `device_hash` PRIMARY KEY so one
 * physical device is counted at most once across reinstalls, pings, or updates.
 *
 * Free-Tier safeguards:
 *   - 5-minute Cloudflare Edge Cache (`caches.default`, `s-maxage=300`) on GET /v1/stats
 *     and GET /v1/badge.json so unlimited README/website traffic uses at most ~288 D1 reads/day
 *     (0.006% of D1's 5,000,000 free daily row reads).
 *   - Schema DDL runs at most once per Worker isolate.
 *   - 512-byte body cap and strict 64-char hex SHA-256 validation reject junk before touching D1.
 *
 * Routes:
 *   POST /v1/heartbeat   -> { device_hash, platform, flavor, version }
 *   GET  /v1/stats       -> { total_users, active_30d, active_24h, by_flavor: { gms, foss }, updated_at }
 *   GET  /v1/badge.json  -> Shields.io endpoint JSON for live README badge
 */

export interface Env {
  DB: D1Database;
}

const HASH_RE = /^[0-9a-f]{64}$/;
const ALLOWED_PLATFORMS = new Set(["android", "linux", "macos", "windows"]);
const ALLOWED_FLAVORS = new Set(["gms", "foss", "desktop", "tui"]);
const DAY_MS = 24 * 60 * 60 * 1000;
const STATS_CACHE_TTL_SEC = 300;
const MAX_HEARTBEAT_BYTES = 512;

let schemaReady = false;

const CORS_HEADERS: Record<string, string> = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

function jsonResponse(body: unknown, status = 200, extraHeaders: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      ...CORS_HEADERS,
      ...extraHeaders,
    },
  });
}

async function ensureSchema(db: D1Database): Promise<void> {
  if (schemaReady) return;
  await db
    .prepare(
      `CREATE TABLE IF NOT EXISTS devices (
        device_hash TEXT PRIMARY KEY,
        first_seen_ms INTEGER NOT NULL,
        last_seen_ms INTEGER NOT NULL,
        platform TEXT NOT NULL,
        flavor TEXT NOT NULL,
        version TEXT NOT NULL
      )`
    )
    .run();
  await db
    .prepare(`CREATE INDEX IF NOT EXISTS idx_devices_last_seen ON devices(last_seen_ms)`)
    .run();
  schemaReady = true;
}

interface StatsSnapshot {
  total_users: number;
  active_30d: number;
  active_24h: number;
  by_flavor: { gms: number; foss: number };
  updated_at: string;
}

async function queryStats(db: D1Database): Promise<StatsSnapshot> {
  await ensureSchema(db);
  const now = Date.now();
  const since24h = now - DAY_MS;
  const since30d = now - 30 * DAY_MS;

  const row = await db
    .prepare(
      `SELECT
        COUNT(*) AS total_users,
        COALESCE(SUM(CASE WHEN last_seen_ms >= ?1 THEN 1 ELSE 0 END), 0) AS active_30d,
        COALESCE(SUM(CASE WHEN last_seen_ms >= ?2 THEN 1 ELSE 0 END), 0) AS active_24h,
        COALESCE(SUM(CASE WHEN flavor = 'gms' THEN 1 ELSE 0 END), 0) AS gms_users,
        COALESCE(SUM(CASE WHEN flavor = 'foss' THEN 1 ELSE 0 END), 0) AS foss_users
      FROM devices`
    )
    .bind(since30d, since24h)
    .first<{
      total_users: number;
      active_30d: number;
      active_24h: number;
      gms_users: number;
      foss_users: number;
    }>();

  return {
    total_users: row?.total_users ?? 0,
    active_30d: row?.active_30d ?? 0,
    active_24h: row?.active_24h ?? 0,
    by_flavor: {
      gms: row?.gms_users ?? 0,
      foss: row?.foss_users ?? 0,
    },
    updated_at: new Date(now).toISOString(),
  };
}

function formatCompactCount(count: number): string {
  if (count >= 1_000_000) return `${(count / 1_000_000).toFixed(1).replace(/\.0$/, "")}M`;
  if (count >= 10_000) return `${(count / 1_000).toFixed(1).replace(/\.0$/, "")}K`;
  return count.toLocaleString("en-US");
}

async function getCachedOrCompute(
  cacheKeyUrl: string,
  ctx: ExecutionContext,
  compute: () => Promise<Response>
): Promise<Response> {
  const cache = caches.default;
  const cacheReq = new Request(cacheKeyUrl, { method: "GET" });
  const cached = await cache.match(cacheReq);
  if (cached) return cached;

  const fresh = await compute();
  if (fresh.ok) {
    ctx.waitUntil(cache.put(cacheReq, fresh.clone()));
  }
  return fresh;
}

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);

    if (request.method === "GET" && url.pathname === "/") {
      return jsonResponse({ ok: true, service: "sonata-stats" }, 200, {
        "Cache-Control": "public, max-age=3600",
      });
    }

    if (request.method === "POST" && url.pathname === "/v1/heartbeat") {
      const contentLen = Number(request.headers.get("content-length") ?? "0");
      if (contentLen > MAX_HEARTBEAT_BYTES) {
        return jsonResponse({ error: "payload_too_large" }, 413);
      }

      const rawText = await request.text();
      if (rawText.length > MAX_HEARTBEAT_BYTES) {
        return jsonResponse({ error: "payload_too_large" }, 413);
      }

      let payload: Record<string, unknown>;
      try {
        payload = JSON.parse(rawText) as Record<string, unknown>;
      } catch {
        return jsonResponse({ error: "invalid_json" }, 400);
      }

      const deviceHash = typeof payload.device_hash === "string" ? payload.device_hash.trim().toLowerCase() : "";
      const platform = typeof payload.platform === "string" ? payload.platform.trim().toLowerCase() : "android";
      const flavor = typeof payload.flavor === "string" ? payload.flavor.trim().toLowerCase() : "foss";
      const version = typeof payload.version === "string" ? payload.version.trim().slice(0, 32) : "unknown";

      if (!HASH_RE.test(deviceHash)) {
        return jsonResponse({ error: "invalid_device_hash" }, 400);
      }
      if (!ALLOWED_PLATFORMS.has(platform) || !ALLOWED_FLAVORS.has(flavor)) {
        return jsonResponse({ error: "invalid_metadata" }, 400);
      }

      await ensureSchema(env.DB);
      const now = Date.now();
      await env.DB.prepare(
        `INSERT INTO devices (device_hash, first_seen_ms, last_seen_ms, platform, flavor, version)
         VALUES (?1, ?2, ?2, ?3, ?4, ?5)
         ON CONFLICT(device_hash) DO UPDATE SET
           last_seen_ms = excluded.last_seen_ms,
           platform = excluded.platform,
           flavor = excluded.flavor,
           version = excluded.version`
      )
        .bind(deviceHash, now, platform, flavor, version)
        .run();

      return jsonResponse({ ok: true }, 200);
    }

    if (request.method === "GET" && url.pathname === "/v1/stats") {
      const cacheUrl = `${url.origin}/v1/stats`;
      return getCachedOrCompute(cacheUrl, ctx, async () => {
        const stats = await queryStats(env.DB);
        return jsonResponse(stats, 200, {
          "Cache-Control": `public, max-age=${STATS_CACHE_TTL_SEC}, s-maxage=${STATS_CACHE_TTL_SEC}`,
        });
      });
    }

    if (request.method === "GET" && url.pathname === "/v1/badge.json") {
      const cacheUrl = `${url.origin}/v1/badge.json`;
      return getCachedOrCompute(cacheUrl, ctx, async () => {
        const stats = await queryStats(env.DB);
        return jsonResponse(
          {
            schemaVersion: 1,
            label: "Active Users",
            message: formatCompactCount(stats.total_users),
            color: "7C6CE0",
            cacheSeconds: STATS_CACHE_TTL_SEC,
          },
          200,
          {
            "Cache-Control": `public, max-age=${STATS_CACHE_TTL_SEC}, s-maxage=${STATS_CACHE_TTL_SEC}`,
          }
        );
      });
    }

    return jsonResponse({ error: "not_found" }, 404);
  },
};
