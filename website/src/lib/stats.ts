import { useEffect, useState } from "react";

export interface ActiveUserStats {
  totalUsers: number;
  active30d: number;
  active24h: number;
  byFlavor?: {
    gms: number;
    foss: number;
  };
}

const DEFAULT_STATS_URL = "https://sonata-stats.trwinner9.workers.dev/v1/stats";
const REFRESH_INTERVAL_MS = 5 * 60 * 1000;

export function useActiveUserStats(): ActiveUserStats | null {
  const [stats, setStats] = useState<ActiveUserStats | null>(null);

  useEffect(() => {
    const viteEnv = (import.meta as ImportMeta & { env?: Record<string, string | undefined> }).env;
    const endpoint =
      viteEnv?.VITE_SONATA_STATS_URL?.trim() ||
      DEFAULT_STATS_URL;
    if (!endpoint.startsWith("https://")) return;

    let active = true;
    const fetchLatest = () => {
      const controller = new AbortController();
      fetch(endpoint, {
        signal: controller.signal,
        headers: { Accept: "application/json" },
      })
        .then((res) => (res.ok ? res.json() : null))
        .then(
          (
            data: {
              total_users?: number;
              active_30d?: number;
              active_24h?: number;
              by_flavor?: {
                gms?: number;
                foss?: number;
              };
            } | null
          ) => {
            if (!active || typeof data?.total_users !== "number") return;
            const byFlavor =
              data.by_flavor &&
              typeof data.by_flavor.gms === "number" &&
              typeof data.by_flavor.foss === "number"
                ? { gms: data.by_flavor.gms, foss: data.by_flavor.foss }
                : undefined;
            setStats({
              totalUsers: data.total_users,
              active30d: typeof data.active_30d === "number" ? data.active_30d : data.total_users,
              active24h: typeof data.active_24h === "number" ? data.active_24h : 0,
              byFlavor,
            });
          }
        )
        .catch(() => {
          // Keep static fallback metrics when the stats worker is unreachable.
        });
      return controller;
    };

    let currentController = fetchLatest();
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        currentController.abort();
        currentController = fetchLatest();
      }
    }, REFRESH_INTERVAL_MS);

    return () => {
      active = false;
      window.clearInterval(timer);
      currentController.abort();
    };
  }, []);

  return stats;
}
