package com.pocketnode.server.profile

import java.io.File

/**
 * Detects which accelerators the device offers: GPU via the manufacturer's OpenCL library,
 * NPU via libraries in the NPU folder of the app.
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
