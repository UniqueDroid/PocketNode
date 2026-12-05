package com.pocketnode.server.admin

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Static checks of the web admin files under `src/main/resources/web/admin`: no broken or remote references,
 * no HTML injection sinks, a strict content security policy and a complete German/English dictionary.
 * Files in a `vendor` folder are third-party code and only checked for existing references.
 */
class WebAssetsTest {
    private val root = File("src/main/resources/web/admin").canonicalFile

    private fun files(): List<File> {
        assertTrue(root.isDirectory, "web admin folder missing: $root")
        return root.walkTopDown().filter { it.isFile && it.extension in TEXT_EXTENSIONS }.sortedBy { it.path }.toList()
    }

    private fun File.rel(): String = relativeTo(root).invariantSeparatorsPath

    private fun File.isVendor(): Boolean = rel().split('/').contains("vendor")

    private fun ownFiles() = files().filterNot { it.isVendor() }

    /** Text with block and line comments removed, so commented-out code neither hides nor fakes a finding. */
    private fun File.code(): String {
        val text = readText()
        return when (extension) {
            "js" -> text.replace(BLOCK_COMMENT, " ").lines().joinToString("\n") { it.replace(LINE_COMMENT, "") }
            "css" -> text.replace(BLOCK_COMMENT, " ")
            "html" -> text.replace(HTML_COMMENT, " ")
            else -> text
        }
    }

    private fun references(file: File): List<String> {
        val text = file.code()
        val patterns = when (file.extension) {
            "html" -> listOf(HTML_REF)
            "js" -> listOf(JS_IMPORT, JS_DYNAMIC_IMPORT)
            "css" -> listOf(CSS_URL)
            else -> emptyList()
        }
        return patterns.flatMap { p -> p.findAll(text).map { it.groupValues[1].trim() } }
            .filterNot { it.startsWith("#") || it.startsWith("data:") || it.isEmpty() }
    }

    @Test
    fun `every src, href and import in admin files exists`() {
        val index = File(root, "index.html")
        val indexRefs = references(index)
        assertTrue(indexRefs.any { it.endsWith(".js") }, "index.html loads no script: $indexRefs")
        assertTrue(indexRefs.any { it.endsWith(".css") }, "index.html loads no stylesheet: $indexRefs")
        val problems = mutableListOf<String>()
        for (file in files()) {
            for (ref in references(file)) {
                if (ref.startsWith("/") || ref.contains("//")) {
                    problems += "${file.rel()}: '$ref' is not a relative path"
                    continue
                }
                val target = File(file.parentFile, ref.substringBefore('?').substringBefore('#')).canonicalFile
                if (!target.path.startsWith(root.path + File.separator) || !target.isFile) {
                    problems += "${file.rel()}: '$ref' does not exist"
                }
            }
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `no remote url in admin files outside vendor`() {
        val problems = ownFiles().flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (REMOTE.containsMatchIn(line)) "${file.rel()}:${i + 1}: ${line.trim()}" else null
            }
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `web files never assign innerHTML outside the markdown module`() {
        val problems = ownFiles().filterNot { it.rel() == MARKDOWN_MODULE }.flatMap { file ->
            HTML_SINKS.findAll(file.code()).map { "${file.rel()}: ${it.value}" }.toList()
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `web files never use alert, confirm or prompt`() {
        val problems = ownFiles().filter { it.extension == "js" || it.extension == "html" }.flatMap { file ->
            BROWSER_DIALOGS.findAll(file.code()).map { "${file.rel()}: ${it.value}" }.toList()
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `index html sets a content security policy with default-src self`() {
        val html = File(root, "index.html").readText()
        val policy = CSP_META.find(html)?.groupValues?.get(1) ?: fail("index.html has no Content-Security-Policy meta tag")
        val directives = policy.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            .associate { d -> d.substringBefore(' ') to d.substringAfter(' ', "").trim() }
        assertEquals("'self'", directives["default-src"], policy)
        directives["script-src"]?.let { assertEquals("'self'", it, policy) }
        // Only this origin: no scheme or host sources (no http:, no other ports), data: and blob: only for images.
        for ((name, value) in directives) {
            val allowed = if (name == "img-src") setOf("'self'", "data:", "blob:") else setOf("'self'", "'none'")
            for (source in value.split(' ').filter { it.isNotEmpty() }) {
                assertTrue(source in allowed, "$name allows $source: $policy")
            }
        }
    }

    @Test
    fun `csp allows blob only for images`() {
        val html = File(root, "index.html").readText()
        val policy = CSP_META.find(html)?.groupValues?.get(1) ?: fail("index.html has no Content-Security-Policy meta tag")
        val directives = policy.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            .associate { d -> d.substringBefore(' ') to d.substringAfter(' ', "").trim().split(' ').filter { it.isNotEmpty() }.toSet() }
        // Chat thumbnails are object URLs of images kept in IndexedDB.
        assertEquals(setOf("'self'", "data:", "blob:"), directives["img-src"], policy)
        val others = directives.filterKeys { it != "img-src" }.filterValues { "blob:" in it }.keys
        assertEquals(emptySet(), others, "blob: outside img-src: $policy")
    }

    @Test
    fun `markdown module adds copy buttons without innerHTML outside the sanitizer`() {
        val code = File(root, MARKDOWN_MODULE).code()
        assertEquals(emptyList(), HTML_SINKS.findAll(code).map { it.value }.toList(), "HTML sinks in $MARKDOWN_MODULE")
        assertTrue(Regex("""import\s*\{[^}]*\bel\b[^}]*\bcopyText\b[^}]*}\s*from\s*'\./dom\.js'""").containsMatchIn(code), "el and copyText from dom.js")
        val sanitize = Regex("""DOMPurify\.sanitize\(""").find(code)?.range?.first ?: fail("no DOMPurify.sanitize call")
        val query = Regex("""querySelectorAll\(\s*'pre > code'\s*\)""").find(code)?.range?.first ?: fail("code blocks are not looked up")
        val button = Regex("""\bel\(\s*'button'""").find(code)?.range?.first ?: fail("copy button is not built with el()")
        assertTrue(sanitize < query, "code blocks are looked up after sanitizing")
        assertTrue(query < button, "the button is built for the sanitized code blocks")
        assertTrue(Regex("""copyText\(\s*\w+\.textContent\s*\)""").containsMatchIn(code), "copies the code's plain text")
        assertTrue(Regex("""\bt\(\s*'common\.copy'\s*\)""").containsMatchIn(code), "button label from the dictionary")
        assertTrue(Regex("""\bt\(\s*'code\.copied'\s*\)""").containsMatchIn(code), "confirmation from the dictionary")
        assertTrue(code.contains("2000"), "confirmation shows for 2 s")
    }

    @Test
    fun `image error codes have their own texts`() {
        val code = File(root, "js/i18n.js").code()
        for (errorCode in IMAGE_ERRORS) {
            assertTrue(Regex("""case\s+'$errorCode'\s*:""").containsMatchIn(code), "errorText has no case for $errorCode")
        }
    }

    @Test
    fun `chat images are downscaled to 1600 px and hashed without needing a secure origin`() {
        val images = File(root, "js/images.js")
        assertTrue(images.isFile, "js/images.js missing")
        val code = images.code()
        assertTrue(Regex("""\bMAX_SIDE\s*=\s*1600\b""").containsMatchIn(code), "MAX_SIDE = 1600")
        val sha = File(root, "js/sha256.js")
        assertTrue(sha.isFile, "js/sha256.js missing")
        // crypto.subtle is missing on plain http in the LAN, so a script fallback must exist.
        assertTrue(sha.code().contains("crypto?.subtle") || sha.code().contains("crypto.subtle"), "uses crypto.subtle when present")
        assertTrue(Regex("""export\s+function\s+sha256Bytes\b""").containsMatchIn(sha.code()), "pure script fallback")
        val store = File(root, "js/imageStore.js")
        assertTrue(store.isFile, "js/imageStore.js missing")
        assertTrue(Regex("""indexedDB\.open\(\s*'pocketnode'""").containsMatchIn(store.code()), "IndexedDB database pocketnode")
        assertTrue(store.code().contains("'images'"), "object store images")
    }

    @Test
    fun `pages show their own error texts, never the server's english message`() {
        // api.js builds ApiError from the answer; everything else must turn error codes into dictionary texts.
        val problems = ownFiles().filter { it.extension == "js" && it.rel() != "js/api.js" }.flatMap { file ->
            SERVER_MESSAGE.findAll(file.code()).map { "${file.rel()}: ${it.value}" }.toList()
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `index html has no inline script, style or event handler`() {
        val html = File(root, "index.html").code()
        val scripts = SCRIPT_TAG.findAll(html).toList()
        assertTrue(scripts.isNotEmpty(), "index.html has no script tag")
        for (s in scripts) {
            assertTrue(SRC_ATTR.containsMatchIn(s.groupValues[1]), "inline script: ${s.value}")
            assertTrue(s.groupValues[2].isBlank(), "script with body: ${s.value}")
        }
        assertTrue(!Regex("<style", RegexOption.IGNORE_CASE).containsMatchIn(html), "inline <style> block")
        assertEquals(emptyList(), INLINE_STYLE.findAll(html).map { it.value }.toList(), "inline style attributes")
        assertEquals(emptyList(), INLINE_HANDLER.findAll(html).map { it.value }.toList(), "inline event handlers")
    }

    @Test
    fun `every i18n key used exists in de and en`() {
        val dictionary = parseDictionary(File(root, "js/i18n.js").readLines())
        val de = dictionary["de"] ?: fail("no de dictionary")
        val en = dictionary["en"] ?: fail("no en dictionary")
        assertTrue(de.isNotEmpty(), "empty de dictionary")
        assertEquals(de.keys.sorted(), en.keys.sorted(), "de and en must have the same keys")
        for ((key, text) in de) {
            assertEquals(placeholders(text), placeholders(en.getValue(key)), "placeholders of '$key' differ")
        }

        val used = mutableSetOf<String>()
        val problems = mutableListOf<String>()
        for (file in ownFiles()) {
            val code = file.code()
            when (file.extension) {
                "html" -> I18N_ATTR.findAll(code).forEach { used += it.groupValues[1] }
                "js" -> T_CALL.findAll(code).forEach { call ->
                    val key = LITERAL_KEY.find(code, call.range.last + 1)?.takeIf { it.range.first == call.range.last + 1 }
                    if (key == null) problems += "${file.rel()}: t() without a literal key near '${code.substring(call.range.first).take(40)}'"
                    else used += key.groupValues[1]
                }
            }
        }
        assertTrue(used.isNotEmpty(), "no i18n key used anywhere")
        for (key in used.sorted()) {
            if (key !in de) problems += "'$key' missing in de"
            if (key !in en) problems += "'$key' missing in en"
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `vendor files match VERSIONS md checksums`() {
        val vendor = File(root, "vendor")
        val versions = File(vendor, "VERSIONS.md")
        assertTrue(versions.isFile, "vendor/VERSIONS.md missing")
        // Table rows: | file | package@version | file in the npm package | sha256 |
        val rows = versions.readLines().mapNotNull { VERSION_ROW.matchEntire(it.trim()) }
            .associate { it.groupValues[1] to Triple(it.groupValues[2], it.groupValues[3], it.groupValues[4]) }
        val onDisk = vendor.walkTopDown().filter { it.isFile && it != versions }
            .map { it.relativeTo(vendor).invariantSeparatorsPath }.toSortedSet()
        assertEquals(onDisk, rows.keys.toSortedSet(), "every vendored file is listed, every listed file exists")
        for ((path, row) in rows) {
            assertEquals(row.third, sha256(File(vendor, path).readBytes()), "sha256 of vendor/$path")
        }
        assertEquals(PINNED, rows.map { (path, row) -> path.substringBefore('/') to row.first }.toSet(), "pinned versions")
        for (folder in PINNED.map { it.first }) {
            assertTrue(File(vendor, "$folder/LICENSE").isFile, "vendor/$folder/LICENSE missing")
        }
    }

    @Test
    fun `markdown module shows raw html and images as text and sanitizes with DOMPurify`() {
        val code = File(root, MARKDOWN_MODULE).code()
        // marked: raw HTML and images go out escaped, never as markup.
        assertTrue(Regex("""\bhtml\s*\(\s*\{\s*text\s*}\s*\)\s*\{\s*return\s+escapeHtml\(\s*text\s*\)""").containsMatchIn(code), "html renderer override")
        assertTrue(Regex("""\bimage\s*\(\s*\{\s*text\s*}\s*\)\s*\{\s*return\s+escapeHtml\(\s*text\s*\)""").containsMatchIn(code), "image renderer override")
        assertTrue(code.contains(""".replaceAll('&', '&amp;')""") && code.contains(""".replaceAll('<', '&lt;')"""), "escapeHtml escapes & and <")
        // DOMPurify: the rendered HTML is sanitized into a fragment with the forbidden tags and attributes.
        assertTrue(Regex("""DOMPurify\.sanitize\(\s*markdown\.parse\(""").containsMatchIn(code), "DOMPurify.sanitize(markdown.parse(…))")
        assertTrue(Regex("""\bRETURN_DOM_FRAGMENT\s*:\s*true""").containsMatchIn(code), "RETURN_DOM_FRAGMENT: true")
        assertTrue(Regex("""\bALLOW_DATA_ATTR\s*:\s*false""").containsMatchIn(code), "ALLOW_DATA_ATTR: false")
        fun listOf(option: String): Set<String> {
            val body = Regex("""\b$option\s*:\s*\[([^\]]*)]""").find(code)?.groupValues?.get(1) ?: fail("$option missing")
            return Regex("""'([^']+)'""").findAll(body).map { it.groupValues[1] }.toSet()
        }
        val tags = listOf("FORBID_TAGS")
        for (tag in setOf("style", "iframe", "img", "form", "input", "button")) assertTrue(tag in tags, "FORBID_TAGS lacks $tag: $tags")
        val attributes = listOf("FORBID_ATTR")
        for (attribute in setOf("style", "ping")) assertTrue(attribute in attributes, "FORBID_ATTR lacks $attribute: $attributes")
        assertTrue(code.contains("""setAttribute('rel', 'noopener noreferrer')"""), "links get rel=noopener noreferrer")
    }

    @Test
    fun `chat page imports only local modules`() {
        val chat = File(root, "js/pages/chat.js")
        assertTrue(chat.isFile, "js/pages/chat.js missing")
        val problems = mutableListOf<String>()
        val seen = mutableSetOf<File>()
        val queue = ArrayDeque(listOf(chat.canonicalFile))
        while (queue.isNotEmpty()) {
            val file = queue.removeFirst()
            if (!seen.add(file)) continue
            val code = file.code()
            // Static and dynamic imports plus `new URL('…', import.meta.url)` (how the pdf.js worker is found).
            val refs = listOf(JS_IMPORT, JS_DYNAMIC_IMPORT, MODULE_URL).flatMap { p -> p.findAll(code).map { it.groupValues[1] } }
            for (ref in refs) {
                if (!ref.startsWith("./") && !ref.startsWith("../")) {
                    problems += "${file.rel()}: '$ref' is not a local module"
                    continue
                }
                val target = File(file.parentFile, ref).canonicalFile
                if (!target.path.startsWith(root.path + File.separator) || !target.isFile) {
                    problems += "${file.rel()}: '$ref' does not exist"
                } else if (!target.isVendor()) {
                    // Vendored modules are covered by their checksums; own modules are followed.
                    queue += target
                }
            }
        }
        assertTrue(seen.any { it.rel() == MARKDOWN_MODULE }, "chat page does not use $MARKDOWN_MODULE: ${seen.map { it.rel() }}")
        assertEquals(emptyList(), problems)
    }

    /** Reads `de: { 'key': 'text', … }` and `en: { … }` blocks: one entry per line, single-quoted key and text. */
    private fun parseDictionary(lines: List<String>): Map<String, Map<String, String>> {
        val result = mutableMapOf<String, MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        for (line in lines) {
            val start = LANG_START.matchEntire(line)
            val map = current
            when {
                start != null -> current = result.getOrPut(start.groupValues[1]) { mutableMapOf() }
                map == null -> Unit
                LANG_END.matches(line) -> current = null
                line.isBlank() || line.trimStart().startsWith("//") -> Unit
                else -> {
                    val entry = DICT_ENTRY.matchEntire(line) ?: fail("unreadable dictionary line: $line")
                    assertTrue(entry.groupValues[1] !in map, "duplicate key '${entry.groupValues[1]}'")
                    map[entry.groupValues[1]] = entry.groupValues[2]
                }
            }
        }
        return result
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun placeholders(text: String) = PLACEHOLDER.findAll(text).map { it.value }.toSortedSet()

    private companion object {
        val TEXT_EXTENSIONS = setOf("html", "css", "js", "mjs", "json", "svg", "txt")
        const val MARKDOWN_MODULE = "js/markdown.js"
        val IMAGE_ERRORS = listOf("too_many_images", "image_too_large", "unsupported_image", "images_not_supported", "internet_disabled", "image_download_failed", "image_not_allowed_here")

        val BLOCK_COMMENT = Regex("""/\*[\s\S]*?\*/""")

        /** A `//` comment: not inside a string (crude: not preceded by a quote or colon, as in `'http://'`). */
        val LINE_COMMENT = Regex("""(?<![:'"\\])//.*$""")
        val HTML_COMMENT = Regex("""<!--[\s\S]*?-->""")

        val HTML_REF = Regex("""\b(?:src|href)\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        val JS_IMPORT = Regex("""\bimport\s+(?:[^'";]*?\s+from\s+)?['"]([^'"]+)['"]""")
        val JS_DYNAMIC_IMPORT = Regex("""\bimport\(\s*['"]([^'"]+)['"]\s*\)""")
        val CSS_URL = Regex("""url\(\s*['"]?([^'")]+)['"]?\s*\)""")
        val MODULE_URL = Regex("""\bnew\s+URL\(\s*['"]([^'"]+)['"]\s*,\s*import\.meta\.url\s*\)""")

        /** `| file | package@version | file in the npm package | sha256 |` in vendor/VERSIONS.md. */
        val VERSION_ROW = Regex("""^\|\s*`?([\w./-]+)`?\s*\|\s*`?([\w.-]+@[\w.-]+)`?\s*\|\s*`?([\w./-]+)`?\s*\|\s*`?([0-9a-f]{64})`?\s*\|$""")
        val PINNED = setOf("marked" to "marked@15.0.12", "dompurify" to "dompurify@3.4.18", "pdfjs" to "pdfjs-dist@4.10.38")

        val REMOTE = Regex("""\b(?:https?|wss?)://""", RegexOption.IGNORE_CASE)
        val HTML_SINKS = Regex("""\.(?:inner|outer)HTML\s*\+?=(?!=)|\binsertAdjacentHTML\b|\bdocument\.write(?:ln)?\b|\bcreateContextualFragment\b""")
        val SERVER_MESSAGE = Regex("""\b(?:e|err|error)\??\.message\b""")
        val BROWSER_DIALOGS = Regex("""(?<![\w.$])(?:window\.)?(?:alert|confirm|prompt)\s*\(""")

        val CSP_META = Regex(
            """<meta\s+http-equiv\s*=\s*["']Content-Security-Policy["']\s+content\s*=\s*"([^"]+)"""",
            RegexOption.IGNORE_CASE,
        )
        val SCRIPT_TAG = Regex("""<script\b([^>]*)>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
        val SRC_ATTR = Regex("""\bsrc\s*=""", RegexOption.IGNORE_CASE)
        val INLINE_STYLE = Regex("""<[^>]*\sstyle\s*=[^>]*>""", RegexOption.IGNORE_CASE)
        val INLINE_HANDLER = Regex("""<[^>]*\son[a-z]+\s*=[^>]*>""", RegexOption.IGNORE_CASE)

        val LANG_START = Regex("""^\s*(de|en):\s*\{\s*$""")
        val LANG_END = Regex("""^\s*},?\s*$""")
        val DICT_ENTRY = Regex("""^\s*'([a-z0-9_.]+)':\s*'((?:[^'\\]|\\.)*)',\s*$""")
        val PLACEHOLDER = Regex("""\{[a-z_]+}""")
        val I18N_ATTR = Regex("""\bdata-i18n(?:-[a-z]+)?\s*=\s*"([^"]+)"""")

        /** A call of the translation function `t(`, not `x.t(`, `split(` or its own declaration. */
        val T_CALL = Regex("""(?<![\w.$])(?<!function )t\(""")
        val LITERAL_KEY = Regex("""\s*'([a-z0-9_.]+)'""")
    }
}
