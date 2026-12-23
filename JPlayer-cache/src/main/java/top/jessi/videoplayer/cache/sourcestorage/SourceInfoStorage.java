package top.jessi.videoplayer.cache.sourcestorage;

/**
 * Storage for {@link SourceInfo}.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public interface SourceInfoStorage {

    SourceInfo get(String url);

    void put(String url, SourceInfo sourceInfo);

    /** Remove metadata when the corresponding cache is explicitly cleared. */
    default void remove(String url) { }

    /** Remove all metadata when the cache is explicitly cleared. */
    default void clear() { }

    void release();
}
