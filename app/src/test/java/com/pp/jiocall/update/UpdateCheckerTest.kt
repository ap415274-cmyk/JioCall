package com.pp.jiocall.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun `newer semantic versions are detected`() {
        assertTrue(UpdateChecker.isNewerVersion("1.15", "1.14"))
        assertTrue(UpdateChecker.isNewerVersion("v1.15", "1.14"))
        assertTrue(UpdateChecker.isNewerVersion("1.14.1", "1.14"))
        assertTrue(UpdateChecker.isNewerVersion("2.0", "1.14"))
        assertTrue(UpdateChecker.isNewerVersion("1.100", "1.99"))
        assertTrue(UpdateChecker.isNewerVersion("1.15.0", "1.14.9"))
    }

    @Test
    fun `same and older versions are not updates`() {
        assertFalse(UpdateChecker.isNewerVersion("v1.14", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.5", "1.5"))
        assertFalse(UpdateChecker.isNewerVersion("v1.5", "1.5"))
        assertFalse(UpdateChecker.isNewerVersion("1.5.0", "1.5"))
        assertFalse(UpdateChecker.isNewerVersion("1.05", "1.5"))
        assertFalse(UpdateChecker.isNewerVersion("1.14.0", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.13", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.9", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.5", "1.50"))
        assertFalse(UpdateChecker.isNewerVersion("", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("latest", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.99999999999999999999", "1.14"))
        assertFalse(UpdateChecker.isNewerVersion("1.5.", "1.5"))
        assertFalse(UpdateChecker.isNewerVersion("1.5beta", "1.5"))
    }

    @Test
    fun `single decimal versions compare as numbers not text`() {
        assertTrue(UpdateChecker.isNewerVersion("1.6", "1.5"))
        assertTrue(UpdateChecker.isNewerVersion("1.50", "1.5"))
        assertTrue(UpdateChecker.isNewerVersion("1.5.1", "1.5"))
        assertTrue(UpdateChecker.isNewerVersion("1.10", "1.9"))
        assertFalse(UpdateChecker.isNewerVersion("1.5", "1.6"))
        assertFalse(UpdateChecker.isNewerVersion("1.5", "1.50"))
    }

    @Test
    fun `release notes have markdown markers removed`() {
        val notes = UpdateChecker.cleanReleaseNotes(
            "## What's New in v1.15\r\n\r\n### Fixes\r\n- **Faster** startup\r\n- `lockCodecEnabled` stays off\r\n",
        )
        assertTrue(notes.contains("What's New in v1.15"))
        assertTrue(notes.contains("Fixes"))
        assertTrue(notes.contains("- Faster startup"))
        assertTrue(notes.contains("- lockCodecEnabled stays off"))
        assertFalse(notes.contains("##"))
        assertFalse(notes.contains("**"))
        assertFalse(notes.contains("`"))
    }

    @Test
    fun `only this repo release apk links are allowed`() {
        assertTrue(
            UpdateChecker.isAllowedReleaseAssetUrl(
                "https://github.com/ap415274-cmyk/JioCall/releases/download/v1.15/JioCall-v1.15-release.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isAllowedReleaseAssetUrl(
                "http://github.com/ap415274-cmyk/JioCall/releases/download/v1.15/JioCall-v1.15-release.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isAllowedReleaseAssetUrl(
                "https://github.com/someone/Other/releases/download/v1.15/app.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isAllowedReleaseAssetUrl(
                "https://evil.example/ap415274-cmyk/JioCall/releases/download/v1.15/app.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isAllowedReleaseAssetUrl(
                "https://github.com/ap415274-cmyk/JioCall/raw/main/evil.apk",
            ),
        )
    }
}
