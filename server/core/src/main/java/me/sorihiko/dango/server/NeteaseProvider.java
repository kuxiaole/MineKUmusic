package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Resolves audio using the server account's ordinary playback entitlement. */
public final class NeteaseProvider implements MusicProvider {
    private static final int LOOKUP_CHUNK = 100;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Path directory;
    private final URI origin;

    public NeteaseProvider() { this(null); }
    public NeteaseProvider(Path directory) { this(directory, URI.create("https://music.163.com")); }
    NeteaseProvider(Path directory, URI origin) { this.directory = directory; this.origin = origin; }

    private JsonObject get(String path, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(origin.resolve(path))
                .timeout(Duration.ofSeconds(15)).header("User-Agent", "Mozilla/5.0")
                .header("Referer", "https://music.163.com/").GET();
        if (!cookie.isEmpty()) builder.header("Cookie", cookie);
        HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream input = response.body()) {
            if (response.statusCode() == 401 || response.statusCode() == 403) throw loginRejected();
            if (response.statusCode() != 200) throw new IllegalStateException("Music provider is unavailable");
            byte[] bytes = input.readNBytes(2 * 1024 * 1024 + 1);
            if (bytes.length > 2 * 1024 * 1024) throw new IllegalStateException("Music response is too large");
            JsonObject body = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            long code = MusicProtocol.number(body, "code", 200);
            if (code == 301 || code == 401 || code == 403) throw loginRejected();
            return body;
        }
    }
    @Override public Search search(String query, int page, int pageSize) throws Exception {
        if (page < 0 || page > 100 || pageSize < 1 || pageSize > MusicProtocol.PAGE_SIZE) throw new IllegalArgumentException("Invalid search page");
        int offset = page * pageSize;
        JsonObject response = get("/api/cloudsearch/pc?s=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&type=1&limit=" + pageSize + "&offset=" + offset, NeteaseCookie.load(directory));
        if (!response.has("result")) throw new IllegalStateException("Music search failed");
        JsonObject result = response.getAsJsonObject("result");
        List<Track> tracks = new ArrayList<>();
        if (result.has("songs")) for (JsonElement item : result.getAsJsonArray("songs")) tracks.add(track(item.getAsJsonObject()));
        return new Search(tracks, MusicProtocol.number(result, "songCount", 0) > offset + tracks.size());
    }
    @Override public boolean supportsCatalog(String source) { return "netease".equals(source); }
    @Override public Catalog catalog(String source, String kind, int page) throws Exception {
        requireSource(source);
        requireKind(kind);
        if (page < 0 || page > 100) throw new IllegalArgumentException("Invalid playlist page");
        if (page > 0) return new Catalog(List.of(), false);
        String cookie = NeteaseCookie.load(directory);
        if (kind.equals("charts")) {
            JsonObject response = get("/api/toplist", cookie);
            JsonArray list = response.getAsJsonArray("list");
            if (list == null) throw new IllegalStateException("Music catalog failed");
            List<Playlist> items = new ArrayList<>();
            for (JsonElement element : list) {
                if (!element.isJsonObject()) continue;
                JsonObject row = element.getAsJsonObject();
                long id = MusicProtocol.number(row, "id", 0);
                String name = MusicProtocol.string(row, "name", "").strip();
                if (id <= 0 || name.isEmpty()) continue;
                items.add(new Playlist(Long.toString(id), name, MusicProtocol.string(row, "coverImgUrl", ""), count(row, "trackCount"), ""));
            }
            return new Catalog(items, false);
        }
        JsonObject response = get("/api/personalized/playlist?limit=30", cookie);
        if (!response.has("result") || !response.get("result").isJsonArray()) throw new IllegalStateException("Music catalog failed");
        List<Playlist> items = new ArrayList<>();
        for (JsonElement element : response.getAsJsonArray("result")) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            long id = MusicProtocol.number(row, "id", 0);
            String name = MusicProtocol.string(row, "name", "").strip();
            if (id <= 0 || name.isEmpty()) continue;
            items.add(new Playlist(Long.toString(id), name, MusicProtocol.string(row, "picUrl", ""), count(row, "trackCount"), ""));
        }
        return new Catalog(items, false);
    }
    @Override public PlaylistPage playlist(String source, String kind, String id, int page, int pageSize) throws Exception {
        requireSource(source);
        requireKind(kind);
        long playlistId = playlistId(id);
        if (page < 0 || page > 100 || pageSize < 1 || pageSize > MusicProtocol.PAGE_SIZE)
            throw new IllegalArgumentException("Invalid playlist page");
        String cookie = NeteaseCookie.load(directory);
        Detail detail = detail(playlistId, cookie);
        int total = detail.ids.size();
        int from = page * pageSize;
        if (from >= total)
            return new PlaylistPage(Long.toString(playlistId), detail.name, detail.cover, Math.max(total, detail.trackCount), List.of(), false);
        int to = Math.min(from + pageSize, total);
        List<Track> tracks = songs(detail.ids.subList(from, to), cookie);
        return new PlaylistPage(Long.toString(playlistId), detail.name, detail.cover, Math.max(total, detail.trackCount), tracks, to < total);
    }
    @Override public List<Track> playlistTracks(String source, String kind, String id, int limit) throws Exception {
        requireSource(source);
        requireKind(kind);
        long playlistId = playlistId(id);
        if (limit < 1 || limit > MusicProvider.MAX_PLAYLIST_BATCH) throw new IllegalArgumentException("Invalid playlist page");
        String cookie = NeteaseCookie.load(directory);
        Detail detail = detail(playlistId, cookie);
        return songs(detail.ids.subList(0, Math.min(limit, detail.ids.size())), cookie);
    }
    private static void requireSource(String source) {
        if (!"netease".equals(source)) throw new IllegalArgumentException("Unsupported music source or song ID");
    }
    private static void requireKind(String kind) {
        if (!"charts".equals(kind) && !"playlists".equals(kind)) throw new IllegalArgumentException("Invalid playlist");
    }
    private static long playlistId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid playlist");
        try { return Long.parseLong(id); } catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid playlist"); }
    }
    private static int count(JsonObject row, String key) {
        long value = MusicProtocol.number(row, key, 0);
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }
    private record Detail(String name, String cover, int trackCount, List<Long> ids) {}
    private Detail detail(long playlistId, String cookie) throws Exception {
        JsonObject response = get("/api/v6/playlist/detail?id=" + playlistId + "&n=1&s=0", cookie);
        JsonObject playlist = response.has("playlist") && response.get("playlist").isJsonObject() ? response.getAsJsonObject("playlist") : null;
        if (playlist == null) throw new IllegalStateException("Playlist not found");
        String name = MusicProtocol.string(playlist, "name", "").strip();
        if (name.isEmpty()) throw new IllegalStateException("Playlist not found");
        List<Long> ids = new ArrayList<>();
        if (playlist.has("trackIds") && playlist.get("trackIds").isJsonArray()) {
            for (JsonElement element : playlist.getAsJsonArray("trackIds")) {
                if (!element.isJsonObject()) continue;
                long trackId = MusicProtocol.number(element.getAsJsonObject(), "id", 0);
                if (trackId > 0) ids.add(trackId);
            }
        }
        if (ids.isEmpty() && playlist.has("tracks") && playlist.get("tracks").isJsonArray()) {
            for (JsonElement element : playlist.getAsJsonArray("tracks")) {
                if (!element.isJsonObject()) continue;
                long trackId = MusicProtocol.number(element.getAsJsonObject(), "id", 0);
                if (trackId > 0) ids.add(trackId);
            }
        }
        return new Detail(name, MusicProtocol.string(playlist, "coverImgUrl", ""), count(playlist, "trackCount"), ids);
    }
    private List<Track> songs(List<Long> ids, String cookie) throws Exception {
        if (ids.isEmpty()) return List.of();
        Map<Long, Track> found = details(ids, cookie);
        List<Track> ordered = new ArrayList<>();
        for (long id : ids) {
            Track track = found.get(id);
            if (track != null) ordered.add(track);
        }
        return ordered;
    }
    private static List<List<Long>> chunks(List<Long> ids) {
        List<List<Long>> chunks = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += LOOKUP_CHUNK) chunks.add(ids.subList(from, Math.min(from + LOOKUP_CHUNK, ids.size())));
        return chunks;
    }
    private Map<Long, Track> details(List<Long> ids, String cookie) throws Exception {
        Map<Long, Track> found = new LinkedHashMap<>();
        for (List<Long> chunk : chunks(ids)) found.putAll(detailsChunk(chunk, cookie));
        return found;
    }
    private Map<Long, Track> detailsChunk(List<Long> ids, String cookie) throws Exception {
        if (ids.isEmpty()) return Map.of();
        JsonArray refs = new JsonArray();
        for (long id : ids) {
            JsonObject row = new JsonObject();
            row.addProperty("id", id);
            refs.add(row);
        }
        JsonObject response = get("/api/v3/song/detail?c=" + URLEncoder.encode(refs.toString(), StandardCharsets.UTF_8), cookie);
        JsonArray songs = response.getAsJsonArray("songs");
        if (songs == null) throw new IllegalStateException("Music catalog failed");
        Map<Long, Track> found = new LinkedHashMap<>();
        for (JsonElement element : songs) {
            if (!element.isJsonObject()) continue;
            Track track = track(element.getAsJsonObject());
            if (track.id > 0 && !track.name.isBlank() && track.durationMs > 0) found.put(track.id, track);
        }
        return found;
    }
    private Map<Long, JsonObject> playback(List<Long> ids, String cookie) throws Exception {
        Map<Long, JsonObject> rows = new LinkedHashMap<>();
        for (List<Long> chunk : chunks(ids)) rows.putAll(playbackChunk(chunk, cookie));
        return rows;
    }
    private Map<Long, JsonObject> playbackChunk(List<Long> ids, String cookie) throws Exception {
        if (ids.isEmpty()) return Map.of();
        String list = "[" + String.join(",", ids.stream().map(String::valueOf).toList()) + "]";
        JsonObject response = get("/api/song/enhance/player/url?ids=" + URLEncoder.encode(list, StandardCharsets.UTF_8) + "&br=192000", cookie);
        JsonArray data = response.getAsJsonArray("data");
        if (data == null) throw unavailable(cookie);
        Map<Long, JsonObject> rows = new LinkedHashMap<>();
        for (JsonElement element : data) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            long id = MusicProtocol.number(row, "id", 0);
            if (id > 0) rows.put(id, row);
        }
        return rows;
    }
    private Audio audio(Track track, JsonObject audio, String cookie, boolean withLyrics) throws Exception {
        if (audio == null) throw unavailable(cookie);
        String url = MusicProtocol.string(audio, "url", "");
        String type = MusicProtocol.string(audio, "type", "");
        boolean trial = audio.has("freeTrialInfo") && !audio.get("freeTrialInfo").isJsonNull();
        if (url.isEmpty() || MusicProtocol.number(audio, "code", 200) != 200) throw unavailable(cookie);
        if (trial) throw new IllegalStateException("NetEase returned only a preview; check the server account's playback rights");
        if (!type.equalsIgnoreCase("mp3") || track.durationMs <= 0)
            throw new IllegalStateException("This song has no complete MP3 available for channel playback");
        URI uri = URI.create(url);
        if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
            throw new IllegalStateException("Unsupported audio address");
        String lrc = "", yrc = "";
        if (withLyrics) {
            try {
                JsonObject lyrics = get("/api/song/lyric?id=" + track.id + "&lv=-1&kv=-1&tv=-1&yv=-1", cookie);
                lrc = lyric(lyrics, "lrc"); yrc = lyric(lyrics, "yrc");
            } catch (Exception ignored) { /* Lyrics are optional; audio remains playable. */ }
        }
        return new Audio(track, url, lrc, yrc);
    }
    @Override public Audio resolve(long id) throws Exception {
        if (id <= 0) throw new IllegalArgumentException("Invalid song ID");
        String cookie = NeteaseCookie.load(directory);
        Track track = details(List.of(id), cookie).get(id);
        if (track == null) throw new IllegalStateException("Song not found");
        return audio(track, playback(List.of(id), cookie).get(id), cookie, true);
    }
    @Override public Resolution resolveBatch(List<SongRef> songs) {
        List<Audio> resolved = new ArrayList<>();
        int failed = 0;
        List<Long> ordered = new ArrayList<>();
        for (SongRef song : songs) {
            long id = 0;
            try {
                requireSource(song.source);
                id = Long.parseLong(song.nativeId);
                if (id <= 0) id = 0;
            } catch (Exception ignored) { }
            if (id <= 0) failed++;
            ordered.add(id);
        }
        List<Long> ids = ordered.stream().filter(id -> id > 0).distinct().toList();
        if (ids.isEmpty()) return new Resolution(resolved, failed);
        try {
            String cookie = NeteaseCookie.load(directory);
            Map<Long, Track> found = new LinkedHashMap<>();
            Map<Long, JsonObject> playback = new LinkedHashMap<>();
            for (List<Long> chunk : chunks(ids)) {
                try { found.putAll(detailsChunk(chunk, cookie)); } catch (Exception ignored) { /* Count each song as failed below. */ }
            }
            for (List<Long> chunk : chunks(ids)) {
                try { playback.putAll(playbackChunk(chunk, cookie)); } catch (Exception ignored) { /* Count each song as failed below. */ }
            }
            boolean withLyrics = true;
            for (long id : ordered) {
                if (id <= 0) continue;
                try {
                    Track track = found.get(id);
                    if (track == null) throw new IllegalStateException("Song not found");
                    resolved.add(audio(track, playback.get(id), cookie, withLyrics));
                    withLyrics = false;
                } catch (Exception ignored) { failed++; }
            }
        } catch (Exception ignored) {
            failed += (int) ordered.stream().filter(id -> id > 0).count();
        }
        return new Resolution(resolved, failed);
    }
    private static IllegalStateException loginRejected() {
        return new IllegalStateException("Server NetEase login expired or was rejected; update the server Cookie");
    }
    private static IllegalStateException unavailable(String cookie) {
        return new IllegalStateException(cookie.isEmpty()
                ? "No complete playback URL; VIP songs require a server NetEase Cookie with playback rights"
                : "Server NetEase account cannot play this song; check login, membership and song availability");
    }
    private String lyric(JsonObject json, String field) {
        return json.has(field) && json.get(field).isJsonObject() ? MusicProtocol.string(json.getAsJsonObject(field), "lyric", "") : "";
    }
    private Track track(JsonObject song) {
        JsonArray artists = song.has("ar") ? song.getAsJsonArray("ar") : song.getAsJsonArray("artists");
        List<String> names = new ArrayList<>();
        if (artists != null) for (JsonElement artist : artists) names.add(MusicProtocol.string(artist.getAsJsonObject(), "name", ""));
        JsonObject album = song.has("al") ? song.getAsJsonObject("al") : song.getAsJsonObject("album");
        return new Track(MusicProtocol.number(song, "id", 0), MusicProtocol.string(song, "name", ""), names,
                MusicProtocol.number(song, "dt", MusicProtocol.number(song, "duration", 0)),
                album == null ? "" : MusicProtocol.string(album, "picUrl", ""));
    }
    @Override public void close() { http.shutdownNow(); }
}
