import { useRef } from "react";
import { Download, Terminal } from "lucide-react";
import { motion, useScroll, useTransform } from "motion/react";
import {
  AndroidAutoIcon,
  AndroidIcon,
  AppleIcon,
  DeezerIcon,
  GitHubIcon,
  JellyfinIcon,
  LinuxIcon,
  LosslessWaveIcon,
  NavidromeIcon,
  QobuzIcon,
  RustIcon,
  TidalIcon,
  WearOsIcon,
  WindowsIcon,
  YouTubeMusicIcon,
} from "@/components/BrandIcons";
import { Button } from "@/components/ui/button";
import type { SiteStrings } from "@/i18n";
import type { ActiveUserStats } from "@/lib/stats";

interface HeroSectionProps {
  t: SiteStrings;
  version: string;
  userStats?: ActiveUserStats | null;
}

const EASE_APPLE: [number, number, number, number] = [0.22, 1, 0.36, 1];

function formatActiveUserWord(
  count: number,
  copy: SiteStrings["hero"]["activeUserCounter"],
): string {
  const abs = Math.abs(count);
  const mod10 = abs % 10;
  const mod100 = abs % 100;
  if (copy.few) {
    if (mod10 === 1 && mod100 !== 11) return copy.singular;
    if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return copy.few;
    return copy.plural;
  }
  return abs === 1 ? copy.singular : copy.plural;
}

function formatCompactCount(count: number): string {
  return new Intl.NumberFormat(undefined, {
    notation: count >= 10000 ? "compact" : "standard",
  }).format(count);
}

export function HeroSection({ t, version, userStats }: HeroSectionProps) {
  const heroRef = useRef<HTMLElement>(null);
  const { scrollYProgress } = useScroll({
    target: heroRef,
    offset: ["start start", "end start"],
  });

  const mediaY = useTransform(scrollYProgress, [0, 1], [0, -32]);
  const mediaScale = useTransform(scrollYProgress, [0, 1], [1, 0.965]);

  const hasLiveUsers = Boolean(userStats !== null && userStats !== undefined && userStats.totalUsers >= 0);
  const counterCopy = t.hero.activeUserCounter;
  const formattedUsers = hasLiveUsers && userStats
    ? formatCompactCount(userStats.totalUsers)
    : null;
  const liveUsersUnit = hasLiveUsers && userStats
    ? formatActiveUserWord(userStats.totalUsers, counterCopy)
    : counterCopy.plural;

  const metrics = formattedUsers
    ? [
        ...t.hero.metrics.slice(0, 3),
        {
          value: formattedUsers,
          label: liveUsersUnit,
        },
      ]
    : t.hero.metrics;

  const stripLogos = [
    { label: "Android", icon: <AndroidIcon size={16} /> },
    { label: "Wear OS", icon: <WearOsIcon size={16} /> },
    { label: "Android Auto", icon: <AndroidAutoIcon size={16} /> },
    { label: "Linux", icon: <LinuxIcon size={16} /> },
    { label: "macOS", icon: <AppleIcon size={16} /> },
    { label: "Windows", icon: <WindowsIcon size={15} /> },
    { label: "TUI", icon: <Terminal className="size-4 text-emerald-400" /> },
    { label: "Deezer", icon: <DeezerIcon size={16} /> },
    { label: "Qobuz", icon: <QobuzIcon size={16} /> },
    { label: "Tidal", icon: <TidalIcon size={15} /> },
    { label: "YouTube Music", icon: <YouTubeMusicIcon size={16} /> },
    { label: "Jellyfin", icon: <JellyfinIcon size={16} /> },
    { label: "Navidrome", icon: <NavidromeIcon size={16} /> },
    { label: "Rust", icon: <RustIcon size={16} /> },
  ];

  return (
    <section
      id="top"
      ref={heroRef}
      className="relative overflow-x-clip pt-18 pb-10 lg:pt-20 lg:pb-14"
    >
      {/* Subtle studio key-light */}
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-x-0 top-10 mx-auto h-[340px] max-w-4xl rounded-full bg-[radial-gradient(ellipse_at_center,rgba(255,255,255,0.06)_0%,rgba(104,115,245,0.08)_40%,transparent_72%)] blur-3xl dark:opacity-100 opacity-0"
      />

      <div className="relative mx-auto flex w-full max-w-6xl flex-col items-center gap-4 px-6">
        <motion.div
          initial={{ opacity: 0, y: 12 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.6, ease: EASE_APPLE }}
          className="flex max-w-4xl flex-col items-center gap-3.5 text-center"
        >
          <div className="inline-flex flex-wrap items-center justify-center gap-2.5 rounded-full border border-border bg-card/85 px-3.5 py-1.5 text-xs text-muted-foreground shadow-[inset_0_1px_0_0_rgba(255,255,255,0.08)]">
            <LosslessWaveIcon size={18} className="text-foreground" />
            <span className="font-mono font-semibold text-foreground">v{version}</span>
            <span aria-hidden="true" className="hidden text-border-strong sm:inline">/</span>
            <span>{t.hero.eyebrow}</span>
          </div>

          <h1 className="max-w-4xl text-[clamp(2.3rem,4.7vw,4.15rem)] font-semibold leading-[1.04] tracking-[-0.04em] text-foreground text-balance">
            {t.hero.headline}
          </h1>

          <p className="max-w-2xl text-[15px] leading-relaxed text-muted-foreground sm:text-base">
            {t.hero.lead}
          </p>

          <div className="flex w-full flex-col justify-center gap-3 pt-1 sm:w-auto sm:flex-row sm:items-center">
            <Button
              size="lg"
              asChild
              className="rounded-full bg-primary px-7 font-semibold text-primary-foreground shadow-[inset_0_1px_0_rgba(255,255,255,0.45),0_12px_32px_-12px_rgba(255,255,255,0.28)] hover:bg-primary/90"
            >
              <a href="#download">
                <Download data-icon="inline-start" />
                {t.hero.primaryCta}
              </a>
            </Button>
            <Button
              variant="outline"
              size="lg"
              asChild
              className="rounded-full border-border-strong bg-secondary/50 px-7 hover:bg-secondary"
            >
              <a
                href="https://github.com/MehmetCanWT/sonata"
                target="_blank"
                rel="noopener noreferrer"
              >
                <GitHubIcon size={16} />
                {t.hero.secondaryCta}
              </a>
            </Button>
          </div>

          <a
            href="#privacy"
            className="inline-flex max-w-full flex-wrap items-center justify-center gap-x-2.5 gap-y-1 rounded-full border border-border bg-card/85 px-4 py-1.5 text-xs text-muted-foreground shadow-[inset_0_1px_0_0_rgba(255,255,255,0.08)] transition-colors hover:border-border-strong hover:text-foreground"
          >
            <span className="inline-flex items-center gap-1.5 font-mono text-[11px] font-semibold uppercase tracking-wider text-emerald">
              <span className="relative flex size-2" aria-hidden="true">
                <span className="absolute inline-flex size-full animate-ping rounded-full bg-emerald opacity-70" />
                <span className="relative inline-flex size-2 rounded-full bg-emerald" />
              </span>
              {counterCopy.liveBadge}
            </span>
            {formattedUsers && userStats ? (
              <>
                <span className="font-semibold text-foreground tabular-nums">
                  {formattedUsers} {liveUsersUnit}
                </span>
                <span aria-hidden="true" className="text-border-strong">·</span>
                <span className="font-mono text-[11px] tabular-nums">
                  {counterCopy.window30d}: {formatCompactCount(userStats.active30d)}
                </span>
                <span className="font-mono text-[11px] tabular-nums">
                  {counterCopy.window24h}: {formatCompactCount(userStats.active24h)}
                </span>
                {userStats.byFlavor && (
                  <span className="hidden font-mono text-[11px] tabular-nums sm:inline">
                    GMS {formatCompactCount(userStats.byFlavor.gms)} · FOSS {formatCompactCount(userStats.byFlavor.foss)}
                  </span>
                )}
              </>
            ) : (
              <span className="font-medium text-foreground/90">
                {counterCopy.fallbackLabel}
              </span>
            )}
          </a>
        </motion.div>

        <motion.div
          style={{ y: mediaY, scale: mediaScale }}
          initial={{ opacity: 0, y: 18 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.75, delay: 0.1, ease: EASE_APPLE }}
          className="relative w-full"
        >
          <div className="relative overflow-hidden rounded-[26px] border border-border bg-[#050507] shadow-[0_28px_72px_-20px_rgba(0,0,0,0.28)] dark:border-white/[0.06] dark:shadow-[0_30px_90px_-30px_rgba(0,0,0,0.8)]">
            <img
              src="./media/hero-ecosystem.webp"
              alt={t.hero.imageAlt}
              width={1600}
              height={900}
              fetchPriority="high"
              className="block aspect-[16/8.2] w-full object-cover object-center"
            />
          </div>
        </motion.div>

        {/* Tactile Ecosystem & Audio Core Strip with real icons */}
        <div className="bento-card flex w-full flex-col gap-4 rounded-[22px] p-5 sm:p-6">
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-4">
            <span className="text-xs font-medium text-muted-foreground">
              {t.hero.ecosystemStripLabel}
            </span>
            <div className="flex flex-wrap items-center gap-2">
              {stripLogos.map((item) => (
                <span
                  key={item.label}
                  title={item.label}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-border bg-secondary/70 px-2.5 py-1.5 text-[11px] font-medium text-foreground/90"
                >
                  {item.icon}
                  <span className="hidden sm:inline">{item.label}</span>
                </span>
              ))}
            </div>
          </div>

          <dl className="grid grid-cols-2 gap-4 sm:grid-cols-4 sm:gap-6">
            {metrics.map((metric) => (
              <div key={metric.label} className="flex flex-col gap-1">
                <dt className="text-xs text-muted-foreground">{metric.label}</dt>
                <dd className="order-first text-xl font-semibold tracking-tight text-foreground tabular-nums sm:text-2xl">
                  {metric.value}
                </dd>
              </div>
            ))}
          </dl>
        </div>
      </div>
    </section>
  );
}
