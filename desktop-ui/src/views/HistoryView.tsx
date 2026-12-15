import { RefreshCw } from "lucide-react";
import { useShallow } from "zustand/react/shallow";
import { TrackRow } from "@/components/TrackRow";
import { Button } from "@/components/ui/button";
import { getStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";

export function HistoryView() {
  const { language, historyTracks, lastPlayedTracks, historyLoading } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      historyTracks: s.snapshot.history_tracks,
      lastPlayedTracks: s.snapshot.last_played_tracks,
      historyLoading: s.snapshot.history_loading,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);

  const combined =
    historyTracks.length > 0
      ? historyTracks
      : lastPlayedTracks;

  return (
    <div className="sonata-scroll h-full overflow-y-auto px-5 @md:px-8 pt-5 pb-36 flex flex-col gap-6">
      <div className="flex items-center justify-between">
        <h1 className="text-[32px] font-bold tracking-tight text-[var(--md-on-surface)]">{t.history}</h1>
        <Button
          size="sm"
          variant="tonal"
          onClick={() => void dispatch({ type: "RefreshHistory" })}
        >
          <RefreshCw className={cn("h-3.5 w-3.5", historyLoading && "animate-spin")} />
          {t.refresh}
        </Button>
      </div>

      {combined.length === 0 ? (
        <div className="py-12 text-sm text-[var(--ink-muted)]">
          {t.noListeningHistory}
        </div>
      ) : (
        <div>
          {combined.map((track, idx) => (
            <TrackRow
              key={`${track.id}-${idx}`}
              track={track}
              index={idx}
              allTracks={combined}
              showCover
              showAlbum
            />
          ))}
        </div>
      )}
    </div>
  );
}
