package dev.sonata.android.ui.i18n

import dev.sonata.android.data.AppLanguage
import java.util.Locale

/**
 * Localized UI strings for Sources, Modules, Personal Only Mode, Local Music,
 * Self-Hosted Servers (Jellyfin, Subsonic, SMB, WebDAV), Server Health/Speed Test,
 * Personal Playlists, and optional YouTube Music playback attribution.
 */
data class SourcesStrings(
    val sourcesTitle: String,
    val sourcesSubtitle: String,
    val modulesTitle: String,
    val modulesSubtitle: String,
    val jioSaavnModuleTitle: String,
    val jioSaavnModuleDescription: String,
    val jioSaavnPausedByPersonalMode: String,
    val personalOnlyModeTitle: String,
    val personalOnlyModeDescription: String,
    val personalOnlyModeBadge: String,
    val localMusicTitle: String,
    val localMusicDescription: String,
    val localMusicPermissionTitle: String,
    val localMusicPermissionSubtitle: String,
    val grantPermission: String,
    val rescanLocalMusic: String,
    val localTracksTab: String,
    val localAlbumsTab: String,
    val localFoldersTab: String,
    val localTracksCount: (Int) -> String,
    val emptyLocalMusic: String,
    val selfHostedServersTitle: String,
    val selfHostedServersDescription: String,
    val protocolJellyfin: String,
    val protocolSubsonic: String,
    val protocolSmb: String,
    val protocolWebDav: String,
    val smbShareLabel: String,
    val smbDomainLabel: String,
    val statusAlive: String,
    val statusOnline: String,
    val statusOffline: String,
    val statusChecking: String,
    val checkHealth: String,
    val speedTest: String,
    val runningSpeedTest: String,
    val latencyMs: (Long) -> String,
    val throughputMbps: (Double) -> String,
    val speedTestResult: (Long, Double?) -> String,
    val personalPlaylistsTitle: String,
    val addPersonalPlaylist: String,
    val removePersonalPlaylist: String,
    val addToPersonalPlaylist: String,
    val removeFromPersonalPlaylist: String,
    val personalPlaylistCreated: (String) -> String,
    val personalPlaylistRemoved: (String) -> String,
    val tabAll: String,
    val tabYouTube: String,
    val tabLocal: String,
    val tabJellyfin: String,
    val tabSubsonic: String,
    val tabSmb: String,
    val tabWebDav: String,
    val attributePersonalToYtmTitle: String,
    val attributePersonalToYtmDescription: String,
    val viewLocalTracks: String = "View Local Tracks",
    val hideLocalTracks: String = "Hide Local Tracks",
    val excludeNonMusicTitle: String = "Exclude Voice Notes & Short Audio",
    val excludeNonMusicDescription: String = "Skip WhatsApp/Telegram audio, call/voice recordings, ringtones, and clips under 30s",
    val musicFoldersTitle: String = "Music Folders",
    val allMusicFolders: String = "All Music Folders",
    val selectedFoldersCount: (Int) -> String = { count -> if (count == 1) "1 folder selected" else "$count folders selected" },
    val addFolder: String = "Add Folder",
    val scanAllFolders: String = "Scan All",
    val noFoldersDiscovered: String = "No music folders discovered yet. Tap Add Folder to pick one.",
    val rescanningSource: String = "Rescanning...",
    val rescanSummary: (Int, Int) -> String = { tracks, albums ->
        val t = if (tracks == 1) "1 track" else "$tracks tracks"
        val a = if (albums == 1) "1 album" else "$albums albums"
        "$t · $a"
    },
)

val EnglishSourcesStrings = SourcesStrings(
    sourcesTitle = "Sources",
    sourcesSubtitle = "Manage streaming modules, local music, and self-hosted servers",
    modulesTitle = "Modules",
    modulesSubtitle = "Optional streaming audio and metadata providers",
    jioSaavnModuleTitle = "JioSaavn",
    jioSaavnModuleDescription = "Stream and upgrade tracks using the JioSaavn catalog when online streaming is active",
    jioSaavnPausedByPersonalMode = "Paused while Personal Only Mode is enabled (preference preserved)",
    personalOnlyModeTitle = "Personal Only Mode",
    personalOnlyModeDescription = "Play only local device audio and your self-hosted servers. Your YouTube Music session, JioSaavn module toggle, and audio settings stay preserved when switching back.",
    personalOnlyModeBadge = "Personal Only",
    localMusicTitle = "Local Music",
    localMusicDescription = "Scan audio files stored on this device",
    localMusicPermissionTitle = "Audio Permission Required",
    localMusicPermissionSubtitle = "Grant audio access to scan local tracks, albums, and folders",
    grantPermission = "Grant Access",
    rescanLocalMusic = "Rescan",
    localTracksTab = "Tracks",
    localAlbumsTab = "Albums",
    localFoldersTab = "Folders",
    localTracksCount = { count -> if (count == 1) "1 track" else "$count tracks" },
    emptyLocalMusic = "No local audio files found on this device",
    selfHostedServersTitle = "Self-Hosted Servers",
    selfHostedServersDescription = "Connect Jellyfin, Subsonic, SMB, and WebDAV music libraries",
    protocolJellyfin = "Jellyfin",
    protocolSubsonic = "Subsonic",
    protocolSmb = "SMB",
    protocolWebDav = "WebDAV",
    smbShareLabel = "SMB Share",
    smbDomainLabel = "Domain / Workgroup (optional)",
    statusAlive = "Alive",
    statusOnline = "Online",
    statusOffline = "Offline",
    statusChecking = "Checking...",
    checkHealth = "Check Status",
    speedTest = "Speed Test",
    runningSpeedTest = "Testing Speed...",
    latencyMs = { ms -> "$ms ms" },
    throughputMbps = { mbps -> String.format(Locale.US, "%.1f Mbps", mbps) },
    speedTestResult = { ms, mbps ->
        if (mbps != null) {
            String.format(Locale.US, "%d ms · %.1f Mbps", ms, mbps)
        } else {
            "$ms ms"
        }
    },
    personalPlaylistsTitle = "Personal Playlists",
    addPersonalPlaylist = "Add Personal Playlist",
    removePersonalPlaylist = "Remove Personal Playlist",
    addToPersonalPlaylist = "Add to Personal Playlist",
    removeFromPersonalPlaylist = "Remove from Personal Playlist",
    personalPlaylistCreated = { name -> "Created personal playlist \"$name\"" },
    personalPlaylistRemoved = { name -> "Removed personal playlist \"$name\"" },
    tabAll = "All",
    tabYouTube = "YouTube",
    tabLocal = "Local",
    tabJellyfin = "Jellyfin",
    tabSubsonic = "Subsonic",
    tabSmb = "SMB",
    tabWebDav = "WebDAV",
    attributePersonalToYtmTitle = "Report Personal Plays to YouTube Music",
    attributePersonalToYtmDescription = "Match local and server tracks against YouTube Music to update your listening history when signed in",
    viewLocalTracks = "View Local Tracks",
    hideLocalTracks = "Hide Local Tracks",
    excludeNonMusicTitle = "Exclude Voice Notes & Short Audio",
    excludeNonMusicDescription = "Skip WhatsApp/Telegram audio, call/voice recordings, ringtones, and clips under 30s",
    musicFoldersTitle = "Music Folders",
    allMusicFolders = "All Music Folders",
    selectedFoldersCount = { count -> if (count == 1) "1 folder selected" else "$count folders selected" },
    addFolder = "Add Folder",
    scanAllFolders = "Scan All",
    noFoldersDiscovered = "No music folders discovered yet. Tap Add Folder to pick one.",
    rescanningSource = "Rescanning...",
    rescanSummary = { tracks, albums ->
        val t = if (tracks == 1) "1 track" else "$tracks tracks"
        val a = if (albums == 1) "1 album" else "$albums albums"
        "$t · $a"
    },
)

val TurkishSourcesStrings = SourcesStrings(
    sourcesTitle = "Kaynaklar",
    sourcesSubtitle = "Akış modüllerini, yerel müziği ve kişisel sunucuları yönet",
    modulesTitle = "Modüller",
    modulesSubtitle = "İsteğe bağlı ses ve meta veri sağlayıcıları",
    jioSaavnModuleTitle = "JioSaavn",
    jioSaavnModuleDescription = "Çevrimiçi akış etkinken parçaları JioSaavn kataloğuyla çal ve ses kalitesini yükselt",
    jioSaavnPausedByPersonalMode = "Yalnızca Kişisel Mod etkinken duraklatıldı (tercih korunur)",
    personalOnlyModeTitle = "Yalnızca Kişisel Mod",
    personalOnlyModeDescription = "Yalnızca cihazdaki yerel dosyaları ve kişisel sunucularını kullan. Geri döndüğünde YouTube Music oturumun, JioSaavn modülü ve ses ayarların korunur.",
    personalOnlyModeBadge = "Yalnızca Kişisel",
    localMusicTitle = "Yerel Müzik",
    localMusicDescription = "Bu cihazda depolanan ses dosyalarını tara",
    localMusicPermissionTitle = "Ses Erişim İzni Gerekli",
    localMusicPermissionSubtitle = "Yerel parçaları, albümleri ve klasörleri taramak için ses izni ver",
    grantPermission = "İzin Ver",
    rescanLocalMusic = "Yeniden Tara",
    localTracksTab = "Parçalar",
    localAlbumsTab = "Albümler",
    localFoldersTab = "Klasörler",
    localTracksCount = { count -> "$count parça" },
    emptyLocalMusic = "Bu cihazda yerel ses dosyası bulunamadı",
    selfHostedServersTitle = "Kişisel Sunucular",
    selfHostedServersDescription = "Jellyfin, Subsonic, SMB ve WebDAV müzik kitaplıklarını bağla",
    protocolJellyfin = "Jellyfin",
    protocolSubsonic = "Subsonic",
    protocolSmb = "SMB",
    protocolWebDav = "WebDAV",
    smbShareLabel = "SMB Paylaşımı",
    smbDomainLabel = "Etki Alanı / Çalışma Grubu (isteğe bağlı)",
    statusAlive = "Canlı",
    statusOnline = "Çevrimiçi",
    statusOffline = "Çevrimdışı",
    statusChecking = "Kontrol ediliyor...",
    checkHealth = "Durumu Kontrol Et",
    speedTest = "Hız Testi",
    runningSpeedTest = "Hız Test Ediliyor...",
    latencyMs = { ms -> "$ms ms" },
    throughputMbps = { mbps -> String.format(Locale.US, "%.1f Mbps", mbps) },
    speedTestResult = { ms, mbps ->
        if (mbps != null) {
            String.format(Locale.US, "%d ms · %.1f Mbps", ms, mbps)
        } else {
            "$ms ms"
        }
    },
    personalPlaylistsTitle = "Kişisel Listeler",
    addPersonalPlaylist = "Kişisel Liste Ekle",
    removePersonalPlaylist = "Kişisel Listeyi Kaldır",
    addToPersonalPlaylist = "Kişisel Listeye Ekle",
    removeFromPersonalPlaylist = "Kişisel Listeden Çıkar",
    personalPlaylistCreated = { name -> "\"$name\" kişisel listesi oluşturuldu" },
    personalPlaylistRemoved = { name -> "\"$name\" kişisel listesi kaldırıldı" },
    tabAll = "Tümü",
    tabYouTube = "YouTube",
    tabLocal = "Yerel",
    tabJellyfin = "Jellyfin",
    tabSubsonic = "Subsonic",
    tabSmb = "SMB",
    tabWebDav = "WebDAV",
    attributePersonalToYtmTitle = "Kişisel Çalmaları YouTube Music Geçmişine İşle",
    attributePersonalToYtmDescription = "Oturum açıkken yerel ve sunucu parçalarını YouTube Music ile eşleştirerek dinleme geçmişine ekle",
    viewLocalTracks = "Yerel Parçaları Görüntüle",
    hideLocalTracks = "Yerel Parçaları Gizle",
    excludeNonMusicTitle = "Ses Kayıtlarını ve Kısa Sesleri Dışla",
    excludeNonMusicDescription = "WhatsApp/Telegram seslerini, arama kayıtlarını, zil seslerini ve 30 sn altı klipleri atla",
    musicFoldersTitle = "Müzik Klasörleri",
    allMusicFolders = "Tüm Müzik Klasörleri",
    selectedFoldersCount = { count -> "$count klasör seçili" },
    addFolder = "Klasör Ekle",
    scanAllFolders = "Tümünü Tara",
    noFoldersDiscovered = "Henüz müzik klasörü bulunamadı. Seçmek için Klasör Ekle'ye dokun.",
    rescanningSource = "Taranıyor...",
    rescanSummary = { tracks, albums -> "$tracks parça · $albums albüm" },
)

val RussianSourcesStrings = SourcesStrings(
    sourcesTitle = "Источники",
    sourcesSubtitle = "Управление модулями стриминга, локальной музыкой и своими серверами",
    modulesTitle = "Модули",
    modulesSubtitle = "Дополнительные источники аудио и метаданных",
    jioSaavnModuleTitle = "JioSaavn",
    jioSaavnModuleDescription = "Воспроизведение и повышение качества через каталог JioSaavn при включённом онлайн-режиме",
    jioSaavnPausedByPersonalMode = "Приостановлено в режиме «Только личное» (настройка сохранена)",
    personalOnlyModeTitle = "Только личная музыка",
    personalOnlyModeDescription = "Воспроизводить только локальные файлы и свои серверы. Сеанс YouTube Music, модуль JioSaavn и настройки звука сохраняются при возврате.",
    personalOnlyModeBadge = "Только личное",
    localMusicTitle = "Локальная музыка",
    localMusicDescription = "Сканировать аудиофайлы на этом устройстве",
    localMusicPermissionTitle = "Требуется доступ к аудио",
    localMusicPermissionSubtitle = "Предоставьте доступ для поиска локальных треков, альбомов и папок",
    grantPermission = "Разрешить",
    rescanLocalMusic = "Пересканировать",
    localTracksTab = "Треки",
    localAlbumsTab = "Альбомы",
    localFoldersTab = "Папки",
    localTracksCount = { count ->
        val mod100 = kotlin.math.abs(count) % 100
        val mod10 = kotlin.math.abs(count) % 10
        val word = when {
            mod100 in 11..14 -> "треков"
            mod10 == 1 -> "трек"
            mod10 in 2..4 -> "трека"
            else -> "треков"
        }
        "$count $word"
    },
    emptyLocalMusic = "На этом устройстве не найдено локальных аудиофайлов",
    selfHostedServersTitle = "Свои серверы",
    selfHostedServersDescription = "Подключайте библиотеки Jellyfin, Subsonic, SMB и WebDAV",
    protocolJellyfin = "Jellyfin",
    protocolSubsonic = "Subsonic",
    protocolSmb = "SMB",
    protocolWebDav = "WebDAV",
    smbShareLabel = "Сетевая папка SMB",
    smbDomainLabel = "Домен / рабочая группа (необязательно)",
    statusAlive = "Доступен",
    statusOnline = "В сети",
    statusOffline = "Не в сети",
    statusChecking = "Проверка...",
    checkHealth = "Проверить статус",
    speedTest = "Тест скорости",
    runningSpeedTest = "Измерение скорости...",
    latencyMs = { ms -> "$ms мс" },
    throughputMbps = { mbps -> String.format(Locale.US, "%.1f Мбит/с", mbps) },
    speedTestResult = { ms, mbps ->
        if (mbps != null) {
            String.format(Locale.US, "%d мс · %.1f Мбит/с", ms, mbps)
        } else {
            "$ms мс"
        }
    },
    personalPlaylistsTitle = "Личные плейлисты",
    addPersonalPlaylist = "Добавить личный плейлист",
    removePersonalPlaylist = "Удалить личный плейлист",
    addToPersonalPlaylist = "Добавить в личный плейлист",
    removeFromPersonalPlaylist = "Удалить из личного плейлиста",
    personalPlaylistCreated = { name -> "Создан личный плейлист «$name»" },
    personalPlaylistRemoved = { name -> "Удалён личный плейлист «$name»" },
    tabAll = "Все",
    tabYouTube = "YouTube",
    tabLocal = "Локальные",
    tabJellyfin = "Jellyfin",
    tabSubsonic = "Subsonic",
    tabSmb = "SMB",
    tabWebDav = "WebDAV",
    attributePersonalToYtmTitle = "Отмечать личные прослушивания в YouTube Music",
    attributePersonalToYtmDescription = "Сопоставлять локальные и серверные треки с YouTube Music для истории при входе в аккаунт",
    viewLocalTracks = "Показать локальные треки",
    hideLocalTracks = "Скрыть локальные треки",
    excludeNonMusicTitle = "Исключать голосовые и короткие записи",
    excludeNonMusicDescription = "Пропускать аудио WhatsApp/Telegram, записи звонков, рингтоны и клипы короче 30 сек",
    musicFoldersTitle = "Папки с музыкой",
    allMusicFolders = "Все папки с музыкой",
    selectedFoldersCount = { count -> "Выбрано папок: $count" },
    addFolder = "Добавить папку",
    scanAllFolders = "Сканировать все",
    noFoldersDiscovered = "Папки с музыкой ещё не найдены. Нажмите «Добавить папку».",
    rescanningSource = "Сканирование...",
    rescanSummary = { tracks, albums ->
        val tWord = when {
            kotlin.math.abs(tracks) % 100 in 11..14 -> "треков"
            kotlin.math.abs(tracks) % 10 == 1 -> "трек"
            kotlin.math.abs(tracks) % 10 in 2..4 -> "трека"
            else -> "треков"
        }
        val aWord = when {
            kotlin.math.abs(albums) % 100 in 11..14 -> "альбомов"
            kotlin.math.abs(albums) % 10 == 1 -> "альбом"
            kotlin.math.abs(albums) % 10 in 2..4 -> "альбома"
            else -> "альбомов"
        }
        "$tracks $tWord · $albums $aWord"
    },
)

/**
 * Resolves [SourcesStrings] for [lang], using [systemLocale] when [lang] is [AppLanguage.SYSTEM].
 */
fun sourcesStrings(
    lang: AppLanguage,
    systemLocale: Locale = Locale.getDefault(),
): SourcesStrings = when (lang) {
    AppLanguage.ENGLISH -> EnglishSourcesStrings
    AppLanguage.TURKISH -> TurkishSourcesStrings
    AppLanguage.RUSSIAN -> RussianSourcesStrings
    AppLanguage.SYSTEM -> when (systemLocale.language.lowercase(Locale.ROOT)) {
        "tr" -> TurkishSourcesStrings
        "ru" -> RussianSourcesStrings
        else -> EnglishSourcesStrings
    }
}
