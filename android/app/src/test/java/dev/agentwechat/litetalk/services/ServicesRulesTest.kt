package dev.agentwechat.litetalk.services

import dev.agentwechat.litetalk.i18n.AppLocale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServicesRulesTest {
    @Before
    fun useChinese() {
        AppLocale.reset()
    }

    @After
    fun restoreLanguage() {
        AppLocale.reset()
    }

    // ---- 我的红包封面 ----

    @Test
    fun redPacketUrlsOnlyAllowHttpAndHttpsWithHost() {
        assertTrue(RedPacketCoverRules.isWebUrl("https://example.com/a?b=c"))
        assertTrue(RedPacketCoverRules.isWebUrl("  HTTP://example.com  "))
        assertFalse(RedPacketCoverRules.isWebUrl("javascript:alert(1)"))
        assertFalse(RedPacketCoverRules.isWebUrl("ftp://example.com"))
        assertFalse(RedPacketCoverRules.isWebUrl("mailto:a@b.com"))
        assertFalse(RedPacketCoverRules.isWebUrl("example.com/path"))
        assertFalse(RedPacketCoverRules.isWebUrl("https:///path"))
        assertFalse(RedPacketCoverRules.isWebUrl("http://"))
        assertFalse(RedPacketCoverRules.isWebUrl("   "))
        assertFalse(RedPacketCoverRules.isWebUrl(null))
        assertEquals("https://example.com/a", RedPacketCoverRules.webUrl(" https://example.com/a "))
        assertNull(RedPacketCoverRules.webUrl("javascript:alert(1)"))
        assertNull(RedPacketCoverRules.webUrl(null))
    }

    @Test
    fun redPacketLookupPrefersPacketIdAndManualIdOnlyWithoutCover() {
        val withPacket = RedPacketCover(coverId = " c1 ", packetId = " p1 ", title = "t")
        assertEquals("p1", RedPacketCoverRules.lookupId(withPacket))
        assertEquals("c1", RedPacketCoverRules.lookupId(RedPacketCover(coverId = " c1 ", packetId = "  ", title = "t")))
        assertEquals("p1", RedPacketCoverRules.storyLookupId(withPacket, "manual"))
        assertNull(RedPacketCoverRules.storyLookupId(RedPacketCover("c1", "t"), "manual"))
        assertEquals("manual", RedPacketCoverRules.storyLookupId(null, " manual "))
        assertNull(RedPacketCoverRules.storyLookupId(null, "   "))
        assertNull(RedPacketCoverRules.storyLookupId(null, null))
        assertEquals("领取", RedPacketCoverRules.claimButtonText(RedPacketCover("c", "t", buttonText = " 领取 ")))
        assertEquals("", RedPacketCoverRules.claimButtonText(RedPacketCover("c", "t", buttonText = "   ")))
    }

    // ---- 发票抬头 ----

    @Test
    fun invoiceTypesIdsAndNormalization() {
        for (personal in listOf("1", " personal ", "PERSONAL", "个人")) {
            assertTrue(personal, InvoiceTitleRules.isPersonalType(personal))
        }
        for (unit in listOf("0", "unit", "", "个人抬头")) {
            assertFalse(unit, InvoiceTitleRules.isPersonalType(unit))
        }
        assertFalse(InvoiceTitleRules.isLocalId(0L))
        assertFalse(InvoiceTitleRules.isLocalId(InvoiceTitleRules.LOCAL_ID_FLOOR - 1L))
        assertTrue(InvoiceTitleRules.isLocalId(InvoiceTitleRules.LOCAL_ID_FLOOR))
        val generated = InvoiceTitleRules.newLocalId(123456789L)
        assertEquals((123456789L and 0xFFFF_FFFFL) or InvoiceTitleRules.LOCAL_ID_MASK, generated)
        assertTrue(generated >= InvoiceTitleRules.LOCAL_ID_FLOOR)
        assertEquals(1073741825L, InvoiceTitleRules.newLocalId(4294967297L))

        val normalized = InvoiceTitleRules.normalize(
            InvoiceTitle(
                id = 9L,
                titleType = " Personal ",
                title = " 张三 ",
                taxNumber = " T ",
                companyAddress = " A ",
                telephone = " 1 ",
                bankName = " B ",
                bankAccount = " 2 ",
                email = " e ",
            ),
        )
        assertEquals(InvoiceTitle(9L, "1", "张三", "T", "A", "1", "B", "2", "e"), normalized)

        val unit = InvoiceTitle(titleType = "whatever", title = " ACME ")
        assertEquals("0", InvoiceTitleRules.normalize(unit).titleType)
        assertTrue(InvoiceTitleRules.canSave(unit))
        assertFalse(InvoiceTitleRules.canSave(unit.copy(title = "   ")))
        assertTrue(InvoiceTitleRules.canSave(unit.copy(title = "a".repeat(200))))
        assertFalse(InvoiceTitleRules.canSave(unit.copy(title = "a".repeat(201))))
    }

    @Test
    fun invoiceServerPayloadOnlyBlanksLocalIds() {
        assertEquals(0L, InvoiceTitleRules.serverPayload(InvoiceTitle(id = 1_100_000_000L)).id)
        assertEquals(4321L, InvoiceTitleRules.serverPayload(InvoiceTitle(id = 4321L)).id)
        assertEquals(0L, InvoiceTitleRules.serverPayload(InvoiceTitle(id = 0L)).id)
    }

    @Test
    fun invoiceMergeKeepsOnlyNewLocalCacheEntries() {
        val server = listOf(
            InvoiceTitle(id = 1L, title = "云端", taxNumber = "A"),
            InvoiceTitle(id = 2L, title = "Cloud2", taxNumber = "B"),
        )
        val existing = listOf(
            InvoiceTitle(id = 3L, title = "旧云端", taxNumber = "Z"),
            InvoiceTitle(id = 1_000_000_001L, title = " 云端 ", taxNumber = " A "),
            InvoiceTitle(id = 1_000_000_002L, title = "仅本地", taxNumber = ""),
        )
        val merged = InvoiceTitleRules.mergeServer(existing, server)
        assertEquals(server + existing[2], merged)
    }

    @Test
    fun invoiceUpsertNewAtFrontReplacesInPlaceAndRemoveById() {
        val a = InvoiceTitle(id = 1L, title = "A")
        val b = InvoiceTitle(id = 2L, title = "B")
        val c = InvoiceTitle(id = 3L, title = "C")
        val added = InvoiceTitle(id = 4L, title = "新")
        val list = listOf(a, b, c)
        assertEquals(listOf(added, a, b, c), InvoiceTitleRules.upsert(list, added))
        assertEquals(listOf(a, b.copy(title = "B2"), c), InvoiceTitleRules.upsert(list, b.copy(title = "B2")))
        assertEquals(listOf(a, c), InvoiceTitleRules.remove(list, 2L))
        assertTrue(InvoiceTitleRules.remove(emptyList(), 2L).isEmpty())
    }

    @Test
    fun invoiceDetailFieldsAndQrFieldsFollowIosOrderAndOmitBlanks() {
        val full = InvoiceTitle(
            titleType = "unit",
            title = " ACME ",
            taxNumber = " TAX ",
            companyAddress = " 地址 ",
            telephone = " 电话 ",
            bankName = " 银行 ",
            bankAccount = " 账号 ",
            email = " mail ",
        )
        assertEquals(
            listOf(
                InvoiceField.Type to "unit",
                InvoiceField.Name to "ACME",
                InvoiceField.TaxNumber to "TAX",
                InvoiceField.Address to "地址",
                InvoiceField.Telephone to "电话",
                InvoiceField.BankName to "银行",
                InvoiceField.BankAccount to "账号",
                InvoiceField.Email to "mail",
            ),
            InvoiceTitleRules.detailFields(full),
        )
        assertEquals(
            listOf(InvoiceField.Type to "personal", InvoiceField.Name to ""),
            InvoiceTitleRules.detailFields(InvoiceTitle(titleType = "1")),
        )

        val sparse = InvoiceTitle(title = "ACME", companyAddress = "Road 1", bankAccount = "6222", email = "a@b.com")
        assertEquals(
            listOf(
                InvoiceQrField.Name to "ACME",
                InvoiceQrField.AddressPhone to "Road 1",
                InvoiceQrField.BankAccount to "6222",
                InvoiceQrField.Email to "a@b.com",
            ),
            InvoiceTitleRules.qrFields(sparse),
        )
        assertEquals(
            listOf(
                InvoiceQrField.Name to "ACME",
                InvoiceQrField.TaxNumber to "TAX",
                InvoiceQrField.AddressPhone to "地址 电话",
                InvoiceQrField.BankAccount to "银行 账号",
                InvoiceQrField.Email to "mail",
            ),
            InvoiceTitleRules.qrFields(full),
        )
        assertTrue(InvoiceTitleRules.qrFields(InvoiceTitle()).isEmpty())
    }

    @Test
    fun invoiceFormattedTextAndQrPayloadAreExact() {
        val full = InvoiceTitle(
            titleType = "0",
            title = "ACME",
            taxNumber = "TAX",
            companyAddress = "地址",
            telephone = "电话",
            bankName = "银行",
            bankAccount = "账号",
            email = "mail",
        )
        val expectedText = listOf(
            "抬头类型：单位",
            "抬头名称：ACME",
            "税号：TAX",
            "单位地址：地址",
            "电话号码：电话",
            "开户银行：银行",
            "银行账号：账号",
            "电子邮箱：mail",
        ).joinToString("\n")
        assertEquals(expectedText, InvoiceTitleRules.formattedText(full))
        val expectedQr = listOf(
            "名称：ACME",
            "税号：TAX",
            "地址电话：地址 电话",
            "开户行及账号：银行 账号",
            "邮箱：mail",
        ).joinToString("\n")
        assertEquals(expectedQr, InvoiceTitleRules.qrPayload(full))

        val personal = InvoiceTitle(titleType = "1", title = "张三")
        assertEquals("抬头类型：个人\n抬头名称：张三", InvoiceTitleRules.formattedText(personal))
        assertEquals("名称：张三", InvoiceTitleRules.qrPayload(personal))
        assertEquals("抬头类型：个人\n抬头名称：", InvoiceTitleRules.formattedText(InvoiceTitle(titleType = "1")))
    }

    // ---- 服务通知管理 ----

    @Test
    fun subscribeUsernameValidationKindAndRejectSet() {
        assertEquals("gh_abc", SubscribeMsgRules.normalizeUsername("  gh_abc  "))
        assertFalse(SubscribeMsgRules.isValidUsername(" "))
        assertFalse(SubscribeMsgRules.isValidUsername("a".repeat(129)))
        assertTrue(SubscribeMsgRules.isValidUsername("a".repeat(128)))
        assertEquals(ServiceSenderKind.MiniProgram, SubscribeMsgRules.kindOf("foo@app"))
        assertEquals(ServiceSenderKind.ServiceAccount, SubscribeMsgRules.kindOf("gh_abc"))
        assertEquals(ServiceSenderKind.ServiceNotice, SubscribeMsgRules.kindOf("wxid_notice"))
        assertEquals(ServiceSenderKind.ServiceNotice, SubscribeMsgRules.kindOf("GH_abc"))

        val rejected = SubscribeMsgRules.markRejected(setOf("gh_a"), " gh_b ", true)
        assertEquals(setOf("gh_a", "gh_b"), rejected)
        val restored = SubscribeMsgRules.markRejected(rejected, " gh_a ", false)
        assertEquals(setOf("gh_b"), restored)
        assertEquals(restored, SubscribeMsgRules.markRejected(restored, "   ", true))
    }

    @Test
    fun subscribeKnownSenderUpsertPreservesNameUnlessProvided() {
        val initial = listOf(KnownServiceSender("gh_a", "A"))
        val added = SubscribeMsgRules.upsertKnown(initial, " gh_b ", null)
        assertEquals(listOf(KnownServiceSender("gh_a", "A"), KnownServiceSender("gh_b", "gh_b")), added)
        val renamed = SubscribeMsgRules.upsertKnown(added, "gh_a", " 新名 ")
        assertEquals(listOf(KnownServiceSender("gh_a", "新名"), KnownServiceSender("gh_b", "gh_b")), renamed)
        val kept = SubscribeMsgRules.upsertKnown(renamed, "gh_a", " ")
        assertEquals("新名", kept.first { it.username == "gh_a" }.displayName)
        assertEquals(initial, SubscribeMsgRules.upsertKnown(initial, "  ", "x"))
    }

    @Test
    fun subscribeMergeCandidatesDedupesUsesDirectoryFirstSortsRejectedFirstAndFilters() {
        val directory = listOf(
            ServiceDirectoryEntry(" gh_b ", "Beta", ServiceSenderKind.ServiceAccount),
            ServiceDirectoryEntry("app@x", "alpha mp", ServiceSenderKind.MiniProgram),
            ServiceDirectoryEntry("dup", "FromDir", ServiceSenderKind.ServiceNotice),
            ServiceDirectoryEntry("dup", "DupSecond", ServiceSenderKind.MiniProgram),
            ServiceDirectoryEntry("wxid_dir", "Zed", ServiceSenderKind.MiniProgram),
        )
        val known = listOf(
            KnownServiceSender("gh_c", "Charlie"),
            KnownServiceSender("gh_b", "B override no"),
            KnownServiceSender("gh_z", ""),
            KnownServiceSender("dup", "DupKnown"),
        )
        val rejected = setOf(" gh_c ", "app@x", "gh_rej")
        val merged = SubscribeMsgRules.mergeCandidates(directory, known, rejected)
        assertEquals(
            listOf("app@x", "gh_c", "gh_rej", "gh_b", "dup", "gh_z", "wxid_dir"),
            merged.map { it.username },
        )
        val byId = merged.associateBy { it.username }
        assertEquals("alpha mp", byId.getValue("app@x").displayName)
        assertTrue(byId.getValue("app@x").rejected)
        assertEquals(ServiceSenderKind.MiniProgram, byId.getValue("app@x").kind)
        assertEquals("Charlie", byId.getValue("gh_c").displayName)
        assertTrue(byId.getValue("gh_c").rejected)
        assertEquals("gh_rej", byId.getValue("gh_rej").displayName)
        assertEquals(ServiceSenderKind.ServiceAccount, byId.getValue("gh_rej").kind)
        assertTrue(byId.getValue("gh_rej").rejected)
        assertEquals("Beta", byId.getValue("gh_b").displayName)
        assertFalse(byId.getValue("gh_b").rejected)
        assertEquals(ServiceSenderKind.ServiceAccount, byId.getValue("gh_b").kind)
        assertEquals("FromDir", byId.getValue("dup").displayName)
        assertEquals(ServiceSenderKind.ServiceNotice, byId.getValue("dup").kind)
        assertEquals("gh_z", byId.getValue("gh_z").displayName)
        assertEquals(ServiceSenderKind.ServiceAccount, byId.getValue("gh_z").kind)
        assertEquals("Zed", byId.getValue("wxid_dir").displayName)
        assertEquals(ServiceSenderKind.MiniProgram, byId.getValue("wxid_dir").kind)
        assertFalse(byId.getValue("wxid_dir").rejected)

        assertEquals(listOf("app@x"), SubscribeMsgRules.mergeCandidates(directory, known, rejected, "APP").map { it.username })
        assertEquals(listOf("gh_c"), SubscribeMsgRules.mergeCandidates(directory, known, rejected, " char ").map { it.username })
        assertEquals(
            listOf("gh_c", "gh_rej", "gh_b", "gh_z"),
            SubscribeMsgRules.mergeCandidates(directory, known, rejected, "gh_").map { it.username },
        )
        assertTrue(SubscribeMsgRules.mergeCandidates(directory, known, rejected, "missing").isEmpty())
    }

    // ---- 关怀一键通话 ----

    @Test
    fun carePeersAreTrimmedDistinctAndAddRemove() {
        assertEquals(listOf("a", "b"), CareQuickCallRules.normalizePeers(listOf(" a ", "b", "a", " ", "")))
        assertEquals(listOf("a", "b"), CareQuickCallRules.addPeer(listOf(" a "), " b "))
        assertEquals(listOf("a"), CareQuickCallRules.addPeer(listOf("a"), " a "))
        assertEquals(listOf("a"), CareQuickCallRules.addPeer(listOf("a"), "  "))
        assertEquals(listOf("b"), CareQuickCallRules.removePeer(listOf(" a ", "b"), " a "))
        assertTrue(CareQuickCallRules.removePeer(listOf("a"), " a ").isEmpty())
        assertTrue(CareQuickCallRules.canStartCall("wxid"))
        assertFalse(CareQuickCallRules.canStartCall("  "))
    }

    @Test
    fun careEligibleContactsExcludeGroupsSystemAccountsAndExistingPeers() {
        fun e(id: String, peers: List<String> = emptyList()) = CareQuickCallRules.eligibleContact(CareContact(id, id), peers)
        assertTrue(e("wxid_a"))
        assertFalse(e("  "))
        assertFalse(e("wxid_a", listOf("wxid_a")))
        assertFalse(e("filehelper"))
        assertFalse(e("gh_abc"))
        assertFalse(e("123@chatroom"))
        assertFalse(e("abc@im.chatroom"))
        assertFalse(e("abc@openim"))
    }

    @Test
    fun careCandidatesDedupeAndFilterAndSearch() {
        val all = listOf(
            CareContact("wxid_b", "  "),
            CareContact("wxid_a", "Alice"),
            CareContact(" wxid_b ", "Bob"),
            CareContact("wxid_a", "Alice2"),
            CareContact("filehelper", "文件传输助手"),
            CareContact("gh_x", "公众号"),
            CareContact("1@chatroom", "群"),
            CareContact("a@openim", "开放"),
            CareContact("z@im.chatroom", "聊天室"),
        )
        val candidates = CareQuickCallRules.candidates(all, listOf("wxid_a"))
        assertEquals(listOf(CareContact("wxid_b", "wxid_b")), candidates)
        val withA = CareQuickCallRules.candidates(all, emptyList())
        assertEquals(listOf(CareContact("wxid_b", "wxid_b"), CareContact("wxid_a", "Alice")), withA)

        assertEquals(listOf(CareContact("wxid_a", "Alice")), CareQuickCallRules.filterCandidates(all, emptyList(), " alice "))
        assertEquals(listOf(CareContact("wxid_b", "wxid_b"), CareContact("wxid_a", "Alice")), CareQuickCallRules.filterCandidates(all, emptyList(), "WXID_"))
        assertEquals(emptyList<CareContact>(), CareQuickCallRules.filterCandidates(all, listOf("wxid_a"), "alice"))
        assertEquals(withA, CareQuickCallRules.filterCandidates(all, emptyList(), "   "))
    }
}
