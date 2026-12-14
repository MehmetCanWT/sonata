import { useEffect, useRef, useState, type ReactNode } from "react";
import { ReactLenis, type LenisRef } from "lenis/react";
import { cancelFrame, frame, MotionConfig } from "motion/react";

interface MotionShellProps {
  children: ReactNode;
}

function shouldEnableSmoothScroll(): boolean {
  if (typeof window === "undefined") return false;
  const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  const finePointer = window.matchMedia("(hover: hover) and (pointer: fine)").matches;
  return !reduced && finePointer;
}

export function MotionShell({ children }: MotionShellProps) {
  const lenisRef = useRef<LenisRef>(null);
  const [smoothEnabled, setSmoothEnabled] = useState<boolean>(shouldEnableSmoothScroll);

  useEffect(() => {
    const reduceQuery = window.matchMedia("(prefers-reduced-motion: reduce)");
    const pointerQuery = window.matchMedia("(hover: hover) and (pointer: fine)");
    const updatePref = () => {
      setSmoothEnabled(!reduceQuery.matches && pointerQuery.matches);
    };
    reduceQuery.addEventListener("change", updatePref);
    pointerQuery.addEventListener("change", updatePref);
    return () => {
      reduceQuery.removeEventListener("change", updatePref);
      pointerQuery.removeEventListener("change", updatePref);
    };
  }, []);

  useEffect(() => {
    if (!smoothEnabled) return;

    function update(data: { timestamp: number }) {
      lenisRef.current?.lenis?.raf(data.timestamp);
    }

    frame.update(update, true);
    return () => cancelFrame(update);
  }, [smoothEnabled]);

  useEffect(() => {
    const onAnchorClick = (event: MouseEvent) => {
      const target = event.target as HTMLElement | null;
      const anchor = target?.closest('a[href^="#"]') as HTMLAnchorElement | null;
      if (!anchor) return;
      const hash = anchor.getAttribute("href");
      if (!hash || hash === "#") return;
      const dest = document.querySelector(hash);
      if (!dest) return;

      const lenis = lenisRef.current?.lenis;
      if (smoothEnabled && lenis) {
        event.preventDefault();
        lenis.scrollTo(dest as HTMLElement, { offset: -72, duration: 1.05 });
        window.history.replaceState(null, "", hash);
      }
    };

    document.addEventListener("click", onAnchorClick);
    return () => document.removeEventListener("click", onAnchorClick);
  }, [smoothEnabled]);

  return (
    <MotionConfig reducedMotion="user">
      {smoothEnabled ? (
        <ReactLenis
          root
          ref={lenisRef}
          options={{
            autoRaf: false,
            lerp: 0.085,
            smoothWheel: true,
            wheelMultiplier: 0.95,
          }}
        >
          {children}
        </ReactLenis>
      ) : (
        children
      )}
    </MotionConfig>
  );
}
