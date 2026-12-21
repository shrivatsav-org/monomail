package com.shrivatsav.monomail.core.data.repository

import com.shrivatsav.monomail.model.InboxTab
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxRefreshPolicyTest {
    @Test
    fun imapInboxUsesServerOrderWithoutLocalDateCutoff() {
        assertTrue(usesImapInboxSequence("imap", InboxTab.INBOX, null))
        assertTrue(usesImapInboxSequence("imap", InboxTab.UNIFIED, ""))
    }

    @Test
    fun otherProvidersFoldersAndSearchKeepTheirExistingPolicy() {
        assertFalse(usesImapInboxSequence("gmail", InboxTab.INBOX, null))
        assertFalse(usesImapInboxSequence("imap", InboxTab.SENT, null))
        assertFalse(usesImapInboxSequence("imap", InboxTab.INBOX, "search"))
    }
}
