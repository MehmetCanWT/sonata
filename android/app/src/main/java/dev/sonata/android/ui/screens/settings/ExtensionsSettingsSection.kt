/*
 * Modern full-screen Extensions manager for Sonata Android Settings.
 * Features tabbed Installed / Catalog / Priority sections, accurate installed detection
 * (matching manifest ID, registry entry ID, and SHA-256), collapsible extension cards,
 * Material 3 dropdown menus for quality & select settings, drag-to-reorder stream priority,
 * and in-app WebView session verification.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.components.DragHandleSide
import dev.sonata.android.ui.components.ReorderableColumn
import dev.sonata.android.viewmodel.ExtensionSessionCoordinator
import dev.sonata.android.viewmodel.asDisplayString
import dev.sonata.android.viewmodel.settingDisplayValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidExtensionCatalogEntry
import uniffi.sonata_android.AndroidExtensionRoleKind
import uniffi.sonata_android.AndroidExtensionRoles
import uniffi.sonata_android.AndroidExtensionSettingEntry
import uniffi.sonata_android.AndroidExtensionSettingValue
import uniffi.sonata_android.AndroidInstalledExtension
import java.util.Locale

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

private fun findInstalledMatch(
    installed: List<AndroidInstalledExtension>,
    entry: AndroidExtensionCatalogEntry,
): AndroidInstalledExtension? = installed.firstOrNull { inst ->
    inst.id.equals(entry.id, ignoreCase = true) ||
        inst.registryEntryId?.equals(entry.id, ignoreCase = true) == true ||
        (entry.sha256.isNotBlank() && inst.sha256.equals(entry.sha256, ignoreCase = true)) ||
        inst.displayName.equals(entry.displayName, ignoreCase = true)
}

@Composable
internal fun ExtensionsCategoryContent(
    coordinator: ExtensionSessionCoordinator?,
    appLanguage: AppLanguage,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onVerificationRequested: (String, String) -> Unit,
    onDraggingChanged: (Boolean) -> Unit = {},
) {
    if (coordinator == null) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = remember(appLanguage) { extensionsStrings(appLanguage) }

    val snapshot by coordinator.snapshot.collectAsStateWithLifecycle()
    val logs by coordinator.logs.collectAsStateWithLifecycle()
    val displayLogs = remember(logs) { logs.asReversed() }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Installed, 1 = Catalog, 2 = Priority, 3 = Logs
    var registryUrlInput by remember { mutableStateOf("") }
    var selectedRegistryUrl by remember { mutableStateOf<String?>(null) }
    var catalog by remember { mutableStateOf<List<AndroidExtensionCatalogEntry>>(emptyList()) }
    var catalogFilter by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var isDraggingPriority by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { onDraggingChanged(false) }
    }
    suspend fun reload() {
        coordinator.refreshSnapshot()
            .onFailure { errorMsg = it.message }
    }

    suspend fun reloadLogs() {
        coordinator.refreshLogs()
            .onFailure { errorMsg = it.message }
    }

    LaunchedEffect(activeTab) {
        if (activeTab == 3) {
            reloadLogs()
        }
    }

    LaunchedEffect(coordinator) {
        reload()
        val snap = coordinator.snapshot.value
        if (snap.installed.isEmpty() && snap.registries.isNotEmpty()) {
            activeTab = 1
        }
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            kotlinx.coroutines.delay(5_000L)
            if (!isDraggingPriority) {
                reload()
            }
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
                coordinator.installFromBytes(bytes).getOrThrow()
            }.onSuccess {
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
                            onUpdate = { enabled, roles, quality, settings ->
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    coordinator.updateConfig(
                                        extId = ext.id,
                                        enabled = enabled,
                                        roles = roles,
                                        selectedQuality = quality,
                                        settings = settings,
                                    ).onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onRunAction = { action ->
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    coordinator.runAction(ext.id, action)
                                        .onSuccess { statusMsg = "${ext.displayName}: ${it.summary}" }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onUninstall = {
                                scope.launch {
                                    busy = true
                                    coordinator.uninstall(ext.id)
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                            onVerifySession = {
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    coordinator.startVerification(ext.id)
                                        .onSuccess { pending ->
                                            val url = pending?.authUrl.orEmpty()
                                            if (url.isNotBlank()) {
                                                onVerificationRequested(ext.id, url)
                                            } else {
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
                                    coordinator.clearSession(ext.id)
                                        .onSuccess {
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
                                    coordinator.addRegistry(url, null)
                                        .onSuccess { fetched ->
                                            catalog = fetched.extensions
                                            selectedRegistryUrl = url
                                            registryUrlInput = ""
                                            statusMsg = t.extensionsReadyStatus(catalog.size)
                                        }
                                        .onFailure { errorMsg = it.message }
                                    busy = false
                                }
                            },
                        ) {
                            Text(t.addRegistry, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                        ) {
                            Text(t.installPackage, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                                    coordinator.setAllowLocalNetwork(allow)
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
                                            coordinator.fetchRegistry(reg.url)
                                                .onSuccess { fetched ->
                                                    catalog = fetched.extensions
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
                                            coordinator.removeRegistry(reg.url)
                                                .onSuccess {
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
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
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
                                                coordinator.installFromRegistry(regUrl, entry.id)
                                                    .onSuccess {
                                                        statusMsg = "${entry.displayName} v${entry.version} ${t.installed.lowercase()}"
                                                    }
                                                    .onFailure { errorMsg = it.message }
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
                        onDraggingChanged = { dragging ->
                            isDraggingPriority = dragging
                            onDraggingChanged(dragging)
                        },
                        onReorderCommit = { orderedIds ->
                            scope.launch {
                                coordinator.setPriority(AndroidExtensionRoleKind.STREAM, orderedIds)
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
                                val text = logs.joinToString("\n") { entry ->
                                    val timeStr = java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                                        .format(java.util.Date(entry.timestampMs.toLong()))
                                    "$timeStr [${entry.level}] [${entry.extId}] ${entry.message}"
                                }
                                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Sonata Extension Logs", text))
                                statusMsg = t.copiedLogsStatus
                            },
                            enabled = displayLogs.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(t.copyLogs, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    coordinator.clearLogs()
                                        .onFailure { errorMsg = it.message }
                                }
                            },
                            enabled = displayLogs.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(t.clearLogs, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    if (displayLogs.isEmpty()) {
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
                            displayLogs.take(120).forEach { entry ->
                                val lvlColor = when (entry.level.uppercase(Locale.ROOT)) {
                                    "ERROR" -> Color(0xFFF87171)
                                    "WARN" -> Color(0xFFFBBF24)
                                    "DEBUG" -> secondaryText.copy(alpha = 0.7f)
                                    else -> primaryText.copy(alpha = 0.9f)
                                }
                                val ts = if (entry.timestampMs > 0uL) fmt.format(java.util.Date(entry.timestampMs.toLong())) else "--:--:--"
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
    items: List<AndroidInstalledExtension>,
    strings: ExtStrings,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onDraggingChanged: (Boolean) -> Unit,
    onReorderCommit: (List<String>) -> Unit,
) {
    ReorderableColumn(
        items = items,
        itemKey = { it.id },
        onReorderCommit = { ordered -> onReorderCommit(ordered.map { it.id }) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        itemSpacing = 6.dp,
        handleSide = DragHandleSide.End,
        handleZoneWidth = 64.dp,
        onDraggingChanged = onDraggingChanged,
    ) { idx, item, isDragging ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (isDragging) primaryText.copy(alpha = 0.12f) else primaryText.copy(alpha = 0.04f))
                .border(
                    width = if (isDragging) 1.dp else 0.75.dp,
                    color = if (isDragging) primaryText.copy(alpha = 0.36f) else dividerColor.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(12.dp),
                )
                .padding(horizontal = 10.dp, vertical = 12.dp),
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (item.enabled && item.roles.download) strings.statusActive else strings.statusDisabled,
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.DragHandle,
                    contentDescription = strings.dragToReorderCd,
                    tint = if (isDragging) primaryText else secondaryText,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun ModernInstalledExtensionCard(
    ext: AndroidInstalledExtension,
    strings: ExtStrings,
    busy: Boolean,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdate: (Boolean, AndroidExtensionRoles, String?, List<AndroidExtensionSettingEntry>) -> Unit,
    onRunAction: (String) -> Unit,
    onUninstall: () -> Unit,
    onVerifySession: () -> Unit,
    onClearSession: () -> Unit,
) {
    var expanded by remember(ext.id) { mutableStateOf(false) }
    var overflowExpanded by remember(ext.id) { mutableStateOf(false) }
    var qualityDropdownOpen by remember(ext.id) { mutableStateOf(false) }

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
                onCheckedChange = { onUpdate(it, ext.roles, ext.selectedQuality, emptyList()) },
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
                                            onUpdate(ext.enabled, ext.roles, opt.id, emptyList())
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = dividerColor)
                }

                if (ext.supportsMetadata) {
                    RoleToggleRow(strings.roleMetadata, ext.roles.metadata, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, ext.roles.copy(metadata = it), ext.selectedQuality, emptyList())
                    }
                }
                if (ext.supportsDownload) {
                    RoleToggleRow(strings.roleStream, ext.roles.download, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, ext.roles.copy(download = it), ext.selectedQuality, emptyList())
                    }
                }
                if (ext.supportsLyrics) {
                    RoleToggleRow(strings.roleLyrics, ext.roles.lyrics, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, ext.roles.copy(lyrics = it), ext.selectedQuality, emptyList())
                    }
                }
                if (ext.supportsMetadata || ext.supportsDownload) {
                    RoleToggleRow(strings.roleEnrichment, ext.roles.enrichment, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, ext.roles.copy(enrichment = it), ext.selectedQuality, emptyList())
                    }
                }
                if (ext.urlHandlerEnabled) {
                    RoleToggleRow(strings.roleUrlHandler, ext.roles.urlHandler, ext.enabled && !busy, primaryText) {
                        onUpdate(ext.enabled, ext.roles.copy(urlHandler = it), ext.selectedQuality, emptyList())
                    }
                }

                if (ext.settingsFields.isNotEmpty()) {
                    HorizontalDivider(color = dividerColor)
                    ext.settingsFields.forEach { field ->
                        if (field.fieldType == "button" && field.action != null) {
                            OutlinedButton(
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { onRunAction(field.action!!) },
                            ) {
                                Text(field.label)
                            }
                        } else if (field.fieldType == "select" && field.options.isNotEmpty()) {
                            var selectOpen by remember(ext.id, field.key) { mutableStateOf(false) }
                            val currentVal = ext.settingDisplayValue(field.key)?.ifBlank { null }
                                ?: field.defaultValue?.asDisplayString()?.ifBlank { null }
                                ?: field.options.first()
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
                                                    val patch = listOf(
                                                        AndroidExtensionSettingEntry(
                                                            key = field.key,
                                                            value = AndroidExtensionSettingValue.String(opt),
                                                        ),
                                                    )
                                                    onUpdate(ext.enabled, ext.roles, ext.selectedQuality, patch)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            var draft by remember(ext.id, field.key) {
                                mutableStateOf(
                                    ext.settingDisplayValue(field.key)
                                        ?: field.defaultValue?.asDisplayString().orEmpty(),
                                )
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
                                        val patch = listOf(
                                            AndroidExtensionSettingEntry(
                                                key = field.key,
                                                value = AndroidExtensionSettingValue.String(draft),
                                            ),
                                        )
                                        onUpdate(ext.enabled, ext.roles, ext.selectedQuality, patch)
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
