package com.bugsee.android.gradle

import org.gradle.api.Project
import org.gradle.api.configuration.BuildFeatures
import org.gradle.api.file.RegularFile
import java.util.Collections
import java.util.WeakHashMap
import javax.inject.Inject

/**
 * Project-model access that stays inside the project being configured, so it is safe under
 * Gradle's Isolated Projects mode (`org.gradle.unsafe.isolated-projects=true`).
 *
 * The plugin used to reach the root project (`rootProject.layout`, `rootProject.extensions`) and
 * rely on `Project.findProperty`'s fall-through to parent projects. Isolated Projects reports each
 * of those as a cross-project access. Everything here reads only from [Project] itself, from
 * `providers`, or from build-wide shared services.
 */
internal object ProjectAccess {

    /**
     * `<rootProject>/<name>` as a [RegularFile], without touching the root project object.
     * `Project.getRootDir()` is a plain build-level value, not another project's model.
     */
    fun rootFile(project: Project, name: String): RegularFile =
        project.layout.projectDirectory.file(project.rootDir.resolve(name).absolutePath)

    /**
     * The value of Gradle property [name] as seen from [project], or `null`.
     *
     * Looked up in the project's own extra properties (which already include `-P` and every
     * `gradle.properties` level), then [org.gradle.api.provider.ProviderFactory.gradleProperty].
     * This deliberately does not call `Project.findProperty`: its implicit fall-back to parent
     * projects is deprecated from Gradle 9.6 and removed in Gradle 10.
     *
     * Without Isolated Projects a value set in an ancestor project's `ext` (typically the root
     * build script's `extra["bugsee.instrumentation.log"] = false`) is still honoured, found by
     * walking the parents' extra properties explicitly, and a warning is logged once per build and
     * property saying `gradle.properties` is the supported place. Under Isolated Projects that walk
     * is a cross-project access, so it is skipped and such a value is ignored.
     */
    fun gradleProperty(project: Project, name: String): String? {
        val extra = project.extensions.extraProperties
        if (extra.has(name)) return extra.get(name)?.toString()
        project.providers.gradleProperty(name).orNull?.let { return it }
        if (isIsolatedProjects(project)) return null
        var parent = project.parent
        while (parent != null) {
            val parentExtra = parent.extensions.extraProperties
            if (parentExtra.has(name)) {
                if (BugseeBuildState.claim(project, "parent-ext-property:$name")) {
                    project.logger.warn(
                        "Bugsee: '$name' was read from the `ext` of project '${parent.path}'. Gradle 10 " +
                            "removes implicit parent-project lookup; Bugsee still reads it, but not under Isolated " +
                            "Projects. Prefer gradle.properties (or -P$name=...), or the bugsee { } DSL / bugsee.properties."
                    )
                }
                return parentExtra.get(name)?.toString()
            }
            parent = parent.parent
        }
        return null
    }

    private val cache: MutableMap<Any, Boolean> = Collections.synchronizedMap(WeakHashMap())

    /**
     * Whether Isolated Projects is active for this build, read from Gradle's own
     * [BuildFeatures] (so `-Porg.gradle.unsafe.isolated-projects=true`, which Gradle ignores, does
     * not count). Falls back to `false` on a Gradle without that API.
     */
    fun isIsolatedProjects(project: Project): Boolean =
        cache.getOrPut(project.gradle) {
            runCatching { isActive(project.objects.newInstance(FeaturesHolder::class.java).features) }
                .getOrDefault(false)
        }

    /** The decision itself, separated so tests can drive it with a fake [BuildFeatures]. */
    internal fun isActive(features: BuildFeatures): Boolean =
        features.isolatedProjects.active.getOrElse(false)

    /** Gradle injects its [BuildFeatures] service into this when created via `ObjectFactory`. */
    internal abstract class FeaturesHolder {
        @get:Inject
        abstract val features: BuildFeatures
    }
}
