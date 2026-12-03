package com.shrivatsav.monomail.core.network.provider.imap

internal fun <T> newestImapPage(messages: List<T>, offset: Int, limit: Int, messageNumber: (T) -> Int): List<T> =
    messages.sortedByDescending(messageNumber).drop(offset).take(limit)
