import { useState, type ReactNode } from "react";
import { Check, HardDrive, Lock, Radio, ShieldCheck, Terminal, Wifi } from "lucide-react";
import { AnimatePresence, motion } from "motion/react";
import {
  AndroidAutoIcon,
  AndroidIcon,
  AppleIcon,
  DeezerIcon,
  DiscordIcon,
  IconSquircle,
  LastFmIcon,
  LinuxIcon,
  ListenBrainzIcon,
  LosslessWaveIcon,
  QobuzIcon,
  RustIcon,
  TidalIcon,
  WearOsIcon,
  YouTubeMusicIcon,
} from "@/components/BrandIcons";
import { Badge } from "@/components/ui/badge";
import type { ProviderId, SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface BentoShowcaseSectionProps {
  t: SiteStrings;
}

const EASE_APPLE: [number, number, number, number] = [0.22, 1, 0.36, 1];

const PROVIDER_ICONS: Record<
  ProviderId,
  { icon: ReactNode; tint: string }
> = {
  deezer: {
    icon: <DeezerIcon size={22} />,
    tint: "border-[#A238FF]/30 bg-[#A238FF]/10 text-[#A238FF]",
  },
  qobuz: {
    icon: <QobuzIcon size={22} className="text-[#38BDF8]" />,
    tint: "border-[#38BDF8]/30 bg-[#38BDF8]/10 text-[#38BDF8]",
  },
  tidal: {
    icon: <TidalIcon size={22} className="text-foreground" />,
    tint: "border-border-strong bg-white/[0.06] text-foreground",
  },
  ytm: {
    icon: <YouTubeMusicIcon size={22} />,
    tint: "border-[#FF0033]/30 bg-[#FF0033]/10 text-[#FF0033]",
  },
};

export function BentoShowcaseSection({ t }: BentoShowcaseSectionProps) {
  const [selectedProvider, setSelectedProvider] = useState<ProviderId>("deezer");
  const [enabledRoles, setEnabledRoles] = useState<boolean[]>([true, true, true, false]);
  const [selectedLyricsSource, setSelectedLyricsSource] = useState(0);

  const activeProvider =
    t.bento.providersTile.providers.find((p) => p.id === selectedProvider) ??
    t.bento.providersTile.providers[0];

  const toggleRole = (idx: number) => {
    setEnabledRoles((prev) => prev.map((v, i) => (i === idx ? !v : v)));
  };

  return (
    <section id="showcase" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-12 px-6">
        <div className="flex max-w-2xl flex-col gap-3">
          <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
            {t.bento.heading}
          </h2>
          <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
            {t.bento.lead}
          </p>
        </div>

        {/* Asymmetric 12-col Sculptural Bento Grid */}
        <div className="grid grid-cols-1 gap-5 lg:grid-cols-12">
          {/* Tile A (7 cols): Interactive 4-Provider Native Dock */}
          <div className="bento-card flex flex-col justify-between gap-6 rounded-[24px] p-6 sm:p-7 lg:col-span-7">
            <div className="flex flex-wrap items-start justify-between gap-3">
              <div className="flex flex-col gap-1.5">
                <h3 className="text-xl font-semibold tracking-tight text-foreground">
                  {t.bento.providersTile.title}
                </h3>
                <p className="text-sm text-muted-foreground">
                  {t.bento.providersTile.subtitle}
                </p>
              </div>
              <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-400/25 bg-emerald-500/10 px-3 py-1 text-[11px] font-medium text-emerald-400">
                <Lock className="size-3" />
                {t.bento.providersTile.isolationBadge}
              </span>
            </div>

            <div className="grid grid-cols-2 gap-3">
              {t.bento.providersTile.providers.map((prov) => {
                const isSelected = prov.id === activeProvider.id;
                const visual = PROVIDER_ICONS[prov.id];
                return (
                  <button
                    key={prov.id}
                    type="button"
                    onClick={() => setSelectedProvider(prov.id)}
                    className={cn(
                      "relative flex items-center gap-3.5 rounded-2xl border p-4 text-left transition-all",
                      isSelected
                        ? "border-border-strong bg-secondary/90"
                        : "border-border bg-secondary/35 opacity-75 hover:opacity-100",
                    )}
                  >
                    {isSelected && (
                      <motion.span
                        layoutId="provider-focus"
                        transition={{ type: "spring", stiffness: 360, damping: 32 }}
                        className="pointer-events-none absolute inset-0 rounded-2xl ring-1 ring-inset ring-foreground/25"
                      />
                    )}
                    <IconSquircle tintClass={visual.tint}>
                      {visual.icon}
                    </IconSquircle>
                    <div className="flex min-w-0 flex-col gap-0.5">
                      <span className="text-sm font-semibold text-foreground">
                        {prov.name}
                      </span>
                      <span className="font-mono text-[11px] text-muted-foreground">
                        {prov.codec}
                      </span>
                    </div>
                  </button>
                );
              })}
            </div>

            {/* Recessed Hardware Session Readout */}
            <div className="hardware-panel rounded-2xl p-4 sm:p-5 text-[#f5f5f7]">
              <AnimatePresence mode="wait">
                <motion.div
                  key={activeProvider.id}
                  initial={{ opacity: 0, y: 6 }}
                  animate={{ opacity: 1, y: 0 }}
                  exit={{ opacity: 0, y: -6 }}
                  transition={{ duration: 0.2, ease: EASE_APPLE }}
                  className="flex flex-col gap-3"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex items-center gap-2.5">
                      {PROVIDER_ICONS[activeProvider.id].icon}
                      <span className="text-sm font-semibold text-white">
                        {activeProvider.name}
                      </span>
                      <span className="rounded-md border border-white/15 bg-white/[0.06] px-2 py-0.5 font-mono text-[11px] text-zinc-200">
                        {activeProvider.tier}
                      </span>
                    </div>
                    <span className="inline-flex items-center gap-1.5 font-mono text-[11px] text-emerald-400">
                      <LosslessWaveIcon size={16} />
                      {activeProvider.codec}
                    </span>
                  </div>
                  <p className="text-xs leading-relaxed text-zinc-400">
                    {activeProvider.detail}
                  </p>
                  <div className="flex flex-wrap items-center justify-between gap-2 border-t border-white/10 pt-2.5 font-mono text-[11px] text-zinc-400">
                    <span>{t.bento.providersTile.syncedLabel}</span>
                    <span className="text-zinc-200">{activeProvider.synced}</span>
                  </div>
                </motion.div>
              </AnimatePresence>
            </div>
          </div>

          {/* Tile B (5 cols): Modular Extension Support & Instant Lossless Upgrade */}
          <div className="bento-card flex flex-col justify-between gap-5 rounded-[24px] p-6 sm:p-7 lg:col-span-5">
            <div className="flex flex-col gap-1.5">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-xl font-semibold tracking-tight text-foreground">
                  {t.bento.extensionsTile.title}
                </h3>
                <IconSquircle
                  tintClass="border-[#F74C00]/30 bg-[#F74C00]/10"
                  className="size-9 rounded-xl"
                >
                  <RustIcon size={16} />
                </IconSquircle>
              </div>
              <p className="text-sm text-muted-foreground">
                {t.bento.extensionsTile.subtitle}
              </p>
            </div>

            {/* Mid-track swap hardware indicator */}
            <div className="hardware-panel flex flex-col gap-3 rounded-2xl p-4 text-[#f5f5f7]">
              <div className="flex items-center justify-between gap-2">
                <span className="rounded border border-white/10 bg-white/[0.04] px-2 py-0.5 font-mono text-[11px] text-zinc-500 line-through">
                  {t.bento.extensionsTile.beforeTier}
                </span>
                <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-400/30 bg-emerald-500/15 px-2.5 py-0.5 font-mono text-[11px] font-semibold text-emerald-300">
                  <LosslessWaveIcon size={15} />
                  {t.bento.extensionsTile.afterTier}
                </span>
              </div>

              <div className="relative h-2 overflow-hidden rounded-full bg-white/10">
                <div className="flex h-full w-full">
                  <div className="h-full w-[42%] bg-zinc-600" />
                  <div className="h-full w-[58%] bg-gradient-to-r from-[#6873f5] to-[#34d399]" />
                </div>
                <span
                  aria-hidden="true"
                  className="absolute top-0 bottom-0 left-[42%] w-1 -translate-x-1/2 rounded-full bg-white shadow-[0_0_8px_#fff]"
                />
              </div>

              <div className="flex items-center justify-between font-mono text-[11px] text-zinc-400">
                <span>{t.bento.extensionsTile.timestamp}</span>
                <span className="text-emerald-400">FLAC ✓</span>
              </div>
            </div>

            {/* Interactive clickable role switches */}
            <div className="grid grid-cols-2 gap-2.5">
              {t.bento.extensionsTile.roles.map((role, idx) => {
                const active = enabledRoles[idx] ?? true;
                return (
                  <button
                    key={role}
                    type="button"
                    onClick={() => toggleRole(idx)}
                    className={cn(
                      "flex items-center justify-between rounded-xl border px-3 py-2.5 text-left text-xs font-medium transition-all",
                      active
                        ? "border-border-strong bg-secondary text-foreground"
                        : "border-border bg-secondary/30 text-muted-foreground opacity-65",
                    )}
                  >
                    <span>{role}</span>
                    <span
                      className={cn(
                        "size-2 rounded-full transition-colors",
                        active ? "bg-emerald-400 shadow-[0_0_8px_#34d399]" : "bg-zinc-600",
                      )}
                    />
                  </button>
                );
              })}
            </div>

            <div className="flex items-center justify-between border-t border-border pt-3 font-mono text-[11px] text-muted-foreground">
              <span>{t.bento.extensionsTile.sandboxBadge}</span>
              <span className="text-foreground">CENC · SHA-256</span>
            </div>
          </div>

          {/* Tile C (5 cols): 60 FPS Word-Synced Lyrics */}
          <div className="bento-card flex flex-col justify-between gap-5 rounded-[24px] p-6 sm:p-7 lg:col-span-5">
            <div className="flex flex-col gap-1.5">
              <h3 className="text-xl font-semibold tracking-tight text-foreground">
                {t.bento.lyricsTile.title}
              </h3>
              <p className="text-sm text-muted-foreground">
                {t.bento.lyricsTile.subtitle}
              </p>
            </div>

            <div className="flex flex-wrap gap-1.5">
              {t.bento.lyricsTile.providers.map((prov, idx) => {
                const active = selectedLyricsSource === idx;
                return (
                  <button
                    key={prov}
                    type="button"
                    onClick={() => setSelectedLyricsSource(idx)}
                    className={cn(
                      "rounded-full border px-3 py-1 font-mono text-[11px] font-medium transition-colors",
                      active
                        ? "border-foreground bg-primary text-primary-foreground"
                        : "border-border bg-secondary/50 text-muted-foreground hover:text-foreground",
                    )}
                  >
                    {prov}
                  </button>
                );
              })}
            </div>

            <div className="hardware-panel flex flex-col gap-2.5 rounded-2xl p-4 text-[#f5f5f7]">
              <div className="flex items-center justify-between border-b border-white/10 pb-2 font-mono text-[10px] text-zinc-400">
                <span>60 FPS · TTML / YRC / KRC</span>
                <span className="text-[#8c95ff]">
                  {t.bento.lyricsTile.providers[selectedLyricsSource]}
                </span>
              </div>
              {t.bento.lyricsTile.lines.map((line, i) => (
                <div
                  key={line.time}
                  className={cn(
                    "flex flex-col gap-0.5 rounded-xl px-3 py-2 transition-all",
                    i === 1 ? "bg-white/[0.08] opacity-100" : "opacity-45",
                  )}
                >
                  <div className="flex items-center gap-2.5">
                    <span className="font-mono text-[11px] text-[#8c95ff] tabular-nums">
                      {line.time}
                    </span>
                    <span className="text-xs font-semibold text-white">{line.text}</span>
                  </div>
                  <span className="pl-11 text-[11px] text-zinc-400">{line.translation}</span>
                </div>
              ))}
            </div>
          </div>

          {/* Tile D (7 cols): Connected Ecosystem & Smart Offline Sync */}
          <div className="bento-card flex flex-col justify-between gap-6 rounded-[24px] p-6 sm:p-7 lg:col-span-7">
            <div className="flex flex-wrap items-start justify-between gap-3">
              <div className="flex flex-col gap-1">
                <h3 className="text-xl font-semibold tracking-tight text-foreground">
                  {t.bento.ecosystemTile.connectTitle}
                </h3>
                <span className="font-mono text-xs text-muted-foreground">
                  {t.bento.ecosystemTile.connectBadge}
                </span>
              </div>
              <div className="flex items-center gap-2">
                <IconSquircle className="size-9 rounded-xl">
                  <AndroidAutoIcon size={16} />
                </IconSquircle>
                <IconSquircle className="size-9 rounded-xl">
                  <WearOsIcon size={16} />
                </IconSquircle>
                <IconSquircle className="size-9 rounded-xl">
                  <DiscordIcon size={16} />
                </IconSquircle>
                <IconSquircle className="size-9 rounded-xl">
                  <LastFmIcon size={16} />
                </IconSquircle>
                <IconSquircle className="size-9 rounded-xl">
                  <ListenBrainzIcon size={16} />
                </IconSquircle>
              </div>
            </div>

            {/* Connected device nodes */}
            <div className="grid gap-3 sm:grid-cols-3">
              {t.bento.ecosystemTile.nodes.map((node) => (
                <div
                  key={node.id}
                  className="flex items-center gap-3 rounded-2xl border border-border bg-secondary/50 p-3.5"
                >
                  <IconSquircle className="size-10 rounded-xl">
                    {node.id === "android" && <AndroidIcon size={18} />}
                    {node.id === "desktop" && (
                      <div className="flex items-center gap-1">
                        <LinuxIcon size={13} />
                        <AppleIcon size={13} className="text-foreground" />
                      </div>
                    )}
                    {node.id === "tui" && <Terminal className="size-4 text-emerald-400" />}
                  </IconSquircle>
                  <div className="flex min-w-0 flex-col gap-0.5">
                    <span className="truncate text-xs font-semibold text-foreground">
                      {node.name}
                    </span>
                    <span className="inline-flex items-center gap-1 text-[11px] text-emerald-400">
                      <Radio className="size-3" />
                      {node.status}
                    </span>
                  </div>
                </div>
              ))}
            </div>

            {/* Smart Offline Sync Gauge */}
            <div className="hardware-panel flex flex-col gap-3 rounded-2xl p-4 sm:p-5 text-[#f5f5f7]">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <HardDrive className="size-4 text-[#8c95ff]" />
                  <span className="text-xs font-semibold text-white">
                    {t.bento.ecosystemTile.offlineTitle}
                  </span>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Badge variant="outline" className="border-white/15 bg-white/[0.05] font-mono text-[10px] text-zinc-200">
                    <Wifi className="size-3" />
                    {t.bento.ecosystemTile.offlineSchedule}
                  </Badge>
                  <Badge variant="outline" className="border-emerald-400/30 bg-emerald-500/15 font-mono text-[10px] text-emerald-300">
                    <Check className="size-3" />
                    {t.bento.ecosystemTile.offlineAutoFlac}
                  </Badge>
                </div>
              </div>

              <div className="flex items-center gap-3">
                <div className="h-2 flex-1 overflow-hidden rounded-full bg-white/10">
                  <div className="h-full w-[42%] rounded-full bg-gradient-to-r from-white via-[#8c95ff] to-emerald-400" />
                </div>
                <span className="font-mono text-xs text-zinc-300 tabular-nums">
                  {t.bento.ecosystemTile.offlineBudget}
                </span>
              </div>

              <div className="flex items-center justify-between font-mono text-[11px] text-zinc-400">
                <span className="inline-flex items-center gap-1.5">
                  <ShieldCheck className="size-3.5 text-emerald-400" />
                  {t.bento.extensionsTile.afterTier}
                </span>
                <span className="text-zinc-300">1–20 GB</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
