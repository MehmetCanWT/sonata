import { ChevronRight, Play, RefreshCw } from "lucide-react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { HorizontalScroller } from "@/components/HorizontalScroller";
import { MediaCard } from "@/components/MediaCard";
import { TrackContextMenu } from "@/components/TrackContextMenu";
import { Button } from "@/components/ui/button";
import { getStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

export function HomeView() {
  const {
    language,
    personalOnlyMode,
    homeShelves,
    homeLoading,
    homeChips,
    activeHomeChip,
    homeError,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      personalOnlyMode: s.snapshot.config.personal_only_mode,
      homeShelves: s.snapshot.home_shelves,
      homeLoading: s.snapshot.home_loading,
      homeChips: s.snapshot.home_chips,
      activeHomeChip: s.snapshot.active_home_chip,
      homeError: s.snapshot.home_error,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);

  if (personalOnlyMode) {
    return (
      <div className="sonata-scroll h-full overflow-y-auto px-6 @md:px-10 pt-6 pb-10 flex flex-col gap-6">
        <div className="flex shrink-0 items-center justify-between">
          <h1 className="text-3xl font-extrabold tracking-tight">{t.personalOnlyMode}</h1>
        </div>
        <p className="text-sm text-[var(--md-on-surface-variant)]">
          {t.personalOnlyHomeDesc}
        </p>
      </div>
    );
  }

  const visibleShelves = homeShelves.filter(
    (shelf) => !(shelf.cards.length > 0 && shelf.cards.every((c) => c.kind === "Mood")),
  );

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-6 @md:px-10 pt-6 pb-12 flex flex-col gap-8">
      <div className="flex shrink-0 items-center justify-between">
        <h1 className="text-[30px] font-extrabold tracking-tight text-[var(--md-on-surface)]">
          {t.home}
        </h1>
        <Button
          size="sm"
          variant="tonal"
          onClick={() => void dispatch({ type: "RefreshHome" })}
        >
          <RefreshCw className={cn("h-3.5 w-3.5", homeLoading && "animate-spin")} />
          {t.refresh}
        </Button>
      </div>

      {/* Mood / Flow filter pills (Deezer 02 rhythm in M3 tonal pills) */}
      {homeChips.length > 0 && (
        <HorizontalScroller scrollStep={280} contentClassName="gap-2 py-0.5">
          {homeChips.map((chip) => {
            const active = activeHomeChip?.params === chip.params;
            return (
              <button
                key={chip.params}
                type="button"
                onClick={() =>
                  void dispatch({
                    type: "SelectHomeChip",
                    chip: active ? null : chip,
                  })
                }
                className={cn(
                  "matte-btn shrink-0 rounded-full border px-4 py-1.5 text-xs font-semibold transition-colors",
                  active
                    ? "border-[var(--md-primary)] bg-[var(--md-primary-container)] text-[var(--md-on-primary-container)]"
                    : "border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:bg-[var(--md-surface-container-high)] hover:text-[var(--md-on-surface)]",
                )}
              >
                {chip.title}
              </button>
            );
          })}
        </HorizontalScroller>
      )}

      {homeError && (
        <div className="shrink-0 rounded-xl border border-red-500/30 bg-red-500/10 p-3 text-xs text-red-300">
          {homeError}
        </div>
      )}

      {homeLoading && visibleShelves.length === 0 ? (
        <div className="py-12 text-sm text-[var(--md-outline)]">{t.loadingHomeShelves}</div>
      ) : (
        visibleShelves.map((shelf) => (
          <section key={shelf.title} className="sonata-shelf shrink-0 flex flex-col gap-3.5">
            <div className="flex items-center gap-3">
              <button
                type="button"
                onClick={() => void dispatch({ type: "OpenShelfDetail", shelf })}
                className="group inline-flex items-center gap-1 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]"
              >
                <span>{shelf.title}</span>
                <ChevronRight className="h-4 w-4 text-[var(--md-outline)] transition-transform group-hover:translate-x-0.5" />
              </button>
            </div>

            {shelf.tracks.length > 0 ? (
              /* Dense 3x3 horizontal track cards (Deezer 01-home-top pattern) */
              <div className="grid grid-cols-1 @lg:grid-cols-2 @2xl:grid-cols-3 gap-x-4 gap-y-2.5">
                {shelf.tracks.slice(0, 9).map((track, idx) => {
                  const playTrack = () =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks: shelf.tracks,
                      start_index: idx,
                      shuffle: false,
                    });
                  return (
                    <TrackContextMenu
                      key={`${track.id}-${idx}`}
                      track={track}
                      onPlay={playTrack}
                    >
                      <button
                        type="button"
                        onClick={playTrack}
                        className="group flex min-w-0 items-center gap-3.5 rounded-xl bg-[var(--md-surface-container-low)] p-2 pr-3.5 text-left transition-colors hover:bg-[var(--md-surface-container-high)]"
                      >
                        <div className="relative size-14 shrink-0">
                          <ArtworkImage
                            src={track.thumbnail_url}
                            alt={track.title}
                            className="size-14"
                            rounded="rounded-lg"
                          />
                          <span className="absolute inset-0 flex items-center justify-center rounded-lg bg-black/55 opacity-0 transition-opacity group-hover:opacity-100">
                            <Play className="h-4 w-4 fill-current text-white" />
                          </span>
                        </div>
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="truncate text-[13.5px] font-semibold text-[var(--md-on-surface)]">
                              {track.title}
                            </span>
                            {track.is_explicit && (
                              <span className="inline-flex h-3.5 min-w-3.5 shrink-0 items-center justify-center rounded-[3px] bg-[var(--md-on-surface-variant)]/25 px-1 text-[9px] font-bold leading-none text-[var(--md-on-surface-variant)]">
                                E
                              </span>
                            )}
                          </div>
                          <div className="mt-0.5 truncate text-xs text-[var(--md-on-surface-variant)]">
                            {track.artist}
                          </div>
                        </div>
                      </button>
                    </TrackContextMenu>
                  );
                })}
              </div>
            ) : (
              <HorizontalScroller contentClassName="gap-3.5 py-0.5">
                {shelf.cards.map((card) => (
                  <MediaCard
                    key={`${shelf.title}-${card.id}`}
                    card={card}
                    shelfCards={shelf.cards}
                  />
                ))}
              </HorizontalScroller>
            )}
          </section>
        ))
      )}
    </div>
  );
}
