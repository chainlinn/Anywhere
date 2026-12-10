package dev.anywhere.core.ssh

import java.io.IOException

enum class SshAuthMode {
    DEVICE_KEY,
    PASSWORD,
    IMPORTED_KEY,
}

/**
 * Pure IP-level host configuration — Anywhere never cares what machine the IP belongs to;
 * any reachable IP/hostname running untouched `hc` works identically.
 */
data class IpHostConfig(
    val id: String,
    val label: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authMode: SshAuthMode = SshAuthMode.PASSWORD,
    val password: String = "",
    val privateKeyPem: String = "",
    val privateKeyPassphrase: String = "",
    val hcPath: String = "",
    val sessionName: String = "",
    val pinnedHostKeySha256: String? = null,
    val enabled: Boolean = true,
) {
    val displayTitle: String
        get() = label.trim().ifBlank { host.trim() }

    val endpointLabel: String
        get() = if (port == 22) host.trim() else "${host.trim()}:$port"
}

/** Thrown before credentials are sent when an IP host has no pinned host key yet (TOFU). */
class HostKeyUntrustedException(
    val host: String,
    val port: Int,
    val algorithm: String,
    val sha256Fingerprint: String,
) : IOException("Unverified SSH host key for $host:$port ($algorithm $sha256Fingerprint)")

/** Thrown as a hard security stop when a previously pinned IP host presents a different key. */
class HostKeyChangedException(
    val host: String,
    val port: Int,
    val algorithm: String,
    val expectedSha256: String,
    val actualSha256: String,
) : IOException("SSH HOST KEY CHANGED for $host:$port! Expected $expectedSha256, got $actualSha256")

/**
 * Thrown on permanent SSH authentication failure (wrong password or rejected public key).
 * Callers must pause auto-reconnect instead of looping and triggering server-side fail2ban.
 */
class SshAuthenticationException(
    val endpoint: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
