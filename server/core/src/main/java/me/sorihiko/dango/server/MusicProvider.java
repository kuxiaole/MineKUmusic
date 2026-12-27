package me.sorihiko.dango.server;

import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import java.util.ArrayList;
import java.util.List;

public interface MusicProvider extends AutoCloseable {
    /** Upper bound for songs fetched or accepted in one playlist batch request. */
    int MAX_PLAYLIST_BATCH = 2000;
    record Search(List<Track> tracks, boolean hasNext) {}
    record Audio(Track track, String url, String lrc, String yrc) {}
    /** Catalog entry for a chart or recommended/public playlist; chart entries may carry a group name. */
    record Playlist(String id, String name, String coverUrl, int trackCount, String group) {}
    record Catalog(List<Playlist> items, boolean hasNext) {}
    record PlaylistPage(String id, String name, String coverUrl, int trackCount, List<Track> tracks, boolean hasNext) {}
    /** Resolved audio for a batch request; failed entries are counted instead of aborting the batch. */
    record Resolution(List<Audio> resolved, int failed) {}
    default List<String> sources() { return List.of("netease"); }
    /** Whether catalog and playlist browsing is available for this source. */
    default boolean supportsCatalog(String source) { return false; }
    /** Fingerprint of credentials not managed by ServerAccounts (Kugou), used for audio cache invalidation. */
    default String accountGeneration(String source) { return ""; }
    default Search search(String query, int page) throws Exception { return search(query, page, MusicProtocol.PAGE_SIZE); }
    Search search(String query, int page, int pageSize) throws Exception;
    Audio resolve(long id) throws Exception;
    default Search search(String source, String query, int page, int pageSize) throws Exception {
        if (!"netease".equals(source)) throw new IllegalArgumentException("Unsupported music source or song ID");
        return search(query, page, pageSize);
    }
    default Audio resolve(SongRef song) throws Exception {
        if (!"netease".equals(song.source)) throw new IllegalArgumentException("Unsupported music source or song ID");
        return resolve(Long.parseLong(song.nativeId));
    }
    /** Charts (kind "charts") or recommended/public playlists (kind "playlists") for a source. */
    default Catalog catalog(String source, String kind, int page) throws Exception {
        throw new UnsupportedOperationException("Music catalog is unavailable");
    }
    /** One page of a chart or playlist; pageSize is at most {@link MusicProtocol#PAGE_SIZE}. */
    default PlaylistPage playlist(String source, String kind, String id, int page, int pageSize) throws Exception {
        throw new UnsupportedOperationException("Music catalog is unavailable");
    }
    /** Providers can batch metadata and playback lookups; the default validates each song separately. */
    default Resolution resolveBatch(List<SongRef> songs) {
        List<Audio> resolved = new ArrayList<>();
        int failed = 0;
        for (SongRef song : songs) {
            try { resolved.add(resolve(song)); }
            catch (Exception ignored) { failed++; }
        }
        return new Resolution(resolved, failed);
    }
    /** First tracks of a chart or playlist for a batch request; limit is at most {@link #MAX_PLAYLIST_BATCH}. */
    default List<Track> playlistTracks(String source, String kind, String id, int limit) throws Exception {
        if (limit < 1 || limit > MAX_PLAYLIST_BATCH) throw new IllegalArgumentException("Invalid playlist page");
        List<Track> tracks = new ArrayList<>();
        for (int page = 0; tracks.size() < limit && page <= 100; page++) {
            PlaylistPage found = playlist(source, kind, id, page, MusicProtocol.PAGE_SIZE);
            if (found == null || found.tracks() == null || found.tracks().isEmpty()) break;
            for (Track track : found.tracks()) {
                if (tracks.size() >= limit) break;
                tracks.add(track);
            }
            if (!found.hasNext()) break;
        }
        return tracks;
    }
    @Override default void close() {}
}
