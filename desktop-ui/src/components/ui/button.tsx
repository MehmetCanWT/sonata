import * as React from "react";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "@/lib/utils";

const buttonVariants = cva(
  "matte-btn inline-flex items-center justify-center gap-2 whitespace-nowrap rounded-full text-sm font-medium disabled:pointer-events-none disabled:opacity-40 [&_svg]:pointer-events-none [&_svg]:shrink-0",
  {
    variants: {
      variant: {
        default:
          "bg-[var(--md-primary)] text-[var(--md-on-primary)] shadow-sm hover:opacity-92",
        accent:
          "bg-[var(--md-primary)] text-[var(--md-on-primary)] shadow-sm hover:opacity-92",
        tonal:
          "bg-[var(--md-secondary-container)] text-[var(--md-on-secondary-container)] hover:bg-[color-mix(in_srgb,var(--md-on-secondary-container)_10%,var(--md-secondary-container))]",
        secondary:
          "bg-[var(--md-surface-container-high)] text-[var(--md-on-surface)] border border-[var(--border-hairline)] hover:bg-[var(--md-surface-container-highest)]",
        ghost:
          "text-[var(--md-on-surface-variant)] hover:bg-[var(--bg-hover)] hover:text-[var(--md-on-surface)]",
        outline:
          "border border-[var(--md-outline-variant)] bg-transparent text-[var(--md-on-surface)] hover:bg-[var(--bg-hover)]",
        destructive:
          "bg-[var(--md-error-container)] text-[var(--md-on-error-container)] hover:opacity-92",
      },
      size: {
        default: "h-10 px-5 py-2",
        sm: "h-8 px-3.5 text-xs",
        lg: "h-11 px-6 text-sm font-semibold",
        pill: "h-10 px-5 rounded-full",
        icon: "h-9 w-9 rounded-full",
        "icon-sm": "h-8 w-8 rounded-full",
      },
    },
    defaultVariants: {
      variant: "default",
      size: "default",
    },
  },
);

export interface ButtonProps
  extends React.ButtonHTMLAttributes<HTMLButtonElement>,
    VariantProps<typeof buttonVariants> {}

export const Button = React.forwardRef<HTMLButtonElement, ButtonProps>(
  ({ className, variant, size, ...props }, ref) => (
    <button
      ref={ref}
      className={cn(buttonVariants({ variant, size, className }))}
      {...props}
    />
  ),
);
Button.displayName = "Button";
