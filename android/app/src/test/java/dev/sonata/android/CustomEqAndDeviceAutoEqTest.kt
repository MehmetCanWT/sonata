package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import dev.sonata.android.data.CustomEqPreset
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomEqAndDeviceAutoEqTest {

    private class InMemorySharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = values?.toSet()
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    pending.remove(key)
                    removals.add(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                pending.clear()
                removals.clear()
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakePreferencesContext(
        private val prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun sanitizeCustomEqPresetNameEnforcesLengthAndReservedBuiltins() {
        assertNull(SonataPreferences.sanitizeCustomEqPresetName(""))
        assertNull(SonataPreferences.sanitizeCustomEqPresetName("   \t  "))
        assertNull(SonataPreferences.sanitizeCustomEqPresetName("a".repeat(49)))
        assertEquals("a".repeat(48), SonataPreferences.sanitizeCustomEqPresetName("  ${"a".repeat(48)}  "))
        assertEquals("Warm Studio", SonataPreferences.sanitizeCustomEqPresetName("  Warm Studio  "))

        val reserved = listOf(
            "Flat",
            "flat",
            "BASS BOOST",
            "Vocal",
            "acoustic",
            "Electronic",
            "late night",
            "Custom",
            "CUSTOM",
        )
        for (name in reserved) {
            assertNull("Reserved name '$name' must be rejected", SonataPreferences.sanitizeCustomEqPresetName(name))
        }
    }

    @Test
    fun saveAndDeleteCustomPresetUpsertsAndPrunesStaleDeviceBindings() {
        val initial = SonataSettingsState(eqEnabled = true)
        val saved = SonataPreferences.saveCustomEqPreset(
            state = initial,
            name = "  Studio Warm  ",
            bandsDb = listOf(3.0f, 1.5f, -0.5f, 2.0f, 20.0f, 0f, -1.0f, 2.5f, 4.0f, 1.0f),
        )
        assertNotNull(saved)
        val withPreset = saved!!
        assertEquals("Studio Warm", withPreset.eqPreset)
        assertEquals(
            listOf(3.0f, 1.5f, -0.5f, 2.0f, 12.0f, 0f, -1.0f, 2.5f, 4.0f, 1.0f),
            withPreset.eqBandsDb,
        )
        assertEquals(1, withPreset.customEqPresets.size)
        assertEquals(
            listOf(3.0f, 1.5f, -0.5f, 2.0f, 12.0f, 0f, -1.0f, 2.5f, 4.0f, 1.0f),
            SonataPreferences.resolveEqPresetBands(withPreset, "studio warm"),
        )

        // Rejected reserved name returns null.
        assertNull(
            SonataPreferences.saveCustomEqPreset(
                withPreset,
                "Bass Boost",
                listOf(1f, 2f, 3f, 4f, 5f, 0f, 0f, 0f, 0f, 0f),
            ),
        )

        // Case-insensitive overwrite updates existing entry rather than duplicating.
        val updated = SonataPreferences.saveCustomEqPreset(
            state = withPreset,
            name = "studio warm",
            bandsDb = listOf(4.0f, 0f, 0f, 1f, 2f, 0f, 0f, 0f, 0f, 0f),
        )!!
        assertEquals(1, updated.customEqPresets.size)
        assertEquals("studio warm", updated.customEqPresets.first().name)

        // Bind two devices: one to the custom preset, one to a built-in preset.
        val bound = SonataPreferences.setDeviceEqProfile(
            state = SonataPreferences.setDeviceEqProfile(updated, "bt:headphones", "studio warm"),
            deviceId = "speaker",
            presetName = "Flat",
        )
        assertEquals(
            mapOf("bt:headphones" to "studio warm", "speaker" to "Flat"),
            bound.deviceEqProfiles,
        )

        // Deleting the custom preset prunes the stale device binding and falls back active preset to Custom.
        val afterDelete = SonataPreferences.deleteCustomEqPreset(bound, "STUDIO WARM")
        assertTrue(afterDelete.customEqPresets.isEmpty())
        assertEquals(mapOf("speaker" to "Flat"), afterDelete.deviceEqProfiles)
        assertEquals("Custom", afterDelete.eqPreset)
    }

    @Test
    fun resolveAutoEqForDeviceHandlesFlatDisabledAndNonFlatEnabled() {
        val custom = CustomEqPreset("Desk Reference", listOf(-1f, 0f, 2f, 3f, 1f, 0f, 0f, 0f, 0f, 0f))
        val state = SonataSettingsState(
            deviceAutoEqEnabled = true,
            customEqPresets = listOf(custom),
            deviceEqProfiles = mapOf(
                "speaker" to "Flat",
                "bt:xm5" to "desk reference",
                "usb:dac" to "Bass Boost",
            ),
        )

        val speakerRes = SonataPreferences.resolveAutoEqForDevice(state, "speaker")
        assertNotNull(speakerRes)
        assertFalse(speakerRes!!.eqEnabled)
        assertEquals("Flat", speakerRes.presetName)
        assertEquals(List(10) { 0f }, speakerRes.bandsDb)

        val btRes = SonataPreferences.resolveAutoEqForDevice(state, "bt:xm5")
        assertNotNull(btRes)
        assertTrue(btRes!!.eqEnabled)
        assertEquals("Desk Reference", btRes.presetName)
        assertEquals(listOf(-1f, 0f, 2f, 3f, 1f, 0f, 0f, 0f, 0f, 0f), btRes.bandsDb)

        val usbRes = SonataPreferences.resolveAutoEqForDevice(state, "usb:dac")
        assertNotNull(usbRes)
        assertTrue(usbRes!!.eqEnabled)
        assertEquals("Bass Boost", usbRes.presetName)

        assertNull(SonataPreferences.resolveAutoEqForDevice(state, "wired"))
        assertNull(SonataPreferences.resolveAutoEqForDevice(state.copy(deviceAutoEqEnabled = false), "bt:xm5"))
    }

    @Test
    fun preferencesAndBackupJsonRoundTripCustomEqAndDeviceProfilesCredentialFree() {
        val store = InMemorySharedPreferences()
        val prefs = SonataPreferences(FakePreferencesContext(store))
        prefs.ensureLoadedState()
        prefs.update { current ->
            val withPreset = SonataPreferences.saveCustomEqPreset(
                current,
                "Late Commute",
                listOf(2.5f, 1.0f, 0f, 1.5f, -1.0f),
            )!!
            val withDevices = SonataPreferences.setDeviceEqProfile(withPreset, "bt:buds", "Late Commute")
            SonataPreferences.setDeviceEqProfile(withDevices, "speaker", "Flat")
                .copy(deviceAutoEqEnabled = false)
        }

        val reloaded = SonataPreferences(FakePreferencesContext(store)).ensureLoadedState()
        assertFalse(reloaded.deviceAutoEqEnabled)
        assertEquals(1, reloaded.customEqPresets.size)
        assertEquals("Late Commute", reloaded.customEqPresets.first().name)
        assertEquals(
            mapOf("bt:buds" to "Late Commute", "speaker" to "Flat"),
            reloaded.deviceEqProfiles,
        )

        val backupJson = prefs.exportBackupJson()
        val lowered = backupJson.lowercase()
        for (forbidden in listOf("cookie", "sapisid", "sp_dc", "authorization", "bearer", "password", "secret", "token")) {
            assertFalse("Backup JSON must not contain '$forbidden'", lowered.contains(forbidden))
        }

        val restoredPrefs = SonataPreferences(FakePreferencesContext())
        assertTrue(restoredPrefs.importBackupJson(backupJson))
        val restored = restoredPrefs.state.value
        assertFalse(restored.deviceAutoEqEnabled)
        assertEquals(reloaded.customEqPresets, restored.customEqPresets)
        assertEquals(reloaded.deviceEqProfiles, restored.deviceEqProfiles)
    }

    @Test
    fun classifyActiveOutputDevicePrioritizesBluetoothOverUsbOverWiredOverSpeaker() {
        val speaker = RawOutputDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Built-in Speaker", "")
        val wired = RawOutputDevice(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "Wired Jack", "")
        val usb = RawOutputDevice(AudioDeviceInfo.TYPE_USB_HEADSET, "FiiO KA3", "usb-1")
        val ble = RawOutputDevice(AudioDeviceInfo.TYPE_BLE_HEADSET, "Galaxy Buds 3", "AA:BB:CC:DD:EE:FF")
        val a2dp = RawOutputDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "WH-1000XM5", "11:22:33:44:55:66")

        val btResult = classifyActiveOutputDevice(listOf(speaker, wired, usb, a2dp))
        assertEquals(OutputDeviceKind.BLUETOOTH, btResult.kind)
        assertEquals("bt:wh-1000xm5", btResult.id)
        assertEquals("WH-1000XM5", btResult.label)

        val bleResult = classifyActiveOutputDevice(listOf(speaker, wired, usb, ble))
        assertEquals(OutputDeviceKind.BLUETOOTH, bleResult.kind)
        assertEquals("bt:galaxy_buds_3", bleResult.id)

        val usbResult = classifyActiveOutputDevice(listOf(speaker, wired, usb))
        assertEquals(OutputDeviceKind.USB, usbResult.kind)
        assertEquals("usb:fiio_ka3", usbResult.id)

        val wiredResult = classifyActiveOutputDevice(listOf(speaker, wired))
        assertEquals(OutputDeviceKind.WIRED, wiredResult.kind)
        assertEquals("wired", wiredResult.id)

        val speakerResult = classifyActiveOutputDevice(listOf(speaker))
        assertEquals(OutputDeviceKind.SPEAKER, speakerResult.kind)
        assertEquals("speaker", speakerResult.id)

        val fallback = classifyActiveOutputDevice(emptyList())
        assertEquals(OutputDeviceKind.SPEAKER, fallback.kind)
        assertEquals("speaker", fallback.id)

        val trSpeaker = classifyActiveOutputDevice(emptyList(), TurkishSonataStrings)
        assertEquals(TurkishSonataStrings.eqDeviceKindSpeaker, trSpeaker.label)
        val ruBt = classifyActiveOutputDevice(
            listOf(RawOutputDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "", "")),
            RussianSonataStrings,
        )
        assertEquals(RussianSonataStrings.eqDeviceLabelBluetoothAudio, ruBt.label)
        val trWired = classifyActiveOutputDevice(
            listOf(RawOutputDevice(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "", "")),
            TurkishSonataStrings,
        )
        assertEquals(TurkishSonataStrings.eqDeviceLabelWiredHeadphones, trWired.label)
    }

    @Test
    fun allLanguagesProvideNonEmptyCustomEqAndDeviceAutoEqStrings() {
        for (strings in listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings)) {
            assertTrue(strings.eqCustomPresets.isNotBlank())
            assertTrue(strings.eqSavePreset.isNotBlank())
            assertTrue(strings.eqSavePresetTitle.isNotBlank())
            assertTrue(strings.eqPresetNamePlaceholder.isNotBlank())
            assertTrue(strings.eqPresetNameHint.isNotBlank())
            assertTrue(strings.eqPresetNameReservedError.isNotBlank())
            assertTrue(strings.eqPresetNameTooLongError.isNotBlank())
            assertTrue(strings.eqDeletePreset.isNotBlank())
            assertTrue(strings.eqAutoPerDevice.isNotBlank())
            assertTrue(strings.eqAutoPerDeviceDesc.isNotBlank())
            assertTrue(strings.eqActiveOutputDevice.isNotBlank())
            assertTrue(strings.eqDeviceBindingAction.isNotBlank())
            assertTrue(strings.eqDeviceNoPreset.isNotBlank())
            assertTrue(strings.eqSavedDeviceBindings.isNotBlank())
            assertTrue(strings.eqUnbindDevice.isNotBlank())
            assertTrue(strings.eqDeviceKindBluetooth.isNotBlank())
            assertTrue(strings.eqDeviceKindUsb.isNotBlank())
            assertTrue(strings.eqDeviceKindWired.isNotBlank())
            assertTrue(strings.eqDeviceKindSpeaker.isNotBlank())
            assertTrue(strings.eqDeviceKindOther.isNotBlank())
            assertTrue(strings.eqDeviceLabelBluetoothAudio.isNotBlank())
            assertTrue(strings.eqDeviceLabelUsbAudio.isNotBlank())
            assertTrue(strings.eqDeviceLabelWiredHeadphones.isNotBlank())
            assertTrue(strings.unknownArtist.isNotBlank())
            assertTrue(strings.unknownAlbum.isNotBlank())
            assertTrue(strings.unknownTrack.isNotBlank())
        }
    }
}
