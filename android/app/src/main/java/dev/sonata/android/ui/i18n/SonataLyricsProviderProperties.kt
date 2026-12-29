package dev.sonata.android.ui.i18n

interface SonataLyricsProviderProperties : SonataStringSections {
    val lyricsProviderAction: String get() = lyricsProvider.lyricsProviderAction
    val lyricsProviderButtonCd: String get() = lyricsProvider.lyricsProviderButtonCd
    val lyricsProviderSheetTitle: String get() = lyricsProvider.lyricsProviderSheetTitle
    val lyricsProviderSheetSubtitle: String get() = lyricsProvider.lyricsProviderSheetSubtitle
    val lyricsProviderLoading: String get() = lyricsProvider.lyricsProviderLoading
    val lyricsProviderFetchingMore: String get() = lyricsProvider.lyricsProviderFetchingMore
    val lyricsSyncWordSynced: String get() = lyricsProvider.lyricsSyncWordSynced
    val lyricsSyncLineSynced: String get() = lyricsProvider.lyricsSyncLineSynced
    val lyricsSyncPlain: String get() = lyricsProvider.lyricsSyncPlain
    val lyricsSyncAuto: String get() = lyricsProvider.lyricsSyncAuto
    val lyricsProviderLineCount: (Int) -> String get() = lyricsProvider.lyricsProviderLineCount
    val lyricsProviderEmpty: String get() = lyricsProvider.lyricsProviderEmpty
    val lyricsProviderNoLyricsFrom: (String) -> String get() = lyricsProvider.lyricsProviderNoLyricsFrom
    val lyricsProviderActive: String get() = lyricsProvider.lyricsProviderActive
    val lyricsProviderSelectedCd: String get() = lyricsProvider.lyricsProviderSelectedCd
    val lyricsProviderPriorityHint: String get() = lyricsProvider.lyricsProviderPriorityHint
    val lyricsProviderMoveUpCd: String get() = lyricsProvider.lyricsProviderMoveUpCd
    val lyricsProviderMoveDownCd: String get() = lyricsProvider.lyricsProviderMoveDownCd
    val lyricsProviderUnavailableShort: String get() = lyricsProvider.lyricsProviderUnavailableShort
    val lyricsProviderResetOrder: String get() = lyricsProvider.lyricsProviderResetOrder
}
