package com.pocketnode.server.models

import java.net.URI

const val MODEL_EXTENSION = ".litertlm"
private const val GIB = 1024L * 1024 * 1024

/** Only the last path component; ".." and characters outside [A-Za-z0-9._-] become "_". */
fun sanitizeModelFileName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .replace(Regex("\\.{2,}"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')

/** File name from an https URL (without query), or null if it is not an https URL or not ".litertlm". */
fun modelFileNameFromUrl(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
    val name = sanitizeModelFileName(uri.path.orEmpty())
    return name.takeIf { it.endsWith(MODEL_EXTENSION, ignoreCase = true) && it.length > MODEL_EXTENSION.length }
}

/** true if 1 GiB is still free after the download. Unknown size (−1) counts as fitting. */
fun hasSpaceFor(downloadBytes: Long, freeBytes: Long): Boolean =
    downloadBytes < 0 || freeBytes - downloadBytes >= GIB

/**
 * Hugging Face shows `…/blob/…` in the browser; that returns a web page. `…/resolve/…` returns the file.
 * Other hosts stay unchanged.
 */
fun normalizeModelUrl(url: String): String {
    val trimmed = url.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
    if (!uri.host.orEmpty().equals("huggingface.co", ignoreCase = true)) return trimmed
    return trimmed.replaceFirst(Regex("^(https://[^/]+/[^/]+/[^/]+)/blob/"), "$1/resolve/")
}

/** true if the start of the file looks like a web page (error page, login, wrong link). */
fun looksLikeHtml(head: ByteArray): Boolean {
    val text = String(head, Charsets.UTF_8).trimStart('﻿', ' ', '\t', '\r', '\n').take(15).lowercase()
    return text.startsWith("<!doctype html") || text.startsWith("<html") || text.startsWith("<head") || text.startsWith("<!--")
}
