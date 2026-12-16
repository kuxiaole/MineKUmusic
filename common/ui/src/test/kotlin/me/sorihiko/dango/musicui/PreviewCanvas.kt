package me.sorihiko.dango.musicui

import me.sorihiko.dango.gfx.*
import me.sorihiko.dango.ui.*
import me.sorihiko.dango.utils.Color
import java.awt.BasicStroke
import java.awt.Font
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.util.ArrayDeque

/** 用播放器本身的布局和命中区域做离屏回归测试。Java2D 近似绘制字形，不模拟 GPU 阴影。 */
internal class PreviewCanvas : GuiCanvas, Textures {
    val image = BufferedImage(1920, 1200, BufferedImage.TYPE_INT_ARGB)
    val labels = mutableListOf<Pair<String, LayoutBounds>>()
    val images = mutableListOf<LayoutBounds>()
    var qrBounds: LayoutBounds? = null
        private set
    private val g = image.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    }
    private val fonts = mutableMapOf<String, Font>()
    private val opacity = ArrayDeque<Float>().apply { push(1f) }
    private val matrices = ArrayDeque<AffineTransform>()
    private class Picture(val name: String, val art: BufferedImage) : Texture
    override fun upload(name: String, image: BufferedImage): Texture = Picture(name, image)
    override fun delete(texture: Texture) {}
    private fun font(file: String, size: Float) = fonts.getOrPut(file) {
        javaClass.getResourceAsStream("/assets/dangomusic/fonts/$file")!!.use { Font.createFont(Font.TRUETYPE_FONT, it) }
    }.deriveFont(size)
    private fun cjk(text: String, size: Float, style: Int): Font {
        val weight = if (style == 0) Font.PLAIN else Font.BOLD
        val face = Font("Microsoft YaHei UI", weight, 12)
        return (if (face.canDisplayUpTo(text) < 0) face else Font("Segoe UI Symbol", weight, 12)).deriveFont(size)
    }
    private fun width(font: Font, text: String) = font.getStringBounds(text, g.fontRenderContext).width.toFloat()
    private fun ink(c: Color) = java.awt.Color(c.r, c.g, c.b, (c.a * getOpacity()).coerceIn(0f, 1f))

    val gfx = Proxy.newProxyInstance(Gfx::class.java.classLoader, arrayOf(Gfx::class.java)) { _, method, args ->
        when (method.name) {
            "getTextures", "newCanvas" -> this
            "uiTextWidth" -> width(font(args[2] as String, args[1] as Float), args[0] as String)
            "cjkWidth" -> width(cjk(args[0] as String, args[1] as Float, args[2] as Int), args[0] as String)
            "cjkPreload" -> null
            "drawCjkRuns" -> {
                val scale = args[1] as Float
                pushScale(scale, scale, 1f)
                for (run in args[0] as List<*>) {
                    run as CjkRun
                    val type = cjk(run.s, run.size, run.style)
                    val x = if (run.centered) run.x - width(type, run.s) / 2 else run.x
                    val y = if (run.centered) run.y + run.size * 0.36f else run.y
                    run.clip?.let { g.clip = java.awt.geom.Rectangle2D.Float(it.x, it.y, it.width, it.height) }
                    label(run.s, x, y, type, Color(run.r, run.g, run.b, run.a))
                    noScissor()
                }
                popTransform()
            }
            else -> error("Unexpected rendering dependency: ${method.name}")
        }
    } as Gfx

    override fun begin(captureBackdrop: Boolean) {
        labels.clear()
        images.clear()
        qrBounds = null
    }
    override fun end() {
        check(matrices.isEmpty() && opacity.size == 1 && g.clip == null)
    }
    private fun label(text: String, x: Float, y: Float, font: Font, color: Color) {
        labels += text to LayoutBounds(x, y - font.size2D * 0.75f, width(font, text), font.size2D)
        g.font = font
        g.color = ink(color)
        g.drawString(text, x, y)
    }
    override fun drawText(text: String, x: Float, y: Float, style: FontStyle) =
        label(text, x, y, font(style.font, style.fontSize), style.color)
    override fun drawShape(bounds: LayoutBounds, style: ShapeStyle) {
        val shape = RoundRectangle2D.Float(bounds.x, bounds.y, bounds.width, bounds.height, style.radius * 2, style.radius * 2)
        g.color = ink(style.fillColor)
        g.fill(shape)
        if (style.borderWidth > 0) {
            g.stroke = BasicStroke(style.borderWidth)
            g.color = ink(style.borderColor)
            g.draw(shape)
        }
    }
    override fun drawGlass(bounds: LayoutBounds, style: GlassStyle) = drawShape(bounds, ShapeStyle(style.tint, style.radius))
    override fun drawImage(bounds: LayoutBounds, image: Texture) {
        images += bounds
        image as Picture
        if (image.name == "minekumusic_server_qr") qrBounds = bounds
        val art = image.art
        val at = AffineTransform.getTranslateInstance(bounds.x.toDouble(), bounds.y.toDouble())
        at.scale(bounds.width.toDouble() / art.width, bounds.height.toDouble() / art.height)
        g.drawImage(art, at, null)
    }
    override fun scissor(x: Int, y: Int, width: Int, height: Int) {
        val transform = g.transform
        g.transform = AffineTransform()
        g.setClip(x, image.height - y - height, width, height)
        g.transform = transform
    }
    override fun noScissor() { g.clip = null }
    override fun pushOpacity(value: Float) = opacity.push(value * getOpacity())
    override fun popOpacity() { opacity.pop() }
    override fun getOpacity() = opacity.peek()
    override fun popTransform() { g.transform = matrices.pop() }
    override fun pushTranslate(x: Float, y: Float, z: Float) {
        matrices.push(g.transform)
        g.translate(x.toDouble(), y.toDouble())
    }
    override fun pushScale(x: Float, y: Float, z: Float) {
        matrices.push(g.transform)
        g.scale(x.toDouble(), y.toDouble())
    }
    override fun pushRotate(angle: Float, x: Float, y: Float, z: Float) {
        matrices.push(g.transform)
        g.rotate(Math.toRadians(angle.toDouble()))
    }
}
