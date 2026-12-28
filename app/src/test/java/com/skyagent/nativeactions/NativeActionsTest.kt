package com.skyagent.nativeactions

import android.app.Activity
import com.skyagent.agent.TaskIntentPolicy
import com.skyagent.agent.TaskIntentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NativeActionsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- Direct website navigation tests ---

    @Test
    fun validatesHttpsHttpBareDomainsAndPreservesPathAndQuery() {
        val examples = mapOf(
            "https://developer.android.com/compose" to "https://developer.android.com/compose",
            "http://example.com/path?a=1&b=2" to "http://example.com/path?a=1&b=2",
            "example.com" to "https://example.com",
            "openjourney.com" to "https://openjourney.com",
            "www.wikipedia.org" to "https://www.wikipedia.org",
            "developer.android.com/documentation" to "https://developer.android.com/documentation",
            "github.com/google/guava?tab=readme" to "https://github.com/google/guava?tab=readme"
        )
        for ((input, expected) in examples) {
            val res = ChromeUrlLauncher.validateAndNormalizeUrl(input)
            assertTrue("Expected Valid for $input, got $res", res is UrlValidationResult.Valid)
            assertEquals(expected, (res as UrlValidationResult.Valid).normalizedUrl)
        }
    }

    @Test
    fun encodesGoogleSearchQueriesSafelyWithPunctuationAndUnicode() {
        val ben10 = ChromeUrlLauncher.buildGoogleSearchUrl("Ben 10")
        assertTrue(ben10 is UrlValidationResult.Valid)
        assertEquals("https://www.google.com/search?q=Ben+10", (ben10 as UrlValidationResult.Valid).normalizedUrl)

        val py = ChromeUrlLauncher.buildGoogleSearchUrl("Python tutorials")
        assertEquals("https://www.google.com/search?q=Python+tutorials", (py as UrlValidationResult.Valid).normalizedUrl)

        val punct = ChromeUrlLauncher.buildGoogleSearchUrl("C++ & Kotlin: tips")
        val punctUrl = (punct as UrlValidationResult.Valid).normalizedUrl
        assertTrue("Expected encoded + and &: $punctUrl", punctUrl.contains("C%2B%2B+%26+Kotlin%3A+tips"))

        val unicode = ChromeUrlLauncher.buildGoogleSearchUrl("café résumé 日本語")
        val uniUrl = (unicode as UrlValidationResult.Valid).normalizedUrl
        assertTrue(uniUrl.startsWith(ChromeUrlLauncher.GOOGLE_SEARCH_BASE))
        assertTrue(uniUrl.contains("%C3%A9"))
        assertTrue(uniUrl.contains("%E6%97%A5%E6%9C%AC%E8%AA%9E"))

        assertTrue(ChromeUrlLauncher.buildGoogleSearchUrl("   ") is UrlValidationResult.Invalid)
    }

    @Test
    fun rejectsUnsafeSchemesInvalidAndMissingUrls() {
        val unsafe = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.skyagent.fileprovider/captured_photos/test.jpg",
            "data:text/html,<script>alert(1)</script>",
            "intent://scan/#Intent;scheme=zxing;end",
            "ftp://example.com/file"
        )
        for (url in unsafe) {
            assertTrue("Expected explicit scheme for $url", ChromeUrlLauncher.hasExplicitScheme(url))
            val res = ChromeUrlLauncher.validateAndNormalizeUrl(url)
            assertTrue("Expected Invalid for $url, got $res", res is UrlValidationResult.Invalid)
        }

        assertTrue(ChromeUrlLauncher.validateAndNormalizeUrl("") is UrlValidationResult.Invalid)
        assertTrue(ChromeUrlLauncher.validateAndNormalizeUrl("   ") is UrlValidationResult.Invalid)
        assertTrue(ChromeUrlLauncher.validateAndNormalizeUrl("not a url") is UrlValidationResult.Invalid)
        assertTrue(ChromeUrlLauncher.validateAndNormalizeUrl("https://") is UrlValidationResult.Invalid)
        assertEquals("com.android.chrome", ChromeUrlLauncher.CHROME_PACKAGE)
    }

    // --- Camera helper tests (pure JVM) ---

    @Test
    fun generatesUniquePhotoFilenamesInsidePrivatePhotosSubdir() {
        val f1 = CameraCaptureHelper.generateUniquePhotoFileName(timestampMs = 1_700_000_000_000L, uniqueId = "aaaa1111")
        val f2 = CameraCaptureHelper.generateUniquePhotoFileName(timestampMs = 1_700_000_000_000L, uniqueId = "bbbb2222")
        assertNotEquals(f1, f2)
        assertTrue(f1.startsWith("nova_photo_") && f1.endsWith(".jpg"))

        val root = tempFolder.newFolder("files")
        val dest1 = CameraCaptureHelper.createDestinationFile(root)
        val dest2 = CameraCaptureHelper.createDestinationFile(root)
        assertNotEquals(dest1.absolutePath, dest2.absolutePath)
        assertEquals("photos", dest1.parentFile?.name)
        assertEquals("com.skyagent.fileprovider", CameraCaptureHelper.fileProviderAuthority("com.skyagent"))
    }

    @Test
    fun validatesCameraResultForOkCancelMissingAndEmptyFile() {
        val root = tempFolder.newFolder("photos")

        val validFile = File(root, "valid.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val ok = CameraCaptureHelper.validateCaptureResult(Activity.RESULT_OK, validFile.absolutePath)
        assertTrue(ok is CameraCaptureOutcome.Captured)
        assertEquals(validFile.absolutePath, (ok as CameraCaptureOutcome.Captured).file.absolutePath)

        val emptyFile = File(root, "empty.jpg").apply { createNewFile() }
        val emptyRes = CameraCaptureHelper.validateCaptureResult(Activity.RESULT_OK, emptyFile.absolutePath)
        assertTrue(emptyRes is CameraCaptureOutcome.Failure)
        assertFalse(emptyFile.exists())

        val missingRes = CameraCaptureHelper.validateCaptureResult(Activity.RESULT_OK, File(root, "missing.jpg").absolutePath)
        assertTrue(missingRes is CameraCaptureOutcome.Failure)

        val cancelFile = File(root, "cancel.jpg").apply { createNewFile() }
        val cancelRes = CameraCaptureHelper.validateCaptureResult(Activity.RESULT_CANCELED, cancelFile.absolutePath)
        assertTrue(cancelRes is CameraCaptureOutcome.Cancelled)
        assertFalse(cancelFile.exists())
    }

    @Test
    fun computesBoundedThumbnailSampleSize() {
        assertEquals(1, CameraCaptureHelper.computeSampleSize(400, 300, maxDimensionPx = 480))
        assertTrue(CameraCaptureHelper.computeSampleSize(4000, 3000, maxDimensionPx = 480) >= 4)
        assertEquals(1, CameraCaptureHelper.computeSampleSize(0, 0, maxDimensionPx = 480))
    }

    // --- H4.1 NativeCommandRouter classification tests ---

    @Test
    fun classifiesOpenChromeWebsiteSearchWebClarifyAndCamera() {
        // A. Open Chrome
        assertEquals(NativeCommandResult.OpenChrome, NativeCommandRouter.route("Open Chrome."))
        assertEquals(NativeCommandResult.OpenChrome, NativeCommandRouter.route("Hey Nova, open Google Chrome"))

        // B. Open Website (with and without explicit "Chrome" / scheme)
        assertEquals(NativeCommandResult.OpenWebsite("example.com"), NativeCommandRouter.route("Hey Nova, open Chrome and visit example.com."))
        assertEquals(NativeCommandResult.OpenWebsite("openjourney.com"), NativeCommandRouter.route("Open openjourney.com."))
        assertEquals(NativeCommandResult.OpenWebsite("openjourney.com"), NativeCommandRouter.route("Open Chrome and visit openjourney.com."))
        assertEquals(NativeCommandResult.OpenWebsite("https://developer.android.com"), NativeCommandRouter.route("Visit https://developer.android.com in Chrome."))
        assertEquals(NativeCommandResult.OpenWebsite("github.com"), NativeCommandRouter.route("Go to github.com."))
        assertEquals(NativeCommandResult.OpenWebsite("www.wikipedia.org"), NativeCommandRouter.route("Go to www.wikipedia.org in Chrome."))

        // Unsafe schemes remain OpenWebsite so ChromeUrlLauncher explicitly rejects them (NEVER searched!).
        assertEquals(NativeCommandResult.OpenWebsite("javascript:alert(1)"), NativeCommandRouter.route("Open javascript:alert(1) in Chrome."))
        assertEquals(NativeCommandResult.OpenWebsite("file:///etc/passwd"), NativeCommandRouter.route("Open file:///etc/passwd in Chrome."))

        // C. Search Web (must NOT fall through to Cloud allowlist!)
        assertEquals(NativeCommandResult.SearchWeb("Ben 10"), NativeCommandRouter.route("Open Chrome and visit Ben 10."))
        assertEquals(NativeCommandResult.SearchWeb("Ben 10"), NativeCommandRouter.route("Open Chrome and search Ben 10."))
        assertEquals(NativeCommandResult.SearchWeb("Python tutorials"), NativeCommandRouter.route("Open Chrome and search Python tutorials."))
        assertEquals(NativeCommandResult.SearchWeb("Android 16 features"), NativeCommandRouter.route("Search Google for Android 16 features."))
        assertEquals(NativeCommandResult.SearchWeb("Python tutorials"), NativeCommandRouter.route("Search for Python tutorials in Chrome."))

        // Ambiguous / missing destination asks for clarification
        assertTrue(NativeCommandRouter.route("Open Chrome and visit.") is NativeCommandResult.ClarifyChromeDestination)
        assertTrue(NativeCommandRouter.route("Search Google for.") is NativeCommandResult.ClarifyChromeDestination)

        // Camera
        assertEquals(NativeCommandResult.CapturePhoto, NativeCommandRouter.route("Open Camera."))
        assertEquals(NativeCommandResult.CapturePhoto, NativeCommandRouter.route("Open Camera and take a photo."))
        assertEquals(NativeCommandResult.CapturePhoto, NativeCommandRouter.route("Take a photo of me."))

        // Mixed unsupported work must return NotHandled (never partially execute).
        assertEquals(NativeCommandResult.NotHandled, NativeCommandRouter.route("Open Chrome and visit example.com and email it to John."))
        assertEquals(NativeCommandResult.NotHandled, NativeCommandRouter.route("Open Camera and take a photo and send it on WhatsApp."))

        // YouTube & unrelated commands stay strictly untouched (never hijacked by native router).
        assertEquals(NativeCommandResult.NotHandled, NativeCommandRouter.route("Open YouTube."))
        assertEquals(NativeCommandResult.NotHandled, NativeCommandRouter.route("Open YouTube and search Python tutorials."))
        assertEquals(TaskIntentType.SEARCH, TaskIntentPolicy.evaluate("Open YouTube and search Python tutorials.").intentType)
    }
}
