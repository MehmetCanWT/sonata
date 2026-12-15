import {
  Check,
  ChevronLeft,
  ChevronRight,
  Download,
  MoreHorizontal,
  Play,
  Radio,
  Star,
  UserCheck,
  UserPlus,
} from "lucide-react";
import { useEffect, useState } from "react";
import { useShallow } from "zustand/react/shallow";
import { ArtworkImage } from "@/components/ArtworkImage";
import { HorizontalScroller } from "@/components/HorizontalScroller";
import { MediaCard } from "@/components/MediaCard";
import { TrackContextMenu } from "@/components/TrackContextMenu";
import { TrackRow } from "@/components/TrackRow";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { getStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

export function ArtistView() {
  const {
    language,
    artist,
    artistLoading,
    artistError,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      artist: s.snapshot.artist_page,
      artistLoading: s.snapshot.artist_loading,
      artistError: s.snapshot.artist_error,
    })),
  );
  const downloadedTrackIdsSet = useSonataStore((s) => s.downloadedTrackIdsSet);
  const pinnedCollections = useSonataStore((s) => s.settings.pinned_collections);
  const dispatch = useSonataStore((s) => s.dispatch);
  const togglePin = useSonataStore((s) => s.togglePinCollection);

  const [topSongPage, setTopSongPage] = useState(0);
  const t = getStrings(language);

  useEffect(() => {
    setTopSongPage(0);
  }, [artist?.id]);
  if (artistLoading && !artist) {
    return (
      <div className="flex h-full items-center justify-center text-sm text-[var(--ink-secondary)]">
        {t.loadingArtist}
      </div>
    );
  }
  if (!artist) {
    return (
      <div className="flex h-full items-center justify-center text-sm text-[var(--ink-muted)]">
        {artistError || t.selectArtistPrompt}
      </div>
    );
  }

  const avatarSrc =
    artist.thumbnail_url ||
    artist.banner_url ||
    artist.top_tracks[0]?.thumbnail_url ||
    artist.albums[0]?.thumbnail_url ||
    artist.singles[0]?.thumbnail_url;
  const latestRelease = artist.albums[0] || artist.singles[0];
  const topSongs = artist.top_tracks;
  const isLibraryTracksOnly =
    !latestRelease && artist.albums.length === 0 && artist.singles.length === 0;
  const pageCount = Math.max(1, Math.ceil(topSongs.length / 6));
  const pagedSongs = topSongs.slice(topSongPage * 6, topSongPage * 6 + 6);
  const isPinned = pinnedCollections.some((p) => p.id === artist.id);

  const downloadAllArtistSongs = () => {
    if (topSongs.length === 0) return;
    void dispatch({
      type: "DownloadCollection",
      collection_id: artist.id || `artist:${artist.name}`,
      title: artist.name,
      source: topSongs[0]?.source ?? "YouTubeMusic",
      artwork_url: artist.thumbnail_url ?? topSongs[0]?.thumbnail_url ?? null,
      tracks: topSongs,
    });
  };

  return (
    <div className="sonata-scroll h-full overflow-y-auto pb-12">
      {/* Zero-noise flat-canvas circular artist hero (Deezer 05-artist-page pattern) */}
      <div className="px-6 @md:px-10 pt-8 pb-6">
        <div className="flex flex-col @md:flex-row items-start @md:items-center gap-6 @lg:gap-9">
          <ArtworkImage
            src={avatarSrc}
            alt={artist.name}
            className="size-44 @md:size-52 @lg:size-56 shrink-0 shadow-lg"
            rounded="rounded-full"
          />

          <div className="min-w-0 flex-1">
            <h1 className="text-3xl @md:text-5xl font-extrabold leading-[1.05] tracking-[-0.03em] text-[var(--md-on-surface)]">
              {artist.name}
            </h1>
            <p className="mt-2 text-sm text-[var(--md-on-surface-variant)]">
              {artist.subscribers || t.artistLabel}
            </p>

            <div className="mt-5 flex flex-wrap items-center gap-2.5">
              <button
                type="button"
                disabled={topSongs.length === 0}
                onClick={() =>
                  void dispatch({
                    type: "PlayTracks",
                    tracks: topSongs,
                    start_index: 0,
                    shuffle: false,
                  })
                }
                aria-label={`${t.play} ${artist.name}`}
                className="matte-btn inline-flex h-11 items-center gap-2 rounded-2xl bg-[var(--md-primary)] px-5 text-sm font-bold text-[var(--md-on-primary)] shadow-md hover:opacity-92 disabled:opacity-40"
              >
                <Play className="h-4 w-4 fill-current" />
                <span>{t.play}</span>
              </button>

              <button
                type="button"
                onClick={() =>
                  void dispatch({
                    type: "ToggleFollowArtist",
                    channel_id: artist.channel_id || artist.id,
                    subscribe: !artist.is_subscribed,
                  })
                }
                aria-pressed={Boolean(artist.is_subscribed)}
                className={cn(
                  "matte-btn inline-flex h-11 items-center gap-1.5 rounded-full border px-4 text-xs font-semibold transition-colors",
                  artist.is_subscribed
                    ? "border-[var(--md-primary)] bg-[var(--md-primary-container)] text-[var(--md-on-primary-container)]"
                    : "border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface)] hover:bg-[var(--md-surface-container-high)]",
                )}
              >
                {artist.is_subscribed ? (
                  <UserCheck className="h-3.5 w-3.5" />
                ) : (
                  <UserPlus className="h-3.5 w-3.5" />
                )}
                <span>{artist.is_subscribed ? t.followingArtist : t.followArtist}</span>
              </button>

              <button
                type="button"
                onClick={() =>
                  void togglePin({
                    id: artist.id,
                    title: artist.name,
                    subtitle: t.artistLabel,
                    thumbnail_url: artist.thumbnail_url,
                    is_album: false,
                    is_artist: true,
                  })
                }
                aria-label={t.pinArtist}
                className="matte-btn flex h-10 w-10 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:bg-[var(--md-surface-container-high)] hover:text-[var(--md-on-surface)]"
              >
                <Star className={isPinned ? "h-4 w-4 fill-current text-[var(--md-primary)]" : "h-4 w-4"} />
              </button>

              {topSongs.length > 0 && (
                <button
                  type="button"
                  onClick={downloadAllArtistSongs}
                  aria-label={t.downloadAll}
                  title={t.downloadAll}
                  className="matte-btn flex h-10 w-10 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:bg-[var(--md-surface-container-high)] hover:text-[var(--md-on-surface)]"
                >
                  <Download className="h-4 w-4" />
                </button>
              )}

              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <button
                    type="button"
                    aria-label={t.artistOptions}
                    className="matte-btn flex h-10 w-10 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:bg-[var(--md-surface-container-high)] hover:text-[var(--md-on-surface)]"
                  >
                    <MoreHorizontal className="h-4 w-4" />
                  </button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="start">
                  {topSongs[0] && (
                    <DropdownMenuItem
                      onSelect={() => void dispatch({ type: "StartTrackRadio", track: topSongs[0] })}
                    >
                      <Radio className="h-3.5 w-3.5" />
                      {t.startRadio}
                    </DropdownMenuItem>
                  )}
                  <DropdownMenuItem
                    onSelect={() =>
                      void togglePin({
                        id: artist.id,
                        title: artist.name,
                        subtitle: t.artistLabel,
                        thumbnail_url: artist.thumbnail_url,
                        is_album: false,
                        is_artist: true,
                      })
                    }
                  >
                    <Star className="h-3.5 w-3.5" />
                    {isPinned ? t.unpinFromSidebar : t.pinToSidebar}
                  </DropdownMenuItem>
                  {topSongs.length > 0 && (
                    <DropdownMenuItem onSelect={downloadAllArtistSongs}>
                      <Download className="h-3.5 w-3.5" />
                      {t.downloadAll}
                    </DropdownMenuItem>
                  )}
                </DropdownMenuContent>
              </DropdownMenu>
            </div>
          </div>
        </div>
      </div>

      {/* Asymmetric 2-column body (Deezer 05: ~68% elevated Top Tracks card + ~30% right rail) */}
      <div
        className={cn(
          "grid grid-cols-1 gap-7 border-t border-[var(--border-hairline)] px-6 @md:px-10 pt-6",
          latestRelease && "@xl:grid-cols-[minmax(0,1fr)_300px]",
        )}
      >
        <section className="min-w-0">
          <div className="mb-3.5 flex items-center justify-between">
            <h2 className="text-[20px] font-bold tracking-tight text-[var(--md-on-surface)] flex items-center gap-1">
              {t.topSongs}
              <ChevronRight className="h-4 w-4 text-[var(--md-outline)]" />
            </h2>
            {!isLibraryTracksOnly && pageCount > 1 && (
              <div className="flex items-center gap-1">
                <button
                  type="button"
                  disabled={topSongPage === 0}
                  onClick={() => setTopSongPage((p) => Math.max(0, p - 1))}
                  aria-label={t.previousTopSongs}
                  className="flex h-7 w-7 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)] disabled:opacity-35"
                >
                  <ChevronLeft className="h-4 w-4" />
                </button>
                <button
                  type="button"
                  disabled={topSongPage >= pageCount - 1}
                  onClick={() => setTopSongPage((p) => Math.min(pageCount - 1, p + 1))}
                  aria-label={t.nextTopSongs}
                  className="flex h-7 w-7 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--md-surface-container-low)] text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)] disabled:opacity-35"
                >
                  <ChevronRight className="h-4 w-4" />
                </button>
              </div>
            )}
          </div>

          {isLibraryTracksOnly ? (
            <div className="rounded-2xl bg-[var(--md-surface-container-low)] p-2">
              {topSongs.map((track, i) => (
                <TrackRow
                  key={`${track.id}-${i}`}
                  track={track}
                  index={i}
                  allTracks={topSongs}
                  showCover
                  showAlbum
                />
              ))}
            </div>
          ) : (
            <div className="rounded-2xl bg-[var(--md-surface-container-low)] p-3 space-y-0.5">
              {pagedSongs.map((track, i) => {
                const globalIdx = topSongPage * 6 + i;
                const isDownloaded = downloadedTrackIdsSet.has(track.id);
                const playSong = () =>
                  void dispatch({
                    type: "PlayTracks",
                    tracks: topSongs,
                    start_index: globalIdx,
                    shuffle: false,
                  });
                return (
                  <TrackContextMenu
                    key={`${track.id}-${globalIdx}`}
                    track={track}
                    onPlay={playSong}
                  >
                    <div className="group flex h-[52px] min-w-0 items-center gap-3 rounded-xl px-2.5 transition-colors hover:bg-[var(--md-surface-container-high)]">
                      <button
                        type="button"
                        onClick={playSong}
                        className="flex min-w-0 flex-1 items-center gap-3 text-left"
                      >
                        <ArtworkImage
                          src={track.thumbnail_url}
                          alt={track.title}
                          className="size-10 shrink-0"
                          rounded="rounded-md"
                        />
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5 min-w-0">
                            <span className="text-xs font-semibold tabular-nums text-[var(--md-outline)]">
                              {globalIdx + 1}.
                            </span>
                            <span className="truncate text-[13.5px] font-semibold text-[var(--md-on-surface)]">
                              {track.title}
                            </span>
                          </div>
                          <div className="truncate text-xs text-[var(--md-on-surface-variant)]">
                            {track.album || track.artist}
                          </div>
                        </div>
                      </button>
                      <button
                        type="button"
                        aria-label={isDownloaded ? t.downloaded : t.download}
                        title={isDownloaded ? t.downloaded : t.download}
                        onClick={() =>
                          void dispatch({
                            type: "DownloadTrack",
                            track,
                            collection_id: artist.id,
                            collection_title: artist.name,
                          })
                        }
                        className={cn(
                          "flex h-8 w-8 shrink-0 items-center justify-center rounded-full transition-opacity",
                          isDownloaded
                            ? "text-[var(--md-primary)] opacity-100"
                            : "text-[var(--md-outline)] opacity-0 group-hover:opacity-100 hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]",
                        )}
                      >
                        {isDownloaded ? (
                          <Check className="h-3.5 w-3.5" />
                        ) : (
                          <Download className="h-3.5 w-3.5" />
                        )}
                      </button>
                    </div>
                  </TrackContextMenu>
                );
              })}
            </div>
          )}
        </section>

        {latestRelease && (
          <section>
            <h2 className="mb-3.5 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]">
              {t.latestRelease}
            </h2>
            <button
              type="button"
              onClick={() =>
                void dispatch({
                  type: "OpenAlbum",
                  album_id: latestRelease.id,
                  title: latestRelease.title,
                  artist: artist.name,
                  thumbnail_url: latestRelease.thumbnail_url,
                })
              }
              className="group flex w-full items-center gap-3.5 rounded-2xl bg-[var(--md-surface-container-low)] p-3.5 text-left transition-colors hover:bg-[var(--md-surface-container-high)]"
            >
              <ArtworkImage
                src={latestRelease.thumbnail_url}
                alt={latestRelease.title}
                className="size-20 shrink-0"
                imgClassName="art-zoom"
                rounded="rounded-xl"
              />
              <div className="min-w-0 flex-1">
                <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--md-outline)]">
                  {latestRelease.subtitle || t.releaseLabel}
                </div>
                <div className="mt-1 truncate text-sm font-bold text-[var(--md-on-surface)]">
                  {latestRelease.title}
                </div>
              </div>
            </button>
          </section>
        )}
      </div>

      {/* Discography & Related Artists */}
      {artist.albums.length > 0 && (
        <section className="px-6 @md:px-10 pt-8">
          <h2 className="mb-3.5 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]">
            {t.albums}
          </h2>
          <HorizontalScroller contentClassName="gap-3.5 py-0.5">
            {artist.albums.map((card) => (
              <MediaCard key={card.id} card={card} />
            ))}
          </HorizontalScroller>
        </section>
      )}

      {artist.singles.length > 0 && (
        <section className="px-6 @md:px-10 pt-7">
          <h2 className="mb-3.5 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]">
            {t.singlesAndEps}
          </h2>
          <HorizontalScroller contentClassName="gap-3.5 py-0.5">
            {artist.singles.map((card) => (
              <MediaCard key={card.id} card={card} />
            ))}
          </HorizontalScroller>
        </section>
      )}

      {artist.related_artists.length > 0 && (
        <section className="px-6 @md:px-10 pt-7">
          <h2 className="mb-3.5 text-[20px] font-bold tracking-tight text-[var(--md-on-surface)]">
            {t.relatedArtists}
          </h2>
          <HorizontalScroller contentClassName="gap-3.5 py-0.5">
            {artist.related_artists.map((card) => (
              <MediaCard key={card.id} card={card} />
            ))}
          </HorizontalScroller>
        </section>
      )}
    </div>
  );
}
