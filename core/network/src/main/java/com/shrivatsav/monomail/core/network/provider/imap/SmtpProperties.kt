package com.shrivatsav.monomail.core.network.provider.imap

import java.util.Properties

internal fun buildSmtpProperties(config: ImapAccountConfig, from: String): Properties {
    val props = Properties()
    val eff = config.effectiveSmtp()
    val protocol = if (eff.useSsl) "smtps" else "smtp"
    props["mail.transport.protocol"] = protocol
    props["mail.$protocol.host"] = eff.host
    props["mail.$protocol.port"] = eff.port.toString()
    props["mail.$protocol.auth"] = "true"
    if (eff.startTls) props["mail.$protocol.starttls.enable"] = "true"
    props["mail.$protocol.connectiontimeout"] = "15000"
    props["mail.$protocol.timeout"] = "15000"
    props["mail.$protocol.writetimeout"] = "15000"
    props["mail.$protocol.localhost"] = config.heloDomain(from)
    props["mail.$protocol.quitwait"] = "false"
    props["mail.$protocol.ssl.protocols"] = "TLSv1.2 TLSv1.3"
    if (eff.useSsl || eff.startTls) props["mail.$protocol.ssl.checkserveridentity"] = "true"
    if (eff.startTls) props["mail.$protocol.starttls.required"] = "true"
    return props
}
