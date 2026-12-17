package com.bugsee.android.gradle.integration

import com.bugsee.android.gradle.integration.harness.FixtureProject
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Multi-module (`:app` -> `:lib`) coverage of the plugin's cross-module state and parent-project property reads:
 *
 *  1. It survives the plugin being loaded in two classloaders. `:app` and `:lib` each request the
 *     plugin and `:lib` also applies another plugin, so Gradle hands the second module a shared
 *     build service created by the first module's copy of the plugin classes. Typing that service
 *     as the plugin's own class fails with a `ClassCastException`; only JDK types may cross.
 *  2. With Isolated Projects on, no problem is attributed to the Bugsee plugin. The fixture's AGP
 *     (8.6) is itself not Isolated Projects-clean, so the build is not required to succeed: the
 *     configuration-cache report is searched for problems whose owner is Bugsee. A newer AGP that is
 *     clean produces no report, which also passes.
 *  3. A root-`ext` `bugsee.instrumentation.*` value is still honoured through an explicit parent walk (#192).
 */
class IsolatedProjectsIntegrationTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun two_plugin_classloaders_share_state_without_a_class_cast() {
        val fixture = FixtureProject.materialize("isolated-projects", temp.newFolder("split"))

        val result = fixture.buildTasks(listOf(":app:assembleDebug"))

        assertEquals(TaskOutcome.SUCCESS, result.task(":app:assembleDebug")?.outcome)
        assertFalse(result.output, result.output.contains("cannot be cast to class"))
    }

    @Test
    fun no_isolated_projects_problem_is_attributed_to_the_bugsee_plugin() {
        val fixture = FixtureProject.materialize("isolated-projects", temp.newFolder("ip"))

        val result = fixture.runTasks(
            listOf(":app:assembleDebug"),
            "-Dorg.gradle.unsafe.isolated-projects=true",
            "--configuration-cache-problems=warn",
        )

        // The mode really was on (otherwise this test proves nothing).
        assertTrue(result.output, result.output.contains("isolated projects is an incubating feature", ignoreCase = true))
        assertFalse(result.output, result.output.contains("cannot be cast to class"))

        val report = reportFile(result.output)
        if (report == null) {
            // An AGP that is itself Isolated Projects-clean (the newer toolchain-matrix legs) leaves no
            // problem to report: the entry is stored and no report is written. That is a clean pass.
            assertTrue(
                "expected a configuration-cache report, or a clean store with no problems, in:\n${result.output}",
                result.output.contains("Configuration cache entry stored") &&
                    !Regex("\\d+ problems? (was|were) found").containsMatchIn(result.output),
            )
            return
        }
        // Guard against a vacuous pass: the fixture's AGP is not Isolated Projects-clean, so a
        // parseable report has problem entries. None found means the report format changed.
        assertTrue(
            "configuration-cache report has no problem entries; the parser below is out of date",
            Regex("\"problem\":\\[\\s*[^\\]\\s]").containsMatchIn(report.readText()),
        )
        val ownedByBugsee = Regex("com\\.bugsee\\.android\\.gradle'\"\\}\\],\"problem\":\\[(.*?)\\]")
            .findAll(report.readText())
            .map { m -> Regex("\"(?:text|name)\":\"(.*?)\"").findAll(m.groupValues[1]).joinToString("") { it.groupValues[1] } }
            .toList()
        assertTrue("Isolated Projects problems attributed to the Bugsee plugin:\n$ownedByBugsee", ownedByBugsee.isEmpty())
    }

    /**
     * #192: `bugsee.instrumentation.*` set on the root project's `ext` still reaches the module, but is
     * found by an explicit walk of the parents' extra properties, not Gradle's implicit parent lookup
     * (deprecated from 9.6, removed in 10). So the value is honoured, the plugin warns once that
     * gradle.properties is the supported place, and Gradle reports no implicit-lookup deprecation.
     */
    @Test
    fun root_ext_instrumentation_property_is_honoured_with_one_warning_and_no_implicit_lookup() {
        val fixture = FixtureProject.materialize("isolated-projects", temp.newFolder("rootext"))
        fixture.projectDir.resolve("build.gradle.kts")
            .appendText("\nextra[\"bugsee.instrumentation.startupTier\"] = \"BLERG\"\n")

        val out = fixture.buildTasks(listOf(":app:assembleDebug"), null, "--warning-mode=all").output

        // Honoured: the module saw the root value (an invalid tier is reported when it is read).
        assertTrue(out, out.contains("Invalid startupTier 'BLERG'"))
        val warnings = Regex("Bugsee: 'bugsee\\.instrumentation\\.startupTier' was read from the `ext` of project ':'")
            .findAll(out).count()
        assertEquals(out, 1, warnings)
        assertFalse(
            out,
            Regex("Implicit lookup of properties in parent projects[^\\n]*'bugsee\\.instrumentation\\.startupTier'").containsMatchIn(out),
        )
    }

    private fun reportFile(output: String): File? =
        Regex("file://(\\S+configuration-cache-report\\.html)").find(output)?.groupValues?.get(1)?.let { File(it) }
}
