package me.sorihiko.dango.modern;

import com.google.gson.JsonObject;
import io.netty.buffer.Unpooled;
import me.sorihiko.dango.protocol.MusicProtocol;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import java.io.InputStream;
import java.util.*;
import java.util.stream.Stream;
import static org.junit.Assert.*;

/** Checks real game bytecode and valid synthetic music frames without starting Minecraft. */
public class ClientCompatibilityTest {
    private final String loader = System.getProperty("minekumusic.test.loader");

    @Test @SuppressWarnings("unchecked")
    public void payloadCodecPreservesTheServerPluginWireFormat() throws Exception {
        Class<?> payload = Class.forName("me.sorihiko.dango." + loader + ".ServerMusicPayload");
        var codec = (StreamCodec<RegistryFriendlyByteBuf, Object>) payload.getField("CODEC").get(null);
        JsonObject body = new JsonObject();
        body.addProperty("chatJoin", true);
        byte[] frame = MusicProtocol.frames(MusicProtocol.message("hello", "synthetic-compatibility-request", body)).getFirst();
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            codec.encode(buffer, payload.getConstructor(byte[].class).newInstance((Object) frame));
            byte[] encoded = new byte[buffer.readableBytes()];
            buffer.getBytes(0, encoded);
            assertArrayEquals("Plugin messages must not acquire a loader-specific length prefix", frame, encoded);
            assertArrayEquals(frame, (byte[]) payload.getMethod("bytes").invoke(codec.decode(buffer)));
            assertEquals(0, buffer.readableBytes());
        } finally { buffer.release(); }
    }

    @Test
    public void renderMixinHooksExistInTheTargetGame() throws Exception {
        ClassNode mixin = bytecode("me/sorihiko/dango/" + loader + "/mixin/GameRendererMixin");
        ClassNode game = bytecode("net/minecraft/client/renderer/GameRenderer");
        int checked = 0;
        for (MethodNode method : mixin.methods) {
            List<AnnotationNode> annotations = new ArrayList<>();
            if (method.visibleAnnotations != null) annotations.addAll(method.visibleAnnotations);
            if (method.invisibleAnnotations != null) annotations.addAll(method.invisibleAnnotations);
            for (AnnotationNode inject : annotations) {
                boolean projection = inject.desc.equals("Lorg/spongepowered/asm/mixin/injection/ModifyArg;");
                if (!projection && !inject.desc.equals("Lorg/spongepowered/asm/mixin/injection/Inject;")) continue;
                List<?> targets = (List<?>) value(inject, "method");
                List<MethodNode> methods = game.methods.stream().filter(m -> targets.contains(m.name) || targets.contains(m.name + m.desc)).toList();
                assertFalse("Missing game method for " + method.name, methods.isEmpty());
                // ModifyArg has a single @At, whereas Inject has an array of them.
                Object points = value(inject, "at");
                for (Object annotation : points instanceof List<?> list ? list : List.of(points)) {
                    AnnotationNode at = (AnnotationNode) annotation;
                    if (!"INVOKE".equals(value(at, "value"))) continue;
                    String target = (String) value(at, "target");
                    String shift = at.values.contains("shift") ? ((String[]) value(at, "shift"))[1] : "NONE";
                    if (target.contains("/LevelRenderer;")) assertEquals("AFTER", shift);
                    if (target.contains("/GuiRenderer;")) assertEquals("NONE", shift);
                    boolean found = methods.stream().flatMap(m -> Stream.of(m.instructions.toArray()))
                            .filter(node -> node instanceof MethodInsnNode).map(node -> (MethodInsnNode) node)
                            .anyMatch(call -> target.equals("L" + call.owner + ";" + call.name + call.desc));
                    assertTrue("Missing render injection target: " + target, found);
                    checked++;
                }
            }
        }
        // Both loaders capture projection and render before GUI. Fabric also hooks the world pass.
        assertEquals("Unexpected number of render hooks", loader.equals("fabric") ? 3 : 2, checked);
    }

    @Test
    public void hudAndDanceHooksMatchTargetGameSignatures() throws Exception {
        String hud = "26.1.2".equals(System.getProperty("minekumusic.test.minecraft")) ? "Gui" : "Hud";
        Map<String, String> targets = Map.of(
                hud + "Mixin", "net/minecraft/client/gui/" + hud,
                "ScreenMixin", "net/minecraft/client/gui/screens/Screen",
                "LivingEntityRendererMixin", "net/minecraft/client/renderer/entity/LivingEntityRenderer");
        for (var entry : targets.entrySet()) {
            ClassNode mixin = bytecode("me/sorihiko/dango/" + loader + "/mixin/" + entry.getKey());
            ClassNode game = bytecode(entry.getValue());
            int checked = 0;
            for (MethodNode method : mixin.methods) {
                if (method.visibleAnnotations == null) continue;
                for (AnnotationNode inject : method.visibleAnnotations) {
                    if (!inject.desc.equals("Lorg/spongepowered/asm/mixin/injection/Inject;")) continue;
                    List<?> names = (List<?>) value(inject, "method");
                    AnnotationNode at = (AnnotationNode) ((List<?>) value(inject, "at")).getFirst();
                    assertEquals("Unexpected injection point in " + entry.getKey(), "TAIL", value(at, "value"));
                    String descriptor = method.desc.replace("Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;", "");
                    assertTrue("Missing injection signature for " + entry.getKey(),
                            game.methods.stream().anyMatch(m -> names.contains(m.name) && m.desc.equals(descriptor)));
                    checked++;
                }
            }
            assertEquals("Expected one verified hook in " + entry.getKey(), 1, checked);
        }
    }

    @Test
    public void vanillaMusicHoldHooksMatchTheGameAndPreserveOtherSounds() throws Exception {
        if (loader.equals("fabric")) {
            ClassNode game = bytecode("net/minecraft/client/sounds/MusicManager");
            ClassNode mixin = bytecode("me/sorihiko/dango/fabric/mixin/MusicManagerMixin");
            int hooks = 0;
            for (MethodNode method : mixin.methods) {
                if (method.visibleAnnotations == null) continue;
                for (AnnotationNode inject : method.visibleAnnotations) {
                    if (!inject.desc.equals("Lorg/spongepowered/asm/mixin/injection/Inject;")) continue;
                    List<?> names = (List<?>) value(inject, "method");
                    assertTrue(game.methods.stream().anyMatch(m -> names.contains(m.name) && m.desc.equals("()V")));
                    assertEquals(Boolean.TRUE, value(inject, "cancellable"));
                    hooks++;
                }
            }
            assertEquals(1, hooks);
        } else {
            Class<?> soundType = Class.forName("net.minecraft.client.resources.sounds.SoundInstance");
            Class<?> engineType = Class.forName("net.minecraft.client.sounds.SoundEngine");
            Class<?> eventType = Class.forName("net.neoforged.neoforge.client.event.sound.PlaySoundEvent");
            Class<?> entrypoint = Class.forName("me.sorihiko.dango.neoforge.DangoMusicNeoForge");
            var handler = entrypoint.getDeclaredMethod("onPlaySound", eventType);
            handler.setAccessible(true);
            try {
                for (boolean held : new boolean[]{false, true}) {
                    me.sorihiko.dango.platform.VanillaMusicHold.active = held;
                    for (var source : net.minecraft.sounds.SoundSource.values()) {
                        Object sound = java.lang.reflect.Proxy.newProxyInstance(soundType.getClassLoader(), new Class<?>[]{soundType},
                                (proxy, method, args) -> switch (method.getName()) {
                                    case "getSource" -> source;
                                    case "getIdentifier" -> net.minecraft.resources.Identifier.fromNamespaceAndPath("minekumusic", "fixture");
                                    default -> null;
                                });
                        Object event = eventType.getConstructor(engineType, soundType).newInstance(null, sound);
                        handler.invoke(null, event);
                        Object result = eventType.getMethod("getSound").invoke(event);
                        if (held && source == net.minecraft.sounds.SoundSource.MUSIC) assertNull(result);
                        else assertSame(sound, result);
                    }
                }
            } finally { me.sorihiko.dango.platform.VanillaMusicHold.active = false; }
        }
    }

    private static Object value(AnnotationNode annotation, String name) {
        for (int i = 0; i < annotation.values.size(); i += 2)
            if (name.equals(annotation.values.get(i))) return annotation.values.get(i + 1);
        throw new AssertionError("Missing annotation value: " + name);
    }
    private static ClassNode bytecode(String name) throws Exception {
        try (InputStream input = ClientCompatibilityTest.class.getClassLoader().getResourceAsStream(name + ".class")) {
            assertNotNull("Missing class: " + name, input);
            ClassNode node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            return node;
        }
    }
}
