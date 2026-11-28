package app.toque.media

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Lecture des documents « image/pwg-raster » (PWG 5102.4) envoyés par le service d'impression des
 * téléphones Android (lib_wprint n'envoie pas de PDF) : chaque page devient une image réduite.
 */
object PwgRaster {
    private const val HEADER = 1796

    /** Pages du document, réduites pour que le plus grand côté fasse au plus [max] pixels ; [limit] pages au plus. */
    fun pages(data: ByteArray, max: Int = 1568, limit: Int = 12): List<ByteArray> {
        if (data.size < 4 || String(data, 0, 4, Charsets.US_ASCII) != "RaS2") throw IOException("pas un raster PWG")
        var pos = 4
        val out = ArrayList<ByteArray>()
        while (pos + HEADER <= data.size && out.size < limit) {
            val h = pos
            val width = int(data, h + 372)
            val height = int(data, h + 376)
            val bpc = int(data, h + 384)
            val bpp = int(data, h + 388)
            val bpl = int(data, h + 392)
            val space = int(data, h + 400)
            pos += HEADER
            if (width <= 0 || height <= 0 || bpc != 8 || (bpp != 8 && bpp != 24 && bpp != 32) || bpl != width * bpp / 8)
                throw IOException("raster non pris en charge ($width×$height, $bpp bits)")
            val px = bpp / 8
            val white = if (space == 3 || space == 6) 0.toByte() else 0xFF.toByte() // espaces « noir » (K, CMYK) : 0 = blanc
            var step = 1
            while (maxOf(width, height) / step > max) step++
            val ow = width / step
            val oh = height / step
            val pixels = IntArray(ow * oh)
            val line = ByteArray(bpl)
            var y = 0
            while (y < height) {
                if (pos >= data.size) throw IOException("raster tronqué")
                val repeat = (data[pos++].toInt() and 0xFF) + 1
                var x = 0
                while (x < width) {
                    val b = data[pos++].toInt() and 0xFF
                    when {
                        b == 0x80 -> { java.util.Arrays.fill(line, x * px, bpl, white); x = width }
                        b < 0x80 -> {
                            val n = minOf(b + 1, width - x)
                            for (i in 0 until n) System.arraycopy(data, pos, line, (x + i) * px, px)
                            pos += px; x += n
                        }
                        else -> {
                            val n = minOf(257 - b, width - x)
                            System.arraycopy(data, pos, line, x * px, n * px)
                            pos += n * px; x += n
                        }
                    }
                }
                for (r in 0 until repeat) {
                    val yy = y + r
                    if (yy >= height) break
                    if (yy % step == 0 && yy / step < oh) {
                        val row = (yy / step) * ow
                        for (ox in 0 until ow) {
                            val i = ox * step * px
                            pixels[row + ox] = when (px) {
                                1 -> { val g = gray(line[i], space); (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
                                3 -> (0xFF shl 24) or ((line[i].toInt() and 0xFF) shl 16) or ((line[i + 1].toInt() and 0xFF) shl 8) or (line[i + 2].toInt() and 0xFF)
                                else -> cmyk(line, i)
                            }
                        }
                    }
                }
                y += repeat
            }
            val bmp = Bitmap.createBitmap(pixels, ow, oh, Bitmap.Config.ARGB_8888)
            val jpg = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, jpg)
            bmp.recycle()
            out += jpg.toByteArray()
        }
        if (out.isEmpty()) throw IOException("aucune page")
        return out
    }

    private fun gray(b: Byte, space: Int): Int {
        val v = b.toInt() and 0xFF
        return if (space == 3) 255 - v else v
    }

    private fun cmyk(l: ByteArray, i: Int): Int {
        val k = l[i + 3].toInt() and 0xFF
        fun ch(v: Byte) = 255 - minOf(255, (v.toInt() and 0xFF) + k)
        return (0xFF shl 24) or (ch(l[i]) shl 16) or (ch(l[i + 1]) shl 8) or ch(l[i + 2])
    }

    private fun int(d: ByteArray, o: Int) =
        ((d[o].toInt() and 0xFF) shl 24) or ((d[o + 1].toInt() and 0xFF) shl 16) or ((d[o + 2].toInt() and 0xFF) shl 8) or (d[o + 3].toInt() and 0xFF)
}
