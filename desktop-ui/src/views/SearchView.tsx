import { Play, Puzzle, Search } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { MediaCard } from "@/components/MediaCard";
import { TrackRow } from "@/components/TrackRow";
import { Button } from "@/components/ui/button";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import {
  getExtensionsSnapshot,
  handleExtensionUrl,
  searchExtension,
  type ExtensionSearchResultDto,
  type InstalledExtensionViewDto,
} from "@/lib/extensionsIpc";
import { getStrings } from "@/lib/i18n";
import { createDebouncedCallback } from "@/lib/timing";
import { useSonataStore } from "@/store/useSonataStore";

export function SearchView() {
  const {
    language,
    searchQuery,
    searchRich,
    searchResults,
    searchLoading,
    searchSuggestions,
    recentSearches,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      searchQuery: s.snapshot.search_query,
      searchRich: s.snapshot.search_rich,
      searchResults: s.snapshot.search_results,
      searchLoading: s.snapshot.search_loading,
      searchSuggestions: s.snapshot.search_suggestions,
      recentSearches: s.snapshot.recent_searches,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const [query, setQuery] = useState(searchQuery);
  const [metadataExts, setMetadataExts] = useState<InstalledExtensionViewDto[]>([]);
  const [activeExtId, setActiveExtId] = useState<string | null>(null);
  const [extResult, setExtResult] = useState<ExtensionSearchResultDto | null>(null);
  const [extLoading, setExtLoading] = useState(false);
  const [extError, setExtError] = useState<string | null>(null);
  const t = getStrings(language);

  useEffect(() => {
    void getExtensionsSnapshot()
      .then((snap) => {
        setMetadataExts(snap.installed.filter((e) => e.enabled && e.roles.metadata));
      })
      .catch(() => {});
  }, []);

  const debouncedSuggest = useMemo(
    () =>
      createDebouncedCallback((q: string) => {
        void dispatch({ type: "FetchSearchSuggestions", query: q });
      }, 200),
    [dispatch],
  );

  useEffect(() => () => debouncedSuggest.cancel(), [debouncedSuggest]);

  useEffect(() => {
    setQuery(searchQuery);
  }, [searchQuery]);

  const runSearch = (q: string) => {
    const trimmed = q.trim();
    if (!trimmed) return;
    debouncedSuggest.cancel();
    setQuery(trimmed);
    if (/^https?:\/\//i.test(trimmed)) {
      setExtLoading(true);
      setExtError(null);
      void handleExtensionUrl(trimmed)
        .then((matched) => {
          if (!matched) {
            void dispatch({ type: "Search", query: trimmed });
            return;
          }
          const tracks =
            "track" in matched
              ? [matched.track]
              : "album" in matched
                ? matched.album.tracks
                : "playlist" in matched
                  ? matched.playlist.tracks
                  : matched.artist.topTracks;
          setActiveExtId("url");
          setExtResult({
            extensionId: "url",
            tracks,
            albums: [],
            artists: [],
            playlists: [],
          });
        })
        .catch((err) => setExtError(String(err)))
        .finally(() => setExtLoading(false));
      return;
    }
    if (activeExtId && activeExtId !== "url") {
      setExtLoading(true);
      setExtError(null);
      void searchExtension(activeExtId, trimmed)
        .then((res) => setExtResult(res))
        .catch((err) => setExtError(String(err)))
        .finally(() => setExtLoading(false));
      return;
    }
    void dispatch({ type: "Search", query: trimmed });
  };

  const songs =
    searchRich.songs.length > 0
      ? searchRich.songs
      : searchResults;
  const topTrack = searchRich.top_track || songs[0];
  const topCard = searchRich.top_result;

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-6">
      <form
        onSubmit={(e) => {
          e.preventDefault();
          runSearch(query);
        }}
        className="flex items-center gap-2.5"
      >
        <div className="relative flex-1 max-w-xl">
          <Search className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-[var(--ink-muted)]" />
          <input
            type="text"
            autoFocus
            value={query}
            onChange={(e) => {
              const next = e.target.value;
              setQuery(next);
              if (next.trim().length > 1) {
                debouncedSuggest.call(next);
              } else {
                debouncedSuggest.cancel();
              }
            }}
            placeholder={t.searchPlaceholder}
            className="h-10 w-full rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] pl-10 pr-4 text-sm text-[var(--ink-primary)] placeholder:text-[var(--ink-muted)] focus:border-[var(--border-strong)] focus:outline-none"
          />
        </div>
        <Button type="submit" size="pill" variant="default">
          {t.search}
        </Button>
      </form>

      {metadataExts.length > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => {
              setActiveExtId(null);
              setExtResult(null);
              setExtError(null);
            }}
            className={`rounded-full border px-3 py-1 text-xs transition ${
              activeExtId === null
                ? "border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]"
                : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
            }`}
          >
            Built-in
          </button>
          {metadataExts.map((ext) => (
            <button
              key={ext.id}
              type="button"
              onClick={() => {
                setActiveExtId(ext.id);
                setExtResult(null);
                setExtError(null);
              }}
              className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs transition ${
                activeExtId === ext.id
                  ? "border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]"
                  : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
              }`}
            >
              <Puzzle className="h-3 w-3" />
              {ext.manifest.displayName || ext.id}
            </button>
          ))}
        </div>
      )}

      {activeExtId && (
        <div className="space-y-3">
          {extLoading && <div className="py-6 text-sm text-[var(--ink-muted)]">{t.searching}</div>}
          {extError && (
            <div className="rounded-lg border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-300">
              {extError}
            </div>
          )}
          {extResult && extResult.tracks.length > 0 && (
            <div className="space-y-1">
              {extResult.tracks.map((track, idx) => (
                <TrackRow
                  key={`${track.id}-${idx}`}
                  track={track}
                  index={idx}
                  allTracks={extResult.tracks}
                  showCover
                  showAlbum
                />
              ))}
            </div>
          )}
        </div>
      )}

      {/* Suggestions & Recent Searches */}
      {!searchLoading &&
        songs.length === 0 &&
        (searchSuggestions.length > 0 || recentSearches.length > 0) && (
          <div className="space-y-4">
            {searchSuggestions.length > 0 && (
              <div className="flex flex-wrap gap-2">
                {searchSuggestions.map((sug) => (
                  <button
                    key={sug}
                    type="button"
                    onClick={() => runSearch(sug)}
                    className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3 py-1.5 text-xs text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  >
                    {sug}
                  </button>
                ))}
              </div>
            )}
            {recentSearches.length > 0 && (
              <div>
                <h2 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
                  {t.recentSearches}
                </h2>
                <div className="flex flex-wrap gap-2">
                  {recentSearches.map((recent) => (
                    <button
                      key={recent}
                      type="button"
                      onClick={() => runSearch(recent)}
                      className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3 py-1.5 text-xs text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                    >
                      {recent}
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
        )}

      {searchLoading ? (
        <div className="py-12 text-sm text-[var(--ink-muted)]">{t.searching}</div>
      ) : (
        (songs.length > 0 ||
          topCard ||
          searchRich.albums.length > 0 ||
          searchRich.artists.length > 0) && (
          <div className="space-y-6">
            {/* Top Result Banner */}
            {(topCard || topTrack) && (
              <div className="grid grid-cols-1 @lg:grid-cols-[340px_1fr] gap-5">
                <div className="rounded-2xl border border-[var(--border-hairline)] bg-[var(--bg-elevated)] p-4 flex items-center gap-4">
                  <ArtworkImage
                    src={topCard?.thumbnail_url || topTrack?.thumbnail_url}
                    alt={topCard?.title || topTrack?.title || t.topResult}
                    className="h-20 w-20"
                    rounded={topCard?.is_artist ? "rounded-full" : "rounded-xl"}
                  />
                  <div className="min-w-0 flex-1">
                    <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
                      {t.topResult}
                    </span>
                    <div className="mt-0.5 truncate text-lg font-bold text-[var(--ink-primary)]">
                      {topCard?.title || topTrack?.title}
                    </div>
                    <div className="truncate text-xs text-[var(--ink-secondary)]">
                      {topCard?.subtitle || topTrack?.artist}
                    </div>
                    {topTrack && (
                      <Button
                        size="sm"
                        variant="accent"
                        className="mt-2.5 h-7 rounded-full px-3 text-xs"
                        onClick={() =>
                          void dispatch({
                            type: "PlayTracks",
                            tracks: songs.length > 0 ? songs : [topTrack],
                            start_index: 0,
                            shuffle: false,
                          })
                        }
                      >
                        <Play className="h-3 w-3 fill-current" />
                        {t.play}
                      </Button>
                    )}
                  </div>
                </div>
              </div>
            )}

            <Tabs defaultValue="songs">
              <TabsList>
                <TabsTrigger value="songs">{t.songs} ({songs.length})</TabsTrigger>
                <TabsTrigger value="albums">
                  {t.albums} ({searchRich.albums.length})
                </TabsTrigger>
                <TabsTrigger value="artists">
                  {t.artists} ({searchRich.artists.length})
                </TabsTrigger>
                <TabsTrigger value="playlists">
                  {t.playlists} ({searchRich.playlists.length})
                </TabsTrigger>
              </TabsList>

              <TabsContent value="songs">
                {songs.map((track, idx) => (
                  <TrackRow
                    key={`${track.id}-${idx}`}
                    track={track}
                    index={idx}
                    allTracks={songs}
                    showCover
                    showAlbum
                  />
                ))}
              </TabsContent>

              <TabsContent value="albums">
                <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
                  {searchRich.albums.map((card) => (
                    <MediaCard key={card.id} card={card} layout="grid" />
                  ))}
                </div>
              </TabsContent>

              <TabsContent value="artists">
                <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
                  {searchRich.artists.map((card) => (
                    <MediaCard key={card.id} card={card} layout="grid" />
                  ))}
                </div>
              </TabsContent>

              <TabsContent value="playlists">
                <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-3">
                  {searchRich.playlists.map((card) => (
                    <MediaCard key={card.id} card={card} layout="grid" />
                  ))}
                </div>
              </TabsContent>
            </Tabs>
          </div>
        )
      )}
    </div>
  );
}
