import { Download, Terminal } from "lucide-react";
import { motion } from "motion/react";
import {
  AndroidAutoIcon,
  AndroidIcon,
  AppleIcon,
  DeezerIcon,
  GitHubIcon,
  JellyfinIcon,
  LinuxIcon,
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
import type { ReleaseInfo } from "@/lib/release";
import type { ActiveUserStats } from "@/lib/stats";

interface HeroSectionProps {
  t: SiteStrings;
  release: ReleaseInfo;
  userStats?: ActiveUserStats | null;
}

const EASE: [number, number, number, number] = [0.22, 1, 0.36, 1];

function formatActiveWord(
  count: number,
  copy: SiteStrings["hero"]["activeUsers"],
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

export function HeroSection({ t, release, userStats }: HeroSectionProps) {
  const hasLiveUsers = Boolean(userStats && userStats.totalUsers >= 0);
  const userCount = hasLiveUsers && userStats
    ? new Intl.NumberFormat(undefined, {
        notation: userStats.totalUsers >= 10000 ? "compact" : "standard",
      }).format(userStats.totalUsers)
    : null;
  const userUnit = hasLiveUsers && userStats
    ? formatActiveWord(userStats.totalUsers, t.hero.activeUsers)
    : t.hero.activeUsers.plural;

  const ecosystemIcons = [
    { label: "Android", icon: <AndroidIcon size={16} /> },
    { label: "Android Auto", icon: <AndroidAutoIcon size={16} /> },
    { label: "Wear OS", icon: <WearOsIcon size={16} /> },
    { label: "Linux", icon: <LinuxIcon size={16} /> },
    { label: "macOS", icon: <AppleIcon size={16} /> },
    { label: "Windows", icon: <WindowsIcon size={15} /> },
    { label: "TUI", icon: <Terminal className="size-4 text-emerald-400" /> },
    { label: "Deezer", icon: <DeezerIcon size={16} /> },
    { label: "Qobuz", icon: <QobuzIcon size={16} className="text-[#38BDF8]" /> },
    { label: "Tidal", icon: <TidalIcon size={15} /> },
    { label: "YouTube Music", icon: <YouTubeMusicIcon size={16} /> },
    { label: "Jellyfin", icon: <JellyfinIcon size={16} /> },
    { label: "Navidrome", icon: <NavidromeIcon size={16} /> },
    { label: "Rust", icon: <RustIcon size={16} /> },
  ];

  return (
    <section id="top" className="relative pt-24 pb-12 sm:pt-28 sm:pb-16">
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-x-0 top-12 mx-auto h-[320px] max-w-4xl rounded-full bg-[radial-gradient(ellipse_at_center,rgba(142,208,200,0.12)_0%,rgba(124,154,255,0.06)_45%,transparent_72%)] blur-3xl opacity-0 dark:opacity-100"
      />

      <div className="relative mx-auto flex w-full max-w-6xl flex-col items-center gap-8 px-6">
        <motion.div
          initial={{ opacity: 0, y: 10 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.45, ease: EASE }}
          className="flex max-w-3xl flex-col items-center gap-4 text-center"
        >
          {/* Only Android version badge (auto-fetched from GitHub Releases) + compact live counter */}
          <div className="flex flex-wrap items-center justify-center gap-2.5">
            <a
              href={release.androidReleaseUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="inline-flex items-center gap-2 rounded-full border border-border-strong bg-card px-3.5 py-1.5 text-xs font-medium text-foreground transition-colors hover:border-mint/60"
            >
              <AndroidIcon size={14} />
              <span>{t.hero.androidBadgePrefix}</span>
              <span className="font-mono font-semibold text-mint">{release.androidTag}</span>
            </a>

            {userCount && (
              <a
                href="#privacy"
                className="inline-flex items-center gap-2 rounded-full border border-border bg-card/80 px-3.5 py-1.5 text-xs text-muted-foreground transition-colors hover:border-border-strong hover:text-foreground"
              >
                <span className="size-2 rounded-full bg-emerald" aria-hidden="true" />
                <span className="font-semibold text-foreground tabular-nums">
                  {userCount}
                </span>
                <span>{userUnit}</span>
              </a>
            )}
          </div>

          <h1 className="text-[clamp(2.25rem,4.8vw,3.9rem)] font-bold leading-[1.06] tracking-[-0.04em] text-foreground text-balance">
            {t.hero.headline}
          </h1>

          <p className="max-w-2xl text-[15px] leading-relaxed text-muted-foreground sm:text-base">
            {t.hero.lead}
          </p>

          <div className="flex flex-wrap items-center justify-center gap-3 pt-1">
            <Button
              size="lg"
              asChild
              className="rounded-full bg-primary px-7 font-semibold text-primary-foreground hover:bg-primary/90"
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
        </motion.div>

        {/* Real Material 3 Hero Visual */}
        <motion.div
          initial={{ opacity: 0, y: 14 }}
          animate={{ opacity: 1, y: 0 }}
          transition={{ duration: 0.55, delay: 0.08, ease: EASE }}
          className="media-frame w-full overflow-hidden rounded-[22px]"
        >
          <img
            src="./media/hero-material3.webp"
            alt={t.hero.imageAlt}
            width={1920}
            height={1080}
            fetchPriority="high"
            className="block aspect-video w-full object-cover"
          />
        </motion.div>

        {/* Single-row real colorful brand vector icon strip */}
        <div className="flex w-full flex-wrap items-center justify-center gap-2 pt-1">
          {ecosystemIcons.map((item) => (
            <span
              key={item.label}
              title={item.label}
              className="inline-flex items-center gap-1.5 rounded-full border border-border bg-card/85 px-3 py-1.5 text-xs font-medium text-foreground/90"
            >
              {item.icon}
              <span>{item.label}</span>
            </span>
          ))}
        </div>
      </div>
    </section>
  );
}
