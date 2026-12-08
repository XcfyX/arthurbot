package dev.mibot.runtime.diagnostics

/** Defense in depth for diagnostic strings; exports still use an explicit field allowlist. */
fun diagnosticText(value: String): String = dev.mibot.core.security.Redaction.text(value).take(600)
