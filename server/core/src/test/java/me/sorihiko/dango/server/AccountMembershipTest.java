package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.music.AuthHttp;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static me.sorihiko.dango.server.AccountMembership.Status.*;

class AccountMembershipTest {
    private static final long NOW = 1_800_000_000_000L;
    private JsonObject json(String value) { return JsonParser.parseString(value).getAsJsonObject(); }
    private JsonObject identity() { return json("{\"code\":200,\"account\":{\"id\":123}}"); }
    private AuthHttp.Response reply(String data) {
        String json = "{\"code\":0,\"req_0\":{\"code\":0,\"data\":" + data + "}}";
        return new AuthHttp.Response(200, json.getBytes(StandardCharsets.UTF_8));
    }
    @Test void incompleteVipLoginQueriesOnlyTheVerifiedMusicId() {
        for (String owner : List.of("123", "321")) {
            List<String> methods = new ArrayList<>();
            var verifier = new AccountMembership((account, request, web) -> {
                JsonObject block = request.getAsJsonObject("req_0");
                String method = block.get("method").getAsString();
                methods.add(method);
                return switch (method) {
                    case "GetLoginUserInfo" -> reply("{\"info\":{\"str_musicid\":\"123\"}}");
                    case "vip_login_base" -> reply("{\"svip\":1,\"identity\":{},\"userinfo\":{\"expire\":0}}");
                    case "SRFVipQuery_V2" -> {
                        assertTrue(web);
                        assertEquals("yqq", request.getAsJsonObject("comm").get("platform").getAsString());
                        assertEquals("userInfo.VipQueryServer", block.get("module").getAsString());
                        assertEquals("[\"123\"]", block.getAsJsonObject("param").get("uin_list").toString());
                        yield reply("""
                                {"infoMap":{"%s":{"iSuperVip":"1","superStartTime":"2020-01-01","superEndTime":"2099-05-06",
                                "HugeVip":0,"HugeVipEnd":"2100-01-01"}}}
                                """.formatted(owner));
                    }
                    default -> throw new AssertionError(method);
                };
            });
            var result = verifier.check(ServerAccountsTest.account("qq", "fixture"));
            assertEquals(List.of("GetLoginUserInfo", "vip_login_base", "SRFVipQuery_V2"), methods);
            if (owner.equals("123")) {
                assertEquals(VALID, result.status());
                assertEquals("123", result.userId());
                assertEquals(AccountMembership.expiry("2099-05-06"), result.expiresAt());
            } else assertEquals(TEMPORARY, result.status());
        }
    }
    @Test void noFallbackForRejectedSessionRateLimitOrExplicitExpiry() {
        for (var entry : Map.of(reply("{\"code\":104401}"), INVALID, new AuthHttp.Response(429, new byte[0]), TEMPORARY,
                reply("{\"code\":104604}"), TEMPORARY, reply("{\"identity\":{\"vip\":1,\"overdate\":\"2020-01-01\"}}"), NON_MEMBER).entrySet()) {
            var responses = new ArrayDeque<>(List.of(reply("{\"musicid\":\"123\"}"), entry.getKey()));
            var verifier = new AccountMembership((account, request, web) -> {
                assertFalse(responses.isEmpty());
                return responses.remove();
            });
            assertEquals(entry.getValue(), verifier.check(ServerAccountsTest.account("qq", "fixture")).status());
            assertTrue(responses.isEmpty());
        }
    }
    @Test void identityMismatchStopsBeforeVipLookup() {
        var verifier = new AccountMembership((account, request, web) -> {
            assertEquals("GetLoginUserInfo", request.getAsJsonObject("req_0").get("method").getAsString());
            return reply("{\"info\":{\"musicid\":\"321\"}}");
        });
        assertEquals(INVALID, verifier.check(ServerAccountsTest.account("qq", "fixture")).status());
    }
    @Test void transientFailureWithoutCanonicalIdRetriesOnlyTheSessionScopedQuery() {
        var methods = new ArrayList<String>();
        var verifier = new AccountMembership((account, request, web) -> {
            assertFalse(web);
            methods.add(request.getAsJsonObject("req_0").get("method").getAsString());
            return switch (methods.size()) {
                case 1 -> reply("{\"info\":{\"nick\":\"test\"}}");
                case 2 -> throw new IllegalStateException("secret-should-not-be-logged");
                case 3 -> reply("{\"identity\":{\"HugeVip\":1,\"HugeVipEnd\":\"2099-01-01\"}}");
                default -> throw new AssertionError();
            };
        });
        assertEquals(VALID, verifier.check(ServerAccountsTest.account("qq", "fixture")).status());
        assertEquals(List.of("GetLoginUserInfo", "vip_login_base", "vip_login_base"), methods);
    }
    private AccountMembership.Result qq(String data) {
        return AccountMembership.qq("123", json("{\"code\":0,\"req_0\":{\"code\":0,\"data\":" + data + "}}"), NOW);
    }
    @Test void qqAcceptsTierExpiryWithoutUserinfo() {
        assertEquals(VALID, qq("""
                {"svip":1,"superEndTime":"2030-01-01","identity":{"HugeVip":0}}
                """).status());
        assertEquals(VALID, qq("""
                {"svip":"1","send":"2030-01-01 23:59:59","userinfo":{"expire":0}}
                """).status());
        assertEquals(VALID, qq("""
                {"identity":{"vip":"1","overdate":"2030-01-01 00:00:00"},"userinfo":{"expire":0}}
                """).status());
        assertEquals(VALID, qq("""
                {"identity":{"HugeVip":1,"HugeVipEnd":"2030-01-01"}}
                """).status());
        assertEquals(VALID, qq("""
                {"identity":{"LMFlag":1,"LMEnd":"2030-01-01"}}
                """).status());
    }
    @Test void qqNeverUsesAnotherTiersDatesOrGuessesAnUnknownExpiry() {
        assertEquals(NON_MEMBER, qq("""
                {"svip":1,"superStartTime":"2029-01-01","superEndTime":"2030-01-01"}
                """).status());
        assertEquals(TEMPORARY, qq("""
                {"svip":1,"superStartTime":"unknown","superEndTime":"2030-01-01"}
                """).status());
        assertEquals(TEMPORARY, qq("""
                {"svip":1,"superEndTime":{},"userinfo":{"expire":1999999999}}
                """).status());
        assertEquals(TEMPORARY, qq("""
                {"svip":1,"identity":{"HugeVip":0,"HugeVipEnd":"2030-01-01"}}
                """).status());
        assertEquals(NON_MEMBER, qq("""
                {"identity":{"vip":1,"overdate":"2025-10-10","HugeVip":0,"HugeVipEnd":"2030-01-01"},"userinfo":{"expire":1999999999}}
                """).status());
        assertEquals(TEMPORARY, qq("""
                {"identity":{},"userinfo":{"expire":1999999999}}
                """).status());
        assertEquals(TEMPORARY, qq("""
                {"identity":{"vip":1,"overdate":"2030-02-31"}}
                """).status());
    }
    @Test void qqDateOnlyIncludesLastDayInShanghai() {
        long end = java.time.Instant.parse("2030-01-01T16:00:00Z").toEpochMilli();
        assertEquals(end, AccountMembership.expiry("2030-01-01"));
        assertEquals(end, AccountMembership.expiry("20300101"));
        assertEquals(end, AccountMembership.expiry("20300102000000"));
        assertEquals(0, AccountMembership.expiry("2030-02-31 00:00:00"));
    }
    @Test void neteaseRequiresItsAuthenticatedIdentityAndAnUnexpiredMusicEntitlement() {
        for (String kind : new String[]{"associator", "musicPackage"}) {
            var vip = json("{\"code\":200,\"data\":{\"" + kind + "\":{\"expireTime\":1800000060000}}}");
            var result = AccountMembership.netease(identity(), vip, NOW);
            assertEquals(VALID, result.status());
            assertEquals("123", result.userId());
            assertEquals(NON_MEMBER, AccountMembership.netease(identity(), vip, NOW + 60_000).status());
            assertEquals(INVALID, AccountMembership.netease(json("{\"code\":200,\"account\":null}"), vip, NOW).status());
        }
        assertEquals(TEMPORARY, AccountMembership.netease(identity(), json("{\"code\":200,\"data\":{\"redVipLevel\":9}}"), NOW).status());
        assertEquals(NON_MEMBER, AccountMembership.netease(identity(), json("{\"code\":200,\"data\":{\"associator\":{\"expireTime\":1800000060000,\"isValid\":false}}}"), NOW).status());
        assertEquals(INVALID, AccountMembership.netease(identity(), json("{\"code\":301}"), NOW).status());
    }
    @Test void qqRequiresMusicVipAndExpiryNotJustAProfileOrBadge() {
        var vip = json("{\"code\":0,\"req_0\":{\"code\":0,\"data\":{\"identity\":{\"HugeVip\":1},\"userinfo\":{\"expire\":1800000060}}}}");
        assertEquals(VALID, AccountMembership.qq("123", vip, NOW).status());
        assertEquals(NON_MEMBER, AccountMembership.qq("123", vip, NOW + 60_000).status());
        vip.getAsJsonObject("req_0").getAsJsonObject("data").getAsJsonObject("identity").addProperty("HugeVip", 0);
        assertEquals(NON_MEMBER, AccountMembership.qq("123", vip, NOW).status());
        assertEquals(TEMPORARY, AccountMembership.qq("123", json("{\"code\":0,\"req_0\":{\"code\":0,\"data\":{\"nickname\":\"Fixture\"}}}"), NOW).status());
        assertEquals(INVALID, AccountMembership.qq("123", json("{\"code\":0,\"req_0\":{\"code\":104401}}"), NOW).status());
        assertEquals(NOW, AccountMembership.expiry("1800000000"));
        assertEquals(NOW, AccountMembership.expiry("1800000000000"));
        assertTrue(AccountMembership.expiry("2030-01-01 00:00:00") > NOW);
        assertEquals(0, AccountMembership.expiry("0000-00-00 00:00:00"));
    }
}
