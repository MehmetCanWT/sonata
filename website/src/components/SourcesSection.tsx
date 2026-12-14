import { useState, type ReactNode } from "react";
import { Check, Cloud, DownloadCloud, HardDrive, Layers, Lock } from "lucide-react";
import {
  DeezerIcon,
  IconSquircle,
  JellyfinIcon,
  LocalFlacIcon,
  NavidromeIcon,
  QobuzIcon,
  SmbIcon,
  TidalIcon,
  WebDavIcon,
  YouTubeMusicIcon,
} from "@/components/BrandIcons";
import { Badge } from "@/components/ui/badge";
import type { LocalProtocolId, SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface SourcesSectionProps {
  t: SiteStrings;
}

const PROTOCOL_ICON: Record<
  LocalProtocolId,
  { icon: ReactNode; tint: string }
> = {
  local: {
    icon: <LocalFlacIcon size={20} />,
    tint: "border-emerald-400/30 bg-emerald-400/10 text-emerald-400",
  },
  jellyfin: {
    icon: <JellyfinIcon size={20} />,
    tint: "border-[#00A4DC]/30 bg-[#00A4DC]/10",
  },
  navidrome: {
    icon: <NavidromeIcon size={20} />,
    tint: "border-[#3B82F6]/30 bg-[#3B82F6]/10",
  },
  webdav: {
    icon: <WebDavIcon size={20} />,
    tint: "border-[#F59E0B]/30 bg-[#F59E0B]/10",
  },
  smb: {
    icon: <SmbIcon size={20} />,
    tint: "border-[#38BDF8]/30 bg-[#38BDF8]/10",
  },
};

export function SourcesSection({ t }: SourcesSectionProps) {
  const [personalOnly, setPersonalOnly] = useState(false);

  const pillars = [
    { data: t.sources.personalMode, icon: HardDrive },
    { data: t.sources.cloudSync, icon: Cloud },
    { data: t.sources.extensionSupport, icon: Layers },
    { data: t.sources.offlineSync, icon: DownloadCloud },
  ];

  return (
    <section
      id="sources"
      className="border-t border-border py-20 lg:py-28"
    >
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        <div className="flex flex-col gap-6 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-2xl flex-col gap-3">
            <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
              {t.sources.heading}
            </h2>
            <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
              {t.sources.lead}
            </p>
          </div>

          {/* Interactive Hardware Personal Only Toggle */}
          <button
            type="button"
            role="switch"
            aria-checked={personalOnly}
            onClick={() => setPersonalOnly((v) => !v)}
            className={cn(
              "bento-card flex w-full items-center justify-between gap-4 rounded-2xl px-5 py-3.5 text-left transition-all lg:w-auto",
              personalOnly && "border-emerald-400/50",
            )}
          >
            <div className="flex items-center gap-3">
              <IconSquircle
                tintClass={
                  personalOnly
                    ? "border-emerald-400/40 bg-emerald-500/15 text-emerald-400"
                    : "border-border bg-secondary text-muted-foreground"
                }
                className="size-10 rounded-xl"
              >
                <Lock className="size-4" />
              </IconSquircle>
              <div className="flex flex-col gap-0.5">
                <span className="text-xs font-semibold text-foreground">
                  {t.sources.personalToggleLabel}
                </span>
                <span
                  className={cn(
                    "font-mono text-[11px]",
                    personalOnly ? "text-emerald-400" : "text-muted-foreground",
                  )}
                >
                  {personalOnly ? t.sources.personalToggleOn : t.sources.personalToggleOff}
                </span>
              </div>
            </div>
            <span
              aria-hidden="true"
              className={cn(
                "relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors",
                personalOnly
                  ? "border-emerald-400/60 bg-emerald-500/25"
                  : "border-border bg-secondary",
              )}
            >
              <span
                className={cn(
                  "inline-block size-4 rounded-full transition-transform",
                  personalOnly
                    ? "translate-x-5.5 bg-emerald-400"
                    : "translate-x-1 bg-muted-foreground",
                )}
              />
            </span>
          </button>
        </div>

        {/* Cloud vs Personal Live Isolation Preview Bar */}
        <div className="flex flex-wrap items-center justify-between gap-4 rounded-2xl border border-border bg-secondary/40 px-5 py-3.5">
          <div className="flex flex-wrap items-center gap-2.5">
            <div
              className={cn(
                "flex items-center gap-2 transition-opacity duration-300",
                personalOnly ? "opacity-25 grayscale" : "opacity-100",
              )}
            >
              <IconSquircle className="size-9 rounded-xl">
                <DeezerIcon size={16} />
              </IconSquircle>
              <IconSquircle className="size-9 rounded-xl">
                <QobuzIcon size={16} className="text-[#38BDF8]" />
              </IconSquircle>
              <IconSquircle className="size-9 rounded-xl">
                <TidalIcon size={16} />
              </IconSquircle>
              <IconSquircle className="size-9 rounded-xl">
                <YouTubeMusicIcon size={16} />
              </IconSquircle>
            </div>
            <span className="font-mono text-xs text-muted-foreground">
              {personalOnly ? t.sources.cloudIsolatedBadge : t.sources.personalToggleHint}
            </span>
          </div>
          <Badge
            variant="outline"
            className={cn(
              "font-mono text-[11px]",
              personalOnly && "border-emerald-400/40 bg-emerald-500/10 text-emerald-400",
            )}
          >
            {t.sources.localActiveBadge}
          </Badge>
        </div>

        {/* 5-Tile Self-Hosted & Local Icon Bento Grid */}
        <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-5">
          {t.sources.protocols.map((protocol) => {
            const visual = PROTOCOL_ICON[protocol.id];
            return (
              <div
                key={protocol.id}
                className={cn(
                  "bento-card flex flex-col justify-between gap-4 rounded-[20px] p-5 transition-all",
                  personalOnly && "border-emerald-400/35",
                )}
              >
                <div className="flex items-start justify-between gap-2">
                  <IconSquircle tintClass={visual.tint}>{visual.icon}</IconSquircle>
                  <span className="rounded-md border border-border bg-secondary/70 px-2 py-0.5 font-mono text-[10px] text-muted-foreground">
                    {protocol.transport.split(" ")[0]}
                  </span>
                </div>
                <div className="flex flex-col gap-1.5">
                  <h3 className="text-base font-semibold leading-snug text-foreground lg:min-h-[2.75rem]">
                    {protocol.name}
                  </h3>
                  <p className="font-mono text-[11px] text-muted-foreground">
                    {protocol.transport}
                  </p>
                  <p className="pt-1 text-xs leading-relaxed text-muted-foreground">
                    {protocol.features}
                  </p>
                </div>
              </div>
            );
          })}
        </div>

        <div className="grid gap-5 md:grid-cols-2">
          {pillars.map(({ data, icon: Icon }) => (
            <div
              key={data.title}
              className="bento-card flex flex-col justify-between gap-5 rounded-[24px] p-6"
            >
              <div className="flex flex-col gap-2">
                <div className="flex items-center justify-between gap-2">
                  <Badge variant="outline" className="font-mono text-[11px]">
                    {data.badge}
                  </Badge>
                  <Icon className="size-4 text-muted-foreground" />
                </div>
                <h3 className="text-lg font-semibold text-foreground">{data.title}</h3>
                <p className="text-sm leading-relaxed text-muted-foreground">
                  {data.description}
                </p>
              </div>
              <div className="flex flex-col gap-2">
                {data.points.map((point) => (
                  <div key={point} className="flex items-start gap-2.5 text-sm">
                    <Check className="mt-0.5 size-4 shrink-0 text-emerald-400" />
                    <span className="text-muted-foreground">{point}</span>
                  </div>
                ))}
              </div>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}
