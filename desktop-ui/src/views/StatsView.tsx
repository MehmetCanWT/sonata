import { useShallow } from "zustand/react/shallow";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { getStrings } from "@/i18n";
import { formatDuration } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";
import type { StatsWindow } from "@/types/sonata";

export function StatsView() {
  const { language, stats, statsWindow } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      stats: s.snapshot.stats_summary,
      statsWindow: s.snapshot.stats_window,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);

  const hours = (stats.total_listening_secs / 3600).toFixed(1);

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h1 className="text-3xl font-bold tracking-tight">{t.stats}</h1>
        <Tabs
          value={statsWindow}
          onValueChange={(w) => void dispatch({ type: "LoadListeningStats", window: w as StatsWindow })}
        >
          <TabsList>
            <TabsTrigger value="Week">{t.stats7Days}</TabsTrigger>
            <TabsTrigger value="Month">{t.stats30Days}</TabsTrigger>
            <TabsTrigger value="AllTime">{t.statsAllTime}</TabsTrigger>
          </TabsList>
        </Tabs>
      </div>

      <div className="grid grid-cols-2 gap-3.5 @lg:grid-cols-4">
        <div className="rounded-[24px] bg-[var(--md-primary-container)]/35 p-5">
          <div className="text-xs font-medium text-[var(--md-on-surface-variant)]">{t.totalPlays}</div>
          <div className="mt-1.5 text-3xl font-bold tabular-nums text-[var(--md-on-surface)]">{stats.total_plays}</div>
        </div>
        <div className="rounded-[24px] bg-[var(--md-secondary-container)]/45 p-5">
          <div className="text-xs font-medium text-[var(--md-on-surface-variant)]">{t.listeningHours}</div>
          <div className="mt-1.5 text-3xl font-bold tabular-nums text-[var(--md-on-surface)]">{hours}{t.hoursUnit}</div>
        </div>
        <div className="rounded-[24px] bg-[var(--md-tertiary-container)]/40 p-5">
          <div className="text-xs font-medium text-[var(--md-on-surface-variant)]">{t.uniqueTracks}</div>
          <div className="mt-1.5 text-3xl font-bold tabular-nums text-[var(--md-on-surface)]">{stats.unique_tracks}</div>
        </div>
        <div className="rounded-[24px] bg-[var(--md-surface-container-high)] p-5">
          <div className="text-xs font-medium text-[var(--md-on-surface-variant)]">{t.uniqueArtists}</div>
          <div className="mt-1.5 text-3xl font-bold tabular-nums text-[var(--md-on-surface)]">{stats.unique_artists}</div>
        </div>
      </div>

      <div className="grid grid-cols-1 gap-5 @lg:grid-cols-2">
        <section className="space-y-2.5 rounded-[24px] bg-[var(--md-surface-container-low)] p-5">
          <h2 className="text-sm font-bold text-[var(--md-on-surface)]">{t.topTracks}</h2>
          {stats.top_tracks.length === 0 ? (
            <p className="text-xs text-[var(--md-outline)]">{t.noTrackPlays}</p>
          ) : (
            stats.top_tracks.map((row, idx) => (
              <div
                key={`${row.title}-${idx}`}
                className="flex items-center justify-between rounded-2xl px-3 py-2.5 transition-colors hover:bg-[var(--md-surface-container-high)]"
              >
                <div className="min-w-0">
                  <div className="truncate text-xs font-semibold text-[var(--md-on-surface)]">{row.title}</div>
                  <div className="truncate text-[11px] text-[var(--md-on-surface-variant)]">{row.artist}</div>
                </div>
                <div className="ml-3 shrink-0 text-right text-[11px] tabular-nums text-[var(--md-outline)]">
                  <div className="font-semibold text-[var(--md-primary)]">{row.play_count} {t.playsLabel}</div>
                  <div>{formatDuration(row.total_secs)}</div>
                </div>
              </div>
            ))
          )}
        </section>

        <section className="space-y-2.5 rounded-[24px] bg-[var(--md-surface-container-low)] p-5">
          <h2 className="text-sm font-bold text-[var(--md-on-surface)]">{t.topArtists}</h2>
          {stats.top_artists.length === 0 ? (
            <p className="text-xs text-[var(--md-outline)]">{t.noArtistPlays}</p>
          ) : (
            stats.top_artists.map((row, idx) => (
              <div
                key={`${row.artist}-${idx}`}
                className="flex items-center justify-between rounded-2xl px-3 py-2.5 transition-colors hover:bg-[var(--md-surface-container-high)]"
              >
                <div className="truncate text-xs font-semibold text-[var(--md-on-surface)]">{row.artist}</div>
                <div className="ml-3 shrink-0 text-right text-[11px] font-semibold tabular-nums text-[var(--md-primary)]">
                  <span>{row.play_count} {t.playsLabel}</span>
                </div>
              </div>
            ))
          )}
        </section>
      </div>
    </div>
  );
}
