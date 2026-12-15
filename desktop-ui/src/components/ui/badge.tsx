import * as React from "react";
import { cn } from "@/lib/utils";

export function Badge({
  className,
  ...props
}: React.HTMLAttributes<HTMLSpanElement>) {
  return (
    <span
      className={cn(
        "inline-flex items-center gap-1 rounded-full bg-[var(--md-secondary-container)] px-2.5 py-0.5 text-[11px] font-semibold tracking-wide text-[var(--md-on-secondary-container)]",
        className,
      )}
      {...props}
    />
  );
}
