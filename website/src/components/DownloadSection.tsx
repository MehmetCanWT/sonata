import { useId, useRef, useState, type KeyboardEvent, type ReactNode } from "react";
import { ArrowUpRight, Check, Copy, Download, ShieldCheck, Terminal } from "lucide-react";
import {
  AndroidIcon,
  AppleIcon,
  ArchIcon,
  DebianIcon,
  FedoraIcon,
  FlatpakIcon,
  HomebrewIcon,
  LinuxIcon,
  NixOsIcon,
  RustIcon,
  WindowsIcon,
} from "@/components/BrandIcons";
import type { PlatformId, SiteStrings } from "@/i18n";
import { detectPlatform, type ReleaseInfo } from "@/lib/release";
import { cn } from "@/lib/utils";

interface DownloadSectionProps {
  t: SiteStrings;
  release: ReleaseInfo;
}

function CommandBlock({
  label,
  command,
  copyLabel,
  copiedLabel,
  icon,
}: {
  label: string;
  command: string;
  copyLabel: string;
  copiedLabel: string;
  icon?: ReactNode;
}) {
  const [copied, setCopied] = useState(false);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(command);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // Ignore clipboard permission errors.
    }
  };

  return (
    <div className="flex min-w-0 flex-col gap-2">
      <div className="flex items-center justify-between gap-2">
        <span className="type-sm inline-flex items-center gap-2 font-medium text-muted-foreground">
          {icon}
          {label}
        </span>
        <button
          type="button"
          onClick={handleCopy}
          aria-live="polite"
          aria-label={`${copyLabel}: ${label}`}
          className="type-sm inline-flex min-h-8 items-center gap-1.5 rounded-full px-3 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
        >
          {copied ? (
            <Check className="size-3.5 text-brand" aria-hidden="true" />
          ) : (
            <Copy className="size-3.5" aria-hidden="true" />
          )}
          <span>{copied ? copiedLabel : copyLabel}</span>
        </button>
      </div>
      <pre className="code-void max-w-full overflow-x-auto rounded-xl px-4 py-3.5 font-mono text-[13px] leading-relaxed">
        <code>{command}</code>
      </pre>
    </div>
  );
}

export function DownloadSection({ t, release }: DownloadSectionProps) {
  const [platform, setPlatform] = useState<PlatformId>(() => detectPlatform());
  const baseId = useId();
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);

  const desktopCurl =
    "curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install-desktop.sh | sh";
  const tuiCurl =
    "curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install.sh | sh";
  const macosBrewCmd = "brew install mpv yt-dlp ffmpeg";
  const obtainiumRepo = "https://github.com/MehmetCanWT/sonata";
  const obtainiumFilter = "Sonata-.*-(GMS|FOSS)-arm64\\.apk$";

  const rustBuildCmd = [
    "cargo build --release --locked -p sonata-tui",
    "cargo build --manifest-path crates/sonata-gpui/Cargo.toml --release -p sonata --bin sonata",
  ].join("\n");
  const androidBuildCmd = [
    "rustup target add aarch64-linux-android",
    "cargo ndk -t arm64-v8a -P 31 -o android/app/src/main/jniLibs build -p sonata-android --release --locked",
    "cd android && ./gradlew :app:assembleGmsRelease :app:assembleFossRelease --console=plain",
  ].join("\n");
  const verifyCmd = [
    "./scripts/check_boundaries.sh",
    "cargo fmt --all -- --check",
    "cargo clippy --workspace --all-targets --all-features --locked -- -D warnings",
    "cargo test --workspace",
  ].join("\n");

  const tabs: Array<{ id: PlatformId; label: string; icon: ReactNode }> = [
    { id: "android", label: t.download.tabs.android, icon: <AndroidIcon size={15} /> },
    { id: "linux", label: t.download.tabs.linux, icon: <LinuxIcon size={15} /> },
    { id: "macos", label: t.download.tabs.macos, icon: <AppleIcon size={15} /> },
    { id: "windows", label: t.download.tabs.windows, icon: <WindowsIcon size={14} /> },
    { id: "source", label: t.download.tabs.source, icon: <RustIcon size={15} /> },
  ];

  const distroIcons = [
    <ArchIcon key="arch" size={16} />,
    <NixOsIcon key="nix" size={16} />,
    <FlatpakIcon key="flatpak" size={16} />,
  ];

  const handleKeyDown = (event: KeyboardEvent<HTMLButtonElement>, idx: number) => {
    const count = tabs.length;
    let next = idx;
    if (event.key === "ArrowRight") next = (idx + 1) % count;
    else if (event.key === "ArrowLeft") next = (idx - 1 + count) % count;
    else if (event.key === "Home") next = 0;
    else if (event.key === "End") next = count - 1;
    else return;

    event.preventDefault();
    const target = tabs[next];
    if (target) {
      setPlatform(target.id);
      const node = tabRefs.current[next];
      node?.focus();
      node?.scrollIntoView({ block: "nearest", inline: "nearest" });
    }
  };

  return (
    <section id="download" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-col gap-4 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-2xl flex-col gap-3">
            <h2 className="type-heading font-bold text-foreground">
              {t.download.heading}
            </h2>
            <p className="type-body text-muted-foreground">{t.download.lead}</p>
          </div>

          <div className="type-sm flex flex-wrap items-center gap-x-5 gap-y-2 text-muted-foreground tabular-nums">
            <a
              href={release.androidReleaseUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="font-medium text-brand transition-opacity duration-150 hover:opacity-80"
            >
              {t.download.androidBadgePrefix} {release.androidTag}
            </a>
            <a
              href={release.checksumsUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center gap-1 transition-colors duration-150 hover:text-foreground"
            >
              {t.download.checksumsLabel}
              <ArrowUpRight className="size-3.5" aria-hidden="true" />
            </a>
            <a
              href={release.allReleasesUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center gap-1 transition-colors duration-150 hover:text-foreground"
            >
              {t.download.allReleasesLabel}
              <ArrowUpRight className="size-3.5" aria-hidden="true" />
            </a>
          </div>
        </div>

        <div className="flex flex-col gap-6">
          <div
            role="tablist"
            aria-label={t.download.heading}
            className="tabs-scroll flex flex-nowrap items-center gap-6 border-b border-border"
          >
            {tabs.map((tab, idx) => {
              const selected = platform === tab.id;
              return (
                <button
                  key={tab.id}
                  id={`${baseId}-tab-${tab.id}`}
                  ref={(el) => {
                    tabRefs.current[idx] = el;
                  }}
                  type="button"
                  role="tab"
                  aria-selected={selected}
                  tabIndex={selected ? 0 : -1}
                  onClick={() => setPlatform(tab.id)}
                  onKeyDown={(event) => handleKeyDown(event, idx)}
                  className={cn(
                    "sonata-tab type-sm inline-flex min-h-11 shrink-0 items-center gap-2 whitespace-nowrap pb-3 font-medium snap-start",
                    selected
                      ? "text-foreground"
                      : "text-muted-foreground hover:text-foreground",
                  )}
                >
                  {tab.icon}
                  <span>{tab.label}</span>
                </button>
              );
            })}
          </div>

          <div
            role="tabpanel"
            aria-labelledby={`${baseId}-tab-${platform}`}
            // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard users need to focus the selected tab panel.
            tabIndex={0}
            className="rounded-[20px] border border-border bg-[var(--surface-low)] p-6 sm:p-8 focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-ring"
          >
            {platform === "android" && (
              <div className="flex flex-col gap-8">
                <div className="grid gap-8 md:grid-cols-2">
                  <div className="flex flex-col justify-between gap-5">
                    <div className="flex flex-col gap-2">
                      <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                        <AndroidIcon size={18} />
                        {t.download.android.gmsTitle}
                      </h3>
                      <p className="type-body text-muted-foreground">
                        {t.download.android.gmsDesc}
                      </p>
                      <p className="type-sm text-muted-foreground tabular-nums">
                        {release.assetNames.androidGmsApk}
                      </p>
                    </div>
                    <a
                      href={release.assets.androidGmsApk}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-11 w-fit items-center gap-2 rounded-full bg-primary px-6 font-semibold text-primary-foreground transition-opacity duration-150 hover:opacity-90"
                    >
                      <Download className="size-4" aria-hidden="true" />
                      <span>{t.download.android.gmsCta}</span>
                    </a>
                  </div>

                  <div className="flex flex-col justify-between gap-5 border-t border-border pt-8 md:border-t-0 md:border-l md:pt-0 md:pl-8">
                    <div className="flex flex-col gap-2">
                      <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                        <ShieldCheck className="size-4.5 text-emerald" aria-hidden="true" />
                        {t.download.android.fossTitle}
                      </h3>
                      <p className="type-body text-muted-foreground">
                        {t.download.android.fossDesc}
                      </p>
                      <p className="type-sm text-muted-foreground tabular-nums">
                        {release.assetNames.androidFossApk}
                      </p>
                    </div>
                    <a
                      href={release.assets.androidFossApk}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-11 w-fit items-center gap-2 rounded-full border border-border-strong px-6 font-medium text-foreground transition-colors duration-150 hover:bg-secondary"
                    >
                      <Download className="size-4" aria-hidden="true" />
                      <span>{t.download.android.fossCta}</span>
                    </a>
                  </div>
                </div>

                <div className="flex flex-col gap-4 border-t border-border pt-6">
                  <h3 className="type-sm font-semibold text-foreground">
                    {t.download.android.obtainiumTitle}
                  </h3>
                  <div className="grid gap-5 md:grid-cols-2">
                    <CommandBlock
                      label={t.download.android.obtainiumRepoLabel}
                      command={obtainiumRepo}
                      copyLabel={t.download.copyLabel}
                      copiedLabel={t.download.copiedLabel}
                    />
                    <CommandBlock
                      label={t.download.android.obtainiumFilterLabel}
                      command={obtainiumFilter}
                      copyLabel={t.download.copyLabel}
                      copiedLabel={t.download.copiedLabel}
                    />
                  </div>
                </div>
              </div>
            )}

            {platform === "linux" && (
              <div className="grid gap-10 lg:grid-cols-2">
                <div className="flex min-w-0 flex-col gap-5">
                  <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                    <LinuxIcon size={18} />
                    {t.download.linux.oneLinersTitle}
                  </h3>
                  <CommandBlock
                    label={t.download.linux.desktopInstallLabel}
                    command={desktopCurl}
                    copyLabel={t.download.copyLabel}
                    copiedLabel={t.download.copiedLabel}
                  />
                  <CommandBlock
                    label={t.download.linux.tuiInstallLabel}
                    command={tuiCurl}
                    copyLabel={t.download.copyLabel}
                    copiedLabel={t.download.copiedLabel}
                  />
                </div>

                <div className="flex min-w-0 flex-col gap-5 border-t border-border pt-8 lg:border-t-0 lg:border-l lg:pt-0 lg:pl-10">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="type-body font-semibold text-foreground">
                      {t.download.linux.packagesTitle}
                    </h3>
                    <p className="type-sm text-muted-foreground">
                      {t.download.linux.packagesHint}
                    </p>
                  </div>

                  <div className="flex flex-wrap items-center gap-4">
                    <a
                      href={release.assets.linuxAppImage}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-11 items-center gap-2 rounded-full bg-primary px-6 font-semibold text-primary-foreground transition-opacity duration-150 hover:opacity-90"
                    >
                      <Download className="size-4" aria-hidden="true" />
                      <span>{t.download.linux.appImageLabel}</span>
                    </a>
                    <a
                      href={release.assets.linuxDeb}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                    >
                      <DebianIcon size={15} />
                      <span>{t.download.linux.debLabel}</span>
                    </a>
                    <a
                      href={release.assets.linuxRpm}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                    >
                      <FedoraIcon size={15} />
                      <span>{t.download.linux.rpmLabel}</span>
                    </a>
                    <a
                      href={release.assets.linuxTarGz}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                      className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                    >
                      <Download className="size-3.5" aria-hidden="true" />
                      <span>{t.download.linux.tarballLabel}</span>
                    </a>
                  </div>

                  <div className="flex flex-col divide-y divide-border border-t border-border pt-2">
                    {t.download.linux.distros.map((item, idx) => (
                      <a
                        key={item.label}
                        href={item.href}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="type-sm flex flex-wrap items-center justify-between gap-2 py-3 text-muted-foreground transition-colors duration-150 hover:text-foreground"
                      >
                        <span className="inline-flex items-center gap-2.5 font-medium text-foreground">
                          {distroIcons[idx]}
                          {item.label}
                        </span>
                        <span className="tabular-nums">{item.detail}</span>
                      </a>
                    ))}
                  </div>
                </div>
              </div>
            )}

            {platform === "macos" && (
              <div className="flex flex-col gap-6">
                <div className="flex flex-col gap-2">
                  <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                    <AppleIcon size={18} />
                    {t.download.macos.title}
                  </h3>
                  <p className="type-body text-muted-foreground">
                    {t.download.macos.description}
                  </p>
                </div>

                <div className="flex flex-wrap items-center gap-5">
                  <a
                    href={release.assets.macosDmg}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-11 items-center gap-2 rounded-full bg-primary px-6 font-semibold text-primary-foreground transition-opacity duration-150 hover:opacity-90"
                  >
                    <Download className="size-4" aria-hidden="true" />
                    <span>{t.download.macos.dmgLabel}</span>
                  </a>
                  <a
                    href={release.assets.macosTarGz}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                  >
                    <Download className="size-3.5" aria-hidden="true" />
                    <span>{t.download.macos.tarballLabel}</span>
                  </a>
                  <a
                    href={release.assets.macosTuiTarGz}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                  >
                    <Terminal className="size-4 text-emerald" aria-hidden="true" />
                    <span>{t.download.macos.tuiLabel}</span>
                  </a>
                </div>

                <div className="border-t border-border pt-5">
                  <CommandBlock
                    label={t.download.macos.brewLabel}
                    command={macosBrewCmd}
                    copyLabel={t.download.copyLabel}
                    copiedLabel={t.download.copiedLabel}
                    icon={<HomebrewIcon size={15} />}
                  />
                </div>
              </div>
            )}

            {platform === "windows" && (
              <div className="flex flex-col gap-6">
                <div className="flex flex-col gap-2">
                  <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                    <WindowsIcon size={17} />
                    {t.download.windows.title}
                  </h3>
                  <p className="type-body text-muted-foreground">
                    {t.download.windows.description}
                  </p>
                </div>

                <div className="flex flex-wrap items-center gap-5">
                  <a
                    href={release.assets.windowsSetup}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-11 items-center gap-2 rounded-full bg-primary px-6 font-semibold text-primary-foreground transition-opacity duration-150 hover:opacity-90"
                  >
                    <Download className="size-4" aria-hidden="true" />
                    <span>{t.download.windows.setupLabel}</span>
                  </a>
                  <a
                    href={release.assets.windowsMsi}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                  >
                    <Download className="size-3.5" aria-hidden="true" />
                    <span>{t.download.windows.msiLabel}</span>
                  </a>
                  <a
                    href={release.assets.windowsExe}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                    className="type-sm inline-flex min-h-10 items-center gap-1.5 font-medium text-muted-foreground transition-colors duration-150 hover:text-foreground"
                  >
                    <Download className="size-3.5" aria-hidden="true" />
                    <span>{t.download.windows.portableLabel}</span>
                  </a>
                </div>
              </div>
            )}

            {platform === "source" && (
              <div className="flex flex-col gap-6">
                <h3 className="type-body inline-flex items-center gap-2.5 font-semibold text-foreground">
                  <RustIcon size={18} />
                  {t.download.source.title}
                </h3>
                <CommandBlock
                  label={t.download.source.rustLabel}
                  command={rustBuildCmd}
                  copyLabel={t.download.copyLabel}
                  copiedLabel={t.download.copiedLabel}
                />
                <CommandBlock
                  label={t.download.source.androidLabel}
                  command={androidBuildCmd}
                  copyLabel={t.download.copyLabel}
                  copiedLabel={t.download.copiedLabel}
                />
                <CommandBlock
                  label={t.download.source.verifyLabel}
                  command={verifyCmd}
                  copyLabel={t.download.copyLabel}
                  copiedLabel={t.download.copiedLabel}
                />
              </div>
            )}
          </div>
        </div>
      </div>
    </section>
  );
}
