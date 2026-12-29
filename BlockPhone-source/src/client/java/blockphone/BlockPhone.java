package blockphone;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class BlockPhone implements ClientModInitializer {
    static final Identifier VIDEO = Identifier.fromNamespaceAndPath("blockphone", "video");
    static final int W = 240, H = 135;
    final Properties config = new Properties();
    final Path dir = FabricLoader.getInstance().getConfigDir().resolve("blockphone");
    final ExecutorService sender = Executors.newSingleThreadExecutor();
    final ExecutorService speaker = Executors.newSingleThreadExecutor();
    volatile Socket socket;
    volatile DataOutputStream out;
    volatile String peer;
    volatile boolean frameBusy;
    volatile Thread music;
    boolean camera = true, location = false;
    String theirLocation = "";
    final Deque<String> texts = new ArrayDeque<>();
    DynamicTexture texture;
    int ticks;
    SourceDataLine line;
    float lineRate;
    int lineChannels;

    @Override
    public void onInitializeClient() {
        load();
        ClientCommandRegistrationCallback.EVENT.register((d, reg) -> {
            d.register(literal("number").then(literal("set").then(word("number", n -> {
                if (!n.matches("\\d{3,15}")) { say("Use 3 to 15 digits."); return; }
                config.setProperty("number", n); save(); disconnect(); connect(null); }))));
            d.register(literal("phone")
                .then(literal("server").then(argument("address", StringArgumentType.greedyString()).executes(c -> {
                    config.setProperty("server", StringArgumentType.getString(c, "address").trim()); save(); disconnect(); return 1; })))
                .then(literal("password").then(word("password", p -> { config.setProperty("password", p); save(); })))
                .then(literal("connect").executes(c -> { disconnect(); connect(null); return 1; })));
            d.register(literal("call").then(word("who", who -> connect(() -> send("CALL", who)))));
            d.register(literal("accept").executes(c -> { send("ACCEPT", ""); return 1; }));
            d.register(literal("decline").executes(c -> { send("HANGUP", ""); return 1; }));
            d.register(literal("hangup").executes(c -> { send("HANGUP", ""); return 1; }));
            d.register(literal("text").then(argument("message", StringArgumentType.greedyString()).executes(c -> {
                String m = StringArgumentType.getString(c, "message");
                if (peer == null) say("You're not in a call."); else { send("TEXT", m); addText("You: " + m); }
                return 1; })));
            d.register(literal("music")
                .then(literal("stop").executes(c -> { stopMusic(); return 1; }))
                .then(literal("play").then(argument("file", StringArgumentType.greedyString()).executes(c -> {
                    playMusic(StringArgumentType.getString(c, "file")); return 1; }))));
            d.register(literal("camera").executes(c -> { camera = !camera; say("Camera " + (camera ? "on" : "off")); return 1; }));
            d.register(literal("location").executes(c -> { location = !location; if (!location) send("LOC", "");
                say("Sharing coordinates: " + (location ? "on" : "off")); return 1; }));
            d.register(literal("selfie").executes(c -> { Minecraft mc = Minecraft.getInstance();
                mc.options.setCameraType(mc.options.getCameraType() == CameraType.FIRST_PERSON ? CameraType.THIRD_PERSON_FRONT : CameraType.FIRST_PERSON); return 1; }));
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        HudElementRegistry.addLast(VIDEO, (g, delta) -> {
            if (peer == null) return;
            var font = Minecraft.getInstance().font;
            int x = g.guiWidth() - 164, y = 8;
            g.fill(x - 4, y - 4, x + 160, y + 116, 0xCC101018);
            if (texture != null) g.blit(RenderPipelines.GUI_TEXTURED, VIDEO, x, y, 0, 0, 156, 88, W, H, W, H);
            else g.drawString(font, "Camera off", x + 50, y + 40, 0xFFAAAAAA, true);
            g.drawString(font, peer, x, y + 92, 0xFFFFFFFF, true);
            g.drawString(font, theirLocation, x, y + 103, 0xFF88DDFF, true);
            if (!texts.isEmpty()) {
                int ty = y + 116;
                g.fill(x - 4, ty, x + 160, ty + texts.size() * 10 + 4, 0xCC101018);
                for (String t : texts) { g.drawString(font, t, x, ty + 2, 0xFFFFFFFF, true); ty += 10; }
            }
        });
    }

    com.mojang.brigadier.builder.RequiredArgumentBuilder<net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource, String> word(String name, Consumer<String> run) {
        return argument(name, StringArgumentType.string()).executes(c -> { run.accept(StringArgumentType.getString(c, name)); return 1; });
    }

    // Wraps long messages and keeps the newest 6 lines
    void addText(String message) {
        var font = Minecraft.getInstance().font;
        while (!message.isEmpty()) {
            String part = font.plainSubstrByWidth(message, 156);
            if (part.isEmpty()) break;
            texts.addLast(part);
            message = message.substring(part.length());
        }
        while (texts.size() > 6) texts.removeFirst();
    }

    void load() {
        try { Files.createDirectories(dir.resolve("music"));
            Path f = dir.resolve("phone.properties");
            if (Files.exists(f)) try (var r = Files.newBufferedReader(f)) { config.load(r); }
        } catch (IOException e) { e.printStackTrace(); }
    }
    void save() {
        try (var w = Files.newBufferedWriter(dir.resolve("phone.properties"))) { config.store(w, "BlockPhone"); say("Saved."); }
        catch (IOException e) { say("Couldn't save settings."); }
    }
    void say(String s) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> { if (mc.player != null) mc.player.displayClientMessage(Component.literal("§b[Phone]§r " + s), false); });
    }

    // Relay address is "host" or "host:port"
    void connect(Runnable then) {
        if (socket != null && !socket.isClosed() && out != null) { if (then != null) then.run(); return; }
        String name = Minecraft.getInstance().getUser().getName();
        sender.execute(() -> {
            try {
                String[] a = config.getProperty("server", "localhost:25599").split(":");
                Socket s = new Socket(a[0], a.length > 1 ? Integer.parseInt(a[1]) : 25599);
                DataOutputStream o = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                o.writeUTF(config.getProperty("password", "")); o.writeUTF(name);
                o.writeUTF(config.getProperty("number", "")); o.flush();
                socket = s; out = o;
                new Thread(() -> receive(s), "phone-receive").start();
                if (then != null) then.run();
            } catch (Exception e) { say("Can't reach the relay."); }
        });
    }
    void disconnect() {
        stopMusic();
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        socket = null; out = null; peer = null;
    }
    void send(String type, String s) { send(type, s.getBytes(StandardCharsets.UTF_8)); }
    void send(String type, byte[] data) {
        sender.execute(() -> {
            DataOutputStream o = out;
            if (o == null) return;
            try { o.writeUTF(type); o.writeInt(data.length); o.write(data); o.flush(); }
            catch (IOException e) { say("Connection lost."); disconnect(); }
        });
    }

    void receive(Socket s) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (true) {
                String type = in.readUTF();
                int n = in.readInt(); if (n < 0 || n > 300000) break;
                byte[] d = in.readNBytes(n);
                if (type.equals("AUDIO")) { speaker.execute(() -> play(d)); continue; }
                if (type.equals("FRAME")) {
                    if (n == 0) { Minecraft.getInstance().execute(this::clearVideo); continue; }
                    BufferedImage img = ImageIO.read(new ByteArrayInputStream(d));
                    if (img != null && img.getWidth() == W && img.getHeight() == H) Minecraft.getInstance().execute(() -> show(img));
                    continue;
                }
                String text = new String(d, StandardCharsets.UTF_8);
                Minecraft.getInstance().execute(() -> {
                    switch (type) {
                        case "RING" -> say(text + " is calling! Type /accept or /decline");
                        case "START" -> { peer = text; theirLocation = ""; texts.clear(); clearVideo(); say("Call with " + text + " started."); }
                        case "END" -> { peer = null; stopMusic(); clearVideo(); say("Call ended."); }
                        case "TEXT" -> addText(peer + ": " + text);
                        case "LOC" -> theirLocation = text;
                        case "INFO" -> say(text);
                    }
                });
            }
        } catch (IOException ignored) {}
        if (socket == s) { say("Phone disconnected."); disconnect(); }
    }

    void tick(Minecraft mc) {
        if (peer == null || mc.player == null) return;
        ticks++;
        if (location && ticks % 20 == 0) send("LOC", mc.player.getBlockX() + " " + mc.player.getBlockY() + " " + mc.player.getBlockZ());
        if (!camera && ticks % 20 == 0) send("FRAME", new byte[0]);
        if (!camera || frameBusy || ticks % 2 != 0) return;
        frameBusy = true;
        Screenshot.takeScreenshot(mc.getMainRenderTarget(), shot -> {
            BufferedImage small = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
            try (shot) {
                for (int y = 0; y < H; y++)
                    for (int x = 0; x < W; x++)
                        small.setRGB(x, y, shot.getPixel(x * shot.getWidth() / W, y * shot.getHeight() / H));
            }
            sender.execute(() -> {
                try {
                    var bytes = new ByteArrayOutputStream();
                    ImageIO.write(small, "jpg", bytes);
                    if (camera && peer != null) send("FRAME", bytes.toByteArray());
                } catch (IOException ignored) {}
                sender.execute(() -> frameBusy = false);
            });
        });
    }

    void show(BufferedImage img) {
        if (peer == null) return;
        NativeImage ni = new NativeImage(W, H, false);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) ni.setPixel(x, y, img.getRGB(x, y));
        if (texture == null) {
            texture = new DynamicTexture(() -> "blockphone video", ni);
            Minecraft.getInstance().getTextureManager().register(VIDEO, texture);
        } else texture.setPixels(ni);
        texture.upload();
    }
    void clearVideo() {
        if (texture != null) { Minecraft.getInstance().getTextureManager().release(VIDEO); texture = null; }
    }

    // Audio packet: int sampleRate, int channels, then 16-bit little-endian PCM
    void play(byte[] d) {
        if (d.length <= 8 || peer == null) return;
        ByteBuffer b = ByteBuffer.wrap(d);
        float rate = b.getInt(); int channels = b.getInt();
        try {
            if (line == null || rate != lineRate || channels != lineChannels) {
                if (line != null) line.close();
                AudioFormat f = new AudioFormat(rate, 16, channels, true, false);
                line = AudioSystem.getSourceDataLine(f);
                line.open(f); line.start(); lineRate = rate; lineChannels = channels;
            }
            line.write(d, 8, (d.length - 8) / (2 * channels) * (2 * channels));
        } catch (Exception e) { say("Couldn't play their music."); }
    }

    void playMusic(String file) {
        if (peer == null) { say("Start a call first."); return; }
        Path path = dir.resolve("music").resolve(file);
        if (!Files.isRegularFile(path)) { say("Not found in config/blockphone/music: " + file); return; }
        stopMusic();
        Thread t = new Thread(() -> {
            try (AudioInputStream in = AudioSystem.getAudioInputStream(path.toFile())) {
                AudioFormat f = in.getFormat();
                if (f.getSampleSizeInBits() != 16 || f.isBigEndian() || f.getChannels() > 2) { say("Use a 16-bit WAV file."); return; }
                byte[] chunk = new byte[(int) (f.getFrameRate() / 10) * f.getFrameSize()];
                long next = System.currentTimeMillis();
                int n;
                while (peer != null && !Thread.currentThread().isInterrupted() && (n = in.readNBytes(chunk, 0, chunk.length)) > 0) {
                    byte[] packet = ByteBuffer.allocate(8 + n).putInt((int) f.getSampleRate()).putInt(f.getChannels()).put(chunk, 0, n).array();
                    send("AUDIO", packet);
                    speaker.execute(() -> play(packet)); // you hear it too
                    next += 100;
                    Thread.sleep(Math.max(0, next - System.currentTimeMillis()));
                }
            } catch (InterruptedException ignored) {
            } catch (Exception e) { say("Couldn't play that file."); }
        }, "phone-music");
        music = t; t.start();
        say("Playing " + file);
    }
    void stopMusic() { Thread t = music; if (t != null) t.interrupt(); }
}
