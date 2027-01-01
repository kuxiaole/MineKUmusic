package me.sorihiko.dango.modern

import com.mojang.blaze3d.systems.RenderSystem
import java.nio.ByteBuffer
import me.sorihiko.dango.DangoLogger
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.texture.AbstractTexture
import net.minecraft.resources.Identifier
import org.joml.Vector4f
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL30

/**
 * Vulkan 时和原版打交道的部分：
 * - 世界画完后我们画的歌词 / Song card / 灵动岛放在 [world] 这一层，原版画 HUD 时先把它贴上（在 HUD 下面）；
 * - 玻璃的背景（[scene]）：在游戏里时把原版画好的画面读回来（晚一帧，模糊之后看不出来），在主菜单时自己画全景。
 */
internal object VulkanBridge {
    private val mc: Minecraft get() = Minecraft.getInstance()

    val world = ScreenLayer("world_layer")
    val scene = GlCanvas()

    private var worldDraws = 0

    /** 世界画完：开始往 [world] 上画 */
    fun beginWorld() {
        val window = mc.window
        updateScene()
        world.beginOffscreen(window.width, window.height)
        worldDraws = Imm.draws
        Gl.premultipliedTarget = true
    }

    /** 画完：有东西才读回、交给原版；顺便为下一帧的玻璃读一份游戏画面 */
    fun endWorld() {
        Gl.premultipliedTarget = false
        world.endOffscreen(Imm.draws != worldDraws)
        if (OffscreenHints.glassUsed) requestScene()
        OffscreenHints.glassUsed = false
    }

    // ------------------------------------------------------------ 玻璃背景：游戏画面

    private var readBuffer: GpuBuffer? = null
    private var readW = 0
    private var readH = 0
    @Volatile private var pending = false
    @Volatile private var fresh = false
    private var copied: ByteBuffer? = null
    private var copiedW = 0
    private var copiedH = 0

    /** 让原版把画好的画面拷一份到内存（拷完时回调，下一帧再用） */
    private fun requestScene() {
        if (pending) return
        val tex = mc.gameRenderer.mainRenderTarget().getColorTexture() ?: return
        val w = tex.getWidth(0)
        val h = tex.getHeight(0)
        if (w <= 0 || h <= 0) return
        if (readBuffer == null || readW != w || readH != h) {
            readBuffer?.close()
            readBuffer = RenderSystem.getDevice().createBuffer(
                { "Dango Music scene readback" }, GpuBuffer.USAGE_COPY_DST or GpuBuffer.USAGE_MAP_READ, w.toLong() * h * 4,
            )
            readW = w
            readH = h
        }
        val buffer = readBuffer!!
        pending = true
        RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(tex, buffer, 0L, {
            try {
                buffer.map(true, false).use { view ->
                    val src = view.data()
                    var dst = copied
                    if (dst == null || dst.capacity() < w * h * 4) dst = BufferUtils.createByteBuffer(w * h * 4).also { copied = it }
                    // 原版（Vulkan）拷出来的行序和 OpenGL 的贴图一样（从最下面一行开始），直接放
                    src.limit(w * h * 4).position(0)
                    dst.clear()
                    dst.put(src)
                    dst.clear()
                    copiedW = w
                    copiedH = h
                    fresh = true
                }
            } catch (t: Throwable) {
                DangoLogger.warn("Dango Music: reading the game image failed: {}", t.toString())
            } finally {
                pending = false
            }
        }, 0)
    }

    /** 读回来的游戏画面写进 [scene] */
    private fun updateScene() {
        if (!fresh) return
        val data = copied ?: return
        scene.ensure(copiedW, copiedH)
        data.position(0).limit(copiedW * copiedH * 4)
        scene.write(data)
        fresh = false
    }

    // ------------------------------------------------------------ 玻璃背景：主菜单全景

    private var panoramaFaces: List<ModernTexture>? = null
    private var panoramaOverlay: ModernTexture? = null
    private var panoramaLoaded = false

    /** 读一张资源图（资源包也会生效），返回 (ABGR 像素, 宽, 高) */
    private fun readImage(id: Identifier): Triple<IntArray, Int, Int>? = try {
        mc.resourceManager.getResource(id).orElse(null)?.open()?.use { stream ->
            val img = javax.imageio.ImageIO.read(stream) ?: return@use null
            val w = img.width
            val h = img.height
            val argb = img.getRGB(0, 0, w, h, null, 0, w)
            // ARGB → ABGR（交换红和蓝）
            for (i in argb.indices) {
                val c = argb[i]
                argb[i] = (c and 0xFF00FF00.toInt()) or ((c and 0xFF) shl 16) or ((c shr 16) and 0xFF)
            }
            Triple(argb, w, h)
        }
    } catch (t: Throwable) {
        DangoLogger.warn("Dango Music: cannot load {}: {}", id, t.toString())
        null
    }

    private fun loadImage(path: String): ModernTexture? =
        readImage(Identifier.withDefaultNamespace(path))?.let { (pixels, w, h) -> GlCanvas.texture(w, h, pixels) }

    // ------------------------------------------------------------ 像素字

    private var pixelFont: PixelFont? = null
    private var pixelFontLoaded = false

    /** 原版点阵字（第一次用时按原版字体定义建好） */
    fun pixelFont(): PixelFont? {
        if (pixelFontLoaded) return pixelFont
        pixelFontLoaded = true
        pixelFont = try {
            val json = mc.resourceManager.getResource(Identifier.withDefaultNamespace("font/include/default.json")).orElse(null)
                ?.open()?.use { it.readBytes().toString(Charsets.UTF_8) }
            if (json == null) null else PixelFont.load(json) { file ->
                val id = Identifier.parse(file)
                readImage(Identifier.fromNamespaceAndPath(id.namespace, "textures/" + id.path))
            }
        } catch (t: Throwable) {
            DangoLogger.warn("Dango Music: cannot load the pixel font: {}", t.toString())
            null
        }
        return pixelFont
    }

    /** 主菜单：在 [scene] 上画全景（[advance] 时让全景接着转；原版自己在画全景时不要推进，免得转两倍快） */
    fun drawPanoramaScene(advance: Boolean) {
        if (!panoramaLoaded) {
            panoramaLoaded = true
            val faces = (0 until 6).mapNotNull { loadImage("textures/gui/title/background/panorama_$it.png") }
            panoramaFaces = if (faces.size == 6) faces else null
            panoramaOverlay = loadImage("textures/gui/title/background/panorama_overlay.png")
        }
        val faces = panoramaFaces ?: return
        val window = mc.window
        scene.ensure(window.width, window.height)
        val spin = MenuPanoramaRotation.advance(mc.gameRenderer.panorama(),
            if (advance) mc.deltaTracker.realtimeDeltaTicks else 0f, mc.options.panoramaSpeed().get())
        val state = GlState()
        try {
            scene.begin()
            GlPanorama.draw(faces, panoramaOverlay, 10f, spin, scene.width, scene.height)
        } finally {
            state.restore()
        }
    }

    /** 我们的播放器在主菜单打开时：先在 [scene] 上画全景，再整张拷到当前要画的地方当背景 */
    fun drawMenuBackdrop() {
        val target = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING)
        drawPanoramaScene(true)
        if (scene.framebuffer == 0) return
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, scene.framebuffer)
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target)
        GL30.glBlitFramebuffer(0, 0, scene.width, scene.height, 0, 0, scene.width, scene.height, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST)
        McCompat.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, scene.framebuffer)
        McCompat.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target)
    }

    /** 我们的界面开始画之前：准备好玻璃背景 */
    fun prepareScreenScene() {
        if (mc.level == null) drawPanoramaScene(false) else updateScene()
    }
}

/**
 * 原版界面是"先收集要画什么、最后统一画"：收集的时候（extractRenderState）还不能画。
 * 所以收集时只交一张"和窗口一样大的贴图"给原版；等原版开始画界面之前（[McCompat.beforeGui]），
 * 再把我们的界面画到这张贴图上，原版随后按顺序把它贴出来，就在 HUD 上面了。
 *
 * 选 Vulkan 时，原版的贴图在 Vulkan 那边：我们画到自己 OpenGL 环境里的 [canvas] 上，画完读回内存，再写进原版的贴图。
 */
internal class ScreenLayer(path: String) {
    private val id = Identifier.fromNamespaceAndPath("dangomusic", path)
    private var texture: LayerTexture? = null
    private var framebuffer = 0
    private val canvas = GlCanvas()
    private var width = 0
    private var height = 0
    private val transparent = floatArrayOf(0f, 0f, 0f, 0f)
    /** 贴图里现在有没有东西（没有就不交给原版；Vulkan 下也不用每帧读回） */
    var hasContent = false
        private set
    private var state: GlState? = null

    private class LayerTexture(w: Int, h: Int) : AbstractTexture() {
        init {
            val device = RenderSystem.getDevice()
            val t: GpuTexture = device.createTexture(
                "MineKU Music screen",
                GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_RENDER_ATTACHMENT or GpuTexture.USAGE_COPY_DST,
                GpuFormat.RGBA8_UNORM, w, h, 1, 1,
            )
            texture = t
            textureView = device.createTextureView(t)
            sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        }

        val glId: Int get() = (texture as GlTexture).glId()
        val gpuTexture: GpuTexture get() = texture!!
    }

    private fun ensure(w: Int, h: Int) {
        if (w == width && h == height && texture != null) return
        val manager = Minecraft.getInstance().textureManager
        if (texture != null) manager.release(id)
        val t = LayerTexture(w, h)
        manager.register(id, t)
        texture = t
        hasContent = false

        if (McCompat.offscreenGl) {
            canvas.ensure(w, h)
        } else {
            if (framebuffer == 0) framebuffer = GL30.glGenFramebuffers()
            val previous = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING)
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer)
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, t.glId, 0)
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previous)
        }
        width = w
        height = h
    }

    /** 收集阶段：把整张贴图作为一个界面元素交给原版（一个像素对一个像素；OpenGL 贴图从下往上存，v 反过来取） */
    fun submit(graphics: GuiGraphicsExtractor) {
        val window = Minecraft.getInstance().window
        val w = window.width
        val h = window.height
        if (w <= 0 || h <= 0) return
        ensure(w, h)
        val pose = graphics.pose()
        pose.pushMatrix()
        val s = 1f / window.guiScale
        pose.scale(s, s)
        graphics.blit(RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA, id, 0, 0, 0f, 1f, w, h, 1, -1, 1, 1, -1)
        pose.popMatrix()
    }

    /** 原版画界面之前：把我们的界面画到贴图上 */
    fun render(block: () -> Unit) {
        val window = Minecraft.getInstance().window
        val w = window.width
        val h = window.height
        if (w <= 0 || h <= 0) return
        if (McCompat.offscreenGl) {
            VulkanBridge.prepareScreenScene()
            beginOffscreen(w, h)
            val draws = Imm.draws
            try {
                Gl.premultipliedTarget = true
                block()
            } finally {
                Gl.premultipliedTarget = false
                endOffscreen(Imm.draws != draws)
            }
            return
        }
        ensure(w, h)

        val state = GlState()
        try {
            // 读：主画面（玻璃要模糊的背景从这里抓）；写：我们的透明贴图
            McCompat.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, McCompat.mainFramebuffer())
            McCompat.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, framebuffer)
            Gl.viewport(0, 0, w, h)
            Gl.scissor(false)
            Gl.colorMask(true, true, true, true)
            GL30.glClearBufferfv(GL11.GL_COLOR, 0, transparent)
            Gl.premultipliedTarget = true
            val draws = Imm.draws
            block()
            hasContent = Imm.draws != draws
        } finally {
            Gl.premultipliedTarget = false
            state.restore()
        }
    }

    /** Vulkan：开始往我们自己的画布上画（读：玻璃背景；写：画布） */
    fun beginOffscreen(w: Int, h: Int) {
        ensure(w, h)
        state = GlState()
        McCompat.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, McCompat.mainFramebuffer())
        canvas.begin()
    }

    /** Vulkan：画完。画了东西就读回来写进原版的贴图；这次没画、上次画了，就把原版的贴图清空一次 */
    fun endOffscreen(drewSomething: Boolean) {
        try {
            val t = texture ?: return
            if (drewSomething) {
                val pixels = canvas.readBack()
                RenderSystem.getDevice().createCommandEncoder().writeToTexture(t.gpuTexture, pixels, 0, 0, 0, 0, width, height)
                hasContent = true
            } else if (hasContent) {
                RenderSystem.getDevice().createCommandEncoder().clearColorTexture(t.gpuTexture, Vector4f(0f, 0f, 0f, 0f))
                hasContent = false
            }
        } finally {
            state?.restore()
            state = null
        }
    }
}
