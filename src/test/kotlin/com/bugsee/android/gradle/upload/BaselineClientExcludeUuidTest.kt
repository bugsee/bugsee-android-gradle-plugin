package com.bugsee.android.gradle.upload

import com.bugsee.android.gradle.config.RecordingLogger
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The baseline request carries `exclude_uuid` (the build about to be registered) only when it is non-blank. */
class BaselineClientExcludeUuidTest {

    private val appToken = "tok_SECRET_0123456789abcdef"
    private lateinit var server: HttpServer
    private val queries = CopyOnWriteArrayList<String?>()

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            queries.add(ex.requestURI.rawQuery)
            val bytes = """{"build":{"artifact_size":1000,"version":"1.0","build":"7"}}""".toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun stop() = server.stop(0)

    private fun fetch(excludeUuid: String?) = BaselineClient.fetchBaseline(
        endpoint = "http://127.0.0.1:${server.address.port}", appToken = appToken,
        packageId = "com.example", format = "aab", buildConfiguration = "release",
        excludeUuid = excludeUuid, logger = RecordingLogger(), debug = false,
    )

    @Test fun `a known uuid is sent as exclude_uuid`() {
        val baseline = fetch("0b0e7f0e-1c2d-4e5f-8a9b-0c1d2e3f4a5b")
        assertEquals(1000L, baseline?.artifactSize)
        assertEquals(1, queries.size)
        assertTrue(queries[0]!!.contains("exclude_uuid=0b0e7f0e-1c2d-4e5f-8a9b-0c1d2e3f4a5b"), "actual: ${queries[0]}")
        assertTrue(queries[0]!!.contains("package_id=com.example"), "other params preserved; actual: ${queries[0]}")
    }

    @Test fun `the uuid is URL-encoded`() {
        fetch("a b&c=d")
        val q = queries.single()!!
        assertTrue(q.contains("exclude_uuid=a%20b%26c%3Dd") || q.contains("exclude_uuid=a+b%26c%3Dd"), "actual: $q")
    }

    @Test fun `an absent uuid sends no exclude_uuid`() {
        fetch(null)
        assertTrue(!queries.single()!!.contains("exclude_uuid"), "actual: ${queries[0]}")
    }

    @Test fun `a blank uuid sends no exclude_uuid since the server answers 400`() {
        fetch("")
        fetch("   ")
        assertEquals(2, queries.size)
        assertTrue(queries.none { it!!.contains("exclude_uuid") }, "actual: $queries")
    }

    @Test fun `the task seam sends its build uuid to the server by default`() {
        val project = org.gradle.testfixtures.ProjectBuilder.builder().build()
        val task = project.tasks.create("t", BundleUploadTask::class.java)
        task.resolvedBuildIdFile.set(java.io.File.createTempFile("uuid", ".txt").also { it.deleteOnExit(); it.writeText("build-uuid-9\n") })
        task.fetchSizeCheckBaseline(
            endpoint = "http://127.0.0.1:${server.address.port}", appToken = appToken,
            packageId = "com.example", format = "aab", buildConfiguration = "release",
            logger = RecordingLogger(), debug = false,
        )
        assertTrue(queries.single()!!.contains("exclude_uuid=build-uuid-9"), "actual: ${queries[0]}")
    }
}
