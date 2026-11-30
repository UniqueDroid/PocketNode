package com.pocketnode.server.profile

private const val ELF_HEADER_MIN = 20
private const val EM_AARCH64 = 183

/**
 * Prüft die ersten Bytes einer Datei: ELF-Magie, 64 Bit (EI_CLASS 2), Little Endian (EI_DATA 1)
 * und e_machine (Offset 18, 16 Bit little endian) = 183 (AArch64).
 */
fun isArm64Elf(header: ByteArray): Boolean {
    if (header.size < ELF_HEADER_MIN) return false
    if (header[0] != 0x7F.toByte() || header[1] != 'E'.code.toByte() ||
        header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
    ) {
        return false
    }
    if (header[4].toInt() != 2 || header[5].toInt() != 1) return false
    val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
    return machine == EM_AARCH64
}

private val SAFE_CHARS = Regex("[A-Za-z0-9._+-]+")

/**
 * Nimmt nur den letzten Pfadteil eines Archiv-Eintrags (verhindert `../`) und liefert ihn zurück,
 * wenn er eine harmlose `.so`-Datei benennt, sonst `null`.
 */
fun safeLibraryName(entryName: String): String? {
    val name = entryName.substringAfterLast('/').substringAfterLast('\\')
    if (name.length <= 3 || !name.endsWith(".so") || name.startsWith('.')) return null
    return name.takeIf { SAFE_CHARS.matches(it) }
}
