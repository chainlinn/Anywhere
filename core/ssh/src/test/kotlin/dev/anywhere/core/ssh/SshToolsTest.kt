package dev.anywhere.core.ssh

import net.schmizz.sshj.common.KeyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshToolsTest {

    @Test
    fun generatesValidOpenSshEd25519KeypairAndLoadsIntoSshjProvider() {
        val key = Ed25519KeyTools.generateDeviceKey("test@anywhere")
        assertTrue(key.privateKeyPkcs8Pem.contains("BEGIN PRIVATE KEY"))
        assertTrue(key.openSshPublicKey.startsWith("ssh-ed25519 "))
        assertTrue(key.openSshPublicKey.endsWith(" test@anywhere"))
        assertTrue(key.fingerprintSha256.startsWith("SHA256:"))

        val provider = Ed25519KeyTools.tryLoadPkcs8Ed25519KeyProvider(key.privateKeyPkcs8Pem)
        assertNotNull(provider)
        assertEquals(KeyType.ED25519, provider!!.type)
        assertEquals(key.fingerprintSha256, Ed25519KeyTools.computeHostKeySha256(provider.public))
    }

    @Test
    fun buildsSafeRemoteHcCommandWithPathAndSession() {
        val auto = SshHcTransport.buildRemoteHcCommand()
        assertTrue(auto.contains("herdr-core"))
        assertTrue(auto.contains("connect"))

        val custom = SshHcTransport.buildRemoteHcCommand("/opt/hc", "work")
        assertTrue(custom.contains("'/opt/hc' connect --session 'work'"))
    }
}
