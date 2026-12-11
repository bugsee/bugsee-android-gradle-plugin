package com.bugsee.android.gradle.upload

import org.apache.http.client.config.RequestConfig
import org.apache.http.client.methods.HttpPost
import org.apache.http.client.methods.HttpPut
import org.apache.http.conn.ssl.DefaultHostnameVerifier
import org.apache.http.entity.FileEntity
import org.apache.http.entity.StringEntity
import org.apache.http.impl.client.HttpClients
import org.apache.http.impl.client.StandardHttpRequestRetryHandler
import org.apache.http.message.BasicHeader
import org.apache.http.protocol.HTTP
import org.apache.http.util.EntityUtils
import org.gradle.api.logging.Logger
import org.gradle.process.ExecOperations
import org.json.JSONObject
import java.io.File

/**
 * Uploader for the Bugsee `/builds` endpoint. Two flows share this
 * code path:
 *
 *   - **build-info only** (default): one POST with metadata. Server
 *     creates the record at `size_analysis_status='unavailable'` and
 *     returns just the `build_id` — no presigned URL, no PUT.
 *   - **build-info + size-analysis**: same POST, but with
 *     `request_artifact_upload: true` in the body. Server signs a PUT
 *     URL and we ship the artefact bytes. Status starts at
 *     `'uploading'` and the worker promotes it once the artefact lands.
 *
 * Mirrors [SymbolUploader] but targets the `/builds` endpoint
 * instead of `/symbols`.
 */
internal object BundleUploader {

    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val SOCKET_TIMEOUT_MS = 300_000

    /**
     * Log-safe rendering of the app token. Full tokens grant write
     * access to a project's builds so they must not land verbatim in
     * CI logs / exception messages / bug reports.
     */
    internal fun maskAppToken(token: String): String =
        if (token.length <= 8) "****" else "${token.take(4)}…${token.takeLast(4)}"

    /**
     * Strip the query string from a presigned S3 URL so the
     * signature / token / expiry parameters never land in CI logs.
     * The path (bucket + key) is harmless on its own — useful for
     * correlating which artefact a log line refers to without
     * exposing the 7-day-valid PUT credential. Returns the input
     * verbatim when there's no `?` separator.
     */
    internal fun redactPresignedUrl(url: String): String {
        val q = url.indexOf('?')
        return if (q >= 0) url.substring(0, q) + "?…<redacted>" else url
    }

    private const val MAX_LOGGED_BODY_CHARS = 500
    private const val MAX_SCRUBBED_TEXT_CHARS = 4096
    private const val MAX_PARSED_BODY_CHARS = 65_536
    private const val MAX_PLAIN_TEXT_CHARS = 120

    // `?` is excluded from the character classes so a run of `?` cannot be rescanned per position (O(n^2)).
    private val QUERY_WITH_PARAMS = Regex("\\?[^\\s\"'<>?]*=[^\\s\"'<>?]*")
    internal const val SENSITIVE_KEY_PATTERN = "signature|secret|token|credential|authoriz|password|x-amz|key|stringtosign|canonicalrequest|policy"
    private val SENSITIVE_JSON_KEY = Regex(SENSITIVE_KEY_PATTERN, RegexOption.IGNORE_CASE)
    private val SIGV4_PAIR = Regex("(Signature|Credential)=[^\\s,&\"'<>]+", RegexOption.IGNORE_CASE)
    // `scheme://user:pass@host` (a proxy URL in an env var or an error message): the whole userinfo goes.
    // `@` and `'` are allowed inside (an unencoded `p@ss` password; URL parsers split at the LAST `@` before
    // the path). Only the scheme is bounded: the userinfo run stops at the next `/`, so runs after different `://`
    // never overlap and each `://` is reachable from at most 32 starts (linear), while a long token used as the
    // password (a JWT) is still redacted in full. `\/` or `\\/` (a JSON-escaped body, once or Debug-quoted) counts as a separator too.
    private val URL_USERINFO = Regex("\\b([a-zA-Z][a-zA-Z0-9+.-]{0,31}:(?:\\\\{0,2}/){2})[^\\s/?#\"<>]+@")
    private val BEARER = Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=\\-]+", RegexOption.IGNORE_CASE)
    private val SECRET_HEADER = Regex("\\b(Authorization|Cookie|X-Amz-[A-Za-z-]+)\\s*:\\s*[^\\r\\n]+", RegexOption.IGNORE_CASE)
    // Opening (or self-closing) tag candidates. Quote-aware: a `>` inside a quoted attribute value does not end the tag.
    // Every alternative is possessive and none can cross a `<`, so a start position scans at most up to the next `<`
    // (linear overall); an unmatched quote is taken literally.
    private val XML_OPEN_TAG = Regex("<([A-Za-z_][\\w.:\\-]{0,79})(\\s(?:[^<>\"']++|\"[^\"<]*+\"|'[^'<]*+'|[\"'])*+)?>")

    // Tag matcher of the strict baseline scan (not quote-aware, attributes bounded): kept as it was so the baseline
    // keeps redacting everything it ever redacted.
    private val XML_OPEN_TAG_STRICT = Regex("<([A-Za-z_][\\w.:\\-]{0,79})(\\s[^<>]{0,512})?>")
    // Deliberately narrower than SENSITIVE_KEY_PATTERN (JSON keys): no bare `key`, `x-amz` or `policy` (exact-name
    // only, see isSecretXmlTag), because element names like <Key>, <KeyCount> or <PolicyName> are benign S3 fields.
    internal val SECRET_NAME_PATTERN =
        "token|secret|credential|signature|password|passwd|authoriz|stringtosign|canonicalrequest|argumentvalue" +
            "|passphrase|cookie|accesskey|accountkey|sharedkey|masterkey|storagekey|apikey|privatekey|signingkey|sessionkey|encryptionkey|authkey|[_.\\-]key|key[_.\\-]?id"
    private val SECRET_XML_TAG_NAME = Regex(SECRET_NAME_PATTERN, RegexOption.IGNORE_CASE)

    // Element names the scrubber has always redacted (S3 error bodies); these keep the original "to the next
    // tag" behaviour wherever they appear. Other credential-named elements need an XML-looking position.
    private val LEGACY_SECRET_XML_NAMES = setOf(
        "stringtosign", "stringtosignbytes", "signatureprovided", "awsaccesskeyid", "canonicalrequest",
        "canonicalrequestbytes", "signature", "credential", "policy",
    )

    // S3's session-token echo (`<Token-0>`): the numbered form is specific enough to redact wherever it appears.
    private val NUMBERED_TOKEN_TAG = Regex("(?i)token-\\d{1,3}")

    // Possessive, anchored name so each attribute is tried once per tag (no O(L^2) rescans).
    private val XML_ATTR = Regex("(?<![\\w.:\\-])([\\w.:\\-]{1,80}+)(\\s*=\\s*)(\\\\?\"[^\"]*\"|'[^']*')")
    private const val MAX_XML_ELEMENT_TEXT = 4096

    private fun localName(name: String) = name.substringAfterLast(':').lowercase()

    private const val NOT_FOUND = -1
    private const val NOT_FOUND_SKIPPED = -2

    // One bounded window scan (never past [limit]; an unbounded indexOf per opening tag would be quadratic).
    // With [skipSections], a CDATA section or comment that terminates within the window is jumped over, so a close
    // tag quoted inside it does not end the element; an unterminated one is scanned as plain text.
    private class CloseScan(var exact: Int = -1, var caseInsensitive: Int = -1, var skipped: Boolean = false, var unterminated: Boolean = false)

    private fun scanForClose(text: String, closeTag: String, from: Int, limit: Int, skipSections: Boolean): CloseScan {
        val r = CloseScan()
        var i = text.indexOf('<', from)
        while (i in 0..limit) {
            val term = if (!skipSections) null else when {
                text.startsWith("<![CDATA[", i) -> "]]>"
                text.startsWith("<!--", i) -> "-->"
                else -> null
            }
            if (term != null) {
                // The terminator search starts after the opener: `<!-->` and `<!--->` do not close a comment.
                var j = i + (if (term == "-->") 4 else 9)
                while (j <= limit && !text.startsWith(term, j)) j++
                if (j > limit) {
                    // A section that does not end in the window: whatever follows may be quoted text, so no later
                    // close tag counts (the unclosed-element rule covers the rest).
                    r.unterminated = true
                    return r
                }
                r.skipped = true
                i = text.indexOf('<', j + term.length)
                continue
            }
            if (text.startsWith(closeTag, i)) { r.exact = i; return r }
            if (r.caseInsensitive < 0 && text.regionMatches(i, closeTag, 0, closeTag.length, ignoreCase = true)) r.caseInsensitive = i
            i = text.indexOf('<', i + 1)
        }
        return r
    }

    // The strict baseline: first exact-case close tag in the window, sections not skipped.
    private fun findStrictClosingTag(text: String, closeTag: String, from: Int, limit: Int): CloseHit {
        val r = scanForClose(text, closeTag, from, limit, skipSections = false)
        return CloseHit(if (r.exact >= 0) r.exact else NOT_FOUND)
    }

    private class CloseHit(val pos: Int)

    // Refined close-tag choice: the first exact-case close tag outside CDATA/comments, else the first
    // differently-cased one outside them. A close tag quoted inside a section never counts (the strict scan, unioned
    // by the caller, still covers the baseline). Returns [NOT_FOUND] when the window has none and nothing was skipped
    // or cut off (safe to memoise), [NOT_FOUND_SKIPPED] otherwise: the caller's scan loop does not skip sections,
    // so a same-name tag inside one must search for itself.
    private fun findClosingTag(text: String, closeTag: String, from: Int, limit: Int): CloseHit {
        val r = scanForClose(text, closeTag, from, limit, skipSections = true)
        return when {
            r.exact >= 0 -> CloseHit(r.exact)
            r.caseInsensitive >= 0 -> CloseHit(r.caseInsensitive)
            else -> CloseHit(if (r.skipped || r.unterminated) NOT_FOUND_SKIPPED else NOT_FOUND)
        }
    }

    // True when the tag sits where an XML sibling would: start of text or right after a '>' (whitespace skipped,
    // including the escaped `\n`/`\r`/`\t` of a Debug- or JSON-rendered body).
    private fun atXmlBoundary(text: String, tagStart: Int): Boolean {
        var i = tagStart - 1
        while (i >= 0) {
            val c = text[i]
            if (c.isWhitespace()) i--
            else if (i >= 1 && text[i - 1] == '\\' && (c == 'n' || c == 'r' || c == 't')) i -= 2
            else break
        }
        return i < 0 || text[i] == '>'
    }

    // End of an unclosed element's text: the next tag, skipping CDATA sections and comments (an unterminated one
    // runs to the end of the text).
    // The strict baseline ([refined] false) searches a terminator from the opener itself, so `<!-->` counts as a
    // complete comment, exactly as before; the refined scan starts after the opener (XML semantics).
    private fun unclosedEnd(text: String, from: Int, refined: Boolean): Int {
        var nextLt = text.indexOf('<', from)
        while (nextLt >= 0) {
            val term = when {
                text.startsWith("<![CDATA[", nextLt) -> "]]>"
                text.startsWith("<!--", nextLt) -> "-->"
                else -> break
            }
            val t = text.indexOf(term, if (refined) nextLt + (if (term == "-->") 4 else 9) else nextLt)
            nextLt = if (t < 0) -1 else text.indexOf('<', t + term.length)
        }
        return if (nextLt < 0) text.length else nextLt
    }

    /**
     * Redact the text of credential-named XML elements (`<Token-0>`, `<x:SessionToken>`, `<ClientSecret>`, ...)
     * and the values of credential-named attributes. An element is redacted up to its closing tag when that
     * tag is within [MAX_XML_ELEMENT_TEXT] chars. Otherwise (truncated body, odd closing tag, huge element)
     * the text up to the next tag is redacted, but for names outside the legacy S3 list only when the tag sits
     * where an XML sibling would (see [atXmlBoundary]), so prose such as `'--app-token <APP_TOKEN>' but`,
     * `List<AccessToken> but` or `=<your-token>.` is left alone.
     *
     * Two scans are unioned: a strict one (first exact-case close tag, sections not skipped) and a refined one
     * (skips terminated CDATA/comments, differently-cased close tags), so nothing the strict one redacts can leak.
     * Not idempotent: the inserted `<redacted>` ends in `>`, so a second pass can only redact more.
     */
    internal fun redactSecretXml(text: String): String {
        if (text.indexOf('<') < 0) return text
        // Two scans whose redacted spans are unioned: the strict scan (first exact-case close tag, no section
        // skipping) is the baseline behaviour, so nothing it redacts can leak; the refined scan only adds coverage
        // (a close tag quoted in CDATA/comments does not end the element, differently-cased close tags).
        // Credential-named attribute values are found on the whole original text (both tag matchers), so a span that
        // starts inside a tag's quoted value cannot hide the rest of that value; everything is merged and applied once.
        val reds = ArrayList<Redaction>()
        for (sp in collectSecretSpans(text, refined = false) + collectSecretSpans(text, refined = true)) reds.add(Redaction(sp.first, sp.last, true))
        collectAttrRedactions(text, reds)
        reds.sortWith(compareBy({ it.start }, { it.end }))
        val out = StringBuilder(text.length)
        var pos = 0
        var i = 0
        while (i < reds.size) {
            var start = reds[i].start
            var end = reds[i].end
            var span = reds[i].isSpan
            i++
            while (i < reds.size && reds[i].start <= end) {
                if (reds[i].end > end) end = reds[i].end
                span = span || reds[i].isSpan
                i++
            }
            out.append(text, pos, start).append(if (span) "<redacted>" else "\"<redacted>\"")
            pos = end
        }
        out.append(text, pos, text.length)
        return out.toString()
    }

    // [start, end) of text to replace: an element's text (span) or a quoted attribute value.
    private class Redaction(val start: Int, val end: Int, val isSpan: Boolean)

    private fun collectAttrRedactions(text: String, into: MutableList<Redaction>) {
        for (rx in listOf(XML_OPEN_TAG, XML_OPEN_TAG_STRICT)) {
            for (m in rx.findAll(text)) {
                if (m.groupValues[2].isEmpty()) continue
                val name = m.groupValues[1]
                val allSecret = localName(name) == "policy" || SECRET_XML_TAG_NAME.containsMatchIn(name)
                for (a in XML_ATTR.findAll(m.value)) {
                    if (allSecret || SECRET_XML_TAG_NAME.containsMatchIn(a.groupValues[1])) {
                        val v = a.groups[3]!!.range
                        into.add(Redaction(m.range.first + v.first, m.range.first + v.last + 1, false))
                    }
                }
            }
        }
    }

    private fun collectSecretSpans(text: String, refined: Boolean): List<IntRange> {
        val spans = ArrayList<IntRange>()
        var pos = 0
        // Per close tag: scanned-through position of a failed search, so dense unclosed tags do not rescan the same window.
        val searchedTo = HashMap<String, Int>()
        val tagRegex = if (refined) XML_OPEN_TAG else XML_OPEN_TAG_STRICT
        var m = tagRegex.find(text, pos)
        while (m != null) {
            val start = m.range.first
            val afterOpen = m.range.last + 1
            var end = afterOpen
            val name = m.groupValues[1]
            val attrs = m.groupValues[2]
            val local = localName(name)
            val secretTag = local == "policy" || SECRET_XML_TAG_NAME.containsMatchIn(name)
            if (secretTag && !attrs.endsWith("/")) {
                // The strict scan matches exact case, so its memo key must too; the refined scan ignores case.
                val closeKey = if (refined) "</${name.lowercase()}>" else "</$name>"
                val limit = minOf(text.length, afterOpen + MAX_XML_ELEMENT_TEXT)
                val from = maxOf(afterOpen, searchedTo[closeKey] ?: 0)
                val hit = if (refined) findClosingTag(text, "</$name>", from, limit) else findStrictClosingTag(text, "</$name>", from, limit)
                val close = hit.pos
                val unclosedEligible = local in LEGACY_SECRET_XML_NAMES || NUMBERED_TOKEN_TAG.matches(local) || atXmlBoundary(text, start)
                if (close >= 0) {
                    end = close
                    spans.add(afterOpen..end)
                } else {
                    if (close == NOT_FOUND) searchedTo[closeKey] = limit + 1
                    if (unclosedEligible) {
                        end = unclosedEnd(text, afterOpen, refined)
                        if (end > afterOpen) spans.add(afterOpen..end)
                    }
                }
            }
            pos = end
            m = tagRegex.find(text, pos)
        }
        return spans
    }

    private val XML_ERROR_CODE = Regex("<Code>([A-Za-z0-9_.\\-]{1,64})</Code>")
    private val HTML_TITLE = Regex("<title>([^<]{1,100})</title>", RegexOption.IGNORE_CASE)

    /**
     * Mask [appToken] and drop credentials from free text such as an exception message or a JSON string
     * value: `?name=value` query strings (a presigned URL's query is a write credential), SigV4-style
     * `Signature=`/`Credential=` pairs, `Bearer`/`Basic` tokens, `Authorization`/`Cookie`/`X-Amz-*` header
     * lines and the text of credential-named XML elements (`<Token-0>`, `<StringToSign>`, ...; see [redactSecretXml]). Input is capped at [MAX_SCRUBBED_TEXT_CHARS].
     */
    internal fun scrubForLog(text: String, appToken: String? = null): String {
        val unxml = redactBeforeCut(text, appToken)
        val bounded = if (unxml.length > MAX_SCRUBBED_TEXT_CHARS) unxml.take(MAX_SCRUBBED_TEXT_CHARS) + "…" else unxml
        return bounded
            .replace(QUERY_WITH_PARAMS, "?<redacted>")
            .replace(SIGV4_PAIR, "$1=<redacted>")
            .replace(BEARER, "$1 <redacted>")
            .replace(SECRET_HEADER, "$1: <redacted>")
    }

    /**
     * The passes of [scrubForLog] that must see the whole text, because a cut (its own length cap, or the CLI
     * output's head/tail trimming) could split what they match: the [appToken] (a half token no longer matches
     * exactly), a `user:pass@` userinfo (a partial password with no `@` to anchor on) and a credential-named XML
     * element (a multi-line body whose opening tag was cut off). Not idempotent: a second run can redact more (the
     * first run's `<redacted>` marker can put a new element boundary next to text it had kept).
     */
    internal fun redactBeforeCut(text: String, appToken: String?): String {
        val masked = if (!appToken.isNullOrEmpty()) text.replace(appToken, maskAppToken(appToken)) else text
        return redactSecretXml(masked).replace(URL_USERINFO, "$1<redacted>@")
    }

    /**
     * Log-safe rendering of an HTTP response body from a failed upload step. Raw bodies can echo
     * credentials: an S3 `SignatureDoesNotMatch` XML body carries the signature, string-to-sign and access
     * key id, and a proxy page can echo the request URL with its presigned query.
     *
     *  - a JSON object or array keeps its structure: values under credential-looking keys (signature,
     *    secret, token, ...) are replaced, keys and string values go through [scrubForLog];
     *  - an HTML/XML body is reduced to its length plus the S3-style `<Code>` or HTML `<title>` when present;
     *  - plain text (no markup) keeps a short [scrubForLog]ged prefix, so gateway errors such as
     *    "Request Entity Too Large" stay diagnosable;
     *  - the result is capped at [MAX_LOGGED_BODY_CHARS].
     */
    internal fun redactBodyForLog(body: String?, appToken: String? = null): String {
        if (body.isNullOrBlank()) return ""
        fun walk(value: Any?): Any? = when (value) {
            is org.json.JSONObject -> org.json.JSONObject().also { out ->
                for (key in value.keySet()) {
                    out.put(
                        scrubForLog(key, appToken),
                        if (SENSITIVE_JSON_KEY.containsMatchIn(key)) "<redacted>" else walk(value.opt(key)),
                    )
                }
            }
            is org.json.JSONArray -> org.json.JSONArray().also { out ->
                for (i in 0 until value.length()) out.put(walk(value.opt(i)))
            }
            is String -> scrubForLog(value, appToken)
            else -> value
        }
        val rendered = try {
            if (body.length > MAX_PARSED_BODY_CHARS) throw IllegalArgumentException("too large to parse")
            val trimmed = body.trimStart()
            val json: Any = if (trimmed.startsWith("[")) org.json.JSONArray(trimmed) else org.json.JSONObject(trimmed)
            walk(json).toString()
        } catch (e: Exception) {
            val code = XML_ERROR_CODE.find(body)?.groupValues?.get(1)
            val title = HTML_TITLE.find(body)?.groupValues?.get(1)?.trim()
            val plain = if ('<' !in body && '{' !in body) scrubForLog(body.trim(), appToken).take(MAX_PLAIN_TEXT_CHARS) else null
            "<non-JSON body, ${body.length} chars" +
                (if (code != null) ", code=$code" else "") +
                (if (title != null) ", title=${scrubForLog(title, appToken)}" else "") +
                (if (plain != null) ": $plain" else "") + ">"
        }
        return if (rendered.length > MAX_LOGGED_BODY_CHARS) rendered.take(MAX_LOGGED_BODY_CHARS) + "…" else rendered
    }

    /**
     * Log-safe projection of the createBuild JSON response. The full
     * response carries two presigned PUT URLs (`endpoint`,
     * `dependencies_upload_endpoint`) that grant anonymous arbitrary-
     * write access to known S3 keys for 7 days; logging them verbatim
     * is a leak vector via CI artifact stores / Slack / SaaS log
     * aggregators. Surface only what's useful for debugging: build_id,
     * status, presence flags for each presigned URL.
     */
    private fun redactedResponseSummary(payload: org.json.JSONObject): String =
        org.json.JSONObject().apply {
            put("build_id", payload.optString("build_id", ""))
            put("size_analysis_status", payload.optString("size_analysis_status", ""))
            put("has_artifact_endpoint", payload.optString("endpoint", "").isNotEmpty())
            put("has_dependencies_endpoint",
                payload.optString("dependencies_upload_endpoint", "").isNotEmpty())
        }.toString()

    /**
     * POST metadata to `/builds`, optionally followed by a PUT of the
     * artefact bytes when the server signed a presigned URL.
     *
     * The metadata POST runs whenever this method is invoked. The PUT
     * is conditional: when [requestArtifactUpload] is `true` the
     * server returns an `endpoint` URL and we stream [file] there;
     * when `false`, the response carries no `endpoint` and the
     * request is metadata-only (build-info path).
     *
     * @param file The AAB or APK file to upload (only consumed when
     *             the response includes a presigned URL).
     * @param json JSON metadata string. The caller is responsible for
     *             setting `request_artifact_upload` inside the body
     *             to match [requestArtifactUpload].
     * @param appToken The Bugsee app token.
     * @param endpoint The Bugsee API endpoint base URL.
     * @param requestArtifactUpload Whether the body has asked the
     *             server for a presigned PUT URL. When `false` the
     *             absence of `endpoint` in the response is success
     *             (build-info-only). When `true` it's an error.
     * @param logger Gradle logger.
     * @param debug Whether debug logging is enabled.
     * @return `false` when the artefact PUT (size-analysis path) did not complete; it is only logged
     *         here, so the caller can apply `failOnUploadError`. Registration failures throw.
     */
    fun uploadData(
        file: File,
        json: String,
        appToken: String,
        endpoint: String,
        requestArtifactUpload: Boolean,
        logger: Logger,
        debug: Boolean,
        dependenciesGzFile: File? = null,
        timingsGzFile: File? = null,
        // Build-info bundle (Phase D). When the registration response
        // carries `build_info_upload_endpoint` AND a CLI binary is
        // resolvable AND the escape hatch is off, deps + timings ship as
        // ONE zstd bundle via `bugsee-cli upload build-info` instead of
        // the two legacy gzip PUTs. All default to the no-bundle state so
        // existing callers / tests get the unchanged legacy behaviour.
        execOps: ExecOperations? = null,
        resolveCli: () -> File? = { null },
        depsJsonFile: File? = null,
        timingsJsonFile: File? = null,
        legacyBuildInfoGzip: Boolean = false,
        retryPolicy: HttpRetry.RetryPolicy = HttpRetry.RetryPolicy(),
    ): Boolean {
        if (debug) logger.warn("Bugsee: Starting bundle upload. Body: $json")

        val httpPost = HttpPost(ApiEndpoint.buildsUrl(endpoint, appToken))
        // Encode the JSON body as UTF-8 explicitly: the single-arg StringEntity
        // defaults to ISO-8859-1 (Apache HttpClient's default), which mangles
        // non-ASCII metadata (e.g. accented/CJK/emoji git branch names in
        // `branch`/`base_branch`) into mojibake or breaks the server's UTF-8
        // JSON parse. The chunked transport already does this correctly.
        val body = StringEntity(json, "UTF-8")
        body.contentType = BasicHeader(HTTP.CONTENT_TYPE, "application/json; charset=utf-8")
        httpPost.entity = body

        val requestConfig = RequestConfig.custom()
            .setConnectTimeout(CONNECT_TIMEOUT_MS)
            .setSocketTimeout(SOCKET_TIMEOUT_MS)
            .setConnectionRequestTimeout(CONNECT_TIMEOUT_MS)
            .build()

        val httpClient = HttpClients.custom()
            .useSystemProperties()
            .setDefaultRequestConfig(requestConfig)
            .setSSLHostnameVerifier(DefaultHostnameVerifier(null))
            .setRetryHandler(StandardHttpRequestRetryHandler())
            .build()

        return httpClient.use { client ->
            var artifactUploaded = true
            // The registration POST creates a record, so only the statuses that mean "not processed"
            // (429/502/503) are retried; see HttpRetry.
            val reply = HttpRetry.execute(client, httpPost, "bundle upload step 1", logger, retryPolicy, idempotent = false)
            val statusCode = reply.status

            // 2xx is success; some reverse proxies normalise to 201/204.
            // Anything outside that is a hard failure — surface it rather
            // than quietly returning and letting the Gradle task report
            // green while the backend never saw the build.
            if (statusCode !in 200..299) {
                throw RuntimeException("Bugsee bundle upload step 1 failed (status=$statusCode): ${redactBodyForLog(reply.body, appToken)}")
            }

            val contentText = reply.body
                ?: throw RuntimeException("Bugsee bundle upload step 1: no response body")
            // NEVER log `contentText` verbatim — the response contains
            // presigned PUT URLs that grant 7-day arbitrary-write
            // access to known S3 keys. See `redactedResponseSummary`.

            // Server may reply with XML (S3 or CDN) or HTML error page —
            // catch the parse failure so the user sees a meaningful
            // message instead of a stack trace.
            val responseBody = try {
                JSONObject(contentText)
            } catch (e: Exception) {
                throw RuntimeException("Bugsee bundle upload step 1: non-JSON response: ${redactBodyForLog(contentText, appToken)}")
            }
            val payload = ApiEndpoint.unwrapResult(responseBody)
            if (debug) logger.warn(
                "Bugsee: Bundle upload response (redacted): ${redactedResponseSummary(payload)}"
            )

            val presignedEndpoint = payload.optString("endpoint", "")

            // The server includes a second presigned URL when the
            // metadata POST carried `request_dependencies_upload: true`.
            // The two URLs are independent — each is sent only when
            // the caller asked for it, and a missing one is not a
            // hard error in itself (handled per-branch below).
            val depsPresignedEndpoint = payload.optString("dependencies_upload_endpoint", "")
            // A third independent presigned URL — the build-timings
            // detail blob. Same posture as the deps URL: sent only
            // when the POST body carried `request_timings_upload: true`,
            // PUT handled per-branch with its own best-effort wrap.
            val timingsPresignedEndpoint = payload.optString("timings_upload_endpoint", "")

            // Build-info-only path: no artefact `endpoint` is expected.
            // A deps-only upload still flows through here (no artefact
            // PUT, but possibly a deps PUT).
            if (!requestArtifactUpload) {
                // The server returns HTTP 2xx with an `{ ok:false,
                // error:{...} }` envelope on rejection (e.g. an invalid
                // app token → `ApplicationNotFoundError`). Without
                // inspecting it the task would report green while the
                // backend never created a build. Mirror the artefact
                // path's error handling so an invalid token / server
                // rejection fails the step instead of silently
                // succeeding.
                val error = responseBody.optJSONObject("error") ?: payload.optJSONObject("error")
                if (error != null) {
                    val errorType = error.optString("type", "")
                    if (errorType == "ApplicationNotFoundError") {
                        throw RuntimeException(
                            "Bugsee: App token is invalid: ${maskAppToken(appToken)}"
                        )
                    }
                    throw RuntimeException("Bugsee build-info upload failed: ${redactBodyForLog(error.toString(), appToken)}")
                }
                if (presignedEndpoint.isNotEmpty()) {
                    // Server returned a URL we didn't ask for. Treat
                    // as a server bug rather than a hard failure —
                    // we don't have the artefact ready and shouldn't
                    // upload one we weren't planning to.
                    logger.warn(
                        "Bugsee: build-info upload received an unexpected presigned URL — ignoring."
                    )
                }
                if (debug) logger.warn("Bugsee: Build-info upload complete.")
                // Falls through to the deps PUT below.
            } else {
                // Size-analysis path: presigned URL is required.
                if (presignedEndpoint.isEmpty()) {
                    val error = responseBody.optJSONObject("error") ?: payload.optJSONObject("error")
                    if (error != null) {
                        val errorType = error.optString("type", "")
                        if (errorType == "ApplicationNotFoundError") {
                            throw RuntimeException(
                                "Bugsee: App token is invalid: ${maskAppToken(appToken)}"
                            )
                        }
                        throw RuntimeException("Bugsee bundle upload failed: ${redactBodyForLog(error.toString(), appToken)}")
                    }
                    throw RuntimeException("Bugsee bundle upload failed: server returned no endpoint")
                }

                // Upload to presigned URL. Log path-only so the
                // signature query string (the actual credential)
                // never lands in CI logs.
                //
                // Wrapped in its own try/catch — independent of the
                // deps/timings PUTs below. A transient artefact-PUT
                // failure must not skip the subsequent best-effort
                // PUTs (deps/timings), and the KDoc on this method
                // states the per-PUT branches are independent.
                try {
                    if (debug) logger.warn(
                        "Bugsee: Uploading bundle to endpoint: ${redactPresignedUrl(presignedEndpoint)}"
                    )
                    val httpPut = HttpPut(presignedEndpoint)
                    httpPut.entity = FileEntity(file)
                    // A PUT to a fixed presigned URL is safe to repeat (FileEntity is repeatable). HttpRetry owns
                    // the retries, so it runs on a client without automatic retries (the shared one would
                    // multiply the attempts of a large body).
                    val putReply = HttpClients.custom()
                        .useSystemProperties()
                        .setDefaultRequestConfig(requestConfig)
                        .setSSLHostnameVerifier(DefaultHostnameVerifier(null))
                        .disableAutomaticRetries()
                        .build()
                        .use { putClient -> HttpRetry.execute(putClient, httpPut, "bundle upload step 2", logger, retryPolicy) }

                    if (putReply.status !in 200..299) {
                        artifactUploaded = false
                        logger.warn(
                            "Bugsee: bundle upload step 2 failed " +
                            "(status=${putReply.status}): ${redactBodyForLog(putReply.body, appToken)}"
                        )
                    } else if (debug) {
                        logger.warn("Bugsee: Bundle upload complete.")
                    }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: java.io.IOException) {
                    if (HttpRetry.isInterruption(e)) {
                        Thread.currentThread().interrupt()
                        throw e
                    }
                    artifactUploaded = false
                    logger.warn("Bugsee: bundle upload step 2 failed: ${scrubForLog(e.message ?: "", appToken)}")
                } catch (e: Exception) {
                    artifactUploaded = false
                    logger.warn("Bugsee: bundle upload step 2 failed: ${scrubForLog(e.message ?: "", appToken)}")
                }
            }

            // Auxiliary blobs — deps + timings — independent of each
            // other AND of the artefact PUT above. Each is a
            // best-effort PUT to a server-supplied presigned URL,
            // wrapped in its own try/catch so a transient failure
            // here cannot break a (successful) artefact upload, and
            // vice versa. The inline summaries live in the build doc
            // (deps_summary on the POST body; build_metadata.timings
            // inside the same body); these are the detail blobs the
            // viewer lazy-fetches.
            uploadBuildInfoComponents(
                client = client,
                buildInfoUploadEndpoint = payload.optString("build_info_upload_endpoint", ""),
                dependenciesUploadEndpoint = depsPresignedEndpoint,
                timingsUploadEndpoint = timingsPresignedEndpoint,
                execOps = execOps,
                resolveCli = resolveCli,
                depsJsonFile = depsJsonFile,
                timingsJsonFile = timingsJsonFile,
                dependenciesGzFile = dependenciesGzFile,
                timingsGzFile = timingsGzFile,
                legacyBuildInfoGzip = legacyBuildInfoGzip,
                logger = logger,
                debug = debug,
            )
            artifactUploaded
        }
    }

    /**
     * Ship the build-info components (deps + timings) by ONE of two routes:
     *
     *   - **Bundle (preferred)** — when the server signed a
     *     [buildInfoUploadEndpoint], the escape hatch is off, there's at
     *     least one raw JSON file, and a CLI binary resolves: shell to
     *     `bugsee-cli upload build-info --upload-url <endpoint>` (pre-signed
     *     mode), which packs the raw `dependencies.json` / `timings.json`
     *     into one zstd ZIP and PUTs it. The converged Phase-D path.
     *   - **Legacy per-blob (fallback)** — otherwise (no bundle endpoint /
     *     escape hatch / no CLI / ANY bundle failure): the two independent
     *     best-effort gzip PUTs to the separate presigned URLs, exactly as
     *     before this path existed.
     *
     * Fallback policy (best-effort enrichment): the legacy per-blob PUTs go
     * to DIFFERENT presigned URLs than the bundle, so they're an INDEPENDENT
     * upload mechanism — not "the same backend, same error" the way the
     * mapping CLI/Kotlin paths are. So we fall back to them on ANY bundle
     * failure (structural OR substantive), maximising the chance the
     * enrichment data still lands. A failed bundle (exit != 0) didn't store
     * anything, so there's no double-store risk.
     *
     * CLI resolution is LAZY: [resolveCli] is invoked only after the cheap
     * gate passes, so an org that isn't flagged on (no bundle endpoint in
     * the response) never pays the CLI auto-download. Shared between the
     * single-PUT and chunked paths so both produce the same wire behaviour.
     */
    @Suppress("LongParameterList")
    internal fun uploadBuildInfoComponents(
        client: org.apache.http.impl.client.CloseableHttpClient,
        buildInfoUploadEndpoint: String,
        dependenciesUploadEndpoint: String,
        timingsUploadEndpoint: String,
        execOps: ExecOperations?,
        resolveCli: () -> File?,
        depsJsonFile: File?,
        timingsJsonFile: File?,
        dependenciesGzFile: File?,
        timingsGzFile: File?,
        legacyBuildInfoGzip: Boolean,
        logger: Logger,
        debug: Boolean,
    ) {
        // A cancelled build (e.g. after a failed artifact PUT) must not start the auxiliary uploads.
        HttpRetry.throwIfInterrupted()
        if (shouldAttemptBundle(
                buildInfoUploadEndpoint = buildInfoUploadEndpoint,
                legacyBuildInfoGzip = legacyBuildInfoGzip,
                hasExec = execOps != null,
                hasAnyJson = depsJsonFile != null || timingsJsonFile != null,
            )
        ) {
            // Lazy: only download/resolve the CLI now that a bundle is
            // actually on offer (W3 — don't pay it on every soak build).
            val cliBinary = resolveCli()
            if (cliBinary != null && execOps != null) {
                val result = CliUploader.uploadBuildInfo(
                    execOps = execOps,
                    cliBinary = cliBinary,
                    uploadUrl = buildInfoUploadEndpoint,
                    depsJsonFile = depsJsonFile,
                    timingsJsonFile = timingsJsonFile,
                    logger = logger,
                    debug = debug,
                )
                if (result.success) {
                    if (debug) logger.warn("Bugsee: build-info bundle uploaded via bugsee-cli.")
                    return
                }
                // A cancelled build must not fall back to the legacy PUTs.
                HttpRetry.throwIfInterrupted()
                // Any failure → fall back to the independent legacy PUTs.
                logger.warn(
                    "Bugsee: build-info bundle upload failed " +
                        "(${result.fallbackReason ?: "exit ${result.exitCode}"}); " +
                        "falling back to legacy per-blob upload.",
                )
            } else {
                HttpRetry.throwIfInterrupted()
                logger.warn(
                    "Bugsee: build-info bundle offered but bugsee-cli could not be " +
                        "resolved; falling back to legacy per-blob upload.",
                )
            }
            // fall through to the legacy per-blob PUTs
        }

        uploadAuxiliaryBlob(client, "dependencies", dependenciesUploadEndpoint, dependenciesGzFile, logger, debug)
        uploadAuxiliaryBlob(client, "timings", timingsUploadEndpoint, timingsGzFile, logger, debug)
    }

    /**
     * Cheap gate for the build-info bundle path, evaluated BEFORE the CLI is
     * resolved (so a non-flagged org never pays the auto-download): the
     * server signed a bundle URL ([buildInfoUploadEndpoint] non-empty), the
     * escape hatch is off, an [ExecOperations] is available, and there's at
     * least one component to pack. Any miss → the legacy per-blob gzip PUTs.
     * Whether the CLI then actually resolves is handled by the caller (a
     * null resolve also falls back). Extracted (and `internal`) so the
     * gating contract is unit-testable without an exec / network round-trip.
     */
    internal fun shouldAttemptBundle(
        buildInfoUploadEndpoint: String,
        legacyBuildInfoGzip: Boolean,
        hasExec: Boolean,
        hasAnyJson: Boolean,
    ): Boolean =
        buildInfoUploadEndpoint.isNotEmpty() && !legacyBuildInfoGzip && hasExec && hasAnyJson

    /**
     * Best-effort PUT of an auxiliary blob (deps or timings gz) to a
     * server-supplied presigned URL. Shared between the single-PUT
     * and chunked-upload paths so both ingress flows produce the
     * same wire contract (and so a future blob type slots in with
     * one more call here, not a second copy of the block).
     *
     * Contract: independent of every other PUT in the upload flow.
     * A failure or absence here MUST NOT affect the caller; the
     * function logs and returns regardless of outcome. The caller is
     * responsible for keeping `client` alive across all calls.
     *
     * @param client an already-built http client to reuse (saves
     *   re-establishing the TLS connection pool per-blob).
     * @param label "dependencies" / "timings" — used verbatim in
     *   log messages so warning lines are greppable.
     * @param presignedUrl the server-returned PUT URL. Empty string
     *   means the server didn't ask us to upload — log + skip.
     * @param gzFile the gzipped blob to PUT. `null` means the
     *   collection step on the client side produced nothing — silent
     *   skip (a deps-collection-disabled run shouldn't WARN about a
     *   missing URL it never asked for).
     */
    internal fun uploadAuxiliaryBlob(
        client: org.apache.http.impl.client.CloseableHttpClient,
        label: String,
        presignedUrl: String,
        gzFile: File?,
        logger: Logger,
        debug: Boolean,
    ) {
        if (gzFile == null) return
        // Raw client.execute ignores the interrupt flag: stop before each legacy blob PUT.
        HttpRetry.throwIfInterrupted()
        if (presignedUrl.isEmpty()) {
            logger.warn(
                "Bugsee: $label blob ready but server did not return a presigned URL — skipping."
            )
            return
        }
        try {
            if (debug) logger.warn(
                "Bugsee: Uploading $label blob to endpoint: " +
                redactPresignedUrl(presignedUrl)
            )
            // Content-Type matches the server-side sign
            // (`application/octet-stream`) — anything else and SigV2
            // mismatches.
            val put = HttpPut(presignedUrl)
            val entity = FileEntity(gzFile)
            entity.contentType = BasicHeader(HTTP.CONTENT_TYPE, "application/octet-stream")
            put.entity = entity
            val resp = client.execute(put)
            if (resp.statusLine.statusCode !in 200..299) {
                val body = EntityUtils.toString(resp.entity, "utf-8")
                logger.warn(
                    "Bugsee: $label upload failed " +
                    "(status=${resp.statusLine.statusCode}): ${redactBodyForLog(body)}"
                )
            } else if (debug) {
                logger.warn("Bugsee: $label upload complete.")
            }
        } catch (e: java.io.IOException) {
            if (HttpRetry.isInterruption(e)) {
                Thread.currentThread().interrupt()
                throw e
            }
            logger.warn("Bugsee: $label upload failed: ${scrubForLog(e.message ?: "")}")
        } catch (e: Exception) {
            logger.warn("Bugsee: $label upload failed: ${scrubForLog(e.message ?: "")}")
        }
    }
}
