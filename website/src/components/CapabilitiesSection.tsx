import { useState } from "react";
import { Layers, Lock } from "lucide-react";
import {
  DeezerIcon,
  JellyfinIcon,
  LocalFlacIcon,
  NavidromeIcon,
  QobuzIcon,
  RustIcon,
  SmbIcon,
  TidalIcon,
  WebDavIcon,
  YouTubeMusicIcon,
} from "@/components/BrandIcons";
import type { SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface CapabilitiesSectionProps {
  t: SiteStrings;
}

export function CapabilitiesSection({ t }: CapabilitiesSectionProps) {
  const [personalOnly, setPersonalOnly] = useState(false);

  const streamingSources = [
    { name: "Deezer", spec: "24-bit / 192 kHz", icon: <DeezerIcon size={18} /> },
    { name: "Qobuz", spec: "24-bit / 192 kHz", icon: <QobuzIcon size={18} className="text-[#38BDF8]" /> },
    { name: "Tidal", spec: "Hi-Res FLAC", icon: <TidalIcon size={17} /> },
    { name: "YouTube Music", spec: "Opus 774 / AAC", icon: <YouTubeMusicIcon size={18} /> },
  ];

  const localSources = [
    { name: "Local FLAC", spec: "SAF / Tags", icon: <LocalFlacIcon size={18} /> },
    { name: "Jellyfin", spec: "REST API", icon: <JellyfinIcon size={18} /> },
    { name: "Navidrome", spec: "OpenSubsonic", icon: <NavidromeIcon size={18} /> },
    { name: "WebDAV", spec: "HTTPS", icon: <WebDavIcon size={18} /> },
    { name: "SMB2 / SMB3", spec: "LAN Share", icon: <SmbIcon size={18} /> },
  ];

  return (
    <section id="capabilities" className="border-t border-border py-18 lg:py-24">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-10 px-6">
        {/* Heading + interactive Personal Only Mode switch */}
        <div className="flex flex-col gap-5 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-2xl flex-col gap-2.5">
            <h2 className="text-3xl font-bold tracking-[-0.03em] text-foreground sm:text-4xl">
              {t.capabilities.heading}
            </h2>
            <p className="text-sm leading-relaxed text-muted-foreground sm:text-base">
              {t.capabilities.lead}
            </p>
          </div>

          <button
            type="button"
            role="switch"
            aria-checked={personalOnly}
            onClick={() => setPersonalOnly((v) => !v)}
            className={cn(
              "surface-panel inline-flex items-center justify-between gap-4 rounded-2xl px-4 py-3 text-left transition-colors",
              personalOnly && "border-mint/55",
            )}
          >
            <div className="flex items-center gap-3">
              <Lock
                className={cn(
                  "size-4 shrink-0 transition-colors",
                  personalOnly ? "text-mint" : "text-muted-foreground",
                )}
              />
              <div className="flex flex-col">
                <span className="text-xs font-semibold text-foreground">
                  {t.capabilities.personalModeLabel}
                </span>
                <span
                  className={cn(
                    "font-mono text-[11px]",
                    personalOnly ? "text-mint" : "text-muted-foreground",
                  )}
                >
                  {personalOnly
                    ? t.capabilities.personalModeOn
                    : t.capabilities.personalModeOff}
                </span>
              </div>
            </div>
            <span
              aria-hidden="true"
              className={cn(
                "relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors",
                personalOnly
                  ? "border-mint/60 bg-mint/25"
                  : "border-border bg-secondary",
              )}
            >
              <span
                className={cn(
                  "inline-block size-4 rounded-full transition-transform",
                  personalOnly
                    ? "translate-x-5.5 bg-mint"
                    : "translate-x-1 bg-muted-foreground",
                )}
              />
            </span>
          </button>
        </div>

        {/* Native Sources + Self-Hosted + .sflx Extensions Strip */}
        <div className="surface-panel flex flex-col divide-y divide-border rounded-[20px]">
          <div className="grid gap-6 p-5 sm:p-6 lg:grid-cols-12">
            <div className="flex flex-col gap-3 lg:col-span-6">
              <span className="text-xs font-medium text-muted-foreground">
                {t.capabilities.streamingLabel}
              </span>
              <div
                className={cn(
                  "grid grid-cols-2 gap-2.5 transition-opacity duration-200",
                  personalOnly && "opacity-30 grayscale",
                )}
              >
                {streamingSources.map((src) => (
                  <div
                    key={src.name}
                    className="flex items-center gap-3 rounded-xl border border-border bg-secondary/50 px-3.5 py-2.5"
                  >
                    {src.icon}
                    <div className="flex min-w-0 flex-col">
                      <span className="truncate text-xs font-semibold text-foreground">
                        {src.name}
                      </span>
                      <span className="font-mono text-[11px] text-muted-foreground">
                        {src.spec}
                      </span>
                    </div>
                  </div>
                ))}
              </div>
            </div>

            <div className="flex flex-col gap-3 lg:col-span-6">
              <span className="text-xs font-medium text-muted-foreground">
                {t.capabilities.localLabel}
              </span>
              <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-3">
                {localSources.map((src) => (
                  <div
                    key={src.name}
                    className={cn(
                      "flex items-center gap-2.5 rounded-xl border border-border bg-secondary/50 px-3 py-2.5 transition-colors",
                      personalOnly && "border-mint/45",
                    )}
                  >
                    {src.icon}
                    <div className="flex min-w-0 flex-col">
                      <span className="truncate text-xs font-semibold text-foreground">
                        {src.name}
                      </span>
                      <span className="font-mono text-[10px] text-muted-foreground">
                        {src.spec}
                      </span>
                    </div>
                  </div>
                ))}
              </div>
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3.5 sm:px-6">
            <div className="flex items-center gap-2.5 text-xs font-semibold text-foreground">
              <Layers className="size-4 text-mint" />
              <span>{t.capabilities.extensionsLabel}</span>
            </div>
            <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
              <RustIcon size={14} />
              <span>{t.capabilities.extensionsNote}</span>
            </div>
          </div>
        </div>

        {/* Hairline Editorial Specification Grid (No Card Soup) */}
        <div className="grid border-t border-border md:grid-cols-2">
          {t.capabilities.rows.map((row, idx) => (
            <div
              key={row.title}
              className={cn(
                "flex flex-col gap-2 border-b border-border py-6",
                idx % 2 === 0 ? "md:pr-8 md:border-r" : "md:pl-8",
              )}
            >
              <div className="flex items-center justify-between gap-3">
                <h3 className="text-base font-semibold text-foreground">{row.title}</h3>
                <span className="shrink-0 font-mono text-[11px] text-mint">
                  {row.tag}
                </span>
              </div>
              <p className="text-sm leading-relaxed text-muted-foreground">
                {row.detail}
              </p>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}
