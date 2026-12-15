package dev.sonata.android.ui.i18n

import dev.sonata.android.connect.ConnectError
import dev.sonata.android.data.AppLanguage
import java.util.Locale

/**
 * Localized UI strings for Sonata Connect, Gapless Playback, Crossfade (0–12s),
 * Last.fm / ListenBrainz scrobbling, On-Device Listening Stats, and Android Auto nodes.
 */
data class EcosystemStrings(
    // Gapless & Crossfade
    val gaplessPlaybackTitle: String,
    val gaplessPlaybackDescription: String,
    val crossfadeTitle: String,
    val crossfadeDescription: String,
    val crossfadeOff: String,
    val crossfadeSecondsValue: (Int) -> String,
    val crossfadeVideoBypassHint: String,

    // Sonata Connect
    val connectTitle: String,
    val connectSubtitle: String,
    val connectEnableTitle: String,
    val connectDeviceNameLabel: String,
    val connectDiscoverTitle: String,
    val connectScanning: String,
    val connectNoDevices: String,
    val connectPairButton: String,
    val connectPairPinTitle: String,
    val connectPairPinHint: String,
    val connectPairedBadge: String,
    val connectConnectedTo: (String) -> String,
    val connectTransferPlayback: String,
    val connectDisconnect: String,
    val connectPairFailed: String,
    val connectDevicesTitle: String,
    val connectThisPhone: String,
    val connectThisPhoneSubtitle: String,
    val connectActiveBadge: String,
    val connectTrustedBadge: String,
    val connectTrustedDevicesTitle: String,
    val connectPlayingOn: (String) -> String,
    val connectWaitingApprovalTitle: String,
    val connectWaitingApprovalBody: (String) -> String,
    val connectUsePinFallback: String,
    val connectRemoteVolume: String,
    val connectOfflineLabel: String,
    val connectSelectDeviceHint: String,
    val connectErrorInvalidPin: String,
    val connectErrorPairingRejected: String,
    val connectErrorPairingTimeout: String,
    val connectErrorPairingFailed: String,
    val connectErrorConnectionFailed: String,
    val connectErrorTrustRevoked: String,
    val connectErrorNoActiveDevice: String,
    val connectErrorNotPaired: String,
    val connectErrorQueueEmpty: String,
    val connectErrorCommandFailed: String,

    // Scrobbling (Last.fm & ListenBrainz)
    val scrobblingTitle: String,
    val scrobblingSubtitle: String,
    val lastFmTitle: String,
    val lastFmDescription: String,
    val listenBrainzTitle: String,
    val listenBrainzDescription: String,
    val listenBrainzTokenHint: String,
    val scrobbleThresholdHint: String,
    val scrobbleStatusConnected: (String) -> String,
    val scrobbleStatusNotSignedIn: String,
    val scrobbleUsernameLabel: String,
    val scrobbleApiKeyLabel: String,
    val scrobbleApiSecretLabel: String,
    val scrobbleSessionKeyLabel: String,

    // Listening Stats
    val listeningStatsTitle: String,
    val listeningStatsSubtitle: String,
    val statsWindowWeek: String,
    val statsWindowMonth: String,
    val statsWindowYear: String,
    val statsWindowAllTime: String,
    val statsTotalPlays: String,
    val statsTotalMinutes: String,
    val statsUniqueTracks: String,
    val statsUniqueArtists: String,
    val statsStreakDays: (Int) -> String,
    val statsTopArtists: String,
    val statsTopTracks: String,
    val statsTopAlbums: String,
    val statsSourceBreakdown: String,
    val statsSourceLocal: String,
    val statsSourceExtension: String,
    val statsPrivacyNote: String,
    val statsEmptyTitle: String,
    val statsEmptyBody: String,
    val statsPlaysShort: String,
    val statsDurationMinutes: (ULong) -> String,

    // Android Auto Browse Tree
    val autoRootTitle: String,
    val autoLikedMusic: String,
    val autoPlaylists: String,
    val autoPersonalPlaylists: String,
    val autoDownloads: String,
    val autoLocalMusic: String,
    val autoRecentlyPlayed: String,
    val autoEmptyNode: String,
)

val EnglishEcosystemStrings = EcosystemStrings(
    gaplessPlaybackTitle = "Gapless Playback",
    gaplessPlaybackDescription = "Eliminate silence between consecutive tracks in your queue",
    crossfadeTitle = "Crossfade",
    crossfadeDescription = "Smoothly blend the end of one track into the next (0–12s)",
    crossfadeOff = "Off",
    crossfadeSecondsValue = { sec -> if (sec <= 0) "Off" else "${sec}s" },
    crossfadeVideoBypassHint = "Crossfade is automatically bypassed during Music Video and consecutive same-album playback",

    connectTitle = "Sonata Connect",
    connectSubtitle = "Discover and control Sonata desktop or terminal players over LAN",
    connectEnableTitle = "Enable Sonata Connect",
    connectDeviceNameLabel = "Device Name",
    connectDiscoverTitle = "Available Devices",
    connectScanning = "Listening on local network...",
    connectNoDevices = "No Sonata devices found on this Wi-Fi network",
    connectPairButton = "Pair",
    connectPairPinTitle = "Enter 6-digit PIN",
    connectPairPinHint = "Enter the 6-digit PIN shown on the target player",
    connectPairedBadge = "Paired",
    connectConnectedTo = { name -> "Connected to $name" },
    connectTransferPlayback = "Transfer Queue",
    connectDisconnect = "Disconnect",
    connectPairFailed = "Pairing failed — verify PIN and network connection",
    connectDevicesTitle = "Devices",
    connectThisPhone = "This Phone",
    connectThisPhoneSubtitle = "Play audio on this device",
    connectActiveBadge = "Active",
    connectTrustedBadge = "Trusted",
    connectTrustedDevicesTitle = "Trusted Devices",
    connectPlayingOn = { name -> "Playing on $name" },
    connectWaitingApprovalTitle = "Waiting for Approval",
    connectWaitingApprovalBody = { name -> "Waiting for approval on $name..." },
    connectUsePinFallback = "Pair with 6-digit PIN instead",
    connectRemoteVolume = "Remote Volume",
    connectOfflineLabel = "Offline",
    connectSelectDeviceHint = "Tap to play on this device",
    connectErrorInvalidPin = "Invalid 6-digit PIN",
    connectErrorPairingRejected = "Pairing request was rejected",
    connectErrorPairingTimeout = "Approval request timed out",
    connectErrorPairingFailed = "Pairing failed — check your network connection",
    connectErrorConnectionFailed = "Could not connect to device",
    connectErrorTrustRevoked = "Device trust was revoked — pair again to reconnect",
    connectErrorNoActiveDevice = "No active Connect device",
    connectErrorNotPaired = "Device is not paired",
    connectErrorQueueEmpty = "Queue is empty",
    connectErrorCommandFailed = "Remote command failed",

    scrobblingTitle = "Scrobbling",
    scrobblingSubtitle = "Track your listening history on Last.fm and ListenBrainz",
    lastFmTitle = "Last.fm",
    lastFmDescription = "Submit now-playing updates and scrobbles to your Last.fm profile",
    listenBrainzTitle = "ListenBrainz",
    listenBrainzDescription = "Submit listens to ListenBrainz using your user token",
    listenBrainzTokenHint = "Paste your ListenBrainz user token",
    scrobbleThresholdHint = "Tracks scrobble after 40 seconds or 50% playback",
    scrobbleStatusConnected = { user -> "Signed in as $user" },
    scrobbleStatusNotSignedIn = "Not connected",
    scrobbleUsernameLabel = "Username",
    scrobbleApiKeyLabel = "API Key",
    scrobbleApiSecretLabel = "API Secret",
    scrobbleSessionKeyLabel = "Session Key",

    listeningStatsTitle = "Listening Stats",
    listeningStatsSubtitle = "On-device playback insights stored privately on your device",
    statsWindowWeek = "Week",
    statsWindowMonth = "Month",
    statsWindowYear = "Year",
    statsWindowAllTime = "All Time",
    statsTotalPlays = "Total Plays",
    statsTotalMinutes = "Minutes Listened",
    statsUniqueTracks = "Unique Tracks",
    statsUniqueArtists = "Unique Artists",
    statsStreakDays = { days -> if (days == 1) "1 day streak" else "$days day streak" },
    statsTopArtists = "Top Artists",
    statsTopTracks = "Top Tracks",
    statsTopAlbums = "Top Albums",
    statsSourceBreakdown = "Sources",
    statsSourceLocal = "Local",
    statsSourceExtension = "Extension",
    statsPrivacyNote = "Stored locally in an offline database — zero analytics or external tracking",
    statsEmptyTitle = "No listening activity yet",
    statsEmptyBody = "Play songs to build your private on-device listening insights",
    statsPlaysShort = "plays",
    statsDurationMinutes = { totalMinutes ->
        if (totalMinutes >= 60uL) {
            val h = totalMinutes / 60uL
            val m = totalMinutes % 60uL
            if (m > 0uL) "${h}h ${m}m" else "${h}h"
        } else {
            "${totalMinutes}m"
        }
    },

    autoRootTitle = "Sonata",
    autoLikedMusic = "Liked Music",
    autoPlaylists = "Playlists",
    autoPersonalPlaylists = "Personal Playlists",
    autoDownloads = "Downloads",
    autoLocalMusic = "Local Music",
    autoRecentlyPlayed = "Recently Played",
    autoEmptyNode = "Nothing here yet",
)

val TurkishEcosystemStrings = EcosystemStrings(
    gaplessPlaybackTitle = "Aralıksız Çalma (Gapless)",
    gaplessPlaybackDescription = "Sıradaki parçalar arasındaki boşluğu kaldır",
    crossfadeTitle = "Geçiş (Crossfade)",
    crossfadeDescription = "Parça sonunu bir sonrakiyle yumuşakça birleştir (0–12 sn)",
    crossfadeOff = "Kapalı",
    crossfadeSecondsValue = { sec -> if (sec <= 0) "Kapalı" else "${sec} sn" },
    crossfadeVideoBypassHint = "Müzik Videosu ve aynı albümün ardışık parçalarında crossfade otomatik olarak atlanır",

    connectTitle = "Sonata Connect",
    connectSubtitle = "Yerel ağdaki Sonata masaüstü ve terminal oynatıcılarını keşfet ve yönet",
    connectEnableTitle = "Sonata Connect'i Etkinleştir",
    connectDeviceNameLabel = "Cihaz Adı",
    connectDiscoverTitle = "Bulunan Cihazlar",
    connectScanning = "Yerel ağ taranıyor...",
    connectNoDevices = "Bu Wi-Fi ağında Sonata cihazı bulunamadı",
    connectPairButton = "Eşleştir",
    connectPairPinTitle = "6 Haneli PIN Girin",
    connectPairPinHint = "Hedef oynatıcıda görünen 6 haneli PIN kodunu girin",
    connectPairedBadge = "Eşleşti",
    connectConnectedTo = { name -> "$name cihazına bağlandı" },
    connectTransferPlayback = "Sırayı Aktar",
    connectDisconnect = "Bağlantıyı Kes",
    connectPairFailed = "Eşleştirme başarısız — PIN kodunu ve ağ bağlantısını kontrol edin",
    connectDevicesTitle = "Cihazlar",
    connectThisPhone = "Bu Telefon",
    connectThisPhoneSubtitle = "Sesi bu cihazda çal",
    connectActiveBadge = "Aktif",
    connectTrustedBadge = "Güvenilir",
    connectTrustedDevicesTitle = "Güvenilir Cihazlar",
    connectPlayingOn = { name -> "$name üzerinde çalınıyor" },
    connectWaitingApprovalTitle = "Onay Bekleniyor",
    connectWaitingApprovalBody = { name -> "$name üzerinde onay bekleniyor..." },
    connectUsePinFallback = "Bunun yerine 6 haneli PIN ile eşleştir",
    connectRemoteVolume = "Uzak Ses Düzeyi",
    connectOfflineLabel = "Çevrimdışı",
    connectSelectDeviceHint = "Bu cihazda çalmak için dokunun",
    connectErrorInvalidPin = "Geçersiz 6 haneli PIN",
    connectErrorPairingRejected = "Eşleştirme isteği reddedildi",
    connectErrorPairingTimeout = "Onay isteği zaman aşımına uğradı",
    connectErrorPairingFailed = "Eşleştirme başarısız — ağ bağlantınızı kontrol edin",
    connectErrorConnectionFailed = "Cihaza bağlanılamadı",
    connectErrorTrustRevoked = "Cihaz güveni kaldırıldı — yeniden bağlanmak için tekrar eşleştirin",
    connectErrorNoActiveDevice = "Aktif Connect cihazı yok",
    connectErrorNotPaired = "Cihaz eşleştirilmemiş",
    connectErrorQueueEmpty = "Çalma sırası boş",
    connectErrorCommandFailed = "Uzak komut başarısız oldu",

    scrobblingTitle = "Skroplama (Scrobbling)",
    scrobblingSubtitle = "Dinleme geçmişini Last.fm ve ListenBrainz ile eşitle",
    lastFmTitle = "Last.fm",
    lastFmDescription = "Şu an çalan parçaları ve skropları Last.fm profiline gönder",
    listenBrainzTitle = "ListenBrainz",
    listenBrainzDescription = "Kullanıcı anahtarınla ListenBrainz'e dinleme kaydı gönder",
    listenBrainzTokenHint = "ListenBrainz kullanıcı anahtarını yapıştır",
    scrobbleThresholdHint = "Parçalar 40 saniye veya %50 oynatma sonrasında kaydedilir",
    scrobbleStatusConnected = { user -> "$user olarak bağlı" },
    scrobbleStatusNotSignedIn = "Bağlı değil",
    scrobbleUsernameLabel = "Kullanıcı Adı",
    scrobbleApiKeyLabel = "API Anahtarı",
    scrobbleApiSecretLabel = "API Gizli Anahtarı",
    scrobbleSessionKeyLabel = "Oturum Anahtarı",

    listeningStatsTitle = "Dinleme İstatistikleri",
    listeningStatsSubtitle = "Yalnızca cihazında saklanan yerel dinleme özeti",
    statsWindowWeek = "Hafta",
    statsWindowMonth = "Ay",
    statsWindowYear = "Yıl",
    statsWindowAllTime = "Tüm Zamanlar",
    statsTotalPlays = "Toplam Çalma",
    statsTotalMinutes = "Dinlenen Dakika",
    statsUniqueTracks = "Farklı Parça",
    statsUniqueArtists = "Farklı Sanatçı",
    statsStreakDays = { days -> "$days günlük seri" },
    statsTopArtists = "En Çok Dinlenen Sanatçılar",
    statsTopTracks = "En Çok Dinlenen Parçalar",
    statsTopAlbums = "En Çok Dinlenen Albümler",
    statsSourceBreakdown = "Kaynak Dağılımı",
    statsSourceLocal = "Yerel",
    statsSourceExtension = "Eklenti",
    statsPrivacyNote = "Tamamen çevrimdışı yerel veritabanında tutulur — dış izleyici yoktur",
    statsEmptyTitle = "Henüz dinleme verisi yok",
    statsEmptyBody = "Dinleme istatistiklerini oluşturmak için şarkı çalmaya başla",
    statsPlaysShort = "çalma",
    statsDurationMinutes = { totalMinutes ->
        if (totalMinutes >= 60uL) {
            val h = totalMinutes / 60uL
            val m = totalMinutes % 60uL
            if (m > 0uL) "$h sa $m dk" else "$h sa"
        } else {
            "$totalMinutes dk"
        }
    },

    autoRootTitle = "Sonata",
    autoLikedMusic = "Beğenilen Müzikler",
    autoPlaylists = "Çalma Listeleri",
    autoPersonalPlaylists = "Kişisel Listeler",
    autoDownloads = "İndirilenler",
    autoLocalMusic = "Yerel Müzik",
    autoRecentlyPlayed = "Son Çalınanlar",
    autoEmptyNode = "Henüz içerik yok",
)

val RussianEcosystemStrings = EcosystemStrings(
    gaplessPlaybackTitle = "Непрерывное воспроизведение",
    gaplessPlaybackDescription = "Убрать паузы между соседними треками в очереди",
    crossfadeTitle = "Кроссфейд",
    crossfadeDescription = "Плавное наложение конца одного трека на начало следующего (0–12 с)",
    crossfadeOff = "Выкл",
    crossfadeSecondsValue = { sec -> if (sec <= 0) "Выкл" else "${sec} с" },
    crossfadeVideoBypassHint = "Кроссфейд автоматически пропускается в режиме видеоклипа и между соседними треками одного альбома",

    connectTitle = "Sonata Connect",
    connectSubtitle = "Поиск и управление плеерами Sonata на ПК и в терминале по локальной сети",
    connectEnableTitle = "Включить Sonata Connect",
    connectDeviceNameLabel = "Имя устройства",
    connectDiscoverTitle = "Доступные устройства",
    connectScanning = "Поиск в локальной сети...",
    connectNoDevices = "Устройства Sonata в этой сети Wi-Fi не найдены",
    connectPairButton = "Связать",
    connectPairPinTitle = "Введите 6-значный PIN",
    connectPairPinHint = "Введите 6-значный PIN-код с экрана целевого плеера",
    connectPairedBadge = "Связано",
    connectConnectedTo = { name -> "Подключено к $name" },
    connectTransferPlayback = "Передать очередь",
    connectDisconnect = "Отключить",
    connectPairFailed = "Ошибка сопряжения — проверьте PIN и сеть",
    connectDevicesTitle = "Устройства",
    connectThisPhone = "Этот телефон",
    connectThisPhoneSubtitle = "Воспроизводить звук на этом устройстве",
    connectActiveBadge = "Активно",
    connectTrustedBadge = "Доверенное",
    connectTrustedDevicesTitle = "Доверенные устройства",
    connectPlayingOn = { name -> "Воспроизводится на $name" },
    connectWaitingApprovalTitle = "Ожидание подтверждения",
    connectWaitingApprovalBody = { name -> "Ожидание подтверждения на $name..." },
    connectUsePinFallback = "Связать по 6-значному PIN-коду",
    connectRemoteVolume = "Громкость устройства",
    connectOfflineLabel = "Не в сети",
    connectSelectDeviceHint = "Нажмите, чтобы воспроизвести на этом устройстве",
    connectErrorInvalidPin = "Неверный 6-значный PIN-код",
    connectErrorPairingRejected = "Запрос на сопряжение отклонён",
    connectErrorPairingTimeout = "Время ожидания подтверждения истекло",
    connectErrorPairingFailed = "Ошибка сопряжения — проверьте подключение к сети",
    connectErrorConnectionFailed = "Не удалось подключиться к устройству",
    connectErrorTrustRevoked = "Доверие устройства отозвано — выполните сопряжение снова",
    connectErrorNoActiveDevice = "Нет активного устройства Connect",
    connectErrorNotPaired = "Устройство не сопряжено",
    connectErrorQueueEmpty = "Очередь пуста",
    connectErrorCommandFailed = "Не удалось выполнить удалённую команду",

    scrobblingTitle = "Скробблинг",
    scrobblingSubtitle = "Отправка истории прослушиваний в Last.fm и ListenBrainz",
    lastFmTitle = "Last.fm",
    lastFmDescription = "Отправка текущего трека и скробблов в профиль Last.fm",
    listenBrainzTitle = "ListenBrainz",
    listenBrainzDescription = "Отправка прослушиваний в ListenBrainz по токену пользователя",
    listenBrainzTokenHint = "Вставьте токен пользователя ListenBrainz",
    scrobbleThresholdHint = "Трек засчитывается после 40 секунд или 50% длительности",
    scrobbleStatusConnected = { user -> "Вход выполнен: $user" },
    scrobbleStatusNotSignedIn = "Не подключено",
    scrobbleUsernameLabel = "Имя пользователя",
    scrobbleApiKeyLabel = "API-ключ",
    scrobbleApiSecretLabel = "Секретный ключ API",
    scrobbleSessionKeyLabel = "Ключ сессии",

    listeningStatsTitle = "Статистика прослушиваний",
    listeningStatsSubtitle = "Локальная аналитика, хранящаяся только на вашем устройстве",
    statsWindowWeek = "Неделя",
    statsWindowMonth = "Месяц",
    statsWindowYear = "Год",
    statsWindowAllTime = "Всё время",
    statsTotalPlays = "Всего запусков",
    statsTotalMinutes = "Минут прослушано",
    statsUniqueTracks = "Уникальных треков",
    statsUniqueArtists = "Уникальных исполнителей",
    statsStreakDays = { days -> "Серия: $days дн." },
    statsTopArtists = "Топ исполнителей",
    statsTopTracks = "Топ треков",
    statsTopAlbums = "Топ альбомов",
    statsSourceBreakdown = "Источники",
    statsSourceLocal = "Локальные",
    statsSourceExtension = "Расширение",
    statsPrivacyNote = "Хранится только в локальной базе данных — без внешней телеметрии",
    statsEmptyTitle = "Пока нет истории прослушиваний",
    statsEmptyBody = "Включите треки, чтобы увидеть локальную статистику",
    statsPlaysShort = "прослуш.",
    statsDurationMinutes = { totalMinutes ->
        if (totalMinutes >= 60uL) {
            val h = totalMinutes / 60uL
            val m = totalMinutes % 60uL
            if (m > 0uL) "$h ч $m мин" else "$h ч"
        } else {
            "$totalMinutes мин"
        }
    },

    autoRootTitle = "Sonata",
    autoLikedMusic = "Понравившиеся",
    autoPlaylists = "Плейлисты",
    autoPersonalPlaylists = "Личные плейлисты",
    autoDownloads = "Загрузки",
    autoLocalMusic = "Локальная музыка",
    autoRecentlyPlayed = "Недавние",
    autoEmptyNode = "Здесь пока пусто",
)

/**
 * Resolves [EcosystemStrings] for [lang], using [systemLocale] when [lang] is [AppLanguage.SYSTEM].
 */
fun ecosystemStrings(
    lang: AppLanguage,
    systemLocale: Locale = Locale.getDefault(),
): EcosystemStrings = when (lang) {
    AppLanguage.ENGLISH -> EnglishEcosystemStrings
    AppLanguage.TURKISH -> TurkishEcosystemStrings
    AppLanguage.RUSSIAN -> RussianEcosystemStrings
    AppLanguage.SYSTEM -> when (systemLocale.language.lowercase(Locale.ROOT)) {
        "tr" -> TurkishEcosystemStrings
        "ru" -> RussianEcosystemStrings
        else -> EnglishEcosystemStrings
    }
}

/**
 * Resolves a typed [ConnectError] to a localized message in the active [EcosystemStrings].
 */
fun EcosystemStrings.connectErrorMessage(error: ConnectError): String = when (error) {
    ConnectError.INVALID_PIN -> connectErrorInvalidPin
    ConnectError.PAIRING_REJECTED -> connectErrorPairingRejected
    ConnectError.PAIRING_TIMEOUT -> connectErrorPairingTimeout
    ConnectError.PAIRING_FAILED -> connectErrorPairingFailed
    ConnectError.CONNECTION_FAILED -> connectErrorConnectionFailed
    ConnectError.TRUST_REVOKED -> connectErrorTrustRevoked
    ConnectError.NO_ACTIVE_DEVICE -> connectErrorNoActiveDevice
    ConnectError.DEVICE_NOT_PAIRED -> connectErrorNotPaired
    ConnectError.QUEUE_EMPTY -> connectErrorQueueEmpty
    ConnectError.COMMAND_FAILED -> connectErrorCommandFailed
}
