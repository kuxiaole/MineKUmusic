package me.sorihiko.dango.server;

import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Signs Kugou web and gateway requests the same way as the client's own public endpoints. */
final class KugouProtocol {
    static final String WEB_SALT = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt";
    static final String GATEWAY_SALT = "OIlwieks28dk2k092lksi2UIkp";
    static final String GATEWAY_UA = "Android15-AndroidPhone-20489-46-0-wifi";

    private KugouProtocol() {}

    static String form(Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!out.isEmpty()) out.append('&');
            out.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
        }
        return out.toString();
    }
    static String encode(String value) { return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8); }

    /** Signed www/login endpoint: appid 1014 with the web salt. */
    static String webSignedUrl(String base, Map<String, String> values, String device, String dfid, long nowMs) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("appid", "1014"); params.put("srcappid", "2919"); params.put("clientver", "20000");
        params.put("clienttime", Long.toString(nowMs)); params.put("mid", device); params.put("uuid", device);
        params.put("dfid", dfid == null || dfid.isEmpty() ? "-" : dfid);
        params.putAll(values);
        params.put("signature", webSignature(params));
        return base + "?" + form(params);
    }
    static String webSignature(Map<String, String> params) {
        return md5HexUpper(WEB_SALT + sortedPairs(params) + WEB_SALT);
    }

    /** Signed gateway request: appid 1005 with the app salt. */
    static String gatewayUrl(String origin, String path, Map<String, String> values, String device, KugouAccount account, long nowSec) {
        String dfid = account == null ? "" : account.cookie("kg_dfid");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("appid", "1005"); params.put("clientver", "20489"); params.put("clienttime", Long.toString(nowSec));
        params.put("dfid", dfid.isEmpty() ? "-" : dfid); params.put("mid", deviceMid(device)); params.put("uuid", device);
        params.put("userid", account == null ? "0" : account.userId()); params.put("token", account == null ? "" : account.token());
        params.putAll(values);
        params.put("signature", md5Hex(GATEWAY_SALT + sortedPairs(params) + KugouProtocol.GATEWAY_SALT));
        return origin + path + "?" + form(params);
    }
    static Map<String, String> gatewayHeaders(String device, KugouAccount account, long nowSec) {
        String dfid = account == null ? "" : account.cookie("kg_dfid");
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", GATEWAY_UA);
        headers.put("mid", deviceMid(device));
        headers.put("dfid", dfid.isEmpty() ? "-" : dfid);
        headers.put("clienttime", Long.toString(nowSec));
        headers.put("kg-rc", "1"); headers.put("kg-rec", "1");
        headers.put("kg-thash", "5d816a0"); headers.put("kg-rf", "B9EDA08A64250DEFFBCADDEE00F8F25F");
        return headers;
    }

    static String deviceMid(String device) { return new BigInteger(1, md5Bytes(device)).toString(); }
    static String md5Hex(String value) { return hexLower(md5Bytes(value)); }
    static String md5HexUpper(String value) { return hexLower(md5Bytes(value)).toUpperCase(Locale.ROOT); }
    static byte[] md5Bytes(String value) {
        try { return MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static String hexLower(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return out.toString();
    }
    private static String sortedPairs(Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : new TreeMap<>(params).entrySet())
            out.append(entry.getKey()).append('=').append(entry.getValue());
        return out.toString();
    }
}
