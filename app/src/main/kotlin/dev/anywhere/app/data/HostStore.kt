package dev.anywhere.app.data

import android.content.Context
import dev.anywhere.core.ssh.Ed25519KeyTools
import dev.anywhere.core.ssh.GeneratedEd25519Key
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.ssh.SshAuthMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class StoredHostDto(
    val id: String,
    val label: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authMode: String = SshAuthMode.PASSWORD.name,
    val password: String = "",
    val privateKeyPem: String = "",
    val privateKeyPassphrase: String = "",
    val hcPath: String = "",
    val sessionName: String = "",
    val pinnedHostKeySha256: String? = null,
    val enabled: Boolean = true,
) {
    fun toConfig(): IpHostConfig = IpHostConfig(
        id = id,
        label = label,
        host = host,
        port = port,
        username = username,
        authMode = runCatching { SshAuthMode.valueOf(authMode) }.getOrDefault(SshAuthMode.PASSWORD),
        password = password,
        privateKeyPem = privateKeyPem,
        privateKeyPassphrase = privateKeyPassphrase,
        hcPath = hcPath,
        sessionName = sessionName,
        pinnedHostKeySha256 = pinnedHostKeySha256,
        enabled = enabled,
    )

    companion object {
        fun fromConfig(c: IpHostConfig) = StoredHostDto(
            id = c.id,
            label = c.label,
            host = c.host,
            port = c.port,
            username = c.username,
            authMode = c.authMode.name,
            password = c.password,
            privateKeyPem = c.privateKeyPem,
            privateKeyPassphrase = c.privateKeyPassphrase,
            hcPath = c.hcPath,
            sessionName = c.sessionName,
            pinnedHostKeySha256 = c.pinnedHostKeySha256,
            enabled = c.enabled,
        )
    }
}

@Serializable
data class StoredDeviceKeyDto(
    val privateKeyPkcs8Pem: String,
    val openSshPublicKey: String,
    val fingerprintSha256: String,
)

@Serializable
data class MachineProfileDto(
    val kind: String? = null,
    val pinned: Boolean = false,
    val archived: Boolean = false,
) {
    val isDefault: Boolean get() = kind == null && !pinned && !archived
}

@Serializable
data class StoredSessionBriefDto(
    val goal: String = "",
    val now: String = "",
    val next: String = "",
    val usedModelId: String = "",
    val signature: String = "",
    val updatedMs: Long = 0L,
)

@Serializable
data class AppPrefsDto(
    val darkTheme: Boolean = true,
    val terminalFontSp: Float = 13f,
    val fitPhoneOnOpen: Boolean = false,
    val selectedSummaryModelKey: String? = null,
    val machineProfiles: Map<String, MachineProfileDto> = emptyMap(),
    val expandedMachineIds: List<String> = emptyList(),
    val expandedSpaceIds: List<String> = emptyList(),
    val skippedUpdateVersion: String = "",
    val lastUpdateCheckMs: Long = 0L,
    val timelinePins: Map<String, String> = emptyMap(),
    val timelineBriefCache: Map<String, StoredSessionBriefDto> = emptyMap(),
    val dismissedDoneTurns: Map<String, Long> = emptyMap(),
)

class HostStore(context: Context) {
    private val vault = KeystoreVault(context)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    fun loadHosts(): List<IpHostConfig> {
        val raw = vault.readEncrypted(HOSTS_FILE) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<StoredHostDto>>(raw).map { it.toConfig() }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveHosts(hosts: List<IpHostConfig>) {
        val raw = json.encodeToString(hosts.map(StoredHostDto::fromConfig))
        vault.writeEncrypted(HOSTS_FILE, raw)
    }

    @Synchronized
    fun getOrCreateDeviceKey(): GeneratedEd25519Key {
        val raw = vault.readEncrypted(DEVICE_KEY_FILE)
        if (raw != null) {
            runCatching { json.decodeFromString<StoredDeviceKeyDto>(raw) }.getOrNull()?.let {
                return GeneratedEd25519Key(it.privateKeyPkcs8Pem, it.openSshPublicKey, it.fingerprintSha256)
            }
        }
        val created = Ed25519KeyTools.generateDeviceKey("anywhere@android")
        vault.writeEncrypted(
            DEVICE_KEY_FILE,
            json.encodeToString(
                StoredDeviceKeyDto(created.privateKeyPkcs8Pem, created.openSshPublicKey, created.fingerprintSha256),
            ),
        )
        return created
    }

    @Synchronized
    fun loadPrefs(): AppPrefsDto {
        val raw = vault.readEncrypted(PREFS_FILE) ?: return AppPrefsDto()
        return runCatching { json.decodeFromString<AppPrefsDto>(raw) }.getOrDefault(AppPrefsDto())
    }

    @Synchronized
    fun savePrefs(prefs: AppPrefsDto) {
        vault.writeEncrypted(PREFS_FILE, json.encodeToString(prefs))
    }

    companion object {
        private const val HOSTS_FILE = "hosts.v1.enc"
        private const val DEVICE_KEY_FILE = "device_ed25519.v1.enc"
        private const val PREFS_FILE = "prefs.v1.enc"
    }
}
