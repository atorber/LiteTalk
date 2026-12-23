package dev.agentwechat.litetalk.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryNamePeersTest {
    @Test fun builtInAndOwnAccountsAreNotEligible() {
        assertFalse(DirectoryNamePeers.eligible("gh_43f2581f6fd6", "self"))
        assertFalse(DirectoryNamePeers.eligible("filehelper", "self"))
        assertFalse(DirectoryNamePeers.eligible("weixin", "self"))
        assertFalse(DirectoryNamePeers.eligible("Self", "self"))
        assertTrue(DirectoryNamePeers.eligible("alice", "self"))
        assertTrue(DirectoryNamePeers.eligible("gh_80d2528f3dcd", "self"))
    }

    @Test fun invalidIdentitiesAreRejected() {
        assertFalse(DirectoryNamePeers.eligible("", "self"))
        assertFalse(DirectoryNamePeers.eligible("has space", "self"))
        assertFalse(DirectoryNamePeers.eligible("bad\u0000control", "self"))
        assertFalse(DirectoryNamePeers.eligible("x".repeat(257), "self"))
        assertTrue(DirectoryNamePeers.eligible("x".repeat(256), "self"))
    }

    @Test fun suffixRulesMatchRust() {
        assertTrue(DirectoryNamePeers.eligible("123@chatroom", "self"))
        assertTrue(DirectoryNamePeers.eligible("123@im.chatroom", "self"))
        assertTrue(DirectoryNamePeers.eligible("123@qy_g", "self"))
        assertTrue(DirectoryNamePeers.eligible("123@openim", "self"))
        assertTrue(DirectoryNamePeers.eligible("123@kefu.openim", "self"))
        assertTrue(DirectoryNamePeers.eligible("123@app", "self"))
        assertFalse(DirectoryNamePeers.eligible("123@weird", "self"))
        assertFalse(DirectoryNamePeers.eligible("@chatroom", "self"))
        assertTrue(DirectoryNamePeers.solo("123@openim"))
        assertTrue(DirectoryNamePeers.solo("123@kefu.openim"))
        assertTrue(DirectoryNamePeers.solo("123@app"))
        assertFalse(DirectoryNamePeers.solo("123@chatroom"))
        assertFalse(DirectoryNamePeers.solo("alice"))
    }

    @Test fun batchesFilterSkipAndSplitSoloPeers() {
        val batched = DirectoryNamePeers.batches(
            listOf("alice", "gh_43f2581f6fd6", "bob", "alice", "corp@openim", "carol", "dave"),
            "self",
        )
        assertEquals(listOf(listOf("alice", "bob"), listOf("corp@openim"), listOf("carol", "dave")), batched)
    }

    @Test fun soloPeerAtTheEndDoesNotConsumeTwoSlot() {
        assertEquals(listOf(listOf("alice"), listOf("corp@openim")), DirectoryNamePeers.batches(listOf("alice", "corp@openim"), "self"))
        assertEquals(listOf(listOf("alice")), DirectoryNamePeers.batches(listOf("alice"), "self"))
        assertEquals(emptyList<List<String>>(), DirectoryNamePeers.batches(listOf("filehelper", "gh_43f2581f6fd6"), "self"))
    }

    @Test fun conversationContactsOnlyBusinessCandidatesInPairs() {
        val batches = DirectoryNamePeers.conversationContactBatches(
            listOf("gh_80d2528f3dcd", "alice", "gh_43f2581f6fd6", "gh_5cf92c0ba031", "123@chatroom", "gh_e06cf363fb65", "self"),
            "self",
        )
        assertEquals(listOf(listOf("gh_80d2528f3dcd", "gh_5cf92c0ba031"), listOf("gh_e06cf363fb65")), batches)
        assertTrue(DirectoryNamePeers.conversationContactBatches(emptyList(), "self").isEmpty())
    }
}
