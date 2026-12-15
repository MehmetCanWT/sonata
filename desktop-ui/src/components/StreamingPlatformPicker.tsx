import { Check, ExternalLink, LogOut, RefreshCw } from "lucide-react";
import { useEffect, useState, type SVGProps } from "react";
import { useShallow } from "zustand/react/shallow";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { getStrings } from "@/i18n";
import { cn } from "@/lib/utils";
import { useSonataStore } from "@/store/useSonataStore";
import type { CatalogProvider } from "@/types/sonata";

type BrandIconProps = SVGProps<SVGSVGElement> & { size?: number };

const YTM_PATH =
  "M12 0C5.376 0 0 5.376 0 12s5.376 12 12 12 12-5.376 12-12S18.624 0 12 0zm0 19.104c-3.924 0-7.104-3.18-7.104-7.104S8.076 4.896 12 4.896s7.104 3.18 7.104 7.104-3.18 7.104-7.104 7.104zm0-13.332c-3.432 0-6.228 2.796-6.228 6.228S8.568 18.228 12 18.228s6.228-2.796 6.228-6.228S15.432 5.772 12 5.772zM9.684 15.54V8.46L15.816 12l-6.132 3.54z";

const DEEZER_PATH =
  "M.693 10.024c.381 0 .693-1.256.693-2.807 0-1.55-.312-2.807-.693-2.807C.312 4.41 0 5.666 0 7.217s.312 2.808.693 2.808ZM21.038 1.56c-.364 0-.684.805-.91 2.096C19.765 1.446 19.184 0 18.526 0c-.78 0-1.464 2.036-1.784 5-.312-2.158-.788-3.536-1.325-3.536-.745 0-1.386 2.704-1.62 6.472-.442-1.932-1.083-3.145-1.793-3.145s-1.35 1.213-1.793 3.145c-.242-3.76-.874-6.463-1.628-6.463-.537 0-1.013 1.378-1.325 3.535C6.938 2.036 6.262 0 5.474 0c-.658 0-1.247 1.447-1.602 3.665-.217-1.291-.546-2.105-.91-2.105-.675 0-1.221 2.807-1.221 6.272 0 3.466.546 6.273 1.221 6.273.277 0 .537-.476.736-1.273.32 2.928.996 4.938 1.776 4.938.606 0 1.143-1.204 1.507-3.11.251 3.622.875 6.195 1.602 6.195.46 0 .875-1.023 1.187-2.677C10.142 21.6 11 24 12.004 24c1.005 0 1.863-2.4 2.235-5.822.312 1.654.727 2.677 1.186 2.677.728 0 1.352-2.573 1.603-6.195.364 1.906.9 3.11 1.507 3.11.78 0 1.455-2.01 1.775-4.938.208.797.46 1.273.737 1.273.675 0 1.22-2.807 1.22-6.273-.008-3.457-.553-6.272-1.23-6.272ZM23.307 10.024c.381 0 .693-1.256.693-2.807 0-1.55-.312-2.807-.693-2.807-.381 0-.693 1.256-.693 2.807s.312 2.808.693 2.808Z";

const TIDAL_PATH =
  "M12.012 3.992L8.008 7.996 4.004 3.992 0 7.996 4.004 12l4.004-4.004L12.012 12l-4.004 4.004 4.004 4.004 4.004-4.004L12.012 12l4.004-4.004-4.004-4.004zM16.042 7.996l3.979-3.979L24 7.996l-3.979 3.979z";

export function YouTubeMusicIcon({ size = 18, className, ...props }: BrandIconProps) {
  return (
    <svg
      role="img"
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="#FF0033"
      aria-hidden="true"
      className={cn("shrink-0", className)}
      {...props}
    >
      <path d={YTM_PATH} />
    </svg>
  );
}

export function DeezerIcon({ size = 18, className, ...props }: BrandIconProps) {
  return (
    <svg
      role="img"
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="#A238FF"
      aria-hidden="true"
      className={cn("shrink-0", className)}
      {...props}
    >
      <path d={DEEZER_PATH} />
    </svg>
  );
}

export function TidalIcon({ size = 18, className, ...props }: BrandIconProps) {
  return (
    <svg
      role="img"
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="#06B6D4"
      aria-hidden="true"
      className={cn("shrink-0", className)}
      {...props}
    >
      <path d={TIDAL_PATH} />
    </svg>
  );
}

export function QobuzIcon({ size = 18, className, ...props }: BrandIconProps) {
  return (
    <svg
      role="img"
      viewBox="0 0 24 24"
      width={size}
      height={size}
      fill="none"
      aria-hidden="true"
      className={cn("shrink-0", className)}
      {...props}
    >
      <circle cx="11.2" cy="11.2" r="8.2" stroke="#2563EB" strokeWidth="2.2" />
      <circle cx="11.2" cy="11.2" r="2.3" fill="#3B82F6" />
      <path
        d="M14.8 14.8L20.5 20.5"
        stroke="#2563EB"
        strokeWidth="2.4"
        strokeLinecap="round"
      />
    </svg>
  );
}

export function ProviderBrandIcon({
  provider,
  size = 18,
  className,
}: {
  provider: CatalogProvider;
  size?: number;
  className?: string;
}) {
  switch (provider) {
    case "you_tube_music":
      return <YouTubeMusicIcon size={size} className={className} />;
    case "deezer":
      return <DeezerIcon size={size} className={className} />;
    case "tidal":
      return <TidalIcon size={size} className={className} />;
    case "qobuz":
      return <QobuzIcon size={size} className={className} />;
  }
}

export function getCatalogProviderLabel(provider: CatalogProvider): string {
  switch (provider) {
    case "you_tube_music":
      return "YouTube Music";
    case "deezer":
      return "Deezer";
    case "tidal":
      return "Tidal";
    case "qobuz":
      return "Qobuz";
  }
}

const PROVIDERS: Array<{
  id: CatalogProvider;
  name: string;
  tintClass: string;
  borderActiveClass: string;
}> = [
  {
    id: "you_tube_music",
    name: "YouTube Music",
    tintClass: "bg-[#FF0033]/12 border-[#FF0033]/30",
    borderActiveClass: "border-[#FF0033]/60 ring-1 ring-[#FF0033]/25",
  },
  {
    id: "deezer",
    name: "Deezer",
    tintClass: "bg-[#A238FF]/12 border-[#A238FF]/30",
    borderActiveClass: "border-[#A238FF]/60 ring-1 ring-[#A238FF]/25",
  },
  {
    id: "tidal",
    name: "Tidal",
    tintClass: "bg-cyan-500/12 border-cyan-500/30",
    borderActiveClass: "border-cyan-500/60 ring-1 ring-cyan-500/25",
  },
  {
    id: "qobuz",
    name: "Qobuz",
    tintClass: "bg-blue-500/12 border-blue-500/30",
    borderActiveClass: "border-blue-500/60 ring-1 ring-blue-500/25",
  },
];

function isSafeTidalVerificationUrl(raw: string): boolean {
  try {
    const parsed = new URL(raw);
    return (
      parsed.protocol === "https:" &&
      (parsed.hostname === "link.tidal.com" || parsed.hostname.endsWith(".tidal.com"))
    );
  } catch {
    return false;
  }
}

export function StreamingPlatformPicker({ compact = false }: { compact?: boolean }) {
  const {
    language,
    providerState,
    tidalDeviceAuth,
    availableBrowsers,
    signedInBrowser,
    signingIn,
    signInError,
  } = useSonataStore(
    useShallow((s) => ({
      language: s.snapshot.config.language,
      providerState: s.snapshot.provider_state,
      tidalDeviceAuth: s.snapshot.tidal_device_auth,
      availableBrowsers: s.snapshot.available_browsers,
      signedInBrowser: s.snapshot.signed_in_browser,
      signingIn: s.snapshot.signing_in,
      signInError: s.snapshot.sign_in_error,
    })),
  );
  const dispatch = useSonataStore((s) => s.dispatch);
  const t = getStrings(language);

  const [expandedAuth, setExpandedAuth] = useState<CatalogProvider | null>(null);
  const [deezerArl, setDeezerArl] = useState("");
  const [qobuzMode, setQobuzMode] = useState<"credentials" | "token">("credentials");
  const [qobuzEmail, setQobuzEmail] = useState("");
  const [qobuzPassword, setQobuzPassword] = useState("");
  const [qobuzToken, setQobuzToken] = useState("");

  // Automatically poll Tidal device authorization while a device session is active.
  useEffect(() => {
    if (!tidalDeviceAuth?.device_code) return;
    const intervalMs = Math.max(3, tidalDeviceAuth.interval_secs || 5) * 1000;
    const id = window.setInterval(() => {
      void dispatch({
        type: "PollTidalDeviceAuth",
        device_code: tidalDeviceAuth.device_code,
      });
    }, intervalMs);
    return () => window.clearInterval(id);
  }, [dispatch, tidalDeviceAuth?.device_code, tidalDeviceAuth?.interval_secs]);

  const activeProvider = providerState?.active_provider ?? "you_tube_music";
  const accounts = providerState?.accounts ?? [];

  const getAccountStatus = (provider: CatalogProvider) =>
    accounts.find((a) => a.provider === provider);

  const tidalSignedIn = Boolean(getAccountStatus("tidal")?.signed_in);
  useEffect(() => {
    if (tidalSignedIn && expandedAuth === "tidal") {
      setExpandedAuth(null);
    }
  }, [tidalSignedIn, expandedAuth]);

  return (
    <div className="space-y-3" data-testid="streaming-platform-picker">
      {signInError && (
        <div
          role="alert"
          className="flex items-center justify-between gap-2 rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-400"
        >
          <span className="min-w-0 break-words">{signInError}</span>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            onClick={() => void dispatch({ type: "ClearSignInError" })}
          >
            {t.closeDialog}
          </Button>
        </div>
      )}

      <div className={cn("grid gap-2.5", compact ? "grid-cols-1" : "grid-cols-1 @md:grid-cols-2")}>
        {PROVIDERS.map((entry) => {
          const status = getAccountStatus(entry.id);
          const isActive = activeProvider === entry.id;
          const isSignedIn = Boolean(status?.signed_in);
          const accountLabel =
            entry.id === "you_tube_music" && isSignedIn
              ? status?.profile?.name ||
                (signedInBrowser ? `${t.signedInVia} ${signedInBrowser}` : t.connectedLabel)
              : isSignedIn
                ? status?.profile?.name || status?.profile?.email || t.connectedLabel
                : t.notSignedIn;
          const isExpanded = expandedAuth === entry.id;

          return (
            <div
              key={entry.id}
              data-testid={`provider-card-${entry.id}`}
              className={cn(
                "min-w-0 space-y-2.5 rounded-[22px] border bg-[var(--md-surface-container-low)] p-3.5 transition-colors hover:bg-[var(--md-surface-container)]",
                isActive ? entry.borderActiveClass : "border-[var(--border-hairline)]",
              )}
            >
              <div className="flex flex-wrap items-center justify-between gap-2.5">
                <div className="flex min-w-0 flex-1 items-center gap-2.5">
                  <div
                    className={cn(
                      "flex size-10 shrink-0 items-center justify-center rounded-[14px] border",
                      entry.tintClass,
                    )}
                  >
                    <ProviderBrandIcon provider={entry.id} size={18} />
                  </div>
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <span className="truncate text-sm font-semibold text-[var(--ink-primary)]">
                        {entry.name}
                      </span>
                      {isActive && (
                        <Badge className="shrink-0 border-emerald-500/30 bg-emerald-500/10 text-emerald-600 dark:text-emerald-400 normal-case tracking-normal">
                          <Check className="h-3 w-3" />
                          {t.activeProviderBadge}
                        </Badge>
                      )}
                    </div>
                    <div className="truncate text-[11px] text-[var(--ink-secondary)]">
                      {accountLabel}
                    </div>
                  </div>
                </div>

                <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                  {!isActive && (
                    <Button
                      type="button"
                      size="sm"
                      variant="secondary"
                      onClick={() =>
                        void dispatch({ type: "SetActiveProvider", provider: entry.id })
                      }
                    >
                      {t.switchProvider}
                    </Button>
                  )}
                  {isSignedIn ? (
                    <Button
                      type="button"
                      size="sm"
                      variant="ghost"
                      title={t.signOut}
                      aria-label={`${t.signOut} ${entry.name}`}
                      onClick={() =>
                        void dispatch({ type: "SignOutProvider", provider: entry.id })
                      }
                    >
                      <LogOut className="h-3.5 w-3.5" />
                    </Button>
                  ) : (
                    <Button
                      type="button"
                      size="sm"
                      variant={isExpanded ? "secondary" : "accent"}
                      onClick={() =>
                        setExpandedAuth((prev) => (prev === entry.id ? null : entry.id))
                      }
                    >
                      {t.connectProvider}
                    </Button>
                  )}
                </div>
              </div>

              {isExpanded && !isSignedIn && (
                <div className="border-t border-[var(--border-hairline)] pt-2.5 space-y-2">
                  {entry.id === "you_tube_music" && (
                    <div className="space-y-1.5 max-h-48 overflow-y-auto sonata-scroll">
                      {availableBrowsers.map((b) => (
                        <button
                          key={b.id}
                          type="button"
                          disabled={signingIn}
                          onClick={() =>
                            void dispatch({ type: "SignInWithBrowser", browser_id: b.id })
                          }
                          className="flex w-full items-center justify-between rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-3 py-2 text-xs hover:bg-[var(--bg-hover)] disabled:opacity-50"
                        >
                          <span className="font-medium text-[var(--ink-primary)]">{b.label}</span>
                          <span className="text-[11px] text-[var(--ink-muted)]">
                            {b.detected ? t.detected : t.notDetected}
                          </span>
                        </button>
                      ))}
                    </div>
                  )}

                  {entry.id === "deezer" && (
                    <form
                      onSubmit={(e) => {
                        e.preventDefault();
                        const trimmed = deezerArl.trim();
                        if (!trimmed) return;
                        void dispatch({ type: "SignInDeezerArl", arl: trimmed });
                        setDeezerArl("");
                      }}
                      className="space-y-2"
                    >
                      <p className="text-[11px] text-[var(--ink-muted)]">{t.deezerArlHint}</p>
                      <div className="flex items-center gap-2">
                        <Input
                          type="password"
                          value={deezerArl}
                          onChange={(e) => setDeezerArl(e.target.value)}
                          placeholder={t.deezerArlPlaceholder}
                          className="h-8 flex-1 text-xs"
                        />
                        <Button
                          type="submit"
                          size="sm"
                          variant="accent"
                          disabled={signingIn || !deezerArl.trim()}
                        >
                          {t.signIn}
                        </Button>
                      </div>
                    </form>
                  )}

                  {entry.id === "tidal" && (
                    <div className="space-y-2">
                      {tidalDeviceAuth ? (
                        <div className="rounded-lg border border-cyan-500/30 bg-cyan-500/8 p-2.5 space-y-2">
                          <p className="text-[11px] text-[var(--ink-secondary)]">
                            {t.tidalDeviceCodeHint}
                          </p>
                          <div className="flex items-center justify-between gap-2">
                            <code className="rounded-md bg-[var(--bg-elevated)] px-2.5 py-1 text-sm font-bold tracking-widest text-[var(--ink-primary)]">
                              {tidalDeviceAuth.user_code}
                            </code>
                            {isSafeTidalVerificationUrl(
                              tidalDeviceAuth.verification_uri_complete ||
                                tidalDeviceAuth.verification_uri,
                            ) && (
                              <a
                                href={
                                  tidalDeviceAuth.verification_uri_complete ||
                                  tidalDeviceAuth.verification_uri
                                }
                                target="_blank"
                                rel="noopener noreferrer"
                                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-elevated)] px-2.5 py-1 text-xs font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-hover)]"
                              >
                                <ExternalLink className="h-3 w-3" />
                                {t.tidalOpenVerificationLink}
                              </a>
                            )}
                          </div>
                          <div className="flex items-center justify-between gap-2 pt-0.5">
                            <span className="inline-flex items-center gap-1.5 text-[11px] text-[var(--ink-muted)]">
                              <RefreshCw className="h-3 w-3 animate-spin" />
                              {t.tidalWaitingAuth}
                            </span>
                            <Button
                              type="button"
                              size="sm"
                              variant="ghost"
                              onClick={() => void dispatch({ type: "CancelTidalDeviceAuth" })}
                            >
                              {t.cancel}
                            </Button>
                          </div>
                        </div>
                      ) : (
                        <Button
                          type="button"
                          size="sm"
                          variant="accent"
                          disabled={signingIn}
                          onClick={() => void dispatch({ type: "StartTidalDeviceAuth" })}
                        >
                          {t.tidalStartDeviceLogin}
                        </Button>
                      )}
                    </div>
                  )}

                  {entry.id === "qobuz" && (
                    <div className="space-y-2">
                      <div className="flex items-center gap-1.5">
                        <button
                          type="button"
                          onClick={() => setQobuzMode("credentials")}
                          className={cn(
                            "rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors",
                            qobuzMode === "credentials"
                              ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                              : "border-[var(--border-hairline)] text-[var(--ink-secondary)]",
                          )}
                        >
                          {t.qobuzUseCredentials}
                        </button>
                        <button
                          type="button"
                          onClick={() => setQobuzMode("token")}
                          className={cn(
                            "rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors",
                            qobuzMode === "token"
                              ? "border-[var(--accent)] bg-[var(--accent)]/15 text-[var(--ink-primary)]"
                              : "border-[var(--border-hairline)] text-[var(--ink-secondary)]",
                          )}
                        >
                          {t.qobuzUseToken}
                        </button>
                      </div>

                      {qobuzMode === "credentials" ? (
                        <form
                          onSubmit={(e) => {
                            e.preventDefault();
                            if (!qobuzEmail.trim() || !qobuzPassword) return;
                            void dispatch({
                              type: "SignInQobuzCredentials",
                              email_or_username: qobuzEmail.trim(),
                              password: qobuzPassword,
                            });
                            setQobuzPassword("");
                          }}
                          className="space-y-1.5"
                        >
                          <Input
                            value={qobuzEmail}
                            onChange={(e) => setQobuzEmail(e.target.value)}
                            placeholder={t.qobuzEmailPlaceholder}
                            className="h-8 text-xs"
                          />
                          <div className="flex items-center gap-2">
                            <Input
                              type="password"
                              value={qobuzPassword}
                              onChange={(e) => setQobuzPassword(e.target.value)}
                              placeholder={t.qobuzPasswordPlaceholder}
                              className="h-8 flex-1 text-xs"
                            />
                            <Button
                              type="submit"
                              size="sm"
                              variant="accent"
                              disabled={signingIn || !qobuzEmail.trim() || !qobuzPassword}
                            >
                              {t.signIn}
                            </Button>
                          </div>
                        </form>
                      ) : (
                        <form
                          onSubmit={(e) => {
                            e.preventDefault();
                            if (!qobuzToken.trim()) return;
                            void dispatch({
                              type: "SignInQobuzToken",
                              token: qobuzToken.trim(),
                            });
                            setQobuzToken("");
                          }}
                          className="flex items-center gap-2"
                        >
                          <Input
                            type="password"
                            value={qobuzToken}
                            onChange={(e) => setQobuzToken(e.target.value)}
                            placeholder={t.qobuzTokenPlaceholder}
                            className="h-8 flex-1 text-xs"
                          />
                          <Button
                            type="submit"
                            size="sm"
                            variant="accent"
                            disabled={signingIn || !qobuzToken.trim()}
                          >
                            {t.signIn}
                          </Button>
                        </form>
                      )}
                    </div>
                  )}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );
}
