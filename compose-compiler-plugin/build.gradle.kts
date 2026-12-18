import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm") version "2.4.21"
    `maven-publish`
    signing
}

group = "com.bugsee"

// The Kotlin line the default (`k21`) variant is built against: the compiler API it compiles
// against and the language/API/stdlib level it is compiled at (the Kotlin plugin applied above is
// newer, see the `kotlin {}` block).
val K21_KOTLIN = "2.1.0"

val versionBase = file("../version.txt").readText().trim()
version = if (System.getenv("RELEASE")?.toBoolean() == true) versionBase else "$versionBase-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

// The Kotlin Gradle plugin is 2.4.x (it must run on Gradle 9.6+), but the k21 artifact is still
// compiled as Kotlin 2.1 (language, API, metadata, stdlib), exactly as before the plugin bump.
kotlin {
    jvmToolchain(11)
    coreLibrariesVersion = K21_KOTLIN
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_2_1)
        apiVersion.set(KotlinVersion.KOTLIN_2_1)
    }
}

// Guards the stdlib pin: the published POM must keep depending on kotlin-stdlib 2.1.0 (not the build
// plugin's own 2.4.x), or Gradle 8.7 consumers would resolve a newer stdlib.
val verifyKotlinStdlibPin = tasks.register("verifyKotlinStdlibPin") {
    val pomTask = tasks.named<GenerateMavenPom>("generatePomFileForMavenPublication")
    dependsOn(pomTask)
    val pom = pomTask.map { it.destination }
    doLast {
        val text = pom.get().readText()
        val versions = Regex("<artifactId>kotlin-stdlib</artifactId>\\s*<version>([^<]+)</version>")
            .findAll(text).map { it.groupValues[1] }.toList()
        check(versions == listOf("2.1.0")) { "published kotlin-stdlib dependency must be 2.1.0, found $versions" }
    }
}
tasks.named("check") { dependsOn(verifyKotlinStdlibPin) }

repositories {
    mavenCentral()
    google()
}

// The default `main` compilation builds the k21 variant: legacy IR API + the registrar without an
// `override` on pluginId, which is what Kotlin 2.1 accepts. The other two variants are built by
// `composeVariants` below, from the same shared sources with a different IR source set.
sourceSets {
    main {
        java.srcDirs("src/legacyIr/kotlin", "src/registrarPlain/kotlin", "src/legacyRegistrar/kotlin")
        // The legacy ComponentRegistrar service file is k21-only: the k22/k24 variants never run on a
        // Kotlin 1.x compiler and their jars take just `src/main/resources`.
        resources.srcDirs("src/legacyRegistrar/resources")
    }
}

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:$K21_KOTLIN")

    // The Kotlin compiler API is normally `compileOnly` because the
    // host compiler provides it at plugin load time. Tests need it
    // available at runtime to construct CompilerConfiguration and
    // ExtensionStorage instances, so wire it in via testImplementation.
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:$K21_KOTLIN")
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

// ---------------------------------------------------------------------------
// Per-Kotlin-line variants
// ---------------------------------------------------------------------------
// A compiler plugin binds the EXACT descriptors of the compiler API it was compiled against, so one
// artifact cannot serve several Kotlin lines. Verified by running each line's real compiler over a
// Compose consumer (see ComposeVariantMatrixTest):
//
//   k21  built vs 2.1.0  covers Kotlin 1.9 – 2.1   (legacy IR API)
//   k22  built vs 2.2.0  covers Kotlin 2.2 – 2.3   (2.2 widened the irCall/irString receiver)
//   k24  built vs 2.4.0  covers Kotlin 2.4          (2.4 moved extension registration and
//                                                   removed valueParameters/putValueArgument)
//
// Each is built by invoking that line's own compiler, because it must link against exactly that
// line's compiler API (and an older compiler cannot read newer Kotlin metadata).
data class ComposeVariant(
    val id: String,
    val kotlinVersion: String,
    val irSourceSet: String,
    val registrarSourceSet: String,
    val supports: String,
)

val composeVariants = listOf(
    ComposeVariant("k22", "2.2.0", "modernIr", "registrarPlain", "Kotlin 2.2 and 2.3"),
    ComposeVariant("k24", "2.4.0", "modernIr", "registrarOverride", "Kotlin 2.4"),
)

val variantJars = composeVariants.associate { variant ->
    val compilerClasspath = configurations.create("kotlinCompiler${variant.id.replaceFirstChar { it.uppercase() }}") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies {
        // Everything K2JVMCompiler needs to RUN, plus the API we compile AGAINST — the same jar
        // serves both roles.
        compilerClasspath.name("org.jetbrains.kotlin:kotlin-compiler-embeddable:${variant.kotlinVersion}")
        compilerClasspath.name("org.jetbrains.kotlin:kotlin-reflect:${variant.kotlinVersion}")
        compilerClasspath.name("org.jetbrains.kotlin:kotlin-script-runtime:${variant.kotlinVersion}")
        compilerClasspath.name("org.jetbrains.kotlin:kotlin-stdlib:${variant.kotlinVersion}")
        // CoreApplicationEnvironment reaches for kotlinx.coroutines, which the compiler's own POM
        // does not pull in.
        compilerClasspath.name("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0")
    }

    val outputDir = layout.buildDirectory.dir("composeVariants/${variant.id}/classes")
    val sourceDirs = listOf(
        "src/main/kotlin",
        "src/${variant.irSourceSet}/kotlin",
        "src/${variant.registrarSourceSet}/kotlin",
    ).map { file(it) }

    // A FileCollection, not the Configuration itself: the argument provider below closes over this,
    // and the configuration cache cannot serialize a Configuration ("cannot serialize object of
    // type ... Configuration" at store time).
    val compilerFiles = objects.fileCollection().from(compilerClasspath)

    val compileTask = tasks.register<JavaExec>("compile${variant.id.replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Compiles the Compose compiler plugin against Kotlin ${variant.kotlinVersion} (${variant.supports})."
        classpath = compilerFiles
        mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        inputs.files(sourceDirs).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.property("kotlinVersion", variant.kotlinVersion)
        outputs.dir(outputDir)
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(
                "-no-stdlib",
                "-jvm-target", "11",
                "-classpath", compilerFiles.asPath,
                "-d", outputDir.get().asFile.absolutePath,
            ) + sourceDirs.map { it.absolutePath }
        })
        doFirst { outputDir.get().asFile.deleteRecursively() }
    }

    val jarTask = tasks.register<Jar>("jar${variant.id.replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Packages the ${variant.id} Compose compiler plugin (${variant.supports})."
        archiveBaseName.set("compose-compiler-plugin")
        archiveAppendix.set(variant.id)
        from(compileTask.map { outputDir })
        // The CompilerPluginRegistrar service file is what makes the jar loadable via -Xplugin.
        from("src/main/resources")
    }

    tasks.named("assemble") { dependsOn(jarTask) }
    variant.id to jarTask
}

// ---------------------------------------------------------------------------
// Default-lowering simulator — one build per modern Kotlin line
// ---------------------------------------------------------------------------
// A test-only compiler plugin (sources in src/simulatorModernIr + src/simulatorRegistrar*) that
// injects the byte-exact expression Compose's default-argument lowering leaves in an OMITTED
// `Modifier` slot, so the guard in BugseeComposeIrExtension can be exercised against the REAL
// shape rather than a source-level `null` proxy.
//
// It has to be built per Kotlin line for the same reason the plugin does: it speaks the compiler's
// IR API, and the 2.2 `parameters`/`arguments` spelling does not exist in 2.1 (the src/test twin
// covers the k21 line from the module's own test compilation). Without these jars the
// DEFAULT_VALUE-composite repro is only ever EXECUTED against legacyIr, and a regression in the
// modernIr guard — the code every Kotlin 2.2-2.4 consumer runs — ships silently. That is exactly
// how the 4.0.5 host-app crash survived its first fix attempt.
val simulatorJars = composeVariants.associate { variant ->
    val capitalized = variant.id.replaceFirstChar { it.uppercase() }
    val compilerFiles = objects.fileCollection()
        .from(configurations["kotlinCompiler$capitalized"])
    val outputDir = layout.buildDirectory.dir("loweringSimulator/${variant.id}/classes")
    val sourceDirs = listOf(
        "src/simulatorModernIr/kotlin",
        "src/simulator${variant.registrarSourceSet.replaceFirstChar { it.uppercase() }}/kotlin",
    ).map { file(it) }

    val compileTask = tasks.register<JavaExec>("compileLoweringSimulator$capitalized") {
        group = "verification"
        description =
            "Compiles the Compose default-lowering simulator against Kotlin ${variant.kotlinVersion}."
        classpath = compilerFiles
        mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        inputs.files(sourceDirs).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.property("kotlinVersion", variant.kotlinVersion)
        outputs.dir(outputDir)
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(
                "-no-stdlib",
                "-jvm-target", "11",
                "-classpath", compilerFiles.asPath,
                "-d", outputDir.get().asFile.absolutePath,
            ) + sourceDirs.map { it.absolutePath }
        })
        doFirst { outputDir.get().asFile.deleteRecursively() }
    }

    val jarTask = tasks.register<Jar>("jarLoweringSimulator$capitalized") {
        group = "verification"
        description = "Packages the Compose default-lowering simulator for ${variant.id}."
        archiveBaseName.set("compose-lowering-simulator")
        archiveAppendix.set(variant.id)
        from(compileTask.map { outputDir })
        // The CompilerPluginRegistrar service file is what makes the jar loadable via -Xplugin.
        from("src/simulatorModernIr/resources")
    }

    variant.id to jarTask
}

// ---------------------------------------------------------------------------
// Cross-version verification
// ---------------------------------------------------------------------------
// Runs every variant through the real compiler of every Kotlin line we make a claim about. Kept in
// its own source set and task because it shells out to N compilers and is far slower than the unit
// tests — but it is the only check that can catch a variant that loads and then silently does
// nothing, which is how the 4.0.3 bound came to be wrong.
// 2.0.21 and 2.3.0 are here because the mapping CLAIMS them: 2.0 routes to the base artifact and
// 2.3.0-exact is the boundary where the k22 registrar's plain `val pluginId` must satisfy the
// abstract member 2.3 introduced. A claimed line with no row here is an unverified claim.
// The patch rows (2.1.10/20/21, 2.2.10/20, 2.3.10/20) pin the releases between each line's `.0` and
// its latest patch, which the plugin is compiled against a different patch of (issue #59).
//
// `-Pbugsee.matrix.extraKotlin=<v>[,<v>]` appends versions on top of that list; the scheduled
// workflow passes the newest published Kotlin release, so a compiler change is noticed within a week
// rather than at the next release. ComposeVariantMatrixTest derives the expected variant from the
// version's line and FAILS for a line no variant claims.
val extraMatrixKotlinVersions: List<String> =
    (findProperty("bugsee.matrix.extraKotlin") as String?).orEmpty()
        .split(",").map { it.trim() }.filter { it.isNotEmpty() }
val matrixKotlinVersions = (
    listOf(
        "1.9.22", "1.9.25", "2.0.21",
        "2.1.0", "2.1.10", "2.1.20", "2.1.21",
        "2.2.0", "2.2.10", "2.2.20", "2.2.21",
        "2.3.0", "2.3.10", "2.3.20", "2.3.21",
        "2.4.0", "2.4.10",
    ) + extraMatrixKotlinVersions
    ).distinct()

val matrixClasspaths = matrixKotlinVersions.associateWith { kotlinVersion ->
    val cfg = configurations.create("matrixCompiler${kotlinVersion.replace(".", "_")}") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies {
        cfg.name("org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlinVersion")
        cfg.name("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
        cfg.name("org.jetbrains.kotlin:kotlin-script-runtime:$kotlinVersion")
        cfg.name("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
        cfg.name("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0")
    }
    cfg
}

// The REAL Compose pipeline for Kotlin 1.9 (issue #119): the 1.9 line pairs with the androidx Compose
// compiler 1.5.x (1.5.15 is a legacy `ComponentRegistrar` plugin), and the stub fixtures above never
// run a Compose lowering at all. 1.5.15 is the release for Kotlin 1.9.25; its runtime is needed only
// so the compiler can resolve `Composer`. Non-transitive: the compiler classpath is the matrix one.
val compose19Compiler = configurations.create("compose19Compiler") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val compose19Runtime = configurations.create("compose19Runtime") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
val compose19CompilerCoordinates = "androidx.compose.compiler:compiler:1.5.15"
// Compose Multiplatform runtime, not the androidx one: the compiler only needs `Composer` to resolve.
val compose19RuntimeCoordinates = "org.jetbrains.compose.runtime:runtime-desktop:1.6.11"
dependencies {
    compose19Compiler(compose19CompilerCoordinates)
    compose19Runtime(compose19RuntimeCoordinates)
}

// The REAL Compose pipeline for Kotlin 2.x (issue #146): the Compose compiler ships with Kotlin from 2.0
// as kotlin-compose-compiler-plugin-embeddable, one artifact per Kotlin version. Non-transitive: the
// compiler classpath is the matrix one, and the 1.9-era runtime above is enough for `Composer`.
val compose2Versions = listOf("2.1.0", "2.2.0", "2.4.0")
val compose2Compilers = compose2Versions.associateWith { kotlinVersion ->
    configurations.create("compose2Compiler${kotlinVersion.replace(".", "_")}") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }.also {
        dependencies { it.name("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:$kotlinVersion") }
    }
}

val variantTest: SourceSet = sourceSets.create("variantTest") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += output + compileClasspath
}

configurations["variantTestImplementation"].extendsFrom(configurations["testImplementation"])

val composeVariantMatrix = tasks.register<Test>("composeVariantMatrix") {
    group = "verification"
    description = "Runs every Compose compiler-plugin variant against every supported Kotlin line."
    testClassesDirs = variantTest.output.classesDirs
    classpath = variantTest.runtimeClasspath
    useJUnit()

    // The k21 variant IS the module's own jar; the others come from the variant tasks.
    //
    // Their CONTENTS are declared inputs, not just their paths. Passing the paths as system
    // properties alone leaves this task UP-TO-DATE after a variant source change: the jar rebuilds,
    // the path string is unchanged, and the one suite that can detect a silently no-op'ing compiler
    // plugin quietly stops running. Verified by mutation — disabling tag injection in modernIr kept
    // this task green until these inputs existed. That is the exact failure class this suite exists
    // to catch, so the wiring matters as much as the assertions.
    val variantJarFiles: Map<String, Provider<RegularFile>> =
        mapOf("k21" to tasks.named<Jar>("jar").flatMap { it.archiveFile }) +
            variantJars.mapValues { (_, jarTask) -> jarTask.flatMap { it.archiveFile } }
    variantJarFiles.forEach { (id, jar) ->
        inputs.file(jar).withPropertyName("variantJar.$id").withPathSensitivity(PathSensitivity.NONE)
    }

    // Same contents-are-inputs reasoning as above: the simulator jars decide whether the
    // default-lowering repro runs against the real DEFAULT_VALUE composite at all, so a change to
    // them must re-run this suite rather than leave it UP-TO-DATE on an unchanged path string.
    val simulatorJarFiles: Map<String, Provider<RegularFile>> =
        simulatorJars.mapValues { (_, jarTask) -> jarTask.flatMap { it.archiveFile } }
    simulatorJarFiles.forEach { (id, jar) ->
        inputs.file(jar).withPropertyName("simulatorJar.$id").withPathSensitivity(PathSensitivity.NONE)
    }

    // Real Compose 1.5 compiler plugin + runtime for the Kotlin 1.9 pipeline test (immutable
    // coordinates, so the paths are enough).
    val compose19CompilerFiles = objects.fileCollection().from(compose19Compiler)
    val compose19RuntimeFiles = objects.fileCollection().from(compose19Runtime)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Dbugsee.compose19.compilerPlugin=${compose19CompilerFiles.singleFile.absolutePath}",
            "-Dbugsee.compose19.runtime=${compose19RuntimeFiles.singleFile.absolutePath}",
        )
    })

    val compose2CompilerFiles = compose2Compilers.mapValues { (_, cfg) -> objects.fileCollection().from(cfg) }
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        compose2CompilerFiles.map { (v, files) ->
            "-Dbugsee.compose2.compilerPlugin.$v=${files.singleFile.absolutePath}"
        }
    })
    inputs.property("compose2Versions", compose2Versions)

    inputs.property("compose19Coordinates", "$compose19CompilerCoordinates,$compose19RuntimeCoordinates")

    // The compiler jars come from immutable Maven coordinates, so the version list pins them; there
    // is no need to hash ~400 MB of compiler distributions on every up-to-date check.
    inputs.property("matrixKotlinVersions", matrixKotlinVersions)
    val matrixClasspathFiles: Map<String, FileCollection> =
        matrixClasspaths.mapValues { (_, cfg) -> objects.fileCollection().from(cfg) }

    // Resolved lazily: building the argument list at configuration time would force all seven
    // compiler distributions to download merely to CONFIGURE the task (e.g. on `gradle tasks`).
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dbugsee.matrix.extraKotlin=${extraMatrixKotlinVersions.joinToString(",")}") +
            variantJarFiles.map { (id, jar) -> "-Dbugsee.variantJar.$id=${jar.get().asFile.absolutePath}" } +
            simulatorJarFiles.map { (id, jar) -> "-Dbugsee.simulatorJar.$id=${jar.get().asFile.absolutePath}" } +
            matrixClasspathFiles.map { (v, files) -> "-Dbugsee.kotlinClasspath.$v=${files.asPath}" }
    })

    // Each case forks a compiler; the default 10-minute Gradle test timeout is ample but the
    // downloads on a cold cache are not, so make the failure legible.
    testLogging { showStandardStreams = false }
}

tasks.named("check") { dependsOn(composeVariantMatrix) }

// --- Publishing ---
// The nexus publish plugin is applied at the root project. This subproject
// only needs to define its publication — publishToSonatype from the root
// will aggregate it into the same staging repository as the main plugin.

// Empty sources/javadoc JARs — Maven Central requires them but this is proprietary.
// Each publication gets its own pair: shared jars make every Sign task claim the same
// `.asc` outputs, which Gradle 8.7 rejects as an undeclared dependency between
// e.g. publishK22* and signK24Publication.
fun emptyJars(name: String): Pair<TaskProvider<Jar>, TaskProvider<Jar>> {
    val cap = name.replaceFirstChar { it.uppercase() }
    val sources = tasks.register<Jar>("emptySourcesJar$cap") {
        archiveClassifier.set("sources")
        archiveAppendix.set(name)
    }
    val javadoc = tasks.register<Jar>("emptyJavadocJar$cap") {
        archiveClassifier.set("javadoc")
        archiveAppendix.set(name)
    }
    return sources to javadoc
}

val (emptySourcesJar, emptyJavadocJar) = emptyJars("k21")
val variantEmptyJars = composeVariants.associate { variant ->
    variant.id to emptyJars(variant.id)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "bugsee-compose-compiler-plugin"
            artifact(emptySourcesJar)
            artifact(emptyJavadocJar)

            pom {
                name.set("Bugsee Compose Compiler Plugin")
                description.set("Kotlin compiler plugin for Bugsee Compose tag injection and secure modifier auto-insertion.")
                url.set("https://www.bugsee.com")

                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("bugsee")
                        name.set("Bugsee, Inc")
                        email.set("support@bugsee.com")
                    }
                }
                scm {
                    url.set("https://bugsee.com/")
                }
            }
        }

        // One publication per Kotlin line. The unsuffixed artifact above stays the k21 build so
        // already-published coordinates keep meaning what they meant; newer lines get their own
        // artifactId, which the Gradle plugin selects from the consumer's Kotlin version.
        composeVariants.forEach { variant ->
            val (sourcesJar, javadocJar) = variantEmptyJars.getValue(variant.id)
            create<MavenPublication>(variant.id) {
                artifactId = "bugsee-compose-compiler-plugin-${variant.id}"
                artifact(variantJars.getValue(variant.id))
                artifact(sourcesJar)
                artifact(javadocJar)

                pom {
                    name.set("Bugsee Compose Compiler Plugin (${variant.id})")
                    description.set(
                        "Kotlin compiler plugin for Bugsee Compose tag injection and secure " +
                            "modifier auto-insertion, built for ${variant.supports}."
                    )
                    url.set("https://www.bugsee.com")

                    licenses {
                        license {
                            name.set("MIT License")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                    developers {
                        developer {
                            id.set("bugsee")
                            name.set("Bugsee, Inc")
                            email.set("support@bugsee.com")
                        }
                    }
                    scm {
                        url.set("https://bugsee.com/")
                    }
                }
            }
        }
    }
}

// Local Maven repo the ROOT project's integrationTest fixtures resolve these artifacts from (the
// Compose pipeline fixtures: the Kotlin Gradle plugin adds the artifact to the compilation's plugin
// classpath exactly as for a real consumer). Wiped before every publish so a stale SNAPSHOT build can
// never be picked up. The root build refers to this directory by path only.
val integrationTestComposeRepoDir = layout.buildDirectory.dir("integrationTest/compose-plugin-repo")
publishing {
    repositories {
        maven {
            name = "IntegrationTest"
            url = uri(integrationTestComposeRepoDir)
        }
    }
}
val cleanIntegrationTestComposeRepo = tasks.register<Delete>("cleanIntegrationTestComposeRepo") {
    delete(integrationTestComposeRepoDir)
}
tasks.withType<PublishToMavenRepository>().configureEach {
    if (name.endsWith("ToIntegrationTestRepository")) dependsOn(cleanIntegrationTestComposeRepo)
}

// Same in-memory key path as the root build (see there). This project configures
// its own signing, so without its own copy the Compose artifacts would keep
// requiring the on-disk keyring that CI does not have.
val signingKey = providers.environmentVariable("SIGNING_KEY").orNull
val hasSigningCredentials = !signingKey.isNullOrBlank() || project.hasProperty("signing.keyId")

signing {
    isRequired = false
    if (!signingKey.isNullOrBlank()) {
        useInMemoryPgpKeys(signingKey, providers.environmentVariable("SIGNING_PASSWORD").orNull.orEmpty())
    }
    sign(publishing.publications)
}

// See root build.gradle.kts for rationale — `enabled` beats `onlyIf`
// here because Gradle still evaluates the Sign task's built-in
// "Signing is required, or signatory is set" spec under `onlyIf`
// alone, and that spec's lazy `getSignatory()` call throws on some
// no-credentials Gradle 8.7+ shapes rather than returning null.
tasks.withType<Sign>().configureEach {
    enabled = !version.toString().contains("SNAPSHOT") && hasSigningCredentials
}

// Same defense as the root project: custom artifacts + signing can leave
// PublishToMaven* without an explicit edge to every Sign task Gradle later
// validates against.
tasks.withType<PublishToMavenRepository>().configureEach {
    dependsOn(tasks.withType<Sign>())
}
tasks.withType<PublishToMavenLocal>().configureEach {
    dependsOn(tasks.withType<Sign>())
}
