package dev.sonata.android.data

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import dev.sonata.android.ui.theme.SonataAppFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Typographic classification for curated and user-installed lyric fonts.
 */
enum class LyricFontCategory {
    SANS,
    SERIF,
    MONO,
    DISPLAY,
    CUSTOM,
}

/**
 * Provenance of a locally persisted lyric font inside `filesDir/fonts`.
 */
enum class LyricFontSource {
    GOOGLE_FONTS,
    LOCAL_IMPORT,
}

/**
 * Curated downloadable Google Font catalog item.
 */
data class CuratedGoogleFont(
    val id: String,
    val familyName: String,
    val category: LyricFontCategory,
    val styleHint: String,
)

/**
 * Locally persisted font metadata stored inside app-private `filesDir/fonts/catalog.json`.
 */
data class InstalledLyricFont(
    val id: String,
    val displayName: String,
    val source: LyricFontSource,
    val category: LyricFontCategory,
    val regularFileName: String,
    val semiBoldFileName: String? = null,
    val boldFileName: String? = null,
    val installedAtMs: Long = System.currentTimeMillis(),
)

internal data class ParsedGoogleFontFaces(
    val resolvedFamily: String?,
    val regularUrl: String?,
    val semiBoldUrl: String?,
    val boldUrl: String?,
)

/**
 * Repository managing built-in, Google Fonts (direct FOSS HTTPS CSS2 + TTF download), and
 * locally imported `.ttf`/`.otf` fonts inside app-private `context.filesDir/fonts/`.
 */
class LyricFontRepository internal constructor(
    private val fontsDir: File,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    constructor(context: Context) : this(
        fontsDir = File(context.applicationContext.filesDir, FONTS_DIR_NAME),
    )

    private val mutationMutex = Mutex()
    private val fontFamilyCache = ConcurrentHashMap<String, FontFamily>()
    private val typefaceCache = ConcurrentHashMap<String, Typeface>()

    private val _installedFonts = MutableStateFlow(loadCatalog())
    val installedFonts: StateFlow<List<InstalledLyricFont>> = _installedFonts.asStateFlow()

    /**
     * Ensures `fontsDir` exists with private permissions and returns the list of installed fonts.
     */
    fun getInstalledFonts(): List<InstalledLyricFont> = _installedFonts.value

    /**
     * Resolves a Compose [FontFamily] for [fontId], caching parsed font faces in memory.
     */
    fun resolveFontFamily(fontId: String): FontFamily {
        val cleanId = fontId.trim()
        if (cleanId.isEmpty() || cleanId == FONT_ID_SYSTEM) return FontFamily.Default
        if (cleanId == FONT_ID_SONATA_SANS) return SonataAppFontFamily

        fontFamilyCache[cleanId]?.let { return it }

        val entry = _installedFonts.value.firstOrNull { it.id == cleanId } ?: return FontFamily.Default
        val regularFile = safeFontFile(entry.regularFileName) ?: return FontFamily.Default
        val semiBoldFile = entry.semiBoldFileName?.let(::safeFontFile)
        val boldFile = entry.boldFileName?.let(::safeFontFile)

        val resolved = runCatching {
            val fonts = buildList {
                add(Font(file = regularFile, weight = FontWeight.Normal))
                add(Font(file = regularFile, weight = FontWeight.Medium))
                add(Font(file = semiBoldFile ?: boldFile ?: regularFile, weight = FontWeight.SemiBold))
                add(Font(file = boldFile ?: semiBoldFile ?: regularFile, weight = FontWeight.Bold))
                add(Font(file = boldFile ?: semiBoldFile ?: regularFile, weight = FontWeight.ExtraBold))
            }
            FontFamily(fonts)
        }.getOrDefault(FontFamily.Default)

        if (resolved !== FontFamily.Default) {
            fontFamilyCache[cleanId] = resolved
        }
        return resolved
    }

    /**
     * Resolves an Android [Typeface] for [fontId] (e.g., for Canvas/Bitmap/Video lyric export).
     * Returns `null` when the system default should be used.
     */
    fun resolveTypeface(fontId: String): Typeface? {
        val cleanId = fontId.trim()
        if (cleanId.isEmpty() || cleanId == FONT_ID_SYSTEM) return null
        typefaceCache[cleanId]?.let { return it }

        val entry = _installedFonts.value.firstOrNull { it.id == cleanId } ?: return null
        val targetFile = entry.boldFileName?.let(::safeFontFile)
            ?: safeFontFile(entry.regularFileName)
            ?: return null

        val typeface = runCatching { Typeface.createFromFile(targetFile) }.getOrNull() ?: return null
        typefaceCache[cleanId] = typeface
        return typeface
    }

    internal suspend fun loadFont(id: String, includeTypeface: Boolean): ResolvedLyricFont =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                ResolvedLyricFont(resolveFontFamily(id), if (includeTypeface) resolveTypeface(id) else null)
            }
        }

    /**
     * Downloads a curated or user-queried Google Font family directly via HTTPS (`fonts.googleapis.com`
     * CSS2 -> `fonts.gstatic.com` `.ttf`) without any Play Services dependency.
     */
    suspend fun downloadGoogleFont(
        familyName: String,
        fontIdOverride: String? = null,
        categoryHint: LyricFontCategory = LyricFontCategory.SANS,
    ): Result<InstalledLyricFont> = withContext(Dispatchers.IO) {
        val cleanQuery = familyName.trim()
            .filter { !it.isISOControl() }
            .take(MAX_FAMILY_NAME_LENGTH)
        if (cleanQuery.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Empty font family name"))
        }

        val targetId = sanitizeFontId(fontIdOverride ?: slugify(cleanQuery))
        if (targetId == FONT_ID_SYSTEM || targetId == FONT_ID_SONATA_SANS) {
            return@withContext Result.failure(IllegalArgumentException("Reserved font ID"))
        }

        mutationMutex.withLock {
            _installedFonts.value.firstOrNull { it.id == targetId }?.let { existing ->
                if (safeFontFile(existing.regularFileName) != null) {
                    return@withContext Result.success(existing)
                }
            }

            try {
                val parsed = fetchGoogleFontCss2(cleanQuery)
                    ?: return@withContext Result.failure(IOException("Font not found on Google Fonts"))

                val regularUrl = parsed.regularUrl
                    ?: return@withContext Result.failure(IOException("No TrueType font face returned"))

                val regularBytes = downloadValidatedFontBytes(regularUrl)
                val regularExt = detectFontExtension(regularBytes)
                    ?: return@withContext Result.failure(IOException("Unsupported font format"))

                val semiBoldBytes = parsed.semiBoldUrl
                    ?.takeIf { it != regularUrl }
                    ?.let { url -> runCatching { downloadValidatedFontBytes(url) }.getOrNull() }
                    ?.takeIf { detectFontExtension(it) != null }

                val boldBytes = parsed.boldUrl
                    ?.takeIf { it != regularUrl && it != parsed.semiBoldUrl }
                    ?.let { url -> runCatching { downloadValidatedFontBytes(url) }.getOrNull() }
                    ?.takeIf { detectFontExtension(it) != null }

                ensurePrivateFontsDir()

                val regularFileName = "${targetId}_400.$regularExt"
                writeFileAtomically(File(fontsDir, regularFileName), regularBytes)

                val semiBoldFileName = semiBoldBytes?.let { bytes ->
                    val ext = detectFontExtension(bytes) ?: regularExt
                    "${targetId}_600.$ext".also { name ->
                        writeFileAtomically(File(fontsDir, name), bytes)
                    }
                }

                val boldFileName = boldBytes?.let { bytes ->
                    val ext = detectFontExtension(bytes) ?: regularExt
                    "${targetId}_700.$ext".also { name ->
                        writeFileAtomically(File(fontsDir, name), bytes)
                    }
                }

                val displayName = parsed.resolvedFamily?.takeIf { it.isNotBlank() } ?: cleanQuery
                val curatedMatch = CURATED_GOOGLE_FONTS.firstOrNull {
                    it.id == targetId || it.familyName.equals(displayName, ignoreCase = true)
                }
                val entry = InstalledLyricFont(
                    id = targetId,
                    displayName = curatedMatch?.familyName ?: displayName,
                    source = LyricFontSource.GOOGLE_FONTS,
                    category = curatedMatch?.category ?: categoryHint,
                    regularFileName = regularFileName,
                    semiBoldFileName = semiBoldFileName,
                    boldFileName = boldFileName,
                    installedAtMs = System.currentTimeMillis(),
                )

                upsertCatalogEntryLocked(entry)
                fontFamilyCache.remove(targetId)
                typefaceCache.remove(targetId)
                Result.success(entry)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    /**
     * Imports a user-selected `.ttf` or `.otf` file into app-private `filesDir/fonts/` so removing
     * the original source file never removes the font from Sonata.
     */
    suspend fun importLocalFont(
        context: Context,
        uri: Uri,
    ): Result<InstalledLyricFont> = withContext(Dispatchers.IO) {
        try {
            val resolver = context.applicationContext.contentResolver
            val rawName = resolveDocumentDisplayName(resolver, uri) ?: "Custom Font.ttf"
            val bytes = resolver.openInputStream(uri)?.use { input ->
                readBoundedBytes(input, MAX_FONT_FILE_BYTES)
            } ?: return@withContext Result.failure(IOException("Unable to open selected font"))

            importLocalFontBytes(rawFileName = rawName, bytes = bytes)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Validates and stores raw `.ttf`/`.otf` bytes inside `fontsDir`.
     */
    suspend fun importLocalFontBytes(
        rawFileName: String,
        bytes: ByteArray,
    ): Result<InstalledLyricFont> = withContext(Dispatchers.IO) {
        val ext = detectFontExtension(bytes)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid or unsupported font file"))

        val cleanDisplayName = formatImportedDisplayName(rawFileName)
        val baseSlug = slugify(cleanDisplayName).ifEmpty { "custom_font" }

        mutationMutex.withLock {
            try {
                ensurePrivateFontsDir()
                val existingIds = _installedFonts.value.mapTo(HashSet()) { it.id }
                var candidateId = "local_$baseSlug"
                var suffix = 2
                while (candidateId in existingIds ||
                    candidateId == FONT_ID_SYSTEM ||
                    candidateId == FONT_ID_SONATA_SANS
                ) {
                    candidateId = "local_${baseSlug}_$suffix"
                    suffix++
                }

                val regularFileName = "${candidateId}_regular.$ext"
                writeFileAtomically(File(fontsDir, regularFileName), bytes)

                val entry = InstalledLyricFont(
                    id = candidateId,
                    displayName = cleanDisplayName,
                    source = LyricFontSource.LOCAL_IMPORT,
                    category = LyricFontCategory.CUSTOM,
                    regularFileName = regularFileName,
                    installedAtMs = System.currentTimeMillis(),
                )
                upsertCatalogEntryLocked(entry)
                fontFamilyCache.remove(candidateId)
                typefaceCache.remove(candidateId)
                Result.success(entry)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    /**
     * Deletes an installed or downloaded font from `filesDir/fonts/` and removes its metadata.
     */
    suspend fun deleteFont(fontId: String): Boolean = withContext(Dispatchers.IO) {
        val cleanId = fontId.trim()
        if (cleanId.isEmpty() || cleanId == FONT_ID_SYSTEM || cleanId == FONT_ID_SONATA_SANS) {
            return@withContext false
        }

        mutationMutex.withLock {
            val current = _installedFonts.value
            val target = current.firstOrNull { it.id == cleanId } ?: return@withContext false

            listOfNotNull(
                target.regularFileName,
                target.semiBoldFileName,
                target.boldFileName,
            ).forEach { fileName ->
                safeFontFile(fileName)?.delete()
            }

            val updated = current.filterNot { it.id == cleanId }
            persistCatalogLocked(updated)
            _installedFonts.value = updated
            fontFamilyCache.remove(cleanId)
            typefaceCache.remove(cleanId)
            true
        }
    }

    private fun fetchGoogleFontCss2(familyQuery: String): ParsedGoogleFontFaces? {
        val urls = listOf(
            HttpUrl.Builder()
                .scheme("https")
                .host("fonts.googleapis.com")
                .addPathSegment("css2")
                .addQueryParameter("family", "$familyQuery:wght@400;600;700")
                .build(),
            HttpUrl.Builder()
                .scheme("https")
                .host("fonts.googleapis.com")
                .addPathSegment("css2")
                .addQueryParameter("family", "$familyQuery:wght@400;700")
                .build(),
            HttpUrl.Builder()
                .scheme("https")
                .host("fonts.googleapis.com")
                .addPathSegment("css2")
                .addQueryParameter("family", familyQuery)
                .build(),
        )
        for (cssUrl in urls) {
            val request = Request.Builder()
                .url(cssUrl)
                .header("User-Agent", USER_AGENT)
                .build()
            val body = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    response.body.string()
                }
            }
            if (!body.isNullOrBlank()) {
                val parsed = parseGoogleFontsCss2(body)
                if (parsed?.regularUrl != null) {
                    return parsed
                }
            }
        }
        return null
    }

    private fun downloadValidatedFontBytes(rawUrl: String): ByteArray {
        val uri = URI(rawUrl)
        val host = uri.host?.lowercase(Locale.ROOT) ?: throw IOException("Missing font host")
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            (host != "fonts.gstatic.com" && !host.endsWith(".gstatic.com"))
        ) {
            throw IOException("Disallowed font asset host")
        }

        val request = Request.Builder()
            .url(rawUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Font download HTTP ${response.code}")
            }
            val body = response.body
            val contentLength = body.contentLength()
            if (contentLength > MAX_FONT_FILE_BYTES) {
                throw IOException("Font file exceeds 16 MB safety cap")
            }
            body.byteStream().use { stream ->
                readBoundedBytes(stream, MAX_FONT_FILE_BYTES)
            }
        }
    }

    private fun ensurePrivateFontsDir() {
        if (!fontsDir.exists()) {
            fontsDir.mkdirs()
        }
        fontsDir.setReadable(false, false)
        fontsDir.setWritable(false, false)
        fontsDir.setExecutable(false, false)
        fontsDir.setReadable(true, true)
        fontsDir.setWritable(true, true)
        fontsDir.setExecutable(true, true)
    }

    private fun safeFontFile(relativeName: String): File? {
        if (relativeName.isBlank() ||
            relativeName.contains('/') ||
            relativeName.contains('\\') ||
            relativeName.contains("..")
        ) {
            return null
        }
        val candidate = File(fontsDir, relativeName)
        return candidate.takeIf { it.isFile && it.length() > 0L }
    }

    private fun loadCatalog(): List<InstalledLyricFont> {
        val catalogFile = File(fontsDir, CATALOG_FILE_NAME)
        if (!catalogFile.isFile) return emptyList()
        return runCatching {
            val array = JSONArray(catalogFile.readText(StandardCharsets.UTF_8))
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val displayName = obj.optString("displayName", "").trim()
                    val regularFileName = obj.optString("regularFileName", "").trim()
                    if (id.isEmpty() || displayName.isEmpty() || regularFileName.isEmpty()) continue
                    if (safeFontFile(regularFileName) == null) continue

                    val source = runCatching {
                        LyricFontSource.valueOf(obj.optString("source", LyricFontSource.GOOGLE_FONTS.name))
                    }.getOrDefault(LyricFontSource.GOOGLE_FONTS)
                    val category = runCatching {
                        LyricFontCategory.valueOf(obj.optString("category", LyricFontCategory.SANS.name))
                    }.getOrDefault(LyricFontCategory.SANS)

                    add(
                        InstalledLyricFont(
                            id = id,
                            displayName = displayName,
                            source = source,
                            category = category,
                            regularFileName = regularFileName,
                            semiBoldFileName = obj.optString("semiBoldFileName", "").takeIf { it.isNotBlank() },
                            boldFileName = obj.optString("boldFileName", "").takeIf { it.isNotBlank() },
                            installedAtMs = obj.optLong("installedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun upsertCatalogEntryLocked(entry: InstalledLyricFont) {
        val updated = _installedFonts.value
            .filterNot { it.id == entry.id }
            .plus(entry)
            .sortedByDescending { it.installedAtMs }
        persistCatalogLocked(updated)
        _installedFonts.value = updated
    }

    private fun persistCatalogLocked(entries: List<InstalledLyricFont>) {
        ensurePrivateFontsDir()
        val array = JSONArray().apply {
            entries.forEach { entry ->
                put(
                    JSONObject().apply {
                        put("id", entry.id)
                        put("displayName", entry.displayName)
                        put("source", entry.source.name)
                        put("category", entry.category.name)
                        put("regularFileName", entry.regularFileName)
                        entry.semiBoldFileName?.let { put("semiBoldFileName", it) }
                        entry.boldFileName?.let { put("boldFileName", it) }
                        put("installedAtMs", entry.installedAtMs)
                    },
                )
            }
        }
        writeFileAtomically(
            File(fontsDir, CATALOG_FILE_NAME),
            array.toString(2).toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val temp = File(fontsDir, "${target.name}.tmp")
        temp.outputStream().use { out ->
            out.write(bytes)
            out.flush()
        }
        temp.setReadable(false, false)
        temp.setReadable(true, true)
        temp.setWritable(false, false)
        temp.setWritable(true, true)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
    }

    private fun resolveDocumentDisplayName(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): String? {
        dev.sonata.android.data.runCatchingUnit {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    companion object {
        const val FONT_ID_SYSTEM = SonataPreferences.DEFAULT_LYRIC_FONT_ID
        const val FONT_ID_SONATA_SANS = "sonata_sans"

        private const val FONTS_DIR_NAME = "fonts"
        private const val CATALOG_FILE_NAME = "catalog.json"
        private const val USER_AGENT = "Sonata/1.0"
        private const val MAX_FAMILY_NAME_LENGTH = 64
        internal const val MAX_FONT_FILE_BYTES = 16 * 1024 * 1024

        @Volatile
        private var instance: LyricFontRepository? = null

        fun getInstance(context: Context): LyricFontRepository {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: LyricFontRepository(context.applicationContext).also { instance = it }
            }
        }

        val CURATED_GOOGLE_FONTS: List<CuratedGoogleFont> = listOf(
            CuratedGoogleFont("inter", "Inter", LyricFontCategory.SANS, "Clean Neo-Grotesk"),
            CuratedGoogleFont("plus_jakarta_sans", "Plus Jakarta Sans", LyricFontCategory.SANS, "Modern Geometric"),
            CuratedGoogleFont("poppins", "Poppins", LyricFontCategory.SANS, "Geometric Friendly"),
            CuratedGoogleFont("montserrat", "Montserrat", LyricFontCategory.SANS, "Urban Editorial"),
            CuratedGoogleFont("dm_sans", "DM Sans", LyricFontCategory.SANS, "Crisp Minimalist"),
            CuratedGoogleFont("outfit", "Outfit", LyricFontCategory.SANS, "Rounded Contemporary"),
            CuratedGoogleFont("space_grotesk", "Space Grotesk", LyricFontCategory.DISPLAY, "Tech Geometric"),
            CuratedGoogleFont("manrope", "Manrope", LyricFontCategory.SANS, "Balanced Neutral"),
            CuratedGoogleFont("rubik", "Rubik", LyricFontCategory.SANS, "Soft Corners"),
            CuratedGoogleFont("nunito", "Nunito", LyricFontCategory.SANS, "Warm Rounded"),
            CuratedGoogleFont("raleway", "Raleway", LyricFontCategory.SANS, "Light Display"),
            CuratedGoogleFont("sora", "Sora", LyricFontCategory.DISPLAY, "Expressive Modern"),
            CuratedGoogleFont("urbanist", "Urbanist", LyricFontCategory.SANS, "Low-Contrast Clean"),
            CuratedGoogleFont("bricolage_grotesque", "Bricolage Grotesque", LyricFontCategory.DISPLAY, "Characterful Display"),
            CuratedGoogleFont("lora", "Lora", LyricFontCategory.SERIF, "Calligraphic Serif"),
            CuratedGoogleFont("playfair_display", "Playfair Display", LyricFontCategory.SERIF, "High-Contrast Editorial"),
            CuratedGoogleFont("merriweather", "Merriweather", LyricFontCategory.SERIF, "Readable Classic"),
            CuratedGoogleFont("cormorant_garamond", "Cormorant Garamond", LyricFontCategory.SERIF, "Refined Literary"),
            CuratedGoogleFont("crimson_pro", "Crimson Pro", LyricFontCategory.SERIF, "Bookish Warmth"),
            CuratedGoogleFont("eb_garamond", "EB Garamond", LyricFontCategory.SERIF, "Timeless Classical"),
            CuratedGoogleFont("libre_baskerville", "Libre Baskerville", LyricFontCategory.SERIF, "Crisp Literature"),
            CuratedGoogleFont("fraunces", "Fraunces", LyricFontCategory.SERIF, "Soft Expressive Serif"),
            CuratedGoogleFont("jetbrains_mono", "JetBrains Mono", LyricFontCategory.MONO, "Precision Monospace"),
            CuratedGoogleFont("fira_code", "Fira Code", LyricFontCategory.MONO, "Technical Mono"),
        )

        private val FONT_FACE_BLOCK_REGEX = Regex("""@font-face\s*\{([^}]*)\}""")
        private val FONT_FAMILY_REGEX = Regex("""font-family:\s*['"]?([^'";]+)['"]?\s*;""")
        private val FONT_STYLE_REGEX = Regex("""font-style:\s*([a-zA-Z]+)\s*;""")
        private val FONT_WEIGHT_REGEX = Regex("""font-weight:\s*(\d+)\s*;""")
        private val FONT_URL_REGEX = Regex("""url\((https://fonts\.gstatic\.com/[^)\s'"]+\.(?:ttf|otf))\)""")

        internal fun parseGoogleFontsCss2(css: String): ParsedGoogleFontFaces? {
            if (css.isBlank()) return null

            var resolvedFamily: String? = null
            val normalByWeight = linkedMapOf<Int, String>()
            val fallbackByWeight = linkedMapOf<Int, String>()

            FONT_FACE_BLOCK_REGEX.findAll(css).forEach { match ->
                val block = match.groupValues[1]
                val url = FONT_URL_REGEX.find(block)?.groupValues?.getOrNull(1) ?: return@forEach
                if (resolvedFamily == null) {
                    resolvedFamily = FONT_FAMILY_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim()
                }
                val style = FONT_STYLE_REGEX.find(block)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
                    ?: "normal"
                val weight = FONT_WEIGHT_REGEX.find(block)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 400
                if (style == "normal") {
                    normalByWeight.putIfAbsent(weight, url)
                } else {
                    fallbackByWeight.putIfAbsent(weight, url)
                }
            }

            val byWeight = if (normalByWeight.isNotEmpty()) normalByWeight else fallbackByWeight
            if (byWeight.isEmpty()) return null

            val regularUrl = byWeight[400]
                ?: byWeight[500]
                ?: byWeight.entries.minByOrNull { kotlin.math.abs(it.key - 400) }?.value
            val semiBoldUrl = byWeight[600] ?: byWeight[500]
            val boldUrl = byWeight[700] ?: byWeight[800] ?: byWeight[600]

            return ParsedGoogleFontFaces(
                resolvedFamily = resolvedFamily,
                regularUrl = regularUrl,
                semiBoldUrl = semiBoldUrl,
                boldUrl = boldUrl,
            )
        }

        internal fun detectFontExtension(bytes: ByteArray): String? {
            if (bytes.size < 12) return null
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF

            // TrueType: 0x00010000 or "true"
            if ((b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) ||
                (b0 == 0x74 && b1 == 0x72 && b2 == 0x75 && b3 == 0x65)
            ) {
                return "ttf"
            }
            // OpenType CFF: "OTTO"
            if (b0 == 0x4F && b1 == 0x54 && b2 == 0x54 && b3 == 0x4F) {
                return "otf"
            }
            // TrueType Collection: "ttcf"
            if (b0 == 0x74 && b1 == 0x74 && b2 == 0x63 && b3 == 0x66) {
                return "ttc"
            }
            return null
        }

        internal fun sanitizeFontId(raw: String): String =
            raw.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_]+"), "_")
                .trim('_')
                .take(48)
                .ifEmpty { "custom_font" }

        internal fun slugify(raw: String): String =
            raw.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(40)

        internal fun formatImportedDisplayName(rawFileName: String): String {
            val base = rawFileName
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("\\.(ttf|otf|ttc)$", RegexOption.IGNORE_CASE), "")
                .replace('_', ' ')
                .replace('-', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
            return base.take(48).ifEmpty { "Custom Font" }
        }

        private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("File exceeds maximum allowed font size ($maxBytes bytes)")
                }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        private fun defaultHttpClient(): OkHttpClient = SonataHttpClient.derived(httpsOnly = true) {
            connectTimeout(10, TimeUnit.SECONDS)
            readTimeout(20, TimeUnit.SECONDS)
            followRedirects(true)
        }
    }
}

@Composable
internal fun rememberLyricFontRepository(): LyricFontRepository? {
    val context = LocalContext.current.applicationContext
    return produceState<LyricFontRepository?>(null, context) {
        value = withContext(Dispatchers.IO) { LyricFontRepository.getInstance(context) }
    }.value
}

internal data class ResolvedLyricFont(val family: FontFamily, val typeface: Typeface? = null)

private val systemFont = ResolvedLyricFont(FontFamily.Default)
private val sonataFont = ResolvedLyricFont(SonataAppFontFamily)

/**
 * Remembers and reacts to installed custom/downloaded fonts to return the active Compose [FontFamily]
 * for [fontId].
 */
@Composable
internal fun rememberResolvedLyricFont(fontId: String): ResolvedLyricFont {
    val id = fontId.trim()
    if (id.isEmpty() || id == LyricFontRepository.FONT_ID_SYSTEM) return systemFont
    if (id == LyricFontRepository.FONT_ID_SONATA_SANS) return sonataFont
    val repo = rememberLyricFontRepository() ?: return systemFont
    val installed by repo.installedFonts.collectAsState()
    val entry = installed.firstOrNull { it.id == id } ?: return systemFont
    return rememberInstalledFont(repo, entry, includeTypeface = true)
}

@Composable
internal fun rememberInstalledFont(
    repo: LyricFontRepository,
    entry: InstalledLyricFont,
    includeTypeface: Boolean = false,
): ResolvedLyricFont = key(repo, entry, includeTypeface) {
    produceState(systemFont) {
        value = repo.loadFont(entry.id, includeTypeface)
    }.value
}
