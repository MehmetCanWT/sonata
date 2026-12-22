package dev.sonata.android.ui.i18n

import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.resolveEffectiveLanguageCode
import uniffi.sonata_android.AndroidMixKind
import uniffi.sonata_android.AndroidMixReason
import uniffi.sonata_android.AndroidPersonalMix
import uniffi.sonata_android.AndroidTimeBucket
import java.util.Locale

internal data class MixUiStrings(
    val title: String,
    val subtitle: String,
    val coldStartTitle: String,
    val coldStartBody: String,
    val addToQueue: String,
    val playNow: String,
    val saveToLibrary: String,
    val savedToLibrary: String,
    val savingToLibrary: String,
    val refreshMix: String,
    val privacySettings: String,
    val pauseHistory: String,
    val pauseHistoryDesc: String,
    val resetHistory: String,
    val resetHistoryDesc: String,
    val resetHistoryDone: String,
    val excludedItemsTitle: String,
    val excludedItemsEmpty: String,
    val excludeTrack: String,
    val excludeArtist: String,
    val restoreItem: String,
    val emptyMixesTitle: String,
    val emptyMixesBody: String,
    val skippedMissingNotice: (Int) -> String,
    val queuedMixStatus: (String, Int) -> String,
    val trackCount: (Int) -> String,
    val onRepeatTitle: String,
    val onRepeatSubtitle: String,
    val forgottenTitle: String,
    val forgottenSubtitle: String,
    val discoveryTitle: String,
    val discoverySubtitle: String,
    val morningMixTitle: String,
    val afternoonMixTitle: String,
    val eveningMixTitle: String,
    val lateNightMixTitle: String,
    val timeOfDaySubtitle: String,
    val dailyMixTitle: (Int) -> String,
    val chillFocusTitle: String,
    val chillFocusSubtitle: String,
    val energyBoostTitle: String,
    val energyBoostSubtitle: String,
    val personalMixEyebrow: String,
    val reasonPlayedRecently: (Int, Int) -> String,
    val reasonForgotten: (Int, Int) -> String,
    val reasonLiked: String,
    val reasonSessionNeighbor: (String) -> String,
    val reasonSimilarArtist: (String) -> String,
    val reasonAcousticBpm: (Int) -> String,
    val reasonAcousticGeneric: String,
    val reasonTimeMorning: String,
    val reasonTimeAfternoon: String,
    val reasonTimeEvening: String,
    val reasonTimeLateNight: String,
    val reasonColdStart: String,
    val reasonDiscoveredFromSeed: (String) -> String,
    val reasonMoodClusterMatch: (String) -> String,
    val reasonListenBrainzExplore: String,
    val clapBadgeLabel: String,
    val listeningEventsBadge: (Int) -> String,
    val close: String,
)

internal fun mixUiStrings(
    appLanguage: AppLanguage,
    locale: Locale = Locale.getDefault(),
): MixUiStrings = when (resolveEffectiveLanguageCode(appLanguage, locale)) {
    "tr" -> MixUiStrings(
        title = "Mix",
        subtitle = "Kişisel mikslerin",
        coldStartTitle = "Zevkini öğreniyoruz",
        coldStartBody = "En az 10 dinleme veya 3 beğeni oluşana kadar son dinlediklerinden ve kütüphanenden hazırlanır.",
        addToQueue = "Sıraya Ekle",
        playNow = "Şimdi Çal",
        saveToLibrary = "Kitaplığa Kaydet",
        savedToLibrary = "Kaydedildi",
        savingToLibrary = "Kaydediliyor…",
        refreshMix = "Yenile",
        privacySettings = "Miks Gizliliği",
        pauseHistory = "Dinleme geçmişini duraklat",
        pauseHistoryDesc = "Açıkken yeni dinlemeler miks profiline kaydedilmez.",
        resetHistory = "Dinleme geçmişini sıfırla",
        resetHistoryDesc = "Tüm yerel dinleme sinyalleri ve miks önbelleği temizlenir.",
        resetHistoryDone = "Dinleme geçmişi sıfırlandı",
        excludedItemsTitle = "Önerilmeyen Parça ve Sanatçılar",
        excludedItemsEmpty = "Gizlenmiş parça veya sanatçı yok.",
        excludeTrack = "Bu parçayı bir daha önerme",
        excludeArtist = "Bu sanatçıyı bir daha önerme",
        restoreItem = "Geri al",
        emptyMixesTitle = "Henüz miks hazır değil",
        emptyMixesBody = "Birkaç parça dinle veya beğen; kişisel mikslerin otomatik oluşacak.",
        skippedMissingNotice = { n -> "$n erişilemeyen yerel dosya atlandı" },
        queuedMixStatus = { name, n -> "$name sıraya eklendi ($n parça)" },
        trackCount = { n -> "$n parça" },
        onRepeatTitle = "Tekrar Dinle",
        onRepeatSubtitle = "Sık dinlediklerin",
        forgottenTitle = "Unutulanlar",
        forgottenSubtitle = "Eski favorilerini yeniden keşfet",
        discoveryTitle = "Keşif Miksi",
        discoverySubtitle = "Zevkine göre taze öneriler",
        morningMixTitle = "Sabah Ritmi",
        afternoonMixTitle = "Gündüz Akışı",
        eveningMixTitle = "Akşam Miksi",
        lateNightMixTitle = "Gece Miksi",
        timeOfDaySubtitle = "Günün bu saatine özel akış",
        dailyMixTitle = { n -> "Günlük Miks $n" },
        chillFocusTitle = "Sakin & Odak",
        chillFocusSubtitle = "Sakin ve atmosferik akış",
        energyBoostTitle = "Enerji Patlaması",
        energyBoostSubtitle = "Yüksek tempolu ve enerjik parçalar",
        personalMixEyebrow = "SONATA MİKSİ",
        reasonPlayedRecently = { c, d -> "Son $d günde $c kez dinledin" },
        reasonForgotten = { days, total -> "$days gündür dinlemedin · $total kez tamamladın" },
        reasonLiked = "Beğendiğin parçalardan",
        reasonSessionNeighbor = { title -> "$title ile aynı oturumlarda dinledin" },
        reasonSimilarArtist = { artist -> "$artist dinleme tarzına yakın" },
        reasonAcousticBpm = { bpm -> "Benzer tempo ve akış · $bpm BPM" },
        reasonAcousticGeneric = "Benzer tempo ve atmosfer",
        reasonTimeMorning = "Sabah dinleme alışkanlığına uygun",
        reasonTimeAfternoon = "Gündüz dinleme alışkanlığına uygun",
        reasonTimeEvening = "Akşam dinleme alışkanlığına uygun",
        reasonTimeLateNight = "Gece dinleme alışkanlığına uygun",
        reasonColdStart = "Kütüphanenden ve son dinlenenlerden",
        reasonDiscoveredFromSeed = { seed -> "$seed parçasından keşfedildi" },
        reasonMoodClusterMatch = { mood -> "Ruh hali eşleşmesi · $mood" },
        reasonListenBrainzExplore = "ListenBrainz keşif önerisi",
        clapBadgeLabel = "CLAP Audio",
        listeningEventsBadge = { n -> "$n dinleme" },
        close = "Kapat",
    )
    "ru" -> MixUiStrings(
        title = "Микс",
        subtitle = "Персональные миксы",
        coldStartTitle = "Изучаем ваш вкус",
        coldStartBody = "Пока не накопится 10 прослушиваний или 3 лайка, показаны недавние треки и библиотека.",
        addToQueue = "В очередь",
        playNow = "Слушать",
        saveToLibrary = "В медиатеку",
        savedToLibrary = "Сохранено",
        savingToLibrary = "Сохранение…",
        refreshMix = "Обновить",
        privacySettings = "Приватность миксов",
        pauseHistory = "Приостановить историю",
        pauseHistoryDesc = "Новые прослушивания не будут учитываться в миксах.",
        resetHistory = "Сбросить историю",
        resetHistoryDesc = "Очищает локальные сигналы прослушивания и снимки миксов.",
        resetHistoryDone = "История прослушивания очищена",
        excludedItemsTitle = "Скрытые треки и исполнители",
        excludedItemsEmpty = "Нет скрытых треков или исполнителей.",
        excludeTrack = "Больше не рекомендовать трек",
        excludeArtist = "Больше не рекомендовать исполнителя",
        restoreItem = "Вернуть",
        emptyMixesTitle = "Миксы ещё не готовы",
        emptyMixesBody = "Послушайте или лайкните несколько треков — миксы появятся автоматически.",
        skippedMissingNotice = { n -> "Пропущено недоступных локальных файлов: $n" },
        queuedMixStatus = { name, n -> "$name добавлен в очередь ($n)" },
        trackCount = { n -> "$n треков" },
        onRepeatTitle = "На повторе",
        onRepeatSubtitle = "Ваши частые треки",
        forgottenTitle = "Забытые любимые",
        forgottenSubtitle = "Откройте заново любимые треки",
        discoveryTitle = "Микс открытий",
        discoverySubtitle = "Новые треки по вашему вкусу",
        morningMixTitle = "Утренний микс",
        afternoonMixTitle = "Дневной микс",
        eveningMixTitle = "Вечерний микс",
        lateNightMixTitle = "Ночной микс",
        timeOfDaySubtitle = "Подобрано под это время суток",
        dailyMixTitle = { n -> "Микс дня $n" },
        chillFocusTitle = "Чилл и фокус",
        chillFocusSubtitle = "Спокойный атмосферный поток",
        energyBoostTitle = "Заряд энергии",
        energyBoostSubtitle = "Бодрые и энергичные ритмы",
        personalMixEyebrow = "МИКС SONATA",
        reasonPlayedRecently = { c, d -> "Прослушано $c раз за $d дн." },
        reasonForgotten = { days, total -> "Не слушали $days дн. · $total прослушиваний" },
        reasonLiked = "Из понравившихся",
        reasonSessionNeighbor = { title -> "Часто слушали рядом с «$title»" },
        reasonSimilarArtist = { artist -> "Близко к стилю $artist" },
        reasonAcousticBpm = { bpm -> "Похожий темп · $bpm BPM" },
        reasonAcousticGeneric = "Похожее звучание и темп",
        reasonTimeMorning = "Подходит для утреннего прослушивания",
        reasonTimeAfternoon = "Подходит для дневного прослушивания",
        reasonTimeEvening = "Подходит для вечернего прослушивания",
        reasonTimeLateNight = "Подходит для ночного прослушивания",
        reasonColdStart = "Из вашей медиатеки и недавних",
        reasonDiscoveredFromSeed = { seed -> "Открыто по треку «$seed»" },
        reasonMoodClusterMatch = { mood -> "По настроению · $mood" },
        reasonListenBrainzExplore = "Рекомендация ListenBrainz",
        clapBadgeLabel = "CLAP Audio",
        listeningEventsBadge = { n -> "$n просл." },
        close = "Закрыть",
    )
    else -> MixUiStrings(
        title = "Mix",
        subtitle = "Personal mixes for you",
        coldStartTitle = "Learning your taste",
        coldStartBody = "Until you have 10 listens or 3 likes, mixes draw honestly from your recent plays and library.",
        addToQueue = "Add to Queue",
        playNow = "Play Now",
        saveToLibrary = "Save to Library",
        savedToLibrary = "Saved",
        savingToLibrary = "Saving…",
        refreshMix = "Refresh",
        privacySettings = "Mix Privacy",
        pauseHistory = "Pause listening history",
        pauseHistoryDesc = "When enabled, new plays won't update your taste profile.",
        resetHistory = "Reset listening history",
        resetHistoryDesc = "Clears local play signals and cached mix snapshots.",
        resetHistoryDone = "Listening history cleared",
        excludedItemsTitle = "Excluded Tracks & Artists",
        excludedItemsEmpty = "No excluded tracks or artists yet.",
        excludeTrack = "Don't recommend this track",
        excludeArtist = "Don't recommend this artist",
        restoreItem = "Restore",
        emptyMixesTitle = "Your mixes are warming up",
        emptyMixesBody = "Play or like a few songs and your personal mixes will appear here.",
        skippedMissingNotice = { n -> "Skipped $n unavailable local file(s)" },
        queuedMixStatus = { name, n -> "Added $name to queue ($n tracks)" },
        trackCount = { n -> "$n tracks" },
        onRepeatTitle = "On Repeat",
        onRepeatSubtitle = "Heavy rotation",
        forgottenTitle = "Forgotten Favorites",
        forgottenSubtitle = "Rediscover past favorites",
        discoveryTitle = "Discovery Mix",
        discoverySubtitle = "Deep cuts tailored to you",
        morningMixTitle = "Morning Mix",
        afternoonMixTitle = "Afternoon Mix",
        eveningMixTitle = "Evening Mix",
        lateNightMixTitle = "Late Night Mix",
        timeOfDaySubtitle = "Matched to this time of day",
        dailyMixTitle = { n -> "Daily Mix $n" },
        chillFocusTitle = "Chill & Focus",
        chillFocusSubtitle = "Calm atmospheric flow",
        energyBoostTitle = "Energy Boost",
        energyBoostSubtitle = "Upbeat high-energy drive",
        personalMixEyebrow = "SONATA MIX",
        reasonPlayedRecently = { c, d -> "Played $c times in the last $d days" },
        reasonForgotten = { days, total -> "Not played in $days days · completed $total times" },
        reasonLiked = "From your liked tracks",
        reasonSessionNeighbor = { title -> "Played in the same sessions as $title" },
        reasonSimilarArtist = { artist -> "Matches your $artist taste" },
        reasonAcousticBpm = { bpm -> "Smooth tempo match · $bpm BPM" },
        reasonAcousticGeneric = "Similar tempo and mood",
        reasonTimeMorning = "Fits your morning listening",
        reasonTimeAfternoon = "Fits your afternoon listening",
        reasonTimeEvening = "Fits your evening listening",
        reasonTimeLateNight = "Fits your late-night listening",
        reasonColdStart = "From your library & recent plays",
        reasonDiscoveredFromSeed = { seed -> "Discovered from $seed" },
        reasonMoodClusterMatch = { mood -> "Matches $mood mood" },
        reasonListenBrainzExplore = "ListenBrainz exploration pick",
        clapBadgeLabel = "CLAP Audio",
        listeningEventsBadge = { n -> "$n plays" },
        close = "Close",
    )
}

internal fun localizePersonalMixTitle(mix: AndroidPersonalMix, s: MixUiStrings): String = when (mix.kind) {
    AndroidMixKind.ON_REPEAT -> s.onRepeatTitle
    AndroidMixKind.FORGOTTEN_FAVORITES -> s.forgottenTitle
    AndroidMixKind.DISCOVERY -> s.discoveryTitle
    AndroidMixKind.TIME_OF_DAY -> when (mix.title.lowercase(Locale.ROOT)) {
        "morning mix" -> s.morningMixTitle
        "afternoon mix" -> s.afternoonMixTitle
        "evening mix" -> s.eveningMixTitle
        else -> s.lateNightMixTitle
    }
    AndroidMixKind.TASTE_CLUSTER -> {
        val num = when {
            mix.id.startsWith("daily_") -> mix.id.removePrefix("daily_").toIntOrNull() ?: 1
            mix.id.startsWith("cluster:") -> mix.id.removePrefix("cluster:").toIntOrNull()?.plus(1) ?: 1
            else -> 1
        }
        s.dailyMixTitle(num)
    }
    AndroidMixKind.CHILL_FOCUS -> s.chillFocusTitle
    AndroidMixKind.ENERGY_BOOST -> s.energyBoostTitle
}

internal fun localizePersonalMixSubtitle(mix: AndroidPersonalMix, s: MixUiStrings): String {
    val raw = mix.subtitle.trim()
    val fallback = when (mix.kind) {
        AndroidMixKind.ON_REPEAT -> s.onRepeatSubtitle
        AndroidMixKind.FORGOTTEN_FAVORITES -> s.forgottenSubtitle
        AndroidMixKind.DISCOVERY -> s.discoverySubtitle
        AndroidMixKind.TIME_OF_DAY -> s.timeOfDaySubtitle
        AndroidMixKind.CHILL_FOCUS -> s.chillFocusSubtitle
        AndroidMixKind.ENERGY_BOOST -> s.energyBoostSubtitle
        AndroidMixKind.TASTE_CLUSTER -> s.trackCount(mix.tracks.size)
    }
    if (raw.isBlank()) return fallback
    return when (raw.lowercase(Locale.ROOT)) {
        "heavy rotation" -> s.onRepeatSubtitle
        "rediscover past favorites" -> s.forgottenSubtitle
        "deep cuts tailored to you" -> s.discoverySubtitle
        "matched to this time of day" -> s.timeOfDaySubtitle
        "calm atmospheric flow" -> s.chillFocusSubtitle
        "upbeat high-energy drive" -> s.energyBoostSubtitle
        else -> raw
    }
}

internal fun localizeMixReason(reason: AndroidMixReason, s: MixUiStrings): String = when (reason) {
    is AndroidMixReason.PlayedRecently -> s.reasonPlayedRecently(reason.count.toInt(), reason.days.toInt())
    is AndroidMixReason.ForgottenFavorite -> s.reasonForgotten(reason.daysSinceLast.toInt(), reason.totalCompleted.toInt())
    is AndroidMixReason.LikedFavorite -> s.reasonLiked
    is AndroidMixReason.SessionNeighbor -> s.reasonSessionNeighbor(reason.seedTitle)
    is AndroidMixReason.SimilarArtistInLibrary -> s.reasonSimilarArtist(reason.seedArtist)
    is AndroidMixReason.AcousticMatch -> reason.bpm?.let { s.reasonAcousticBpm(it.toInt()) } ?: s.reasonAcousticGeneric
    is AndroidMixReason.TimeOfDayFit -> when (reason.bucket) {
        AndroidTimeBucket.MORNING -> s.reasonTimeMorning
        AndroidTimeBucket.AFTERNOON -> s.reasonTimeAfternoon
        AndroidTimeBucket.EVENING -> s.reasonTimeEvening
        AndroidTimeBucket.LATE_NIGHT -> s.reasonTimeLateNight
    }
    is AndroidMixReason.ColdStartRecentlyAdded -> s.reasonColdStart
    is AndroidMixReason.DiscoveredFromSeed -> s.reasonDiscoveredFromSeed(reason.seedTitle)
    is AndroidMixReason.MoodClusterMatch -> s.reasonMoodClusterMatch(reason.moodLabel)
    is AndroidMixReason.ListenBrainzExplore -> s.reasonListenBrainzExplore
}
