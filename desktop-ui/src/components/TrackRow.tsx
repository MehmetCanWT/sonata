import {
  ArrowDown,
  ArrowUp,
  Disc3,
  Download,
  GripVertical,
  Heart,
  ListPlus,
  MoreHorizontal,
  Play,
  PlusCircle,
  Radio,
  Trash2,
  User,
} from "lucide-react";
import { type DragEvent, memo } from "react";
import { ArtworkImage } from "@/components/ArtworkImage";
import {
  ContextMenu,
  ContextMenuContent,
  ContextMenuItem,
  ContextMenuSeparator,
  ContextMenuTrigger,
} from "@/components/ui/context-menu";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { getStrings } from "@/i18n";
import { cn, formatDuration } from "@/lib/utils";
import {
  isTrackDownloadedInStore,
  isTrackLikedInStore,
  useSonataStore,
} from "@/store/useSonataStore";
import type { Track } from "@/types/sonata";

interface TrackRowProps {
  track: Track;
  index: number;
  playlistIndex?: number;
  allTracks: Track[];
  showCover?: boolean;
  showAlbum?: boolean;
  removableFromPlaylist?: boolean;
  canMoveUp?: boolean;
  canMoveDown?: boolean;
  onMoveUp?: () => void;
  onMoveDown?: () => void;
  draggable?: boolean;
  isDropTarget?: boolean;
  onDragStart?: (e: DragEvent<HTMLDivElement>) => void;
  onDragOver?: (e: DragEvent<HTMLDivElement>) => void;
  onDrop?: (e: DragEvent<HTMLDivElement>) => void;
  onDragEnd?: () => void;
}

export const TrackRow = memo(function TrackRow({
  track,
  index,
  playlistIndex = index,
  allTracks,
  showCover = false,
  showAlbum = false,
  removableFromPlaylist = false,
  canMoveUp = false,
  canMoveDown = false,
  onMoveUp,
  onMoveDown,
  draggable = false,
  isDropTarget = false,
  onDragStart,
  onDragOver,
  onDrop,
  onDragEnd,
}: TrackRowProps) {
  const language = useSonataStore((s) => s.snapshot.config.language);
  const isPlaying = useSonataStore((s) => {
    const idx = s.snapshot.current_index;
    return idx != null && s.snapshot.queue[idx]?.id === track.id;
  });
  const isLiked = useSonataStore((s) => isTrackLikedInStore(s, track.id));
  const isDownloaded = useSonataStore((s) => isTrackDownloadedInStore(s, track.id));
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);

  const t = getStrings(language);

  const handlePlay = () => {
    void dispatch({
      type: "PlayTracks",
      tracks: allTracks,
      start_index: index,
      shuffle: false,
    });
  };

  const renderMenuItems = (MenuItemComp: typeof ContextMenuItem, SepComp: typeof ContextMenuSeparator) => (
    <>
      <MenuItemComp onSelect={handlePlay}>
        <Play className="h-3.5 w-3.5" />
        {t.play}
      </MenuItemComp>
      <MenuItemComp onSelect={() => void dispatch({ type: "PlayTrackNext", track })}>
        <PlusCircle className="h-3.5 w-3.5" />
        {t.playNext}
      </MenuItemComp>
      <MenuItemComp onSelect={() => void dispatch({ type: "AddTrackToQueue", track })}>
        <ListPlus className="h-3.5 w-3.5" />
        {t.addToQueue}
      </MenuItemComp>
      <MenuItemComp onSelect={() => setModal({ type: "addToPlaylist", track })}>
        <ListPlus className="h-3.5 w-3.5" />
        {t.addToPlaylist}
      </MenuItemComp>
      <MenuItemComp onSelect={() => void dispatch({ type: "StartTrackRadio", track })}>
        <Radio className="h-3.5 w-3.5" />
        {t.startRadio}
      </MenuItemComp>
      <SepComp />
      <MenuItemComp onSelect={() => void dispatch({ type: "ToggleLike", track })}>
        <Heart className={cn("h-3.5 w-3.5", isLiked && "fill-current text-[var(--accent)]")} />
        {isLiked ? t.unlike : t.like}
      </MenuItemComp>
      {track.album && (
        <MenuItemComp
          onSelect={() =>
            void dispatch({
              type: "OpenAlbum",
              album_id: track.album_id,
              title: track.album,
              artist: track.artist,
              thumbnail_url: track.thumbnail_url,
            })
          }
        >
          <Disc3 className="h-3.5 w-3.5" />
          {t.goToAlbum}
        </MenuItemComp>
      )}
      {track.artist && (
        <MenuItemComp onSelect={() => void dispatch({ type: "OpenArtistByName", name: track.artist })}>
          <User className="h-3.5 w-3.5" />
          {t.goToArtist}
        </MenuItemComp>
      )}
      <SepComp />
      {isDownloaded ? (
        <MenuItemComp onSelect={() => void dispatch({ type: "RemoveDownloadedTrack", track_id: track.id })}>
          <Trash2 className="h-3.5 w-3.5 text-red-400" />
          {t.removeDownload}
        </MenuItemComp>
      ) : (
        <MenuItemComp onSelect={() => void dispatch({ type: "DownloadTrack", track })}>
          <Download className="h-3.5 w-3.5" />
          {t.download}
        </MenuItemComp>
      )}
      {(canMoveUp || canMoveDown) && (
        <>
          <SepComp />
          {canMoveUp && onMoveUp && (
            <MenuItemComp onSelect={onMoveUp}>
              <ArrowUp className="h-3.5 w-3.5" />
              {t.moveTrackUp}
            </MenuItemComp>
          )}
          {canMoveDown && onMoveDown && (
            <MenuItemComp onSelect={onMoveDown}>
              <ArrowDown className="h-3.5 w-3.5" />
              {t.moveTrackDown}
            </MenuItemComp>
          )}
        </>
      )}
      {removableFromPlaylist && (
        <MenuItemComp
          onSelect={() =>
            void dispatch({ type: "RemoveTrackFromPlaylist", index: playlistIndex })
          }
        >
          <Trash2 className="h-3.5 w-3.5 text-red-400" />
          {t.removeFromPlaylist}
        </MenuItemComp>
      )}
    </>
  );

  return (
    <ContextMenu>
      <ContextMenuTrigger asChild>
        <div
          draggable={draggable}
          onDragStart={onDragStart}
          onDragOver={onDragOver}
          onDrop={onDrop}
          onDragEnd={onDragEnd}
          className={cn(
            "sonata-track-row group flex h-[54px] w-full min-w-0 items-center gap-3 rounded-xl px-3 text-sm transition-colors hover:bg-[var(--md-surface-container-low)]",
            isPlaying && "bg-[var(--md-surface-container-low)]",
            isDropTarget && "border-t-2 border-t-[var(--md-primary)] bg-[var(--md-surface-container-high)]",
          )}
        >
          {draggable && (
            <span
              title={t.dragToReorder}
              aria-label={t.dragToReorder}
              className="flex h-6 w-4 shrink-0 cursor-grab items-center justify-center text-[var(--ink-muted)] opacity-50 group-hover:opacity-100 active:cursor-grabbing"
            >
              <GripVertical className="h-3.5 w-3.5" />
            </span>
          )}
          {/* Index / Active Equalizer / Hover Play */}
          <button
            type="button"
            onClick={handlePlay}
            aria-label={`${t.play} ${track.title}`}
            className="flex h-6 w-7 shrink-0 items-center justify-center text-xs font-medium text-[var(--ink-muted)] tabular-nums"
          >
            {isPlaying ? (
              <span className="flex h-3.5 items-end gap-[2px] group-hover:hidden" aria-hidden="true">
                <span className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-[var(--md-primary)]" />
                <span
                  className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-[var(--md-primary)]"
                  style={{ animationDelay: "0.22s" }}
                />
                <span
                  className="sonata-eq-bar h-full w-[2.5px] rounded-full bg-[var(--md-primary)]"
                  style={{ animationDelay: "0.45s" }}
                />
              </span>
            ) : (
              <span className="group-hover:hidden">{index + 1}</span>
            )}
            <Play className="hidden h-3.5 w-3.5 fill-current text-[var(--ink-primary)] group-hover:block" />
          </button>

          {showCover && (
            <ArtworkImage
              src={track.thumbnail_url}
              alt={track.title}
              className="size-10 shrink-0"
              rounded="rounded-md"
            />
          )}

          {/* Title + Explicit + Artist */}
          <button
            type="button"
            onClick={handlePlay}
            className="min-w-0 flex-1 text-left"
          >
            <div className="flex items-center gap-1.5 min-w-0">
              <span
                className={cn(
                  "truncate font-medium",
                  isPlaying ? "text-[var(--md-primary)] font-semibold" : "text-[var(--md-on-surface)]",
                )}
              >
                {track.title}
              </span>
              {track.is_explicit && (
                <span className="inline-flex h-3.5 min-w-3.5 shrink-0 items-center justify-center rounded-[3px] bg-[var(--md-on-surface-variant)]/25 px-1 text-[9px] font-bold leading-none text-[var(--md-on-surface-variant)]">
                  E
                </span>
              )}
            </div>
            {(showCover || track.artist) && (
              <div className="truncate text-xs text-[var(--md-on-surface-variant)]">
                {track.artist}
              </div>
            )}
          </button>

          {showAlbum && track.album && (
            <button
              type="button"
              onClick={() =>
                void dispatch({
                  type: "OpenAlbum",
                  album_id: track.album_id,
                  title: track.album,
                  artist: track.artist,
                  thumbnail_url: track.thumbnail_url,
                })
              }
              className="hidden @xl:block w-48 truncate text-left text-xs text-[var(--md-on-surface-variant)] hover:text-[var(--md-on-surface)]"
            >
              {track.album}
            </button>
          )}

          {/* Deezer-style column-aligned inline Like + Duration + Menu */}
          <div className="flex items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={() => void dispatch({ type: "ToggleLike", track })}
              aria-label={isLiked ? t.unlike : t.like}
              className={cn(
                "flex size-8 items-center justify-center rounded-full transition-colors hover:bg-[var(--bg-hover)]",
                isLiked
                  ? "text-[var(--md-primary)] opacity-100"
                  : "text-[var(--md-outline)] opacity-0 group-hover:opacity-100 focus-visible:opacity-100 hover:text-[var(--md-on-surface)]",
              )}
            >
              <Heart className={cn("size-3.5", isLiked && "fill-current")} />
            </button>
            <span className="w-11 text-right text-xs text-[var(--md-outline)] tabular-nums">
              {formatDuration(track.duration_secs)}
            </span>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <button
                  type="button"
                  aria-label={t.trackOptions}
                  className="flex size-8 items-center justify-center rounded-full text-[var(--md-outline)] opacity-60 transition-colors hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)] focus-visible:opacity-100 group-hover:opacity-100 @md:opacity-0"
                >
                  <MoreHorizontal className="h-4 w-4" />
                </button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                {renderMenuItems(DropdownMenuItem, DropdownMenuSeparator)}
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        </div>
      </ContextMenuTrigger>
      <ContextMenuContent>
        {renderMenuItems(ContextMenuItem, ContextMenuSeparator)}
      </ContextMenuContent>
    </ContextMenu>
  );
});
