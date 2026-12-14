import { useState, type ReactNode } from "react";
import { ArrowUpRight, Check, Copy, Download, ShieldCheck, Terminal } from "lucide-react";
import { AnimatePresence, motion } from "motion/react";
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
import { Button } from "@/components/ui/button";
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
      // Ignore clipboard errors.
    }
  };

  return (
    <div className="flex min-w-0 flex-col gap-1.5">
      <div className="flex items-center justify-between gap-2">
        <span className="inline-flex items-center gap-2 text-xs font-medium text-muted-foreground">
          {icon}
          {label}
        </span>
        <Button
          type="button"
          variant="ghost"
          size="sm"
          onClick={handleCopy}
          aria-label={`${copyLabel}: ${label}`}
          className="h-7 rounded-full px-2.5 text-xs"
        >
          {copied ? <Check data-icon="inline-start" /> : <Copy data-icon="inline-start" />}
          {copied ? copiedLabel : copyLabel}
        </Button>
      </div>
      <pre className="hardware-panel max-w-full overflow-x-auto rounded-xl px-4 py-3 font-mono text-xs leading-relaxed text-[#f4f7fa]">
        <code>{command}</code>
      </pre>
    </div>
  );
}

export function DownloadSection({ t, release }: DownloadSectionProps) {
  const [platform, setPlatform] = useState<PlatformId>(() => detectPlatform());

  const desktopCurl =
    "curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install-desktop.sh | sh";
  const tuiCurl =
    "curl -fsSL https://raw.githubusercontent.com/MehmetCanWT/sonata/main/install.sh | sh";
  const macosBrewCmd = "brew install mpv yt-dlp ffmpeg";
  const obtainiumRepo = "https://github.com/MehmetCanWT/sonata";
  const obtainiumFilter = "Sonata-.*-(GMS|FOSS)-arm64\\.apk$";

  const rustBuildCmd = [
    "npm --prefix desktop-ui ci && npm --prefix desktop-ui run build",
    "cargo build --release --locked -p sonata-tui -p sonata-desktop",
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
    "cargo test --offline -p sonata-core -p sonata-runtime -p sonata-desktop -p sonata-tui -p sonata-android",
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

  return (
    <section id="download" className="border-t border-border py-18 lg:py-24">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-8 px-6">
        <div className="flex flex-wrap items-end justify-between gap-4">
          <div className="flex max-w-xl flex-col gap-2">
            <div className="flex flex-wrap items-center gap-3">
              <h2 className="text-3xl font-bold tracking-[-0.03em] text-foreground sm:text-4xl">
                {t.download.heading}
              </h2>
              <a
                href={release.androidReleaseUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-1.5 rounded-full border border-border-strong bg-card px-3 py-1 text-xs font-medium text-foreground transition-colors hover:border-mint/60"
              >
                <AndroidIcon size={13} />
                <span>{t.download.androidBadgePrefix}</span>
                <span className="font-mono font-semibold text-mint">{release.androidTag}</span>
              </a>
            </div>
            <p className="text-sm text-muted-foreground sm:text-base">{t.download.lead}</p>
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button variant="outline" size="sm" asChild className="rounded-full">
              <a href={release.checksumsUrl} target="_blank" rel="noopener noreferrer">
                {t.download.checksumsLabel}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
            <Button variant="ghost" size="sm" asChild className="rounded-full">
              <a href={release.allReleasesUrl} target="_blank" rel="noopener noreferrer">
                {t.download.allReleasesLabel}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
          </div>
        </div>

        <div
          role="tablist"
          aria-label={t.download.heading}
          className="inline-flex w-fit flex-wrap items-center gap-1 rounded-full border border-border bg-secondary/70 p-1"
        >
          {tabs.map((tab) => {
            const selected = platform === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                role="tab"
                aria-selected={selected}
                onClick={() => setPlatform(tab.id)}
                className={cn(
                  "inline-flex min-h-9 items-center gap-2 rounded-full px-4 py-1.5 text-xs font-medium transition-colors sm:text-sm",
                  selected
                    ? "bg-primary text-primary-foreground"
                    : "text-muted-foreground hover:text-foreground",
                )}
              >
                {tab.icon}
                {tab.label}
              </button>
            );
          })}
        </div>

        <AnimatePresence mode="wait">
          {platform === "android" && (
            <motion.div
              key="dl-android"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.2 }}
              className="flex flex-col gap-5"
            >
              <div className="grid gap-4 md:grid-cols-2">
                <div className="surface-panel flex flex-col justify-between gap-5 rounded-[20px] p-6">
                  <div className="flex flex-col gap-2">
                    <div className="flex items-center justify-between gap-2">
                      <span className="inline-flex items-center gap-2.5 text-base font-semibold text-foreground">
                        <AndroidIcon size={18} />
                        {t.download.android.gmsTitle}
                      </span>
                      <span className="font-mono text-[11px] text-mint">dev.sonata.android</span>
                    </div>
                    <p className="text-sm text-muted-foreground">{t.download.android.gmsDesc}</p>
                  </div>
                  <div className="flex flex-wrap items-center gap-3">
                    <Button asChild className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90">
                      <a
                        href={release.assets.androidGmsApk}
                        target={release.isLive ? undefined : "_blank"}
                        rel="noopener noreferrer"
                      >
                        <Download data-icon="inline-start" />
                        {t.download.android.gmsCta}
                      </a>
                    </Button>
                    <span className="font-mono text-[11px] text-muted-foreground">
                      {release.assetNames.androidGmsApk}
                    </span>
                  </div>
                </div>

                <div className="surface-panel flex flex-col justify-between gap-5 rounded-[20px] p-6">
                  <div className="flex flex-col gap-2">
                    <div className="flex items-center justify-between gap-2">
                      <span className="inline-flex items-center gap-2.5 text-base font-semibold text-foreground">
                        <ShieldCheck className="size-4.5 text-emerald-400" />
                        {t.download.android.fossTitle}
                      </span>
                      <span className="font-mono text-[11px] text-muted-foreground">
                        dev.sonata.android.foss
                      </span>
                    </div>
                    <p className="text-sm text-muted-foreground">{t.download.android.fossDesc}</p>
                  </div>
                  <div className="flex flex-wrap items-center gap-3">
                    <Button variant="outline" asChild className="rounded-full">
                      <a
                        href={release.assets.androidFossApk}
                        target={release.isLive ? undefined : "_blank"}
                        rel="noopener noreferrer"
                      >
                        <Download data-icon="inline-start" />
                        {t.download.android.fossCta}
                      </a>
                    </Button>
                    <span className="font-mono text-[11px] text-muted-foreground">
                      {release.assetNames.androidFossApk}
                    </span>
                  </div>
                </div>
              </div>

              <div className="surface-panel flex flex-col gap-4 rounded-[20px] p-6">
                <h3 className="text-sm font-semibold text-foreground">
                  {t.download.android.obtainiumTitle}
                </h3>
                <div className="grid gap-4 md:grid-cols-2">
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
            </motion.div>
          )}

          {platform === "linux" && (
            <motion.div
              key="dl-linux"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.2 }}
              className="grid gap-5 lg:grid-cols-12"
            >
              <div className="surface-panel flex min-w-0 flex-col gap-4 rounded-[20px] p-6 lg:col-span-6">
                <div className="flex items-center justify-between gap-2">
                  <h3 className="text-base font-semibold text-foreground">
                    {t.download.linux.oneLinersTitle}
                  </h3>
                  <LinuxIcon size={18} />
                </div>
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

              <div className="surface-panel flex min-w-0 flex-col gap-4 rounded-[20px] p-6 lg:col-span-6">
                <div className="flex flex-col gap-1">
                  <h3 className="text-base font-semibold text-foreground">
                    {t.download.linux.packagesTitle}
                  </h3>
                  <p className="text-xs text-muted-foreground">{t.download.linux.packagesHint}</p>
                </div>

                <div className="grid gap-2.5 sm:grid-cols-2">
                  <Button asChild className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90">
                    <a
                      href={release.assets.linuxAppImage}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.linux.appImageLabel}
                    </a>
                  </Button>
                  <Button variant="outline" asChild className="rounded-full">
                    <a
                      href={release.assets.linuxDeb}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <DebianIcon size={15} />
                      {t.download.linux.debLabel}
                    </a>
                  </Button>
                  <Button variant="outline" asChild className="rounded-full">
                    <a
                      href={release.assets.linuxRpm}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <FedoraIcon size={15} />
                      {t.download.linux.rpmLabel}
                    </a>
                  </Button>
                  <Button variant="outline" asChild className="rounded-full">
                    <a
                      href={release.assets.linuxTarGz}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.linux.tarballLabel}
                    </a>
                  </Button>
                </div>

                <div className="flex flex-col gap-2 border-t border-border pt-3">
                  {t.download.linux.distros.map((item, idx) => (
                    <a
                      key={item.label}
                      href={item.href}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border bg-secondary/45 px-3.5 py-2 text-xs transition-colors hover:bg-secondary"
                    >
                      <span className="inline-flex items-center gap-2 font-medium text-foreground">
                        {distroIcons[idx]}
                        {item.label}
                      </span>
                      <span className="font-mono text-muted-foreground">{item.detail}</span>
                    </a>
                  ))}
                </div>
              </div>
            </motion.div>
          )}

          {platform === "macos" && (
            <motion.div
              key="dl-macos"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.2 }}
              className="surface-panel flex flex-col gap-5 rounded-[20px] p-6"
            >
              <div className="flex items-start justify-between gap-3">
                <div className="flex flex-col gap-1">
                  <h3 className="text-base font-semibold text-foreground">
                    {t.download.macos.title}
                  </h3>
                  <p className="text-sm text-muted-foreground">{t.download.macos.description}</p>
                </div>
                <AppleIcon size={20} />
              </div>

              <div className="flex flex-wrap gap-3">
                <Button asChild className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90">
                  <a
                    href={release.assets.macosDmg}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Download data-icon="inline-start" />
                    {t.download.macos.dmgLabel}
                  </a>
                </Button>
                <Button variant="outline" asChild className="rounded-full">
                  <a
                    href={release.assets.macosTarGz}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Download data-icon="inline-start" />
                    {t.download.macos.tarballLabel}
                  </a>
                </Button>
                <Button variant="outline" asChild className="rounded-full">
                  <a
                    href={release.assets.macosTuiTarGz}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Terminal data-icon="inline-start" className="text-emerald-400" />
                    {t.download.macos.tuiLabel}
                  </a>
                </Button>
              </div>

              <CommandBlock
                label={t.download.macos.brewLabel}
                command={macosBrewCmd}
                copyLabel={t.download.copyLabel}
                copiedLabel={t.download.copiedLabel}
                icon={<HomebrewIcon size={15} />}
              />
            </motion.div>
          )}

          {platform === "windows" && (
            <motion.div
              key="dl-windows"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.2 }}
              className="surface-panel flex flex-col gap-5 rounded-[20px] p-6"
            >
              <div className="flex items-start justify-between gap-3">
                <div className="flex flex-col gap-1">
                  <h3 className="text-base font-semibold text-foreground">
                    {t.download.windows.title}
                  </h3>
                  <p className="text-sm text-muted-foreground">{t.download.windows.description}</p>
                </div>
                <WindowsIcon size={19} />
              </div>

              <div className="flex flex-wrap gap-3">
                <Button asChild className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90">
                  <a
                    href={release.assets.windowsSetup}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Download data-icon="inline-start" />
                    {t.download.windows.setupLabel}
                  </a>
                </Button>
                <Button variant="outline" asChild className="rounded-full">
                  <a
                    href={release.assets.windowsMsi}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Download data-icon="inline-start" />
                    {t.download.windows.msiLabel}
                  </a>
                </Button>
                <Button variant="outline" asChild className="rounded-full">
                  <a
                    href={release.assets.windowsExe}
                    target={release.isLive ? undefined : "_blank"}
                    rel="noopener noreferrer"
                  >
                    <Download data-icon="inline-start" />
                    {t.download.windows.portableLabel}
                  </a>
                </Button>
              </div>
            </motion.div>
          )}

          {platform === "source" && (
            <motion.div
              key="dl-source"
              initial={{ opacity: 0, y: 6 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -6 }}
              transition={{ duration: 0.2 }}
              className="surface-panel flex flex-col gap-4 rounded-[20px] p-6"
            >
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-base font-semibold text-foreground">
                  {t.download.source.title}
                </h3>
                <RustIcon size={18} />
              </div>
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
            </motion.div>
          )}
        </AnimatePresence>
      </div>
    </section>
  );
}
