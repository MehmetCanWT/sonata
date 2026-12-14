import { useState } from "react";
import { Monitor, Terminal } from "lucide-react";
import { AnimatePresence, motion } from "motion/react";
import {
  AndroidAutoIcon,
  AndroidIcon,
  AppleIcon,
  IconSquircle,
  LinuxIcon,
  LosslessWaveIcon,
  RustIcon,
  TauriIcon,
  WearOsIcon,
  WindowsIcon,
} from "@/components/BrandIcons";
import { Badge } from "@/components/ui/badge";
import type { AndroidThemeId, SiteStrings } from "@/i18n";
import { cn } from "@/lib/utils";

interface PlatformsSectionProps {
  t: SiteStrings;
}

type ClientTab = "android" | "desktop" | "tui";

const EASE_APPLE: [number, number, number, number] = [0.22, 1, 0.36, 1];

const THEME_ACCENTS: Record<
  AndroidThemeId,
  { border: string; glow: string; chip: string; iconSrc: string }
> = {
  basic: {
    border: "border-white/25",
    glow: "from-white/10 via-transparent to-transparent",
    chip: "border-white/20 bg-white/10 text-zinc-100",
    iconSrc: "./media/icon-basic.webp",
  },
  crimson: {
    border: "border-[#b8546b]/55",
    glow: "from-[#b8546b]/25 via-transparent to-transparent",
    chip: "border-[#b8546b]/45 bg-[#b8546b]/20 text-[#f5ccd5]",
    iconSrc: "./media/icon-crimson.webp",
  },
  material3: {
    border: "border-[#a78bfa]/50",
    glow: "from-[#a78bfa]/20 via-transparent to-transparent",
    chip: "border-[#a78bfa]/40 bg-[#a78bfa]/20 text-[#e8def8]",
    iconSrc: "./media/icon-material3.webp",
  },
};

export function PlatformsSection({ t }: PlatformsSectionProps) {
  const [activeTab, setActiveTab] = useState<ClientTab>("android");
  const [androidTheme, setAndroidTheme] = useState<AndroidThemeId>("basic");
  const [desktopView, setDesktopView] = useState<"studio" | "real">("studio");

  const activeThemeMeta =
    t.platforms.android.themes.find((item) => item.id === androidTheme) ??
    t.platforms.android.themes[0];
  const activeThemeStyle = THEME_ACCENTS[activeThemeMeta.id];

  const tabs = [
    { id: "android" as const, label: t.platforms.tabs.android, icon: <AndroidIcon size={15} /> },
    { id: "desktop" as const, label: t.platforms.tabs.desktop, icon: <Monitor className="size-4" /> },
    { id: "tui" as const, label: t.platforms.tabs.tui, icon: <Terminal className="size-4 text-emerald-400" /> },
  ];

  return (
    <section id="platforms" className="border-t border-border py-20 lg:py-28">
      <div className="mx-auto flex w-full max-w-6xl flex-col gap-12 px-6">
        <div className="flex flex-col gap-6 lg:flex-row lg:items-end lg:justify-between">
          <div className="flex max-w-2xl flex-col gap-3">
            <h2 className="text-3xl font-semibold tracking-tight text-foreground sm:text-5xl sm:leading-[1.06]">
              {t.platforms.heading}
            </h2>
            <p className="text-base leading-relaxed text-muted-foreground sm:text-lg">
              {t.platforms.lead}
            </p>
          </div>

          <div
            role="tablist"
            aria-label={t.platforms.heading}
            className="inline-flex w-fit flex-wrap items-center gap-1 rounded-full border border-border bg-secondary/70 p-1.5"
          >
            {tabs.map((tab) => {
              const isSelected = activeTab === tab.id;
              return (
                <button
                  key={tab.id}
                  type="button"
                  role="tab"
                  aria-selected={isSelected}
                  onClick={() => setActiveTab(tab.id)}
                  className={cn(
                    "relative inline-flex min-h-10 items-center gap-2 rounded-full px-4 py-2 text-sm font-medium transition-colors",
                    isSelected ? "text-foreground" : "text-muted-foreground hover:text-foreground",
                  )}
                >
                  {isSelected && (
                    <motion.span
                      layoutId="platform-tab-pill"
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
        </div>

        <AnimatePresence mode="wait">
          {activeTab === "android" && (
            <motion.div
              key="android-panel"
              initial={{ opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -12 }}
              transition={{ duration: 0.28, ease: EASE_APPLE }}
              className="flex flex-col gap-6"
            >
              <div className="grid items-start gap-6 lg:grid-cols-12">
                <div className="overflow-hidden rounded-[24px] border border-border bg-[#050507] shadow-2xl dark:border-white/[0.07] lg:col-span-7">
                  <img
                    src="./media/showcase-android.webp"
                    alt={t.platforms.android.imageAlt}
                    width={1600}
                    height={900}
                    className="block aspect-video w-full object-cover"
                  />
                </div>

                <div className="bento-card flex min-w-0 flex-col gap-5 rounded-[24px] p-6 lg:col-span-5">
                  <div className="flex items-start justify-between gap-3">
                    <div className="flex flex-col gap-1.5">
                      <h3 className="text-lg font-semibold text-foreground">
                        {t.platforms.android.title}
                      </h3>
                      <p className="text-xs leading-relaxed text-muted-foreground">
                        {t.platforms.android.summary}
                      </p>
                    </div>
                    <IconSquircle className="size-10 rounded-xl border-[#3DDC84]/30 bg-[#3DDC84]/10">
                      <AndroidIcon size={18} />
                    </IconSquircle>
                  </div>

                  <div className="flex flex-wrap gap-2">
                    {t.platforms.android.badges.map((badge, i) => (
                      <span
                        key={badge}
                        className="inline-flex items-center gap-1.5 rounded-full border border-border bg-secondary/70 px-2.5 py-1 text-[11px] font-medium text-foreground"
                      >
                        {i === 1 && <AndroidAutoIcon size={13} />}
                        {i === 2 && <WearOsIcon size={13} />}
                        {badge}
                      </span>
                    ))}
                  </div>

                  <div className="flex flex-col gap-3">
                    {t.platforms.android.specs.map((spec) => (
                      <div
                        key={spec.label}
                        className="flex flex-col gap-0.5 border-t border-border pt-3"
                      >
                        <span className="text-xs font-medium text-muted-foreground">
                          {spec.label}
                        </span>
                        <span className="text-sm text-foreground">{spec.value}</span>
                      </div>
                    ))}
                  </div>
                </div>
              </div>

              {/* Interactive 3 Android Design Systems + Launcher Icons */}
              <div className="bento-card rounded-[24px] p-6 lg:p-8">
                <div className="flex flex-col gap-1.5 pb-6">
                  <h3 className="text-xl font-semibold tracking-tight text-foreground">
                    {t.platforms.android.themesTitle}
                  </h3>
                  <p className="text-sm text-muted-foreground">
                    {t.platforms.android.themesLead}
                  </p>
                </div>

                <div className="grid items-stretch gap-6 lg:grid-cols-12">
                  <div className="flex flex-col gap-3 lg:col-span-5">
                    {t.platforms.android.themes.map((themeItem) => {
                      const selected = themeItem.id === activeThemeMeta.id;
                      return (
                        <button
                          key={themeItem.id}
                          type="button"
                          onClick={() => setAndroidTheme(themeItem.id)}
                          className={cn(
                            "flex items-center gap-4 rounded-2xl border p-4 text-left transition-all",
                            selected
                              ? `${THEME_ACCENTS[themeItem.id].border} bg-secondary/80`
                              : "border-border bg-secondary/30 opacity-75 hover:opacity-100",
                          )}
                        >
                          <img
                            src={THEME_ACCENTS[themeItem.id].iconSrc}
                            alt=""
                            width={52}
                            height={52}
                            className="size-13 shrink-0 rounded-xl shadow-md"
                          />
                          <div className="flex min-w-0 flex-col gap-0.5">
                            <span className="text-sm font-semibold text-foreground">
                              {themeItem.name}
                            </span>
                            <span className="text-xs text-muted-foreground">
                              {themeItem.tagline}
                            </span>
                          </div>
                        </button>
                      );
                    })}
                  </div>

                  <div
                    className={cn(
                      "relative flex flex-col justify-between overflow-hidden rounded-2xl border bg-[#070709] p-6 text-[#f5f5f7] lg:col-span-7",
                      activeThemeStyle.border,
                    )}
                  >
                    <div
                      aria-hidden="true"
                      className={cn(
                        "pointer-events-none absolute inset-0 bg-gradient-to-br",
                        activeThemeStyle.glow,
                      )}
                    />
                    <AnimatePresence mode="wait">
                      <motion.div
                        key={activeThemeMeta.id}
                        initial={{ opacity: 0, y: 8 }}
                        animate={{ opacity: 1, y: 0 }}
                        exit={{ opacity: 0, y: -8 }}
                        transition={{ duration: 0.24, ease: EASE_APPLE }}
                        className="relative z-10 flex flex-col gap-5 sm:flex-row sm:items-center"
                      >
                        <img
                          src={activeThemeStyle.iconSrc}
                          alt={activeThemeMeta.name}
                          width={120}
                          height={120}
                          className="size-24 shrink-0 rounded-[24px] shadow-2xl sm:size-28"
                        />
                        <div className="flex flex-col gap-3">
                          <div className="flex flex-col gap-1">
                            <h4 className="text-xl font-semibold text-white">
                              {activeThemeMeta.name}
                            </h4>
                            <p className="text-xs text-zinc-400">{activeThemeMeta.tagline}</p>
                          </div>
                          <p className="text-sm leading-relaxed text-zinc-300">
                            {activeThemeMeta.description}
                          </p>
                          <div className="flex flex-wrap gap-2">
                            {activeThemeMeta.highlights.map((tag) => (
                              <span
                                key={tag}
                                className={cn(
                                  "rounded-full border px-3 py-1 text-[11px] font-medium",
                                  activeThemeStyle.chip,
                                )}
                              >
                                {tag}
                              </span>
                            ))}
                          </div>
                        </div>
                      </motion.div>
                    </AnimatePresence>
                  </div>
                </div>
              </div>
            </motion.div>
          )}

          {activeTab === "desktop" && (
            <motion.div
              key="desktop-panel"
              initial={{ opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -12 }}
              transition={{ duration: 0.28, ease: EASE_APPLE }}
              className="grid items-start gap-6 lg:grid-cols-12"
            >
              <div className="flex flex-col gap-3 lg:col-span-7">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="inline-flex rounded-full border border-border bg-secondary/70 p-1">
                    <button
                      type="button"
                      onClick={() => setDesktopView("studio")}
                      className={cn(
                        "rounded-full px-3.5 py-1.5 text-xs font-medium transition-colors",
                        desktopView === "studio"
                          ? "bg-card text-foreground shadow-xs"
                          : "text-muted-foreground hover:text-foreground",
                      )}
                    >
                      {t.platforms.desktop.viewToggle.studio}
                    </button>
                    <button
                      type="button"
                      onClick={() => setDesktopView("real")}
                      className={cn(
                        "rounded-full px-3.5 py-1.5 text-xs font-medium transition-colors",
                        desktopView === "real"
                          ? "bg-card text-foreground shadow-xs"
                          : "text-muted-foreground hover:text-foreground",
                      )}
                    >
                      {t.platforms.desktop.viewToggle.real}
                    </button>
                  </div>

                  <div className="flex items-center gap-2">
                    <IconSquircle className="size-8 rounded-lg">
                      <LinuxIcon size={15} />
                    </IconSquircle>
                    <IconSquircle className="size-8 rounded-lg">
                      <AppleIcon size={15} />
                    </IconSquircle>
                    <IconSquircle className="size-8 rounded-lg">
                      <WindowsIcon size={14} />
                    </IconSquircle>
                    <IconSquircle className="size-8 rounded-lg">
                      <TauriIcon size={15} />
                    </IconSquircle>
                  </div>
                </div>

                <div className="overflow-hidden rounded-[24px] border border-border bg-[#050507] shadow-2xl dark:border-white/[0.07]">
                  <AnimatePresence mode="wait">
                    <motion.img
                      key={desktopView}
                      src={
                        desktopView === "studio"
                          ? "./media/showcase-desktop.webp"
                          : "./media/hyprland-desktop-real.webp"
                      }
                      alt={
                        desktopView === "studio"
                          ? t.platforms.desktop.studioAlt
                          : t.platforms.desktop.realAlt
                      }
                      width={1600}
                      height={900}
                      initial={{ opacity: 0 }}
                      animate={{ opacity: 1 }}
                      exit={{ opacity: 0 }}
                      transition={{ duration: 0.25 }}
                      className="block aspect-video w-full object-cover"
                    />
                  </AnimatePresence>
                </div>
              </div>

              <div className="bento-card flex min-w-0 flex-col gap-4 rounded-[24px] p-6 lg:col-span-5">
                <div className="flex flex-col gap-1.5">
                  <h3 className="text-lg font-semibold text-foreground">
                    {t.platforms.desktop.title}
                  </h3>
                  <p className="text-xs leading-relaxed text-muted-foreground">
                    {t.platforms.desktop.summary}
                  </p>
                </div>
                <div className="flex flex-wrap gap-2">
                  <kbd className="rounded-md border border-border bg-secondary px-2 py-1 font-mono text-[11px] text-foreground">
                    Ctrl+K
                  </kbd>
                  <kbd className="rounded-md border border-border bg-secondary px-2 py-1 font-mono text-[11px] text-foreground">
                    Shift+M
                  </kbd>
                  <Badge variant="outline" className="font-mono text-[11px]">
                    MPRIS2 · souvlaki
                  </Badge>
                </div>
                <div className="flex flex-col gap-3">
                  {t.platforms.desktop.specs.map((spec) => (
                    <div
                      key={spec.label}
                      className="flex flex-col gap-1 border-t border-border pt-3"
                    >
                      <span className="text-xs font-medium text-muted-foreground">
                        {spec.label}
                      </span>
                      <span className="text-sm text-foreground">{spec.value}</span>
                    </div>
                  ))}
                </div>
              </div>
            </motion.div>
          )}

          {activeTab === "tui" && (
            <motion.div
              key="tui-panel"
              initial={{ opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              exit={{ opacity: 0, y: -12 }}
              transition={{ duration: 0.28, ease: EASE_APPLE }}
              className="grid items-start gap-6 lg:grid-cols-12"
            >
              <div className="overflow-hidden rounded-[24px] border border-emerald-400/25 bg-[#060809] p-5 font-mono text-xs text-zinc-200 shadow-2xl lg:col-span-7">
                <div className="flex flex-wrap items-center justify-between gap-2 border-b border-white/10 pb-3">
                  <div className="flex items-center gap-2">
                    <span className="size-2.5 rounded-full bg-[#e5484d]/85" />
                    <span className="size-2.5 rounded-full bg-amber-400/85" />
                    <span className="size-2.5 rounded-full bg-emerald-400/85" />
                    <span className="ml-2 text-zinc-400">
                      {t.platforms.tui.mockup.headerTitle}
                    </span>
                  </div>
                  <span className="rounded-md border border-emerald-400/30 bg-emerald-400/10 px-2 py-0.5 text-[11px] text-emerald-300">
                    {t.platforms.tui.mockup.modeBadge}
                  </span>
                </div>

                <div className="my-4 grid gap-4 sm:grid-cols-12">
                  <div className="flex flex-col justify-between rounded-xl border border-white/10 bg-white/[0.03] p-4 sm:col-span-5">
                    <div className="flex aspect-square items-center justify-center rounded-lg border border-white/10 bg-gradient-to-br from-[#161a2e] via-[#0d101b] to-[#08090d]">
                      <img
                        src="./media/sonata-icon.webp"
                        alt=""
                        width={96}
                        height={96}
                        className="size-20 rounded-2xl"
                      />
                    </div>
                    <div className="mt-3 flex flex-col gap-1">
                      <span className="text-xs font-semibold text-white">
                        {t.platforms.tui.mockup.tracks[0]?.title}
                      </span>
                      <span className="text-[11px] text-emerald-300">
                        {t.platforms.tui.mockup.statusBadge}
                      </span>
                    </div>
                  </div>

                  <div className="flex flex-col gap-3 sm:col-span-7">
                    <div className="rounded-xl border border-white/10 bg-white/[0.03] p-3.5">
                      <div className="mb-2 text-[11px] text-emerald-300">
                        {t.platforms.tui.mockup.lyricsTitle}
                      </div>
                      <div className="flex flex-col gap-1.5">
                        {t.platforms.tui.mockup.lyricLines.map((line, i) => (
                          <div
                            key={line}
                            className={cn(
                              "rounded px-2 py-1 text-[11px]",
                              i === 1
                                ? "bg-emerald-400/15 font-semibold text-white"
                                : "text-zinc-400",
                            )}
                          >
                            {line}
                          </div>
                        ))}
                      </div>
                    </div>

                    <div className="rounded-xl border border-white/10 bg-white/[0.03] p-3.5">
                      <div className="mb-2 text-[11px] text-zinc-400">
                        {t.platforms.tui.mockup.queueTitle}
                      </div>
                      <div className="flex flex-col gap-1.5">
                        {t.platforms.tui.mockup.tracks.map((track, idx) => (
                          <div
                            key={track.title}
                            className="flex items-center justify-between gap-2 text-[11px]"
                          >
                            <span className={idx === 0 ? "text-emerald-300" : "text-zinc-300"}>
                              {idx === 0 ? "▶ " : "  "}
                              {track.title}
                            </span>
                            <span className="text-zinc-500">{track.codec}</span>
                          </div>
                        ))}
                      </div>
                    </div>
                  </div>
                </div>

                <div className="border-t border-white/10 pt-3 text-[11px] text-zinc-400">
                  {t.platforms.tui.mockup.controlsHint}
                </div>
              </div>

              <div className="bento-card flex min-w-0 flex-col gap-4 rounded-[24px] p-6 lg:col-span-5">
                <div className="flex items-start justify-between gap-3">
                  <div className="flex flex-col gap-1.5">
                    <h3 className="text-lg font-semibold text-foreground">
                      {t.platforms.tui.title}
                    </h3>
                    <p className="text-xs leading-relaxed text-muted-foreground">
                      {t.platforms.tui.summary}
                    </p>
                  </div>
                  <IconSquircle className="size-10 rounded-xl border-emerald-400/30 bg-emerald-400/10">
                    <RustIcon size={17} />
                  </IconSquircle>
                </div>
                <div className="flex flex-col gap-3">
                  {t.platforms.tui.specs.map((spec) => (
                    <div
                      key={spec.label}
                      className="flex flex-col gap-1 border-t border-border pt-3"
                    >
                      <span className="text-xs font-medium text-muted-foreground">
                        {spec.label}
                      </span>
                      <span className="text-sm text-foreground">{spec.value}</span>
                    </div>
                  ))}
                </div>
              </div>
            </motion.div>
          )}
        </AnimatePresence>

        {/* Icon-headed Platform Parity Grid */}
        <div className="bento-card flex min-w-0 flex-col gap-4 rounded-[24px] p-6">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <h3 className="text-lg font-semibold text-foreground">
              {t.platforms.matrixTitle}
            </h3>
            <LosslessWaveIcon size={20} className="text-muted-foreground" />
          </div>
          <div className="w-full overflow-x-auto rounded-xl border border-border bg-background/50">
            <table className="w-full min-w-[680px] border-collapse text-left text-sm">
              <thead>
                <tr className="border-b border-border bg-secondary/50 text-xs font-medium text-muted-foreground">
                  <th className="px-5 py-3.5 font-medium">{t.platforms.matrixHeaders[0]}</th>
                  <th className="px-5 py-3.5 font-medium">
                    <span className="inline-flex items-center gap-1.5 text-foreground">
                      <AndroidIcon size={14} />
                      {t.platforms.matrixHeaders[1]}
                    </span>
                  </th>
                  <th className="px-5 py-3.5 font-medium">
                    <span className="inline-flex items-center gap-1.5 text-foreground">
                      <TauriIcon size={14} />
                      {t.platforms.matrixHeaders[2]}
                    </span>
                  </th>
                  <th className="px-5 py-3.5 font-medium">
                    <span className="inline-flex items-center gap-1.5 text-foreground">
                      <Terminal className="size-3.5 text-emerald-400" />
                      {t.platforms.matrixHeaders[3]}
                    </span>
                  </th>
                </tr>
              </thead>
              <tbody>
                {t.platforms.matrixRows.map((row) => (
                  <tr key={row[0]} className="border-b border-border last:border-b-0">
                    <th scope="row" className="px-5 py-3.5 font-medium text-foreground">
                      {row[0]}
                    </th>
                    <td className="px-5 py-3.5 text-muted-foreground">{row[1]}</td>
                    <td className="px-5 py-3.5 text-muted-foreground">{row[2]}</td>
                    <td className="px-5 py-3.5 text-muted-foreground">{row[3]}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </section>
  );
}
