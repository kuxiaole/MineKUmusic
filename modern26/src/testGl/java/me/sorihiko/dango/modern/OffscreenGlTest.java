package me.sorihiko.dango.modern;

import com.mojang.blaze3d.systems.RenderSystem;
import org.junit.Test;
import org.lwjgl.sdl.SDL_Event;
import java.nio.ByteOrder;

import static org.junit.Assert.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.sdl.SDLEvents.*;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLVideo.*;

/** Opt-in with -PtestOffscreenGl on a desktop. Exercises the GL half of the Vulkan bridge. */
public class OffscreenGlTest {
    @Test
    public void hiddenWindowDoesNotResizeTheGameAndCanvasSurvivesResize() throws Exception {
        var offscreen = McCompat.class.getDeclaredField("offscreenGl");
        offscreen.setAccessible(true);
        // 26.3's GlStateManager checks the calling thread even for an offscreen context.
        if (!RenderSystem.isOnRenderThread()) RenderSystem.initRenderThread();
        assertTrue(SDL_Init(SDL_INIT_VIDEO));
        try (var event = SDL_Event.calloc()) {
            // A queued resize for the game must survive creation of the hidden window.
            event.window().type(SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED).windowID(12345).data1(1280).data2(720);
            assertTrue(SDL_PushEvent(event));
            assertTrue(OffscreenGl.INSTANCE.create());
            int hidden = SDL_GetWindowID(SDL_GL_GetCurrentWindow());
            boolean keptResize = false;
            while (SDL_PollEvent(event)) {
                if (event.type() != SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED) continue;
                assertNotEquals(hidden, event.window().windowID());
                if (event.window().windowID() == 12345) keptResize = true;
            }
            assertTrue(keptResize);

            offscreen.setBoolean(null, true);
            var canvas = new GlCanvas();
            for (int w : new int[]{71, 384, 127}) {
                int h = w / 2 + 7;
                canvas.ensure(w, h);
                canvas.begin();
                assertEquals(canvas.getFramebuffer(), glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING));
                // A translucent patch outside the hidden 16x16 window, over transparent black.
                glEnable(GL_SCISSOR_TEST);
                glScissor(w - 4, h - 4, 4, 4);
                glClearBufferfv(GL_COLOR, 0, new float[]{128f / 255, 0, 64f / 255, 128f / 255});
                glDisable(GL_SCISSOR_TEST);
                var pixels = canvas.readBack().order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(0, pixels.getInt(0));
                assertEquals(0x80400080, pixels.getInt(w * h * 4 - 4));
                int id = Gl.INSTANCE.genTexture();
                Gl.INSTANCE.deleteTexture(id);
                assertFalse(glIsTexture(id));
                assertEquals(GL_NO_ERROR, glGetError());
            }
        } finally {
            offscreen.setBoolean(null, false);
            SDL_Quit();
        }
    }
}
