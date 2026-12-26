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
    {
      name: "Qobuz",
      spec: "24-bit / 192 kHz",
      icon: <QobuzIcon size={18} className="text-[#38BDF8]" />,
    },
    { name: "Tidal", spec: "Hi-Res FLAC", icon: <TidalIcon size={17} /> },
    {
      name: "YouTube Music",
      spec: "Opus 774 / AAC",
      icon: <YouTubeMusicIcon size={18} />,
    },
  ];

  const localSources = [
    { name: "Local FLAC", spec: "SAF / Tags", icon: <LocalFlacIcon size={18} /> },
    { name: "Jellyfin", spec: "REST API", icon: <JellyfinIcon size={18} /> },
    { name: "Navidrome", spec: "OpenSubsonic", icon: <NavidromeIcon size={18} /> },
    { name: "WebDAV", spec: "HTTPS", icon: <WebDavIcon size={18} /> },
    { name: "SMB2 / SMB3", spec: "LAN Share", icon: <SmbIcon size={18} /> },
  ];

  return (
    <section
      id="capabilities"
      className="border-t border-border bg-[var(--surface-low)]/45 py-20 lg:py-28"
    >
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-12 px-6">
        <div className="flex flex-col gap-6 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-2xl flex-col gap-3">
            <h2 className="type-heading font-bold text-foreground">
              {t.capabilities.heading}
            </h2>
            <p className="type-body text-muted-foreground">
              {t.capabilities.lead}
            </p>
          </div>

          <button
            type="button"
            role="switch"
            aria-checked={personalOnly}
            onClick={() => setPersonalOnly((value) => !value)}
            className={cn(
              "inline-flex min-h-12 shrink-0 items-center justify-between gap-5 rounded-full border border-border-strong bg-[var(--surface-low)] px-5 py-2.5 text-left transition-colors duration-200",
              personalOnly && "border-primary/60",
            )}
          >
            <span className="flex items-center gap-3">
              <Lock
                aria-hidden="true"
                className={cn(
                  "size-4 shrink-0 transition-colors duration-200",
                  personalOnly ? "text-brand" : "text-muted-foreground",
                )}
              />
              <span className="flex flex-col">
                <span className="type-sm font-semibold text-foreground">
                  {t.capabilities.personalModeLabel}
                </span>
                <span className="type-sm text-muted-foreground">
                  {personalOnly
                    ? t.capabilities.personalModeOn
                    : t.capabilities.personalModeOff}
                </span>
              </span>
            </span>
            <span
              aria-hidden="true"
              className={cn(
                "relative inline-flex h-6 w-11 shrink-0 items-center rounded-full border transition-colors duration-200",
                personalOnly
                  ? "border-primary/60 bg-primary/25"
                  : "border-border-strong bg-secondary",
              )}
            >
              <span
                className={cn(
                  "inline-block size-4 rounded-full transition-transform duration-200",
                  personalOnly
                    ? "translate-x-5.5 bg-primary"
                    : "translate-x-1 bg-muted-foreground",
                )}
              />
            </span>
          </button>
        </div>

        {/* Cage-free hairline source ledger */}
        <div className="border-y border-border">
          <div className="grid gap-10 py-8 lg:grid-cols-2 lg:gap-12">
            <div className="flex flex-col gap-4">
              <h3 className="type-sm font-semibold text-muted-foreground">
                {t.capabilities.streamingLabel}
              </h3>
              <ul
                className={cn(
                  "flex flex-col divide-y divide-border transition-opacity duration-200",
                  personalOnly && "opacity-30 grayscale",
                )}
              >
                {streamingSources.map((src) => (
                  <li
                    key={src.name}
                    className="flex items-center justify-between gap-4 py-3.5"
                  >
                    <span className="inline-flex items-center gap-3 text-foreground">
                      {src.icon}
                      <span className="type-body font-medium">{src.name}</span>
                    </span>
                    <span className="type-sm text-muted-foreground tabular-nums">
                      {src.spec}
                    </span>
                  </li>
                ))}
              </ul>
            </div>

            <div className="flex flex-col gap-4">
              <h3
                className={cn(
                  "type-sm font-semibold transition-colors duration-200",
                  personalOnly ? "text-brand" : "text-muted-foreground",
                )}
              >
                {t.capabilities.localLabel}
              </h3>
              <ul className="flex flex-col divide-y divide-border">
                {localSources.map((src) => (
                  <li
                    key={src.name}
                    className="flex items-center justify-between gap-4 py-3.5"
                  >
                    <span className="inline-flex items-center gap-3 text-foreground">
                      {src.icon}
                      <span className="type-body font-medium">{src.name}</span>
                    </span>
                    <span
                      className={cn(
                        "type-sm tabular-nums transition-colors duration-200",
                        personalOnly ? "text-brand" : "text-muted-foreground",
                      )}
                    >
                      {src.spec}
                    </span>
                  </li>
                ))}
              </ul>
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3 border-t border-border py-4">
            <span className="type-sm inline-flex items-center gap-2.5 font-semibold text-foreground">
              <Layers className="size-4 text-brand" aria-hidden="true" />
              {t.capabilities.extensionsLabel}
            </span>
            <span className="type-sm inline-flex items-center gap-2 text-muted-foreground">
              <RustIcon size={14} />
              {t.capabilities.extensionsNote}
            </span>
          </div>
        </div>

        {/* Two-column editorial feature ledger */}
        <div className="grid gap-x-14 md:grid-cols-2">
          {t.capabilities.rows.map((row) => (
            <div
              key={row.title}
              className="flex flex-col gap-2 border-b border-border py-6"
            >
              <div className="flex flex-wrap items-baseline justify-between gap-3">
                <h3 className="type-body font-semibold text-foreground">
                  {row.title}
                </h3>
                <span className="type-sm font-medium text-brand tabular-nums">
                  {row.tag}
                </span>
              </div>
              <p className="type-body max-w-[60ch] text-muted-foreground">
                {row.detail}
              </p>
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}
