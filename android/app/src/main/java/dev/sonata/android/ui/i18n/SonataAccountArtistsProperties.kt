package dev.sonata.android.ui.i18n

interface SonataAccountArtistsProperties : SonataStringSections {
    val followedArtistsTitle: String get() = accountArtists.followedArtistsTitle
    val followedArtistsSubtitle: String get() = accountArtists.followedArtistsSubtitle
    val followedArtistsCount: (Int) -> String get() = accountArtists.followedArtistsCount
    val followedArtistsEmptyTitle: String get() = accountArtists.followedArtistsEmptyTitle
    val followedArtistsEmptySubtitle: String get() = accountArtists.followedArtistsEmptySubtitle
    val followedArtistsSignInHint: String get() = accountArtists.followedArtistsSignInHint
    val unfollow: String get() = accountArtists.unfollow
    val followArtistCd: (String) -> String get() = accountArtists.followArtistCd
    val unfollowArtistCd: (String) -> String get() = accountArtists.unfollowArtistCd
    val followedArtistStatus: (String) -> String get() = accountArtists.followedArtistStatus
    val unfollowedArtistStatus: (String) -> String get() = accountArtists.unfollowedArtistStatus
    val artistFollowUpdateFailed: String get() = accountArtists.artistFollowUpdateFailed
    val streamingPlatformsTitle: String get() = accountArtists.streamingPlatformsTitle
    val streamingPlatformsSubtitle: String get() = accountArtists.streamingPlatformsSubtitle
    val providerStatusActive: String get() = accountArtists.providerStatusActive
    val providerStatusSwitch: String get() = accountArtists.providerStatusSwitch
    val providerStatusSignIn: String get() = accountArtists.providerStatusSignIn
    val providerStatusConnected: String get() = accountArtists.providerStatusConnected
    val releasesCount: (Int) -> String get() = accountArtists.releasesCount
}
