package dev.sonata.android.ui.i18n

interface SonataProviderAuthProperties : SonataStringSections {
    val extensionTokenAction: String get() = providerAuth.extensionTokenAction
    val providerAuthDeezerSubtitle: String get() = providerAuth.providerAuthDeezerSubtitle
    val providerAuthTidalSubtitle: String get() = providerAuth.providerAuthTidalSubtitle
    val providerAuthYtmSubtitle: String get() = providerAuth.providerAuthYtmSubtitle
    val providerAuthChoosePlatformTitle: String get() = providerAuth.providerAuthChoosePlatformTitle
    val providerAuthChoosePlatformSubtitle: String get() = providerAuth.providerAuthChoosePlatformSubtitle
    val providerAuthSwitchAccount: String get() = providerAuth.providerAuthSwitchAccount
    val providerAuthConnectedBadge: String get() = providerAuth.providerAuthConnectedBadge
    val providerAuthAutoDetected: String get() = providerAuth.providerAuthAutoDetected
    val providerAuthAlreadyLoggedInHint: String get() = providerAuth.providerAuthAlreadyLoggedInHint
    val providerAuthUseCurrentSession: String get() = providerAuth.providerAuthUseCurrentSession
    val providerAuthResetWebSession: String get() = providerAuth.providerAuthResetWebSession
    val providerAuthArlCookie: String get() = providerAuth.providerAuthArlCookie
    val providerAuthWebSignIn: String get() = providerAuth.providerAuthWebSignIn
    val providerAuthArlToken: String get() = providerAuth.providerAuthArlToken
    val providerAuthDeezerArlHint: String get() = providerAuth.providerAuthDeezerArlHint
    val providerAuthDeezerArlLabel: String get() = providerAuth.providerAuthDeezerArlLabel
    val providerAuthQobuzSubtitle: String get() = providerAuth.providerAuthQobuzSubtitle
    val providerAuthWebSso: String get() = providerAuth.providerAuthWebSso
    val providerAuthEmailPassword: String get() = providerAuth.providerAuthEmailPassword
    val providerAuthEmailOrUsername: String get() = providerAuth.providerAuthEmailOrUsername
    val providerAuthPassword: String get() = providerAuth.providerAuthPassword
    val providerAuthQobuzTokenLabel: String get() = providerAuth.providerAuthQobuzTokenLabel
    val providerAuthDeviceCode: String get() = providerAuth.providerAuthDeviceCode
    val providerAuthOpenTidalLink: String get() = providerAuth.providerAuthOpenTidalLink
    val providerAuthWaitingConfirmation: String get() = providerAuth.providerAuthWaitingConfirmation
    val providerAuthStartFailed: (String) -> String get() = providerAuth.providerAuthStartFailed
    val providerAuthFailed: (String) -> String get() = providerAuth.providerAuthFailed
    val providerAuthDeviceStartFailed: (String) -> String get() = providerAuth.providerAuthDeviceStartFailed
    val providerAuthTokenFailed: (String) -> String get() = providerAuth.providerAuthTokenFailed
    val dlLosslessFlac: String get() = providerAuth.dlLosslessFlac
    val dlLosslessFlacDesc: String get() = providerAuth.dlLosslessFlacDesc
    val dlLosslessFlacSize: String get() = providerAuth.dlLosslessFlacSize
    val dlHighestDesc: String get() = providerAuth.dlHighestDesc
    val dlHighestSize: String get() = providerAuth.dlHighestSize
    val dlHighDesc: String get() = providerAuth.dlHighDesc
    val dlHighSize: String get() = providerAuth.dlHighSize
    val dlStandardDesc: String get() = providerAuth.dlStandardDesc
    val dlStandardSize: String get() = providerAuth.dlStandardSize
    val dlLowDesc: String get() = providerAuth.dlLowDesc
    val dlLowSize: String get() = providerAuth.dlLowSize
    val moodFeelingBlue: String get() = providerAuth.moodFeelingBlue
    val moodHeartbreak: String get() = providerAuth.moodHeartbreak
}
