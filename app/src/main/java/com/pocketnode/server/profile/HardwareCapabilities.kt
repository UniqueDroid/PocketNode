package com.pocketnode.server.profile

import java.io.File

/**
 * Erkennt, welche Beschleuniger das Gerät anbietet: GPU über die OpenCL-Bibliothek des Herstellers,
 * NPU über Bibliotheken im NPU-Ordner der App.
 */
class HardwareCapabilities(
    private val npuDir: File,
    private val vendorLibDirs: List<File> = listOf(File("/vendor/lib64"), File("/system/vendor/lib64")),
) {
    fun gpuAvailable(): Boolean =
        vendorLibDirs.any { dir -> GPU_LIBRARIES.any { File(dir, it).exists() } }

    fun npuAvailable(): Boolean =
        npuDir.listFiles()?.any { it.isFile && it.name.endsWith(".so") } == true

    private companion object {
        val GPU_LIBRARIES = listOf("libOpenCL.so", "libOpenCL-pixel.so")
    }
}
