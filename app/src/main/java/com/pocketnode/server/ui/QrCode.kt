package com.pocketnode.server.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** QR code as a matrix, `true` = dark module. No border, error correction M. */
fun qrMatrix(text: String): Array<BooleanArray> {
    val bits = QRCodeWriter().encode(
        text,
        BarcodeFormat.QR_CODE,
        0,
        0,
        mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
    )
    return Array(bits.height) { y -> BooleanArray(bits.width) { x -> bits[x, y] } }
}

/** The QR code of [text], dark on white with a quiet zone of four modules (readable in the dark theme too). */
@Composable
fun QrCodeImage(text: String, modifier: Modifier = Modifier, size: Dp = 200.dp) {
    val matrix = remember(text) { qrMatrix(text) }
    Canvas(modifier.size(size)) {
        drawRect(Color.White)
        val modules = matrix.size + 2 * QUIET_ZONE
        val cell = this.size.width / modules
        for (y in matrix.indices) for (x in matrix[y].indices) {
            if (matrix[y][x]) drawRect(Color.Black, Offset((x + QUIET_ZONE) * cell, (y + QUIET_ZONE) * cell), Size(cell, cell))
        }
    }
}

private const val QUIET_ZONE = 4
