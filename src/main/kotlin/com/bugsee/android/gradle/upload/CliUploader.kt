package com.bugsee.android.gradle.upload

import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Result of one `bugsee-cli debug-files upload` attempt.
 *
 * `shouldFallback` reflects the CLI's documented exit-code contract:
 *   - exit 0 → success, no fallback.
 *   - exit 1 (Unexpected) or exit 2 (Usage) → structural CLI failure;
 *     the Kotlin uploader is given a chance to take over.
 *   - negative, 126, 127 or >= 128 → the binary did not run (not executable,
 *     not found, loader failure, killed by a signal); fall back as well.
 *   - any other non-zero exit (10–19 input, 20–29 config, 30–39 upload, 40–125) →
 *     substantive failure; the Kotlin uploader would hit the same error,
 *     so we do NOT retry and the caller surfaces the failure as-is.
 *
 * See `~/Projects/Bugsee/bugsee-cli/src/exit_code.rs` for the source of
 * truth contract.
 */
internal data class CliUploadResult(
    val success: Boolean,
    val exitCode: Int,
    val shouldFallback: Boolean,
    /**
     * Stable short token describing why a fallback was triggered. Stamped into
     * the Kotlin uploader's `X-Bugsee-Uploader` request header
     * (`kotlin-fallback-cli-<reason>`) so backend can bucket the cause without
     * touching customer code.
     */
    val fallbackReason: String?,
) {
    /**
     * Fallback gate for the build-registration path (`upload build`). Symbol
     * uploads are idempotent by contract (duplicate 16004 is success). A repeated
     * registration is believed safe too (the appserver replaces a build with the
     * same uuid, as `HttpRetry` relies on; confirmed by code reading during #118,
     * not verified end to end), so this gate stays conservative: a signal
     * exit (> 128) or a Windows crash/kill status (< -1, other than loader failures
     * such as 0xC0000135) — where the CLI DID run and may have already registered
     * the build before dying — does not trigger a retry. Only 1, 2, 126, 127, 128,
     * loader failures and the plugin-synthesized -1 keep the fallback.
     */
    val shouldFallbackForBuildRegistration: Boolean
        get() = shouldFallback && !CliUploader.ranAndDied(exitCode)
}

/**
 * Drives `bugsee-cli debug-files upload` invocations for the symbol types
 * the plugin currently uploads. Two entry points, one per type:
 *
 *   - [uploadMapping] — ProGuard/R8 `mapping.txt` (+ optional launcher icon).
 *   - [uploadElf] — Pre-packaged NDK `native-debug-symbols.zip`. The CLI does
 *     a pass-through (no Zstd re-pack) in Phase 1; the Gradle plugin is
 *     responsible for zipping the `build/intermediates/native_debug_metadata/`
 *     directory case before calling here.
 *
 * Owned entirely by the Gradle task action — no shared state, no resident
 * service. Uses [ExecOperations] (injected into the task) instead of
 * `project.exec` so the call stays configuration-cache safe.
 */
internal object CliUploader {

    /** Per the CLI's documented exit-code contract: 1 = Unexpected. */
    private const val EXIT_UNEXPECTED = 1

    /** Per the CLI's documented exit-code contract: 2 = Usage (argv error). */
    private const val EXIT_USAGE = 2

    /** POSIX shell convention: 126 = found but not executable, 127 = not found. */
    private const val EXIT_NOT_EXECUTABLE = 126
    private const val EXIT_NOT_FOUND = 127

    /**
     * Windows NT statuses meaning the image never started (so nothing could have been
     * registered): 0xC0000135 DLL_NOT_FOUND, 0xC000007B INVALID_IMAGE_FORMAT,
     * 0xC0000139 ENTRYPOINT_NOT_FOUND, 0xC0000142 DLL_INIT_FAILED.
     */
    private val WINDOWS_LOADER_FAILURES: Set<Int> =
        setOf(0xC0000135L, 0xC000007BL, 0xC0000139L, 0xC0000142L).map { it.toInt() }.toSet()

    /** POSIX: 128 + signal number when the process is killed by a signal. */
    private const val EXIT_SIGNAL_BASE = 128

    /** The environment variable bugsee-cli reads the app token from (`--app-token` is its flag form). */
    internal const val APP_TOKEN_ENV = "BUGSEE_APP_TOKEN"

    @Suppress("LongParameterList")
    fun uploadMapping(
        execOps: ExecOperations,
        cliBinary: File,
        mappingFile: File,
        iconFile: File?,
        appToken: String,
        endpoint: String,
        version: String,
        build: String,
        uuid: String,
        logger: Logger,
        debug: Boolean,
    ): CliUploadResult = verifyAndExec(
        execOps = execOps,
        cliBinary = cliBinary,
        argv = buildMappingArgv(
            endpoint = endpoint,
            version = version,
            build = build,
            uuid = uuid,
            mappingFile = mappingFile,
            iconFile = iconFile,
        ),
        appToken = appToken,
        logger = logger,
        debug = debug,
    )

    @Suppress("LongParameterList")
    fun uploadElf(
        execOps: ExecOperations,
        cliBinary: File,
        symbolsZip: File,
        appToken: String,
        endpoint: String,
        version: String,
        build: String,
        uuid: String,
        logger: Logger,
        debug: Boolean,
        force: Boolean = false,
    ): CliUploadResult = verifyAndExec(
        execOps = execOps,
        cliBinary = cliBinary,
        argv = buildElfArgv(
            endpoint = endpoint,
            version = version,
            build = build,
            uuid = uuid,
            symbolsZip = symbolsZip,
            force = force,
        ),
        appToken = appToken,
        logger = logger,
        debug = debug,
    )

    /**
     * Drives `bugsee-cli upload build-info` in PRE-SIGNED mode: the
     * Gradle plugin already registered the build via its own
     * `/v2/apps/<token>/builds` POST and received the
     * `build_info_upload_endpoint` presigned URL in that response, so the
     * CLI skips registration and PUTs the zstd bundle directly to
     * [uploadUrl]. The CLI packs [depsJsonFile] / [timingsJsonFile] (RAW
     * JSON — NOT the gzipped legacy blobs) into the bundle as
     * `dependencies.json` / `timings.json`.
     *
     * At least one of [depsJsonFile] / [timingsJsonFile] must be non-null
     * (the CLI rejects an empty bundle with a config error). Returns the
     * same [CliUploadResult] contract as the symbol uploads — a
     * structural failure (exit 1/2, exit < 0 / 126 / 127 / >= 128,
     * binary missing) signals the caller to
     * fall back to the legacy per-blob gzip PUTs.
     *
     * Requires `bugsee-cli` >= 0.2.0 (the version that introduced the
     * `upload build-info` subcommand). The caller pins the downloaded CLI
     * version via [CliBinaryResolver]; an older binary on PATH yields a
     * Usage error (exit 2) → structural fallback.
     */
    @Suppress("LongParameterList")
    fun uploadBuildInfo(
        execOps: ExecOperations,
        cliBinary: File,
        uploadUrl: String,
        depsJsonFile: File?,
        timingsJsonFile: File?,
        logger: Logger,
        debug: Boolean,
    ): CliUploadResult = verifyAndExec(
        execOps = execOps,
        cliBinary = cliBinary,
        argv = buildBuildInfoArgv(
            uploadUrl = uploadUrl,
            depsJsonFile = depsJsonFile,
            timingsJsonFile = timingsJsonFile,
        ),
        // Pre-signed mode: the URL authorises the PUT, so there is no app token to hand over.
        appToken = null,
        logger = logger,
        debug = debug,
    )

    /**
     * Drives `bugsee-cli upload build` — the converged build upload: the CLI
     * registers the build (`POST /v2/apps/<token>/builds`), packs the artefact
     * (+ optional zstd mapping) and uploads it (single-PUT, or chunked when
     * [chunked]), and ships the build-info bundle from the same registration
     * when [depsJsonFile]/[timingsJsonFile] are present and the org flag signs
     * the endpoint. The plugin owns *what* (the metadata body + which files);
     * the CLI owns *how* (packing, registration, presigned PUTs, chunking,
     * retries, telemetry).
     *
     * Returns the [CliUploadResult] contract. Callers must gate the native
     * Bundle/ChunkedBundleUploader fallback on
     * [CliUploadResult.shouldFallbackForBuildRegistration], NOT on `shouldFallback`:
     * only exit 1/2, 126, 127, 128, Windows loader failures and the plugin-synthesized
     * -1 (binary missing / exec failed) keep the fallback, because the CLI provably
     * did not register anything. A signal exit (> 128) or Windows crash/kill status
     * (< -1, non-loader) skips it, since the build may already be registered. A
     * substantive failure (bad token / server / transport) propagates without
     * fallback since the native path would hit the same error.
     *
     * Requires `bugsee-cli` >= the version that introduced `upload build`
     * (gated by the caller via [CliBinaryResolver]); an older binary yields a
     * Usage error (exit 2) → structural fallback.
     */
    @Suppress("LongParameterList")
    fun uploadBuild(
        execOps: ExecOperations,
        cliBinary: File,
        endpoint: String,
        appToken: String,
        payloadJsonFile: File,
        artifactFile: File,
        mappingFile: File?,
        depsJsonFile: File?,
        timingsJsonFile: File?,
        chunked: Boolean,
        logger: Logger,
        debug: Boolean,
    ): CliUploadResult = verifyAndExec(
        execOps = execOps,
        cliBinary = cliBinary,
        argv = buildBuildArgv(
            endpoint = endpoint,
            payloadJsonFile = payloadJsonFile,
            artifactFile = artifactFile,
            mappingFile = mappingFile,
            depsJsonFile = depsJsonFile,
            timingsJsonFile = timingsJsonFile,
            chunked = chunked,
        ),
        appToken = appToken,
        logger = logger,
        debug = debug,
    )

    /**
     * Drives `bugsee-cli pack` to build the normalized upload ZIP — the
     * artefact STORED verbatim plus an optional `mapping.txt` compressed with
     * zstd (method 93) — writing it to [outZip]. Local-only: no network.
     *
     * Returns `true` iff the CLI exited 0 AND [outZip] was produced. ANY
     * failure (binary missing / not executable, exec error, or any non-zero
     * exit) returns `false` so the caller falls back to the plugin's native
     * DEFLATE packer. Unlike the upload paths there is no structural-vs-
     * substantive distinction here: the native packer always produces a valid
     * (if larger) ZIP, so a CLI hiccup must never break the build. An older
     * binary without the `pack` subcommand yields a Usage error (exit 2) →
     * `false` → native fallback, so this is safe before the pinned CLI version
     * is bumped.
     */
    @Suppress("LongParameterList")
    fun packUploadZip(
        execOps: ExecOperations,
        cliBinary: File,
        artifactFile: File,
        mappingFile: File?,
        outZip: File,
        logger: Logger,
        debug: Boolean,
    ): Boolean {
        if (!cliBinary.isFile || !cliBinary.canExecute()) {
            logger.warn(
                "Bugsee: bugsee-cli unavailable for packing " +
                    "(${cliBinary.absolutePath}); using the native packer.",
            )
            return false
        }

        val argv = buildPackArgv(artifactFile, mappingFile, outZip)
        if (debug) {
            logger.warn("Bugsee: invoking bugsee-cli with args: ${redactForLog(argv)}")
        }

        val stderr = ByteArrayOutputStream()
        val stdout = ByteArrayOutputStream()
        val exitCode = try {
            execOps.exec { spec ->
                spec.executable = cliBinary.absolutePath
                spec.args = argv
                spec.environment(proxyEnvForCli())
                spec.standardOutput = stdout
                spec.errorOutput = stderr
                spec.isIgnoreExitValue = true
            }.exitValue
        } catch (e: Exception) {
            // A cancelled build is rethrown by the caller; don't announce a fallback that will not happen.
            if (!Thread.currentThread().isInterrupted) {
                logger.warn(
                    "Bugsee: failed to execute bugsee-cli pack: ${BundleUploader.scrubForLog(e.message ?: "")}; " +
                        "using the native packer.",
                )
            }
            return false
        }

        forwardCliOutput(logger, stdout, stderr, exitCode, appToken = null)

        // Require a non-empty output, not just presence: an exit-0 that left a
        // 0-byte / truncated ZIP (a future CLI bug, or a reaped-but-killed
        // process reporting 0) must fall back rather than upload garbage.
        if (exitCode == 0 && outZip.isFile && outZip.length() > 0L) {
            return true
        }
        // A cancel that killed the CLI can surface as an exit code; the caller rethrows it, so no fallback is announced.
        if (!Thread.currentThread().isInterrupted) {
            logger.warn(
                "Bugsee: bugsee-cli pack exited $exitCode (or produced no/empty output); " +
                    "using the native packer.",
            )
        }
        return false
    }

    // Line-level secrets scrubForLog does not know: S3 error fields printed as `Name: value` / `Name=value`
    // (a raw 403 body echoes StringToSign / SignatureProvided / AWSAccessKeyId), JSON string values under
    // credential-looking keys (the CLI embeds response bodies verbatim), and bare query pairs whose `?` was
    // cut off (e.g. a wrapped or truncated URL).
    private val CLI_SECRET_FIELD = Regex(
        "\\b(StringToSign|SignatureProvided|AWSAccessKeyId|CanonicalRequest|SecretAccessKey|SessionToken)\\b[ \\t]*[:=][^\\r\\n]*",
        RegexOption.IGNORE_CASE,
    )
    // `\\{0,3}"`: the quotes of a body logged through one or two layers of string escaping (`\"`, `\\\"`). The key
    // may hold JSON escapes, also escaped again inside an escaped body: `\uXXXX` (`"app\u005ftoken"`) and the
    // single-char ones (`"token\\name"`), but not an escaped backslash
    // that ends at a quote: `\\\"` closes the key of a twice-escaped body. It is judged on its
    // decoded text by [isSensitiveJsonKey], see [scrubJsonStringPairs]. Group 1 is the key, group 2 the value.
    private const val JSON_KEY_ESCAPE = "\\\\{1,4}(?:u[0-9A-Fa-f]{4}|[/bfnrt]|\\\\(?!\\\\{0,3}\"))"
    private const val JSON_KEY_CHARS = "(?:[^\"\\\\\\r\\n]|$JSON_KEY_ESCAPE)"
    private val CLI_SECRET_JSON_PAIR = Regex(
        "\\\\{0,3}\"($JSON_KEY_CHARS++)\\\\{0,3}\"\\s*+:\\s*+" +
            "(\\\\{0,3}\"[^\"\\\\\\r\\n]*+(?:\\\\.[^\"\\\\\\r\\n]*+)*+\"?)",
    )
    private val JSON_UNICODE_ESCAPE = Regex("\\\\{1,4}u([0-9A-Fa-f]{4})")
    // tracing-subscriber may colour its output even on a pipe; escapes split `key=value` pairs.
    private val ANSI_ESCAPE = Regex("\\u001B\\[[0-9;:?]*[A-Za-z]")
    // `key=value` / `key = value` (bare, double- or single-quoted, escaped quotes included) and Debug-style
    // `key: "value"` (colon form only before a quote here; unquoted colon values are [CLI_UNQUOTED_COLON_PAIR]).
    // The quoted alternatives are unrolled (no repeated alternation group) so long escape runs cannot overflow the stack.
    private const val DQ_VALUE = "\\\\?\"[^\"\\\\\\r\\n]*+(?:\\\\.[^\"\\\\\\r\\n]*+)*+\"?"
    // A double-quoted value whose quote may carry 0-3 escape layers (`"v"`, `\"v\"`, `\\\"v\\\"`), as in an escaped
    // JSON body; only for the multi-line pass, whose key already accepts those layers.
    private const val ESCAPED_DQ_VALUE = "\\\\{0,3}\"[^\"\\\\\\r\\n]*+(?:\\\\.[^\"\\\\\\r\\n]*+)*+\"?"
    private const val SQ_VALUE = "\\\\?'[^'\\\\\\r\\n]*+(?:\\\\.[^'\\\\\\r\\n]*+)*+'?"
    // Debug output of Option<String> / newtype fields: `name: Some("v")`, `name=Secret("v")`.
    private const val DEBUG_WRAPPER = "(?:[A-Za-z_][A-Za-z0-9_]{0,32}\\()?"
    // The key is matched as one possessive word run (no backtracking, so no super-linear blow-up on long
    // runs) and judged sensitive in code by [isSensitiveKey]; see [scrubKeyValuePairs].
    private val CLI_KEY_VALUE_PAIR =
        Regex(
            "(?<![A-Za-z0-9_-])([A-Za-z0-9_-]++)" +
                // `==` is a comparison (`token == expected`), not an assignment.
                "(?:[ \\t]*+=(?!=)[ \\t]*+$DEBUG_WRAPPER(?:$DQ_VALUE|$SQ_VALUE|[^\\s&\"'<>]+)|" +
                "[ \\t]*+:[ \\t]*+$DEBUG_WRAPPER(?:$DQ_VALUE|$SQ_VALUE))",
        )
    private val SENSITIVE_KEY = Regex(BundleUploader.SENSITIVE_KEY_PATTERN, RegexOption.IGNORE_CASE)

    // Unquoted `key: value` (Debug of a non-string field, a config dump). The same shape is everywhere in prose and
    // in anyhow-style error chains (`error: invalid app token: ApplicationNotFoundError`), so:
    //  - the key must start a field: the start of a line (or a `- ` list item) or right after `{ ( [ , ; :` (blanks
    //    allowed), never mid-prose
    //    (`app token:`), and be credential-named by the narrower XML-name list (no bare `key` or `policy`);
    //  - at least one blank must follow the colon (keeps `host:port`, `12:30` and `host:bucket` headers out);
    //  - the value runs to a blank, quote or comma (a generated password may hold `;()[]{}`), and is redacted when it
    //    looks like a credential (a digit, or 16+ chars) or the key names a password / secret outright, but never
    //    when it is an HTTP status, a CamelCase error name, a URL or an already-redacted / `<PLACEHOLDER>` value.
    private val CLI_UNQUOTED_COLON_PAIR =
        // The Debug wrapper is possessive: `Secret("v")` is left to the quoted pass (the value cannot start at a quote),
        // `Some(123)` yields `123)`, and a password such as `abc;def(x)` (no wrapper at its start) stays whole.
        Regex("(?m)(?:^(?:[ \\t]*+-)?|[{(\\[,;:])[ \\t]*+([A-Za-z0-9_-]++)[ \\t]*+:[ \\t]++(?:[A-Za-z_][A-Za-z0-9_]{0,32}\\()?+([^\\s\"',]++)")
    private val SECRET_NAME = Regex(BundleUploader.SECRET_NAME_PATTERN, RegexOption.IGNORE_CASE)
    private val ALWAYS_SECRET_NAME = Regex("passw|passphrase|secret", RegexOption.IGNORE_CASE)
    private const val CREDENTIAL_LIKE_LENGTH = 16
    private val NOT_A_CREDENTIAL_VALUE = Regex("[1-5]\\d\\d|[A-Z][a-z]++(?:[A-Z][a-z]*+)++|.*://.*")
    // Counters and sizes named after a credential (`token_count: 5`, `key_len: 32`) are diagnostics, not secrets.
    private val COUNTER_KEY = Regex("[_.-](?:count|len|length|size)$", RegexOption.IGNORE_CASE)
    // The rest of a password / secret field after its first blank (`password: hunter two`), up to the end of the line
    // or a `,`; a closing `}` / `)` / `]` of an inline Debug struct is left in place.
    private val FIELD_REST = Regex("[^,\\r\\n]*+")
    private val PLACEHOLDER_VALUE = Regex("<(?:redacted|[A-Za-z_][A-Za-z0-9_-]{0,63})>.*")

    // A URL-encoded URL (a redirect target, a value passed through a query encoder) hides its query string from
    // scrubForLog's `?name=value` pass: a `?` or an encoded `%3F` (also double-encoded, `%253F`) followed by a run
    // holding an encoded `=` (`%3D`, `%253D`) is that query.
    private val PERCENT_ENCODED_QUERY = Regex("(\\?|%(?:25){0,3}3[Ff])([^\\s\"'<>]*+)")
    private val PERCENT_ENCODED_EQUALS = Regex("%(?:25){0,3}3[Dd]")

    // ── Multi-line forms: these run on the whole output, before head/tail trimming, so that the tail cannot start
    // with an orphaned value whose key line fell into the dropped middle. ──

    // S3 diagnostics whose value continues on the following lines: SigV4's string-to-sign is four lines
    // (algorithm, timestamp, scope, hash), a canonical request is method, path, query, headers, a blank line,
    // signed headers and the payload hash. Group 1 is the field name.
    private val MULTILINE_SECRET_FIELD = Regex(
        "\\b(StringToSign(?:Bytes)?|CanonicalRequest(?:Bytes)?)\\b[ \\t]*[:=][^\\r\\n]*",
        RegexOption.IGNORE_CASE,
    )
    // A line that starts a new message rather than continuing a multi-line value: a `word: ` field or log label
    // (`error: `, `warning: `, `Caused by: `), a tracing level (`  WARN bugsee_cli::upload: …`), Gradle's `> Task`,
    // a timestamped line or a bracketed prefix (`[INFO]`). Canonical header lines (`host:bucket`, `x-amz-meta-empty:`,
    // no blank after the colon), SigV4's `20260101T000000Z` and pretty JSON lines (`"…`, `[`, `]`) do not match.
    // A bracketed prefix needs text after it (`[INFO] …`, `[12:00:01] …`), so a nested JSON array line (`[5],`, `[5] ,`)
    // is not one.
    private const val LOG_LINE_PREFIX =
        "(?:TRACE|DEBUG|INFO|WARN|WARNING|ERROR)\\b|> Task |\\d{4}-\\d{2}-\\d{2}[T ]|\\[[\\w .:-]{1,40}\\][ \\t]+[^\\s,\\]}]"
    private val NEW_MESSAGE_LINE = Regex("^[ \\t]*+(?:[A-Za-z][\\w.-]{0,63}(?:[ \\t]+by)?:[ \\t]|$LOG_LINE_PREFIX)")
    // Unmistakable log lines (tracing levels, `> Task`, timestamps, `[PREFIX] …`), whatever their indent: a
    // tracing-subscriber line is indented (`  WARN bugsee_cli::…`) and must still end an unclosed container.
    private val LOG_LINE = Regex("^[ \\t]*+(?:$LOG_LINE_PREFIX)")
    // A field whose value is a quoted string closed on the field line has no continuation lines.
    private val CLOSED_QUOTED_FIELD_VALUE = Regex("[:=][ \\t]*+(?:\"[^\"]*\"|'[^']*')")
    private const val MAX_STRING_TO_SIGN_CONTINUATION = 3
    private const val MAX_CANONICAL_REQUEST_CONTINUATION = 40
    private const val MAX_LINES_AFTER_CANONICAL_BLANK = 2

    // A credential-named key whose quoted value starts on a following line: pretty-printed Debug
    // (`token: Some(⏎    "v",⏎)`, `api_key:⏎    "v"`) and pretty JSON (`"token":⏎  "v"`). Single-line forms are left
    // to the later passes. Group 1 is the key (judged by [isSensitiveKey]), group 2 the value. Every run is bounded
    // or possessive, so a start position scans a bounded window.
    // A second wrapper may follow on the next line (`token: Some(⏎    Token(⏎        "v",`).
    // The lookbehind also excludes `\`: a key may hold escapes, so no attempt may start inside a run of key chars
    // (a long backslash run would otherwise be re-read from every position).
    private val MULTILINE_KEY_VALUE = Regex(
        "(?<![A-Za-z0-9_\\\\-])\\\\{0,3}\"?((?:[A-Za-z0-9_-]|$JSON_KEY_ESCAPE){1,128}+)\\\\{0,3}\"?[ \\t]*+[:=][ \\t]*+$DEBUG_WRAPPER[ \\t]*+" +
            "\\r?\\n[ \\t\\r\\n]{0,256}+$DEBUG_WRAPPER[ \\t\\r\\n]{0,256}+($ESCAPED_DQ_VALUE|$SQ_VALUE)",
    )

    // An unquoted (Debug / config) credential-named key whose value is an array, possibly wrapped: a pretty-printed
    // `Vec<String>` (`tokens: [⏎    "v",⏎]`) or key bytes (`signing_key: [12, 34]`). Group 1 is the key.
    private val UNQUOTED_KEY_BEFORE_ARRAY =
        Regex("(?m)(?:^(?:[ \\t]*+-)?|[{(\\[,;:])[ \\t]*+([A-Za-z0-9_-]{1,128}+)[ \\t]*+:[ \\t]*+$DEBUG_WRAPPER(?=\\[)")

    // A credential-named JSON key whose value is not a string: a number, or an array / object, whose own keys may be
    // benign (`"credentials": {"id": "…"}`). Group 1 is the escape prefix of the key's quotes (a body embedded in a
    // JSON or Debug string escapes them once or twice), group 2 the key. Attempts start only at a quote and scan at
    // most 128 key chars, so the search is linear.
    private val JSON_KEY_BEFORE_NON_STRING =
        Regex("(\\\\{0,3})\"($JSON_KEY_CHARS{1,128}+)\\1\"\\s{0,64}+:\\s{0,64}+(?=[\\[{0-9-])")
    private const val MAX_JSON_VALUE_SCAN = 16_384
    private const val NEW_MESSAGE_LOOKAHEAD = 200
    // Total chars the bracket scanner may spend looking past a log line for the container's real end, per output:
    // beyond it, an unclosed container ends at the first log line without the look-ahead, which keeps the whole pass
    // linear on output made of many unclosed containers.
    private const val JSON_SCAN_BUDGET = 4_000_000

    private fun isSensitiveKey(key: String): Boolean =
        key.equals("expires", ignoreCase = true) || SENSITIVE_KEY.containsMatchIn(key)

    /** [SENSITIVE_KEY] on a JSON key with its `\uXXXX` escapes decoded (`app\u005ftoken` is `app_token`). */
    private fun isSensitiveJsonKey(rawKey: String): Boolean =
        SENSITIVE_KEY.containsMatchIn(rawKey.replace(JSON_UNICODE_ESCAPE) { it.groupValues[1].toInt(16).toChar().toString() })

    /**
     * Replaces the string value under every credential-named JSON key ([CLI_SECRET_JSON_PAIR]) with `<redacted>`. A
     * pair with a benign key is skipped key-only, so an escaped body inside its value (`"body":"{\"token\":…}"`) is
     * still searched.
     */
    private fun scrubJsonStringPairs(text: String): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = CLI_SECRET_JSON_PAIR.find(text, pos) ?: break
            val key = m.groups[1]!!
            if (isSensitiveJsonKey(key.value)) {
                out.append(text, pos, m.range.first).append('"').append(key.value).append("\":\"<redacted>\"")
                pos = m.range.last + 1
            } else {
                out.append(text, pos, key.range.last + 1)
                pos = key.range.last + 1
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /**
     * Replaces the value of every credential-named `key=value` / `key: "value"` pair with `<redacted>`.
     * A non-credential pair is skipped key-only, so a secret nested in its (quoted) value is still found.
     */
    private fun scrubKeyValuePairs(text: String): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = CLI_KEY_VALUE_PAIR.find(text, pos) ?: break
            val key = m.groupValues[1]
            val keyEnd = m.groups[1]!!.range.last + 1
            out.append(text, pos, keyEnd)
            if (isSensitiveKey(key)) {
                out.append("=<redacted>")
                pos = m.range.last + 1
            } else {
                pos = keyEnd
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /**
     * Redacts unquoted `key: value` pairs that look like credentials; see [CLI_UNQUOTED_COLON_PAIR]. A pair that is
     * kept is skipped key-only, so its "value" is still tried as a key (`upload: session_token: …`).
     */
    private fun scrubUnquotedColonPairs(text: String): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = CLI_UNQUOTED_COLON_PAIR.find(text, pos) ?: break
            val key = m.groupValues[1]
            val value = m.groupValues[2]
            val credentialLike = value.length >= CREDENTIAL_LIKE_LENGTH || value.any(Char::isDigit)
            // A password / secret key is redacted whatever the value looks like (`CorrectHorseBatteryStaple`, `123`);
            // only a `<PLACEHOLDER>` or an already-redacted value is kept (not any value starting with `<`).
            val alwaysSecret = ALWAYS_SECRET_NAME.containsMatchIn(key)
            val redact = SECRET_NAME.containsMatchIn(key) && !COUNTER_KEY.containsMatchIn(key) &&
                !PLACEHOLDER_VALUE.matches(value) &&
                if (alwaysSecret) true else credentialLike && !NOT_A_CREDENTIAL_VALUE.matches(value)
            if (redact) {
                out.append(text, pos, m.groups[1]!!.range.first).append(key).append(": <redacted>")
                pos = m.range.last + 1
                // Not after `:`: in an error chain (`error: secret: not found in keychain`) the rest is the message.
                if (alwaysSecret && !text.substring(m.range.first, m.groups[1]!!.range.first).trimEnd().endsWith(':')) {
                    val rest = FIELD_REST.find(text, pos)!!.value
                    pos += rest.length - structCloseSuffixLength(rest)
                }
            } else {
                val keyEnd = m.groups[1]!!.range.last + 1
                out.append(text, pos, keyEnd)
                pos = keyEnd
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /**
     * Length of the closing `}` / `)` / `]` run at the end of [rest], with the blanks around it (` }`), or 0 when [rest]
     * does not end in one. One backward scan: a regex search would retry from every blank.
     */
    private fun structCloseSuffixLength(rest: String): Int {
        var i = rest.length
        while (i > 0 && (rest[i - 1] == ' ' || rest[i - 1] == '\t')) i--
        val closersEnd = i
        while (i > 0 && rest[i - 1] in "})]") i--
        if (i == closersEnd) return 0
        while (i > 0 && (rest[i - 1] == ' ' || rest[i - 1] == '\t')) i--
        return rest.length - i
    }

    /** Redacts a multi-line string-to-sign / canonical request: the field line and its continuation lines. */
    private fun redactMultiLineSecretFields(text: String): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = MULTILINE_SECRET_FIELD.find(text, pos) ?: break
            out.append(text, pos, m.range.first).append(m.groupValues[1]).append(": <redacted>")
            val canonical = m.groupValues[1].startsWith("canonical", ignoreCase = true)
            // Whether the first line of the value (SigV4 algorithm / HTTP method) sits on the field line itself.
            val inlineFirstLine = m.value.substringAfter(':', m.value.substringAfter('=')).isNotBlank()
            val maxLines = when {
                CLOSED_QUOTED_FIELD_VALUE.containsMatchIn(m.value) -> 0
                canonical -> MAX_CANONICAL_REQUEST_CONTINUATION
                inlineFirstLine -> MAX_STRING_TO_SIGN_CONTINUATION
                else -> MAX_STRING_TO_SIGN_CONTINUATION + 1
            }
            // A canonical request's query line (after method and path) is blank when there is no query; that blank is
            // not the separator before the signed headers.
            val queryLine = if (inlineFirstLine) 2 else 3
            // `end` always sits on a line terminator (or the end of the text); swallowed lines are dropped whole and
            // the terminator in front of the first kept line stays.
            var end = m.range.last + 1
            var lines = 0
            var linesAfterBlank = -1
            while (end < text.length && lines < maxLines && linesAfterBlank < MAX_LINES_AFTER_CANONICAL_BLANK) {
                val lineStart = if (text.startsWith("\r\n", end)) end + 2 else end + 1
                val newline = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
                val lineEnd = if (newline > lineStart && text[newline - 1] == '\r') newline - 1 else newline
                val line = text.substring(lineStart, lineEnd)
                if (line.isBlank() && canonical && lines + 1 == queryLine) {
                    // the empty query line: part of the request
                } else if (line.isBlank()) {
                    // SigV4's string-to-sign has no blank line; a canonical request has exactly one separator.
                    if (!canonical || linesAfterBlank >= 0) break
                    linesAfterBlank = 0
                } else if (NEW_MESSAGE_LINE.containsMatchIn(line)) {
                    break
                } else if (linesAfterBlank >= 0) {
                    linesAfterBlank++
                }
                end = lineEnd
                lines++
            }
            pos = end
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /** Redacts a credential-named key's quoted value that starts on a following line; see [MULTILINE_KEY_VALUE]. */
    private fun scrubMultiLineKeyValues(text: String): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = MULTILINE_KEY_VALUE.find(text, pos) ?: break
            val key = m.groups[1]!!
            if (isSensitiveKey(key.value) || isSensitiveJsonKey(key.value)) {
                val value = m.groups[2]!!.range
                out.append(text, pos, value.first).append("\"<redacted>\"")
                pos = value.last + 1
            } else {
                out.append(text, pos, key.range.last + 1)
                pos = key.range.last + 1
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /** Redacts an array under an unquoted credential-named Debug / config key; see [UNQUOTED_KEY_BEFORE_ARRAY]. */
    private fun scrubUnquotedKeyArrays(text: String, budget: ScanBudget): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = UNQUOTED_KEY_BEFORE_ARRAY.find(text, pos) ?: break
            val valueStart = m.range.last + 1
            if (SECRET_NAME.containsMatchIn(m.groupValues[1])) {
                out.append(text, pos, valueStart).append("<redacted>")
                pos = nonStringValueEnd(text, valueStart, escapes = 0, budget = budget)
            } else {
                val keyEnd = m.groups[1]!!.range.last + 1
                out.append(text, pos, keyEnd)
                pos = keyEnd
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /** Redacts a number, array or object under a credential-named JSON key; see [JSON_KEY_BEFORE_NON_STRING]. */
    private fun scrubJsonNonStringValues(text: String, budget: ScanBudget): String {
        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            val m = JSON_KEY_BEFORE_NON_STRING.find(text, pos) ?: break
            val valueStart = m.range.last + 1
            out.append(text, pos, valueStart)
            if (isSensitiveJsonKey(m.groupValues[2])) {
                out.append("\"<redacted>\"")
                pos = nonStringValueEnd(text, valueStart, escapeLevel(m.groupValues[1].length), budget)
            } else {
                // Keep scanning inside the value: a benign key's object can still hold credential-named keys.
                pos = valueStart
            }
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    /** Remaining look-ahead of the bracket scanner for one [scrubCliOutput] call; see [JSON_SCAN_BUDGET]. */
    private class ScanBudget(var remaining: Int = JSON_SCAN_BUDGET)

    /**
     * End (exclusive) of the value starting at [start]: a scalar (to the next blank, `,`, `}` or `]`; a hex digest is
     * not cut at its first letter, and a long one is not cut at all), or an array / object, found by syntax: brackets
     * inside strings are ignored. Only when the container does not close within [MAX_JSON_VALUE_SCAN] chars does it end
     * at a log line instead: the first line that is [LOG_LINE], or a `word: ` message ([NEW_MESSAGE_LINE]) indented no
     * deeper than the key's line (a pretty-printed struct's own `value: "…"` lines are deeper). With no such line it
     * runs to the end of the text: redacting too much beats leaking the rest of a credential array. The CLI's summary
     * `error:` line is a log line, so it survives a truncated body.
     */
    private fun nonStringValueEnd(text: String, start: Int, escapes: Int, budget: ScanBudget): Int {
        if (text[start] != '[' && text[start] != '{') {
            var i = start
            while (i < text.length && !text[i].isWhitespace() && text[i] != ',' && text[i] != '}' && text[i] != ']') i++
            return i
        }
        val limit = minOf(text.length, start + MAX_JSON_VALUE_SCAN)
        val newMessage = NEW_MESSAGE_LINE.toPattern().matcher(text)
        val logLine = LOG_LINE.toPattern().matcher(text)
        // Looked up only once the container crosses a line: a value that closes on its own line (many short arrays
        // on one long line) must not search back through that line each time.
        val keyIndent by lazy(LazyThreadSafetyMode.NONE) { indentAt(text, text.lastIndexOf('\n', start - 1) + 1) }
        var firstLogLine = -1
        var depth = 0
        var inString = false
        var i = start
        while (i < limit) {
            when (text[i]) {
                '"' -> if (isStringDelimiter(text, i, escapes)) inString = !inString
                '[', '{' -> if (!inString) depth++
                ']', '}' -> if (!inString && --depth == 0) {
                    budget.remaining -= i - start
                    return i + 1
                }
                '\n' -> if (firstLogLine < 0) {
                    val to = minOf(text.length, i + 1 + NEW_MESSAGE_LOOKAHEAD)
                    if (logLine.region(i + 1, to).lookingAt() ||
                        (indentAt(text, i + 1) <= keyIndent && newMessage.region(i + 1, to).lookingAt())
                    ) {
                        firstLogLine = i
                        // Out of look-ahead budget: settle for the log line without checking whether the container
                        // closes later.
                        if (budget.remaining <= 0) break
                    }
                }
            }
            i++
        }
        budget.remaining -= i - start
        return if (firstLogLine >= 0) firstLogLine else text.length
    }

    /** Leading blanks of the line starting at [lineStart], counted up to [NEW_MESSAGE_LOOKAHEAD]. */
    private fun indentAt(text: String, lineStart: Int): Int {
        var n = 0
        while (n < NEW_MESSAGE_LOOKAHEAD && lineStart + n < text.length && (text[lineStart + n] == ' ' || text[lineStart + n] == '\t')) n++
        return n
    }

    /**
     * Escape level of a quote preceded by [backslashes] backslashes: `"` is 0, `\"` 1, `\\\"` 2. Two backslashes
     * are an escaped backslash in front of a plain quote, so level 0.
     */
    private fun escapeLevel(backslashes: Int): Int = when (backslashes) {
        1 -> 1
        3 -> 2
        else -> 0
    }

    /**
     * Whether the quote at [index] delimits a string at escape level [escapes] (0: raw JSON, 1: JSON inside a string,
     * 2: twice escaped). At level L a delimiter is preceded by 2^L - 1 backslashes, plus any number of escaped
     * backslashes (2^(L+1) each), so the run length is compared modulo 2^(L+1): `"a\\"` closes at level 0, `"a\"b"`
     * does not.
     */
    private fun isStringDelimiter(text: String, index: Int, escapes: Int): Boolean {
        var run = 0
        // The whole run: each backslash precedes at most one quote, so counting it in full stays linear overall.
        while (index - run - 1 >= 0 && text[index - run - 1] == '\\') run++
        return run % (1 shl (escapes + 1)) == (1 shl escapes) - 1
    }

    private const val CLI_OUTPUT_KEEP = 2000

    /**
     * Keeps the first and last ~2000 chars of long output, cut at line boundaries: the CLI prints its
     * summary `error:` line last, after any retry warnings, so a plain head cap would lose it. A single line longer
     * than the budget keeps its start instead of being dropped: every pass that runs after the cut still matches a
     * truncated prefix, and those that do not (app token, userinfo, XML, multi-line values, the unquoted `key: value`
     * heuristic) run before it.
     */
    private fun headAndTail(output: String): String {
        val text = output.trimEnd()
        if (text.length <= CLI_OUTPUT_KEEP * 2) return text
        val lastLineStart = text.lastIndexOf('\n') + 1
        if (lastLineStart == 0) return text.take(CLI_OUTPUT_KEEP * 2) + "…[output truncated]…"
        val headEnd = text.lastIndexOf('\n', CLI_OUTPUT_KEEP)
        // `>= 0`: text starting with a newline has an empty head, not a hard-cut copy of the line the tail shows.
        val head = if (headEnd >= 0) text.substring(0, headEnd) else text.take(CLI_OUTPUT_KEEP) + "…"
        val tailNewline = text.indexOf('\n', text.length - CLI_OUTPUT_KEEP)
        val tail = if (tailNewline >= 0) {
            text.substring(tailNewline + 1)
        } else {
            text.substring(lastLineStart, lastLineStart + CLI_OUTPUT_KEEP) + "…"
        }
        return "$head\n…[output truncated]…\n$tail"
    }

    /**
     * Log-safe rendering of bugsee-cli's stderr/stdout. The CLI embeds raw HTTP response bodies, presigned
     * URLs and request URLs in its diagnostics, so the text goes through [BundleUploader.scrubForLog]
     * (masks [appToken], drops URL query strings, SigV4 pairs, bearer tokens, credential headers and the text
     * of credential-named XML elements; capped at 4096 chars) plus the CLI-specific patterns above, and is trimmed.
     */
    internal fun scrubCliOutput(text: String, appToken: String? = null): String {
        // Passes that need the whole text run before head/tail trimming: a cut could split what they match, or drop
        // a key line into the middle and leave its value at the start of the tail.
        val budget = ScanBudget()
        val whole = BundleUploader.redactBeforeCut(ANSI_ESCAPE.replace(text, ""), appToken)
            .let(::redactMultiLineSecretFields)
            .let(::scrubMultiLineKeyValues)
            .let { scrubJsonNonStringValues(it, budget) }
            .let { scrubUnquotedKeyArrays(it, budget) }
            // Before the cut too: its credential heuristic (length, digits) is not prefix-safe.
            .let(::scrubUnquotedColonPairs)
        return BundleUploader.scrubForLog(headAndTail(whole), appToken)
            .replace(CLI_SECRET_FIELD) { "${it.groupValues[1]}: <redacted>" }
            .let(::scrubJsonStringPairs)
            .replace(PERCENT_ENCODED_QUERY) {
                if (PERCENT_ENCODED_EQUALS.containsMatchIn(it.groupValues[2])) "${it.groupValues[1]}<redacted>" else it.value
            }
            .let(::scrubKeyValuePairs)
            .trim()
    }

    /**
     * Forwards the CLI's captured stderr (warn) and stdout (lifecycle) to [logger], scrubbed by [scrubCliOutput].
     * Called on success and failure alike; it has no effect on the exit-code / fallback decision.
     */
    internal fun forwardCliOutput(
        logger: Logger,
        stdout: ByteArrayOutputStream,
        stderr: ByteArrayOutputStream,
        exitCode: Int,
        appToken: String?,
        quietStdout: Boolean = false,
    ) {
        // Scrubbing must never fail the task (even a StackOverflowError): on any failure, log nothing of the output.
        runCatching { forwardScrubbed(logger, stdout, stderr, exitCode, appToken, quietStdout) }
            .onFailure { logger.warn("Bugsee: bugsee-cli output suppressed (exit $exitCode): could not be scrubbed safely.") }
    }

    private fun forwardScrubbed(
        logger: Logger,
        stdout: ByteArrayOutputStream,
        stderr: ByteArrayOutputStream,
        exitCode: Int,
        appToken: String?,
        quietStdout: Boolean,
    ) {
        val err = scrubCliOutput(stderr.toString(Charsets.UTF_8), appToken)
        if (err.isNotEmpty()) {
            logger.warn("Bugsee: bugsee-cli output (exit $exitCode):\n$err")
        }
        val out = scrubCliOutput(stdout.toString(Charsets.UTF_8), appToken)
        if (out.isNotEmpty()) {
            val msg = "Bugsee: bugsee-cli stdout (exit $exitCode):\n$out"
            if (quietStdout) logger.debug(msg) else logger.lifecycle(msg)
        }
    }

    private fun verifyAndExec(
        execOps: ExecOperations,
        cliBinary: File,
        argv: List<String>,
        logger: Logger,
        debug: Boolean,
        appToken: String?,
    ): CliUploadResult {
        if (!cliBinary.isFile) {
            logger.warn(
                "Bugsee: bugsee-cli binary not found at ${cliBinary.absolutePath}; " +
                    "will fall back to the Kotlin uploader.",
            )
            return CliUploadResult(
                success = false,
                exitCode = -1,
                shouldFallback = true,
                fallbackReason = "binary-missing",
            )
        }
        if (!cliBinary.canExecute()) {
            logger.warn(
                "Bugsee: bugsee-cli binary at ${cliBinary.absolutePath} is not " +
                    "executable; will fall back to the Kotlin uploader.",
            )
            return CliUploadResult(
                success = false,
                exitCode = -1,
                shouldFallback = true,
                fallbackReason = "binary-not-executable",
            )
        }

        if (debug) {
            // The app token is a credential and CI logs are routinely shared or public, so it is
            // masked even in debug output (see [redactForLog]).
            logger.warn("Bugsee: invoking bugsee-cli with args: ${redactForLog(argv)}")
        }

        val stderr = ByteArrayOutputStream()
        val stdout = ByteArrayOutputStream()

        val exitCode = try {
            val result = execOps.exec { spec ->
                spec.executable = cliBinary.absolutePath
                spec.args = argv
                // bugsee-cli reads proxies from the environment only; derive them from the JVM
                // proxy system properties (gradle.properties systemProp.*) unless already set.
                spec.environment(proxyEnvForCli())
                // The app token goes in the environment, not on the command line: argv is world-
                // readable to other local users and processes (ps, /proc/<pid>/cmdline), the
                // environment of a process is not. bugsee-cli reads BUGSEE_APP_TOKEN (every version).
                appToken?.let { spec.environment(APP_TOKEN_ENV, it) }
                // The CLI logs all diagnostics to stderr via the `tracing` crate;
                // forward to the Gradle logger so users see what happened.
                // stdout is captured too (it would otherwise reach the Gradle log raw) and
                // forwarded scrubbed at lifecycle level; it is reserved for future structured output.
                spec.standardOutput = stdout
                spec.errorOutput = stderr
                spec.isIgnoreExitValue = true
            }
            result.exitValue
        } catch (e: Exception) {
            // A cancelled build is rethrown by the caller; don't announce a fallback that will not happen.
            if (!Thread.currentThread().isInterrupted) {
                logger.warn(
                    "Bugsee: failed to execute bugsee-cli: ${BundleUploader.scrubForLog(e.message ?: "")}; " +
                        "will fall back to the Kotlin uploader.",
                )
            }
            return CliUploadResult(
                success = false,
                exitCode = -1,
                shouldFallback = true,
                fallbackReason = "exec-failed",
            )
        }

        forwardCliOutput(logger, stdout, stderr, exitCode, appToken)

        return when {
            exitCode == 0 -> CliUploadResult(
                success = true,
                exitCode = 0,
                shouldFallback = false,
                fallbackReason = null,
            )
            shouldFallback(exitCode) -> {
                // A cancel that killed the CLI can surface as an exit code; the task rethrows it, so no fallback is announced.
                if (!Thread.currentThread().isInterrupted) {
                    logger.warn(
                        "Bugsee: bugsee-cli ${describeFallback(exitCode)}; " +
                            "falling back to the Kotlin uploader.",
                    )
                }
                CliUploadResult(
                    success = false,
                    exitCode = exitCode,
                    shouldFallback = true,
                    fallbackReason = fallbackReason(exitCode),
                )
            }
            else -> {
                // Substantive failure (bad token / network / server). The Kotlin
                // uploader would normally hit the same error: the CLI's proxy settings
                // (incl. credentials) are derived from the same JVM properties. If the
                // user set HTTPS_PROXY/NO_PROXY in the environment themselves, the two
                // paths can differ, but exit codes cannot isolate proxy failures, so no
                // fallback is attempted (fallback policy is tracked in #45).
                if (!Thread.currentThread().isInterrupted) {
                    logger.warn(
                        "Bugsee: bugsee-cli exited with $exitCode (substantive failure); " +
                            "the Kotlin uploader would hit the same error so no fallback is attempted.",
                    )
                }
                CliUploadResult(
                    success = false,
                    exitCode = exitCode,
                    shouldFallback = false,
                    fallbackReason = null,
                )
            }
        }
    }

    /**
     * Constructs the argv vector for `bugsee-cli debug-files upload --type proguard`.
     *
     * Visible for testing so the contract between plugin and CLI is pinned:
     * a change to the CLI's flag surface flips the test loudly before it can
     * silently break at customer build time.
     */
    internal fun buildMappingArgv(
        endpoint: String,
        version: String,
        build: String,
        uuid: String,
        mappingFile: File,
        iconFile: File?,
    ): List<String> = buildList {
        add("--endpoint"); add(endpoint)
        add("debug-files"); add("upload")
        add("--type"); add("proguard")
        add("--version"); add(version)
        add("--build"); add(build)
        add("--uuid"); add(uuid)
        iconFile?.let { add("--icon"); add(it.absolutePath) }
        add(mappingFile.absolutePath)
    }

    /**
     * Constructs the argv vector for `bugsee-cli debug-files upload --type elf`.
     *
     * No `--icon` (only valid for proguard); the CLI rejects that combination.
     * [symbolsZip] may also be a directory of libraries (CLI >= 0.8.0), which the
     * CLI walks recursively and reads in place.
     * [force] adds `--force` so a richer file (FULL `.so.dbg`) replaces a poorer
     * one (SYMBOL_TABLE `.so.sym`) already stored for the same GNU build-id.
     * Visible for testing.
     */
    internal fun buildElfArgv(
        endpoint: String,
        version: String,
        build: String,
        uuid: String,
        symbolsZip: File,
        force: Boolean = false,
    ): List<String> = buildList {
        add("--endpoint"); add(endpoint)
        add("debug-files"); add("upload")
        add("--type"); add("elf")
        if (force) add("--force")
        add("--version"); add(version)
        add("--build"); add(build)
        add("--uuid"); add(uuid)
        add(symbolsZip.absolutePath)
    }

    /**
     * Constructs the argv vector for `bugsee-cli upload build-info` in
     * pre-signed mode. No `--endpoint` / `--app-token`: `--upload-url`
     * tells the CLI to PUT the bundle directly to the presigned URL the
     * plugin already obtained, skipping a second build registration.
     *
     * Entry flags map RAW JSON files to the bundle's stable entry names
     * (`dependencies.json` / `timings.json`); the CLI does the zstd ZIP
     * packing. Omitting a flag omits that entry — the caller passes only
     * the components it collected.
     *
     * Visible for testing so the plugin↔CLI flag contract is pinned: a
     * rename of any `upload build-info` flag flips this test at plugin-CI
     * time rather than at customer build time.
     */
    /**
     * Constructs the argv vector for `bugsee-cli pack`. No `--endpoint` /
     * `--app-token`: packing is local-only. Omitting `--mapping` produces an
     * artefact-only ZIP (non-obfuscated builds).
     *
     * Visible for testing so the plugin↔CLI flag contract is pinned: a rename
     * of any `pack` flag flips this test at plugin-CI time rather than at
     * customer build time.
     */
    internal fun buildPackArgv(
        artifactFile: File,
        mappingFile: File?,
        outZip: File,
    ): List<String> = buildList {
        add("pack")
        add("--artifact"); add(artifactFile.absolutePath)
        mappingFile?.let { add("--mapping"); add(it.absolutePath) }
        add("--out"); add(outZip.absolutePath)
    }

    private val APP_TOKEN_IN_URL = Regex("(/v2/apps/)[^/\\s?#]+")

    /**
     * The argv as it is safe to print. Masked:
     *  - the value of `--app-token` (also `--app-token=<value>`) → `***`;
     *  - the value of `--upload-url` (also `--upload-url=<value>`): the build-info bundle is PUT to
     *    a server-signed S3 URL whose query string is a write credential valid for days, so the
     *    query is dropped (same policy as [BundleUploader.redactPresignedUrl] on the Kotlin path
     *    and bugsee-cli's own `redact_url`);
     *  - defence in depth, in any value: the token segment of a `…/v2/apps/<token>/…` URL, the
     *    shape of the URLs this plugin builds itself (see [ApiEndpoint]).
     *
     * Only for logging: the real argv is passed to the process unchanged.
     */
    internal fun redactForLog(argv: List<String>): String {
        var maskNext = false
        var urlNext = false
        return argv.joinToString(" ") { arg ->
            val shown = when {
                maskNext -> "***"
                urlNext -> redactUrl(arg)
                arg.startsWith("--app-token=") -> "--app-token=***"
                arg.startsWith("--upload-url=") -> "--upload-url=" + redactUrl(arg.removePrefix("--upload-url="))
                else -> APP_TOKEN_IN_URL.replace(arg, "$1***")
            }
            maskNext = arg == "--app-token"
            urlNext = arg == "--upload-url"
            shown
        }
    }

    private fun redactUrl(url: String): String =
        APP_TOKEN_IN_URL.replace(BundleUploader.redactPresignedUrl(url), "$1***")

    internal fun buildBuildInfoArgv(
        uploadUrl: String,
        depsJsonFile: File?,
        timingsJsonFile: File?,
    ): List<String> = buildList {
        add("upload"); add("build-info")
        add("--upload-url"); add(uploadUrl)
        depsJsonFile?.let { add("--deps"); add(it.absolutePath) }
        timingsJsonFile?.let { add("--timings"); add(it.absolutePath) }
    }

    /**
     * Constructs the argv vector for `bugsee-cli upload build`. Carries
     * `--endpoint`; the app token is NOT in argv, it is passed through the environment
     * ([APP_TOKEN_ENV]) — the CLI does the registration POST, unlike
     * build-info's pre-signed mode. `--artifact` is the RAW `.aab`/`.apk` (the
     * CLI packs it + the optional `--mapping`); omit `--deps`/`--timings` when
     * not collected; `--chunked` opts into the chunked transport.
     *
     * Visible for testing so the plugin↔CLI flag contract is pinned.
     */
    @Suppress("LongParameterList")
    internal fun buildBuildArgv(
        endpoint: String,
        payloadJsonFile: File,
        artifactFile: File,
        mappingFile: File?,
        depsJsonFile: File?,
        timingsJsonFile: File?,
        chunked: Boolean,
    ): List<String> = buildList {
        add("--endpoint"); add(endpoint)
        add("upload"); add("build")
        add("--payload-json"); add(payloadJsonFile.absolutePath)
        add("--artifact"); add(artifactFile.absolutePath)
        mappingFile?.let { add("--mapping"); add(it.absolutePath) }
        depsJsonFile?.let { add("--deps"); add(it.absolutePath) }
        timingsJsonFile?.let { add("--timings"); add(it.absolutePath) }
        if (chunked) add("--chunked")
    }

    /**
     * Whether the symbol uploaders should fall back to the Kotlin uploader for
     * [exitCode]: the CLI's structural codes (1, 2) or an OS-level failure
     * ([isOsLevelFailure]). Symbol uploads are idempotent (duplicate 16004 is
     * success), so this is safe even when the CLI ran and was killed. Build
     * registration uses the stricter [CliUploadResult.shouldFallbackForBuildRegistration].
     *
     * Visible for testing.
     */
    internal fun shouldFallback(exitCode: Int): Boolean =
        exitCode == EXIT_UNEXPECTED || exitCode == EXIT_USAGE || isOsLevelFailure(exitCode)

    /**
     * Exit codes produced by the OS/shell rather than a substantive CLI result, for
     * which the symbol uploaders fall back: negative (Windows loader failures and
     * crash/kill statuses), POSIX 126 (not executable) / 127 (not found), 128, and
     * > 128 (killed by a signal). Not all of these mean the process never started;
     * see [ranAndDied] for the ones where the CLI did run.
     *
     * Visible for testing.
     */
    internal fun isOsLevelFailure(exitCode: Int): Boolean =
        exitCode < 0 || exitCode == EXIT_NOT_EXECUTABLE || exitCode == EXIT_NOT_FOUND || exitCode >= EXIT_SIGNAL_BASE

    /**
     * Whether the CLI DID start and then died: a POSIX signal exit (> 128, signal
     * `exit - 128`) or a Windows NT status crash/kill (< -1, e.g. 0xC0000005), except
     * Windows loader failures ([WINDOWS_LOADER_FAILURES]; the process never reached main). Plugin-
     * synthesized -1 (binary missing / not executable / exec failed) is NOT included.
     * Used to avoid a second build registration, whose state is unknown.
     */
    internal fun ranAndDied(exitCode: Int): Boolean =
        exitCode > EXIT_SIGNAL_BASE || (exitCode < -1 && exitCode !in WINDOWS_LOADER_FAILURES)

    /**
     * `X-Bugsee-Uploader` fallback reason for a fallback [exitCode]: `exit-1` /
     * `exit-2` (structural), `exit-<n>-not-runnable` (126, 127, 128), `exit-<n>-signal-<sig>`
     * (> 128), or `exit-0x<HEX>-not-runnable` for negative codes (unsigned hex avoids
     * a double hyphen). The `not-runnable` token is a stable backend bucket and also
     * covers Windows crash statuses; it is kept for header compatibility.
     *
     * Visible for testing.
     */
    internal fun fallbackReason(exitCode: Int): String = when {
        exitCode < 0 -> "exit-0x${Integer.toHexString(exitCode).uppercase()}-not-runnable"
        exitCode > EXIT_SIGNAL_BASE -> "exit-$exitCode-signal-${exitCode - EXIT_SIGNAL_BASE}"
        exitCode == EXIT_NOT_EXECUTABLE || exitCode == EXIT_NOT_FOUND || exitCode == EXIT_SIGNAL_BASE ->
            "exit-$exitCode-not-runnable"
        else -> "exit-$exitCode"
    }

    private fun describeFallback(exitCode: Int): String = when {
        exitCode < 0 -> "could not be run (exit 0x${Integer.toHexString(exitCode).uppercase()})"
        exitCode > EXIT_SIGNAL_BASE -> "was killed by signal ${exitCode - EXIT_SIGNAL_BASE} (exit $exitCode)"
        exitCode == EXIT_NOT_EXECUTABLE || exitCode == EXIT_NOT_FOUND || exitCode == EXIT_SIGNAL_BASE ->
            "could not be run (exit $exitCode)"
        else -> "exited with $exitCode (structural failure)"
    }
}
