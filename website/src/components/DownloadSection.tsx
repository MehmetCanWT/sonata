import { useState, type ReactNode } from "react";
import {
  ArrowUpRight,
  Check,
  Copy,
  Download,
  ShieldCheck,
  Terminal,
} from "lucide-react";
import { AnimatePresence, motion } from "motion/react";
import {
  AndroidIcon,
  AppleIcon,
  ArchIcon,
  DebianIcon,
  FedoraIcon,
  FlatpakIcon,
  HomebrewIcon,
  IconSquircle,
  LinuxIcon,
  NixOsIcon,
  RustIcon,
  WindowsIcon,
} from "@/components/BrandIcons";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Separator } from "@/components/ui/separator";
import type { PlatformId, SiteStrings } from "@/i18n";
import { detectPlatform, type ReleaseInfo } from "@/lib/release";
import { cn } from "@/lib/utils";

interface DownloadSectionProps {
  t: SiteStrings;
  release: ReleaseInfo;
}

const EASE_APPLE: [number, number, number, number] = [0.22, 1, 0.36, 1];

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
      <div className="flex flex-wrap items-center justify-between gap-2">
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
        >
          {copied ? (
            <Check data-icon="inline-start" />
          ) : (
            <Copy data-icon="inline-start" />
          )}
          {copied ? copiedLabel : copyLabel}
        </Button>
      </div>
      <pre className="hardware-panel max-w-full overflow-x-auto rounded-xl px-4 py-3 font-mono text-xs leading-relaxed text-[#f5f5f7]">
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
    <ArchIcon key="arch" size={18} />,
    <NixOsIcon key="nix" size={18} />,
    <FlatpakIcon key="flatpak" size={18} />,
  ];

  return (
    <section id="download" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-wrap items-end justify-between gap-4">
          <div className="flex max-w-2xl flex-col gap-3">
            <div className="flex flex-wrap items-center gap-3">
              <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
                {t.download.heading}
              </h2>
              <a
                href={release.releaseUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex rounded-full transition-opacity hover:opacity-80"
              >
                <Badge variant="outline" className="rounded-full font-mono text-xs">
                  {release.tag}
                </Badge>
              </a>
            </div>
            <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
              {t.download.lead}
            </p>
          </div>

          <div className="flex flex-wrap items-center gap-2.5">
            <Button variant="outline" asChild className="rounded-full">
              <a
                href={release.checksumsUrl}
                target="_blank"
                rel="noopener noreferrer"
              >
                {t.download.checksumsLabel}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
            <Button variant="ghost" asChild className="rounded-full">
              <a
                href={release.allReleasesUrl}
                target="_blank"
                rel="noopener noreferrer"
              >
                {t.download.allReleasesLabel}
                <ArrowUpRight data-icon="inline-end" />
              </a>
            </Button>
          </div>
        </div>

        <div
          role="tablist"
          aria-label={t.download.heading}
          className="inline-flex w-fit flex-wrap items-center gap-1 rounded-full border border-border bg-secondary/70 p-1.5"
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
                  "relative inline-flex min-h-10 items-center gap-2 rounded-full px-4 py-2 text-sm font-medium transition-colors",
                  selected ? "text-foreground" : "text-muted-foreground hover:text-foreground",
                )}
              >
                {selected && (
                  <motion.span
                    layoutId="download-tab-pill"
                    transition={{ type: "spring", stiffness: 360, damping: 32 }}
                    className="absolute inset-0 rounded-full border border-border-strong bg-card shadow-xs"
                  />
                )}
                <span className="relative z-10 inline-flex items-center gap-2">
                  {tab.icon}
                  {tab.label}
                </span>
              </button>
            );
          })}
        </div>

        <AnimatePresence mode="wait">
          {platform === "android" && (
            <motion.div
              key="dl-android"
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -10 }}
              transition={{ duration: 0.24, ease: EASE_APPLE }}
              className="flex flex-col gap-5"
            >
              <div className="bento-card flex flex-col gap-6 rounded-[24px] p-6 sm:p-7">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="text-xl font-semibold text-foreground">
                      {t.download.android.title}
                    </h3>
                    <p className="max-w-3xl text-sm text-muted-foreground">
                      {t.download.android.description}
                    </p>
                  </div>
                  <IconSquircle className="size-11 rounded-xl border-[#3DDC84]/30 bg-[#3DDC84]/10">
                    <AndroidIcon size={20} />
                  </IconSquircle>
                </div>

                <div className="grid gap-4 md:grid-cols-2">
                  <div className="flex flex-col justify-between gap-5 rounded-2xl border border-border-strong bg-secondary/55 p-5">
                    <div className="flex flex-col gap-2.5">
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2.5">
                          <IconSquircle className="size-9 rounded-xl border-[#3DDC84]/30 bg-[#3DDC84]/10">
                            <AndroidIcon size={17} />
                          </IconSquircle>
                          <h4 className="text-base font-semibold text-foreground">
                            {t.download.android.gmsCard.title}
                          </h4>
                        </div>
                        <Badge variant="outline" className="font-mono text-[11px]">
                          {t.download.android.gmsCard.badge}
                        </Badge>
                      </div>
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {t.download.android.gmsCard.description}
                      </p>
                    </div>
                    <div className="flex flex-wrap items-center gap-3">
                      <Button
                        size="lg"
                        asChild
                        className="rounded-full bg-primary font-semibold text-primary-foreground shadow-[inset_0_1px_0_rgba(255,255,255,0.4)] hover:bg-primary/90"
                      >
                        <a
                          href={release.assets.androidGmsApk}
                          target={release.isLive ? undefined : "_blank"}
                          rel="noopener noreferrer"
                        >
                          <Download data-icon="inline-start" />
                          {t.download.android.gmsCard.cta}
                        </a>
                      </Button>
                      <span className="font-mono text-[11px] text-muted-foreground">
                        {release.assetNames.androidGmsApk}
                      </span>
                    </div>
                  </div>

                  <div className="flex flex-col justify-between gap-5 rounded-2xl border border-border bg-secondary/35 p-5">
                    <div className="flex flex-col gap-2.5">
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2.5">
                          <IconSquircle className="size-9 rounded-xl border-emerald-400/30 bg-emerald-500/10 text-emerald-400">
                            <ShieldCheck className="size-4" />
                          </IconSquircle>
                          <h4 className="text-base font-semibold text-foreground">
                            {t.download.android.fossCard.title}
                          </h4>
                        </div>
                        <Badge variant="outline" className="font-mono text-[11px]">
                          {t.download.android.fossCard.badge}
                        </Badge>
                      </div>
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {t.download.android.fossCard.description}
                      </p>
                    </div>
                    <div className="flex flex-wrap items-center gap-3">
                      <Button size="lg" variant="outline" asChild className="rounded-full">
                        <a
                          href={release.assets.androidFossApk}
                          target={release.isLive ? undefined : "_blank"}
                          rel="noopener noreferrer"
                        >
                          <Download data-icon="inline-start" />
                          {t.download.android.fossCard.cta}
                        </a>
                      </Button>
                      <span className="font-mono text-[11px] text-muted-foreground">
                        {release.assetNames.androidFossApk}
                      </span>
                    </div>
                  </div>
                </div>

                <p className="border-t border-border pt-4 text-xs text-muted-foreground">
                  {t.download.android.updaterNote}
                </p>
              </div>

              <div className="bento-card flex flex-col gap-4 rounded-[24px] p-6">
                <h3 className="text-base font-semibold text-foreground">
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
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -10 }}
              transition={{ duration: 0.24, ease: EASE_APPLE }}
              className="grid gap-5 lg:grid-cols-12"
            >
              <div className="bento-card flex min-w-0 flex-col gap-5 rounded-[24px] p-6 lg:col-span-6">
                <div className="flex items-center justify-between gap-2">
                  <h3 className="text-lg font-semibold text-foreground">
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

              <div className="bento-card flex min-w-0 flex-col gap-5 rounded-[24px] p-6 lg:col-span-6">
                <div className="flex flex-col gap-1">
                  <h3 className="text-lg font-semibold text-foreground">
                    {t.download.linux.packagesTitle}
                  </h3>
                  <p className="text-xs text-muted-foreground">
                    {t.download.linux.packagesNote} {t.download.linux.tuiFlagHint}
                  </p>
                </div>

                <div className="grid gap-3 sm:grid-cols-2">
                  <Button
                    asChild
                    className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90"
                  >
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

                <Separator />

                <div className="flex flex-col gap-2">
                  <span className="text-xs font-medium text-muted-foreground">
                    {t.download.linux.distrosLabel}
                  </span>
                  <div className="flex flex-col gap-2">
                    {t.download.linux.distrosItems.map((item, idx) => (
                      <a
                        key={item.label}
                        href={item.href}
                        target="_blank"
                        rel="noopener noreferrer"
                        className="flex min-h-11 flex-wrap items-center justify-between gap-2 rounded-xl border border-border bg-secondary/45 px-3.5 py-2 text-sm transition-colors hover:bg-secondary"
                      >
                        <span className="inline-flex items-center gap-2.5 font-medium text-foreground">
                          {distroIcons[idx]}
                          {item.label}
                        </span>
                        <span className="font-mono text-xs text-muted-foreground">
                          {item.detail}
                        </span>
                      </a>
                    ))}
                  </div>
                </div>
              </div>
            </motion.div>
          )}

          {platform === "macos" && (
            <motion.div
              key="dl-macos"
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -10 }}
              transition={{ duration: 0.24, ease: EASE_APPLE }}
            >
              <div className="bento-card flex flex-col gap-6 rounded-[24px] p-6 sm:p-7">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="text-xl font-semibold text-foreground">
                      {t.download.macos.title}
                    </h3>
                    <p className="max-w-2xl text-sm text-muted-foreground">
                      {t.download.macos.description}
                    </p>
                  </div>
                  <IconSquircle className="size-11 rounded-xl">
                    <AppleIcon size={20} />
                  </IconSquircle>
                </div>

                <div className="flex flex-wrap gap-3">
                  <Button
                    size="lg"
                    asChild
                    className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90"
                  >
                    <a
                      href={release.assets.macosDmg}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.macos.dmgLabel}
                    </a>
                  </Button>
                  <Button variant="outline" size="lg" asChild className="rounded-full">
                    <a
                      href={release.assets.macosTarGz}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.macos.tarballLabel}
                    </a>
                  </Button>
                  <Button variant="outline" size="lg" asChild className="rounded-full">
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

                <p className="border-t border-border pt-4 text-xs text-muted-foreground">
                  {t.download.macos.requirementsNote}
                </p>
              </div>
            </motion.div>
          )}

          {platform === "windows" && (
            <motion.div
              key="dl-windows"
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -10 }}
              transition={{ duration: 0.24, ease: EASE_APPLE }}
            >
              <div className="bento-card flex flex-col gap-6 rounded-[24px] p-6 sm:p-7">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="text-xl font-semibold text-foreground">
                      {t.download.windows.title}
                    </h3>
                    <p className="max-w-2xl text-sm text-muted-foreground">
                      {t.download.windows.description}
                    </p>
                  </div>
                  <IconSquircle className="size-11 rounded-xl border-[#00A4EF]/30 bg-[#00A4EF]/10">
                    <WindowsIcon size={19} />
                  </IconSquircle>
                </div>

                <div className="flex flex-wrap gap-3">
                  <Button
                    size="lg"
                    asChild
                    className="rounded-full bg-primary font-semibold text-primary-foreground hover:bg-primary/90"
                  >
                    <a
                      href={release.assets.windowsSetup}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.windows.setupLabel}
                    </a>
                  </Button>
                  <Button variant="outline" size="lg" asChild className="rounded-full">
                    <a
                      href={release.assets.windowsMsi}
                      target={release.isLive ? undefined : "_blank"}
                      rel="noopener noreferrer"
                    >
                      <Download data-icon="inline-start" />
                      {t.download.windows.msiLabel}
                    </a>
                  </Button>
                  <Button variant="outline" size="lg" asChild className="rounded-full">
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

                <p className="border-t border-border pt-4 text-xs text-muted-foreground">
                  {t.download.windows.requirementsNote}
                </p>
              </div>
            </motion.div>
          )}

          {platform === "source" && (
            <motion.div
              key="dl-source"
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -10 }}
              transition={{ duration: 0.24, ease: EASE_APPLE }}
            >
              <div className="bento-card flex flex-col gap-5 rounded-[24px] p-6 sm:p-7">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="text-xl font-semibold text-foreground">
                      {t.download.source.title}
                    </h3>
                    <p className="max-w-2xl text-sm text-muted-foreground">
                      {t.download.source.description}
                    </p>
                  </div>
                  <IconSquircle className="size-11 rounded-xl border-[#F74C00]/30 bg-[#F74C00]/10">
                    <RustIcon size={20} />
                  </IconSquircle>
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
              </div>
            </motion.div>
          )}
        </AnimatePresence>
      </div>
    </section>
  );
}
