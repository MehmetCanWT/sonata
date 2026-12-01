import { ChevronRight, RefreshCw } from "lucide-react";
import { useShallow } from "zustand/react/shallow";
import { HorizontalScroller } from "@/components/HorizontalScroller";
import { MediaCard } from "@/components/MediaCard";
import { TrackRow } from "@/components/TrackRow";
import { Button } from "@/components/ui/button";
import { getStrings } from "@/lib/i18n";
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
            <section key={shelf.title} className="space-y-3">
              <h2 className="text-lg font-semibold text-[var(--ink-primary)]">{shelf.title}</h2>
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
        <h1 className="text-3xl font-bold tracking-tight">{shelf.title}</h1>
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

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-32 flex flex-col gap-7">
      <div className="flex items-center justify-between">
        <h1 className="text-3xl font-bold tracking-tight">{t.explore}</h1>
        <Button
          size="sm"
          variant="ghost"
          onClick={() => void dispatch({ type: "RefreshExplore" })}
        >
          <RefreshCw className={cn("h-3.5 w-3.5", exploreLoading && "animate-spin")} />
          {t.refresh}
        </Button>
      </div>

      {moodTiles.length > 0 && (
        <section className="space-y-3">
          <h2 className="text-lg font-semibold">{t.moodsAndGenres}</h2>
          <div className="grid grid-cols-2 @md:grid-cols-3 @xl:grid-cols-4 gap-2.5">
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
                className="matte-card matte-card-interactive flex h-12 items-center justify-between rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3.5 text-left"
              >
                <span className="truncate text-xs font-semibold text-[var(--ink-primary)]">
                  {tile.title}
                </span>
                <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
              </button>
            ))}
          </div>
        </section>
      )}

      {exploreShelves.map((shelf) => (
        <section key={shelf.title} className="space-y-3">
          <button
            type="button"
            onClick={() => void dispatch({ type: "OpenShelfDetail", shelf })}
            className="inline-flex items-center gap-1 text-lg font-semibold text-[var(--ink-primary)]"
          >
            <span>{shelf.title}</span>
            <ChevronRight className="h-4 w-4 text-[var(--ink-muted)]" />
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
            <HorizontalScroller contentClassName="gap-3 py-1">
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
