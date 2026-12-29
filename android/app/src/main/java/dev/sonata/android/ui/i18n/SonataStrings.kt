package dev.sonata.android.ui.i18n

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import dev.sonata.android.data.AppLanguage
import java.util.Locale

data class SonataStrings(
    override val common: CommonStrings,
    override val feed: FeedStrings,
    override val player: PlayerStrings,
    override val settings: SettingsStrings,
    override val discord: DiscordStrings,
    override val eq: EqStrings,
    override val smartSync: SmartSyncStrings,
    override val servers: ServerStrings = EnglishServerStrings,
    override val themes: ThemeOverhaulStrings = EnglishThemeOverhaulStrings,
    override val lyricShare: LyricShareStrings = EnglishLyricShareStrings,
    override val audioOutput: AudioOutputStrings = EnglishAudioOutputStrings,
    override val onboarding: OnboardingStrings = EnglishOnboardingStrings,
    override val fontPicker: FontPickerStrings = EnglishFontPickerStrings,
    override val overhaulExtra: OverhaulExtraStrings = EnglishOverhaulExtraStrings,
    override val settingsV2: SettingsV2Strings = EnglishSettingsV2Strings,
    override val widget: WidgetStrings = EnglishWidgetStrings,
    override val accountArtists: AccountArtistsStrings = EnglishAccountArtistsStrings,
    override val lyricsProvider: LyricsProviderStrings = EnglishLyricsProviderStrings,
    override val providerAuth: ProviderAuthAndDownloadStrings = EnglishProviderAuthAndDownloadStrings,
) :
    SonataCommonProperties,
    SonataFeedProperties,
    SonataPlayerProperties,
    SonataSettingsProperties,
    SonataDiscordProperties,
    SonataEqProperties,
    SonataSmartSyncProperties,
    SonataThemesProperties,
    SonataAccountArtistsProperties,
    SonataLyricsProviderProperties,
    SonataProviderAuthProperties {

    fun updateDownloadsScanning(count: Int): String = settings.updateDownloadsScanning(count)
    fun updateDownloadsProgress(checked: Int, total: Int, upgraded: Int): String = settings.updateDownloadsProgress(checked, total, upgraded)
    fun updateDownloadsUpgraded(count: Int): String = settings.updateDownloadsUpgraded(count)
    fun updateDownloadsNoFlacFound(count: Int): String = settings.updateDownloadsNoFlacFound(count)
    fun smartSyncIntervalHoursChip(hours: Int): String = smartSync.smartSyncIntervalHoursChip(hours)
    fun smartSyncStorageUsage(used: String, limitGb: Int): String = smartSync.smartSyncStorageUsage(used, limitGb)
    fun smartSyncRunning(done: Int, total: Int): String = smartSync.smartSyncRunning(done, total)
    fun smartSyncLimitReached(limitGb: Int): String = smartSync.smartSyncLimitReached(limitGb)
    fun smartSyncCompleted(count: Int): String = smartSync.smartSyncCompleted(count)
}

internal enum class HomeChart { SONGS, ARTISTS, MOST_PLAYED_ARTISTS, POPULAR, MOST_STREAMED, PLAYLISTS, ALBUMS }

internal fun homeChart(title: String): HomeChart? = when (title.trim().lowercase(Locale.ROOT)) {
    "top songs", "top tracks", "popular songs", "popular tracks", "top worldwide", "top global",
    "popüler şarkılar", "en popüler şarkılar", "dünya çapında popüler",
    "популярные треки", "популярные песни", "топ треков", "топ песен", "мировой топ" -> HomeChart.SONGS
    "top artists", "popular artists", "popüler sanatçılar", "популярные исполнители" -> HomeChart.ARTISTS
    "most played artists", "most listened artists", "most listened to artists", "your top artists",
    "en çok dinlenen sanatçılar", "самые прослушиваемые исполнители" -> HomeChart.MOST_PLAYED_ARTISTS
    "popular", "popular now", "popülerler", "популярное" -> HomeChart.POPULAR
    "most streamed", "most played", "en çok dinlenenler", "en çok çalınanlar", "самые прослушиваемые" -> HomeChart.MOST_STREAMED
    "top playlist", "top playlists", "popular playlists", "popüler çalma listeleri", "популярные плейлисты" -> HomeChart.PLAYLISTS
    "top albums", "popular albums", "popüler albümler", "популярные альбомы" -> HomeChart.ALBUMS
    else -> null
}

/**
 * Localizes well-known provider feed shelf titles while preserving unknown titles verbatim.
 */
fun localizeShelfTitle(raw: String, strings: SonataStrings): String {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("similar to ") && trimmed.length > "similar to ".length) {
        return strings.similarToPrefix(trimmed.substring("similar to ".length).trim())
    }
    if (lower.startsWith("more like ") && trimmed.length > "more like ".length) {
        return strings.similarToPrefix(trimmed.substring("more like ".length).trim())
    }
    if (lower.startsWith("more from ") && trimmed.length > "more from ".length) {
        return strings.moreFromPrefix(trimmed.substring("more from ".length).trim())
    }
    if (lower.startsWith("because you listened to ") && trimmed.length > "because you listened to ".length) {
        return strings.becauseYouListenedToPrefix(trimmed.substring("because you listened to ".length).trim())
    }
    if (lower.startsWith("inspired by ") && trimmed.length > "inspired by ".length) {
        return strings.becauseYouListenedToPrefix(trimmed.substring("inspired by ".length).trim())
    }
    if (lower.startsWith("похоже на ") && trimmed.length > "похоже на ".length) {
        return strings.similarToPrefix(trimmed.substring("похоже на ".length).trim())
    }
    if (lower.startsWith("ещё от ") && trimmed.length > "ещё от ".length) {
        return strings.moreFromPrefix(trimmed.substring("ещё от ".length).trim())
    }
    return when (lower) {
        "quick picks", "hızlı seçimler", "быстрый выбор" -> strings.quickPicks
        "listen again", "back to your favorites", "jump back in", "tekrar dinle", "tekrar dinleyin", "послушать снова" -> strings.lastPlayed
        "recently played", "recents", "son çalınanlar", "son dinlenenler", "недавние треки", "недавно прослушанное", "недавние" -> strings.recentlyPlayedFallback
        "forgotten favorites", "unutulan favoriler", "забытое любимое" -> strings.forgottenFavorites
        "recommended albums", "suggested albums", "suggested albums for you", "önerilen albümler", "sana özel albümler", "рекомендуемые альбомы" -> strings.recommendedAlbums
        "new releases", "new arrivals", "suggested new albums", "popular releases", "yeni çıkanlar", "новые релизы" -> strings.newReleases
        "new releases for you", "new for you", "suggested new tracks", "suggested tracks for you", "sizin için yeni çıkanlar", "senin için yeni çıkanlar", "новинки для вас" -> strings.newReleasesForYou
        "trending", "trending songs", "rising", "trendler", "в тренде" -> strings.trending
        "charts", "top charts", "listeler", "sıralamalar", "чарты", "хит-парад" -> strings.charts
        "find your mood", "ruh halini seç", "ruh halinizi seçin", "подберите настроение", "выберите настроение" -> strings.findYourMood
        "moods & genres", "moods and genres", "mood & genre", "explore by genre", "moods", "genres", "ruh halleri ve türler", "настроения и жанры" -> strings.allMoodsAndGenres
        "similar artists", "benzer sanatçılar", "похожие исполнители" -> strings.similarArtists
        "fans might also like", "hayranlar şunları da beğenebilir", "hayranların beğenebileceği diğer sanatçılar", "может понравиться" -> strings.fansMightLike
        "from your library", "kitaplığından", "из вашей медиатеки" -> strings.fromYourLibrary
        "mixed for you", "mixes for you", "custom mixes", "senin için mikslendi", "sizin için derlenenler", "sizin için miksler", "микс для вас", "миксы для вас" -> strings.mixedForYou
        "shelf_signature_mixes", "signature mixes", "öne çıkan miksler", "фирменные миксы" -> strings.shelfSignatureMixes
        "shelf_your_mixes", "your mixes", "my mixes", "daily mixes", "mikslerin", "ваши миксы" -> strings.shelfYourMixes
        "shelf_mood_mixes", "mood mixes", "ruh hali miksleri", "миксы по настроению" -> strings.shelfMoodMixes
        "music videos", "müzik videoları", "музыкальные клипы" -> strings.musicVideos
        "featured playlists for you", "suggested playlists for you", "playlists you'll love", "playlists you’ll love",
        "sana özel öne çıkan oynatma listeleri", "senin için öne çıkan çalma listeleri", "подборки для вас" -> strings.featuredPlaylistsForYou
        "from the community", "topluluktan", "от сообщества" -> strings.fromTheCommunity
        "your mix", "miksin", "senin miksin", "ваш микс" -> strings.feed.yourMix
        "mixes & stations", "mixes and stations", "miksler ve istasyonlar", "миксы и станции" -> strings.feed.mixesAndStations
        "deezer curated playlists", "curated playlists", "deezer seçkileri", "подборки deezer" -> strings.feed.deezerCurated
        "qobuz curated playlists", "qobuz seçkileri", "подборки qobuz" -> strings.feed.qobuzCurated
        "deezer stations", "deezer istasyonları", "станции deezer" -> strings.feed.deezerStations
        "mood & theme mixes", "mood and theme mixes", "ruh hali ve tema miksleri", "миксы по настроению и темам" -> strings.feed.moodAndThemeMixes
        "qobuz editorial stations", "qobuz editör istasyonları", "редакционные станции qobuz" -> strings.feed.qobuzEditorialStations
        "curated mixes", "seçilmiş miksler", "авторские миксы" -> strings.feed.curatedMixes
        "ideal discography", "ideal diskografi", "i̇deal diskografi", "идеальная дискография" -> strings.feed.idealDiscography
        "press awards", "basın ödülleri", "награды прессы" -> strings.feed.pressAwards
        "fresh playlists", "yeni çalma listeleri", "новые плейлисты" -> strings.feed.freshPlaylists
        "editors' picks", "editor's picks", "editors’ picks", "editor's selection", "editörün seçimleri", "выбор редакции" -> strings.feed.editorsPicks
        "staff picks", "editör seçimleri" -> strings.feed.staffPicks
        "essential albums", "temel albümler", "главные альбомы" -> strings.feed.essentialAlbums
        "trending playlists", "trend çalma listeleri", "плейлисты в тренде" -> strings.feed.trendingPlaylists
        "made for you", "for you", "just for you", "senin için", "sizin için", "для вас" -> strings.feed.madeForYou
        "recommended for you", "recommended", "senin için önerilenler", "sizin için önerilenler", "рекомендации для вас" -> strings.feed.recommendedForYou
        "daily discovery", "my daily discovery", "daily", "discover", "günlük keşif", "keşfet", "ежедневные открытия" -> strings.feed.dailyDiscovery
        "radio stations", "stations", "radyo istasyonları", "радиостанции" -> strings.feed.radioStations
        "top worldwide", "top global", "worldwide", "global hits", "top universal", "dünya çapında popüler", "мировой топ" -> strings.feed.topWorldwide
        "featured albums", "öne çıkan albümler", "избранные альбомы" -> strings.feed.featuredAlbums
        "genre playlists", "türlere göre çalma listeleri", "плейлисты по жанрам" -> strings.feed.genrePlaylists
        "best of per genre" -> when (strings) {
            TurkishSonataStrings -> "Türe göre en iyiler"
            RussianSonataStrings -> "Лучшее по жанрам"
            else -> trimmed
        }
        "album obsessions this year" -> when (strings) {
            TurkishSonataStrings -> "Bu yılın en çok dinlenen albümleri"
            RussianSonataStrings -> "Главные альбомы этого года"
            else -> trimmed
        }
        "deezer team's favourites", "deezer team’s favourites", "deezer team's favorites", "deezer team’s favorites" -> when (strings) {
            TurkishSonataStrings -> "Deezer ekibinin favorileri"
            RussianSonataStrings -> "Выбор команды Deezer"
            else -> trimmed
        }
        "artists who defined the year" -> when (strings) {
            TurkishSonataStrings -> "Yıla damga vuran sanatçılar"
            RussianSonataStrings -> "Исполнители года"
            else -> trimmed
        }
        "most loved album covers" -> when (strings) {
            TurkishSonataStrings -> "Çok beğenilen albüm kapakları"
            RussianSonataStrings -> "Лучшие обложки альбомов"
            else -> trimmed
        }
        "top picks for you", "senin için seçilenler", "sizin için seçilenler", "sizin için en iyi seçimler", "лучшее для вас" -> strings.topPicksForYou
        "latest release", "en son çıkan", "последний релиз" -> strings.latestRelease
        "albums & singles", "albümler ve tekliler", "albümler ve single'lar", "альбомы и синглы" -> strings.albumsAndSingles
        "covers & remixes", "covers and remixes", "cover ve remiksler", "каверы и ремиксы" -> strings.coversAndRemixes
        "live performances", "canlı performanslar", "живые выступления" -> strings.livePerformances
        "featured on", "yer aldığı diğer albümler", "участие в релизах" -> strings.featuredOn
        "your playlists", "çalma listelerin", "senin çalma listelerin", "ваши плейлисты" -> strings.yourPlaylists
        "playlists", "çalma listeleri", "плейлисты" -> strings.playlists
        "albums", "albümler", "альбомы" -> strings.albums
        "singles", "tekliler", "синглы" -> strings.singles
        "singles & eps", "tekliler ve ep'ler", "синглы и ep" -> strings.singlesAndEps
        "artists", "sanatçılar", "исполнители" -> strings.artists
        "songs", "şarkılar", "parçalar", "треки" -> strings.songs
        "videos", "videolar", "видео" -> strings.videos
        else -> when (homeChart(lower)) {
            HomeChart.SONGS -> strings.topSongs
            HomeChart.ARTISTS -> strings.feed.topArtists
            HomeChart.MOST_PLAYED_ARTISTS -> strings.feed.mostPlayedArtists
            HomeChart.POPULAR -> strings.feed.popular
            HomeChart.MOST_STREAMED -> strings.feed.mostStreamed
            HomeChart.PLAYLISTS -> strings.feed.topPlaylists
            HomeChart.ALBUMS -> strings.feed.topAlbums
            null -> trimmed
        }
    }
}

/**
 * Localizes common mood & genre labels across supported app languages (all 4 streaming providers).
 */
fun localizeMoodTitle(raw: String, strings: SonataStrings): String {
    val trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    val base = when (lower) {
        "relax", "rahatlama", "расслабление" -> strings.moodRelax
        "workout", "fitness", "antrenman", "egzersiz", "тренировка" -> strings.moodWorkout
        "energize", "energy", "enerji", "энергия" -> strings.moodEnergize
        "focus", "concentration", "odaklanma", "концентрация" -> strings.moodFocus
        "commute", "yolculuk", "в дорогу" -> strings.moodCommute
        "party", "parti", "вечеринка" -> strings.moodParty
        "sleep", "uyku", "сон" -> strings.moodSleep
        "feel good", "iyi hisset", "хорошее настроение" -> strings.moodFeelGood
        "romance", "romantizm", "романтика" -> strings.moodRomance
        "sad", "üzgün", "грусть" -> strings.moodSad
        "feeling blue", "hüzünlü", "светлая грусть" -> strings.moodFeelingBlue
        "heartbreak", "kalp kırıklığı", "разбитое сердце" -> strings.moodHeartbreak
        "chill", "dinlenme", "чилл" -> strings.moodChill
        "podcasts", "podcastler", "подкасты" -> strings.moodPodcasts
        "charts", "listeler", "чарты" -> strings.charts
        "new releases", "new", "yeni çıkanlar", "новинки" -> strings.newReleases
        "for you", "senin için", "для вас" -> strings.feed.madeForYou
        else -> null
    }
    if (base != null) return base
    if (strings == TurkishSonataStrings) {
        return when (lower) {
            "dance" -> "Dans"
            "dance & edm", "dance and edm" -> "Dans ve EDM"
            "alternative" -> "Alternatif"
            "indie & alternative", "indie and alternative" -> "Indie & Alternatif"
            "electro", "electronic" -> "Elektronik"
            "classical" -> "Klasik"
            "jazz" -> "Caz"
            "acoustic" -> "Akustik"
            "piano" -> "Piyano"
            "nature" -> "Doğa"
            "gaming" -> "Oyun dünyası"
            "anime", "animeverse", "anime universe" -> "Anime Evreni"
            "kids", "children", "family" -> "Çocuk"
            "at home", "home", "homelife" -> "Evde"
            "summer" -> "Yaz"
            "discovery", "discover" -> "Keşif"
            "essentials" -> "Eskimeyenler"
            "soul & funk", "soul and funk" -> "Soul ve Funk"
            "folk & singer-songwriter", "folk and singer-songwriter" -> "Folk ve şarkıcı-söz yazarı"
            "films/games", "film/games", "soundtracks", "movies & series", "film & tv" -> "Filmler ve Diziler"
            "animation" -> "Animasyon"
            "african music", "african" -> "Afrika müziği"
            "arabic music", "arabic" -> "Arap müziği"
            "asian music", "asian" -> "Asya müziği"
            "indian music", "indian" -> "Hint müziği"
            "latin music", "latin" -> "Latin müziği"
            "caribbean music", "caribbean" -> "Karayip müziği"
            "brazilian music", "brazilian" -> "Brezilya müziği"
            "french music", "french" -> "Fransız müziği"
            "japanese music", "japanese" -> "Japon müziği"
            "turkish music", "turkish" -> "Türkçe müzik"
            "world", "world music" -> "Dünya müziği"
            "love" -> "Aşk"
            "happy" -> "Mutlu"
            "rock", "pop", "hip-hop", "metal", "r&b", "country", "reggae", "blues", "k-pop" -> trimmed
            "lo-fi", "lofi" -> "Lo-Fi"
            else -> trimmed
        }
    }
    if (strings == RussianSonataStrings) {
        return when (lower) {
            "dance", "dans" -> "Танцевальная"
            "dance & edm", "dance and edm", "dans ve edm" -> "Танцы и EDM"
            "alternative", "alternatif" -> "Альтернатива"
            "indie & alternative", "indie and alternative" -> "Инди и альтернатива"
            "electro", "electronic", "elektronik" -> "Электроника"
            "classical", "klasik" -> "Классика"
            "jazz", "caz" -> "Джаз"
            "acoustic", "akustik" -> "Акустика"
            "piano", "piyano" -> "Фортепиано"
            "nature", "doğa" -> "Природа"
            "gaming", "oyun dünyası" -> "Игры"
            "anime", "animeverse", "anime universe", "anime evreni" -> "Аниме"
            "kids", "children", "family", "çocuk" -> "Детям"
            "at home", "home", "homelife", "evde" -> "Дома"
            "summer", "yaz" -> "Лето"
            "discovery", "discover", "keşif" -> "Открытия"
            "essentials", "eskimeyenler" -> "Классика жанра"
            "soul & funk", "soul and funk", "soul ve funk" -> "Соул и фанк"
            "folk & singer-songwriter", "folk and singer-songwriter", "folk ve şarkıcı-söz yazarı" -> "Фолк и авторская песня"
            "films/games", "film/games", "soundtracks", "movies & series", "film & tv", "filmler ve diziler" -> "Фильмы и игры"
            "animation", "animasyon" -> "Анимация"
            "african music", "african", "afrika müziği" -> "Африканская музыка"
            "arabic music", "arabic", "arap müziği" -> "Арабская музыка"
            "asian music", "asian", "asya müziği" -> "Азиатская музыка"
            "indian music", "indian", "hint müziği" -> "Индийская музыка"
            "latin music", "latin", "latin müziği" -> "Латино"
            "caribbean music", "caribbean", "karayip müziği" -> "Карибская музыка"
            "brazilian music", "brazilian", "brezilya müziği" -> "Бразильская музыка"
            "french music", "french", "fransız müziği" -> "Французская музыка"
            "japanese music", "japanese", "japon müziği" -> "Японская музыка"
            "turkish music", "turkish", "türkçe müzik" -> "Турецкая музыка"
            "world", "world music", "dünya müziği" -> "Музыка мира"
            "love", "aşk" -> "Любовь"
            "happy", "mutlu" -> "Радость"
            "rock" -> "Рок"
            "pop" -> "Поп"
            "hip-hop", "hip hop", "rap" -> "Хип-хоп"
            "metal" -> "Метал"
            "country" -> "Кантри"
            "reggae" -> "Регги"
            "blues" -> "Блюз"
            "lo-fi", "lofi" -> "Lo-Fi"
            else -> trimmed
        }
    }
    return trimmed
}

/**
 * Resolves active [SonataStrings] from [appLanguage] and the current device [systemLocale].
 */
fun resolveSonataStrings(
    appLanguage: AppLanguage,
    systemLocale: Locale = Locale.getDefault(),
): SonataStrings = when (appLanguage) {
    AppLanguage.ENGLISH -> EnglishSonataStrings
    AppLanguage.TURKISH -> TurkishSonataStrings
    AppLanguage.RUSSIAN -> RussianSonataStrings
    AppLanguage.SYSTEM -> {
        when (systemLocale.language.lowercase(Locale.ROOT)) {
            "tr" -> TurkishSonataStrings
            "ru" -> RussianSonataStrings
            else -> EnglishSonataStrings
        }
    }
}

@Volatile
private var cachedAppLanguage: AppLanguage? = null

/**
 * Updates the in-memory [AppLanguage] cache so [resolveAppSonataStrings] avoids main-thread
 * SharedPreferences disk reads after initial load.
 */
fun updateCachedAppLanguage(appLanguage: AppLanguage) {
    cachedAppLanguage = appLanguage
}

/**
 * Resolves the active [SonataStrings] from the cached [AppLanguage] (falling back to
 * persisted `sonata_preferences` once on cold start) and the current device locale.
 */
fun resolveAppSonataStrings(context: Context): SonataStrings {
    val cached = cachedAppLanguage
    if (cached != null) {
        return resolveSonataStrings(cached)
    }
    val rawLang = runCatching {
        context.applicationContext
            .getSharedPreferences("sonata_preferences", Context.MODE_PRIVATE)
            .getString("app_language", null)
    }.getOrNull()
    val appLanguage = rawLang
        ?.let { name -> AppLanguage.entries.firstOrNull { it.name == name } }
        ?: AppLanguage.SYSTEM
    cachedAppLanguage = appLanguage
    return resolveSonataStrings(appLanguage)
}

/**
 * Shared active [SonataStrings] resolver for background components without direct Compose access.
 */
object SonataStringsResolver {
    @Volatile
    private var provider: (() -> SonataStrings)? = null

    fun registerProvider(stringsProvider: () -> SonataStrings) {
        provider = stringsProvider
    }

    fun clearProvider() {
        provider = null
    }

    fun current(): SonataStrings =
        provider?.invoke() ?: resolveSonataStrings(AppLanguage.SYSTEM)
}

val LocalSonataStrings = staticCompositionLocalOf { EnglishSonataStrings }
