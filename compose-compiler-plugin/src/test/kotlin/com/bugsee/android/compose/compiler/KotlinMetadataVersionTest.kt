package com.bugsee.android.compose.compiler

import org.junit.Test
import kotlin.test.assertEquals

/**
 * The build compiles with a Kotlin 2.4 Gradle plugin, but this (k21) artifact must keep Kotlin 2.1
 * class-file metadata: `languageVersion` / `apiVersion` 2.1 in `build.gradle.kts`. Fails if a bump of
 * the build's Kotlin plugin lets the output drift to the compiler's own version.
 */
class KotlinMetadataVersionTest {

    @Test
    fun k21_classes_carry_kotlin_2_1_metadata() {
        val metadata = BugseeComposeCommandLineProcessor::class.java.getAnnotation(Metadata::class.java)
        assertEquals(listOf(2, 1, 0), metadata.metadataVersion.toList())
    }
}
