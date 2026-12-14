/*
 * Modern full-screen Extensions manager for Sonata Android Settings.
 * Features tabbed Installed / Catalog / Priority sections, accurate installed detection
 * (matching manifest ID, registry entry ID, and SHA-256), collapsible extension cards,
 * Material 3 dropdown menus for quality & select settings, drag-to-reorder stream priority,
 * and in-app WebView session verification.
 */
package dev.sonata.android.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataEngineGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

internal data class ExtStrings(
    val pageTitle: String,
    val subtitle: String,
    val tabInstalled: String,
    val tabCatalog: String,
    val tabPriority: String,
    val tabLogs: String,
    val hdrLogs: String,
    val emptyLogs: String,
    val refreshLogs: String,
    val copyLogs: String,
    val clearLogs: String,
    val copiedLogsStatus: String,
    val hdrSources: String,
    val registryPlaceholder: String,
    val addRegistry: String,
    val installPackage: String,
    val allowLocalNetwork: String,
    val allowLocalNetworkSub: String,
    val hdrRegistries: String,
    val browse: String,
    val remove: String,
    val hdrCatalog: String,
    val filterCatalog: String,
    val install: String,
    val update: String,
    val installed: String,
    val hdrInstalled: String,
    val emptyInstalled: String,
    val emptyCatalog: String,
    val hdrPriority: String,
    val priorityHint: String,
    val emptyPriority: String,
    val roleMetadata: String,
    val roleStream: String,
    val roleLyrics: String,
    val roleEnrichment: String,
    val roleUrlHandler: String,
    val streamQuality: String,
    val verifiedSession: String,
    val verifyRequired: String,
    val verifyAction: String,
    val reverifyAction: String,
    val resetSession: String,
    val save: String,
    val savedTag: String,
    val close: String,
    val packageInstalledStatus: String,
    val installFailedStatus: String,
    val unableToReadPackageError: String,
    val extensionsReadyStatus: (Int) -> String,
    val statusActive: String,
    val statusDisabled: String,
    val dragToReorderCd: String,
    val moreOptionsCd: String,
)

internal fun extensionsStrings(lang: AppLanguage): ExtStrings {
    val resolved = when (lang) {
        AppLanguage.TURKISH -> "tr"
        AppLanguage.RUSSIAN -> "ru"
        AppLanguage.ENGLISH -> "en"
        AppLanguage.SYSTEM -> Locale.getDefault().language.lowercase(Locale.ROOT)
    }
    return when {
        resolved.startsWith("tr") -> ExtStrings(
            pageTitle = "Eklentiler",
            subtitle = "Eklenti kaynağı (registry) veya yerel paket ekle. Metadata, Stream, Şarkı Sözü rollerini ve öncelik sırasını yönet.",
            tabInstalled = "Kurulu",
            tabCatalog = "Katalog",
            tabPriority = "Öncelik",
            tabLogs = "Günlük",
            hdrLogs = "EKLENTİ GÜNLÜKLERİ",
            emptyLogs = "Henüz kayıt yok. Bir eklentide arama, çalma veya indirme başlattığında tüm adımlar burada görünür.",
            refreshLogs = "Yenile",
            copyLogs = "Kopyala",
            clearLogs = "Temizle",
            copiedLogsStatus = "Günlükler panoya kopyalandı.",
            hdrSources = "KAYNAK & PAKET",
            registryPlaceholder = "Registry URL (https://.../registry.json)",
            addRegistry = "Kaynak Ekle",
            installPackage = "Paket Yükle",
            allowLocalNetwork = "Yerel Ağ Erişimine İzin Ver",
            allowLocalNetworkSub = "LAN / localhost sunucuları için gereklidir",
            hdrRegistries = "KAYITLI KAYNAKLAR",
            browse = "Aç",
            remove = "Kaldır",
            hdrCatalog = "KATALOG",
            filterCatalog = "Eklenti ara...",
            install = "Kur",
            update = "Güncelle",
            installed = "Kurulu",
            hdrInstalled = "KURULU EKLENTİLER",
            emptyInstalled = "Henüz kurulu eklenti yok. Katalog sekmesinden bir kaynak ekleyip kurabilirsin.",
            emptyCatalog = "Önce yukarıdan bir registry adresi ekle veya kayıtlı bir kaynağı aç.",
            hdrPriority = "STREAM ÖNCELİK SIRASI",
            priorityHint = "Sırayı değiştirmek için sağdaki tutamacı yukarı veya aşağı kaydır.",
            emptyPriority = "Öncelik sıralaması için en az 1 stream eklentisi kurulu olmalıdır.",
            roleMetadata = "Arama & Metadata",
            roleStream = "Stream & İndirme",
            roleLyrics = "Şarkı Sözü",
            roleEnrichment = "Zenginleştirme",
            roleUrlHandler = "URL Yakalayıcı",
            streamQuality = "Akış Kalitesi",
            verifiedSession = "Oturum Doğrulandı",
            verifyRequired = "Doğrulama Gerekli",
            verifyAction = "Doğrula",
            reverifyAction = "Yeniden Doğrula",
            resetSession = "Oturumu Sıfırla",
            save = "Kaydet",
            savedTag = "kayıtlı",
            close = "Kapat",
            packageInstalledStatus = "Paket kuruldu.",
            installFailedStatus = "Kurulum başarısız",
            unableToReadPackageError = "Seçilen paket okunamadı",
            extensionsReadyStatus = { count -> "$count eklenti hazır." },
            statusActive = "Aktif",
            statusDisabled = "Devre dışı",
            dragToReorderCd = "Sıralamak için sürükle",
            moreOptionsCd = "Diğer seçenekler",
        )
        resolved.startsWith("ru") -> ExtStrings(
            pageTitle = "Расширения",
            subtitle = "Добавьте URL реестра или локальный пакет. Управляйте ролями, качеством и приоритетом потоков.",
            tabInstalled = "Установлено",
            tabCatalog = "Каталог",
            tabPriority = "Приоритет",
            tabLogs = "Логи",
            hdrLogs = "ЖУРНАЛ РАСШИРЕНИЙ",
            emptyLogs = "Записей пока нет. События поиска, потоков и загрузок появятся здесь.",
            refreshLogs = "Обновить",
            copyLogs = "Копировать",
            clearLogs = "Очистить",
            copiedLogsStatus = "Логи скопированы в буфер обмена.",
            hdrSources = "РЕЕСТР И ПАКЕТЫ",
            registryPlaceholder = "URL реестра (https://.../registry.json)",
            addRegistry = "Добавить",
            installPackage = "Из файла",
            allowLocalNetwork = "Доступ к локальной сети",
            allowLocalNetworkSub = "Для домашних серверов (LAN / localhost)",
            hdrRegistries = "РЕЕСТРЫ",
            browse = "Открыть",
            remove = "Удалить",
            hdrCatalog = "КАТАЛОГ",
            filterCatalog = "Поиск расширений...",
            install = "Установить",
            update = "Обновить",
            installed = "Установлено",
            hdrInstalled = "УСТАНОВЛЕННЫЕ РАСШИРЕНИЯ",
            emptyInstalled = "Расширения не установлены. Добавьте URL реестра во вкладке Каталог.",
            emptyCatalog = "Добавьте URL реестра выше или откройте сохранённый источник.",
            hdrPriority = "ПРИОРИТЕТ ПОТОКОВ",
            priorityHint = "Перетащите ползунок вверх или вниз, чтобы изменить порядок.",
            emptyPriority = "Установите хотя бы одно потоковое расширение.",
            roleMetadata = "Поиск и метаданные",
            roleStream = "Поток и загрузка",
            roleLyrics = "Тексты песен",
            roleEnrichment = "Обогащение",
            roleUrlHandler = "Обработчик URL",
            streamQuality = "Качество потока",
            verifiedSession = "Сессия подтверждена",
            verifyRequired = "Нужна проверка",
            verifyAction = "Проверить",
            reverifyAction = "Проверить снова",
            resetSession = "Сбросить сессию",
            save = "Сохранить",
            savedTag = "сохранено",
            close = "Закрыть",
            packageInstalledStatus = "Пакет установлен.",
            installFailedStatus = "Ошибка установки",
            unableToReadPackageError = "Не удалось прочитать выбранный пакет",
            extensionsReadyStatus = { count -> "Доступно расширений: $count." },
            statusActive = "Активно",
            statusDisabled = "Отключено",
            dragToReorderCd = "Перетащите для изменения порядка",
            moreOptionsCd = "Дополнительные параметры",
        )
        else -> ExtStrings(
            pageTitle = "Extensions",
            subtitle = "Add a registry URL or local package. Manage provider roles, stream quality, verification, and priority order.",
            tabInstalled = "Installed",
            tabCatalog = "Catalog",
            tabPriority = "Priority",
            tabLogs = "Logs",
            hdrLogs = "EXTENSION DIAGNOSTIC LOGS",
            emptyLogs = "No log entries yet. Search, stream, verification, and download events will appear here.",
            refreshLogs = "Refresh",
            copyLogs = "Copy",
            clearLogs = "Clear",
            copiedLogsStatus = "Logs copied to clipboard.",
            hdrSources = "REGISTRY & PACKAGE",
            registryPlaceholder = "Registry URL (https://.../registry.json)",
            addRegistry = "Add Registry",
            installPackage = "Install File",
            allowLocalNetwork = "Allow Local Network Access",
            allowLocalNetworkSub = "Required for LAN or localhost servers",
            hdrRegistries = "SAVED REGISTRIES",
            browse = "Open",
            remove = "Remove",
            hdrCatalog = "CATALOG",
            filterCatalog = "Search catalog...",
            install = "Install",
            update = "Update",
            installed = "Installed",
            hdrInstalled = "INSTALLED EXTENSIONS",
            emptyInstalled = "No extensions installed yet. Add a registry in the Catalog tab to browse packages.",
            emptyCatalog = "Add a registry URL above or open a saved registry to browse packages.",
            hdrPriority = "STREAM PRIORITY ORDER",
            priorityHint = "Drag the handle on the right up or down to reorder stream fallback priority.",
            emptyPriority = "Install at least one stream-capable extension to configure priority.",
            roleMetadata = "Search & Metadata",
            roleStream = "Stream & Download",
            roleLyrics = "Lyrics",
            roleEnrichment = "Enrichment",
            roleUrlHandler = "URL Handler",
            streamQuality = "Stream Quality",
            verifiedSession = "Session Verified",
            verifyRequired = "Verification Required",
            verifyAction = "Verify",
            reverifyAction = "Re-verify",
            resetSession = "Reset Session",
            save = "Save",
            savedTag = "saved",
            close = "Close",
            packageInstalledStatus = "Package installed.",
            installFailedStatus = "Installation failed",
            unableToReadPackageError = "Unable to read selected package",
            extensionsReadyStatus = { count -> if (count == 1) "1 extension ready." else "$count extensions ready." },
            statusActive = "Active",
            statusDisabled = "Disabled",
            dragToReorderCd = "Drag to reorder",
            moreOptionsCd = "More options",
        )
    }
}

private data class ExtLogItem(
    val timestampMs: Long,
    val level: String,
    val extId: String,
    val message: String,
)

private fun parseLogsJson(raw: String): List<ExtLogItem> = runCatching {
    val arr = JSONArray(raw)
    List(arr.length()) { idx ->
        val obj = arr.optJSONObject(idx) ?: JSONObject()
        ExtLogItem(
            timestampMs = obj.optLong("timestampMs", 0L),
            level = obj.optString("level", "INFO"),
            extId = obj.optString("extId", ""),
            message = obj.optString("message", ""),
        )
    }
}.getOrDefault(emptyList())

private data class ExtRegistryItem(val url: String)

private data class ExtCatalogItem(
    val id: String,
    val displayName: String,
    val version: String,
    val description: String,
    val sha256: String,
    val tags: List<String>,
)

private data class ExtQualityOption(val id: String, val label: String, val description: String)

private data class ExtSettingField(
    val key: String,
    val label: String,
    val type: String,
    val secret: Boolean,
    val action: String?,
    val options: List<String>,
    val defaultValue: String,
)

private data class ExtInstalledItem(
    val id: String,
    val registryEntryId: String?,
    val sha256: String,
    val displayName: String,
    val version: String,
    val enabled: Boolean,
    val types: Set<String>,
    val searchEnabled: Boolean,
    val urlHandlerEnabled: Boolean,
    val roleMetadata: Boolean,
    val roleDownload: Boolean,
    val roleLyrics: Boolean,
    val roleEnrichment: Boolean,
    val roleUrlHandler: Boolean,
    val selectedQuality: String?,
    val qualityOptions: List<ExtQualityOption>,
    val settingsFields: List<ExtSettingField>,
    val settingsValues: Map<String, String>,
    val populatedSecretKeys: Set<String>,
    val requiresSignedSession: Boolean = false,
    val sessionAuthenticated: Boolean = false,
) {
    fun supportsMetadata(): Boolean =
        "metadata_provider" in types || "metadata" in types || searchEnabled

    fun supportsStream(): Boolean =
        "download_provider" in types || "download" in types

    fun supportsLyrics(): Boolean =
        "lyrics_provider" in types || "lyrics" in types
}

private data class ExtSnapshotModel(
    val registries: List<ExtRegistryItem> = emptyList(),
    val installed: List<ExtInstalledItem> = emptyList(),
    val streamPriority: List<String> = emptyList(),
    val allowLocalNetwork: Boolean = false,
)

private fun parseSnapshotJson(raw: String): ExtSnapshotModel {
    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ExtSnapshotModel()
    val regsArr = root.optJSONArray("registries") ?: JSONArray()
    val regs = buildList {
        for (i in 0 until regsArr.length()) {
            val url = regsArr.optJSONObject(i)?.optString("url").orEmpty()
            if (url.isNotBlank()) add(ExtRegistryItem(url))
        }
    }
    val priorityArr = root.optJSONArray("streamPriority") ?: JSONArray()
    val streamPriority = buildList {
        for (i in 0 until priorityArr.length()) {
            val id = priorityArr.optString(i)
            if (id.isNotBlank()) add(id)
        }
    }
    val instArr = root.optJSONArray("installed") ?: JSONArray()
    val installed = buildList {
        for (i in 0 until instArr.length()) {
            val obj = instArr.optJSONObject(i) ?: continue
            val manifest = obj.optJSONObject("manifest") ?: JSONObject()
            val typesArr = manifest.optJSONArray("type") ?: JSONArray()
            val types = buildSet {
                for (t in 0 until typesArr.length()) add(typesArr.optString(t))
            }
            val roles = obj.optJSONObject("roles") ?: JSONObject()
            val qArr = manifest.optJSONArray("qualityOptions") ?: JSONArray()
            val qualities = buildList {
                for (q in 0 until qArr.length()) {
                    val qo = qArr.optJSONObject(q) ?: continue
                    add(
                        ExtQualityOption(
                            id = qo.optString("id"),
                            label = qo.optString("label", qo.optString("id")),
                            description = qo.optString("description"),
                        ),
                    )
                }
            }
            val sArr = manifest.optJSONArray("settings") ?: JSONArray()
            val fields = buildList {
                for (s in 0 until sArr.length()) {
                    val so = sArr.optJSONObject(s) ?: continue
                    val optsArr = so.optJSONArray("options") ?: JSONArray()
                    val opts = buildList {
                        for (o in 0 until optsArr.length()) {
                            val ov = optsArr.optString(o)
                            if (ov.isNotBlank()) add(ov)
                        }
                    }
                    add(
                        ExtSettingField(
                            key = so.optString("key"),
                            label = so.optString("label", so.optString("key")),
                            type = so.optString("type", "string"),
                            secret = so.optBoolean("secret", false),
                            action = so.optString("action").takeIf { it.isNotBlank() },
                            options = opts,
                            defaultValue = so.opt("default")?.toString().orEmpty(),
                        ),
                    )
                }
            }
            val sObj = obj.optJSONObject("settings") ?: JSONObject()
            val values = buildMap {
                val keys = sObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, sObj.opt(k)?.toString().orEmpty())
                }
            }
            val secArr = obj.optJSONArray("populatedSecretKeys") ?: JSONArray()
            val secrets = buildSet {
                for (k in 0 until secArr.length()) add(secArr.optString(k))
            }
            add(
                ExtInstalledItem(
                    id = obj.optString("id"),
                    registryEntryId = obj.optString("registryEntryId").takeIf { it.isNotBlank() },
                    sha256 = obj.optString("sha256"),
                    displayName = manifest.optString("displayName").ifBlank { obj.optString("id") },
                    version = manifest.optString("version"),
                    enabled = obj.optBoolean("enabled", true),
                    types = types,
                    searchEnabled = manifest.optJSONObject("searchBehavior")?.optBoolean("enabled", false) == true,
                    urlHandlerEnabled = manifest.optJSONObject("urlHandler")?.optBoolean("enabled", false) == true,
                    roleMetadata = roles.optBoolean("metadata", false),
                    roleDownload = roles.optBoolean("download", false),
                    roleLyrics = roles.optBoolean("lyrics", false),
                    roleEnrichment = roles.optBoolean("enrichment", false),
                    roleUrlHandler = roles.optBoolean("urlHandler", false),
                    selectedQuality = obj.optString("selectedQuality").takeIf { it.isNotBlank() },
                    qualityOptions = qualities,
                    settingsFields = fields,
                    settingsValues = values,
                    populatedSecretKeys = secrets,
                    requiresSignedSession = obj.optBoolean("requiresSignedSession", false),
                    sessionAuthenticated = obj.optBoolean("sessionAuthenticated", false),
                ),
            )
        }
    }
    return ExtSnapshotModel(
        registries = regs,
        installed = installed,
        streamPriority = streamPriority,
        allowLocalNetwork = root.optBoolean("allowLocalNetwork", false),
    )
}

private fun parseCatalogJson(raw: String): List<ExtCatalogItem> {
    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
    val arr = root.optJSONArray("extensions") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val tagsArr = obj.optJSONArray("tags") ?: JSONArray()
            val tags = buildList {
                for (t in 0 until tagsArr.length()) {
                    val v = tagsArr.optString(t)
                    if (v.isNotBlank()) add(v)
                }
            }
            add(
                ExtCatalogItem(
                    id = obj.optString("id"),
                    displayName = obj.optString("display_name")
                        .ifBlank { obj.optString("name") }
                        .ifBlank { obj.optString("id") },
                    version = obj.optString("version"),
                    description = obj.optString("description"),
                    sha256 = obj.optString("sha256"),
                    tags = tags,
                ),
            )
        }
    }
}

private fun findInstalledMatch(
    installed: List<ExtInstalledItem>,
    entry: ExtCatalogItem,
): ExtInstalledItem? = installed.firstOrNull { inst ->
    inst.id.equals(entry.id, ignoreCase = true) ||
        inst.registryEntryId?.equals(entry.id, ignoreCase = true) == true ||
        (entry.sha256.isNotBlank() && inst.sha256.equals(entry.sha256, ignoreCase = true)) ||
        inst.displayName.equals(entry.displayName, ignoreCase = true)
}

@Composable
internal fun ExtensionsCategoryContent(
    gateway: SonataEngineGateway?,
    appLanguage: AppLanguage,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onVerificationRequested: (String, String) -> Unit,
) {
    if (gateway == null) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = remember(appLanguage) { extensionsStrings(appLanguage) }

    var snapshot by remember { mutableStateOf(ExtSnapshotModel()) }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Installed, 1 = Catalog, 2 = Priority, 3 = Logs
    var logs by remember { mutableStateOf<List<ExtLogItem>>(emptyList()) }
    var registryUrlInput by remember { mutableStateOf("") }
    var selectedRegistryUrl by remember { mutableStateOf<String?>(null) }
    var catalog by remember { mutableStateOf<List<ExtCatalogItem>>(emptyList()) }
    var catalogFilter by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    suspend fun reload() {
        runCatching { gateway.extensionsSnapshotJson() }
            .onSuccess { snapshot = parseSnapshotJson(it) }
            .onFailure { errorMsg = it.message }
    }

    suspend fun reloadLogs() {
        runCatching { gateway.extensionsLogsJson() }
            .onSuccess { logs = parseLogsJson(it).asReversed() }
            .onFailure { errorMsg = it.message }
    }

    LaunchedEffect(activeTab) {
        if (activeTab == 3) {
            reloadLogs()
        }
    }

    LaunchedEffect(gateway) {
        reload()
        if (snapshot.installed.isEmpty() && snapshot.registries.isNotEmpty()) {
            activeTab = 1
        }
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            kotlinx.coroutines.delay(5_000L)
            reload()
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            errorMsg = null
            statusMsg = null
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: error(t.unableToReadPackageError)
                gateway.extensionsInstallFromBytesJson(bytes)
            }.onSuccess {
                reload()
                activeTab = 0
                statusMsg = t.packageInstalledStatus
            }.onFailure {
                errorMsg = it.message ?: t.installFailedStatus
            }
            busy = false
        }
    }

    // Modern Segmented Tab Bar
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg)
            .border(1.dp, dividerColor.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val tabs = listOf(
            "${t.tabInstalled} (${snapshot.installed.size})",
            t.tabCatalog,
            t.tabPriority,
            t.tabLogs,
        )
        tabs.forEachIndexed { idx, label ->
            val selected = activeTab == idx
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) primaryText.copy(alpha = 0.14f) else Color.Transparent)
                    .clickable { activeTab = idx }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) primaryText else secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    statusMsg?.let { msg ->
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF4ADE80).copy(alpha = 0.12f))
                .border(1.dp, Color(0xFF4ADE80).copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(text = msg, style = MaterialTheme.typography.bodySmall, color = Color(0xFF4ADE80))
        }
    }

    errorMsg?.let { err ->
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFF87171).copy(alpha = 0.12f))
                .border(1.dp, Color(0xFFF87171).copy(alpha = 0.3f), RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(text = err, style = MaterialTheme.typography.bodySmall, color = Color(0xFFF87171))
        }
    }

    Spacer(Modifier.height(14.dp))

    when (activeTab) {
        0 -> {
            // INSTALLED TAB
            if (snapshot.installed.isEmpty()) {
                SettingsGroup(
                    cardBg = cardBg,
                    dividerColor = dividerColor,
                    header = t.hdrInstalled,
                    secondaryText = secondaryText,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = t.emptyInstalled,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                        FilledTonalButton(onClick = { activeTab = 1 }) {
                            Text(t.tabCatalog)
                        }
                    }
                }
            } else {
                snapshot.installed.forEachIndexed { idx, ext ->
                    if (idx > 0) Spacer(Modifier.height(12.dp))
                    SettingsGroup(
                        cardBg = cardBg,
                        dividerColor = dividerColor,
                        header = if (idx == 0) "${t.hdrInstalled} (${snapshot.installed.size})" else null,
                        secondaryText = secondaryText,
                    ) {
                        ModernInstalledExtensionCard(
                            ext = ext,
                            strings = t,
                            busy = busy,
                            dividerColor = dividerColor,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            onUpdate = { enabled, rolesJson, quality, settingsJson ->
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    runCatching {
                                        gateway.extensionsUpdateConfigJson(
                                            ext.id,
                                            enabled,
                                            rolesJson,
                                            quality,
                                            settingsJson,
                                        )
                                    }.onSuccess { reload() }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onRunAction = { action ->
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    runCatching { gateway.extensionsRunActionJson(ext.id, action) }
                                        .onSuccess { statusMsg = "${ext.displayName}: $it" }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onUninstall = {
                                scope.launch {
                                    busy = true
                                    runCatching { gateway.extensionsUninstallJson(ext.id) }
                                        .onSuccess {
                                            dev.sonata.android.ui.components.ExtensionWebSession.clear(ext.id)
                                            snapshot = parseSnapshotJson(it)
                                        }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onVerifySession = {
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    runCatching { gateway.extensionsStartVerificationJson(ext.id) }
                                        .onSuccess { raw ->
                                            val obj = runCatching { JSONObject(raw) }.getOrNull()
                                            val url = obj?.optString("authUrl").orEmpty()
                                            if (url.isNotBlank()) {
                                                onVerificationRequested(ext.id, url)
                                            } else {
                                                reload()
                                                statusMsg = "${ext.displayName}: ${t.verifiedSession}"
                                            }
                                        }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onClearSession = {
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    runCatching { gateway.extensionsClearSessionJson(ext.id) }
                                        .onSuccess {
                                            dev.sonata.android.ui.components.ExtensionWebSession.clear(ext.id)
                                            snapshot = parseSnapshotJson(it)
                                            statusMsg = "${ext.displayName}: ${t.resetSession}"
                                        }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                        )
                    }
                }
            }
        }

        1 -> {
            // CATALOG / REGISTRY TAB
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                header = t.hdrSources,
                footer = t.subtitle,
                secondaryText = secondaryText,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = registryUrlInput,
                        onValueChange = { registryUrlInput = it },
                        label = { Text(t.registryPlaceholder) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = !busy && registryUrlInput.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val url = registryUrlInput.trim()
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    statusMsg = null
                                    runCatching { gateway.extensionsAddRegistryJson(url, null) }
                                        .onSuccess { raw ->
                                            catalog = parseCatalogJson(raw)
                                            selectedRegistryUrl = url
                                            registryUrlInput = ""
                                            reload()
                                            statusMsg = t.extensionsReadyStatus(catalog.size)
                                        }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                        ) {
                            Text(t.addRegistry)
                        }
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                        ) {
                            Text(t.installPackage)
                        }
                    }

                    HorizontalDivider(color = dividerColor)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(t.allowLocalNetwork, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                            Text(t.allowLocalNetworkSub, style = MaterialTheme.typography.bodySmall, color = secondaryText)
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = snapshot.allowLocalNetwork,
                            onCheckedChange = { allow ->
                                scope.launch {
                                    runCatching { gateway.extensionsSetAllowLocalNetworkJson(allow) }
                                        .onSuccess { snapshot = parseSnapshotJson(it) }
                                        .onFailure { errorMsg = it.message }
                                }
                            },
                        )
                    }
                }
            }

            if (snapshot.registries.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                SettingsGroup(
                    cardBg = cardBg,
                    dividerColor = dividerColor,
                    header = t.hdrRegistries,
                    secondaryText = secondaryText,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        snapshot.registries.forEachIndexed { idx, reg ->
                            if (idx > 0) HorizontalDivider(color = dividerColor)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = reg.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = primaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            errorMsg = null
                                            runCatching { gateway.extensionsFetchRegistryJson(reg.url) }
                                                .onSuccess {
                                                    catalog = parseCatalogJson(it)
                                                    selectedRegistryUrl = reg.url
                                                }
                                                .onFailure { errorMsg = it.message }
                                            busy = false
                                        }
                                    },
                                ) { Text(t.browse) }
                                IconButton(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            runCatching { gateway.extensionsRemoveRegistryJson(reg.url) }
                                                .onSuccess {
                                                    snapshot = parseSnapshotJson(it)
                                                    if (selectedRegistryUrl == reg.url) {
                                                        selectedRegistryUrl = null
                                                        catalog = emptyList()
                                                    }
                                                }
                                                .onFailure { errorMsg = it.message }
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Delete,
                                        contentDescription = t.remove,
                                        tint = secondaryText,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            if (catalog.isNotEmpty() && selectedRegistryUrl != null) {
                val filtered = remember(catalog, catalogFilter) {
                    val q = catalogFilter.trim().lowercase(Locale.ROOT)
                    if (q.isEmpty()) catalog else catalog.filter {
                        it.displayName.lowercase(Locale.ROOT).contains(q) ||
                            it.id.lowercase(Locale.ROOT).contains(q) ||
                            it.description.lowercase(Locale.ROOT).contains(q) ||
                            it.tags.any { tag -> tag.lowercase(Locale.ROOT).contains(q) }
                    }
                }
                SettingsGroup(
                    cardBg = cardBg,
                    dividerColor = dividerColor,
                    header = "${t.hdrCatalog} (${filtered.size})",
                    secondaryText = secondaryText,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = catalogFilter,
                                onValueChange = { catalogFilter = it },
                                placeholder = { Text(t.filterCatalog) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                catalog = emptyList()
                                selectedRegistryUrl = null
                            }) { Text(t.close) }
                        }

                        filtered.forEachIndexed { idx, entry ->
                            if (idx > 0) HorizontalDivider(color = dividerColor)
                            val existing = findInstalledMatch(snapshot.installed, entry)
                            val needsUpdate = existing != null && existing.version != entry.version
                            val isInstalledCurrent = existing != null && !needsUpdate
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = entry.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = primaryText,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(dividerColor.copy(alpha = 0.5f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                text = "v${entry.version}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = secondaryText,
                                            )
                                        }
                                    }
                                    if (entry.description.isNotBlank()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = entry.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = secondaryText,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                if (isInstalledCurrent) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFF4ADE80).copy(alpha = 0.14f))
                                            .border(1.dp, Color(0xFF4ADE80).copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = Color(0xFF4ADE80),
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Text(
                                            text = t.installed,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF4ADE80),
                                        )
                                    }
                                } else {
                                    Button(
                                        enabled = !busy,
                                        onClick = {
                                            val regUrl = selectedRegistryUrl ?: return@Button
                                            scope.launch {
                                                busy = true
                                                errorMsg = null
                                                statusMsg = null
                                                runCatching {
                                                    gateway.extensionsInstallFromRegistryJson(regUrl, entry.id)
                                                }.onSuccess {
                                                    reload()
                                                    statusMsg = "${entry.displayName} v${entry.version} ${t.installed.lowercase()}"
                                                }.onFailure { errorMsg = it.message }
                                                busy = false
                                            }
                                        },
                                    ) {
                                        Text(if (needsUpdate) t.update else t.install)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                SettingsGroup(
                    cardBg = cardBg,
                    dividerColor = dividerColor,
                    header = t.hdrCatalog,
                    secondaryText = secondaryText,
                ) {
                    Text(
                        text = t.emptyCatalog,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                }
            }
        }

        2 -> {
            // PRIORITY TAB (Drag-to-reorder)
            val installedById = remember(snapshot.installed) { snapshot.installed.associateBy { it.id } }
            val streamItems = remember(snapshot.streamPriority, installedById) {
                snapshot.streamPriority.mapNotNull { installedById[it] }
            }
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                header = t.hdrPriority,
                footer = t.priorityHint,
                secondaryText = secondaryText,
            ) {
                if (streamItems.isEmpty()) {
                    Text(
                        text = t.emptyPriority,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                } else {
                    DraggableStreamPriorityList(
                        items = streamItems,
                        strings = t,
                        dividerColor = dividerColor,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        onReorderCommit = { orderedIds ->
                            scope.launch {
                                runCatching { gateway.extensionsSetPriorityJson("stream", orderedIds) }
                                    .onSuccess { snapshot = parseSnapshotJson(it) }
                                    .onFailure { errorMsg = it.message }
                            }
                        },
                    )
                }
            }
        }
        else -> {
            SettingsGroup(
                cardBg = cardBg,
                dividerColor = dividerColor,
                header = t.hdrLogs,
                secondaryText = secondaryText,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { scope.launch { reloadLogs() } },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(t.refreshLogs, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                val text = logs.asReversed().joinToString("\n") { entry ->
                                    val timeStr = java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                                        .format(java.util.Date(entry.timestampMs))
                                    "$timeStr [${entry.level}] [${entry.extId}] ${entry.message}"
                                }
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Sonata Extension Logs", text))
                                statusMsg = t.copiedLogsStatus
                            },
                            enabled = logs.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(t.copyLogs, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    runCatching { gateway.extensionsClearLogs() }
                                    logs = emptyList()
                                }
                            },
                            enabled = logs.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(t.clearLogs, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    if (logs.isEmpty()) {
                        Text(
                            text = t.emptyLogs,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    } else {
                        val fmt = remember { java.text.SimpleDateFormat("HH:mm:ss", Locale.US) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.Black.copy(alpha = 0.25f))
                                .border(1.dp, dividerColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            logs.take(120).forEach { entry ->
                                val lvlColor = when (entry.level.uppercase(Locale.ROOT)) {
                                    "ERROR" -> Color(0xFFF87171)
                                    "WARN" -> Color(0xFFFBBF24)
                                    "DEBUG" -> secondaryText.copy(alpha = 0.7f)
                                    else -> primaryText.copy(alpha = 0.9f)
                                }
                                val ts = if (entry.timestampMs > 0L) fmt.format(java.util.Date(entry.timestampMs)) else "--:--:--"
                                Text(
                                    text = "$ts [${entry.level}] [${entry.extId}] ${entry.message}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    ),
                                    color = lvlColor,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraggableStreamPriorityList(
    items: List<ExtInstalledItem>,
    strings: ExtStrings,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onReorderCommit: (List<String>) -> Unit,
) {
    var localOrder by remember(items) { mutableStateOf(items) }
    var draggingIdx by remember { mutableIntStateOf(-1) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val rowHeightPx = with(LocalDensity.current) { 58.dp.toPx() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        localOrder.forEachIndexed { idx, item ->
            val isDragging = draggingIdx == idx
            if (idx > 0) HorizontalDivider(color = dividerColor.copy(alpha = 0.5f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .zIndex(if (isDragging) 2f else 0f)
                    .graphicsLayer {
                        translationY = if (isDragging) dragOffsetY else 0f
                        scaleX = if (isDragging) 1.02f else 1f
                        scaleY = if (isDragging) 1.02f else 1f
                    }
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isDragging) primaryText.copy(alpha = 0.08f) else Color.Transparent)
                    .padding(horizontal = 6.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(primaryText.copy(alpha = 0.10f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${idx + 1}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = primaryText,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = primaryText,
                    )
                    Text(
                        text = if (item.enabled && item.roleDownload) strings.statusActive else strings.statusDisabled,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .pointerInput(localOrder.size) {
                            detectVerticalDragGestures(
                                onDragStart = {
                                    draggingIdx = localOrder.indexOfFirst { it.id == item.id }
                                    dragOffsetY = 0f
                                },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    if (draggingIdx < 0) return@detectVerticalDragGestures
                                    dragOffsetY += dragAmount
                                    val steps = (dragOffsetY / rowHeightPx).roundToInt()
                                    if (steps != 0) {
                                        val target = (draggingIdx + steps).coerceIn(0, localOrder.lastIndex)
                                        if (target != draggingIdx) {
                                            val mutable = localOrder.toMutableList()
                                            val moved = mutable.removeAt(draggingIdx)
                                            mutable.add(target, moved)
                                            localOrder = mutable
                                            dragOffsetY -= (target - draggingIdx) * rowHeightPx
                                            draggingIdx = target
                                        }
                                    }
                                },
                                onDragEnd = {
                                    draggingIdx = -1
                                    dragOffsetY = 0f
                                    onReorderCommit(localOrder.map { it.id })
                                },
                                onDragCancel = {
                                    draggingIdx = -1
                                    dragOffsetY = 0f
                                    localOrder = items
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Menu,
                        contentDescription = strings.dragToReorderCd,
                        tint = secondaryText,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModernInstalledExtensionCard(
    ext: ExtInstalledItem,
    strings: ExtStrings,
    busy: Boolean,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdate: (Boolean, String, String?, String) -> Unit,
    onRunAction: (String) -> Unit,
    onUninstall: () -> Unit,
    onVerifySession: () -> Unit,
    onClearSession: () -> Unit,
) {
    var expanded by remember(ext.id) { mutableStateOf(false) }
    var overflowExpanded by remember(ext.id) { mutableStateOf(false) }
    var qualityDropdownOpen by remember(ext.id) { mutableStateOf(false) }

    fun rolesJson(
        metadata: Boolean = ext.roleMetadata,
        download: Boolean = ext.roleDownload,
        lyrics: Boolean = ext.roleLyrics,
        enrichment: Boolean = ext.roleEnrichment,
        urlHandler: Boolean = ext.roleUrlHandler,
    ): String = JSONObject().apply {
        put("metadata", metadata)
        put("download", download)
        put("lyrics", lyrics)
        put("enrichment", enrichment)
        put("urlHandler", urlHandler)
    }.toString()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Compact header row (tap to expand/collapse)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = ext.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryText,
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(dividerColor.copy(alpha = 0.5f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "v${ext.version}",
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                    }
                }
                if (ext.requiresSignedSession) {
                    Spacer(Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val badgeColor = if (ext.sessionAuthenticated) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                        Icon(
                            imageVector = if (ext.sessionAuthenticated) Icons.Rounded.CheckCircle else Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = badgeColor,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = if (ext.sessionAuthenticated) strings.verifiedSession else strings.verifyRequired,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                        )
                    }
                }
            }

            if (ext.requiresSignedSession && !ext.sessionAuthenticated) {
                FilledTonalButton(
                    enabled = !busy,
                    onClick = onVerifySession,
                ) {
                    Text(strings.verifyAction, style = MaterialTheme.typography.labelMedium)
                }
            }

            Switch(
                checked = ext.enabled,
                enabled = !busy,
                onCheckedChange = { onUpdate(it, rolesJson(), ext.selectedQuality, "{}") },
            )

            Box {
                IconButton(onClick = { overflowExpanded = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = strings.moreOptionsCd,
                        tint = secondaryText,
                    )
                }
                DropdownMenu(
                    expanded = overflowExpanded,
                    onDismissRequest = { overflowExpanded = false },
                ) {
                    if (ext.requiresSignedSession) {
                        DropdownMenuItem(
                            text = { Text(if (ext.sessionAuthenticated) strings.reverifyAction else strings.verifyAction) },
                            onClick = {
                                overflowExpanded = false
                                onVerifySession()
                            },
                        )
                        if (ext.sessionAuthenticated) {
                            DropdownMenuItem(
                                text = { Text(strings.resetSession) },
                                onClick = {
                                    overflowExpanded = false
                                    onClearSession()
                                },
                            )
                        }
                    }
                    DropdownMenuItem(
                        text = { Text(strings.remove, color = Color(0xFFF87171)) },
                        onClick = {
                            overflowExpanded = false
                            onUninstall()
                        },
                    )
                }
            }

            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = secondaryText,
            )
        }

        // Collapsible details: Quality Dropdown, Roles, Dynamic Settings
        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = dividerColor)

                // Modern Stream Quality Dropdown
                if (ext.qualityOptions.isNotEmpty()) {
                    val active = ext.qualityOptions.find { it.id == ext.selectedQuality } ?: ext.qualityOptions.first()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(strings.streamQuality, style = MaterialTheme.typography.labelMedium, color = secondaryText)
                        Box {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(1.dp, dividerColor, RoundedCornerShape(10.dp))
                                    .clickable(enabled = !busy) { qualityDropdownOpen = true }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(active.label, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                                    if (active.description.isNotBlank()) {
                                        Text(
                                            active.description,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = secondaryText,
                                )
                            }
                            DropdownMenu(
                                expanded = qualityDropdownOpen,
                                onDismissRequest = { qualityDropdownOpen = false },
                            ) {
                                ext.qualityOptions.forEach { opt ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(opt.label, fontWeight = if (opt.id == active.id) FontWeight.SemiBold else FontWeight.Normal)
                                                if (opt.description.isNotBlank()) {
                                                    Text(opt.description, style = MaterialTheme.typography.labelSmall, color = secondaryText)
                                                }
                                            }
                                        },
                                        onClick = {
                                            qualityDropdownOpen = false
                                            onUpdate(ext.enabled, rolesJson(), opt.id, "{}")
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = dividerColor)
                }

                if (ext.supportsMetadata()) {
                    RoleToggleRow(strings.roleMetadata, ext.roleMetadata, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, rolesJson(metadata = it), ext.selectedQuality, "{}")
                    }
                }
                if (ext.supportsStream()) {
                    RoleToggleRow(strings.roleStream, ext.roleDownload, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, rolesJson(download = it), ext.selectedQuality, "{}")
                    }
                }
                if (ext.supportsLyrics()) {
                    RoleToggleRow(strings.roleLyrics, ext.roleLyrics, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, rolesJson(lyrics = it), ext.selectedQuality, "{}")
                    }
                }
                if (ext.supportsMetadata() || ext.supportsStream()) {
                    RoleToggleRow(strings.roleEnrichment, ext.roleEnrichment, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, rolesJson(enrichment = it), ext.selectedQuality, "{}")
                    }
                }
                if (ext.urlHandlerEnabled) {
                    RoleToggleRow(strings.roleUrlHandler, ext.roleUrlHandler, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, rolesJson(urlHandler = it), ext.selectedQuality, "{}")
                    }
                }

                if (ext.settingsFields.isNotEmpty()) {
                    HorizontalDivider(color = dividerColor)
                    ext.settingsFields.forEach { field ->
                        if (field.type == "button" && field.action != null) {
                            OutlinedButton(
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { onRunAction(field.action) },
                            ) {
                                Text(field.label)
                            }
                        } else if (field.type == "select" && field.options.isNotEmpty()) {
                            var selectOpen by remember(ext.id, field.key) { mutableStateOf(false) }
                            val currentVal = ext.settingsValues[field.key]?.ifBlank { null }
                                ?: field.defaultValue.ifBlank { field.options.first() }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(field.label, style = MaterialTheme.typography.labelMedium, color = secondaryText)
                                Box {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .border(1.dp, dividerColor, RoundedCornerShape(10.dp))
                                            .clickable(enabled = !busy) { selectOpen = true }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(currentVal, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = secondaryText)
                                    }
                                    DropdownMenu(
                                        expanded = selectOpen,
                                        onDismissRequest = { selectOpen = false },
                                    ) {
                                        field.options.forEach { opt ->
                                            DropdownMenuItem(
                                                text = { Text(opt) },
                                                onClick = {
                                                    selectOpen = false
                                                    val patch = JSONObject().apply { put(field.key, opt) }.toString()
                                                    onUpdate(ext.enabled, rolesJson(), ext.selectedQuality, patch)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            var draft by remember(ext.id, field.key) {
                                mutableStateOf(ext.settingsValues[field.key] ?: field.defaultValue)
                            }
                            val savedSecret = field.secret && field.key in ext.populatedSecretKeys
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = draft,
                                    onValueChange = { draft = it },
                                    label = {
                                        Text(if (savedSecret) "${field.label} (${strings.savedTag})" else field.label)
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp),
                                    visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        val patch = JSONObject().apply { put(field.key, draft) }.toString()
                                        onUpdate(ext.enabled, rolesJson(), ext.selectedQuality, patch)
                                    },
                                ) { Text(strings.save) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    primaryText: Color,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = primaryText)
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}
