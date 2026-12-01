package com.shrivatsav.monomail.core.network.provider.imap

import org.junit.Assert.*
import org.junit.Test

class SmtpPropertiesTest {
    private fun config(port: Int, ssl: Boolean, startTls: Boolean) = ImapAccountConfig(
        imapHost = "imap.example.com", imapPort = 993, imapSsl = true, imapStartTls = false,
        smtpHost = "smtp.example.com", smtpPort = port, smtpSsl = ssl, smtpStartTls = startTls,
        username = "fixture@example.com"
    )

    @Test
    fun startTlsSubmissionUsesConfiguredPort() {
        val props = buildSmtpProperties(config(587, false, true), "fixture@example.com")
        assertEquals("smtp", props.getProperty("mail.transport.protocol"))
        assertEquals("587", props.getProperty("mail.smtp.port"))
        assertEquals("true", props.getProperty("mail.smtp.starttls.enable"))
        assertEquals("true", props.getProperty("mail.smtp.starttls.required"))
        assertEquals("true", props.getProperty("mail.smtp.ssl.checkserveridentity"))
        assertEquals("true", props.getProperty("mail.smtp.auth"))
    }

    @Test
    fun implicitTlsUsesConfiguredPort() {
        val props = buildSmtpProperties(config(465, true, false), "fixture@example.com")
        assertEquals("smtps", props.getProperty("mail.transport.protocol"))
        assertEquals("465", props.getProperty("mail.smtps.port"))
        assertEquals("true", props.getProperty("mail.smtps.ssl.checkserveridentity"))
    }

    @Test
    fun nonDefaultSubmissionPortIsPreserved() {
        val props = buildSmtpProperties(config(2525, false, true), "fixture@example.com")
        assertEquals("2525", props.getProperty("mail.smtp.port"))
        assertEquals("true", props.getProperty("mail.smtp.starttls.required"))
    }

    @Test
    fun existingPort587NormalizationRetainsStartTls() {
        val props = buildSmtpProperties(config(587, true, false), "fixture@example.com")
        assertEquals("smtp", props.getProperty("mail.transport.protocol"))
        assertEquals("587", props.getProperty("mail.smtp.port"))
        assertEquals("true", props.getProperty("mail.smtp.starttls.required"))
    }
}
