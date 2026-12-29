package dev.sonata.android

import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.ui.TopPickMood
import dev.sonata.android.ui.i18n.EnglishEcosystemStrings
import dev.sonata.android.ui.i18n.EnglishServerStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.EnglishSourcesStrings
import dev.sonata.android.ui.i18n.EnglishWidgetStrings
import dev.sonata.android.ui.i18n.RussianEcosystemStrings
import dev.sonata.android.ui.i18n.RussianServerStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.RussianSourcesStrings
import dev.sonata.android.ui.i18n.RussianWidgetStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.TurkishEcosystemStrings
import dev.sonata.android.ui.i18n.TurkishServerStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.ui.i18n.TurkishSourcesStrings
import dev.sonata.android.ui.i18n.TurkishWidgetStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.screens.settings.downloadQualityDetail
import dev.sonata.android.ui.screens.settings.downloadQualityShortLabel
import dev.sonata.android.ui.screens.settings.downloadQualitySize
import dev.sonata.android.ui.screens.settings.extensionsStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.Locale

class I18nCatalogCompletenessTest {

    private val brokenPlaceholderRegex = Regex(
        """(%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[sdfxX]|(?<!\\)\$\{[^}]*\}|\$(?:count|name|title|artist|provider|err|src|total|done|n)\b|\{\d+\})""",
    )

    @Test
    fun allSonataStringsFieldsAndFormattersAreValidAcrossAllLocales() {
        val locales = listOf(
            "en" to EnglishSonataStrings,
            "tr" to TurkishSonataStrings,
            "ru" to RussianSonataStrings,
        )
        val visitedCounts = locales.map { (lang, catalog) ->
            val inspected = validateCatalogTree(catalog, "$lang.SonataStrings")
            assertTrue("Expected >700 inspected fields for $lang, got $inspected", inspected > 700)
            lang to inspected
        }.toMap()

        assertEquals(visitedCounts["en"], visitedCounts["tr"])
        assertEquals(visitedCounts["en"], visitedCounts["ru"])
    }

    @Test
    fun allSecondaryStringCatalogsAreValidAcrossAllLocales() {
        val catalogs = listOf(
            "en.EcosystemStrings" to EnglishEcosystemStrings,
            "tr.EcosystemStrings" to TurkishEcosystemStrings,
            "ru.EcosystemStrings" to RussianEcosystemStrings,
            "en.SourcesStrings" to EnglishSourcesStrings,
            "tr.SourcesStrings" to TurkishSourcesStrings,
            "ru.SourcesStrings" to RussianSourcesStrings,
            "en.ServerStrings" to EnglishServerStrings,
            "tr.ServerStrings" to TurkishServerStrings,
            "ru.ServerStrings" to RussianServerStrings,
            "en.WidgetStrings" to EnglishWidgetStrings,
            "tr.WidgetStrings" to TurkishWidgetStrings,
            "ru.WidgetStrings" to RussianWidgetStrings,
            "en.WearStrings" to resolveWearStrings(AppLanguage.ENGLISH),
            "tr.WearStrings" to resolveWearStrings(AppLanguage.TURKISH),
            "ru.WearStrings" to resolveWearStrings(AppLanguage.RUSSIAN),
            "en.ExtStrings" to extensionsStrings(AppLanguage.ENGLISH),
            "tr.ExtStrings" to extensionsStrings(AppLanguage.TURKISH),
            "ru.ExtStrings" to extensionsStrings(AppLanguage.RUSSIAN),
        )
        catalogs.forEach { (label, catalog) ->
            val count = validateCatalogTree(catalog, label)
            assertTrue("Expected non-empty fields in $label", count > 10)
        }
    }

    @Test
    fun localeResolversMapAllAppLanguagesAndSystemFallbacks() {
        assertEquals(EnglishSonataStrings, resolveSonataStrings(AppLanguage.ENGLISH))
        assertEquals(TurkishSonataStrings, resolveSonataStrings(AppLanguage.TURKISH))
        assertEquals(RussianSonataStrings, resolveSonataStrings(AppLanguage.RUSSIAN))
        assertEquals(TurkishSonataStrings, resolveSonataStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("tr-TR")))
        assertEquals(RussianSonataStrings, resolveSonataStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("ru-RU")))
        assertEquals(EnglishSonataStrings, resolveSonataStrings(AppLanguage.SYSTEM, Locale.GERMAN))

        assertEquals(TurkishEcosystemStrings, ecosystemStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("tr")))
        assertEquals(RussianEcosystemStrings, ecosystemStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("ru")))
        assertEquals(EnglishEcosystemStrings, ecosystemStrings(AppLanguage.SYSTEM, Locale.FRENCH))

        assertEquals(TurkishSourcesStrings, sourcesStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("tr")))
        assertEquals(RussianSourcesStrings, sourcesStrings(AppLanguage.SYSTEM, Locale.forLanguageTag("ru")))
        assertEquals(EnglishSourcesStrings, sourcesStrings(AppLanguage.SYSTEM, Locale.JAPANESE))
    }

    @Test
    fun allTopPickMoodsLocalizeIntoTurkishAndRussian() {
        for (mood in TopPickMood.entries) {
            val en = localizeMoodTitle(mood.displayName, EnglishSonataStrings)
            val tr = localizeMoodTitle(mood.displayName, TurkishSonataStrings)
            val ru = localizeMoodTitle(mood.displayName, RussianSonataStrings)
            assertTrue("Empty EN mood for ${mood.name}", en.isNotBlank())
            assertTrue("Empty TR mood for ${mood.name}", tr.isNotBlank())
            assertTrue("Empty RU mood for ${mood.name}", ru.isNotBlank())
            assertNotEquals("Untranslated TR mood for ${mood.name}", en, tr)
            assertNotEquals("Untranslated RU mood for ${mood.name}", en, ru)
        }
    }

    @Test
    fun newAccountArtistsAndLyricsProviderKeysHaveNativeTranslationsAndPlurals() {
        val locales = listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings)
        locales.forEach { s ->
            assertTrue(s.followedArtistsTitle.isNotBlank())
            assertTrue(s.followedArtistsSubtitle.isNotBlank())
            assertTrue(s.followedArtistsEmptyTitle.isNotBlank())
            assertTrue(s.followedArtistsEmptySubtitle.isNotBlank())
            assertTrue(s.followedArtistsSignInHint.isNotBlank())
            assertTrue(s.unfollow.isNotBlank())
            assertTrue(s.streamingPlatformsTitle.isNotBlank())
            assertTrue(s.streamingPlatformsSubtitle.isNotBlank())
            assertTrue(s.providerStatusActive.isNotBlank())
            assertTrue(s.providerStatusSwitch.isNotBlank())
            assertTrue(s.providerStatusSignIn.isNotBlank())
            assertTrue(s.lyricsProviderAction.isNotBlank())
            assertTrue(s.lyricsProviderButtonCd.isNotBlank())
            assertTrue(s.lyricsProviderSheetTitle.isNotBlank())
            assertTrue(s.lyricsProviderLoading.isNotBlank())
            assertTrue(s.lyricsSyncWordSynced.isNotBlank())
            assertTrue(s.lyricsSyncLineSynced.isNotBlank())
            assertTrue(s.lyricsSyncPlain.isNotBlank())
            assertTrue(s.lyricsSyncAuto.isNotBlank())
            assertTrue(s.lyricsProviderEmpty.isNotBlank())
            assertTrue(s.lyricsProviderActive.isNotBlank())
        }

        // Verify distinct translations across locales
        assertNotEquals(EnglishSonataStrings.followedArtistsTitle, TurkishSonataStrings.followedArtistsTitle)
        assertNotEquals(EnglishSonataStrings.followedArtistsTitle, RussianSonataStrings.followedArtistsTitle)
        assertNotEquals(EnglishSonataStrings.providerStatusSwitch, TurkishSonataStrings.providerStatusSwitch)
        assertNotEquals(EnglishSonataStrings.providerStatusSwitch, RussianSonataStrings.providerStatusSwitch)
        assertNotEquals(EnglishSonataStrings.lyricsProviderSheetTitle, TurkishSonataStrings.lyricsProviderSheetTitle)
        assertNotEquals(EnglishSonataStrings.lyricsProviderSheetTitle, RussianSonataStrings.lyricsProviderSheetTitle)

        // Verify Russian pluralization edge cases (1, 2, 5, 11, 21)
        assertEquals("1 исполнитель", RussianSonataStrings.followedArtistsCount(1))
        assertEquals("2 исполнителя", RussianSonataStrings.followedArtistsCount(2))
        assertEquals("5 исполнителей", RussianSonataStrings.followedArtistsCount(5))
        assertEquals("11 исполнителей", RussianSonataStrings.followedArtistsCount(11))
        assertEquals("21 исполнитель", RussianSonataStrings.followedArtistsCount(21))

        assertEquals("1 строка", RussianSonataStrings.lyricsProviderLineCount(1))
        assertEquals("3 строки", RussianSonataStrings.lyricsProviderLineCount(3))
        assertEquals("12 строк", RussianSonataStrings.lyricsProviderLineCount(12))
        assertEquals("21 строка", RussianSonataStrings.lyricsProviderLineCount(21))
    }

    @Test
    fun downloadQualityHelpersAreLocalizedAcrossAllTiersAndLocales() {
        for (tier in DownloadQualityTier.entries) {
            val enLabel = downloadQualityShortLabel(tier, EnglishSonataStrings)
            val trLabel = downloadQualityShortLabel(tier, TurkishSonataStrings)
            val ruLabel = downloadQualityShortLabel(tier, RussianSonataStrings)
            assertTrue(enLabel.isNotBlank() && trLabel.isNotBlank() && ruLabel.isNotBlank())

            val enDesc = downloadQualityDetail(tier, EnglishSonataStrings)
            val trDesc = downloadQualityDetail(tier, TurkishSonataStrings)
            val ruDesc = downloadQualityDetail(tier, RussianSonataStrings)
            assertNotEquals("Untranslated TR download detail for $tier", enDesc, trDesc)
            assertNotEquals("Untranslated RU download detail for $tier", enDesc, ruDesc)

            val enSize = downloadQualitySize(tier, EnglishSonataStrings)
            val trSize = downloadQualitySize(tier, TurkishSonataStrings)
            val ruSize = downloadQualitySize(tier, RussianSonataStrings)
            assertNotEquals("Untranslated TR download size for $tier", enSize, trSize)
            assertNotEquals("Untranslated RU download size for $tier", enSize, ruSize)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun validateCatalogTree(instance: Any, path: String): Int {
        var checked = 0
        for (field in instance::class.java.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.isSynthetic) continue
            field.isAccessible = true
            val value = field.get(instance)
            val fieldPath = "$path.${field.name}"
            when (value) {
                is String -> {
                    assertValidString(value, fieldPath)
                    checked++
                }
                is Function1<*, *> -> {
                    val argType = (field.genericType as? ParameterizedType)?.actualTypeArguments?.getOrNull(0)
                    for (sample in sampleValuesFor(argType)) {
                        val out = (value as Function1<Any?, Any?>).invoke(sample)
                        assertTrue("$fieldPath($sample) did not return String", out is String)
                        assertValidString(out as String, "$fieldPath($sample)")
                    }
                    checked++
                }
                is Function2<*, *, *> -> {
                    val args = (field.genericType as? ParameterizedType)?.actualTypeArguments
                    val a1 = sampleValuesFor(args?.getOrNull(0)).first()
                    val a2 = sampleValuesFor(args?.getOrNull(1)).first()
                    val out = (value as Function2<Any?, Any?, Any?>).invoke(a1, a2)
                    assertTrue("$fieldPath($a1, $a2) did not return String", out is String)
                    assertValidString(out as String, "$fieldPath($a1, $a2)")
                    checked++
                }
                is Function3<*, *, *, *> -> {
                    val args = (field.genericType as? ParameterizedType)?.actualTypeArguments
                    val a1 = sampleValuesFor(args?.getOrNull(0)).first()
                    val a2 = sampleValuesFor(args?.getOrNull(1)).first()
                    val a3 = sampleValuesFor(args?.getOrNull(2)).first()
                    val out = (value as Function3<Any?, Any?, Any?, Any?>).invoke(a1, a2, a3)
                    assertTrue("$fieldPath($a1, $a2, $a3) did not return String", out is String)
                    assertValidString(out as String, "$fieldPath($a1, $a2, $a3)")
                    checked++
                }
                null -> throw AssertionError("Null i18n field at $fieldPath")
                else -> {
                    val pkg = value::class.java.packageName
                    if (pkg.startsWith("dev.sonata.android.ui.i18n")) {
                        checked += validateCatalogTree(value, fieldPath)
                    }
                }
            }
        }
        return checked
    }

    private fun sampleValuesFor(type: Type?): List<Any?> {
        val name = type?.typeName.orEmpty()
        return when {
            "java.lang.Integer" in name || name == "int" -> listOf(0, 1, 2, 5, 11, 21)
            "java.lang.Long" in name || name == "long" -> listOf(1L, 125L)
            "java.lang.Double" in name || name == "double" -> listOf(12.5)
            "java.lang.Boolean" in name || name == "boolean" -> listOf(true, false)
            "kotlin.ULong" in name -> listOf(45uL, 130uL)
            "java.lang.String" in name -> listOf("Sample", "en", "tr")
            else -> listOf("Sample")
        }
    }

    private fun assertValidString(value: String, fieldPath: String) {
        assertTrue("Blank string at $fieldPath", value.isNotBlank())
        assertFalse(
            "Broken/unexpanded placeholder in $fieldPath: '$value'",
            brokenPlaceholderRegex.containsMatchIn(value),
        )
    }
}
