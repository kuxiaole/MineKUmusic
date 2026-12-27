package me.sorihiko.dango.server;

import com.google.gson.JsonObject;
import me.sorihiko.dango.music.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Kugou web QR login; the confirmed session is saved by MusicServer's account committer. */
final class KugouQrLogin implements ProviderQrLogin {
    private static final String MODULUS = "B1B1EC76A1BBDBF0D18E8CD9A87E53FA3881E2F004C67C9DDA2CA677DBEFA3D61DF8463FE12D84FF4B4699E02C9D41CAB917F5A8FB9E35580C4BDF97763A0420A476295D763EE10174E6F9EBF7DF8A77BA5B20CDA4EE705DEF5BBA3C88567B9656E52C9CD5CD95CA735FF2D25F762B133273EEEB7B4F3EA8B6DA29040F3B67CD";
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private final Path directory;
    private volatile boolean closed;

    KugouQrLogin(Path directory) { this.directory = directory; }

    @Override public void close() { closed = true; }

    @Override public NativeAccount run(Observer observer) {
        String device = KugouAccount.device(directory);
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        JsonObject created = webGet("https://login-user.kugou.com/v2/qrcode", Map.of(
                "clientver", "1000", "type", "1", "plat", "4",
                "qrcode_txt", "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=1014&"), device, cookies);
        if (MusicProtocol.number(created, "status", 0) != 1L) throw new IllegalStateException("QR creation failed");
        JsonObject qr = object(created, "data");
        String key = qr == null ? "" : MusicProtocol.string(qr, "qrcode", "");
        String image = qr == null ? "" : MusicProtocol.string(qr, "qrcode_img", "");
        if (key.isEmpty() || !image.startsWith("data:image/png;base64,")) throw new IllegalStateException("Missing QR response");
        ensure(observer);
        observer.image(Base64.getDecoder().decode(image.substring(image.indexOf(',') + 1)));
        observer.state("waiting");
        long deadline = System.currentTimeMillis() + 180_000L;
        while (observer.active() && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(2000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException("cancelled"); }
            ensure(observer);
            JsonObject poll = webGet("https://login-user.kugou.com/v2/get_userinfo_qrcode", Map.of(
                    "clientver", "1000", "plat", "4", "qrcode", key), device, cookies);
            if (MusicProtocol.number(poll, "status", 0) != 1L) continue;
            JsonObject state = object(poll, "data");
            if (state == null) continue;
            long status = MusicProtocol.number(state, "status", 0);
            if (status == 1L) { observer.state("waiting"); continue; }
            if (status == 2L) { observer.state("scanned"); continue; }
            if (status != 4L) break;
            JsonObject info = object(state, "userinfo");
            if (info == null) info = object(state, "user_info");
            if (info == null) info = state;
            String userId = firstNonEmpty(MusicProtocol.string(info, "userid", ""), MusicProtocol.string(state, "userid", ""));
            String token = firstNonEmpty(MusicProtocol.string(info, "token", ""), MusicProtocol.string(state, "token", ""));
            if (userId.isEmpty() || token.isEmpty()) throw new IllegalStateException("Missing Kugou login user");
            ensure(observer);
            observer.state("verifying");
            JsonObject exchanged = tokenLogin(userId, token, device, cookies);
            JsonObject account = object(exchanged, "data");
            String webToken = CookieValues.cookie(cookies, "t");
            if (webToken.isEmpty() && account != null) webToken = MusicProtocol.string(account, "token", "");
            if (webToken.isEmpty()) throw new IllegalStateException("Missing Kugou web session");
            String webId = firstNonEmpty(CookieValues.cookie(cookies, "KugooID"), userId);
            String nickname = account == null ? "" : MusicProtocol.string(account, "nickname", "");
            if (nickname.isEmpty()) nickname = MusicProtocol.string(info, "nickname", "");
            String avatar = account == null ? "" : MusicProtocol.string(account, "pic", "");
            if (avatar.isEmpty()) avatar = MusicProtocol.string(info, "pic", "");
            ensure(observer);
            return new NativeAccount(MusicSource.KUGOU, webId, nickname, webToken, device, cookies, 2, avatar, false, null);
        }
        throw new CancellationException("expired");
    }

    private JsonObject webGet(String base, Map<String, String> values, String device, CookieManager cookies) {
        String url = KugouProtocol.webSignedUrl(base, values, device, "", System.currentTimeMillis());
        return AuthHttp.INSTANCE.request(MusicSource.KUGOU, url, cookies).json();
    }

    private JsonObject tokenLogin(String userId, String token, String device, CookieManager cookies) {
        long now = System.currentTimeMillis();
        SecureRandom random = new SecureRandom();
        StringBuilder keyBuilder = new StringBuilder();
        for (int i = 0; i < 16; i++) keyBuilder.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        String key = keyBuilder.toString(), encrypted;
        try {
            String digest = hexLower(MessageDigest.getInstance("MD5").digest(key.getBytes(StandardCharsets.US_ASCII)));
            byte[] keyBytes = digest.getBytes(StandardCharsets.US_ASCII);
            byte[] iv = digest.substring(digest.length() - 16).getBytes(StandardCharsets.US_ASCII);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            JsonObject payload = new JsonObject(); payload.addProperty("token", token);
            encrypted = hexLower(cipher.doFinal(payload.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException("Kugou login encryption failed"); }
        JsonObject meta = new JsonObject(); meta.addProperty("clienttime_ms", now); meta.addProperty("key", key);
        byte[] metaBytes = meta.toString().getBytes(StandardCharsets.US_ASCII), block = new byte[128];
        System.arraycopy(metaBytes, 0, block, 0, metaBytes.length);
        BigInteger encoded = new BigInteger(1, block).modPow(BigInteger.valueOf(65537), new BigInteger(MODULUS, 16));
        String pk = encoded.toString(16);
        while (pk.length() % 4 != 0) pk = "0" + pk;
        Map<String, String> values = new LinkedHashMap<>();
        values.put("clientver", "20000"); values.put("clienttime", Long.toString(now / 1000)); values.put("dev", "web");
        values.put("userid", userId); values.put("plat", "4"); values.put("clienttime_ms", Long.toString(now));
        values.put("pk", pk); values.put("params", encrypted);
        String url = KugouProtocol.webSignedUrl("https://loginservice.kugou.com/v1/login_by_token_get", values, device, "", now);
        JsonObject root;
        try { root = AuthHttp.INSTANCE.request(MusicSource.KUGOU, url, cookies).json(); }
        catch (Exception e) { throw new SourceAccessException("Kugou rejected the login. Refresh the QR code and try again."); }
        if (MusicProtocol.number(root, "status", 0) != 1L)
            throw new SourceAccessException("Kugou rejected the login (error " + MusicProtocol.number(root, "error_code", 0) + "). Refresh the QR code and try again.");
        return root;
    }

    private static void ensure(Observer observer) { if (!observer.active()) throw new CancellationException("cancelled"); }
    private static JsonObject object(JsonObject root, String key) {
        return root.has(key) && root.get(key).isJsonObject() ? root.getAsJsonObject(key) : null;
    }
    private static String firstNonEmpty(String first, String second) { return first == null || first.isEmpty() ? (second == null ? "" : second) : first; }
    private static String hexLower(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }
}
