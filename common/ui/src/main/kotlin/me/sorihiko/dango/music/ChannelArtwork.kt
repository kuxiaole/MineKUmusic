package me.sorihiko.dango.music

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/** 以 256 为画布单位，唱盘使用矢量曲线，唱标和闪光保留整格像素。 */
internal object ChannelArtwork {
    private val ink = Color(0x181824)
    private val ivory = Color(0xfff2d7)
    private val coral = Color(0xff5268)
    private val cherry = Color(0xc12d50)
    private val heart = arrayOf(
        ".###...###.", "#####.#####", "###########", "###########", ".#########.",
        "..#######..", "...#####...", "....###....", ".....#....."
    )

    fun render(disc: Boolean): BufferedImage {
        val size = if (disc) 256 else 512
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (disc) {
                g.translate(size / 2, size / 2)
                g.scale(size / 184.0, size / 184.0)
                g.record()
            } else {
                g.scale(2.0, 2.0)
                g.color = coral
                g.fillRoundRect(0, 0, 256, 256, 31, 31)
                g.color = cherry
                g.fillOval(21, 40, 184, 184)
                g.translate(112, 126)
                g.record()
                g.translate(-112, -126)
                g.arm()
                g.color = ivory
                g.spark(28, 34, 4)
                g.spark(51, 19, 2)
                g.spark(207, 211, 3)
                g.spark(226, 197, 2)
                g.color = ink
                g.fillRoundRect(18, 225, 38, 12, 12, 12)
                g.color = ivory
                g.fillOval(21, 228, 6, 6)
                g.fillRect(35, 230, 15, 2)
            }
        } finally {
            g.dispose()
        }
        return image
    }

    private fun Graphics2D.record() {
        color = ink
        fillOval(-92, -92, 184, 184)
        color = Color(0x39394c)
        for (angle in intArrayOf(114, 294)) {
            fillArc(-88, -88, 176, 176, angle, 26)
            fillArc(-88, -88, 176, 176, angle + 31, 6)
        }
        stroke = BasicStroke(1.3f)
        color = Color(0x59596d)
        for (r in intArrayOf(44, 49, 61, 66, 78, 83)) drawOval(-r, -r, r * 2, r * 2)
        color = ivory
        fillOval(-38, -38, 76, 76)
        color = coral
        heart.forEachIndexed { y, row ->
            row.forEachIndexed { x, c -> if (c == '#') fillRect(x * 4 - 22, y * 4 - 17, 4, 4) }
        }
        color = ivory
        fillRect(-14, -9, 4, 4)
    }

    private fun Graphics2D.spark(x: Int, y: Int, unit: Int) {
        fillRect(x - unit, y - 4 * unit, 2 * unit, 8 * unit)
        fillRect(x - 4 * unit, y - unit, 8 * unit, 2 * unit)
        fillRect(x - 2 * unit, y - 2 * unit, 4 * unit, 4 * unit)
    }

    private fun Graphics2D.arm() {
        color = ink
        fillOval(199, 22, 36, 36)
        val xs = intArrayOf(217, 226, 196)
        val ys = intArrayOf(40, 127, 164)
        for (width in intArrayOf(12, 6)) {
            color = if (width == 12) ink else ivory
            stroke = BasicStroke(width.toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            drawPolyline(xs, ys, xs.size)
        }
        fillOval(207, 30, 20, 20)
        color = ink
        fillOval(212, 35, 10, 10)
        translate(194, 167)
        rotate(0.68)
        fillRoundRect(-11, -14, 22, 33, 6, 6)
        color = ivory
        fillRoundRect(-8, -11, 16, 27, 3, 3)
        color = ink
        fillRect(-5, 5, 10, 3)
        rotate(-0.68)
        translate(-194, -167)
    }
}
