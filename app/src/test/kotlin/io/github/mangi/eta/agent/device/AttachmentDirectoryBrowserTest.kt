package io.github.mangi.eta.agent.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentDirectoryBrowserTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun ordinaryDirectoryDoesNotInvokeRootAndIncludesHiddenFiles() {
        temporaryFolder.newFile(".hidden")
        temporaryFolder.newFile("z.txt")
        temporaryFolder.newFolder("folder")
        val browser = AttachmentDirectoryBrowser(rootAvailable = { false }, runRoot = { error("unexpected Root") })
        val listing = (browser.list(temporaryFolder.root.path) as AttachmentDirectoryBrowser.Result.Success).listing
        assertFalse(listing.viaRoot)
        assertEquals(listOf("folder", ".hidden", "z.txt"), listing.entries.map { it.name })
    }

    @Test fun missingDirectoryWithoutRootFailsClearly() {
        val browser = AttachmentDirectoryBrowser(rootAvailable = { false }, runRoot = { error("unexpected Root") })
        assertEquals(AttachmentDirectoryBrowser.Result.Failure(AttachmentDirectoryBrowser.Error.RootRequired),
            browser.list(File(temporaryFolder.root, "missing").path))
    }

    @Test fun parseKeepsSpacesQuotesUnicodeAndSortsDirectoriesFirst() {
        val parsed = AttachmentDirectoryBrowser.parse("/data", "f\u0000a '中文.txt\u0000d\u0000z dir\u0000f\u0000.hidden\u0000end\u0000")
        val listing = (parsed as AttachmentDirectoryBrowser.Result.Success).listing
        assertTrue(listing.viaRoot)
        assertEquals(listOf("/data/z dir", "/data/.hidden", "/data/a '中文.txt"), listing.entries.map { it.path })
    }

    @Test fun rejectsIncompleteOrEscapingEntries() {
        for (output in listOf("f\u0000partial", "f\u0000../secret\u0000end\u0000", "d\u0000..\u0000end\u0000", "end\u0000garbage\u0000")) {
            assertTrue(AttachmentDirectoryBrowser.parse("/data", output) is AttachmentDirectoryBrowser.Result.Failure)
        }
    }

    @Test fun limitMarkerIsNotMistakenForEmptyCompleteDirectory() {
        val listing = (AttachmentDirectoryBrowser.parse("/", "f\u0000test\u0000limit\u0000end\u0000")
            as AttachmentDirectoryBrowser.Result.Success).listing
        assertTrue(listing.limited)
        assertEquals("/test", listing.entries.single().path)
    }

    @Test fun rejectsControlCharactersAndRelativePaths() {
        for (path in listOf("data", "/data\nsecret", "/data\u0000secret")) {
            assertFalse(AttachmentDirectoryBrowser.validPath(path))
        }
    }

    @Test fun shellCommandQuotesUserPathAndIsReadOnly() {
        val command = AttachmentDirectoryBrowser.listCommand("/data/a'\$(touch BAD)")
        assertTrue(command.startsWith("cd '/data/a'\\''\$(touch BAD)' || exit 41;"))
        assertFalse(command.contains("eval "))
        assertFalse(command.contains("rm "))
        assertFalse(command.contains("chmod "))
    }

    @Test fun rootOutputTruncationIsAnErrorRatherThanPartialSuccess() {
        val browser = AttachmentDirectoryBrowser(rootAvailable = { true }, runRoot = {
            BoundedRootCommandExecutor.Result(0, "end\u0000", "", false, true)
        })
        assertEquals(AttachmentDirectoryBrowser.Result.Failure(AttachmentDirectoryBrowser.Error.OutputLimit),
            browser.list(File(temporaryFolder.root, "missing").path))
    }
}
