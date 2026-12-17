package com.bugsee.android.gradle.upload

import com.bugsee.android.gradle.config.RecordingLogger
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** The size-check baseline lookup excludes the very uuid registration uploads under (issue #197). */
class BundleUploadTaskBaselineRequestTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun task(uuidFileContent: String): BundleUploadTask {
        val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
        val task = project.tasks.create("t", BundleUploadTask::class.java)
        val f = tmp.newFile().also { it.writeText(uuidFileContent) }
        task.resolvedBuildIdFile.set(f)
        return task
    }

    @Test fun `exclude_uuid is the uuid registration reads from the resolved build id file`() {
        val task = task("  uuid-123\n")
        var seen: BundleUploadTask.Companion.BaselineRequest? = null
        val expected = BaselineClient.Baseline(1000L, "1.0", "7")
        val logger = RecordingLogger()
        val result = task.fetchSizeCheckBaseline(
            endpoint = "https://e", appToken = "tok", packageId = "com.example", format = "aab",
            buildConfiguration = "release", logger = logger, debug = true,
            fetch = { seen = it; expected },
        )
        assertSame(expected, result)
        assertEquals("uuid-123", task.readResolvedBuildUuid())
        assertEquals(
            BundleUploadTask.Companion.BaselineRequest("https://e", "tok", "com.example", "aab", "release", "uuid-123", logger, true),
            seen,
        )
    }
}
