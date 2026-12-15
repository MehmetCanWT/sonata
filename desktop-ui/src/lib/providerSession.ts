import type {
  ActiveProviderStateDto,
  CatalogProvider,
  ProviderAccountStatusDto,
  YtAccountProfile,
} from "@/types/sonata";

const LIKED_PLAYLIST_LOWER_IDS = new Set([
  "vllm",
  "lm",
  "tidal:liked",
  "qobuz:liked",
  "deezer:liked",
]);

export function stripVlPrefix(v: string | null | undefined): string {
  return (v ?? "").trim().replace(/^VL/, "");
}

export function isLikedPlaylistId(id: string | null | undefined): boolean {
  const trimmed = (id ?? "").trim().toLowerCase();
  return LIKED_PLAYLIST_LOWER_IDS.has(trimmed);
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

export interface ActiveProviderSession {
  provider: CatalogProvider;
  label: string;
  account: ProviderAccountStatusDto | undefined;
  signedIn: boolean;
  profile: YtAccountProfile | null;
  avatar: string | null;
}

export function resolveActiveProviderSession(params: {
  providerState?: ActiveProviderStateDto | null;
  signedInBrowser?: string | null;
  userProfile?: YtAccountProfile | null;
  userAvatarPath?: string | null;
}): ActiveProviderSession {
  const provider: CatalogProvider = params.providerState?.active_provider ?? "you_tube_music";
  const account = params.providerState?.accounts.find((a) => a.provider === provider);
  const signedIn = Boolean(
    account?.signed_in || (provider === "you_tube_music" && params.signedInBrowser),
  );
  const profile = signedIn ? (params.userProfile ?? account?.profile ?? null) : null;
  const avatar = signedIn ? params.userAvatarPath || profile?.avatar_url || null : null;
  return {
    provider,
    label: getCatalogProviderLabel(provider),
    account,
    signedIn,
    profile,
    avatar,
  };
}
