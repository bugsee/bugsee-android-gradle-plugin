// Root build script for the feature-test-modules fixture: an application with a dynamic-feature module
// and a test module (`com.android.test`, targetProjectPath = :app), each applying the Bugsee plugin like a
// convention plugin would. Used by `BugseeFeatureAndTestModulesTest` (issue #163).
plugins {
    id("com.android.application") version "8.6.0" apply false
    id("com.android.dynamic-feature") version "8.6.0" apply false
    id("com.android.test") version "8.6.0" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("com.bugsee.android.gradle") apply false
}

// Prints the dependencies declared for each module's runtime classpath, at execution time. Reading
// `incoming.dependencies` resolves the parent configurations' `withDependencies` actions, which is what the
// plugin's SDK auto-add hooks into (neither `implementation.dependencies` nor the `dependencies` report
// fire it on every Gradle).
subprojects {
    // Captured at configuration time: `Task.project` at execution time is an error in Gradle 10. The
    // container (not `named(...)`) is captured because `debugRuntimeClasspath` does not exist yet when this
    // block runs, and not at all in plain JVM modules; it is looked up in `doLast`, as before.
    val modulePath = path
    val moduleConfigurations = configurations
    tasks.register("printImplementationDeps") {
        doLast {
            val deps = moduleConfigurations.getByName("debugRuntimeClasspath").incoming.dependencies
            println("IMPL[$modulePath]: " + deps.joinToString(",") { "${it.group}:${it.name}:${it.version}" })
        }
    }
}
