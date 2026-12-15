import * as React from "react";
import * as SliderPrimitive from "@radix-ui/react-slider";
import { cn } from "@/lib/utils";

interface SliderProps
  extends React.ComponentPropsWithoutRef<typeof SliderPrimitive.Root> {
  trackClassName?: string;
  rangeClassName?: string;
  showThumb?: boolean;
}

export const Slider = React.forwardRef<
  React.ElementRef<typeof SliderPrimitive.Root>,
  SliderProps
>(({ className, trackClassName, rangeClassName, showThumb = true, ...props }, ref) => (
  <SliderPrimitive.Root
    ref={ref}
    className={cn(
      "group relative flex w-full cursor-pointer touch-none select-none items-center",
      className,
    )}
    {...props}
  >
    <SliderPrimitive.Track
      className={cn(
        "relative h-1.5 w-full grow overflow-hidden rounded-full bg-[var(--md-surface-container-highest)] transition-[height]",
        trackClassName,
      )}
    >
      <SliderPrimitive.Range
        className={cn(
          "absolute h-full rounded-full bg-[var(--md-primary)] transition-colors",
          rangeClassName,
        )}
      />
    </SliderPrimitive.Track>
    {showThumb && (
      <SliderPrimitive.Thumb className="block h-3.5 w-3.5 rounded-full bg-[var(--md-primary)] shadow-md ring-2 ring-[var(--md-surface-container-high)] transition-transform group-hover:scale-115 focus-visible:outline-none" />
    )}
  </SliderPrimitive.Root>
));
Slider.displayName = SliderPrimitive.Root.displayName;
