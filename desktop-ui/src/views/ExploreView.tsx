import { ChevronRight, Play, RefreshCw } from "lucide-react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { HorizontalScroller } from "@/components/HorizontalScroller";
import { MediaCard } from "@/components/MediaCard";
import { TrackRow } from "@/components/TrackRow";
import { Button } from "@/components/ui/button";
import { getStrings, localizeShelfTitle } from "@/i18n";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

interface ExploreViewProps {
  mode: "explore" | "moodCategory" | "shelfDetail";
}

export function ExploreView({ mode }: ExploreViewProps) {
  const {
    language,
    moodPageTitle,
    moodPageLoading,
    moodPageShelves,
    shelfDetail,
    exploreLoading,
    moodTiles,
    exploreShelves,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      moodPageTitle: s.snapshot.mood_page_title,
      moodPageLoading: s.snapshot.mood_page_loading,
      moodPageShelves: s.snapshot.mood_page_shelves,
      shelfDetail: s.snapshot.shelf_detail,
      exploreLoading: s.snapshot.explore_loading,
      moodTiles: s.snapshot.mood_tiles,
      exploreShelves: s.snapshot.explore_shelves,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);

  if (mode === "moodCategory") {
    return (
      <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-7">
        <h1 className="text-3xl font-bold tracking-tight">
          {moodPageTitle || t.moodAndGenre}
        </h1>
        {moodPageLoading && moodPageShelves.length === 0 ? (
          <div className="text-sm text-[var(--ink-muted)]">{t.loading}</div>
        ) : (
          moodPageShelves.map((shelf) => (
            <section key={shelf.title} className="sonata-shelf space-y-3">
              <h2 className="text-lg font-semibold text-[var(--ink-primary)]">
                {localizeShelfTitle(shelf.title, language)}
              </h2>
              {shelf.tracks.length > 0 ? (
                <div>
                  {shelf.tracks.map((tr, idx) => (
                    <TrackRow
                      key={`${tr.id}-${idx}`}
                      track={tr}
                      index={idx}
                      allTracks={shelf.tracks}
                      showCover
                      showAlbum
                    />
                  ))}
                </div>
              ) : (
                <HorizontalScroller contentClassName="gap-3 py-1">
                  {shelf.cards.map((card) => (
                    <MediaCard key={card.id} card={card} shelfCards={shelf.cards} />
                  ))}
                </HorizontalScroller>
              )}
            </section>
          ))
        )}
      </div>
    );
  }

  if (mode === "shelfDetail" && shelfDetail) {
    const shelf = shelfDetail;
    return (
      <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-6">
        <h1 className="text-3xl font-bold tracking-tight">
          {localizeShelfTitle(shelf.title, language)}
        </h1>
        {shelf.tracks.length > 0 ? (
          <div>
            {shelf.tracks.map((tr, idx) => (
              <TrackRow
                key={`${tr.id}-${idx}`}
                track={tr}
                index={idx}
                allTracks={shelf.tracks}
                showCover
                showAlbum
              />
            ))}
          </div>
        ) : (
          <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
            {shelf.cards.map((card) => (
              <MediaCard key={card.id} card={card} layout="grid" />
            ))}
          </div>
        )}
      </div>
    );
  }

  const featuredTrackShelf = exploreShelves.find((s) => s.tracks.length >= 3);
  const remainingShelves = featuredTrackShelf
    ? exploreShelves.filter((s) => s !== featuredTrackShelf)
    : exploreShelves;

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-6 @md:px-10 pt-6 pb-12 flex flex-col gap-8">
      <div className="flex items-center justify-between">
        <h1 className="text-[30px] font-extrabold tracking-tight">{t.explore}</h1>
        <Button
          size="sm"
          variant="tonal"
          onClick={() => void dispatch({ type: "RefreshExplore" })}
        >
          <RefreshCw className={cn("h-3.5 w-3.5", exploreLoading && "animate-spin")} />
          {t.refresh}
        </Button>
      </div>

      {moodTiles.length > 0 && (
        <section className="space-y-3.5">
          <h2 className="text-[20px] font-bold tracking-tight">{t.moodsAndGenres}</h2>
          <div className="grid grid-cols-2 @md:grid-cols-3 @xl:grid-cols-5 gap-3">
            {moodTiles.map((tile) => (
              <button
                key={`${tile.browse_id}-${tile.params}`}
                type="button"
                onClick={() =>
                  void dispatch({
                    type: "OpenMoodCategory",
                    title: tile.title,
                    browse_id: tile.browse_id,
                    params: tile.params,
                  })
                }
                className="flex h-[74px] items-center justify-between rounded-xl bg-[var(--md-surface-container-low)] px-4 text-left transition-colors hover:bg-[var(--md-surface-container-high)]"
              >
                <span className="truncate text-[13px] font-bold text-[var(--md-on-surface)]">
                  {tile.title}
                </span>
                <ChevronRight className="h-4 w-4 shrink-0 text-[var(--md-primary)]" />
              </button>
            ))}
          </div>
        </section>
      )}

      {featuredTrackShelf && (
        <section className="space-y-3.5">
          <button
            type="button"
            onClick={() => void dispatch({ type: "OpenShelfDetail", shelf: featuredTrackShelf })}
            className="inline-flex items-center gap-1 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]"
          >
            <span>{localizeShelfTitle(featuredTrackShelf.title, language)}</span>
            <ChevronRight className="h-4 w-4 text-[var(--md-outline)]" />
          </button>
          <div className="grid grid-cols-1 @xl:grid-cols-2 gap-6 items-stretch">
            <div className="flex min-h-[228px] overflow-hidden rounded-2xl border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)]">
              <div className="flex min-w-0 flex-1 flex-col justify-between p-5">
                <div>
                  <h3 className="line-clamp-2 text-2xl font-extrabold tracking-tight text-[var(--md-on-surface)]">
                    {localizeShelfTitle(featuredTrackShelf.title, language)}
                  </h3>
                  <p className="mt-1.5 text-xs text-[var(--md-on-surface-variant)]">
                    {featuredTrackShelf.tracks.length} {t.tracks}
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() =>
                    void dispatch({
                      type: "PlayTracks",
                      tracks: featuredTrackShelf.tracks,
                      start_index: 0,
                      shuffle: false,
                    })
                  }
                  aria-label={`${t.play} ${featuredTrackShelf.title}`}
                  className="matte-btn flex size-12 items-center justify-center rounded-full bg-[var(--md-primary)] text-[var(--md-on-primary)] shadow-md hover:opacity-92"
                >
                  <Play className="size-5 translate-x-[0.5px] fill-current" />
                </button>
              </div>
              <div className="w-[216px] shrink-0">
                <ArtworkImage
                  src={featuredTrackShelf.tracks[0]?.thumbnail_url}
                  alt={featuredTrackShelf.title}
                  className="size-full"
                  rounded="rounded-none"
                />
              </div>
            </div>

            <div className="flex flex-col justify-center">
              <div className="mb-1.5 px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--md-outline)]">
                {t.tracks}
              </div>
              <div className="space-y-0.5">
                {featuredTrackShelf.tracks.slice(0, 5).map((tr, idx) => (
                  <button
                    key={`${tr.id}-${idx}`}
                    type="button"
                    onClick={() =>
                      void dispatch({
                        type: "PlayTracks",
                        tracks: featuredTrackShelf.tracks,
                        start_index: idx,
                        shuffle: false,
                      })
                    }
                    className="flex w-full min-w-0 items-center gap-3 rounded-lg px-3 py-2 text-left transition-colors hover:bg-[var(--md-surface-container-low)]"
                  >
                    <span className="w-5 shrink-0 text-xs font-semibold tabular-nums text-[var(--md-outline)]">
                      {String(idx + 1).padStart(2, "0")}.
                    </span>
                    <span className="min-w-0 flex-1 truncate text-[13.5px] font-semibold text-[var(--md-on-surface)]">
                      {tr.title}
                    </span>
                    <span className="max-w-[40%] truncate text-xs text-[var(--md-on-surface-variant)]">
                      {tr.artist}
                    </span>
                  </button>
                ))}
              </div>
            </div>
          </div>
        </section>
      )}

      {remainingShelves.map((shelf) => (
        <section key={shelf.title} className="sonata-shelf space-y-3.5">
          <button
            type="button"
            onClick={() => void dispatch({ type: "OpenShelfDetail", shelf })}
            className="inline-flex items-center gap-1 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]"
          >
            <span>{localizeShelfTitle(shelf.title, language)}</span>
            <ChevronRight className="h-4 w-4 text-[var(--md-outline)]" />
          </button>
          {shelf.tracks.length > 0 ? (
            <div>
              {shelf.tracks.slice(0, 10).map((tr, idx) => (
                <TrackRow
                  key={`${tr.id}-${idx}`}
                  track={tr}
                  index={idx}
                  allTracks={shelf.tracks}
                  showCover
                />
              ))}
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
      ))}
    </div>
  );
}
