package com.mediaorganizer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertEquals(0, AppUpdateChecker.compareVersions("v1.1.0", "1.1.0"))
        assertTrue(AppUpdateChecker.compareVersions("v1.2.0", "1.1.0") > 0)
        assertTrue(AppUpdateChecker.compareVersions("v1.10.0", "1.2.0") > 0)
        assertTrue(AppUpdateChecker.compareVersions("v1.0.9", "1.1.0") < 0)
        assertNull(AppUpdateChecker.parseSemVerParts("MediaOrganizer"))
    }

    @Test
    fun parsesReleasesIgnoresLegacyNonSemverTagAndFindsApkAsset() {
        val sampleJson = """
            [
              {
                "tag_name": "MediaOrganizer",
                "name": "MediaOrganizer",
                "draft": false,
                "prerelease": false,
                "body": "Initial release",
                "html_url": "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/tag/MediaOrganizer",
                "assets": [
                  {
                    "name": "MediaOrganizer.apk",
                    "browser_download_url": "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/download/MediaOrganizer/MediaOrganizer.apk"
                  }
                ]
              },
              {
                "tag_name": "v1.1.0",
                "name": "v1.1.0 - IMDb Ratings & Alignment",
                "draft": false,
                "prerelease": false,
                "body": "Added IMDb ratings and column alignment",
                "html_url": "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/tag/v1.1.0",
                "assets": [
                  {
                    "name": "MediaOrganizer-v1.1.0.apk",
                    "browser_download_url": "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/download/v1.1.0/MediaOrganizer-v1.1.0.apk"
                  }
                ]
              },
              {
                "tag_name": "v1.2.0-beta",
                "name": "Beta",
                "draft": false,
                "prerelease": true,
                "body": "Pre-release",
                "html_url": "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/tag/v1.2.0-beta",
                "assets": []
              }
            ]
        """.trimIndent()

        // Current app is 1.1.0 -> already up to date with stable v1.1.0 (ignores prerelease & legacy tag)
        val same = AppUpdateChecker.parseLatestReleaseFromJson(sampleJson, "1.1.0")
        assertFalse(same.isUpdateAvailable)
        assertNotNull(same.latestRelease)
        assertEquals("v1.1.0", same.latestRelease?.tagName)
        assertEquals(
            "https://github.com/Dastgir-Siddiq/MediaOrganizer/releases/download/v1.1.0/MediaOrganizer-v1.1.0.apk",
            same.latestRelease?.apkDownloadUrl
        )

        // Older app 1.0.0 -> sees update v1.1.0 available
        val older = AppUpdateChecker.parseLatestReleaseFromJson(sampleJson, "1.0.0")
        assertTrue(older.isUpdateAvailable)
        assertEquals("1.1.0", older.latestRelease?.version)
    }
}
