import {
  Download,
  ExternalLink,
  Heart,
  ListPlus,
  Pencil,
  Pin,
  PinOff,
  Play,
  PlusCircle,
  Radio,
  Trash2,
} from "lucide-react";
import { memo } from "react";
import { ArtworkImage } from "@/components/ArtworkImage";
import {
  ContextMenu,
  ContextMenuContent,
  ContextMenuItem,
  ContextMenuSeparator,
  ContextMenuTrigger,
} from "@/components/ui/context-menu";
import { getStrings, localizeCardSubtitle } from "@/i18n";
import { cn } from "@/lib/utils";
import {
  isTrackDownloadedInStore,
  isTrackLikedInStore,
  useSonataStore,
} from "@/store/useSonataStore";
import type { HomeCard, Track } from "@/types/sonata";

interface MediaCardProps {
  card: HomeCard;
  layout?: "carousel" | "grid";
  shelfCards?: HomeCard[];
  onClick?: () => void;
  onEdit?: () => void;
  onDelete?: () => void;
}

function cardToTrack(card: HomeCard): Track {
  if (card.track) {
    return card.track;
  }
  return {
    id: card.id,
    title: card.title,
    artist: card.subtitle,
    album: "",
    album_id: null,
    duration_secs: null,
    thumbnail_url: card.thumbnail_url ?? null,
    liked: false,
    is_explicit: false,
    source: card.source,
  };
}

function resolveCardKind(card: HomeCard) {
  if (card.kind) return card.kind;
  if (card.is_artist) return "Artist";
  if (card.is_album) return "Album";
  if (card.is_playlist) return "Playlist";
  if (card.track) return "Song";
  return "Playlist";
}

export const MediaCard = memo(function MediaCard({
  card,
  layout = "carousel",
  shelfCards,
  onClick,
  onEdit,
  onDelete,
}: MediaCardProps) {
  const language = useSonataStore((s) => s.snapshot.config.language);
  const dispatch = useSonataStore((s) => s.dispatch);
  const navigate = useSonataStore((s) => s.navigate);
  const setModal = useSonataStore((s) => s.setModal);
  const togglePin = useSonataStore((s) => s.togglePinCollection);

  const t = getStrings(language);
  const kind = resolveCardKind(card);
  const isTrackCard = kind === "Song" || kind === "Video";
  const trackObj = isTrackCard ? cardToTrack(card) : null;
  const isLiked = useSonataStore((s) => (trackObj ? isTrackLikedInStore(s, trackObj.id) : false));
  const isDownloaded = useSonataStore((s) =>
    trackObj ? isTrackDownloadedInStore(s, trackObj.id) : false,
  );
  const isPinned = useSonataStore((s) =>
    s.settings.pinned_collections.some((p) => p.id === card.id),
  );

  const handleOpen = () => {
    if (onClick) {
      onClick();
      return;
    }

    if (kind === "Song" || kind === "Video") {
      const clickedTrack = cardToTrack(card);
      const siblingTracks = shelfCards
        ? shelfCards
            .filter((c) => {
              const k = resolveCardKind(c);
              return k === "Song" || k === "Video";
            })
            .map(cardToTrack)
        : [];
      const startIndex = siblingTracks.findIndex((t) => t.id === clickedTrack.id);
      const tracks =
        siblingTracks.length > 0 && startIndex >= 0 ? siblingTracks : [clickedTrack];
      void dispatch({
        type: "PlayTracks",
        tracks,
        start_index: Math.max(0, startIndex),
        shuffle: false,
      });
      return;
    }

    if (kind === "Mood") {
      const chip = useSonataStore
        .getState()
        .snapshot.home_chips.find(
          (c) => c.title.trim().toLowerCase() === card.title.trim().toLowerCase(),
        );
      if (chip) {
        void dispatch({ type: "SelectHomeChip", chip });
      } else {
        void navigate({ kind: "Explore" });
      }
      return;
    }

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

  const isArtist = kind === "Artist";

  return (
    <ContextMenu>
      <ContextMenuTrigger asChild>
        <button
          type="button"
          onClick={handleOpen}
          className={cn(
            "sonata-media-card group flex flex-col text-left min-w-0 rounded-2xl p-2 transition-colors hover:bg-[var(--md-surface-container-low)]",
            layout === "grid" ? "w-full" : "w-[168px] shrink-0 @md:w-[186px]",
          )}
        >
          <div className="relative mb-2.5 aspect-square w-full overflow-hidden">
            <ArtworkImage
              src={card.thumbnail_url}
              alt={card.title}
              className="size-full"
              imgClassName="art-zoom"
              rounded={isArtist ? "rounded-full" : "rounded-xl"}
            />
            {!isArtist && kind !== "Mood" && (
              <span className="absolute bottom-2.5 right-2.5 flex size-10 translate-y-1 items-center justify-center rounded-full bg-[var(--md-primary)] text-[var(--md-on-primary)] opacity-0 shadow-lg transition-all duration-150 group-hover:translate-y-0 group-hover:opacity-100">
                <Play className="size-4 translate-x-[0.5px] fill-current" />
              </span>
            )}
          </div>
          <div
            className={cn(
              "w-full truncate text-[13.5px] font-semibold text-[var(--md-on-surface)]",
              isArtist && "text-center",
            )}
          >
            {card.title}
          </div>
          {card.subtitle && (
            <div
              className={cn(
                "mt-0.5 w-full truncate text-xs text-[var(--md-on-surface-variant)]",
                isArtist && "text-center",
              )}
            >
              {localizeCardSubtitle(card.subtitle, kind, language)}
            </div>
          )}
        </button>
      </ContextMenuTrigger>
      <ContextMenuContent>
        {isTrackCard && trackObj ? (
          <>
            <ContextMenuItem onSelect={handleOpen}>
              <Play className="h-3.5 w-3.5" />
              {t.play}
            </ContextMenuItem>
            <ContextMenuItem onSelect={() => void dispatch({ type: "PlayTrackNext", track: trackObj })}>
              <PlusCircle className="h-3.5 w-3.5" />
              {t.playNext}
            </ContextMenuItem>
            <ContextMenuItem onSelect={() => void dispatch({ type: "AddTrackToQueue", track: trackObj })}>
              <ListPlus className="h-3.5 w-3.5" />
              {t.addToQueue}
            </ContextMenuItem>
            <ContextMenuItem onSelect={() => setModal({ type: "addToPlaylist", track: trackObj })}>
              <ListPlus className="h-3.5 w-3.5" />
              {t.addToPlaylist}
            </ContextMenuItem>
            <ContextMenuItem onSelect={() => void dispatch({ type: "StartTrackRadio", track: trackObj })}>
              <Radio className="h-3.5 w-3.5" />
              {t.startRadio}
            </ContextMenuItem>
            <ContextMenuSeparator />
            <ContextMenuItem onSelect={() => void dispatch({ type: "ToggleLike", track: trackObj })}>
              <Heart className={cn("h-3.5 w-3.5", isLiked && "fill-current text-[var(--accent)]")} />
              {isLiked ? t.unlike : t.like}
            </ContextMenuItem>
            {isDownloaded ? (
              <ContextMenuItem
                onSelect={() => void dispatch({ type: "RemoveDownloadedTrack", track_id: trackObj.id })}
              >
                <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                {t.removeDownload}
              </ContextMenuItem>
            ) : (
              <ContextMenuItem onSelect={() => void dispatch({ type: "DownloadTrack", track: trackObj })}>
                <Download className="h-3.5 w-3.5" />
                {t.download}
              </ContextMenuItem>
            )}
          </>
        ) : (
          <>
            <ContextMenuItem onSelect={handleOpen}>
              <ExternalLink className="h-3.5 w-3.5" />
              {t.openLabel}
            </ContextMenuItem>
            {kind !== "Mood" && card.id && (
              <ContextMenuItem
                onSelect={() =>
                  void togglePin({
                    id: card.id,
                    title: card.title,
                    subtitle: card.subtitle || (kind === "Artist" ? t.artistLabel : ""),
                    thumbnail_url: card.thumbnail_url,
                    is_album: kind === "Album",
                    is_artist: kind === "Artist",
                  })
                }
              >
                {isPinned ? <PinOff className="h-3.5 w-3.5" /> : <Pin className="h-3.5 w-3.5" />}
                {isPinned ? t.unpinFromSidebar : t.pinToSidebar}
              </ContextMenuItem>
            )}
            {(onEdit || onDelete) && <ContextMenuSeparator />}
            {onEdit && (
              <ContextMenuItem onSelect={onEdit}>
                <Pencil className="h-3.5 w-3.5" />
                {t.editPlaylist}
              </ContextMenuItem>
            )}
            {onDelete && (
              <ContextMenuItem onSelect={onDelete}>
                <Trash2 className="h-3.5 w-3.5 text-[var(--md-error)]" />
                {t.deletePlaylist}
              </ContextMenuItem>
            )}
          </>
        )}
      </ContextMenuContent>
    </ContextMenu>
  );
});
