import * as SliderPrimitive from "@radix-ui/react-slider";
import { cn } from "@/lib/utils";

interface WavyScrubberProps {
  value: number;
  max: number;
  playing: boolean;
  disabled?: boolean;
  ariaLabel: string;
  onValueChange: (value: number) => void;
  onValueCommit: (value: number) => void;
  className?: string;
  accentColor?: string;
}

/**
 * High-performance Material 3 Expressive progress scrubber.
 * Uses pure GPU-cheap fill width + tactile vertical M3 pill handle without continuous
 * 60fps SVG re-rasterization, keeping WebKitGTK CPU usage near zero during playback.
 */
export function WavyScrubber({
  value,
  max,
  playing,
  disabled = false,
  ariaLabel,
  onValueChange,
  onValueCommit,
  className,
  accentColor = "var(--md-primary)",
}: WavyScrubberProps) {
  const safeMax = max > 0 ? max : 100;
  const clampedValue = Math.max(0, Math.min(safeMax, value));
  const pct = safeMax > 0 ? (clampedValue / safeMax) * 100 : 0;

  return (
    <SliderPrimitive.Root
      aria-label={ariaLabel}
      value={[clampedValue]}
      min={0}
      max={safeMax}
      step={0.5}
      disabled={disabled}
      onValueChange={([v]) => onValueChange(v)}
      onValueCommit={([v]) => onValueCommit(v)}
      className={cn(
        "group relative flex h-5 w-full cursor-pointer touch-none select-none items-center",
        disabled && "pointer-events-none opacity-45",
        className,
      )}
    >
      <SliderPrimitive.Track className="relative h-[3px] w-full grow overflow-hidden rounded-full transition-[height] duration-150 group-hover:h-[5px]">
        <div
          className="absolute inset-0 rounded-full"
          style={{
            backgroundColor: "color-mix(in srgb, var(--md-outline-variant) 72%, transparent)",
          }}
        />
        <div
          className="absolute inset-y-0 left-0 rounded-full"
          style={{
            width: `${pct}%`,
            backgroundColor: accentColor,
          }}
        />
        <SliderPrimitive.Range className="sr-only" />
      </SliderPrimitive.Track>

      <SliderPrimitive.Thumb
        className={cn(
          "block rounded-full transition-transform duration-150 focus-visible:outline-none",
          playing
            ? "h-3.5 w-1.5 scale-90 opacity-0 group-hover:scale-105 group-hover:opacity-100 focus-visible:opacity-100"
            : "h-3.5 w-1.5 opacity-90 group-hover:scale-110",
        )}
        style={{
          backgroundColor: accentColor,
          boxShadow: "0 0 0 2px var(--md-surface-container-low)",
        }}
      />
    </SliderPrimitive.Root>
  );
}
