package com.pocketnode.server.models

import java.net.URI

const val MODEL_EXTENSION = ".litertlm"
private const val GIB = 1024L * 1024 * 1024

/** Nur der letzte Pfadbestandteil; ".." und Zeichen außerhalb [A-Za-z0-9._-] werden zu "_". */
fun sanitizeModelFileName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .replace(Regex("\\.{2,}"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')

/** Dateiname aus einer https-URL (ohne Query), oder null, wenn keine https-URL oder kein ".litertlm". */
fun modelFileNameFromUrl(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
    val name = sanitizeModelFileName(uri.path.orEmpty())
    return name.takeIf { it.endsWith(MODEL_EXTENSION, ignoreCase = true) && it.length > MODEL_EXTENSION.length }
}

/** true, wenn nach dem Download noch 1 GiB frei bleibt. Unbekannte Größe (−1) zählt als passend. */
fun hasSpaceFor(downloadBytes: Long, freeBytes: Long): Boolean =
    downloadBytes < 0 || freeBytes - downloadBytes >= GIB

/**
 * Hugging Face zeigt im Browser `…/blob/…`; das liefert eine Webseite. `…/resolve/…` liefert die Datei.
 * Andere Hosts bleiben unverändert.
 */
fun normalizeModelUrl(url: String): String {
    val trimmed = url.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
    if (!uri.host.orEmpty().equals("huggingface.co", ignoreCase = true)) return trimmed
    return trimmed.replaceFirst(Regex("^(https://[^/]+/[^/]+/[^/]+)/blob/"), "$1/resolve/")
}

/** true, wenn der Dateianfang wie eine Webseite aussieht (Fehlerseite, Login, falscher Link). */
fun looksLikeHtml(head: ByteArray): Boolean {
    val text = String(head, Charsets.UTF_8).trimStart('﻿', ' ', '\t', '\r', '\n').take(15).lowercase()
    return text.startsWith("<!doctype html") || text.startsWith("<html") || text.startsWith("<head") || text.startsWith("<!--")
}
