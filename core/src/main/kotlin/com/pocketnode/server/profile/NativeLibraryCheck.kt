package com.pocketnode.server.profile

private const val ELF_HEADER_MIN = 20
private const val EM_AARCH64 = 183

/**
 * Checks the first bytes of a file: ELF magic, 64-bit (EI_CLASS 2), little endian (EI_DATA 1)
 * and e_machine (offset 18, 16-bit little endian) = 183 (AArch64).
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
 * Takes only the last path component of an archive entry (prevents `../`) and returns it
 * if it names a harmless `.so` file, otherwise `null`.
 */
fun safeLibraryName(entryName: String): String? {
    val name = entryName.substringAfterLast('/').substringAfterLast('\\')
    if (name.length <= 3 || !name.endsWith(".so") || name.startsWith('.')) return null
    return name.takeIf { SAFE_CHARS.matches(it) }
}
