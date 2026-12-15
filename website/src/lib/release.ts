import { useEffect, useState } from "react";
import type { PlatformId } from "@/i18n";
import { version as packageVersion } from "../../package.json";

export type ReleaseAssetKey =
  | "androidGmsApk"
  | "androidFossApk"
  | "linuxAppImage"
  | "linuxDeb"
  | "linuxRpm"
  | "linuxTarGz"
  | "macosDmg"
  | "macosTarGz"
  | "macosTuiTarGz"
  | "windowsSetup"
  | "windowsMsi"
  | "windowsExe";

export interface ReleaseInfo {
  /** Latest Android release semver (from GitHub release containing .apk assets) */
  androidVersion: string;
  androidTag: string;
  androidReleaseUrl: string;
  /** Latest overall release metadata */
  version: string;
  tag: string;
  isLive: boolean;
  releaseUrl: string;
  allReleasesUrl: string;
  checksumsUrl: string;
  assets: Record<ReleaseAssetKey, string>;
  assetNames: Record<ReleaseAssetKey, string>;
}

interface GitHubAsset {
  name?: string;
  browser_download_url?: string;
}

interface GitHubReleasePayload {
  tag_name?: string;
  html_url?: string;
  prerelease?: boolean;
  draft?: boolean;
  assets?: GitHubAsset[];
}

const REPO_BASE = "https://github.com/MehmetCanWT/sonata";
const DOWNLOAD_PREFIX = `${REPO_BASE}/releases/download/`;
const LATEST_RELEASE_URL = `${REPO_BASE}/releases/latest`;
const ALL_RELEASES_URL = `${REPO_BASE}/releases`;
const LATEST_CHECKSUMS_URL = `${REPO_BASE}/releases/latest/download/SHA256SUMS.txt`;
const CACHE_KEY = "sonata-latest-release-v3";
const REFRESH_INTERVAL_MS = 10 * 60 * 1000;
const SEMVER_TAG_RE = /^v?(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)$/;
const FALLBACK_VERSION = SEMVER_TAG_RE.exec(packageVersion.trim())?.[1] ?? "1.2.0";

const ASSET_KEYS: ReleaseAssetKey[] = [
  "androidGmsApk",
  "androidFossApk",
  "linuxAppImage",
  "linuxDeb",
  "linuxRpm",
  "linuxTarGz",
  "macosDmg",
  "macosTarGz",
  "macosTuiTarGz",
  "windowsSetup",
  "windowsMsi",
  "windowsExe",
];

function defaultAssetNames(tag: string): Record<ReleaseAssetKey, string> {
  return {
    androidGmsApk: `Sonata-${tag}-GMS-arm64.apk`,
    androidFossApk: `Sonata-${tag}-FOSS-arm64.apk`,
    linuxAppImage: `Sonata-${tag}-x86_64.AppImage`,
    linuxDeb: `sonata-${tag}-amd64.deb`,
    linuxRpm: `sonata-${tag}-1.x86_64.rpm`,
    linuxTarGz: `sonata-${tag}-linux-x86_64.tar.gz`,
    macosDmg: `Sonata-${tag}-macos-arm64.dmg`,
    macosTarGz: `Sonata-${tag}-macos-arm64.app.tar.gz`,
    macosTuiTarGz: `sonata-${tag}-macos-arm64.tar.gz`,
    windowsSetup: `Sonata-${tag}-windows-x64-setup.exe`,
    windowsMsi: `Sonata-${tag}-windows-x64.msi`,
    windowsExe: `Sonata-${tag}-windows-x64.exe`,
  };
}

function buildFallbackRelease(): ReleaseInfo {
  const version = FALLBACK_VERSION;
  const tag = `v${version}`;
  const assets = Object.fromEntries(
    ASSET_KEYS.map((key) => [key, LATEST_RELEASE_URL]),
  ) as Record<ReleaseAssetKey, string>;

  return {
    androidVersion: version,
    androidTag: tag,
    androidReleaseUrl: LATEST_RELEASE_URL,
    version,
    tag,
    isLive: false,
    releaseUrl: LATEST_RELEASE_URL,
    allReleasesUrl: ALL_RELEASES_URL,
    checksumsUrl: LATEST_CHECKSUMS_URL,
    assets,
    assetNames: defaultAssetNames(tag),
  };
}

function isValidAssetUrl(url: unknown): url is string {
  return typeof url === "string" && url.startsWith(DOWNLOAD_PREFIX);
}

function matchAsset(
  assets: GitHubAsset[],
  pattern: RegExp,
  exclude?: RegExp,
): { name: string; url: string } | null {
  for (const item of assets) {
    if (
      typeof item.name === "string" &&
      isValidAssetUrl(item.browser_download_url) &&
      pattern.test(item.name) &&
      (!exclude || !exclude.test(item.name))
    ) {
      return { name: item.name, url: item.browser_download_url };
    }
  }
  return null;
}

function parseSemverTag(payload: GitHubReleasePayload): { version: string; tag: string; url: string } | null {
  if (typeof payload.tag_name !== "string") return null;
  const matched = SEMVER_TAG_RE.exec(payload.tag_name.trim());
  if (!matched) return null;
  const version = matched[1];
  const tag = `v${version}`;
  const url =
    typeof payload.html_url === "string" && payload.html_url.startsWith(`${REPO_BASE}/releases/tag/`)
      ? payload.html_url
      : `${REPO_BASE}/releases/tag/${tag}`;
  return { version, tag, url };
}

function resolveFromReleaseList(list: GitHubReleasePayload[]): ReleaseInfo | null {
  const published = list.filter((r) => !r.draft && !r.prerelease);
  const candidates = published.length > 0 ? published : list.filter((r) => !r.draft);
  if (candidates.length === 0) return null;

  const latestMeta = parseSemverTag(candidates[0]);
  if (!latestMeta) return null;

  // Find newest release that ships Android APKs so the Android version badge always reflects Android builds
  const androidRelease =
    candidates.find((r) => {
      const assets = Array.isArray(r.assets) ? r.assets : [];
      return assets.some((a) => typeof a.name === "string" && /\.apk$/i.test(a.name));
    }) ?? candidates[0];
  const androidMeta = parseSemverTag(androidRelease) ?? latestMeta;

  const matchers: Record<ReleaseAssetKey, (assets: GitHubAsset[]) => { name: string; url: string } | null> = {
    androidGmsApk: (a) => matchAsset(a, /-GMS-.*\.apk$/i) ?? matchAsset(a, /\.apk$/i, /FOSS/i),
    androidFossApk: (a) => matchAsset(a, /-FOSS-.*\.apk$/i),
    linuxAppImage: (a) => matchAsset(a, /\.AppImage$/i),
    linuxDeb: (a) => matchAsset(a, /\.deb$/i),
    linuxRpm: (a) => matchAsset(a, /\.rpm$/i),
    linuxTarGz: (a) => matchAsset(a, /linux.*\.tar\.gz$/i),
    macosDmg: (a) => matchAsset(a, /\.dmg$/i),
    macosTarGz: (a) => matchAsset(a, /macos.*\.app\.tar\.gz$/i),
    macosTuiTarGz: (a) => matchAsset(a, /macos.*\.tar\.gz$/i, /\.app\.tar\.gz$/i),
    windowsSetup: (a) => matchAsset(a, /windows.*setup\.exe$/i),
    windowsMsi: (a) => matchAsset(a, /windows.*\.msi$/i),
    windowsExe: (a) => matchAsset(a, /windows.*\.exe$/i, /setup\.exe$/i),
  };

  const defaults = defaultAssetNames(latestMeta.tag);
  const assets = {} as Record<ReleaseAssetKey, string>;
  const assetNames = {} as Record<ReleaseAssetKey, string>;
  let resolvedCount = 0;

  // Resolve each asset from newest release that contains it (handles Android-only vs full releases seamlessly)
  for (const key of ASSET_KEYS) {
    let found: { name: string; url: string } | null = null;
    for (const rel of candidates) {
      const rawAssets = Array.isArray(rel.assets) ? rel.assets : [];
      found = matchers[key](rawAssets);
      if (found) break;
    }
    if (found) {
      assets[key] = found.url;
      assetNames[key] = found.name;
      resolvedCount += 1;
    } else {
      assets[key] = latestMeta.url;
      assetNames[key] = defaults[key];
    }
  }

  let checksumsUrl = LATEST_CHECKSUMS_URL;
  for (const rel of candidates) {
    const rawAssets = Array.isArray(rel.assets) ? rel.assets : [];
    const foundSum = matchAsset(rawAssets, /^SHA256SUMS\.txt$/i);
    if (foundSum) {
      checksumsUrl = foundSum.url;
      break;
    }
  }

  return {
    androidVersion: androidMeta.version,
    androidTag: androidMeta.tag,
    androidReleaseUrl: androidMeta.url,
    version: latestMeta.version,
    tag: latestMeta.tag,
    isLive: resolvedCount > 0,
    releaseUrl: latestMeta.url,
    allReleasesUrl: ALL_RELEASES_URL,
    checksumsUrl,
    assets,
    assetNames,
  };
}

function loadCachedRelease(): ReleaseInfo | null {
  if (typeof window === "undefined") return null;
  try {
    const raw = localStorage.getItem(CACHE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<ReleaseInfo> | null;
    if (
      !parsed ||
      !parsed.isLive ||
      typeof parsed.androidVersion !== "string" ||
      typeof parsed.androidTag !== "string" ||
      typeof parsed.androidReleaseUrl !== "string" ||
      typeof parsed.version !== "string" ||
      typeof parsed.tag !== "string" ||
      !parsed.assets ||
      !parsed.assetNames
    ) {
      return null;
    }
    const allAssetsValid = ASSET_KEYS.every(
      (key) =>
        typeof parsed.assets?.[key] === "string" &&
        parsed.assets[key].startsWith(REPO_BASE) &&
        typeof parsed.assetNames?.[key] === "string",
    );
    if (!allAssetsValid) return null;
    return parsed as ReleaseInfo;
  } catch {
    return null;
  }
}

function saveCachedRelease(info: ReleaseInfo): void {
  if (typeof window === "undefined" || !info.isLive) return;
  try {
    localStorage.setItem(CACHE_KEY, JSON.stringify(info));
  } catch {
    // Ignore storage quota or privacy mode errors.
  }
}

async function fetchLatestRelease(signal: AbortSignal): Promise<ReleaseInfo | null> {
  const headers = { Accept: "application/vnd.github+json" };

  // Fetch recent releases so both Android-specific and Desktop/TUI assets auto-resolve
  const listRes = await fetch("https://api.github.com/repos/MehmetCanWT/sonata/releases?per_page=10", {
    signal,
    cache: "no-store",
    headers,
  });
  if (listRes.ok) {
    const list = (await listRes.json()) as GitHubReleasePayload[] | null;
    if (Array.isArray(list) && list.length > 0) {
      const resolved = resolveFromReleaseList(list);
      if (resolved) return resolved;
    }
  }

  const latestRes = await fetch("https://api.github.com/repos/MehmetCanWT/sonata/releases/latest", {
    signal,
    cache: "no-store",
    headers,
  });
  if (!latestRes.ok) return null;
  const payload = (await latestRes.json()) as GitHubReleasePayload | null;
  return payload && !payload.draft ? resolveFromReleaseList([payload]) : null;
}

export function detectPlatform(): PlatformId {
  if (typeof navigator === "undefined") {
    return "android";
  }
  const ua = navigator.userAgent.toLowerCase();
  if (ua.includes("android")) return "android";
  if (ua.includes("mac os") || ua.includes("macintosh")) return "macos";
  if (ua.includes("windows")) return "windows";
  return "linux";
}

export function useLatestRelease(): ReleaseInfo {
  const [release, setRelease] = useState<ReleaseInfo>(
    () => loadCachedRelease() ?? buildFallbackRelease(),
  );

  useEffect(() => {
    let active = true;

    const refresh = () => {
      const controller = new AbortController();
      fetchLatestRelease(controller.signal)
        .then((resolved) => {
          if (!active || !resolved) return;
          saveCachedRelease(resolved);
          setRelease(resolved);
        })
        .catch(() => {
          // Keep cached or fallback release info when offline or rate-limited.
        });
      return controller;
    };

    let currentController = refresh();
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        currentController.abort();
        currentController = refresh();
      }
    }, REFRESH_INTERVAL_MS);

    return () => {
      active = false;
      window.clearInterval(timer);
      currentController.abort();
    };
  }, []);

  return release;
}
