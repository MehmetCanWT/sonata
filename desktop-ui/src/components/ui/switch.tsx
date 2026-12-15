import * as React from "react";
import * as SwitchPrimitive from "@radix-ui/react-switch";
import { cn } from "@/lib/utils";

export const Switch = React.forwardRef<
  React.ElementRef<typeof SwitchPrimitive.Root>,
  React.ComponentPropsWithoutRef<typeof SwitchPrimitive.Root>
>(({ className, ...props }, ref) => (
  <SwitchPrimitive.Root
    ref={ref}
    className={cn(
      "peer inline-flex h-7 w-12 shrink-0 cursor-pointer items-center rounded-full border-2 border-[var(--md-outline)] bg-[var(--md-surface-container-highest)] transition-colors duration-200 focus-visible:outline-none data-[state=checked]:border-[var(--md-primary)] data-[state=checked]:bg-[var(--md-primary)] disabled:cursor-not-allowed disabled:opacity-45",
      className,
    )}
    {...props}
  >
    <SwitchPrimitive.Thumb
      className={cn(
        "pointer-events-none block rounded-full shadow-sm transition-all duration-200 data-[state=unchecked]:h-3.5 data-[state=unchecked]:w-3.5 data-[state=unchecked]:translate-x-1 data-[state=unchecked]:bg-[var(--md-outline)] data-[state=checked]:h-5 data-[state=checked]:w-5 data-[state=checked]:translate-x-[22px] data-[state=checked]:bg-[var(--md-on-primary)]",
      )}
    />
  </SwitchPrimitive.Root>
));
Switch.displayName = SwitchPrimitive.Root.displayName;
