import { Download } from "lucide-react";
import type { SiteStrings } from "@/i18n";
import type { ReleaseInfo } from "@/lib/release";
import type { ActiveUserStats } from "@/lib/stats";

interface HeroSectionProps {
  t: SiteStrings;
  release: ReleaseInfo;
  userStats?: ActiveUserStats | null;
}

function formatActiveWord(
  count: number,
  copy: SiteStrings["hero"]["activeUsers"],
): string {
  const abs = Math.abs(count);
  const mod10 = abs % 10;
  const mod100 = abs % 100;
  if (copy.few) {
    if (mod10 === 1 && mod100 !== 11) return copy.singular;
    if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
      return copy.few;
    }
    return copy.plural;
  }
  return abs === 1 ? copy.singular : copy.plural;
}

export function HeroSection({ t, release, userStats }: HeroSectionProps) {
  const hasLiveUsers = Boolean(userStats && userStats.totalUsers >= 0);
  const userCount =
    hasLiveUsers && userStats
      ? new Intl.NumberFormat(undefined, {
          notation: userStats.totalUsers >= 10000 ? "compact" : "standard",
        }).format(userStats.totalUsers)
      : null;
  const userUnit =
    hasLiveUsers && userStats
      ? formatActiveWord(userStats.totalUsers, t.hero.activeUsers)
      : t.hero.activeUsers.plural;

  return (
    <section
      id="top"
      className="obsidian-atmosphere relative overflow-x-clip pt-28 pb-16 sm:pt-36 sm:pb-24"
    >
      {/* Subtle acoustic concentric arc geometry behind hero display type */}
      <svg
        aria-hidden="true"
        viewBox="0 0 1200 420"
        fill="none"
        className="pointer-events-none absolute inset-x-0 top-0 mx-auto h-[380px] w-full max-w-[1440px] opacity-35 dark:opacity-40"
      >
        <circle
          cx="600"
          cy="480"
          r="340"
          stroke="currentColor"
          strokeOpacity="0.14"
          strokeWidth="1"
          className="text-brand"
        />
        <circle
          cx="600"
          cy="480"
          r="460"
          stroke="currentColor"
          strokeOpacity="0.09"
          strokeWidth="1"
          className="text-cobalt"
        />
        <circle
          cx="600"
          cy="480"
          r="590"
          stroke="currentColor"
          strokeOpacity="0.06"
          strokeWidth="1"
          className="text-aurora"
        />
      </svg>

      <div className="relative mx-auto flex w-full max-w-6xl flex-col items-center gap-10 px-6 sm:gap-12">
        <div className="hero-fade-in flex max-w-4xl flex-col items-center gap-5 text-center">
          <h1 className="text-[clamp(2.6rem,6.2vw,5.15rem)] font-bold leading-[0.98] tracking-[-0.045em] text-foreground text-balance">
            {t.hero.headline}
          </h1>

          <p className="type-body max-w-[54ch] text-muted-foreground sm:text-[1.0625rem]">
            {t.hero.lead}
          </p>

          <div className="flex flex-col items-center gap-4 pt-2">
            <a
              href="#download"
              className="type-sm inline-flex min-h-12 items-center gap-2.5 rounded-full bg-primary px-8 font-semibold text-primary-foreground transition-opacity duration-150 hover:opacity-90"
            >
              <Download className="size-4" aria-hidden="true" />
              <span>{t.hero.primaryCta}</span>
            </a>

            <p className="type-sm flex flex-col items-center justify-center gap-y-1 text-muted-foreground tabular-nums sm:flex-row sm:flex-wrap sm:gap-x-2.5">
              <a
                href={release.androidReleaseUrl}
                target="_blank"
                rel="noopener noreferrer"
                className="transition-colors duration-150 hover:text-foreground"
              >
                {t.hero.androidBadgePrefix} {release.androidTag}
              </a>
              <span aria-hidden="true" className="hidden sm:inline">·</span>
              <span>Linux, macOS, Windows, Terminal</span>
              {userCount && (
                <>
                  <span aria-hidden="true" className="hidden sm:inline">·</span>
                  <span>
                    {userCount} {userUnit}
                  </span>
                </>
              )}
            </p>
          </div>
        </div>

        {/* Wide sculptural stage framing real Sonata screenshots */}
        <div className="media-stage w-full overflow-hidden rounded-[22px]">
          <img
            src="./media/hero-material3.webp"
            alt={t.hero.imageAlt}
            width={1920}
            height={1080}
            fetchPriority="high"
            className="block aspect-video w-full object-cover"
          />
        </div>
      </div>
    </section>
  );
}
