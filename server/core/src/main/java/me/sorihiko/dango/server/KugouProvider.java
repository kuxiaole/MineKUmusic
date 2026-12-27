package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.server.MusicProvider.*;
import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import me.sorihiko.dango.protocol.MusicProtocol.Track;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Kugou search, charts, recommended playlists and playback for the server channel. */
public final class KugouProvider {
    static final String SOURCE = "kugou";
    static final String MOBILE = "https://mobileservice.kugou.com";
    static final String SEARCH = "https://msearchretry.kugou.com";
    static final String GATEWAY = "https://gateway.kugou.com";
    static final String LYRICS = "https://lyrics.kugou.com";
    static final String WEB = "https://wwwapi.kugou.com";
    static final String MOBILE_WEB = "https://m.kugou.com";
    private static final Pattern HASH = Pattern.compile("[A-F0-9]{32}");
    private static final Map<String, String> MOBILE_HEADERS = Map.of("User-Agent", "Mozilla/5.0", "Referer", "https://m.kugou.com/");

    interface Transport { Response get(String url, Map<String, String> headers) throws Exception; }
    record Response(int status, byte[] body) {}
    private record Candidate(String url, long durationMs, boolean trial) {}
    private record RankInfo(String name, String cover, int count) {}

    private final Path directory;
    private final Transport transport;
    private final String mobile, searchOrigin, gatewayOrigin, lyricsOrigin, webOrigin, mobileWebOrigin;
    private final String device;
    private final Map<String, CacheEntry> rankCache = new HashMap<>();
    private record CacheEntry(RankInfo info, long at) {}

    public KugouProvider(Path directory) { this(directory, defaultTransport()); }
    KugouProvider(Path directory, Transport transport) {
        this(directory, transport, MOBILE, SEARCH, GATEWAY, LYRICS, WEB, MOBILE_WEB);
    }
    KugouProvider(Path directory, Transport transport, String mobile, String searchOrigin, String gatewayOrigin,
                  String lyricsOrigin, String webOrigin, String mobileWebOrigin) {
        this.directory = directory; this.transport = transport; this.mobile = mobile; this.searchOrigin = searchOrigin;
        this.gatewayOrigin = gatewayOrigin; this.lyricsOrigin = lyricsOrigin; this.webOrigin = webOrigin;
        this.mobileWebOrigin = mobileWebOrigin; this.device = KugouAccount.device(directory);
    }
    private static Transport defaultTransport() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return (url, headers) -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).GET();
            headers.forEach(builder::header);
            HttpResponse<byte[]> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), response.body());
        };
    }

    public Audio resolve(long id) {
        throw new UnsupportedOperationException("Unsupported music source or song ID");
    }
    public Search search(String source, String query, int page, int size) throws Exception {
        requireSource(source);
        if (page < 0 || page > 100 || size < 1 || size > MusicProtocol.PAGE_SIZE)
            throw new IllegalArgumentException("Invalid search page");
        String url = searchOrigin + "/api/v3/search/song?format=json&page=" + (page + 1) + "&pagesize=" + size
                + "&showtype=1&keyword=" + encode(query);
        JsonObject root = getJson(url, MOBILE_HEADERS);
        if (number(root, "status") != 1L) throw new IllegalStateException("Kugou search rejected");
        JsonObject data = object(root, "data");
        if (data == null) throw new IllegalStateException("Music search failed");
        List<Track> tracks = new ArrayList<>();
        for (JsonElement element : array(data, "info")) {
            if (!element.isJsonObject()) continue;
            Track track = track(element.getAsJsonObject());
            if (track != null && validTrack(track)) tracks.add(track);
        }
        long total = number(data, "total");
        boolean hasNext = total > (page + 1L) * size || total <= 0 && tracks.size() >= size;
        return new Search(tracks, hasNext);
    }
    public boolean supportsCatalog(String source) { return SOURCE.equals(source); }
    public Catalog catalog(String source, String kind, int page) throws Exception {
        requireSource(source); requireKind(kind);
        if (page < 0 || page > 100) throw new IllegalArgumentException("Invalid playlist page");
        if ("charts".equals(kind)) {
            if (page > 0) return new Catalog(List.of(), false);
            List<Playlist> items = new ArrayList<>();
            for (Map.Entry<String, RankInfo> entry : rankList().entrySet()) {
                RankInfo info = entry.getValue();
                items.add(new Playlist(entry.getKey(), cleanText(info.name(), 200), info.cover(), info.count(), ""));
            }
            return new Catalog(items, false);
        }
        String url = mobile + "/api/v3/category/special?plat=0&page=" + (page + 1) + "&pagesize=30&sort=2&categoryid=0&withsong=1";
        JsonObject root = getJson(url, MOBILE_HEADERS);
        if (number(root, "status") != 1L) throw new IllegalStateException("Kugou recommendations are unavailable. Please retry.");
        JsonObject data = object(root, "data");
        if (data == null) throw new IllegalStateException("Music catalog failed");
        List<Playlist> items = new ArrayList<>();
        for (JsonElement element : array(data, "info")) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            long id = number(row, "specialid");
            String name = cleanText(string(row, "specialname"), 200);
            if (id <= 0 || name.isEmpty()) continue;
            items.add(new Playlist(Long.toString(id), name, image(string(row, "imgurl")), (int) Math.min(Integer.MAX_VALUE, number(row, "songcount")), ""));
        }
        long total = number(data, "total");
        boolean hasNext = bool(data, "has_next") || total > (page + 1L) * 30;
        return new Catalog(items, hasNext);
    }
    public PlaylistPage playlist(String source, String kind, String id, int page, int pageSize) throws Exception {
        requireSource(source); requireKind(kind);
        long nativeId = numericId(id);
        if (page < 0 || page > 100 || pageSize < 1 || pageSize > MusicProtocol.PAGE_SIZE)
            throw new IllegalArgumentException("Invalid playlist page");
        return "charts".equals(kind) ? chartPage(nativeId, page, pageSize) : specialPage(nativeId, page, pageSize);
    }
    public List<Track> playlistTracks(String source, String kind, String id, int limit) throws Exception {
        requireSource(source); requireKind(kind);
        long nativeId = numericId(id);
        if (limit < 1 || limit > MusicProvider.MAX_PLAYLIST_BATCH) throw new IllegalArgumentException("Invalid playlist page");
        List<Track> tracks = new ArrayList<>();
        for (int page = 0; tracks.size() < limit && page <= 100; page++) {
            PlaylistPage found = "charts".equals(kind) ? chartPage(nativeId, page, MusicProtocol.PAGE_SIZE)
                    : specialPage(nativeId, page, MusicProtocol.PAGE_SIZE);
            if (found.tracks() == null || found.tracks().isEmpty()) break;
            for (Track track : found.tracks()) {
                if (tracks.size() >= limit) break;
                tracks.add(track);
            }
            if (!found.hasNext()) break;
        }
        return tracks;
    }
    private PlaylistPage chartPage(long rankId, int page, int pageSize) throws Exception {
        RankInfo info = rankInfo(Long.toString(rankId));
        KugouAccount account = KugouAccount.load(directory);
        long now = System.currentTimeMillis() / 1000L;
        String url = KugouProtocol.gatewayUrl(gatewayOrigin, "/ocean/v6/rank/song",
                Map.of("rankid", Long.toString(rankId), "page", Integer.toString(page + 1), "pagesize", Integer.toString(pageSize)),
                device, account, now);
        Map<String, String> headers = new LinkedHashMap<>(KugouProtocol.gatewayHeaders(device, account, now));
        if (account != null && !account.cookieHeader("gateway.kugou.com").isEmpty())
            headers.put("Cookie", account.cookieHeader("gateway.kugou.com"));
        JsonObject root = getJson(url, headers);
        if (number(root, "status") != 1L) throw new IllegalStateException("Music catalog failed");
        JsonObject data = object(root, "data");
        if (data == null) throw new IllegalStateException("Music catalog failed");
        long total = number(data, "total");
        List<Track> tracks = tracks(data);
        boolean hasNext = total > 0 ? (page + 1L) * pageSize < total : tracks.size() >= pageSize;
        String name = info.name().isEmpty() ? "Kugou chart " + rankId : info.name();
        int count = (int) Math.max(Math.min(Integer.MAX_VALUE, total), info.count());
        return new PlaylistPage(Long.toString(rankId), cleanText(name, 200), info.cover(), count, tracks, hasNext && !tracks.isEmpty());
    }
    private PlaylistPage specialPage(long specialId, int page, int pageSize) throws Exception {
        String infoUrl = mobile + "/api/v3/special/info?specialid=" + specialId + "&plat=0";
        String name = "", cover = "";
        int count = 0;
        try {
            JsonObject info = getJson(infoUrl, MOBILE_HEADERS);
            JsonObject data = info.get("data") != null && info.get("data").isJsonObject() ? info.getAsJsonObject("data") : null;
            if (number(info, "status") == 1L && data != null) {
                name = cleanText(string(data, "specialname"), 200);
                cover = image(string(data, "imgurl"));
                count = (int) Math.min(Integer.MAX_VALUE, number(data, "songcount"));
            }
        } catch (Exception ignored) { /* Fall back to track count when the info endpoint is unavailable. */ }
        String url = mobile + "/api/v3/special/song?specialid=" + specialId + "&page=" + (page + 1)
                + "&pagesize=" + pageSize + "&plat=2&version=8000";
        JsonObject root = getJson(url, MOBILE_HEADERS);
        if (number(root, "status") != 1L) throw new IllegalStateException("Kugou playlist is unavailable. Please retry.");
        JsonObject data = object(root, "data");
        if (data == null) throw new IllegalStateException("Music catalog failed");
        long total = number(data, "total");
        List<Track> tracks = tracks(data);
        boolean hasNext = total > 0 ? (page + 1L) * pageSize < total : tracks.size() >= pageSize;
        if (name.isEmpty()) name = "Kugou playlist " + specialId;
        int trackCount = total > 0 ? (int) Math.min(Integer.MAX_VALUE, total) : Math.max(count, tracks.size());
        return new PlaylistPage(Long.toString(specialId), name, cover, trackCount, tracks, hasNext && !tracks.isEmpty());
    }
    private List<Track> tracks(JsonObject data) {
        List<Track> tracks = new ArrayList<>();
        for (JsonElement element : array(data, "info")) {
            if (!element.isJsonObject()) continue;
            Track track = track(element.getAsJsonObject());
            if (track != null && validTrack(track)) tracks.add(track);
        }
        return tracks;
    }
    public Audio resolve(SongRef song) throws Exception {
        requireSource(song.source);
        String hash = song.nativeId == null ? "" : song.nativeId.trim().toUpperCase(Locale.ROOT);
        if (!HASH.matcher(hash).matches()) throw new IllegalArgumentException("Invalid song ID");
        JsonObject guest = null;
        try { guest = getJson(mobileWebOrigin + "/app/i/getSongInfo.php?cmd=playInfo&hash=" + hash, MOBILE_HEADERS); }
        catch (Exception ignored) { /* Guest metadata is optional once the account API answers. */ }
        KugouAccount account = KugouAccount.load(directory);
        JsonObject played = null;
        boolean security = false;
        if (account != null) {
            try { played = webSongInfo(account, hash); }
            catch (IllegalStateException error) {
                if (error.getMessage() != null && error.getMessage().contains("security verification")) security = true;
            } catch (Exception ignored) { /* Fall back to the guest endpoint below. */ }
        }
        String name = cleanText(firstNonEmpty(guest == null ? "" : string(guest, "songName", ""),
                guest == null ? "" : fileNameTitle(string(guest, "fileName", ""))), 200);
        String singer = guest == null ? "" : string(guest, "singerName", "");
        long guestDuration = guest == null ? 0 : secondsMs(guest, "timeLength");
        String cover = image(guest == null ? "" : firstNonEmpty(string(guest, "imgUrl", ""), string(guest, "album_img", "")));
        JsonObject data = played == null ? null : (played.has("data") && played.get("data").isJsonObject() ? played.getAsJsonObject("data") : played);
        long webDuration = 0;
        if (data != null) {
            String webName = firstNonEmpty(string(data, "audio_name", ""), firstNonEmpty(string(data, "song_name", ""), string(data, "songName", "")));
            if (!cleanText(webName, 200).isEmpty() && name.isEmpty()) name = cleanText(webName, 200);
            String webSinger = firstNonEmpty(string(data, "author_name", ""), string(data, "singerName", ""));
            if (singer.isEmpty()) singer = webSinger;
            webDuration = dataDuration(data);
            String webCover = firstNonEmpty(string(data, "img", ""), string(data, "album_img", ""));
            if (cover.isEmpty()) cover = image(webCover);
        }
        long duration = guestDuration > 0 ? guestDuration : webDuration;
        long reference = duration;
        List<Candidate> candidates = new ArrayList<>();
        if (played != null) candidates.addAll(dataCandidates(played, reference, false));
        if (guest != null) candidates.addAll(dataCandidates(guest, reference, true));
        Candidate chosen = null;
        boolean trialOnly = false;
        for (Candidate candidate : candidates) {
            if (candidate.url().isEmpty()) continue;
            if (candidate.trial()) { trialOnly = true; continue; }
            chosen = candidate; break;
        }
        if (chosen == null) {
            if (account == null) throw new QueueEngine.RuleException("Kugou login is missing; log in again");
            if (security) throw new QueueEngine.RuleException("Kugou requires additional security verification. Please try again later.");
            throw new QueueEngine.RuleException("This song has no complete MP3 available for channel playback");
        }
        if (duration <= 0) duration = chosen.durationMs();
        if (duration <= 0) throw new QueueEngine.RuleException("This song has no complete MP3 available for channel playback");
        String fileName = guest == null ? "" : string(guest, "fileName", "");
        List<String> artists = parseArtists(singer);
        if (artists.isEmpty()) artists = parseArtists(fileNameArtist(fileName));
        if (artists.isEmpty()) artists = List.of("Unknown");
        if (name.isEmpty()) name = cleanText(fileNameTitle(fileName), 200);
        if (name.isEmpty()) name = "Kugou " + hash.substring(0, 8);
        Track track = new Track(new SongRef(SOURCE, hash), name, artists, duration, cover);
        String lrc;
        try { lrc = lyrics(hash, duration); } catch (Exception ignored) { lrc = ""; }
        return new Audio(track, chosen.url(), lrc, "");
    }
    private JsonObject webSongInfo(KugouAccount account, String hash) throws Exception {
        String dfid = account.cookie("kg_dfid");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("hash", hash); values.put("album_id", ""); values.put("platid", "4");
        values.put("userid", account.userId()); values.put("token", account.token());
        values.put("dfid", dfid.isEmpty() ? "-" : dfid);
        String url = KugouProtocol.webSignedUrl(webOrigin + "/play/songinfo", values, account.deviceId(), dfid, System.currentTimeMillis());
        Map<String, String> headers = new LinkedHashMap<>(MOBILE_HEADERS);
        String cookie = account.cookieHeader("wwwapi.kugou.com");
        if (!cookie.isEmpty()) headers.put("Cookie", cookie);
        JsonObject root = getJson(url, headers);
        long code = number(root, "err_code");
        if (code == 0) code = number(root, "error_code");
        if (code == 30020) throw new IllegalStateException("Kugou requires additional security verification");
        if (number(root, "status") != 1L && code != 0) throw new IllegalStateException("Kugou login is no longer valid. Please log in again.");
        return root;
    }
    private List<Candidate> dataCandidates(JsonObject root, long trackDurationMs, boolean guest) {
        JsonObject data = root.has("data") && root.get("data").isJsonObject() ? root.getAsJsonObject("data") : root;
        if (guest) {
            if (root.has("errcode") && number(root, "errcode") != 0L) return List.of();
        } else if (number(root, "status") != 1L && number(data, "status") != 1L) {
            return List.of();
        }
        String format = firstNonEmpty(string(data, "extName", ""), string(data, "extname", ""));
        if (!format.isEmpty() && !Set.of("mp3", "ogg", "vorbis", "flac").contains(format.toLowerCase(Locale.ROOT))) return List.of();
        List<String> urls = new ArrayList<>();
        for (String key : List.of("play_url", "url", "backup_url")) {
            JsonElement raw = data.get(key);
            if (raw == null || raw.isJsonNull()) continue;
            if (raw.isJsonPrimitive()) addUrls(urls, raw.getAsString());
            else if (raw.isJsonArray()) for (JsonElement item : raw.getAsJsonArray()) if (item.isJsonPrimitive()) addUrls(urls, item.getAsString());
        }
        long ms = dataDuration(data);
        boolean trial = bool(data, "is_free_part") || ms > 0 && trackDurationMs > 5000 && ms < trackDurationMs - 5000;
        List<Candidate> out = new ArrayList<>();
        for (String url : new LinkedHashSet<>(urls)) out.add(new Candidate(url, ms, trial));
        return out;
    }
    private static void addUrls(List<String> urls, String raw) {
        if (raw == null) return;
        for (String part : raw.split(",\\s*(?=https?://)")) {
            String url = part.trim();
            if (url.startsWith("https://") || url.startsWith("http://")) urls.add(url);
        }
    }
    private long dataDuration(JsonObject data) {
        long ms = number(data, "timelength");
        if (ms <= 0) ms = number(data, "timeLength") * 1000L;
        return ms;
    }
    private String lyrics(String hash, long durationMs) throws Exception {
        Map<String, String> lyricHeaders = Map.of("User-Agent", "Mozilla/5.0", "Referer", "https://www.kugou.com/");
        String searchUrl = lyricsOrigin + "/search?ver=1&man=yes&client=pc&hash=" + hash.toLowerCase(Locale.ROOT)
                + "&duration=" + durationMs;
        JsonObject found = getJson(searchUrl, lyricHeaders);
        JsonArray candidates = array(found, "candidates");
        if (candidates.isEmpty() || !candidates.get(0).isJsonObject()) return "";
        JsonObject first = candidates.get(0).getAsJsonObject();
        String id = string(first, "id"), access = string(first, "accesskey");
        if (id.isEmpty() || access.isEmpty()) return "";
        String download = lyricsOrigin + "/download?ver=1&client=pc&fmt=lrc&charset=utf8&id=" + encode(id) + "&accesskey=" + encode(access);
        JsonObject downloaded = getJson(download, lyricHeaders);
        String content = string(downloaded, "content");
        if (content.isEmpty()) return "";
        byte[] decoded = Base64.getMimeDecoder().decode(content);
        String text = new String(decoded, StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }
    private Track track(JsonObject row) {
        String hash = hashOf(row);
        if (hash == null) return null;
        String filename = firstNonEmpty(string(row, "filename", ""), firstNonEmpty(string(row, "FileName", ""), string(row, "name", "")));
        String name = cleanText(firstNonEmpty(string(row, "songname", ""),
                firstNonEmpty(string(row, "song_name", ""), firstNonEmpty(string(row, "songName", ""), firstNonEmpty(string(row, "audio_name", ""), fileNameTitle(filename))))), 200);
        List<String> artists = new ArrayList<>();
        for (JsonElement element : array(row, "singerinfo"))
            if (element.isJsonObject()) { String value = cleanText(string(element.getAsJsonObject(), "name"), 80); if (!value.isEmpty()) artists.add(value); }
        if (artists.isEmpty()) for (JsonElement element : array(row, "authors"))
            if (element.isJsonObject()) { String value = cleanText(string(element.getAsJsonObject(), "author_name"), 80); if (!value.isEmpty()) artists.add(value); }
        if (artists.isEmpty()) artists = parseArtists(firstNonEmpty(string(row, "singername", ""), fileNameArtist(filename)));
        if (artists.isEmpty()) artists = List.of("Unknown");
        if (artists.size() > 8) artists = new ArrayList<>(artists.subList(0, 8));
        long ms = durationMs(row);
        JsonObject audio = object(row, "audio_info");
        String cover = image(firstNonEmpty(string(row, "imgurl", ""),
                firstNonEmpty(string(row, "album_sizable_cover", ""), firstNonEmpty(string(row, "sizable_cover", ""),
                        audio == null ? "" : string(audio, "union_cover", "")))));
        if (cover.isEmpty()) {
            JsonObject trans = object(row, "trans_param");
            if (trans != null) cover = image(string(trans, "union_cover"));
        }
        if (name.isEmpty() || ms <= 0) return null;
        return new Track(new SongRef(SOURCE, hash), name, artists, ms, cover);
    }
    private static String hashOf(JsonObject row) {
        JsonObject audio = object(row, "audio_info");
        for (String key : List.of("hash", "Hash", "filehash", "FileHash", "fileHash", "audio_hash", "audioHash")) {
            String value = string(row, key).trim().toUpperCase(Locale.ROOT);
            if (HASH.matcher(value).matches()) return value;
        }
        if (audio != null) for (String key : List.of("hash_128", "hash")) {
            String value = string(audio, key).trim().toUpperCase(Locale.ROOT);
            if (HASH.matcher(value).matches()) return value;
        }
        return null;
    }
    private static long durationMs(JsonObject row) {
        long ms = number(row, "timelen");
        if (ms <= 0) ms = number(row, "timeLen");
        if (ms <= 0) ms = number(row, "time_length") * 1000L;
        if (ms <= 0) ms = number(row, "duration") * 1000L;
        return ms;
    }
    private static long secondsMs(JsonObject row, String key) { return number(row, key) * 1000L; }
    private static boolean validTrack(Track track) {
        return track.durationMs > 0 && track.name != null && !track.name.isBlank()
                && track.artists != null && !track.artists.isEmpty() && track.coverUrl != null;
    }
    private Map<String, RankInfo> rankList() throws Exception {
        JsonObject root = getJson(mobile + "/api/v3/rank/list?plat=0&withsong=0", MOBILE_HEADERS);
        if (number(root, "status") != 1L) throw new IllegalStateException("Music catalog failed");
        JsonObject data = object(root, "data");
        if (data == null) throw new IllegalStateException("Music catalog failed");
        Map<String, RankInfo> out = new LinkedHashMap<>();
        for (JsonElement element : array(data, "info")) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            long id = number(row, "rankid");
            String name = cleanText(string(row, "rankname"), 200);
            if (id <= 0 || name.isEmpty()) continue;
            out.putIfAbsent(Long.toString(id), new RankInfo(name, image(string(row, "imgurl")),
                    (int) Math.min(Integer.MAX_VALUE, number(row, "count"))));
        }
        return out;
    }
    private RankInfo rankInfo(String id) {
        synchronized (rankCache) {
            CacheEntry cached = rankCache.get(id);
            if (cached != null && System.currentTimeMillis() - cached.at() < 5 * 60_000L) return cached.info();
        }
        try {
            Map<String, RankInfo> list = rankList();
            synchronized (rankCache) {
                long now = System.currentTimeMillis();
                for (Map.Entry<String, RankInfo> entry : list.entrySet()) rankCache.put(entry.getKey(), new CacheEntry(entry.getValue(), now));
                CacheEntry cached = rankCache.get(id);
                if (cached != null) return cached.info();
            }
        } catch (Exception ignored) { /* Fall back to a generic title when the rank list is unavailable. */ }
        return new RankInfo("", "", 0);
    }
    private JsonObject getJson(String url, Map<String, String> headers) throws Exception {
        Response response = transport.get(url, headers);
        if (response.status() < 200 || response.status() >= 300) throw new IllegalStateException("Music provider is unavailable");
        if (response.body().length > 4 * 1024 * 1024) throw new IllegalStateException("Music response is too large");
        JsonElement parsed = JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8).trim());
        if (!parsed.isJsonObject()) throw new IllegalStateException("Music provider is unavailable");
        return parsed.getAsJsonObject();
    }
    private static void requireSource(String source) {
        if (!SOURCE.equals(source)) throw new IllegalArgumentException("Unsupported music source or song ID");
    }
    private static void requireKind(String kind) {
        if (!"charts".equals(kind) && !"playlists".equals(kind)) throw new IllegalArgumentException("Invalid playlist");
    }
    private static long numericId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid playlist");
        try { return Long.parseLong(id); } catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid playlist"); }
    }
    private static String image(String raw) {
        if (raw == null) return "";
        String value = raw.replace("{size}", "300").trim();
        if (value.startsWith("//")) value = "https:" + value;
        else if (value.startsWith("http://")) value = "https://" + value.substring(7);
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getUserInfo() == null && value.length() <= 2048) return value;
        } catch (Exception ignored) { }
        return "";
    }
    private static String cleanText(String value, int max) {
        if (value == null) return "";
        String cleaned = value.replaceAll("<[^>]*>", "").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .chars().filter(c -> !Character.isISOControl(c)).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
        return cleaned.length() > max ? cleaned.substring(0, max).strip() : cleaned;
    }
    private static List<String> parseArtists(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[、/&]")) {
            String name = cleanText(part, 80);
            if (!name.isEmpty() && !out.contains(name)) out.add(name);
            if (out.size() >= 8) break;
        }
        return out;
    }
    private static String fileNameTitle(String filename) {
        int at = filename.indexOf(" - ");
        return at >= 0 ? filename.substring(at + 3).strip() : filename.strip();
    }
    private static String fileNameArtist(String filename) {
        int at = filename.indexOf(" - ");
        return at >= 0 ? filename.substring(0, at).strip() : "";
    }
    private static String encode(String value) { return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8); }
    private static String firstNonEmpty(String first, String second) { return first == null || first.isEmpty() ? (second == null ? "" : second) : first; }
    private static JsonObject object(JsonObject root, String key) {
        return root.has(key) && root.get(key).isJsonObject() ? root.getAsJsonObject(key) : null;
    }
    private static JsonArray array(JsonObject root, String key) {
        return root.has(key) && root.get(key).isJsonArray() ? root.getAsJsonArray(key) : new JsonArray();
    }
    private static String string(JsonObject row, String key) { return string(row, key, ""); }
    private static String string(JsonObject row, String key, String fallback) {
        JsonElement value = row.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return fallback;
        return value.getAsString();
    }
    private static long number(JsonObject row, String key) {
        JsonElement value = row.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return 0L;
        try { return value.getAsLong(); } catch (Exception e) {
            try { return (long) value.getAsDouble(); } catch (Exception ignored) { return 0L; }
        }
    }
    private static boolean bool(JsonObject row, String key) {
        JsonElement value = row.get(key);
        if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) return false;
        try { return value.getAsBoolean(); } catch (Exception e) { return false; }
    }
}
