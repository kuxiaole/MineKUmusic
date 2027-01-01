package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.music.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.logging.Logger;
import static me.sorihiko.dango.protocol.MusicProtocol.*;

/** Checks the authenticated identity and music entitlement separately. No song URL is a VIP proof. */
final class AccountMembership {
    private static final Logger LOG = Logger.getLogger("MineKUmusic.sources");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter COMPACT = DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
    interface QqTransport {
        AuthHttp.Response send(NativeAccount account, JsonObject request, boolean web);
    }
    private final QqTransport transport;
    AccountMembership() {
        this((account, request, web) -> AuthHttp.INSTANCE.request(MusicSource.QQ, "https://u.y.qq.com/cgi-bin/musicu.fcg",
                account.getCookies(), request.toString(), "application/json", web ? Map.of("Origin", "https://y.qq.com") : Map.of()));
    }
    AccountMembership(QqTransport transport) { this.transport = transport; }
    enum Status { VALID, INVALID, NON_MEMBER, TEMPORARY }
    record Result(Status status, String userId, long expiresAt) {
        static Result temporary() { return new Result(Status.TEMPORARY, "", 0); }
        static Result invalid() { return new Result(Status.INVALID, "", 0); }
    }
    Result check(NativeAccount account) {
        try {
            if (account.getSource() == MusicSource.NETEASE) {
                if (CookieValues.cookie(account.getCookies(), "MUSIC_U").isEmpty()) return Result.invalid();
                var response = AuthHttp.INSTANCE.request(MusicSource.NETEASE, "https://music.163.com/api/nuser/account/get", account.getCookies());
                if (response.getCode() == 401) return Result.invalid();
                JsonObject identity = response.json();
                long code = number(identity, "code", -1);
                if (code == 301 || code == 401) return Result.invalid();
                if (code != 200) return Result.temporary();
                String user = identity(identity);
                if (user.isEmpty()) return Result.invalid();
                String cookie = String.join("; ", account.getCookies().getCookieStore().getCookies().stream()
                        .filter(c -> !c.hasExpired()).map(c -> c.getName() + "=" + c.getValue()).toList());
                JsonObject params = new JsonObject();
                params.addProperty("userId", user);
                params.addProperty("csrf_token", CookieValues.cookie(account.getCookies(), "__csrf"));
                var reply = NeteaseWeb.INSTANCE.weapi("https://music.163.com/weapi/music-vip-membership/client/vip/info", params.toString(), cookie);
                if (reply == null) return Result.temporary();
                return netease(identity, JsonParser.parseString(reply.getFirst()).getAsJsonObject(), System.currentTimeMillis());
            }
            if (account.getSource() != MusicSource.QQ || account.getUserId().isEmpty()
                    || CookieValues.cookie(account.getCookies(), "qqmusic_key").isEmpty()) return Result.invalid();
            return checkQq(account);
        } catch (Exception ignored) {
            if (account.getSource() == MusicSource.QQ) LOG.warning("QQ Music membership outcome=unexpected-response");
            return Result.temporary();
        }
    }
    private Result checkQq(NativeAccount account) {
        String user = account.getUserId();
        JsonObject profileResponse = qqCall(account, "music.UserInfo.userInfoServer", "GetLoginUserInfo", false);
        if (loginRejected(profileResponse)) return Result.invalid();
        JsonObject profile = data(profileResponse);
        if (profile == null || profile.isEmpty()) return Result.temporary();
        boolean matched = user.equals(scalar(object(profile, "info"), "uin"));
        for (JsonObject part : List.of(profile, object(profile, "info"))) {
            for (String field : List.of("str_musicid", "musicid")) {
                String id = string(part, field, "");
                if (id.isEmpty()) continue;
                if (!user.equals(id)) {
                    LOG.warning("QQ Music membership phase=GetLoginUserInfo outcome=identity-mismatch");
                    return Result.invalid();
                }
                matched = true;
            }
        }
        JsonObject reply = qqCall(account, "VipLogin.VipLoginInter", "vip_login_base", false);
        Result result = qq(user, reply, System.currentTimeMillis());
        if (result.status != Status.TEMPORARY || rateLimited(reply) || Thread.currentThread().isInterrupted()) return result;

        // A lookup by ID is only authoritative after QQ has confirmed the owner of this session.
        String method = matched ? "SRFVipQuery_V2" : "vip_login_base";
        if (responseCode(reply) == 0) LOG.info("QQ Music membership phase=vip_login_base outcome=incomplete retry=" + method);
        JsonObject retry = qqCall(account, matched ? "userInfo.VipQueryServer" : "VipLogin.VipLoginInter", method, matched);
        if (loginRejected(retry)) return Result.invalid();
        if (!matched) result = qq(user, retry, System.currentTimeMillis());
        else {
            JsonObject data = data(retry);
            if (data == null) return Result.temporary();
            JsonObject row = object(object(data, "infoMap"), user);
            result = membership(user, System.currentTimeMillis(),
                    tier(row, "iVipFlag", "sStartDateTime", "sOverDateTime", 0),
                    tier(row, "iSuperVip", "superStartTime", "superEndTime", 0),
                    tier(row, "HugeVip", "HugeVipStart", "HugeVipEnd", 0));
        }
        if (result.status == Status.TEMPORARY && responseCode(retry) == 0)
            LOG.warning("QQ Music membership phase=" + method + " outcome=missing-flags-or-expiry");
        return result;
    }
    private JsonObject qqCall(NativeAccount account, String module, String method, boolean web) {
        String key = CookieValues.cookie(account.getCookies(), "qqmusic_key");
        JsonObject comm = new JsonObject();
        comm.addProperty("ct", web ? 24 : 19);
        comm.addProperty("cv", web ? 0 : 2201);
        comm.addProperty("uin", account.getUserId());
        comm.addProperty("authst", key);
        comm.addProperty("g_tk", CookieValues.hash33(key));
        comm.addProperty("tmeLoginType", account.getLoginType());
        JsonObject params = new JsonObject();
        if (web) {
            comm.addProperty("platform", "yqq");
            comm.addProperty("tmeAppID", "qqmusic");
            JsonArray ids = new JsonArray();
            ids.add(account.getUserId());
            params.add("uin_list", ids);
        }
        JsonObject block = new JsonObject();
        block.addProperty("module", module);
        block.addProperty("method", method);
        block.add("param", params);
        JsonObject request = new JsonObject();
        request.add("comm", comm);
        request.add("req_0", block);
        String phase = "QQ Music membership phase=" + method;
        int http = 0;
        try {
            var response = transport.send(account, request, web);
            http = response.getCode();
            if (http < 200 || http >= 300) {
                LOG.warning(phase + " http=" + http);
                JsonObject failure = new JsonObject();
                failure.addProperty("code", http);
                return failure;
            }
            JsonObject root = response.json();
            long code = responseCode(root);
            if (code != 0) LOG.warning(phase + " code=" + code);
            else if (data(root).isEmpty()) LOG.warning(phase + " outcome=empty-response");
            return root;
        } catch (Exception ignored) {
            // Transport messages and response bodies can include credentials.
            LOG.warning(phase + (http == 0 ? " outcome=network-error" : " outcome=invalid-response"));
            return new JsonObject();
        }
    }
    private static long responseCode(JsonObject response) {
        long code = number(response, "code", -1);
        JsonObject block = object(response, "req_0");
        if (code == 0) code = number(block, "code", -1);
        return code == 0 ? number(object(block, "data"), "code", 0) : code;
    }
    private static boolean loginRejected(JsonObject response) {
        long code = responseCode(response);
        return code == 401 || code == 1000 || code == 104400 || code == 104401;
    }
    private static boolean rateLimited(JsonObject response) {
        long code = responseCode(response);
        return code == 104604 || code == 429;
    }
    private static JsonObject data(JsonObject response) {
        return responseCode(response) == 0 ? object(object(response, "req_0"), "data") : null;
    }
    static Result netease(JsonObject identity, JsonObject response, long now) {
        long code = number(identity, "code", -1);
        if (code == 301 || code == 401) return Result.invalid();
        if (code != 200) return Result.temporary();
        String user = identity(identity);
        if (user.isEmpty()) return Result.invalid();
        code = number(response, "code", -1);
        if (code == 301 || code == 401) return Result.invalid();
        if (code != 200) return Result.temporary();
        JsonObject data = object(response, "data");
        if (!data.has("associator") && !data.has("musicPackage")) return Result.temporary();
        long until = 0;
        for (String kind : List.of("associator", "musicPackage")) {
            JsonObject entitlement = object(data, kind);
            // These two blocks represent music rights, not listening-book or cosmetic memberships.
            if (!entitlement.has("isValid") || bool(entitlement, "isValid", false))
                until = Math.max(until, number(entitlement, "expireTime", 0));
        }
        return new Result(until > now ? Status.VALID : Status.NON_MEMBER, user, until);
    }
    static Result qq(String user, JsonObject response, long now) {
        if (loginRejected(response)) return Result.invalid();
        JsonObject data = data(response);
        if (data == null) return Result.temporary();
        JsonObject identity = object(data, "identity");
        long summary = expiry(scalar(object(data, "userinfo"), "expire"));
        return membership(user, now,
                tier(identity, "vip", "sStartDateTime", "overdate", summary),
                tier(identity, "HugeVip", "HugeVipStart", "HugeVipEnd", summary),
                tier(identity, "LMFlag", "LMStart", "LMEnd", 0),
                tier(data, "svip", "superStartTime", data.has("superEndTime") ? "superEndTime" : "send", summary));
    }
    private record Tier(boolean active, long start, long end) {
        static final Tier INCOMPLETE = new Tier(true, 0, 0);
    }
    private static Tier tier(JsonObject data, String flag, String start, String end, long summary) {
        if (!data.has(flag)) return null;
        String value = scalar(data, flag);
        if ("0".equals(value) || "false".equals(value)) return new Tier(false, 0, 0);
        if (!"1".equals(value) && !"true".equals(value)) return Tier.INCOMPLETE;
        String from = scalar(data, start);
        String until = scalar(data, end);
        long begins = timestamp(from, false);
        if (begins == 0 && !from.isEmpty() && !from.equals("0")) return Tier.INCOMPLETE;
        return new Tier(true, begins, until.isEmpty() || until.equals("0") ? summary : expiry(until));
    }
    private static String scalar(JsonObject data, String key) {
        JsonElement value = data.get(key);
        if (value == null || value.isJsonNull()) return "";
        return value.isJsonPrimitive() ? value.getAsString().trim() : "invalid";
    }
    private static Result membership(String user, long now, Tier... tiers) {
        boolean known = false, incomplete = false;
        long until = 0;
        for (Tier tier : tiers) {
            if (tier == null) continue;
            known = true;
            if (!tier.active || tier.start > now) continue;
            if (tier.end <= 0) incomplete = true;
            else until = Math.max(until, tier.end);
        }
        if (until > now) return new Result(Status.VALID, user, until);
        if (!known || incomplete) return Result.temporary();
        return new Result(Status.NON_MEMBER, user, until);
    }
    private static String identity(JsonObject root) {
        long id = number(object(root, "account"), "id", number(object(root, "profile"), "userId", 0));
        return id > 0 ? Long.toString(id) : "";
    }
    private static JsonObject object(JsonObject root, String name) {
        JsonElement value = root.get(name);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }
    static long expiry(String value) {
        return timestamp(value.trim(), true);
    }
    private static long timestamp(String value, boolean end) {
        if (value.isEmpty() || value.equals("0")) return 0;
        try {
            if (value.matches("[0-9]{10}")) return Long.parseLong(value) * 1000;
            if (value.matches("[0-9]{13}")) return Long.parseLong(value);
            if (value.length() == 8 || value.length() == 10) {
                LocalDate date = LocalDate.parse(value, value.length() == 8 ? DateTimeFormatter.BASIC_ISO_DATE : DateTimeFormatter.ISO_LOCAL_DATE);
                return date.plusDays(end ? 1 : 0).atStartOfDay(SHANGHAI).toInstant().toEpochMilli();
            }
            LocalDateTime date = value.length() == 14 ? LocalDateTime.parse(value, COMPACT) : LocalDateTime.parse(value.replace(' ', 'T'));
            return date.atZone(SHANGHAI).toInstant().toEpochMilli();
        } catch (DateTimeException | NumberFormatException ignored) { return 0; }
    }
}
