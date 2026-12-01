package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.SonataDownloadManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AutoDownloadLikedOwnershipTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = null
            }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                pending.forEach { (k, v) ->
                    if (v == null) map.remove(k) else map[k] = v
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

    private class FakeOwnershipContext : ContextWrapper(null) {
        private val stores = HashMap<String, InMemorySharedPreferences>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            stores.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
    }

    private fun seedRecord(
        ctx: FakeOwnershipContext,
        files: MutableList<File>,
        videoId: String,
        collectionId: String?,
        manualDownload: Boolean,
        syncedCollectionIds: Set<String>,
        explicitLegacyFormat: Boolean = false,
    ): File {
        val tempFile = Files.createTempFile("sonata_dl_test_", ".m4a").toFile()
        tempFile.writeText("test-audio-bytes-$videoId")
        files.add(tempFile)

        val prefs = ctx.getSharedPreferences("sonata_downloads", 0)
        val existingRaw = prefs.getString("downloaded_records_v1", null)
        val arr = if (existingRaw != null) JSONArray(existingRaw) else JSONArray()
        arr.put(
            JSONObject().apply {
                put("videoId", videoId)
                put("title", "Test Song $videoId")
                put("artist", "Test Artist")
                put("durationSecs", 180L)
                put("localUri", tempFile.absolutePath)
                put("fileSizeBytes", tempFile.length())
                put("downloadedAtMs", 1_000L)
                put("codec", "OPUS")
                if (collectionId != null) put("collectionId", collectionId)
                if (!explicitLegacyFormat) {
                    put("manualDownload", manualDownload)
                    if (syncedCollectionIds.isNotEmpty()) {
                        put("syncedCollectionIds", JSONArray(syncedCollectionIds.sorted()))
                    }
                }
            },
        )
        prefs.edit().putString("downloaded_records_v1", arr.toString()).commit()
        return tempFile
    }

    @Test
    fun `unliking deletes track downloaded solely for liked music`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            val audioFile = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-1",
                collectionId = "VLLM",
                manualDownload = false,
                syncedCollectionIds = setOf("VLLM"),
            )
            val dm = SonataDownloadManager(ctx)

            val pruned = dm.detachCollectionAndPruneIfOrphaned("test-track-1", "VLLM")

            assertTrue(pruned)
            assertFalse(audioFile.exists())
            assertTrue(dm.downloads.value.none { it.videoId == "test-track-1" })
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `unliking preserves track also downloaded via another playlist`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            val audioFile = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-2",
                collectionId = "VLLM",
                manualDownload = false,
                syncedCollectionIds = setOf("VLLM", "PL_TEST_1"),
            )
            val dm = SonataDownloadManager(ctx)

            val pruned = dm.detachCollectionAndPruneIfOrphaned("test-track-2", "VLLM")

            assertFalse(pruned)
            assertTrue(audioFile.exists())
            val rec = dm.downloads.value.first { it.videoId == "test-track-2" }
            assertEquals(setOf("PL_TEST_1"), rec.syncedCollectionIds)
            assertEquals("PL_TEST_1", rec.collectionId)
            assertFalse(rec.manualDownload)
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `unliking preserves track explicitly downloaded by user`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            val audioFile = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-3",
                collectionId = "VLLM",
                manualDownload = true,
                syncedCollectionIds = setOf("VLLM"),
            )
            val dm = SonataDownloadManager(ctx)

            val pruned = dm.detachCollectionAndPruneIfOrphaned("test-track-3", "VLLM")

            assertFalse(pruned)
            assertTrue(audioFile.exists())
            val rec = dm.downloads.value.first { it.videoId == "test-track-3" }
            assertTrue(rec.manualDownload)
            assertTrue(rec.syncedCollectionIds.isEmpty())
            assertNull(rec.collectionId)
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `legacy records infer manual vs collection ownership and merge preserves flags`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-legacy-manual",
                collectionId = null,
                manualDownload = false,
                syncedCollectionIds = emptySet(),
                explicitLegacyFormat = true,
            )
            seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-legacy-liked",
                collectionId = "LM",
                manualDownload = false,
                syncedCollectionIds = emptySet(),
                explicitLegacyFormat = true,
            )
            val dm = SonataDownloadManager(ctx)

            assertTrue(dm.attachCollectionMembership("test-legacy-manual", "VLLM"))
            assertFalse(dm.detachCollectionAndPruneIfOrphaned("test-legacy-manual", "VLLM"))
            assertTrue(dm.downloads.value.any { it.videoId == "test-legacy-manual" })

            assertEquals(setOf("test-legacy-liked"), dm.getTrackIdsSyncedByCollection("VLLM"))
            assertTrue(dm.detachCollectionAndPruneIfOrphaned("test-legacy-liked", "VLLM"))
            assertTrue(dm.downloads.value.none { it.videoId == "test-legacy-liked" })

            val existing = DownloadedTrackRecord(
                videoId = "test-merge",
                title = "Test Song",
                artist = "Test Artist",
                album = null,
                durationSecs = 100L,
                coverUrl = null,
                localUri = "file:///tmp/a.m4a",
                fileSizeBytes = 10L,
                downloadedAtMs = 1L,
                codec = "OPUS",
                collectionId = "VLLM",
                manualDownload = true,
                syncedCollectionIds = setOf("VLLM"),
            )
            val incoming = existing.copy(
                collectionId = "PL_OTHER",
                manualDownload = false,
                syncedCollectionIds = setOf("PL_OTHER"),
            )
            val merged = dm.mergeDownloadedTrackRecord(existing, incoming)
            assertTrue(merged.manualDownload)
            assertEquals(setOf("VLLM", "PL_OTHER"), merged.syncedCollectionIds)
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `synced collection mark toggle and bulk prune preserve shared and manual tracks`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            val fileExclusiveA = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-a-only",
                collectionId = "PL_A",
                manualDownload = false,
                syncedCollectionIds = setOf("PL_A"),
            )
            val fileSharedAB = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-shared",
                collectionId = "PL_A",
                manualDownload = false,
                syncedCollectionIds = setOf("PL_A", "PL_B"),
            )
            val fileManualA = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-manual-a",
                collectionId = "PL_A",
                manualDownload = true,
                syncedCollectionIds = setOf("PL_A"),
            )

            val dm = SonataDownloadManager(ctx)
            dm.markCollectionSynced("PL_A")
            dm.markCollectionSynced("PL_B")
            assertTrue(dm.isCollectionSynced("PL_A"))
            assertTrue(dm.isCollectionSynced("PL_B"))
            assertEquals(setOf("PL_A", "PL_B"), dm.syncedCollectionIds.value)

            // Reloading persists synced collection membership cleanly.
            val reloaded = SonataDownloadManager(ctx)
            assertTrue(reloaded.isCollectionSynced("PL_A"))
            assertTrue(reloaded.isCollectionSynced("PL_B"))

            // Toggling OFF PL_A detaches PL_A from all tracks, deletes only test-track-a-only,
            // and keeps test-track-shared (owned by PL_B) and test-track-manual-a (manualDownload).
            reloaded.unmarkCollectionSynced("PL_A")
            val prunedCountA = reloaded.detachAllTracksFromCollectionAndPruneOrphans("PL_A")
            assertEquals(1, prunedCountA)
            assertFalse(reloaded.isCollectionSynced("PL_A"))
            assertTrue(reloaded.isCollectionSynced("PL_B"))
            assertFalse(fileExclusiveA.exists())
            assertTrue(fileSharedAB.exists())
            assertTrue(fileManualA.exists())

            val sharedRec = reloaded.downloads.value.first { it.videoId == "test-track-shared" }
            assertEquals(setOf("PL_B"), sharedRec.syncedCollectionIds)
            val manualRec = reloaded.downloads.value.first { it.videoId == "test-track-manual-a" }
            assertTrue(manualRec.manualDownload)
            assertTrue(manualRec.syncedCollectionIds.isEmpty())

            // Now toggling OFF PL_B deletes test-track-shared too while preserving manual track.
            reloaded.unmarkCollectionSynced("PL_B")
            val prunedCountB = reloaded.detachAllTracksFromCollectionAndPruneOrphans("PL_B")
            assertEquals(1, prunedCountB)
            assertFalse(fileSharedAB.exists())
            assertTrue(fileManualA.exists())
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `VL prefixed and unprefixed playlist IDs share canonical ownership`() {
        val ctx = FakeOwnershipContext()
        val files = mutableListOf<File>()
        try {
            val fileShared = seedRecord(
                ctx = ctx,
                files = files,
                videoId = "test-track-vl",
                collectionId = "VLPL_A",
                manualDownload = false,
                syncedCollectionIds = setOf("VLPL_A"),
            )
            val dm = SonataDownloadManager(ctx)
            dm.markCollectionSynced("VLPL_A")
            assertTrue(dm.isCollectionSynced("PL_A"))
            assertTrue(dm.isCollectionSynced("VLPL_A"))
            assertEquals(setOf("test-track-vl"), dm.getTrackIdsSyncedByCollection("PL_A"))

            assertTrue(dm.attachCollectionMembership("test-track-vl", "PL_B"))
            assertFalse(dm.detachCollectionAndPruneIfOrphaned("test-track-vl", "PL_A"))
            assertTrue(fileShared.exists())

            val rec = dm.downloads.value.first { it.videoId == "test-track-vl" }
            assertEquals(setOf("PL_B"), rec.syncedCollectionIds)

            assertTrue(dm.detachCollectionAndPruneIfOrphaned("test-track-vl", "VLPL_B"))
            assertFalse(fileShared.exists())
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun `localized playlist sync toggle strings exist in en tr ru`() {
        val en = dev.sonata.android.ui.i18n.EnglishSonataStrings
        val tr = dev.sonata.android.ui.i18n.TurkishSonataStrings
        val ru = dev.sonata.android.ui.i18n.RussianSonataStrings
        assertTrue(en.removePlaylistDownloads.isNotBlank())
        assertTrue(tr.removePlaylistDownloads.isNotBlank())
        assertTrue(ru.removePlaylistDownloads.isNotBlank())
        assertTrue(en.removedPlaylistDownloads(3).contains("3"))
        assertTrue(tr.removedPlaylistDownloads(3).contains("3"))
        assertTrue(ru.removedPlaylistDownloads(3).contains("3"))
    }
}
