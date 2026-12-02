package com.shrivatsav.monomail.core.data.repository

import com.shrivatsav.monomail.model.InboxTab

internal fun usesImapInboxSequence(providerName: String, tab: InboxTab, query: String?): Boolean =
    providerName == "imap" && (tab == InboxTab.INBOX || tab == InboxTab.UNIFIED) && query.isNullOrBlank()
