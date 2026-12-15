import { Play, Puzzle, Radio, Search } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { MediaCard } from "@/components/MediaCard";
import {
  getCatalogProviderLabel,
  ProviderBrandIcon,
} from "@/components/StreamingPlatformPicker";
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
import { getStrings } from "@/i18n";
import { createDebouncedCallback } from "@/lib/timing";
import { useSonataStore } from "@/store/useSonataStore";

export function SearchView() {
  const {
    language,
    activeProvider,
    searchQuery,
    searchRich,
    searchResults,
    searchLoading,
    searchSuggestions,
    recentSearches,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      activeProvider: s.snapshot.provider_state?.active_provider ?? "you_tube_music",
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

  const openTopCard = (card: NonNullable<typeof topCard>) => {
    const kind =
      card.kind ?? (card.is_artist ? "Artist" : card.is_album ? "Album" : "Playlist");
    if (kind === "Artist") {
      void dispatch({ type: "OpenArtist", id: card.id });
    } else if (kind === "Album") {
      void dispatch({
        type: "OpenAlbum",
        album_id: card.id,
        title: card.title,
        artist: card.subtitle,
        thumbnail_url: card.thumbnail_url,
      });
    } else {
      void dispatch({
        type: "OpenCollection",
        id: card.id,
        title: card.title,
        subtitle: card.subtitle,
        thumbnail_url: card.thumbnail_url,
        editable: false,
      });
    }
  };

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-6 @md:px-10 pt-6 pb-12 flex flex-col gap-6">
      <form
        onSubmit={(e) => {
          e.preventDefault();
          runSearch(query);
        }}
        className="flex flex-wrap items-center gap-2.5"
      >
        <div className="relative min-w-0 flex-1 max-w-xl">
          <Search className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-[var(--md-outline)]" />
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
            className="h-11 w-full rounded-xl bg-[var(--md-surface-container-high)] pl-10 pr-4 text-sm text-[var(--md-on-surface)] placeholder:text-[var(--md-outline)] focus:bg-[var(--md-surface-container-highest)] focus:outline-none focus:ring-1 focus:ring-[var(--md-primary)]"
          />
        </div>
        <Button type="submit" size="pill" variant="default">
          {t.search}
        </Button>
      </form>

      <div className="flex flex-wrap items-center gap-2">
        <button
          type="button"
          data-testid="search-active-provider-pill"
          onClick={() => {
            setActiveExtId(null);
            setExtResult(null);
            setExtError(null);
          }}
          className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-medium transition ${
            activeExtId === null
              ? "border-[var(--ink-primary)] bg-[var(--ink-primary)] text-[var(--bg-canvas)]"
              : "border-[var(--border-hairline)] bg-[var(--bg-elevated)] text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
          }`}
        >
          <ProviderBrandIcon provider={activeProvider} size={14} />
          <span>{getCatalogProviderLabel(activeProvider)}</span>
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
          searchRich.artists.length > 0 ||
          searchRich.playlists.length > 0) && (
          <div className="space-y-6">
            {(topCard || topTrack) && (
              <div className="grid grid-cols-1 @xl:grid-cols-[minmax(260px,40%)_minmax(0,60%)] overflow-hidden rounded-2xl bg-[var(--md-surface-container-low)] border border-[var(--border-hairline)]">
                <div className="flex flex-col items-center justify-center p-6 text-center @xl:border-r @xl:border-[var(--border-hairline)]">
                  {topCard ? (
                    <button
                      type="button"
                      onClick={() => openTopCard(topCard)}
                      className="flex max-w-full flex-col items-center rounded-xl p-1 transition-opacity hover:opacity-85"
                    >
                      <ArtworkImage
                        src={topCard.thumbnail_url || topTrack?.thumbnail_url}
                        alt={topCard.title || topTrack?.title || t.topResult}
                        className="size-32 shrink-0"
                        rounded={topCard.is_artist ? "rounded-full" : "rounded-2xl"}
                      />
                      <div className="mt-4 max-w-full truncate text-xl font-extrabold tracking-tight text-[var(--md-on-surface)]">
                        {topCard.title || topTrack?.title}
                      </div>
                      <div className="mt-1 max-w-full truncate text-xs text-[var(--md-on-surface-variant)]">
                        {topCard.subtitle || topTrack?.artist}
                      </div>
                    </button>
                  ) : (
                    <>
                      <ArtworkImage
                        src={topTrack?.thumbnail_url}
                        alt={topTrack?.title || t.topResult}
                        className="size-32 shrink-0"
                        rounded="rounded-2xl"
                      />
                      <div className="mt-4 max-w-full truncate text-xl font-extrabold tracking-tight text-[var(--md-on-surface)]">
                        {topTrack?.title}
                      </div>
                      <div className="mt-1 max-w-full truncate text-xs text-[var(--md-on-surface-variant)]">
                        {topTrack?.artist}
                      </div>
                    </>
                  )}
                  {topTrack && (
                    <div className="mt-4 flex flex-wrap items-center justify-center gap-2.5">
                      <Button
                        size="sm"
                        variant="default"
                        className="h-9 rounded-xl px-4 text-xs font-semibold"
                        onClick={() =>
                          void dispatch({
                            type: "PlayTracks",
                            tracks: songs.length > 0 ? songs : [topTrack],
                            start_index: 0,
                            shuffle: false,
                          })
                        }
                      >
                        <Play className="h-3.5 w-3.5 fill-current" />
                        {t.play}
                      </Button>
                      <Button
                        size="sm"
                        variant="outline"
                        className="h-9 rounded-xl px-3.5 text-xs font-semibold"
                        onClick={() =>
                          void dispatch({ type: "StartTrackRadio", track: topTrack })
                        }
                      >
                        <Radio className="h-3.5 w-3.5" />
                        {t.startRadio}
                      </Button>
                    </div>
                  )}
                </div>

                <div className="flex min-w-0 flex-col justify-center p-5">
                  <div className="mb-2 px-3 text-base font-bold text-[var(--md-on-surface)]">
                    {t.topSongs}
                  </div>
                  <div className="space-y-0.5">
                    {songs.slice(0, 5).map((track, idx) => (
                      <TrackRow
                        key={`top-${track.id}-${idx}`}
                        track={track}
                        index={idx}
                        allTracks={songs}
                        showCover
                      />
                    ))}
                  </div>
                </div>
              </div>
            )}

            <Tabs defaultValue="songs">
              <TabsList className="h-auto w-full justify-start gap-6 rounded-none border-b border-[var(--border-hairline)] bg-transparent p-0">
                <TabsTrigger
                  value="songs"
                  className="rounded-none border-b-2 border-transparent bg-transparent px-0 pb-2.5 pt-1 text-sm font-semibold text-[var(--md-on-surface-variant)] data-[state=active]:border-[var(--md-primary)] data-[state=active]:bg-transparent data-[state=active]:text-[var(--md-on-surface)] data-[state=active]:shadow-none"
                >
                  {t.songs} ({songs.length})
                </TabsTrigger>
                <TabsTrigger
                  value="albums"
                  className="rounded-none border-b-2 border-transparent bg-transparent px-0 pb-2.5 pt-1 text-sm font-semibold text-[var(--md-on-surface-variant)] data-[state=active]:border-[var(--md-primary)] data-[state=active]:bg-transparent data-[state=active]:text-[var(--md-on-surface)] data-[state=active]:shadow-none"
                >
                  {t.albums} ({searchRich.albums.length})
                </TabsTrigger>
                <TabsTrigger
                  value="artists"
                  className="rounded-none border-b-2 border-transparent bg-transparent px-0 pb-2.5 pt-1 text-sm font-semibold text-[var(--md-on-surface-variant)] data-[state=active]:border-[var(--md-primary)] data-[state=active]:bg-transparent data-[state=active]:text-[var(--md-on-surface)] data-[state=active]:shadow-none"
                >
                  {t.artists} ({searchRich.artists.length})
                </TabsTrigger>
                <TabsTrigger
                  value="playlists"
                  className="rounded-none border-b-2 border-transparent bg-transparent px-0 pb-2.5 pt-1 text-sm font-semibold text-[var(--md-on-surface-variant)] data-[state=active]:border-[var(--md-primary)] data-[state=active]:bg-transparent data-[state=active]:text-[var(--md-on-surface)] data-[state=active]:shadow-none"
                >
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
