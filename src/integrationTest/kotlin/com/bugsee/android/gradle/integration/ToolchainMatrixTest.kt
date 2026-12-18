package com.bugsee.android.gradle.integration

import com.bugsee.android.gradle.integration.harness.FixtureProject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Guards the toolchain matrix itself: when CI asks for Gradle X / AGP Y / Kotlin Z
 * (`-Pbugsee.it.gradleVersion|agpVersion|kotlinVersion`), the fixture builds must really run on
 * them. Without this a typo'd or ignored property would leave every matrix leg quietly testing the
 * default toolchain and reporting green.
 */
class ToolchainMatrixTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun fixtures_run_on_the_requested_gradle_agp_and_kotlin() {
        val fixture = FixtureProject.materialize("app-startup-tracing", temp.newFolder("toolchain"))
        // TestKit rejects `--version`, so an init script reports the Gradle that actually ran.
        val initScript = temp.newFile("report-gradle.init.gradle").apply {
            writeText("gradle.rootProject { println 'RUNNING_GRADLE=' + gradle.gradleVersion }\n")
        }
        val output = FixtureProject.runner(fixture.projectDir).withArguments(
            "buildEnvironment", "-I", initScript.absolutePath,
            "-PbugseeStubSdkRepo=${System.getProperty("bugsee.testkit.stubSdkRepo")}",
            "-PbugseePluginProjectDir=${System.getProperty("bugsee.testkit.pluginProjectDir")}",
        ).build().output

        FixtureProject.gradleVersion?.let {
            assertTrue("expected RUNNING_GRADLE=$it in:\n$output", output.lines().any { l -> l.trim() == "RUNNING_GRADLE=$it" })
        }
        val agp = FixtureProject.agpVersion ?: DEFAULT_AGP
        assertTrue(
            "expected com.android.tools.build:gradle:$agp (resolved) in:\n$output",
            resolvesTo(output, "com.android.tools.build:gradle", agp),
        )
        val kotlin = FixtureProject.kotlinVersion ?: DEFAULT_KOTLIN
        assertTrue(
            "expected org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlin (resolved) in:\n$output",
            resolvesTo(output, "org.jetbrains.kotlin:kotlin-gradle-plugin", kotlin),
        )
    }

    /**
     * The matcher must be exact: `buildEnvironment` prints a request that was bumped by conflict
     * resolution as `coord:2.2.0 -> 2.2.10`, which a substring match for `:2.2.0` would accept
     * although the build ran on 2.2.10.
     */
    @Test
    fun resolvesTo_requires_the_exact_resolved_version() {
        val kgp = "org.jetbrains.kotlin:kotlin-gradle-plugin"
        assertTrue(resolvesTo("+--- $kgp:2.2.0", kgp, "2.2.0"))
        assertTrue(resolvesTo("\\--- $kgp:2.2.0 (*)", kgp, "2.2.0"))
        assertFalse("bumped by conflict resolution", resolvesTo("+--- $kgp:2.2.0 -> 2.2.10", kgp, "2.2.0"))
        assertFalse("prefix of a longer version", resolvesTo("+--- $kgp:2.2.0-RC", kgp, "2.2.0"))
        assertFalse("prefix of a longer version", resolvesTo("+--- $kgp:2.2.10", kgp, "2.2.1"))
        assertTrue("the version it was bumped TO", resolvesTo("+--- $kgp:2.2.10", kgp, "2.2.10"))
    }

    /** `-Pbugsee.it.warningModeFail=true` must put the fail mode into the fixture's gradle.properties. */
    @Test
    fun warning_mode_fail_option_is_written_to_the_fixture_properties() {
        assertEquals(listOf("org.gradle.warning.mode=fail"), FixtureProject.warningModeLines(true))
        assertEquals(emptyList<String>(), FixtureProject.warningModeLines(false))
        val fixture = FixtureProject.materialize("plugin-order-reversed", temp.newFolder("warnings"))
        val lines = java.io.File(fixture.projectDir, "gradle.properties").readLines()
        assertEquals(FixtureProject.warningModeFail, "org.gradle.warning.mode=fail" in lines)
    }

    /** A nightly is fetched from distributions-snapshots, a release from TestKit's default. */
    @Test
    fun nightly_gradle_versions_resolve_to_the_snapshot_distribution() {
        assertEquals(
            "https://services.gradle.org/distributions-snapshots/gradle-10.0.0-20261218021250+0000-bin.zip",
            FixtureProject.snapshotDistribution("10.0.0-20261218021250+0000").toString(),
        )
        assertNull(FixtureProject.snapshotDistribution("9.8.0"))
        assertNull(FixtureProject.snapshotDistribution("10.0.0-rc-1"))
        assertNull(FixtureProject.snapshotDistribution("10.0.0-milestone-1"))
    }

    private companion object {
        /** True when some `buildEnvironment` line shows [coordinate] resolved at exactly [version]. */
        fun resolvesTo(output: String, coordinate: String, version: String): Boolean {
            val exact = Regex("""${Regex.escape("$coordinate:$version")}(?:\s+\([^)]*\))?\s*$""")
            return output.lines().any { exact.containsMatchIn(it) }
        }

        // The fixtures' declared defaults (the plugin's minimum supported AGP, the Kotlin it is built with).
        const val DEFAULT_AGP = "8.6.0"
        const val DEFAULT_KOTLIN = "2.1.0"
    }
}
