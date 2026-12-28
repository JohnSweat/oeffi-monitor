package at.oeffimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun parseVersionCodePrueftStrengesTagFormat() {
        assertEquals(42, Updater.parseVersionCode("v1.0.42"))
        assertEquals(3, Updater.parseVersionCode("1.2.3"))
        assertEquals(0, Updater.parseVersionCode(" v1.0.0 "))

        assertNull(Updater.parseVersionCode("nightly-12"))
        assertNull(Updater.parseVersionCode("v1.0.42-rc1"))
        assertNull(Updater.parseVersionCode("v1.42"))
        assertNull(Updater.parseVersionCode("release-5"))
        assertNull(Updater.parseVersionCode("v1.0.abc"))
        assertNull(Updater.parseVersionCode(""))
    }

    @Test fun downloadHostPruefungErlaubtNurGithubDomains() {
        assertTrue(Updater.isAllowedDownloadHost("github.com"))
        assertTrue(Updater.isAllowedDownloadHost("objects.githubusercontent.com"))
        assertTrue(Updater.isAllowedDownloadHost("release-assets.githubusercontent.com"))

        assertFalse(Updater.isAllowedDownloadHost("raw.githubusercontent.com"))
        assertFalse(Updater.isAllowedDownloadHost("gist.github.com"))
        assertFalse(Updater.isAllowedDownloadHost("evilgithub.com"))
        assertFalse(Updater.isAllowedDownloadHost("github.com.evil.example"))
        assertFalse(Updater.isAllowedDownloadHost("example.com"))
        assertFalse(Updater.isAllowedDownloadHost(""))
        assertFalse(Updater.isAllowedDownloadHost(null))
    }
}
