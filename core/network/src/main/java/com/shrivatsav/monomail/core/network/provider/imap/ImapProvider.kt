package com.shrivatsav.monomail.core.network.provider.imap

import android.content.Context
import com.shrivatsav.monomail.data.model.EmailAttachment
import com.shrivatsav.monomail.data.model.EmailAttachmentInfo
import com.shrivatsav.monomail.core.network.provider.EmailFolder
import com.shrivatsav.monomail.core.network.provider.EmailProvider
import com.shrivatsav.monomail.core.network.provider.ProviderMessage
import com.shrivatsav.monomail.core.network.provider.SendEmailOptions
import com.shrivatsav.monomail.core.network.provider.ProviderThread
import com.shrivatsav.monomail.core.network.provider.ProviderThreadListResult
import com.shrivatsav.monomail.core.network.provider.ProviderContentException
import com.shrivatsav.monomail.core.network.provider.SendAsAlias
import com.shrivatsav.monomail.core.network.provider.SendEmailResult
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.FolderNotFoundException
import jakarta.mail.MessagingException
import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.Store
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import jakarta.mail.search.FlagTerm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

class ImapProvider(
    private val config: ImapAccountConfig,
    private val password: String,
    private val context: Context,
    private val connectionPool: ImapConnectionPool? = null  // Optional: if null, creates pool internally
) : EmailProvider {
    override suspend fun archiveMessage(messageId: String) {}
    override suspend fun trashMessage(messageId: String) {}
    override suspend fun toggleMessageStar(messageId: String, starred: Boolean) {}

    companion object {
        private const val HEADER_MESSAGE_ID = "Message-ID"
        private const val HEADER_IN_REPLY_TO = "In-Reply-To"
        private const val HEADER_REFERENCES = "References"
        private const val HEADER_X_GM_LABELS = "X-GM-LABELS"
        private const val MIME_MULTIPART = "multipart/*"
        const val MIME_TEXT_PLAIN = "text/plain"
        const val MIME_TEXT_HTML = "text/html"
        private val HTML_STYLE_REGEX = Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE)
        private val HTML_SCRIPT_REGEX = Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private const val MAX_BODY_CHARS = 2 * 1024 * 1024
    }

    override val providerName: String = "imap"

    // Use provided pool or create one internally
    private val pool: ImapConnectionPool = connectionPool ?: ImapConnectionPool(
        config = config,
        credentialProvider = { password },
        tag = "ImapProvider:${config.username}"
    )
    
    private val folderNamesCache = ConcurrentHashMap<EmailFolder, String>()
    @Volatile private var foldersInitialized = false

    /** Ensure folder cache is populated. Called lazily on first use. */
    private suspend fun ensureFoldersInitialized() {
        if (foldersInitialized) return
        val names = pool.getFolderNames()
        folderNamesCache.putAll(names)
        foldersInitialized = true
    }

    /**
     * Entry point for all pool-backed IMAP operations. Ensures the folder-name
     * cache is populated BEFORE acquiring the pool's operation mutex — otherwise
     * a nested [ensureFoldersInitialized] inside [pool.withStore] would try to
     * re-acquire the same non-reentrant mutex and deadlock.
     */
    private suspend fun <T> withStore(block: suspend (Store) -> T): T {
        ensureFoldersInitialized()
        return pool.withStore(block)
    }

    private suspend fun getFolderName(folder: EmailFolder): String? {
        ensureFoldersInitialized()
        if (folder == EmailFolder.STARRED) return null // Handled via search or all folders
        val cached = folderNamesCache[folder]
        if (cached != null) return cached
        
        return when (folder) {
            EmailFolder.INBOX -> "INBOX"
            EmailFolder.SENT -> "Sent"
            EmailFolder.ARCHIVE -> "Archive"
            EmailFolder.TRASH -> "Trash"
            EmailFolder.SPAM -> "Spam"
            EmailFolder.DRAFT -> "Drafts"
            else -> null
        }
    }
    override suspend fun listThreads(
        folder: EmailFolder,
        maxResults: Int,
        pageToken: String?,
        query: String?,
        bodyFetchLimitMs: Long?,
        sinceDate: Long?,
        onProgress: ((Float) -> Unit)?
    ): ProviderThreadListResult = withStore { store ->
        val imapFolder = try {
            openListFolder(store, folder)
        } catch (e: Exception) {
            if (e.isMissingFolderFailure()) null else throw e
        } ?: return@withStore ProviderThreadListResult(emptyList(), null)

        try {
            imapFolder.open(Folder.READ_ONLY)
            val fetchResult: FetchResult?
            var nextToken: String? = null

            if (sinceDate != null) {
                // Incremental: only fetch messages newer than sinceDate (with 1 day buffer for date truncation)
                val buffer = 24L * 60 * 60 * 1000
                val dateTerm = jakarta.mail.search.ReceivedDateTerm(jakarta.mail.search.ComparisonTerm.GE, java.util.Date(sinceDate - buffer))
                val searchTerm = if (folder == EmailFolder.STARRED) {
                    jakarta.mail.search.AndTerm(dateTerm, jakarta.mail.search.FlagTerm(Flags(Flags.Flag.FLAGGED), true))
                } else {
                    dateTerm
                }
                val allNew = imapFolder.search(searchTerm)
                if (allNew.isEmpty()) return@withStore ProviderThreadListResult(emptyList(), null)

                val fromIndex = pageToken?.toIntOrNull() ?: 0
                if (fromIndex >= allNew.size) return@withStore ProviderThreadListResult(emptyList(), null)

                val toIndex = minOf(fromIndex + maxResults, allNew.size)
                val batch = newestImapPage(allNew.asList(), fromIndex, maxResults) { it.messageNumber }

                val profile = jakarta.mail.FetchProfile().apply {
                    add(jakarta.mail.FetchProfile.Item.ENVELOPE)
                    add(jakarta.mail.FetchProfile.Item.FLAGS)
                    add(jakarta.mail.FetchProfile.Item.CONTENT_INFO)
                    add(HEADER_MESSAGE_ID)
                    add(HEADER_REFERENCES)
                    add(HEADER_IN_REPLY_TO)
                    add(HEADER_X_GM_LABELS)
                }
                imapFolder.fetch(batch.toTypedArray(), profile)

                fetchResult = FetchResult(batch, toIndex)
                nextToken = if (toIndex < allNew.size) toIndex.toString() else null
            } else {
                val msgs = fetchMessagesForListing(imapFolder, folder, maxResults, pageToken)
                if (msgs == null) return@withStore ProviderThreadListResult(emptyList(), null)
                fetchResult = msgs
                nextToken = if (msgs.fetchStart > 1) (msgs.fetchStart - 1).toString() else null
            }

            val totalMsgs = fetchResult.messages.size.toFloat()
            val rawMessages = fetchResult.messages.mapIndexedNotNull { index, msg ->
                val raw = envelopeToRawMessage(msg, folder, bodyFetchLimitMs)
                onProgress?.invoke((index + 1) / totalMsgs)
                raw
            }

            val threads = ImapThreader.groupByReferences(rawMessages)
                .map { (threadId, msgs) -> ProviderThread(threadId, msgs) }
                .sortedByDescending { t -> t.messages.maxOfOrNull { it.date } ?: 0L }

            ProviderThreadListResult(threads, nextToken)
        } catch (e: Exception) {
            if (e.isMissingFolderFailure()) {
                ProviderThreadListResult(emptyList(), null)
            } else {
                throw e
            }
        } finally {
            if (imapFolder.isOpen) imapFolder.close(false)
        }
    }

    private suspend fun openListFolder(store: Store, folder: EmailFolder): Folder? {
        val result = if (folder == EmailFolder.STARRED) {
            store.getFolder(getFolderName(EmailFolder.INBOX) ?: "INBOX")
        } else {
            val folderName = getFolderName(folder) ?: return null
            store.getFolder(folderName)
        }
        return if (result.exists()) result else null
    }

    private data class FetchResult(val messages: List<jakarta.mail.Message>, val fetchStart: Int)

    private fun fetchMessagesForListing(
        folder: jakarta.mail.Folder,
        emailFolder: EmailFolder,
        maxResults: Int,
        pageToken: String?
    ): FetchResult? {
        val messages: List<jakarta.mail.Message>
        val start: Int

        if (emailFolder == EmailFolder.STARRED) {
            val allStarred = folder.search(FlagTerm(Flags(Flags.Flag.FLAGGED), true))
            if (allStarred.isEmpty()) return null
            messages = allStarred.takeLast(maxResults).toList()
            start = 1
        } else {
            val total = folder.messageCount
            if (total == 0) return null

            val offset = pageToken?.toIntOrNull() ?: total
            start = maxOf(1, offset - maxResults + 1)
            val end = offset
            if (start > end) return null
            messages = folder.getMessages(start, end).toList()
        }

        val profile = jakarta.mail.FetchProfile().apply {
            add(jakarta.mail.FetchProfile.Item.ENVELOPE)
            add(jakarta.mail.FetchProfile.Item.FLAGS)
            add(jakarta.mail.FetchProfile.Item.CONTENT_INFO)
            add(HEADER_MESSAGE_ID)
            add(HEADER_REFERENCES)
            add(HEADER_IN_REPLY_TO)
            add(HEADER_X_GM_LABELS)
        }
        folder.fetch(messages.toTypedArray(), profile)

        return FetchResult(messages, start)
    }

    private fun envelopeToRawMessage(msg: jakarta.mail.Message, folder: EmailFolder, bodyFetchLimitMs: Long?): ImapRawMessage? {
        val messageId = msg.getHeader(HEADER_MESSAGE_ID)?.firstOrNull() ?: return null
        val references = msg.getHeader(HEADER_REFERENCES)?.joinToString(" ") ?: ""
        val inReplyTo = msg.getHeader(HEADER_IN_REPLY_TO)?.firstOrNull() ?: ""
        val date = msg.sentDate?.time ?: msg.receivedDate?.time ?: 0L

        val fromAddrs = msg.from?.mapNotNull { it as? InternetAddress } ?: emptyList()
        val toAddrs = msg.getRecipients(Message.RecipientType.TO)?.mapNotNull { it as? InternetAddress } ?: emptyList()
        val ccAddrs = msg.getRecipients(Message.RecipientType.CC)?.mapNotNull { it as? InternetAddress } ?: emptyList()

        // Gmail's All Mail contains messages from every folder. Labeling a
        // message with only the searched folder would surface new INBOX mail on
        // the Archived tab (and vice versa). X-GM-LABELS carries the true
        // membership (e.g. "\Inbox \All"); non-Gmail servers don't send it.
        val folderSet = resolveFolderMembership(msg, folder)
        val isRead = msg.isSet(Flags.Flag.SEEN)
        val isStarred = msg.isSet(Flags.Flag.FLAGGED)
        if (isStarred) folderSet.add(EmailFolder.STARRED)
        val isDraft = msg.isSet(Flags.Flag.DRAFT)
        if (isDraft) folderSet.add(EmailFolder.DRAFT)

        // Headers-only listing: body content is fetched by the body backfill
        // (newest-first) or on-demand when a thread is opened.

        val providerMsg = ProviderMessage(
            id = messageId, threadId = messageId,
            subject = msg.subject ?: "",
            from = fromAddrs.firstOrNull()?.personal ?: fromAddrs.firstOrNull()?.address ?: "",
            fromEmail = fromAddrs.firstOrNull()?.address ?: "",
            to = toAddrs.joinToString(", ") { it.address },
            cc = ccAddrs.joinToString(", ") { it.address },
            bcc = "", snippet = "", body = "", bodyIsHtml = false,
            date = date, isRead = isRead, isStarred = isStarred,
            folders = folderSet, attachments = emptyList()
        )
        return ImapRawMessage(messageId, references, inReplyTo, date, providerMsg)
    }

    /**
     * Resolves the real folder membership of a listed message.
     *
     * Gmail's All Mail contains messages from every folder, so a message seen
     * there must not be labeled ARCHIVE-only — a new INBOX mail pulled on the
     * Archived tab would surface as archived instead of landing in the Inbox
     * tab. Gmail exposes the true membership via the X-GM-LABELS pseudo-header
     * (e.g. "\Inbox \All"); parse it when present. Non-Gmail servers don't
     * send it — fall back to the searched folder, plus INBOX for STARRED
     * listings (which search the INBOX folder with a FLAGGED term).
     */
    private fun resolveFolderMembership(msg: jakarta.mail.Message, searchedFolder: EmailFolder): MutableSet<EmailFolder> {
        val folderSet = mutableSetOf(searchedFolder)
        val gmLabels = msg.getHeader(HEADER_X_GM_LABELS)?.firstOrNull()
        if (!gmLabels.isNullOrBlank()) {
            gmLabels.split(' ').forEach { label ->
                when (label) {
                    "\\Inbox" -> folderSet.add(EmailFolder.INBOX)
                    "\\Sent" -> folderSet.add(EmailFolder.SENT)
                    "\\Draft" -> folderSet.add(EmailFolder.DRAFT)
                    "\\Trash" -> folderSet.add(EmailFolder.TRASH)
                    "\\Spam" -> folderSet.add(EmailFolder.SPAM)
                    "\\Starred" -> folderSet.add(EmailFolder.STARRED)
                    "\\All" -> folderSet.add(EmailFolder.ARCHIVE)
                    // Custom labels and \Important etc. map to no tab.
                }
            }
        } else if (searchedFolder == EmailFolder.STARRED) {
            folderSet.add(EmailFolder.INBOX)
        }
        return folderSet
    }

    override suspend fun getThread(threadId: String, folderHints: List<String>): ProviderThread = withStore { store ->
        val searchFolders = resolveSearchFolders(folderHints)
        val rawMessages = mutableListOf<ImapRawMessage>()

        for (folderName in searchFolders) {
            collectMessagesFromFolder(store, folderName, threadId, rawMessages)
        }

        if (rawMessages.isEmpty()) return@withStore ProviderThread(threadId, emptyList(), isComplete = false)

        val threadsMap = ImapThreader.groupByReferences(rawMessages.distinctBy { it.messageId })
        val messages = threadsMap.values.firstOrNull { messages -> messages.any { it.id == threadId } }
            ?: threadsMap.values.firstOrNull()
            ?: emptyList()
        // IMAP has no authoritative thread resource. Reference searches can
        // miss messages in custom folders, so this result must never drive
        // deletion of locally stored thread members.
        ProviderThread(threadId, messages, isComplete = false)
    }

    private fun collectMessagesFromFolder(
        store: Store,
        folderName: String,
        threadId: String,
        rawMessages: MutableList<ImapRawMessage>
    ) {
        val f = store.getFolder(folderName)
        if (!f.exists()) return

        try {
            f.open(Folder.READ_ONLY)
            val orTerm = jakarta.mail.search.OrTerm(
                jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, threadId),
                jakarta.mail.search.OrTerm(
                    jakarta.mail.search.HeaderTerm(HEADER_REFERENCES, threadId),
                    jakarta.mail.search.HeaderTerm(HEADER_IN_REPLY_TO, threadId)
                )
            )
            val matchingMessages = f.search(orTerm)
            if (matchingMessages.isEmpty()) return

            val profile = jakarta.mail.FetchProfile().apply {
                add(jakarta.mail.FetchProfile.Item.ENVELOPE)
                add(jakarta.mail.FetchProfile.Item.FLAGS)
                add(jakarta.mail.FetchProfile.Item.CONTENT_INFO)
            }
            f.fetch(matchingMessages, profile)

            for (msg in matchingMessages) {
                val raw = threadMessageToRaw(msg, threadId) ?: continue
                rawMessages.add(raw)
            }
        } catch (e: Exception) {
            if (!e.isMissingFolderFailure()) throw e
        } finally {
            if (f.isOpen) f.close(false)
        }
    }

    private fun threadMessageToRaw(msg: jakarta.mail.Message, threadId: String): ImapRawMessage? {
        val messageId = msg.getHeader(HEADER_MESSAGE_ID)?.firstOrNull() ?: return null
        val references = msg.getHeader(HEADER_REFERENCES)?.joinToString(" ") ?: ""
        val inReplyTo = msg.getHeader(HEADER_IN_REPLY_TO)?.firstOrNull() ?: ""
        val date = msg.sentDate?.time ?: msg.receivedDate?.time ?: 0L

        val fromAddrs = msg.from?.mapNotNull { it as? InternetAddress } ?: emptyList()
        val toAddrs = msg.getRecipients(Message.RecipientType.TO)?.mapNotNull { it as? InternetAddress } ?: emptyList()
        val ccAddrs = msg.getRecipients(Message.RecipientType.CC)?.mapNotNull { it as? InternetAddress } ?: emptyList()

        val folderSet = mutableSetOf<EmailFolder>()
        val fname = msg.folder.name
        folderNamesCache.entries.find { it.value == fname }?.key?.let { folderSet.add(it) }

        val isRead = msg.isSet(Flags.Flag.SEEN)
        val isStarred = msg.isSet(Flags.Flag.FLAGGED)
        if (isStarred) folderSet.add(EmailFolder.STARRED)
        val isDraft = msg.isSet(Flags.Flag.DRAFT)
        if (isDraft) folderSet.add(EmailFolder.DRAFT)

        val state = BodyParseState(messageId = messageId)
        // Lazy part access: JavaMail fetches only the MIME parts we touch
        // (text/plain, text/html) via individual IMAP FETCH commands — no need
        // to download the entire raw message.  The old readBodyCapped approach
        // truncated at 256 KB which cut through base64 attachments and broke
        // HTML decoding for large messages.
        try {
            processPart(msg, state)
        } catch (e: Exception) {
            throw ProviderContentException("Could not fetch or parse message $messageId", e)
        }

        val preCleanHtml = state.htmlBody
            .replace(HTML_STYLE_REGEX, " ")
            .replace(HTML_SCRIPT_REGEX, " ")
            
        val cleanHtml = try {
            @Suppress("DEPRECATION")
            android.text.Html.fromHtml(preCleanHtml).toString()
        } catch (e: Exception) {
            preCleanHtml.replace(Regex("<[^>]+>"), " ")
        }



        var plainClean = state.plainBody
            .replace(Regex("=+[ \t]*"), " ")
            .replace(Regex("[ \t]+"), " ")          // collapse horizontal whitespace only
            .replace(Regex("(\\r?\\n){3,}"), "\n\n") // cap runs of blank lines at 2
            .trim()
            
        if (plainClean.isEmpty() || plainClean.contains("@media") || plainClean.contains("{") || plainClean.contains("@import") || plainClean.contains("<!--")) {
            plainClean = cleanHtml.replace(Regex("\\s+"), " ").trim()
        }

        val body = state.htmlBody.ifEmpty { plainClean.replace("\n", "<br>") }
        val snippet = plainClean.replace(Regex("\\s+"), " ").trim().take(150)

        val providerMsg = ProviderMessage(
            id = messageId, threadId = threadId,
            subject = msg.subject ?: "",
            from = fromAddrs.firstOrNull()?.personal ?: fromAddrs.firstOrNull()?.address ?: "",
            fromEmail = fromAddrs.firstOrNull()?.address ?: "",
            to = toAddrs.joinToString(", ") { it.address },
            cc = ccAddrs.joinToString(", ") { it.address },
            bcc = "", snippet = snippet, body = body, bodyIsHtml = state.bodyIsHtml,
            date = date, isRead = isRead, isStarred = isStarred,
            folders = folderSet, attachments = state.attachments
        )
        return ImapRawMessage(messageId, references, inReplyTo, date, providerMsg)
    }

    override suspend fun getAttachmentBytes(messageId: String, attachmentId: String): ByteArray? = withStore { store ->
        val searchFolders = folderNamesCache.values.distinct()

        for (folderName in searchFolders) {
            val result = findAttachmentInFolder(store, folderName, messageId, attachmentId)
            if (result != null) return@withStore result
        }
        null
    }

    private fun findAttachmentInFolder(store: Store, folderName: String, messageId: String, attachmentId: String): ByteArray? {
        val f = store.getFolder(folderName)
        if (!f.exists()) return null

        try {
            f.open(Folder.READ_ONLY)
            val messages = f.search(jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, messageId))
            if (messages.isEmpty()) return null
            return searchPart(messages[0], attachmentId)
        } catch (e: Exception) {
            return null
        } finally {
            if (f.isOpen) f.close(false)
        }
    }

    private suspend fun moveThread(threadId: String, targetFolder: EmailFolder) = withStore { store ->
        val targetName = getFolderName(targetFolder) ?: return@withStore
        val destFolder = store.getFolder(targetName)
        if (!destFolder.exists()) destFolder.create(Folder.HOLDS_MESSAGES)

        // Search all cached folders for this thread, not just INBOX
        for (srcName in folderNamesCache.values) {
            val srcFolder = store.getFolder(srcName)
            if (!srcFolder.exists()) continue

            try {
                srcFolder.open(Folder.READ_WRITE)
                val messages = srcFolder.search(jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, threadId))
                if (messages.isNotEmpty()) {
                    srcFolder.copyMessages(messages, destFolder)
                    srcFolder.setFlags(messages, Flags(Flags.Flag.DELETED), true)
                    srcFolder.expunge()
                }
            } catch (e: Exception) {
                // Ignore
            } finally {
                if (srcFolder.isOpen) srcFolder.close(false)
            }
        }
    }

    override suspend fun archiveThread(threadId: String) {
        moveThread(threadId, EmailFolder.ARCHIVE)
    }

    private suspend fun moveThreadBetween(
        threadId: String,
        source: EmailFolder,
        destination: EmailFolder
    ) = withStore { store ->
        val srcName = getFolderName(source) ?: return@withStore
        val destName = getFolderName(destination) ?: return@withStore
        val srcFolder = store.getFolder(srcName)
        val destFolder = store.getFolder(destName)
        if (!srcFolder.exists()) return@withStore

        try {
            srcFolder.open(Folder.READ_WRITE)
            val messages = srcFolder.search(jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, threadId))
            if (messages.isNotEmpty()) {
                srcFolder.copyMessages(messages, destFolder)
                srcFolder.setFlags(messages, Flags(Flags.Flag.DELETED), true)
                srcFolder.expunge()
            }
        } catch (e: Exception) {
            // Ignore folder open/search errors and leave the thread in place
        } finally {
            if (srcFolder.isOpen) srcFolder.close(true)
        }
    }

    override suspend fun unarchiveThread(threadId: String) {
        moveThreadBetween(threadId, EmailFolder.ARCHIVE, EmailFolder.INBOX)
    }

    override suspend fun trashThread(threadId: String) {
        moveThread(threadId, EmailFolder.TRASH)
    }

    override suspend fun restoreThread(threadId: String) {
        moveThreadBetween(threadId, EmailFolder.TRASH, EmailFolder.INBOX)
    }

    override suspend fun permanentlyDeleteThread(threadId: String) = withStore { store ->
        val srcName = getFolderName(EmailFolder.TRASH) ?: return@withStore
        val f = store.getFolder(srcName)
        if (!f.exists()) return@withStore

        try {
            f.open(Folder.READ_WRITE)
            val messages = f.search(jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, threadId))
            if (messages.isNotEmpty()) {
                f.setFlags(messages, Flags(Flags.Flag.DELETED), true)
                f.expunge()
            }
        } catch (e: Exception) {
            // Ignore
        } finally {
            if (f.isOpen) f.close(true)
        }
    }

    private suspend fun updateFlag(threadId: String, flag: Flags.Flag, set: Boolean) = withStore { store ->
        val searchFolders = listOfNotNull(
            folderNamesCache[EmailFolder.INBOX],
            folderNamesCache[EmailFolder.ARCHIVE]
        ).distinct()

        for (folderName in searchFolders) {
            val f = store.getFolder(folderName)
            if (f.exists()) {
                try {
                    f.open(Folder.READ_WRITE)
                    val messages = f.search(jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, threadId))
                    if (messages.isNotEmpty()) {
                        f.setFlags(messages, Flags(flag), set)
                    }
                } catch (e: Exception) {
                    // Ignore
                } finally {
                    if (f.isOpen) f.close(false)
                }
            }
        }
    }

    override suspend fun toggleStar(threadId: String, starred: Boolean) {
        updateFlag(threadId, Flags.Flag.FLAGGED, starred)
    }

    override suspend fun markRead(threadId: String, read: Boolean) {
        updateFlag(threadId, Flags.Flag.SEEN, read)
    }

    override suspend fun batchMarkRead(messageIds: List<String>) = withStore { store ->
        val searchFolders = listOfNotNull(
            folderNamesCache[EmailFolder.INBOX],
            folderNamesCache[EmailFolder.ARCHIVE]
        ).distinct()

        for (folderName in searchFolders) {
            val f = store.getFolder(folderName)
            if (f.exists()) {
                f.open(Folder.READ_WRITE)
                try {
                    messageIds.chunked(100).forEach { chunk ->
                        val terms = chunk.map { jakarta.mail.search.HeaderTerm(HEADER_MESSAGE_ID, it) }.toTypedArray()
                        val orTerm = jakarta.mail.search.OrTerm(terms)
                        val messages = f.search(orTerm)
                        if (messages.isNotEmpty()) {
                            f.setFlags(messages, Flags(Flags.Flag.SEEN), true)
                        }
                    }
                } finally {
                    f.close(false)
                }
            }
        }
    }

    override suspend fun sendEmail(
        from: String,
        to: String,
        subject: String,
        body: String,
        options: SendEmailOptions
    ): SendEmailResult? = withContext(Dispatchers.IO) {
        val props = buildSmtpProps(from)
        val session = Session.getInstance(props, object : jakarta.mail.Authenticator() {
            override fun getPasswordAuthentication() = jakarta.mail.PasswordAuthentication(config.username, password)
        })

        val message = buildMimeMessage(session, from, to, subject, body, options)
        Transport.send(message)
        saveToSentFolder(message)
        SendEmailResult(messageId = message.messageID, threadId = message.messageID)
    }
    /** Verify SMTP connectivity and auth with the stored config without
     *  sending anything. Used by the setup flow so a broken/blank SMTP
     *  configuration is caught at account creation instead of at first send
     *  (where it used to silently fail against localhost:25). */
    suspend fun testSmtpConnection(from: String = config.username) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val session = Session.getInstance(buildSmtpProps(from), object : jakarta.mail.Authenticator() {
            override fun getPasswordAuthentication() = jakarta.mail.PasswordAuthentication(config.username, password)
        })
        val transport = session.getTransport()
        try {
            transport.connect()
        } finally {
            try { transport.close() } catch (_: Exception) {}
        }
    }

    private fun buildMimeMessage(
        session: Session,
        from: String,
        to: String,
        subject: String,
        body: String,
        options: SendEmailOptions
    ): MimeMessage = MimeMessage(session).apply {
        setFrom(InternetAddress(from))
        setRecipients(Message.RecipientType.TO, InternetAddress.parse(to))
        if (options.cc.isNotBlank()) setRecipients(Message.RecipientType.CC, InternetAddress.parse(options.cc))
        if (options.bcc.isNotBlank()) setRecipients(Message.RecipientType.BCC, InternetAddress.parse(options.bcc))
        this.subject = subject
        if (options.inReplyToMessageId != null) {
            setHeader(HEADER_IN_REPLY_TO, options.inReplyToMessageId)
        }
        val refs = options.references?.takeIf { it.isNotBlank() }
            ?: options.inReplyToMessageId
        if (refs != null) {
            setHeader(HEADER_REFERENCES, refs)
        }
        if (options.attachments.isEmpty()) {
            setContent(body, "text/html; charset=utf-8")
        } else {
            val multipart = MimeMultipart().apply {
                addBodyPart(MimeBodyPart().also { it.setContent(body, "text/html; charset=utf-8") })
                for (att in options.attachments) {
                    val bytes = context.contentResolver.openInputStream(att.uri)?.use { it.readBytes() } ?: continue
                    addBodyPart(MimeBodyPart().also {
                        it.dataHandler = jakarta.activation.DataHandler(jakarta.mail.util.ByteArrayDataSource(bytes, att.mimeType))
                        it.fileName = att.name
                    })
                }
            }
            setContent(multipart)
        }
        saveChanges()
    }

    override suspend fun getSendAsAliases(): List<SendAsAlias> {
        // IMAP/SMTP doesn't have a "send-as" alias API
        return emptyList()
    }

    private fun matchFolder(lower: String): EmailFolder? {
        // Strip [Gmail]/ prefix for Gmail accounts
        val normalized = lower.removePrefix("[gmail]/").trim()
        return when {
            normalized.endsWith("inbox") || normalized == "inbox" -> EmailFolder.INBOX
            // Gmail: "[Gmail]/Sent Mail" → Sent
            normalized.contains("sent") || normalized == "sent items" || normalized == "sent messages" -> EmailFolder.SENT
            // Gmail: "[Gmail]/All Mail" → Archive
            normalized.contains("archive") || normalized.contains("all mail") -> EmailFolder.ARCHIVE
            // Gmail: "[Gmail]/Trash" → Trash
            normalized.contains("trash") || normalized == "deleted messages" || normalized == "deleted items" || normalized == "bin" -> EmailFolder.TRASH
            // Gmail: "[Gmail]/Spam" → Spam
            normalized.contains("spam") || normalized == "junk" -> EmailFolder.SPAM
            // Gmail: "[Gmail]/Drafts" → Drafts
            normalized.contains("draft") -> EmailFolder.DRAFT
            // Gmail: "[Gmail]/Starred" → Starred
            normalized.contains("starred") || normalized.contains("flagged") -> EmailFolder.STARRED
            else -> null
        }
    }

    private fun collectAttachments(part: Part, attachments: MutableList<EmailAttachmentInfo>, messageId: String) {
        try {
            val disposition = part.disposition
            val contentType = part.contentType.lowercase()
            val contentId = part.getHeader("Content-ID")?.firstOrNull()?.removeSurrounding("<", ">")

            if (Part.ATTACHMENT.equals(disposition, ignoreCase = true) ||
                (disposition == null && contentType.contains("application/") && contentId == null)) {
                val name = part.fileName ?: "attachment"
                attachments.add(EmailAttachmentInfo(id = name, messageId = messageId, mimeType = contentType.substringBefore(";"), name = name, size = part.size))
            } else if (part.isMimeType(MIME_MULTIPART)) {
                val mp = toMultipart(part)
                for (i in 0 until mp.count) {
                    collectAttachments(mp.getBodyPart(i), attachments, messageId)
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("ImapProvider", "collectAttachments error: ${e.message}")
        }
    }
    private fun processPart(part: Part, state: BodyParseState) {
        val disposition = part.disposition
        val contentType = part.contentType.lowercase()
        val contentId = part.getHeader("Content-ID")?.firstOrNull()?.removeSurrounding("<", ">")


        val isAttachment = Part.ATTACHMENT.equals(disposition, ignoreCase = true) ||
            (disposition == null && contentType.contains("application/") && contentId == null)
        val mimeType = contentType.substringBefore(";")

        when {
            isAttachment -> {
                val name = part.fileName ?: "attachment"
                state.attachments.add(EmailAttachmentInfo(id = name, messageId = state.messageId, mimeType = mimeType, name = name, size = part.size))
            }
            part.isMimeType(MIME_TEXT_PLAIN) && state.plainBody.isEmpty() -> {
                state.plainBody = part.getBodyText(MAX_BODY_CHARS)
            }
            part.isMimeType(MIME_TEXT_HTML) && state.htmlBody.isEmpty() -> {
                state.htmlBody = part.getBodyText(MAX_BODY_CHARS)
                state.bodyIsHtml = true
            }
            part.isMimeType(MIME_MULTIPART) -> {
                val mp = toMultipart(part)
                for (i in 0 until mp.count) {
                    processPart(mp.getBodyPart(i), state)
                }
            }
        }
    }


    private fun toMultipart(part: Part): Multipart {
        val content = part.content
        return when (content) {
            is Multipart -> content
            is java.io.InputStream -> {
                jakarta.mail.internet.MimeMultipart(jakarta.mail.util.ByteArrayDataSource(content, part.contentType))
            }
            else -> throw MessagingException("Unsupported multipart content: ${content?.javaClass?.name}")
        }
    }

    private fun searchPart(part: Part, attachmentId: String): ByteArray? {
        if (part.fileName == attachmentId) {
            return part.inputStream.use { it.readBytes() }
        }
        if (part.isMimeType(MIME_MULTIPART)) {
            val mp = part.content as? Multipart ?: return null
            for (i in 0 until mp.count) {
                val result = searchPart(mp.getBodyPart(i), attachmentId)
                if (result != null) return result
            }
        }
        return null
    }

    private fun buildSmtpProps(from: String): Properties {
        val props = Properties()
        val eff = config.effectiveSmtp()
        val protocol = if (eff.useSsl) "smtps" else "smtp"
        android.util.Log.i("ImapProvider", "SMTP props: protocol=$protocol host=${eff.host} port=${eff.port} ssl=${eff.useSsl} startTls=${eff.startTls}")
        props["mail.transport.protocol"] = protocol
        props["mail.$protocol.host"] = eff.host
        props["mail.$protocol.auth"] = "true"
        if (eff.startTls) props["mail.$protocol.starttls.enable"] = "true"
        props["mail.$protocol.connectiontimeout"] = "15000"
        props["mail.$protocol.timeout"] = "15000"
        props["mail.$protocol.writetimeout"] = "15000"
        // All keys must be prefixed with the ACTIVE protocol. The old
        // hardcoded `mail.smtp.*` keys were silent no-ops under `smtps`
        // (Gmail/Yahoo/Zoho 465 presets), leaving HELO hostname and quitwait
        // at JavaMail defaults and — critically — server-identity checks off.
        props["mail.$protocol.localhost"] = config.heloDomain(from)
        props["mail.$protocol.quitwait"] = "false"
        props["mail.$protocol.ssl.protocols"] = "TLSv1.2 TLSv1.3"
        if (eff.useSsl || eff.startTls) props["mail.$protocol.ssl.checkserveridentity"] = "true"
        if (eff.startTls) props["mail.$protocol.starttls.required"] = "true"
        return props
    }

    private fun resolveSearchFolders(hints: List<String>): List<String> {
        val allFolders = folderNamesCache.values.toList()
        if (hints.isEmpty()) {
            return listOfNotNull(
                folderNamesCache[EmailFolder.INBOX],
                folderNamesCache[EmailFolder.SENT],
                folderNamesCache[EmailFolder.ARCHIVE]
            ).distinct()
        }
        val mapped = hints.mapNotNull { hint ->
            try { folderNamesCache[EmailFolder.valueOf(hint)] } catch (_: Exception) { null }
        }
        // Hints prioritize the likely mailbox, then the remaining known folders
        // complete the search so stale labels cannot make Trash/Spam/Drafts fail.
        return (mapped + allFolders).distinct()
    }

    private suspend fun saveToSentFolder(message: jakarta.mail.Message) {
        try {
            val sentName = getFolderName(EmailFolder.SENT) ?: return
            withStore { store ->
                val sentFolder = store.getFolder(sentName)
                if (sentFolder.exists()) {
                    sentFolder.open(Folder.READ_WRITE)
                    try {
                        message.setFlag(Flags.Flag.SEEN, true)
                        sentFolder.appendMessages(arrayOf(message))
                    } finally {
                        sentFolder.close(false)
                    }
                }
            }
        } catch (e: Exception) {
            // Best-effort: the email was already delivered via SMTP. A failure
            // here (e.g. the IMAP pool is saturated or the server kicked us)
            // must never surface as a send failure — that makes users retry
            // and send duplicates.
            android.util.Log.w("ImapProvider", "Failed to save to Sent folder", e)
        }
    }

    private data class BodyParseState(
        val messageId: String,
        var plainBody: String = "",
        var htmlBody: String = "",
        var bodyIsHtml: Boolean = false,
        val attachments: MutableList<EmailAttachmentInfo> = mutableListOf()
    )

}

private fun Part.getBodyText(maxChars: Int): String {
    return when (val c = content) {
            is String -> c.take(maxChars).withTruncationMarker(c.length > maxChars)
            is java.io.InputStream -> {
                val charset = java.nio.charset.Charset.forName(contentType.charsetOrUtf8())
                // Decode Content-Transfer-Encoding (base64, quoted-printable, etc.)
                val encoding = (this as? jakarta.mail.internet.MimePart)?.encoding
                val decodedStream = if (encoding != null) {
                    jakarta.mail.internet.MimeUtility.decode(c, encoding)
                } else {
                    c
                }
                decodedStream.bufferedReader(charset).use { reader ->
                    val output = StringBuilder(minOf(maxChars, 64 * 1024))
                    val buffer = CharArray(8192)
                    var truncated = false
                    while (output.length < maxChars) {
                        val read = reader.read(buffer, 0, minOf(buffer.size, maxChars - output.length))
                        if (read < 0) break
                        output.append(buffer, 0, read)
                    }
                    if (output.length == maxChars && reader.read() >= 0) truncated = true
                    output.toString().withTruncationMarker(truncated)
                }
            }
            else -> throw MessagingException("Unsupported text content: ${c?.javaClass?.name}")
        }
}

private fun String.withTruncationMarker(truncated: Boolean): String =
    if (truncated) this + "\n\n[Message truncated for display]" else this

private fun Throwable.isMissingFolderFailure(): Boolean {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is FolderNotFoundException ||
            cause.message.orEmpty().contains("NONEXISTENT", ignoreCase = true) ||
            cause.message.orEmpty().contains("unknown mailbox", ignoreCase = true)
        ) return true
        cause = cause.cause
    }
    return false
}

private val EXTRACT_SNIPPET_HTML_REGEX = Regex("<[^>]+>")

private fun extractSnippet(part: jakarta.mail.Part): String {
    return try {
        val content = part.content
        val text = when {
            part.isMimeType(ImapProvider.MIME_TEXT_PLAIN) -> (content as? String) ?: ""
            part.isMimeType(ImapProvider.MIME_TEXT_HTML) -> (content as? String)?.replace(EXTRACT_SNIPPET_HTML_REGEX, " ") ?: ""
            content is Multipart -> {
                var result = ""
                for (i in 0 until content.count) {
                    val bp = content.getBodyPart(i)
                    val partContent = try { bp.content as? String } catch (_: Exception) { null }
                    when {
                        bp.isMimeType(ImapProvider.MIME_TEXT_PLAIN) -> { result = partContent ?: ""; break }
                        bp.isMimeType(ImapProvider.MIME_TEXT_HTML) && result.isEmpty() ->
                            result = partContent?.replace(EXTRACT_SNIPPET_HTML_REGEX, " ") ?: ""
                        bp.isMimeType("multipart/*") && result.isEmpty() ->
                            result = extractSnippet(bp)
                    }
                }
                result
            }
            else -> ""
        }
        text.replace(Regex("\\s+"), " ").trim().take(150)
    } catch (_: Exception) { "" }
}

private fun String.charsetOrUtf8(): String =
    Regex("charset=[\"']?([\\w-]+)[\"']?", RegexOption.IGNORE_CASE)
        .find(this)?.groupValues?.get(1) ?: "UTF-8"
