import {
  ArrowDown,
  ArrowUp,
  Disc3,
  Download,
  Heart,
  ListPlus,
  Play,
  PlusCircle,
  Radio,
  Trash2,
  User,
} from "lucide-react";
import type { ReactNode } from "react";
import {
  ContextMenu,
  ContextMenuContent,
  ContextMenuItem,
  ContextMenuSeparator,
  ContextMenuTrigger,
} from "@/components/ui/context-menu";
import { getStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import {
  isTrackDownloadedInStore,
  isTrackLikedInStore,
  useSonataStore,
} from "@/store/useSonataStore";
import type { Track } from "@/types/sonata";

interface TrackContextMenuProps {
  track: Track;
  onPlay: () => void;
  canMoveUp?: boolean;
  canMoveDown?: boolean;
  onMoveUp?: () => void;
  onMoveDown?: () => void;
  onRemoveFromQueue?: () => void;
  children: ReactNode;
}

export function TrackContextMenu({
  track,
  onPlay,
  canMoveUp = false,
  canMoveDown = false,
  onMoveUp,
  onMoveDown,
  onRemoveFromQueue,
  children,
}: TrackContextMenuProps) {
  const language = useSonataStore((s) => s.snapshot.config.language);
  const isLiked = useSonataStore((s) => isTrackLikedInStore(s, track.id));
  const isDownloaded = useSonataStore((s) => isTrackDownloadedInStore(s, track.id));
  const dispatch = useSonataStore((s) => s.dispatch);
  const setModal = useSonataStore((s) => s.setModal);
  const t = getStrings(language);

  return (
    <ContextMenu>
      <ContextMenuTrigger asChild>{children}</ContextMenuTrigger>
      <ContextMenuContent>
        <ContextMenuItem onSelect={onPlay}>
          <Play className="h-3.5 w-3.5" />
          {t.play}
        </ContextMenuItem>
        <ContextMenuItem onSelect={() => void dispatch({ type: "PlayTrackNext", track })}>
          <PlusCircle className="h-3.5 w-3.5" />
          {t.playNext}
        </ContextMenuItem>
        <ContextMenuItem onSelect={() => void dispatch({ type: "AddTrackToQueue", track })}>
          <ListPlus className="h-3.5 w-3.5" />
          {t.addToQueue}
        </ContextMenuItem>
        <ContextMenuItem onSelect={() => setModal({ type: "addToPlaylist", track })}>
          <ListPlus className="h-3.5 w-3.5" />
          {t.addToPlaylist}
        </ContextMenuItem>
        <ContextMenuItem onSelect={() => void dispatch({ type: "StartTrackRadio", track })}>
          <Radio className="h-3.5 w-3.5" />
          {t.startRadio}
        </ContextMenuItem>
        <ContextMenuSeparator />
        <ContextMenuItem onSelect={() => void dispatch({ type: "ToggleLike", track })}>
          <Heart className={cn("h-3.5 w-3.5", isLiked && "fill-current text-[var(--accent)]")} />
          {isLiked ? t.unlike : t.like}
        </ContextMenuItem>
        {track.album && (
          <ContextMenuItem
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
          </ContextMenuItem>
        )}
        {track.artist && (
          <ContextMenuItem
            onSelect={() => void dispatch({ type: "OpenArtistByName", name: track.artist })}
          >
            <User className="h-3.5 w-3.5" />
            {t.goToArtist}
          </ContextMenuItem>
        )}
        <ContextMenuSeparator />
        {isDownloaded ? (
          <ContextMenuItem
            onSelect={() => void dispatch({ type: "RemoveDownloadedTrack", track_id: track.id })}
          >
            <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
            {t.removeDownload}
          </ContextMenuItem>
        ) : (
          <ContextMenuItem onSelect={() => void dispatch({ type: "DownloadTrack", track })}>
            <Download className="h-3.5 w-3.5" />
            {t.download}
          </ContextMenuItem>
        )}
        {(canMoveUp || canMoveDown || onRemoveFromQueue) && (
          <>
            <ContextMenuSeparator />
            {canMoveUp && onMoveUp && (
              <ContextMenuItem onSelect={onMoveUp}>
                <ArrowUp className="h-3.5 w-3.5" />
                {t.moveUp}
              </ContextMenuItem>
            )}
            {canMoveDown && onMoveDown && (
              <ContextMenuItem onSelect={onMoveDown}>
                <ArrowDown className="h-3.5 w-3.5" />
                {t.moveDown}
              </ContextMenuItem>
            )}
            {onRemoveFromQueue && (
              <ContextMenuItem onSelect={onRemoveFromQueue}>
                <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                {t.removeFromQueue}
              </ContextMenuItem>
            )}
          </>
        )}
      </ContextMenuContent>
    </ContextMenu>
  );
}
