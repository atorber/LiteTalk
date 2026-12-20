package dev.agentwechat.litetalk.contacts

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contact write request/response shapes, matched to contact_remark/privacy/removal in Rust. */
class ContactWriteRequestsTest {
    private val account = "wxid_me"
    private val peer = "wxid_peer"
    private val version = "0123456789abcdef".repeat(4)
    private val operation = "11111111-2222-3333-4444-555555555555"

    private fun keys(value: JSONObject) = value.keys().asSequence().toSet()

    @Test
    fun openRequestsCarryOnlyActionAndPeer() {
        for ((request, action) in listOf(
            ContactWrites.openRemark(peer) to "open_remark",
            ContactWrites.openPrivacy(peer) to "open_contact_privacy",
            ContactWrites.openRemoval(peer) to "open_contact_removal",
        )) {
            assertEquals(setOf("action", "peer"), keys(request))
            assertEquals(action, request.getString("action"))
            assertEquals(peer, request.getString("peer"))
            assertFalse(request.has("generation"))
            assertFalse(request.has("account"))
        }
    }

    @Test
    fun submitRemarkIntentUsesSnakeCaseAndExactKeys() {
        val request = ContactWrites.submitRemark(account, peer, operation, version, "新备注")
        assertEquals(setOf("action", "intent"), keys(request))
        assertEquals("submit_remark", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "operation", "expected_version", "desired"), keys(intent))
        assertEquals(account, intent.getString("account"))
        assertEquals(peer, intent.getString("peer"))
        assertEquals(operation, intent.getString("operation"))
        assertEquals(version, intent.getString("expected_version"))
        assertEquals("新备注", intent.getString("desired"))
        assertFalse(request.has("account"))
        assertFalse(request.has("generation"))
    }

    @Test
    fun submitPrivacyIntentSerializesCamelCaseSettings() {
        val desired = ContactPrivacySettings(chatsOnly = true, hideMyPosts = false, hideTheirPosts = true)
        val request = ContactWrites.submitPrivacy(account, peer, operation, version, desired)
        assertEquals("submit_contact_privacy", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "operation", "expected_version", "desired"), keys(intent))
        val json = intent.getJSONObject("desired")
        assertEquals(setOf("chatsOnly", "hideMyPosts", "hideTheirPosts"), keys(json))
        assertTrue(json.getBoolean("chatsOnly"))
        assertFalse(json.getBoolean("hideMyPosts"))
        assertTrue(json.getBoolean("hideTheirPosts"))
        assertFalse(json.has("chats_only"))
    }

    @Test
    fun submitRemovalIntentOmitsDesired() {
        val request = ContactWrites.submitRemoval(account, peer, operation, version)
        assertEquals("submit_contact_removal", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "operation", "expected_version"), keys(intent))
        assertFalse(intent.has("desired"))
    }

    @Test
    fun privacySettingsRoundTripCamelCaseAndAbsentMeansFalse() {
        val settings = ContactPrivacySettings(true, true, false)
        val parsed = ContactPrivacySettings.fromJson(settings.toJson())
        assertEquals(settings, parsed)
        val partial = ContactPrivacySettings.fromJson(JSONObject().put("chatsOnly", true))
        assertEquals(ContactPrivacySettings(true, false, false), partial)
    }

    @Test
    fun observationsParseOnlyTheirKindAndRequireVersion() {
        val remark = JSONObject().put("kind", "remark").put("remark", JSONObject().put("remark", "备注").put("version", version))
        val parsedRemark = ContactWrites.remarkObservation(remark)
        assertNotNull(parsedRemark)
        assertEquals("备注", parsedRemark!!.remark)
        assertEquals(version, parsedRemark.version)
        assertNull(ContactWrites.remarkObservation(JSONObject().put("kind", "contactPrivacy")))
        assertNull(ContactWrites.remarkObservation(JSONObject().put("kind", "remark").put("remark", JSONObject().put("remark", "备注"))))

        val privacy = JSONObject().put("kind", "contactPrivacy").put(
            "contactPrivacy",
            JSONObject().put("version", version).put("settings", JSONObject().put("chatsOnly", true)),
        )
        val parsedPrivacy = ContactWrites.privacyObservation(privacy)
        assertNotNull(parsedPrivacy)
        assertEquals(ContactPrivacySettings(true, false, false), parsedPrivacy!!.settings)
        assertNull(ContactWrites.privacyObservation(JSONObject().put("kind", "contactPrivacy").put("contactPrivacy", JSONObject().put("version", version))))

        val removal = JSONObject().put("kind", "contactRemoval").put(
            "contactRemoval",
            JSONObject().put("version", version).put("member", true),
        )
        assertEquals(true, ContactWrites.removalObservation(removal)!!.member)
        assertNull(ContactWrites.removalObservation(JSONObject().put("kind", "contactRemoval").put("contactRemoval", JSONObject().put("member", true))))
    }

    @Test
    fun remarkObservationAcceptsEmptyRemarkButRejectsJsonNull() {
        val clear = ContactWrites.remarkObservationOf(JSONObject().put("remark", "").put("version", version))
        assertEquals("", clear!!.remark)
        assertNull(ContactWrites.remarkObservationOf(JSONObject().put("remark", JSONObject.NULL).put("version", version)))
        assertNull(ContactWrites.remarkObservationOf(JSONObject().put("version", version)))
    }

    @Test
    fun outcomeParsersUseTheirOwnFieldAndExposePartialTarget() {
        val partial = JSONObject().put("chatsOnly", true)
        val inner = JSONObject()
            .put("status", "partial")
            .put("approvalRequired", false)
            .put("observed", JSONObject().put("version", version).put("settings", JSONObject().put("chatsOnly", true)))
            .put("partialTarget", partial)
        val privacy = ContactWrites.privacyOutcome(
            JSONObject().put("kind", "privacy_outcome").put("privacyOutcome", inner),
        )
        assertNotNull(privacy)
        assertEquals("partial", privacy!!.status)
        assertFalse(privacy.approvalRequired)
        assertFalse(privacy.confirmed)
        assertNotNull(privacy.observed)
        assertEquals(true, privacy.partialTarget!!.getBoolean("chatsOnly"))
        assertNull(ContactWrites.remarkOutcome(JSONObject().put("kind", "privacy_outcome").put("privacyOutcome", inner)))
    }

    @Test
    fun outcomesExposeApprovalAndConfirmedFlags() {
        val remark = ContactWrites.remarkOutcome(
            JSONObject().put("kind", "remark_outcome").put(
                "remarkOutcome",
                JSONObject().put("status", "confirmed").put("approvalRequired", false).put("observed", JSONObject().put("remark", "x").put("version", version)),
            ),
        )!!
        assertTrue(remark.confirmed)
        assertEquals("x", remark.observed!!.getString("remark"))
        val approval = ContactWrites.removalOutcome(
            JSONObject().put("kind", "removal_outcome").put(
                "removalOutcome",
                JSONObject().put("status", "needs_review").put("approvalRequired", true).put("observed", JSONObject.NULL),
            ),
        )!!
        assertTrue(approval.approvalRequired)
        assertNull(approval.observed)
        assertFalse(approval.confirmed)
    }

    @Test
    fun remarkValidationMatchesLocalGuard() {
        assertNull(ContactWrites.remarkProblem(""))
        assertNull(ContactWrites.remarkProblem("a".repeat(256)))
        assertNotNull(ContactWrites.remarkProblem("a".repeat(257)))
        assertNotNull(ContactWrites.remarkProblem(" 备注"))
        assertNotNull(ContactWrites.remarkProblem("备\t注"))
        assertNull(ContactWrites.remarkProblem("新备注"))
    }

    @Test
    fun labelsCoverAmbiguousOutcomeStates() {
        assertTrue(ContactWrites.statusLabel("awaiting_readback").isNotBlank())
        assertTrue(ContactWrites.statusLabel("partial_pending").isNotBlank())
        assertTrue(ContactWrites.statusLabel("needs_review").contains("勿重复"))
        assertTrue(ContactWrites.statusLabel("stale").contains("已变化"))
        assertEquals("未知结果", ContactWrites.statusLabel(""))
    }

    @Test
    fun operationIdsAreFreshLowercaseUuids() {
        val first = ContactWrites.newOperation()
        val second = ContactWrites.newOperation()
        assertTrue(first != second)
        assertEquals(36, first.length)
        assertEquals(first.lowercase(), first)
    }
}