package dev.anywhere.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdateManagerTest {

    @Test
    fun comparesSemVerAccurately() {
        assertTrue(UpdateManager.compareSemVer("0.2.0", "0.1.0") > 0)
        assertTrue(UpdateManager.compareSemVer("v0.1.1", "0.1.0") > 0)
        assertTrue(UpdateManager.compareSemVer("0.10.0", "0.2.9") > 0)
        assertTrue(UpdateManager.compareSemVer("1.0.0", "1.0.0-rc1") > 0)
        assertEquals(0, UpdateManager.compareSemVer("v0.1.0", "0.1.0"))
        assertTrue(UpdateManager.compareSemVer("0.1.0", "0.2.0") < 0)
    }

    @Test
    fun evaluatesIsNewerReleaseWithVersionCodeTieBreaker() {
        val newerSemVer = ReleaseManifest(versionName = "0.1.1", versionCode = 101, apkUrl = "https://github.com/a/b.apk")
        assertTrue(UpdateManager.isNewerRelease(newerSemVer, currentVersionName = "0.1.0", currentVersionCode = 100))

        val sameVersion = ReleaseManifest(versionName = "0.1.0", versionCode = 100, apkUrl = "https://github.com/a/b.apk")
        assertFalse(UpdateManager.isNewerRelease(sameVersion, currentVersionName = "0.1.0", currentVersionCode = 100))

        val higherBuildSameSemVer = ReleaseManifest(versionName = "0.1.0", versionCode = 105, apkUrl = "https://github.com/a/b.apk")
        assertTrue(UpdateManager.isNewerRelease(higherBuildSameSemVer, currentVersionName = "0.1.0", currentVersionCode = 100))
    }

    @Test
    fun parsesManifestJsonAndRejectsInsecureHttp() {
        val raw = """
            {
              "versionName": "0.2.0",
              "versionCode": 200,
              "tagName": "v0.2.0",
              "apkName": "Anywhere-v0.2.0.apk",
              "apkUrl": "https://github.com/chainlinn/Anywhere/releases/download/v0.2.0/Anywhere-v0.2.0.apk",
              "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
              "sizeBytes": 12345678,
              "notes": "- Added OTA updater"
            }
        """.trimIndent()
        val parsed = UpdateManager.parseManifestJson(raw)
        assertEquals("0.2.0", parsed.versionName)
        assertEquals(200, parsed.versionCode)
        assertEquals("v0.2.0", parsed.displayTag)
        assertEquals(12345678L, parsed.sizeBytes)

        val insecure = raw.replace("https://", "http://")
        assertTrue(runCatching { UpdateManager.parseManifestJson(insecure) }.isFailure)
    }

    @Test
    fun parsesGitHubReleaseApiFallback() {
        val apiJson = """
            {
              "tag_name": "v0.3.0",
              "published_at": "2026-12-10T03:00:00Z",
              "body": "Highlights\nSHA256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
              "assets": [
                {
                  "name": "update.json",
                  "size": 312,
                  "browser_download_url": "https://github.com/chainlinn/Anywhere/releases/download/v0.3.0/update.json"
                },
                {
                  "name": "Anywhere-v0.3.0.apk",
                  "size": 14500000,
                  "browser_download_url": "https://github.com/chainlinn/Anywhere/releases/download/v0.3.0/Anywhere-v0.3.0.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = UpdateManager.parseGitHubReleaseApi(apiJson)
        assertEquals("0.3.0", parsed.versionName)
        assertEquals(300, parsed.versionCode)
        assertEquals("Anywhere-v0.3.0.apk", parsed.apkName)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", parsed.sha256)
    }

    @Test
    fun computesFileSha256Accurately() {
        val tmp = File.createTempFile("anywhere-sha-test", ".bin")
        try {
            tmp.writeText("anywhere-ota-test", Charsets.UTF_8)
            val digest = UpdateManager.sha256OfFile(tmp)
            assertEquals(64, digest.length)
            assertEquals(digest, UpdateManager.sha256OfFile(tmp))
        } finally {
            tmp.delete()
        }
    }
}
