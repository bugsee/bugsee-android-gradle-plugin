package com.bugsee.android.gradle.upload

import com.bugsee.android.gradle.BugseePluginImpl
import com.bugsee.android.gradle.manifest.ManifestModifier
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.util.GradleVersion
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Task that uploads the assembled AAB or APK to the Bugsee backend
 * for size analysis.
 *
 * Creates a ZIP archive containing:
 * - The bundle file (AAB or APK)
 * - The R8/ProGuard mapping file (if present), for deobfuscation
 *
 * Uses the same two-stage upload pattern as symbol/mapping uploads:
 * 1. POST JSON metadata to get a presigned S3 URL
 * 2. PUT the ZIP to the presigned URL
 */
abstract class BundleUploadTask : DefaultTask() {

    @get:Input
    abstract val debug: Property<Boolean>

    /**
     * Fail the task when the build registration does not complete. Wired from
     * [com.bugsee.android.gradle.BugseePluginExtension.failOnUploadError] (default `false`: warn only).
     */
    @get:Input
    @get:Optional
    abstract val failOnUploadError: Property<Boolean>

    @get:Input
    abstract val variantName: Property<String>

    @get:Input
    abstract val buildConfiguration: Property<String>

    @get:Input
    abstract val endpoint: Property<String>

    @get:Input
    abstract val format: Property<String>

    @get:InputFile
    @get:Optional
    abstract val bundleFile: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    abstract val apkDirectory: DirectoryProperty

    @get:InputFile
    abstract val manifestFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    abstract val mappingFile: RegularFileProperty

    /**
     * The resolved BUILD_UUID for this variant, written by
     * [com.bugsee.android.gradle.manifest.BugseeBuildIdResolveTask].
     * See [MappingUploadTask.resolvedBuildIdFile] for the full
     * rationale; the bundle upload must key off the same UUID so the
     * server-side bundle, mapping, native-symbol, and runtime crash
     * records all share one identity per build.
     */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val resolvedBuildIdFile: RegularFileProperty

    // Shared BuildService that collects per-task timings across the
    // whole build. `@ServiceReference(name)` declaratively auto-wires
    // the task to the service registered under that name in
    // `BugseePluginImpl.apply()` — no explicit `task.set(...)` or
    // `task.usesService(...)` call required on the registration site.
    @get:ServiceReference(BugseePluginImpl.BUILD_TIMING_SERVICE_NAME)
    abstract val timingService: Property<BuildTimingService>

    // Android `compileSdk` rendered as a string — wired from the
    // `android { compileSdk = N }` DSL at task registration. Sent as
    // `build_sdk_version` in the upload payload so the server can
    // distinguish builds compiled against different SDK levels. The
    // property is optional because `compileSdk` can be unset in
    // exotic configurations (the plugin also allows
    // `compileSdkPreview` or `compileSdkExtension`).
    @get:Input
    @get:Optional
    abstract val buildSdkVersion: Property<String>

    // Pre-resolved app token from the plugin's extension (closures /
    // provider / defaultAppToken). Populated at task registration
    // via `AppTokenResolver.resolveFromExtension(...)` so the
    // `@TaskAction` can avoid `project.extensions.getByType(...)` —
    // a configuration-cache violation. Empty / unset means the
    // extension provided nothing and the task must fall back to the
    // manifest meta-data lookup.
    @get:Input
    @get:Optional
    abstract val preResolvedAppToken: Property<String>

    // Set at registration when a placeholder app token was ignored while resolving (absent otherwise,
    // so inputs of ordinary builds are unchanged). With no real token the task then logs an info skip
    // line instead of the missing-token warnings.
    @get:Input
    @get:Optional
    abstract val placeholderTokenSeen: Property<Boolean>

    // `res/` source files from the app's main source set — used by
    // `AppTokenResolver.resolveFromManifest` only when the manifest
    // meta-data tag resolves to an `@string/foo` reference. Wired
    // from `android.sourceSets.main.res.getSourceFiles()` at
    // registration, so the resolver walks a plain file list at
    // execution without touching the Android DSL (which would be a
    // CC leak).
    //
    // Declared `@Internal` — this is a runtime lookup surface, not
    // a real build input. Including it as `@InputFiles` would pull
    // the entire `res/` tree into task-up-to-date snapshotting for
    // a fallback path almost nobody hits.
    @get:Internal
    abstract val stringResourceFiles: ConfigurableFileCollection

    // Feature-flag for the chunked upload path. Wired from
    // `extension.buildInfo.sizeAnalysis.chunkedUpload` at task
    // registration — reading it here (rather than at `@TaskAction`
    // time via `project.extensions`) keeps the task CC-clean.
    @get:Input
    abstract val chunkedUpload: Property<Boolean>

    // `true` when the user has enabled `bugsee.buildInfo.sizeAnalysis.enabled`.
    // The task is registered whenever `buildInfo.enabled` is on (the
    // default); this flag controls whether the metadata POST also
    // requests a presigned URL for the artefact bytes. Mirrors the
    // appserver's `request_artifact_upload` body field.
    //
    //   - `false` (default): metadata-only POST, server returns
    //     `size_analysis_status: 'unavailable'`. Build-info path.
    //   - `true`: same POST + `request_artifact_upload: true`. Server
    //     returns a presigned PUT URL; the task ships the artefact.
    @get:Input
    abstract val requestArtifactUpload: Property<Boolean>

    // Project root — handed to `VcsMetadataResolver.resolve(...)` so
    // it can shell out to `git` when no CI provider env matches.
    // Wired from `project.layout.projectDirectory` at registration;
    // the task action reads `projectDirectory.get().asFile` instead
    // of `project.projectDir` (the latter being a CC violation).
    //
    // Declared `@Internal`, NOT `@InputDirectory` — `@InputDirectory`
    // would make Gradle snapshot the entire project tree (including
    // `.gradle/`, `build/`, IDE files) on every up-to-date check,
    // which is wildly expensive for what is effectively a runtime
    // lookup surface used only to exec `git`.
    @get:Internal
    abstract val projectDirectory: DirectoryProperty

    // ── In-build size-check inputs ─────────────────────────────────
    //
    // Resolved at task registration via DSL → env-var fallback in
    // `BugseePluginImpl.registerBundleUploadTask`. A `0` in any threshold
    // is treated as "disabled" (the resolver normalises to absent),
    // so users can leave a single gate active without having to spell
    // out the others.
    //
    // All five are optional. The check is a no-op when `enabled` is
    // unset/false or when no threshold is active.
    @get:Input
    @get:Optional
    abstract val sizeCheckEnabled: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val sizeCheckWarningPercent: Property<Double>

    @get:Input
    @get:Optional
    abstract val sizeCheckFailPercent: Property<Double>

    @get:Input
    @get:Optional
    abstract val sizeCheckWarningBytes: Property<Long>

    @get:Input
    @get:Optional
    abstract val sizeCheckFailBytes: Property<Long>

    // ── Dependencies-collection inputs ─────────────────────────────
    //
    // Wired from `extension.buildInfo.dependencies` at registration.
    // The task resolves + serialises the dep graph at execution time
    // so a configuration-time crash in some other plugin never
    // bleeds into Bugsee's task graph (collection is best-effort,
    // mirrors the rest of the build-info path).

    /** Master gate. When `false` / unset, the dep-collection step is
     *  skipped entirely (no resolution, no PUT, no `dependencies_summary`
     *  in the metadata POST). */
    @get:Input
    @get:Optional
    abstract val requestDependenciesUpload: Property<Boolean>

    /** One of `"runtime"`, `"runtime_direct_only"`, `"compile_runtime"`.
     *  Controls the collection scope: `"runtime_direct_only"` keeps only
     *  first-level deps (sets `directOnly`), while `"runtime"` emits the
     *  full runtime classpath. `"compile_runtime"` is reserved (needs a
     *  second resolved configuration) and currently falls back to
     *  `"runtime"` with a warning. The scope is also recorded in the
     *  payload's `collection_config` for comparability gating. */
    @get:Input
    @get:Optional
    abstract val dependenciesScope: Property<String>

    /** Whether to include Gradle's selection reason on each entry. */
    @get:Input
    @get:Optional
    abstract val dependenciesIncludeReason: Property<Boolean>

    /** Cap on the per-entry list. Above this the summary's `truncated`
     *  flag is set. */
    @get:Input
    @get:Optional
    abstract val dependenciesMaxCount: Property<Int>

    /** `"group:name" → "implementation"/"api"/...` map built from the
     *  project's declared dependencies at registration. Only direct
     *  entries receive a scope; transitives stay `null`. */
    @get:Input
    @get:Optional
    abstract val declaredScopes: MapProperty<String, String>

    /** File-collection dependencies (raw .jar / .aar refs) encoded as
     *  `"scopeOrEmpty|displayName"`. Encoded as strings so the input
     *  is configuration-cache-safe regardless of the underlying file
     *  type. */
    @get:Input
    @get:Optional
    abstract val fileDependencies: ListProperty<String>

    /** Resolved root of the variant's runtime classpath — walked by
     *  [DependencyCollector]. Declared `@Internal`: it's a live
     *  Gradle computation, not a fingerprintable input, so it must
     *  not participate in up-to-date checks (Gradle re-runs the task
     *  whenever the underlying configuration changes via the
     *  build-script classpath). */
    @get:Internal
    abstract val runtimeRootComponent: Property<ResolvedComponentResult>

    // ── Timings-collection inputs ──────────────────────────────────
    //
    // Wired from `extension.buildInfo.timings` at registration.
    // The actual capture happens continuously throughout the build
    // via the always-on `BuildTimingService`; this flag gates only
    // whether the upload task USES the captured data. Disabling it
    // omits both the inline `build_metadata.timings` summary block
    // and the `request_timings_upload: true` flag (so the server
    // never signs a presigned PUT URL).

    /** Master gate. When `false` / unset, the inline timings summary
     *  is omitted from the metadata POST and the detail-blob PUT is
     *  skipped. */
    @get:Input
    @get:Optional
    abstract val timingsEnabled: Property<Boolean>

    /**
     * Build-actions manifest output. JSON file declaring which
     * build-info actions this Gradle plugin handled for this variant
     * — read by the Bugsee fastlane plugin (and any other Bugsee
     * producer running alongside this build) so they can skip
     * per-action work the plugin already did.
     *
     * Schema (version 1) is documented in
     * `Fastlane::Bugsee::Handshake` (fastlane-plugin-bugsee/lib/
     * fastlane/plugin/bugsee/helper/bugsee_handshake.rb). Keep the
     * `actions` keys + the schema_version IN LOCKSTEP with the
     * fastlane reader's `ACTION_KEYS` list; an unilateral rename on
     * either side silently breaks de-duplication.
     *
     * Wired by [com.bugsee.android.gradle.BugseePluginImpl] to
     * `<project>/build/intermediates/bugsee/<variant>/build-actions.json`
     * — same parent dir as `build-id.txt`, so a single glob
     * matching every file under each per-variant
     * `intermediates/bugsee/<dir>` catches both files.
     */
    @get:OutputFile
    @get:Optional
    abstract val buildActionsManifestFile: RegularFileProperty

    /** Plugin version baked into the manifest's `producer_version`
     *  field so the fastlane reader can attribute skip decisions
     *  back to a specific Bugsee Android Gradle plugin release. */
    @get:Input
    @get:Optional
    abstract val pluginVersion: Property<String>

    // ── Build-info bundle (Phase D) — CLI plumbing ───────────────────
    // When the registration response carries `build_info_upload_endpoint`
    // (appserver Phase C + the org feature flag), deps + timings ship as
    // ONE zstd bundle via `bugsee-cli upload build-info` instead of the
    // two legacy gzip PUTs. Mirrors the CLI wiring on MappingUploadTask.

    /** Explicit `bugsee-cli` path (from `BugseePluginExtension.cliPath`);
     *  when unset the binary is auto-downloaded by version. `@Internal`
     *  (matching MappingUploadTask): the source of truth is what's on disk
     *  when the task runs, so a developer changing the path between builds
     *  shouldn't fail this task's up-to-date check. */
    @get:Internal
    abstract val cliPath: Property<String>

    /** `bugsee-cli` FLOOR version to auto-download when [cliPath] is unset. */
    @get:Input
    @get:Optional
    abstract val cliVersion: Property<String>

    /** Whether to auto-update the `bugsee-cli` binary to the latest
     *  non-breaking release above [cliVersion]. Wired from
     *  `BugseePluginExtension.cliAutoUpdate` (default `true`). `@Optional` —
     *  defaults to `true` when unset. */
    @get:Input
    @get:Optional
    abstract val cliAutoUpdate: Property<Boolean>

    /** Gradle user home — the auto-download cache root for the CLI. */
    @get:Internal
    abstract val gradleUserHomeDir: DirectoryProperty

    /** Escape hatch: when `true` (env `BUGSEE_LEGACY_BUILDINFO_GZIP=1`),
     *  force the legacy per-blob gzip PUTs even when the server signed a
     *  build-info bundle URL. Emergency rollback during the soak. */
    @get:Input
    @get:Optional
    abstract val legacyBuildInfoGzip: Property<Boolean>

    /** Injected by Gradle. CC-safe replacement for `project.exec` —
     *  required when the action shells out to `bugsee-cli`. */
    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun execute() {
        val isDebug = debug.get()
        val manifest = manifestFile.get().asFile

        if (isDebug) logger.warn("Bugsee: Upload bundle task for variant ${variantName.get()} (${format.get()})")

        // Resolve app token — plugin-side first (pre-resolved into
        // `preResolvedAppToken` at registration), manifest fallback
        // second. Never touches `project` at execution time.
        val preResolved = preResolvedAppToken.orNull?.takeIf { it.isNotEmpty() }
        var placeholderSeen = placeholderTokenSeen.getOrElse(false)
        val appToken = preResolved
            ?: AppTokenResolver.resolveFromManifest(
                manifestFile = manifest,
                stringResourceFiles = stringResourceFiles,
                logger = logger,
                debug = isDebug,
                warnIfMissing = !placeholderSeen,
                onPlaceholder = { placeholderSeen = true },
            )
        if (appToken == null) {
            if (placeholderSeen) {
                AppTokenResolver.logPlaceholderSkip(logger, "build-info", variantName.get())
            } else {
                logger.warn("Bugsee: Could not resolve appToken for variant ${variantName.get()}. Skipping bundle upload.")
            }
            return
        }

        // Source of truth: the resolve task's output. See
        // resolvedBuildIdFile KDoc — uploading under the manifest
        // meta-data would mismatch the SDK's runtime UUID for every
        // R8-minified build.
        val buildUUID = readResolvedBuildUuid()
        if (buildUUID.isEmpty()) {
            logger.warn("Bugsee: Resolved BUILD_UUID file is empty for variant ${variantName.get()}. Skipping bundle upload.")
            return
        }

        // Get version and package info
        val versionName = ManifestModifier.getVersionName(manifest)
        val versionCode = ManifestModifier.getVersionCode(manifest)
        val packageName = ManifestModifier.getPackageName(manifest)
        if (versionCode == null) {
            logger.warn("Bugsee: Could not find 'android:versionCode' in AndroidManifest.xml for variant ${variantName.get()}. Skipping bundle upload.")
            return
        }

        // Resolve the artifact file
        val artifactFile = resolveArtifactFile()
        if (artifactFile == null || !artifactFile.exists()) {
            if (isDebug) logger.warn("Bugsee: Artifact file not found for variant ${variantName.get()}. Skipping bundle upload.")
            return
        }

        // Resolve mapping file (optional)
        val mapping = mappingFile.orNull?.asFile?.takeIf { it.exists() && it.length() > 0 }
        if (isDebug) {
            if (mapping != null) {
                logger.warn("Bugsee: Including mapping file: ${mapping.path}")
            } else {
                logger.warn("Bugsee: No mapping file found (minification may be disabled)")
            }
        }

        // Resolve the CLI lazily (auto-download is cached under
        // gradleUserHome). Reused for two things: packing the upload ZIP
        // just below (zstd-compressed mapping) and, later, shipping the
        // build-info bundle. The closure has no side effects until invoked,
        // so defining it here is free; a null result (no CLI resolvable)
        // makes both paths fall back to their native implementations.
        val legacyGzip = legacyBuildInfoGzip.getOrElse(false)
        val gradleUserHome = gradleUserHomeDir.orNull?.asFile
        val resolveCli: () -> File? = {
            if (gradleUserHome != null) {
                val resolved = CliBinaryResolver.resolve(
                    cliVersion = cliVersion.orNull,
                    cliPath = cliPath.orNull,
                    execOps = execOps,
                    gradleUserHome = gradleUserHome,
                    logger = logger,
                    debug = isDebug,
                    autoUpdate = cliAutoUpdate.orNull ?: true,
                )
                // A pending interrupt can make the resolver report "no CLI" (e.g. bad cliPath): still a cancel.
                if (resolved == null) HttpRetry.throwIfInterrupted()
                resolved
            } else {
                null
            }
        }

        // Create ZIP containing bundle + optional mapping. Prefers the CLI
        // packer (zstd mapping) when eligible, native DEFLATE otherwise.
        //
        // LAZY: only the native fallback path needs a pre-packed ZIP — the CLI
        // `upload build` path packs the raw artefact itself. Wrapping in `lazy`
        // avoids packing the (potentially large) artefact twice when the CLI
        // handles the upload; the native path forces it via `.value`.
        val uploadZip = lazy {
            createUploadZip(
                bundle = artifactFile,
                mapping = mapping,
                buildUUID = buildUUID,
                resolveCli = resolveCli,
                legacyGzip = legacyGzip,
                isDebug = isDebug,
            )
        }

        // Best-effort VCS metadata — never fails the build.
        // `projectDirectory` is wired from `project.layout
        // .projectDirectory` at task registration, so we read it as
        // a plain File here without touching `project` at execution
        // time (CC-safe).
        val vcs = try {
            VcsMetadataResolver.resolve(projectDirectory.get().asFile)
        } catch (e: Exception) {
            HttpRetry.throwIfInterrupted()
            if (isDebug) logger.warn("Bugsee: VCS metadata resolution failed: ${e.message}")
            com.bugsee.android.gradle.upload.VcsMetadata()
        }
        if (isDebug && vcs.isNotEmpty()) {
            logger.warn(
                "Bugsee: VCS metadata — provider=${vcs.vcsProvider} repo=${vcs.vcsRepo} " +
                    "branch=${vcs.branch} baseBranch=${vcs.baseBranch} " +
                    "commit=${vcs.commitSha?.take(8)} pr=${vcs.prNumber}"
            )
        }

        // Single snapshot of the timing service's records — used by
        // BOTH the inline `build_metadata.timings` summary AND the
        // detail-blob serializer downstream. Snapshotted ONCE so a
        // task completing between the two consumers can't make the
        // inline summary disagree with the detail blob (e.g. inline
        // shows a task the blob omits, or vice versa). `null` when
        // the timing service was never wired in (Gradle edge cases).
        val timingsSnapshot: List<TaskTiming>? = timingService.orNull?.timeline()

        // Build-process provenance — best-effort. Caught wide so a
        // misbehaving resolver or a missing BuildService never turns
        // into a failed upload: size analysis is strictly auxiliary
        // and must not kill an otherwise-green CI build.
        val buildMetadata = try {
            resolveBuildMetadataJson(timingsSnapshot)
        } catch (e: Exception) {
            HttpRetry.throwIfInterrupted()
            if (isDebug) logger.warn("Bugsee: build_metadata resolution failed: ${e.message}")
            null
        }

        // Hoisted above the try{} so the build-actions manifest
        // write in the `finally` block can read them. The same
        // values are also re-used inside the upload metadata
        // construction below.
        val wantsArtifactUpload = requestArtifactUpload.getOrElse(false)
        val wantsDependenciesUpload = requestDependenciesUpload.getOrElse(false)

        try {
            // VCS sub-object — nested to match the appserver's
            // `VcsMetadataSchema`. Each field only lands if we
            // actually resolved it, so the server distinguishes
            // "unknown" from "known empty". The whole sub-object is
            // omitted when no VCS fields resolved at all.
            val vcsJson = JSONObject().apply {
                vcs.commitSha?.let   { put("commit_sha", it) }
                vcs.baseSha?.let     { put("base_sha", it) }
                vcs.branch?.let      { put("branch", it) }
                vcs.baseBranch?.let  { put("base_branch", it) }
                vcs.prNumber?.let    { put("pr_number", it) }
                vcs.vcsProvider?.let { put("provider", it) }
                vcs.vcsRepo?.let     { put("repo", it) }
            }

            // Raw artifact byte count — captured up-front (synchronous,
            // O(1) `length()` on a File) and sent in the upload payload
            // so the next build's size-check has a baseline to query.
            // Distinct from the wrapper-zip's size which the upload
            // pipeline assembles further down: the server stores the
            // actual artifact size, not whatever the transport-layer
            // wrapper happens to be.
            val artifactSize = artifactFile.length()

            // Run the dependency collector when the user has opted in
            // (default-on path). All-or-nothing: a resolution failure
            // (e.g. a misbehaving custom dependency resolver in the
            // user's project) drops back to "no deps payload" without
            // failing the metadata POST. Same posture as
            // `buildMetadata` above — best-effort enrichment.
            val depsPayload: DepsPayload? = if (wantsDependenciesUpload) {
                try {
                    resolveDependenciesPayload()
                } catch (e: Exception) {
                    HttpRetry.throwIfInterrupted()
                    if (isDebug) logger.warn(
                        "Bugsee: dependency collection failed: ${e.message} — skipping deps upload"
                    )
                    null
                }
            } else null

            // Build-timings detail blob. Gated by the user-facing
            // `buildInfo.timings.enabled` DSL flag (default ON,
            // mirrored by the inline-summary guard in
            // [resolveBuildMetadataJson]). When disabled, BOTH the
            // inline `build_metadata.timings` block AND the detail
            // blob are omitted so the appserver never signs a
            // presigned timings PUT URL. The `BuildTimingService`
            // itself stays registered regardless — its per-task
            // overhead is sub-millisecond — but its data is unused.
            val timingsPayload: TimingsPayload? = if (
                timingsEnabled.getOrElse(true)
            ) {
                try {
                    resolveTimingsPayload(timingsSnapshot)
                } catch (e: Exception) {
                    HttpRetry.throwIfInterrupted()
                    if (isDebug) logger.warn(
                        "Bugsee: timings serialisation failed: ${e.message} — skipping timings upload"
                    )
                    null
                }
            } else null

            // Build JSON metadata
            val json = JSONObject().apply {
                put("uuid", buildUUID)
                put("package_id", packageName)
                put("version", versionName)
                put("build", versionCode)
                put("build_configuration", buildConfiguration.get())
                put("format", format.get())
                put("has_mapping", mapping != null)
                put("artifact_size", artifactSize)
                // Server reads this to decide whether to start the
                // record at `'unavailable'` (build-info only) or
                // `'uploading'` (sign + return a presigned PUT URL).
                put("request_artifact_upload", wantsArtifactUpload)
                // Independent of artefact upload — opts in to the deps
                // upload sub-feature and tells the server to sign a
                // second presigned PUT URL.
                if (depsPayload != null) {
                    put("request_dependencies_upload", true)
                    put("dependencies_summary", depsPayload.summaryJson)
                }
                // Independent of artefact + deps uploads — opts in to
                // the timings detail-blob feature. The inline summary
                // lives under `build_metadata.timings` already; this
                // flag tells the server to sign a third presigned PUT
                // URL that the producer uses for the detail blob.
                if (timingsPayload != null) {
                    put("request_timings_upload", true)
                }
                // Opt into the converged build-info bundle whenever we have
                // any build-info to ship. The server only signs a
                // `build_info_upload_endpoint` when the org's
                // `BUGSEE_FEATURE_BUILD_INFO_BUNDLE_ENABLED` flag is on; we
                // keep requesting deps/timings URLs too so the legacy path
                // stays available for fallback (and for orgs not yet on the
                // flag) during the soak.
                if (depsPayload != null || timingsPayload != null) {
                    put("request_build_info_upload", true)
                }
                if (vcsJson.length() > 0) put("vcs", vcsJson)
                // Machine + plugin/Gradle versions + per-category
                // Gradle task timings (see resolveBuildMetadataJson).
                buildMetadata?.let { put("build_metadata", it) }
            }.toString()

            // In-build size-check: resolve thresholds + fetch the
            // baseline BEFORE upload so the lookup does not see the build
            // we are about to create; `exclude_uuid` additionally keeps a
            // CI re-run (same uuid, already registered by the failed first
            // attempt) from comparing with itself. The actual evaluation
            // (and possible throw) happens AFTER the upload so a
            // FAIL still leaves the new build in the system for
            // diagnosis. `null` means "not configured / no eligible
            // baseline / lookup failed" — all of which collapse to
            // PASS-skip.
            val sizeCheckThresholds = resolveSizeCheckThresholds()
            val baseline: BaselineClient.Baseline? = if (
                sizeCheckEnabled.getOrElse(false) && sizeCheckThresholds.anyActive
            ) {
                fetchSizeCheckBaseline(
                    endpoint = endpoint.get(),
                    appToken = appToken,
                    packageId = packageName ?: "",
                    format = format.get(),
                    buildConfiguration = buildConfiguration.get(),
                    logger = logger,
                    debug = isDebug,
                )
            } else null

            // `resolveCli` / `legacyGzip` are resolved once up front (before
            // the upload ZIP is packed) and reused here. The build-info bundle
            // still pays the CLI auto-download only when the server actually
            // signs a `build_info_upload_endpoint` — `resolveCli` is invoked
            // lazily inside the uploader, and a null result falls back to the
            // legacy per-blob PUTs.

            val chunked = wantsArtifactUpload && chunkedUpload.get()

            // CLI-primary path: ONE `bugsee-cli upload build` does the whole
            // artefact upload — registration POST, pack (artefact + zstd
            // mapping), the presigned PUT (single-PUT or chunked), and the
            // build-info bundle from the same registration. The plugin owns
            // *what* (the metadata body + which files); the CLI owns *how*.
            //
            // Gated on the pinned CLI shipping `upload build`. DEFAULT_VERSION
            // (0.7.12) is >= UPLOAD_BUILD_MIN_VERSION, so this path is ACTIVE by
            // default; the gate exists so the path CAN be made inert by pinning
            // an older `cliVersion`. Also requires not-forced-legacy. A
            // structural CLI failure / unavailable binary falls through to the
            // native Bundle/ChunkedBundleUploader path below; a substantive
            // failure (bad token / server) is NOT retried natively — the native
            // path would hit the same error. A cancelled build (interrupt) never falls
            // back: it is rethrown, flag intact.
            var uploadHandled = false
            // Set when the build registration did not complete; failOnUploadError then fails the task
            // after the size check below (a failed upload must not hide a size-check verdict).
            var uploadFailed = false
            if (wantsArtifactUpload && !legacyGzip && cliSupportsUploadBuild()) {
                val cli = resolveCli()
                if (cli != null) {
                    val payloadFile = File.createTempFile("bugsee-build-payload-$buildUUID", ".json")
                    payloadFile.deleteOnExit()
                    try {
                        payloadFile.writeText(json)
                        // Don't start a registration subprocess for a build that is already cancelled.
                        HttpRetry.throwIfInterrupted()
                        val result = CliUploader.uploadBuild(
                            execOps = execOps,
                            cliBinary = cli,
                            endpoint = endpoint.get(),
                            appToken = appToken,
                            payloadJsonFile = payloadFile,
                            artifactFile = artifactFile, // RAW artefact — the CLI packs it
                            mappingFile = mapping,
                            depsJsonFile = depsPayload?.jsonFile,
                            timingsJsonFile = timingsPayload?.jsonFile,
                            chunked = chunked,
                            logger = logger,
                            debug = isDebug,
                        )
                        if (!result.success) HttpRetry.throwIfInterrupted()
                        uploadHandled = result.success || !result.shouldFallbackForBuildRegistration
                        if (!result.success && uploadHandled) uploadFailed = true
                        if (!result.success && result.shouldFallback && uploadHandled) {
                            logger.warn(
                                "Bugsee: bugsee-cli was killed or crashed (exit ${result.exitCode}) during build " +
                                    "registration; registration state is unknown, so the native " +
                                    "uploader is NOT attempted to avoid a duplicate registration.",
                            )
                        }
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw e
                    } catch (e: Exception) {
                        HttpRetry.throwIfInterrupted()
                        logger.warn(
                            "Bugsee: bugsee-cli upload build threw — falling back to " +
                                "the native uploader. Cause: ${BundleUploader.scrubForLog(e.message ?: "", appToken)}",
                        )
                    } finally {
                        payloadFile.delete()
                    }
                }
            }

            // Native fallback (used when the CLI path is inert/unavailable or
            // hit a structural failure). Chunked first, then single-PUT — both
            // consume the lazily-packed uploadZip and carry their own build-info
            // handling. Best-effort: a failed upload only warns, unless failOnUploadError is on.
            if (!uploadHandled) {
                var chunkedSucceeded = false
                if (chunked) {
                    try {
                        ChunkedBundleUploader.upload(
                            uploadZip = uploadZip.value,
                            metadata  = JSONObject(json),
                            appToken  = appToken,
                            endpoint  = endpoint.get(),
                            dependenciesGzFile = depsPayload?.gzFile,
                            timingsGzFile = timingsPayload?.gzFile,
                            execOps = execOps,
                            resolveCli = resolveCli,
                            depsJsonFile = depsPayload?.jsonFile,
                            timingsJsonFile = timingsPayload?.jsonFile,
                            legacyBuildInfoGzip = legacyGzip,
                            logger    = logger,
                            debug     = isDebug,
                        )
                        chunkedSucceeded = true
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw e
                    } catch (e: java.io.IOException) {
                        // A cancelled build must stay cancelled, not become a fallback or a warning.
                        if (HttpRetry.isInterruption(e)) {
                            Thread.currentThread().interrupt()
                            throw e
                        }
                        logger.warn("Bugsee: chunked upload failed — falling back to single-PUT. Cause: ${BundleUploader.scrubForLog(e.message ?: "", appToken)}")
                    } catch (e: Exception) {
                        HttpRetry.throwIfInterrupted()
                        logger.warn("Bugsee: chunked upload failed — falling back to single-PUT. Cause: ${BundleUploader.scrubForLog(e.message ?: "", appToken)}")
                    }
                }

                if (!chunkedSucceeded) {
                    try {
                        val artifactUploaded = BundleUploader.uploadData(
                            file = uploadZip.value,
                            json = json,
                            appToken = appToken,
                            endpoint = endpoint.get(),
                            requestArtifactUpload = wantsArtifactUpload,
                            dependenciesGzFile = depsPayload?.gzFile,
                            timingsGzFile = timingsPayload?.gzFile,
                            execOps = execOps,
                            resolveCli = resolveCli,
                            depsJsonFile = depsPayload?.jsonFile,
                            timingsJsonFile = timingsPayload?.jsonFile,
                            legacyBuildInfoGzip = legacyGzip,
                            logger = logger,
                            debug = isDebug
                        )
                        if (!artifactUploaded) uploadFailed = true
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw e
                    } catch (e: java.io.IOException) {
                        // A cancelled build must stay cancelled, not become a fallback or a warning.
                        if (HttpRetry.isInterruption(e)) {
                            Thread.currentThread().interrupt()
                            throw e
                        }
                        logger.error("Bugsee: build upload failed (build-info / size analysis unavailable for this build): ${BundleUploader.scrubForLog(e.message ?: "", appToken)}")
                        uploadFailed = true
                    } catch (e: Exception) {
                        HttpRetry.throwIfInterrupted()
                        logger.error("Bugsee: build upload failed (build-info / size analysis unavailable for this build): ${BundleUploader.scrubForLog(e.message ?: "", appToken)}")
                        uploadFailed = true
                    }
                }
            }

            // Evaluate size-check thresholds AFTER the upload so a
            // failing build is still recorded server-side (the user
            // wants the failed artifact in the dashboard for
            // diagnosis). When the lookup yielded no baseline (first
            // build / network hiccup / lookup disabled), there's
            // nothing to compare against — log an info breadcrumb
            // and skip.
            if (baseline != null) {
                val result = SizeCheckEvaluator.evaluate(
                    localSize = artifactSize,
                    baselineSize = baseline.artifactSize,
                    thresholds = sizeCheckThresholds,
                )
                val message = SizeCheckEvaluator.formatMessage(
                    localSize = artifactSize,
                    baselineSize = baseline.artifactSize,
                    baselineVersion = baseline.version,
                    baselineBuild = baseline.build,
                    result = result,
                )
                when (result.outcome) {
                    SizeCheckEvaluator.Outcome.PASS -> {
                        if (isDebug) logger.warn(message)
                    }
                    SizeCheckEvaluator.Outcome.WARN -> logger.warn(message)
                    SizeCheckEvaluator.Outcome.FAIL -> throw GradleException(message)
                }
            } else if (sizeCheckEnabled.getOrElse(false) && sizeCheckThresholds.anyActive) {
                logger.info("Bugsee: size-check skipped — no baseline available")
            }

            if (uploadFailed) {
                UploadFailure.failIfRequested(failOnUploadError.getOrElse(false), "the ${format.get()} build upload for variant ${variantName.get()}")
            }
        } finally {
            // Only the native fallback materializes the ZIP; the CLI path never
            // touches `uploadZip.value`, so there's nothing to delete then.
            if (uploadZip.isInitialized()) uploadZip.value.delete()
            // Cross-producer handshake — write the build-actions
            // manifest declaring which actions this plugin handled
            // for this variant. Read by the Bugsee fastlane plugin
            // (and any other producer) so they can skip per-action
            // work that's already been done. Writes inside `finally`
            // so a failed upload still leaves a manifest declaring
            // intent — the plugin tried, retrying from fastlane
            // would just re-attempt the same wire payload the
            // server already saw.
            try {
                val outFile = buildActionsManifestFile.orNull?.asFile
                if (outFile != null) {
                    val resolvedBuildId = try {
                        resolvedBuildIdFile.orNull?.asFile?.takeIf { it.isFile }
                            ?.readText()?.trim()
                    } catch (_: Exception) {
                        null
                    }
                    writeBuildActionsManifest(
                        outFile = outFile,
                        pluginVersion = pluginVersion.orNull,
                        buildId = resolvedBuildId,
                        producedAtMs = System.currentTimeMillis(),
                        versionName = versionName,
                        versionCode = versionCode,
                        dsymUpload = false,
                        mappingUpload = mappingFile.orNull?.asFile?.isFile == true,
                        depsCollection = wantsDependenciesUpload,
                        timings = timingsEnabled.getOrElse(true),
                        sizeAnalysis = wantsArtifactUpload,
                    )
                }
            } catch (e: Exception) {
                if (isDebug) logger.warn(
                    "Bugsee: failed to write build-actions manifest: ${e.message}"
                )
            }
        }
    }


    /**
     * Collapse the configured threshold properties into the evaluator's
     * shape, dropping any value that is unset, non-finite, or `<= 0`.
     * The "0 == disabled" rule lives here so every code path downstream
     * sees a uniform `null` for "not active".
     *
     * Non-finite (`NaN` / `±Infinity`) values are dropped explicitly:
     * `NaN > 0.0` is already `false` so it would land as `null` either
     * way, but `Double.POSITIVE_INFINITY > 0.0` is `true` and would
     * survive — producing a gate that can never trigger. Treat both as
     * "disabled" so a misconfigured DSL value behaves the same as an
     * unset one.
     */
    private fun resolveSizeCheckThresholds(): SizeCheckEvaluator.Thresholds =
        SizeCheckEvaluator.Thresholds(
            warningPercent = sizeCheckWarningPercent.orNull?.takeIf { it.isFinite() && it > 0.0 },
            failPercent    = sizeCheckFailPercent.orNull?.takeIf { it.isFinite() && it > 0.0 },
            warningBytes   = sizeCheckWarningBytes.orNull?.takeIf { it > 0L },
            failBytes      = sizeCheckFailBytes.orNull?.takeIf { it > 0L },
        )

    /**
     * Assembles the `build_metadata` sub-object sent alongside the
     * existing upload metadata: machine/CI-runner label, plugin and
     * Gradle versions, and the per-category rollup of Gradle task
     * timings.
     *
     * Returns `null` when nothing useful was captured — the caller
     * then omits the field entirely so the server-side sanitizer
     * sees a clean absence rather than an empty object.
     */
    private fun resolveBuildMetadataJson(timingsSnapshot: List<TaskTiming>?): JSONObject? {
        val obj = JSONObject()

        BuildMachineResolver.resolve()?.takeIf { it.isNotBlank() }?.let {
            obj.put("machine", it)
        }

        obj.put("plugin_version", BugseePluginImpl.PLUGIN_VERSION)
        // Renamed from the earlier `gradle_version` as part of cross-
        // platform schema harmonisation — the same slot carries the
        // Xcode version on iOS builds.
        obj.put("build_system_version", GradleVersion.current().version)
        buildSdkVersion.orNull?.takeIf { it.isNotBlank() }?.let {
            obj.put("build_sdk_version", it)
        }

        // Timing service is wired from the plugin's `apply()` so it's
        // always present in normal operation. Guard defensively so a
        // Gradle edge case that skips the listener registration (very
        // short builds, replay-from-cache) doesn't throw here. Also
        // honour `buildInfo.timings.enabled = false` — when timings
        // are opted out, the inline summary is omitted too so the
        // wire shape matches the "no timings" contract end-to-end
        // (no `build_metadata.timings`, no `request_timings_upload`).
        if (timingsEnabled.getOrElse(true) && timingsSnapshot != null) {
            val rollup = buildTimings(timingsSnapshot)
            if (hasUsefulTimings(rollup)) {
                obj.put("timings", rollup.toJson())
            }
        }

        return if (obj.length() == 0) null else obj
    }

    /**
     * Tightened inclusion gate for the inline `build_metadata.timings`
     * summary. The raw `toJson().length() > 0` check used to suffice,
     * but a cache-replay edge case can produce a rollup where ALL of
     * `total_ms`, the per-category sums, and every `top_tasks[].duration_ms`
     * are zero — yet `topTasks` is non-empty (one entry with `duration_ms = 0`).
     * `toJson()` then emits a non-empty `top_tasks` array, the viewer
     * sees `hasTimings = true`, and renders an empty Gantt panel. Demand
     * at least one signal of real work.
     */
    private fun hasUsefulTimings(rollup: BuildTimings): Boolean {
        if (rollup.totalMs > 0L) return true
        if (rollup.managedCodeMs > 0L) return true
        if (rollup.nativeMs > 0L) return true
        if (rollup.resourcesMs > 0L) return true
        if (rollup.packagingMs > 0L) return true
        if (rollup.otherMs > 0L) return true
        return rollup.topTasks.any { it.durationMs > 0L }
    }

    /**
     * Carrier for the two outputs of dependency collection: the inline
     * scalar summary (embedded in the metadata POST) and the gzipped
     * full per-entry blob (PUT to the dependencies presigned URL).
     */
    private data class DepsPayload(val summaryJson: JSONObject, val gzFile: File, val jsonFile: File)

    /**
     * Carrier for the build-timings detail blob — the full per-task
     * timeline used by the viewer's Gantt-chart renderer. The inline
     * summary (totals + per-category cumulative + top-10 tasks) is
     * already written under `build_metadata.timings` and travels in
     * the metadata POST; the gz file here is PUT to the presigned URL
     * the server returns when `request_timings_upload: true`.
     */
    private data class TimingsPayload(val gzFile: File, val jsonFile: File)

    /**
     * Build the timings detail blob if the build collected any task
     * timings. Returns `null` when the timing service captured zero
     * tasks (very short builds, replay-from-cache, edge cases the
     * Gradle listener didn't fire on) — the caller then omits the
     * `request_timings_upload` flag entirely.
     */
    private fun resolveTimingsPayload(timingsSnapshot: List<TaskTiming>?): TimingsPayload? {
        if (timingsSnapshot == null || timingsSnapshot.isEmpty()) return null
        val gz = File(temporaryDir, "bugsee-timings.json.gz")
        TimingsPayloadSerializer.writeGz(timingsSnapshot, gz)
        // Raw (uncompressed) sibling for the build-info bundle path — the
        // CLI packs this into the zstd bundle; the gz above is the legacy
        // per-blob fallback. Both describe the same timeline.
        val raw = File(temporaryDir, "bugsee-timings.json")
        TimingsPayloadSerializer.writeJson(timingsSnapshot, raw)
        return TimingsPayload(gzFile = gz, jsonFile = raw)
    }

    /**
     * Runs the [DependencyCollector] against the wired runtime
     * resolution result + declared-scope map, serialises both outputs.
     * Returns `null` when collection is enabled but no useful data
     * could be gathered (e.g. the variant has no resolution result —
     * exotic projects or unit-test scaffolding).
     */
    private fun resolveDependenciesPayload(): DepsPayload? {
        val root = runtimeRootComponent.orNull ?: return null
        val maxCount = dependenciesMaxCount.getOrElse(5_000)
        val includeReason = dependenciesIncludeReason.getOrElse(false)
        val declared = declaredScopes.getOrElse(emptyMap())
        val fileDeps = fileDependencies.getOrElse(emptyList()).map { encoded ->
            // Encoded as "scope|displayName"; an empty scope segment
            // is permitted and decodes back to `null`.
            val idx = encoded.indexOf('|')
            val scope = if (idx >= 0) encoded.substring(0, idx).ifEmpty { null } else null
            val name = if (idx >= 0) encoded.substring(idx + 1) else encoded
            DependencyCollector.FileDep(displayName = name, scope = scope)
        }

        // Scope mode. Unknown / unset values fall back to `"runtime"`
        // (default). `"compile_runtime"` is reserved — it requires a
        // second resolved configuration (compileClasspath) wired in
        // at registration. Until that lands, log a one-line warning
        // so the user knows their DSL knob is being ignored.
        val scopeMode = dependenciesScope.getOrElse("runtime").lowercase()
        val directOnly: Boolean = when (scopeMode) {
            "runtime_direct_only" -> true
            "runtime", "" -> false
            "compile_runtime" -> {
                logger.warn(
                    "Bugsee: bugsee.buildInfo.dependencies.scope = " +
                    "\"compile_runtime\" is not yet implemented — " +
                    "falling back to runtime classpath."
                )
                false
            }
            else -> {
                logger.warn(
                    "Bugsee: bugsee.buildInfo.dependencies.scope = " +
                    "\"$scopeMode\" is not a recognised value — " +
                    "falling back to runtime classpath. " +
                    "Supported: \"runtime\", \"runtime_direct_only\", \"compile_runtime\"."
                )
                false
            }
        }

        val collector = DependencyCollector(
            maxCount = maxCount,
            includeSelectedReason = includeReason,
            directOnly = directOnly
        )
        val result = collector.collect(root, declared, fileDeps)
        if (result.entries.isEmpty()) {
            // Nothing to ship — empty dep set is uncommon (the bugsee
            // SDK itself is a dep) but legitimate for sample / fixture
            // projects. Skip the second PUT rather than uploading a
            // 1-element JSON object the viewer would have to special-
            // case.
            return null
        }

        val summaryJson = DependencyPayloadSerializer.summaryJson(result.summary)
        val gz = File(temporaryDir, "bugsee-dependencies.json.gz")
        DependencyPayloadSerializer.writeEntriesGz(result.entries, result.summary, gz)
        // Raw (uncompressed) sibling for the build-info bundle path — the
        // CLI packs this into the zstd bundle; the gz above is the legacy
        // per-blob fallback. Both carry the same entry list.
        val raw = File(temporaryDir, "bugsee-dependencies.json")
        DependencyPayloadSerializer.writeEntries(result.entries, result.summary, raw)
        return DepsPayload(summaryJson = summaryJson, gzFile = gz, jsonFile = raw)
    }

    private fun resolveArtifactFile(): File? {
        // AAB: direct file reference
        bundleFile.orNull?.asFile?.let { return it }

        // APK: find the first .apk in the output directory
        val dir = apkDirectory.orNull?.asFile ?: return null
        return dir.walkTopDown().firstOrNull { it.extension == "apk" }
    }

    private fun createUploadZip(
        bundle: File,
        mapping: File?,
        buildUUID: String,
        resolveCli: () -> File?,
        legacyGzip: Boolean,
        isDebug: Boolean,
    ): File {
        val zipTemp = File.createTempFile("bugsee-build-$buildUUID", ".zip")
        zipTemp.deleteOnExit()

        // Prefer the CLI packer: it zstd-compresses the mapping (~zstd-19)
        // instead of the native java.util.zip DEFLATE-1, shrinking the
        // embedded mapping substantially, and keeps compression in the one
        // component that owns it (no zstd-jni / commons-compress on the plugin
        // classpath). The worker reads the resulting method-93 `mapping.txt`
        // entry transparently via its zstd zipfile shim — no worker change.
        //
        // Only worth a subprocess when there's a mapping to compress: with no
        // mapping the ZIP is just the STORED artefact, for which the CLI and
        // native packers emit identical bytes. Gated on the pinned CLI
        // supporting `pack` (see cliSupportsPack). DEFAULT_VERSION (0.7.12) is
        // >= PACK_MIN_VERSION, so this path is ACTIVE by default; the gate
        // exists so the path CAN be made inert by pinning an older cliVersion.
        // The BUGSEE_LEGACY_BUILDINFO_GZIP escape hatch forces native too.
        // ANY CLI failure falls through to the
        // native packer, which always produces a valid (if larger) ZIP —
        // writeNormalizedUploadZip truncates zipTemp, discarding a partial CLI
        // write — so a CLI hiccup never breaks the build. A cancelled build (interrupt)
        // is the exception: it is rethrown, never a fallback.
        // A failed or cancelled pack abandons the partial zip: the lazy never completes, so the
        // task's `finally` cannot delete it.
        try {
            if (mapping != null && !legacyGzip && cliSupportsPack()) {
                val cli = resolveCli()
                if (cli != null && CliUploader.packUploadZip(
                        execOps = execOps,
                        cliBinary = cli,
                        artifactFile = bundle,
                        mappingFile = mapping,
                        outZip = zipTemp,
                        logger = logger,
                        debug = isDebug,
                    )
                ) {
                    return zipTemp
                }
                // A cancelled pack must not fall through to the native packer.
                HttpRetry.throwIfInterrupted()
            }
            writeNormalizedUploadZip(bundle, mapping, zipTemp)
            // The native write does not stop on an interrupt: don't hand a cancelled build to the uploader.
            HttpRetry.throwIfInterrupted()
            return zipTemp
        } catch (e: Throwable) {
            zipTemp.delete()
            throw e
        }
    }

    /**
     * Whether the pinned CLI is known to ship the `pack` subcommand. An
     * explicit [cliPath] bypasses the version check — we trust a user-provided
     * binary and fall back at run time if it turns out too old. Otherwise the
     * auto-downloaded [cliVersion] (or [CliBinaryResolver.DEFAULT_VERSION])
     * must be >= [CliBinaryResolver.PACK_MIN_VERSION].
     */
    private fun cliSupportsPack(): Boolean {
        if (!cliPath.orNull.isNullOrBlank()) return true
        val version = cliVersion.orNull?.takeIf { it.isNotBlank() }
            ?: CliBinaryResolver.DEFAULT_VERSION
        return CliBinaryResolver.versionAtLeast(version, CliBinaryResolver.PACK_MIN_VERSION)
    }

    /**
     * Whether the pinned CLI ships `upload build` (the converged build upload).
     * Same gate shape as [cliSupportsPack]: an explicit [cliPath] is trusted
     * (fall back at run time if too old); otherwise the auto-downloaded
     * [cliVersion] (or [CliBinaryResolver.DEFAULT_VERSION]) must be
     * >= [CliBinaryResolver.UPLOAD_BUILD_MIN_VERSION]. At the current
     * DEFAULT_VERSION (0.7.12) this returns true by default — the full-CLI
     * upload path is active; pinning an older `cliVersion` makes it inert.
     */
    private fun cliSupportsUploadBuild(): Boolean {
        if (!cliPath.orNull.isNullOrBlank()) return true
        val version = cliVersion.orNull?.takeIf { it.isNotBlank() }
            ?: CliBinaryResolver.DEFAULT_VERSION
        return CliBinaryResolver.versionAtLeast(version, CliBinaryResolver.UPLOAD_BUILD_MIN_VERSION)
    }

    /** The BUILD_UUID registration uploads under (the resolve task's output). */
    internal fun readResolvedBuildUuid(): String = resolvedBuildIdFile.get().asFile.readText().trim()

    /**
     * Baseline lookup for the size check. The build uuid is read from the same source registration
     * uses, so the `exclude_uuid` sent here cannot drift from the uuid about to be registered.
     * [fetch] is a seam so tests can observe the request.
     */
    internal fun fetchSizeCheckBaseline(
        endpoint: String,
        appToken: String,
        packageId: String,
        format: String,
        buildConfiguration: String?,
        logger: org.gradle.api.logging.Logger,
        debug: Boolean,
        fetch: (BaselineRequest) -> BaselineClient.Baseline? = { r ->
            BaselineClient.fetchBaseline(
                endpoint = r.endpoint,
                appToken = r.appToken,
                packageId = r.packageId,
                format = r.format,
                buildConfiguration = r.buildConfiguration,
                excludeUuid = r.excludeUuid,
                logger = r.logger,
                debug = r.debug,
            )
        },
    ): BaselineClient.Baseline? = fetch(
        BaselineRequest(endpoint, appToken, packageId, format, buildConfiguration, readResolvedBuildUuid(), logger, debug)
    )

    companion object {
        internal data class BaselineRequest(
            val endpoint: String,
            val appToken: String,
            val packageId: String,
            val format: String,
            val buildConfiguration: String?,
            val excludeUuid: String,
            val logger: org.gradle.api.logging.Logger,
            val debug: Boolean,
        )

        /**
         * Write the cross-producer build-actions handshake manifest.
         *
         * Cross-repo contract:
         *
         *   - `schema_version` MUST be `1` to match the fastlane
         *     reader's `Fastlane::Bugsee::Handshake` (file
         *     `fastlane-plugin-bugsee/lib/fastlane/plugin/bugsee/
         *     helper/bugsee_handshake.rb`). The reader rejects any
         *     other schema_version as forward-incompatible.
         *   - `producer` is the literal
         *     `"bugsee-android-gradle-plugin"` — fastlane logs this
         *     verbatim so a customer can attribute skip decisions
         *     back to a specific producer.
         *   - The `actions` block declares the DSL state of each
         *     feature flag for THIS variant. A `true` value means
         *     the plugin was configured to handle this action
         *     (whether it ultimately succeeded or failed). The
         *     fastlane reader treats `true` as "skip this work"
         *     and `false` / absent as "do it yourself".
         *
         * Best-effort: caller catches exceptions. Failing to write
         * the local manifest file is at worst a noisy lane log
         * (fastlane runs the work itself), not a broken build.
         *
         * Visible for testing — pure inputs, no Task dependencies.
         */
        @JvmStatic
        internal fun writeBuildActionsManifest(
            outFile: File,
            pluginVersion: String?,
            buildId: String?,
            producedAtMs: Long,
            versionName: String?,
            versionCode: String?,
            dsymUpload: Boolean,
            mappingUpload: Boolean,
            depsCollection: Boolean,
            timings: Boolean,
            sizeAnalysis: Boolean,
        ) {
            outFile.parentFile?.mkdirs()
            val manifest = JSONObject().apply {
                put("schema_version", 1)
                put("producer", "bugsee-android-gradle-plugin")
                pluginVersion?.let { put("producer_version", it) }
                buildId?.let { put("build_id", it) }
                put("produced_at_ms", producedAtMs)
                versionName?.let { put("version_name", it) }
                versionCode?.let { put("version_code", it) }
                put("actions", JSONObject().apply {
                    put("dsym_upload",     dsymUpload)
                    put("mapping_upload",  mappingUpload)
                    put("deps_collection", depsCollection)
                    put("timings",         timings)
                    put("size_analysis",   sizeAnalysis)
                })
            }
            outFile.writeText(manifest.toString())
        }

        // MS-DOS date/time cannot represent anything before 1980-01-01,
        // so any normalised mtime we pick must be on or after that.
        internal val DOS_EPOCH_LOCAL: LocalDateTime =
            LocalDateTime.of(1980, 1, 1, 0, 0, 0)

        /**
         * Write the deterministic wrapper zip. Separated from the
         * Gradle-task method for testability — the task scaffolding
         * doesn't bring value to the determinism check.
         *
         * Properties we rely on:
         *   - Entries sorted lexicographically → byte output independent
         *     of filesystem enumeration order.
         *   - Fixed mtime via setTimeLocal (not setTime) → independent of
         *     build host time zone.
         *   - STORE for the bundle (already-compressed), DEFLATE for text.
         */
        internal fun writeNormalizedUploadZip(bundle: File, mapping: File?, out: File) {
            data class Member(val name: String, val source: File, val method: Int)
            val members = buildList {
                add(Member(bundle.name, bundle, ZipEntry.STORED))
                if (mapping != null) {
                    add(Member("mapping.txt", mapping, ZipEntry.DEFLATED))
                }
            }.sortedBy { it.name }

            ZipOutputStream(FileOutputStream(out)).use { zos ->
                zos.setLevel(Deflater.BEST_SPEED)
                for (m in members) {
                    val entry = ZipEntry(m.name).apply {
                        setTimeLocal(DOS_EPOCH_LOCAL)
                        method = m.method
                        if (method == ZipEntry.STORED) {
                            val bytes = m.source.length()
                            size = bytes
                            compressedSize = bytes
                            crc = computeCrc32(m.source)
                        }
                    }
                    zos.putNextEntry(entry)
                    FileInputStream(m.source).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }

        private fun computeCrc32(file: File): Long {
            val crc = java.util.zip.CRC32()
            FileInputStream(file).use { fis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = fis.read(buf)
                    if (n < 0) break
                    crc.update(buf, 0, n)
                }
            }
            return crc.value
        }
    }
}
