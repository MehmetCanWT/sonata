import { Disc3 } from "lucide-react";
import { memo, useCallback, useEffect, useRef, useState } from "react";
import { resolveArtworkSrc } from "@/lib/ipc";
import { cn } from "@/lib/utils";

const MAX_MOTION_BLOB_CACHE = 4;
const MAX_MOTION_BLOB_BYTES = 64 * 1024 * 1024;
interface MotionBlobEntry {
  url: string;
  refs: number;
}
const motionBlobCache = new Map<string, MotionBlobEntry>();

function retainMotionBlob(key: string): string | undefined {
  const entry = motionBlobCache.get(key);
  if (!entry) return undefined;
  entry.refs += 1;
  motionBlobCache.delete(key);
  motionBlobCache.set(key, entry);
  return entry.url;
}

function releaseMotionBlob(key: string) {
  const entry = motionBlobCache.get(key);
  if (!entry) return;
  entry.refs = Math.max(0, entry.refs - 1);
  evictUnreferencedMotionBlobs();
}

function evictUnreferencedMotionBlobs(keepKey?: string, forceAllUnreferenced = false) {
  for (const [key, entry] of motionBlobCache.entries()) {
    if (key === keepKey || entry.refs > 0) continue;
    if (!forceAllUnreferenced && motionBlobCache.size <= MAX_MOTION_BLOB_CACHE) break;
    motionBlobCache.delete(key);
    URL.revokeObjectURL(entry.url);
  }
}

function setCachedMotionBlob(key: string, blobUrl: string): string {
  const existing = motionBlobCache.get(key);
  if (existing) {
    if (existing.url !== blobUrl) {
      URL.revokeObjectURL(blobUrl);
    }
    existing.refs += 1;
    motionBlobCache.delete(key);
    motionBlobCache.set(key, existing);
    return existing.url;
  }
  motionBlobCache.set(key, { url: blobUrl, refs: 1 });
  evictUnreferencedMotionBlobs(key, false);
  return blobUrl;
}

interface ArtworkImageProps {
  src?: string | null;
  motionSrc?: string | null;
  motionPaused?: boolean;
  alt: string;
  className?: string;
  imgClassName?: string;
  rounded?: string;
  loading?: "eager" | "lazy";
}

export const ArtworkImage = memo(function ArtworkImage({
  src,
  motionSrc,
  motionPaused = false,
  alt,
  className,
  imgClassName,
  rounded = "rounded-lg",
  loading = "eager",
}: ArtworkImageProps) {
  const [failed, setFailed] = useState(false);
  const directMotionUrl = resolveArtworkSrc(motionSrc);
  const [videoSrc, setVideoSrc] = useState<string | undefined>(undefined);
  const [videoReady, setVideoReady] = useState(false);
  const [usedBlobFallback, setUsedBlobFallback] = useState(false);
  const [videoFailed, setVideoFailed] = useState(false);
  const [settledSrc, setSettledSrc] = useState<string | undefined>(undefined);
  const [imgLoaded, setImgLoaded] = useState(false);
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const stallTimerRef = useRef<number | null>(null);
  const errorAbortRef = useRef<AbortController | null>(null);
  const activeMotionUrlRef = useRef<string | undefined>(directMotionUrl);
  activeMotionUrlRef.current = directMotionUrl;
  const retainedBlobKeyRef = useRef<string | null>(null);
  const videoSrcRef = useRef<string | undefined>(videoSrc);
  videoSrcRef.current = videoSrc;

  useEffect(() => {
    setFailed(false);
    setImgLoaded(false);
  }, [src]);

  useEffect(() => {
    const releasePrevious = () => {
      if (retainedBlobKeyRef.current) {
        releaseMotionBlob(retainedBlobKeyRef.current);
        retainedBlobKeyRef.current = null;
      }
    };
    if (stallTimerRef.current !== null) {
      window.clearTimeout(stallTimerRef.current);
      stallTimerRef.current = null;
    }
    if (!directMotionUrl) {
      releasePrevious();
      setVideoSrc(undefined);
      setVideoReady(false);
      setUsedBlobFallback(false);
      setVideoFailed(false);
      return;
    }
    const cached = retainMotionBlob(directMotionUrl);
    if (cached) {
      releasePrevious();
      retainedBlobKeyRef.current = directMotionUrl;
      setVideoSrc(cached);
      if (videoSrcRef.current !== cached || (videoRef.current?.readyState ?? 0) < 2) {
        setVideoReady(false);
      }
      setUsedBlobFallback(true);
      setVideoFailed(false);
      return () => {
        releasePrevious();
      };
    }

    // Preload once into a ref-counted RAM blob URL so seamless looping never stalls on Tauri asset IPC.
    let cancelled = false;
    const controller = typeof AbortController !== "undefined" ? new AbortController() : null;
    releasePrevious();
    setVideoSrc(undefined);
    setVideoReady(false);
    setUsedBlobFallback(false);
    setVideoFailed(false);

    if (typeof fetch === "function") {
      void fetch(
        directMotionUrl,
        controller ? { signal: controller.signal } : undefined,
      )
        .then((res) => {
          if (!res.ok) throw new Error(`Motion artwork HTTP ${res.status}`);
          const contentLength = Number(res.headers.get("content-length"));
          if (Number.isFinite(contentLength) && contentLength > MAX_MOTION_BLOB_BYTES) {
            throw new Error("Motion artwork too large");
          }
          return res.arrayBuffer();
        })
        .then((buf) => {
          if (cancelled) return;
          if (buf.byteLength > MAX_MOTION_BLOB_BYTES) {
            throw new Error("Motion artwork too large");
          }
          const blobUrl = URL.createObjectURL(new Blob([buf], { type: "video/mp4" }));
          const retainedUrl = setCachedMotionBlob(directMotionUrl, blobUrl);
          retainedBlobKeyRef.current = directMotionUrl;
          setUsedBlobFallback(true);
          setVideoSrc(retainedUrl);
        })
        .catch(() => {
          if (cancelled) return;
          setUsedBlobFallback(false);
          setVideoSrc(directMotionUrl);
        });
    } else {
      setUsedBlobFallback(false);
      setVideoSrc(directMotionUrl);
    }

    return () => {
      cancelled = true;
      controller?.abort();
      errorAbortRef.current?.abort();
      errorAbortRef.current = null;
      if (stallTimerRef.current !== null) {
        window.clearTimeout(stallTimerRef.current);
        stallTimerRef.current = null;
      }
      const el = videoRef.current;
      if (el) {
        el.pause();
        el.removeAttribute("src");
        el.load();
      }
      releasePrevious();
    };
  }, [directMotionUrl]);

  const ensurePlaying = useCallback(() => {
    const el = videoRef.current;
    if (!el || !videoSrc || videoFailed || motionPaused) return;
    if (el.readyState >= 2 && el.paused) {
      void el.play().catch(() => {});
    }
  }, [motionPaused, videoFailed, videoSrc]);

  useEffect(() => {
    const el = videoRef.current;
    if (!el || !videoSrc || videoFailed) return;
    if (motionPaused) {
      el.pause();
    } else {
      void el.play().catch(() => {});
    }
  }, [motionPaused, videoSrc, videoFailed]);

  useEffect(() => {
    if (!videoSrc || videoFailed || motionPaused) return;
    let lastTime = -1;
    let frozenTicks = 0;
    let recoveryAttempts = 0;
    const watchdog = window.setInterval(() => {
      if (document.visibilityState === "hidden") return;
      const el = videoRef.current;
      if (!el || el.readyState < 2) return;
      const cur = el.currentTime;
      if (Number.isFinite(cur) && lastTime >= 0 && Math.abs(cur - lastTime) < 0.01) {
        frozenTicks += 1;
        if (frozenTicks >= 2) {
          frozenTicks = 0;
          recoveryAttempts += 1;
          if (recoveryAttempts > 2) {
            setVideoFailed(true);
            setVideoReady(false);
            return;
          }
          try {
            el.currentTime = el.seekable.length > 0 ? el.seekable.start(0) : 0;
          } catch {
            // ignore unseekable transient state
          }
          void el.play().catch(() => {});
        }
      } else {
        frozenTicks = 0;
        if (lastTime >= 0) {
          recoveryAttempts = 0;
        }
      }
      lastTime = cur;
    }, 1500);

    const onResume = () => {
      if (document.visibilityState === "hidden") {
        videoRef.current?.pause();
        evictUnreferencedMotionBlobs(directMotionUrl, true);
      } else {
        frozenTicks = 0;
        ensurePlaying();
      }
    };
    window.addEventListener("focus", onResume);
    window.addEventListener("resize", onResume);
    document.addEventListener("visibilitychange", onResume);
    return () => {
      window.clearInterval(watchdog);
      window.removeEventListener("focus", onResume);
      window.removeEventListener("resize", onResume);
      document.removeEventListener("visibilitychange", onResume);
    };
  }, [directMotionUrl, ensurePlaying, motionPaused, videoFailed, videoSrc]);

  const scheduleRecovery = useCallback(() => {
    if (motionPaused || videoFailed) return;
    if (stallTimerRef.current !== null) {
      window.clearTimeout(stallTimerRef.current);
    }
    stallTimerRef.current = window.setTimeout(() => {
      stallTimerRef.current = null;
      ensurePlaying();
    }, 120);
  }, [ensurePlaying, motionPaused, videoFailed]);

  const resolved = failed ? undefined : resolveArtworkSrc(src);

  const handleVideoError = () => {
    if (usedBlobFallback || !directMotionUrl) {
      setVideoFailed(true);
      setVideoReady(false);
      return;
    }
    const targetUrl = directMotionUrl;
    errorAbortRef.current?.abort();
    const controller = typeof AbortController !== "undefined" ? new AbortController() : null;
    errorAbortRef.current = controller;
    setUsedBlobFallback(true);
    setVideoReady(false);
    void fetch(targetUrl, controller ? { signal: controller.signal } : undefined)
      .then((res) => {
        if (!res.ok) throw new Error(`Motion artwork HTTP ${res.status}`);
        const contentLength = Number(res.headers.get("content-length"));
        if (Number.isFinite(contentLength) && contentLength > MAX_MOTION_BLOB_BYTES) {
          throw new Error("Motion artwork too large");
        }
        return res.arrayBuffer();
      })
      .then((buf) => {
        if (controller?.signal.aborted || activeMotionUrlRef.current !== targetUrl) {
          return;
        }
        if (buf.byteLength > MAX_MOTION_BLOB_BYTES) {
          throw new Error("Motion artwork too large");
        }
        const blobUrl = URL.createObjectURL(new Blob([buf], { type: "video/mp4" }));
        const retainedUrl = setCachedMotionBlob(targetUrl, blobUrl);
        if (retainedBlobKeyRef.current && retainedBlobKeyRef.current !== targetUrl) {
          releaseMotionBlob(retainedBlobKeyRef.current);
        }
        retainedBlobKeyRef.current = targetUrl;
        setVideoSrc(retainedUrl);
      })
      .catch(() => {
        if (controller?.signal.aborted || activeMotionUrlRef.current !== targetUrl) {
          return;
        }
        setVideoFailed(true);
      });
  };

  return (
    <div
      className={cn(
        "art-frame relative shrink-0 overflow-hidden bg-[var(--md-surface-container-highest)] border border-[var(--border-hairline)] flex items-center justify-center",
        rounded,
        className,
      )}
    >
      {settledSrc && settledSrc !== resolved && !imgLoaded && (
        <img
          src={settledSrc}
          alt=""
          aria-hidden="true"
          draggable={false}
          decoding="async"
          className={cn("pointer-events-none absolute inset-0 h-full w-full object-cover", imgClassName)}
        />
      )}
      {resolved ? (
        <img
          src={resolved}
          alt={alt}
          loading={loading}
          decoding="async"
          draggable={false}
          onLoad={() => {
            setImgLoaded(true);
            setSettledSrc(resolved);
          }}
          onError={() => {
            setFailed(true);
            setImgLoaded(false);
          }}
          className={cn("relative h-full w-full object-cover", imgClassName)}
        />
      ) : (
        <Disc3 className="h-2/5 w-2/5 text-[var(--ink-muted)]" />
      )}

      {videoSrc && !videoFailed && (
        <video
          key={videoSrc}
          ref={videoRef}
          src={videoSrc}
          autoPlay={!motionPaused}
          loop
          muted
          playsInline
          preload="auto"
          onLoadedData={(e) => {
            const el = e.currentTarget;
            if (motionPaused) {
              el.pause();
              if (el.videoWidth > 0) setVideoReady(true);
            } else {
              void el.play().catch(() => {});
            }
          }}
          onPlaying={(e) => {
            if (e.currentTarget.videoWidth > 0) {
              setVideoReady(true);
            }
          }}
          onEnded={(e) => {
            const el = e.currentTarget;
            if (!el.ended) return;
            el.currentTime = el.seekable.length > 0 ? el.seekable.start(0) : 0;
            if (!motionPaused) {
              void el.play().catch(() => {});
            }
          }}
          onStalled={scheduleRecovery}
          onPause={() => {
            const el = videoRef.current;
            if (!motionPaused && el && !el.ended && el.readyState >= 2) {
              scheduleRecovery();
            }
          }}
          onError={handleVideoError}
          className={cn(
            "pointer-events-none absolute inset-0 h-full w-full object-cover transition-opacity duration-300",
            videoReady ? "opacity-100" : "opacity-0",
            imgClassName,
          )}
        />
      )}
    </div>
  );
});
