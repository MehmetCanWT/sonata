import * as React from "react";
import { cn } from "@/lib/utils";

export const Input = React.forwardRef<
  HTMLInputElement,
  React.InputHTMLAttributes<HTMLInputElement>
>(({ className, type, ...props }, ref) => (
  <input
    type={type}
    ref={ref}
    className={cn(
      "flex h-10 w-full rounded-2xl border border-[var(--md-outline-variant)] bg-[var(--md-surface-container-highest)] px-4 py-2 text-sm text-[var(--md-on-surface)] placeholder:text-[var(--md-outline)] transition-colors focus-visible:outline-none focus-visible:border-[var(--md-primary)] disabled:cursor-not-allowed disabled:opacity-50",
      className,
    )}
    {...props}
  />
));
Input.displayName = "Input";
