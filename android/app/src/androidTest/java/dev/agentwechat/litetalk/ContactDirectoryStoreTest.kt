package dev.agentwechat.litetalk

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.ContactRow
import dev.agentwechat.litetalk.contacts.ContactsModel
import dev.agentwechat.litetalk.contacts.ContactLabel
import dev.agentwechat.litetalk.contacts.ContactMember
import dev.agentwechat.litetalk.contacts.ContactRoster
import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Real SQLite transactions with isolated random test-account namespaces, without network calls. */
@RunWith(AndroidJUnit4::class)
class ContactDirectoryStoreTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun profile(id: String, name: String = id) = JSONObject().put("id", id).put("displayName", name)

    @Test fun versionOneMigrationPreservesPeersAndAddsEmptyV2Tables() {
        val account = UUID.randomUUID().toString()
        val filename = "contacts-${MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }}.db"
        val file = context.getDatabasePath(filename)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE peers(id TEXT PRIMARY KEY, profile TEXT, source TEXT NOT NULL, updated INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE metadata(key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO peers VALUES(?,?,?,?)", arrayOf("alice", profile("alice", "Alice").toString(), "contact_detail", 100))
            db.version = 1
        }
        ContactDirectoryStore(context, account).use { store ->
            assertEquals("Alice", store.name("alice")); assertTrue(store.labels().isEmpty()); assertTrue(store.groups().isEmpty())
            store.replaceLabels(listOf(ContactLabel(1, "朋友")), 200)
        }
        ContactDirectoryStore(context, account).use { assertEquals("朋友", it.labels().single().name); assertEquals("Alice", it.name("alice")) }
    }

    @Test fun labelsAndRostersReopenIsolateReplaceAndMergeSafely() {
        val account = UUID.randomUUID().toString()
        val room = "room@chatroom"
        val alice = ContactMember("alice", "Alice", null, "owner")
        val bob = ContactMember("bob", "Bob", "昵称", null)
        ContactDirectoryStore(context, account).use { store ->
            store.replaceLabels(listOf(ContactLabel(1, "旧"), ContactLabel(2, "保留")), 100)
            store.replaceLabels(listOf(ContactLabel(2, "新")), 200)
            store.mergeRoster(ContactRoster(room, 1, true, listOf(alice, bob)), 100)
            store.mergeRoster(ContactRoster(room, 2, false, listOf(bob.copy(displayName = "Updated"))), 200)
            val partial = store.members(room)!!
            assertFalse(partial.roster.complete); assertEquals(2, partial.roster.members.size)
            assertNull(partial.roster.members.first { it.id == "alice" }.role)
        }
        ContactDirectoryStore(context, account).use { store ->
            assertEquals(listOf(ContactLabel(2, "新")), store.labels()); assertEquals(200L, store.labelsUpdatedAt())
            assertEquals(200L, store.members(room)!!.updatedAt)
            store.mergeRoster(ContactRoster(room, 3, true, listOf(bob)), 300)
            assertEquals(listOf("bob"), store.members(room)!!.roster.members.map { it.id })
            assertTrue(store.members(room)!!.roster.complete)
            try { store.mergeRoster(ContactRoster(room, 2, true, emptyList()), 400); fail("Version regression accepted") } catch (_: IllegalArgumentException) { }
            try { store.mergeRoster(ContactRoster(room, 4_294_967_296L, true, emptyList()), 400); fail("Invalid u32 accepted") } catch (_: IllegalArgumentException) { }
            try { store.mergeRoster(ContactRoster(room, 4, true, listOf(bob, bob)), 400); fail("Duplicate accepted") } catch (_: IllegalArgumentException) { }
            try { store.replaceLabels(listOf(ContactLabel(0, "坏")), 400); fail("Invalid label accepted") } catch (_: IllegalArgumentException) { }
            assertEquals(300L, store.members(room)!!.updatedAt); assertEquals(listOf(ContactLabel(2, "新")), store.labels())
        }
        ContactDirectoryStore(context, "$account-other").use { assertTrue(it.labels().isEmpty()); assertNull(it.members(room)) }
    }

    @Test fun accountIsolationReopenAndProjectionAllowlist() {
        val account = UUID.randomUUID().toString()
        ContactDirectoryStore(context, account).use {
            it.mergeProfiles(listOf(profile("alice", "Alice").put("packet", "forbidden").put("vault", "secret")), "contact_detail", 123)
        }
        ContactDirectoryStore(context, account).use {
            assertEquals("Alice", it.name("alice"))
            assertEquals(123L, it.snapshot().updatedAt)
            assertFalse(it.snapshot().rows.single().profile!!.has("packet"))
            assertFalse(it.snapshot().rows.single().profile!!.has("vault"))
        }
        ContactDirectoryStore(context, "$account-other").use { assertNull(it.name("alice")); assertTrue(it.snapshot().rows.isEmpty()) }
    }

    @Test fun completeSnapshotDeletesMissingOrdinaryIdsButOpenIMMergeNeverDeletes() {
        ContactDirectoryStore(context, UUID.randomUUID().toString()).use { store ->
            store.replaceComplete(listOf(ContactRow("alice", profile("alice", "Alice")), ContactRow("bob")), 100)
            store.mergeProfiles(listOf(profile("first@openim"), profile("second@openim")), "openim_partial", 200)
            store.mergeProfiles(listOf(profile("first@openim", "Updated")), "openim_partial", 300)
            store.replaceComplete(listOf(ContactRow("alice")), 400)
            assertEquals(setOf("alice", "first@openim", "second@openim"), store.snapshot().rows.map { it.id }.toSet())
            assertEquals("Alice", store.name("alice"))
            assertNull(store.name("bob"))
            assertEquals(400L, store.snapshot().completeAt)
            store.replaceComplete(emptyList(), 500)
            assertEquals(setOf("first@openim", "second@openim"), store.snapshot().rows.map { it.id }.toSet())
        }
    }

    @Test fun invalidSnapshotIsAtomicAndDoesNotAdvanceTimestamp() {
        ContactDirectoryStore(context, UUID.randomUUID().toString()).use { store ->
            store.replaceComplete(listOf(ContactRow("alice", profile("alice", "Alice"))), 100)
            try {
                store.replaceComplete(listOf(ContactRow("bob"), ContactRow("invalid id")), 200)
                fail("Invalid snapshot accepted")
            } catch (_: IllegalArgumentException) { }
            assertEquals(listOf("alice"), store.snapshot().rows.map { it.id })
            assertEquals(100L, store.snapshot().completeAt)
            try {
                store.replaceComplete(listOf(ContactRow("alice", profile("bob", "Wrong"))), 300)
                fail("Mismatched profile accepted")
            } catch (_: IllegalArgumentException) { }
            assertEquals("Alice", store.name("alice"))
        }
    }

    @Test fun offlineModelAndFailedPartialRefreshKeepDurableSnapshot() = runBlocking {
        ContactDirectoryStore(context, UUID.randomUUID().toString()).use { store ->
            store.replaceComplete(listOf(ContactRow("alice", profile("alice", "Alice"))), 100)
            var request = 0
            val model = ContactsModel(store) {
                if (request++ > 0) error("offline")
                JSONObject().put("kind", "directory").put("directory", JSONObject().put("contacts", 1).put("rooms", 0)
                    .put("more", true).put("identities", JSONArray().put("bob")))
            }
            model.loadCache()
            assertEquals("Alice", model.rows.single().title)
            model.readPages()
            assertNotNull(model.notice)
            assertTrue(model.showingCache)
            assertEquals(listOf("alice"), store.snapshot().rows.map { it.id })
            assertEquals(100L, store.snapshot().completeAt)
        }
    }
}
