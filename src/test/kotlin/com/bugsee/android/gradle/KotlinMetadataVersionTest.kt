package com.bugsee.android.gradle

import org.junit.Test
import kotlin.test.assertEquals

/**
 * The build compiles with a Kotlin 2.4 Gradle plugin (it must read the Gradle 9.6+ API jars), but the
 * published plugin has to stay loadable on Gradle 8.7, whose embedded Kotlin is old. `languageVersion` /
 * `apiVersion` 2.1 in `build.gradle.kts` make the compiler emit Kotlin 2.1 class-file metadata; this fails
 * if a bump of the build's Kotlin plugin lets it drift to the compiler's own version.
 */
class KotlinMetadataVersionTest {

    @Test
    fun plugin_classes_carry_kotlin_2_1_metadata() {
        val metadata = BugseePlugin::class.java.getAnnotation(Metadata::class.java)
        assertEquals(listOf(2, 1, 0), metadata.metadataVersion.toList())
    }
}
