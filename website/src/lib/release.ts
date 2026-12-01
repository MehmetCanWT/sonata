import { useEffect, useState } from "react";
import type { PlatformId } from "@/i18n";
import { version as packageVersion } from "../../package.json";

export interface ReleaseInfo {
  version: string;
  tag: string;
  releaseUrl: string;
  checksumsUrl: string;
  assets: {
    androidApk: string;
    linuxAppImage: string;
    linuxDeb: string;
    linuxRpm: string;
    linuxTarGz: string;
    macosDmg: string;
    macosTarGz: string;
    macosTuiTarGz: string;
    windowsSetup: string;
    windowsMsi: string;
    windowsExe: string;
  };
}

const REPO_BASE = "https://github.com/MehmetCanWT/sonata";
const SEMVER_TAG_RE = /^v?(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)$/;
const FALLBACK_VERSION = SEMVER_TAG_RE.exec(packageVersion.trim())?.[1] ?? "";

export function buildReleaseInfo(rawVersion: string): ReleaseInfo {
  const matched = SEMVER_TAG_RE.exec(rawVersion.trim());
  const version = matched?.[1] || FALLBACK_VERSION;
  const tag = `v${version}`;
  const dl = `${REPO_BASE}/releases/download/${tag}`;

  return {
    version,
    tag,
    releaseUrl: `${REPO_BASE}/releases/tag/${tag}`,
    checksumsUrl: `${dl}/SHA256SUMS.txt`,
    assets: {
      androidApk: `${dl}/Sonata-${tag}-arm64.apk`,
      linuxAppImage: `${dl}/Sonata-${tag}-x86_64.AppImage`,
      linuxDeb: `${dl}/sonata-${tag}-amd64.deb`,
      linuxRpm: `${dl}/sonata-${tag}-1.x86_64.rpm`,
      linuxTarGz: `${dl}/sonata-${tag}-linux-x86_64.tar.gz`,
      macosDmg: `${dl}/Sonata-${tag}-macos-arm64.dmg`,
      macosTarGz: `${dl}/Sonata-${tag}-macos-arm64.app.tar.gz`,
      macosTuiTarGz: `${dl}/sonata-${tag}-macos-arm64.tar.gz`,
      windowsSetup: `${dl}/Sonata-${tag}-windows-x64-setup.exe`,
      windowsMsi: `${dl}/Sonata-${tag}-windows-x64.msi`,
      windowsExe: `${dl}/Sonata-${tag}-windows-x64.exe`,
    },
  };
}

export function detectPlatform(): PlatformId {
  if (typeof navigator === "undefined") {
    return "linux";
  }
  const ua = navigator.userAgent.toLowerCase();
  if (ua.includes("android")) return "android";
  if (ua.includes("mac os") || ua.includes("macintosh")) return "macos";
  if (ua.includes("windows")) return "windows";
  return "linux";
}

export function useLatestRelease(): ReleaseInfo {
  const [release, setRelease] = useState<ReleaseInfo>(() =>
    buildReleaseInfo(FALLBACK_VERSION),
  );

  useEffect(() => {
    const controller = new AbortController();
    fetch("https://api.github.com/repos/MehmetCanWT/sonata/releases/latest", {
      signal: controller.signal,
      headers: { Accept: "application/vnd.github+json" },
    })
      .then((res) => (res.ok ? res.json() : null))
      .then((data: { tag_name?: string } | null) => {
        if (typeof data?.tag_name === "string" && SEMVER_TAG_RE.test(data.tag_name.trim())) {
          setRelease(buildReleaseInfo(data.tag_name));
        }
      })
      .catch(() => {
        // Keep verified fallback release URLs when offline or rate-limited.
      });

    return () => controller.abort();
  }, []);

  return release;
}
