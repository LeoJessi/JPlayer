package top.jessi.videoplayer.cache.source;
import top.jessi.videoplayer.cache.ProxyCacheException;

/**
 * Source for proxy.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public interface Source {

    /**
     * Opens source. Source should be open before using {@link #read(byte[])}
     *
     * @param offset offset in bytes for source.
     * @throws ProxyCacheException if error occur while opening source.
     */
    void open(long offset) throws ProxyCacheException;

    /**
     * Returns length bytes or <b>negative value</b> if length is unknown.
     *
     * @return bytes length
     * @throws ProxyCacheException if error occur while fetching source data.
     */
    long length() throws ProxyCacheException;

    /** Returns a previously discovered length without performing network I/O. */
    default long knownLength() {
        return -1;
    }

    /** Whether EOF of the currently opened response proves the end of the resource. */
    default boolean isEofAtResourceEnd() {
        return false;
    }

    /**
     * Read data to byte buffer from source with current offset.
     *
     * @param buffer a buffer to be used for reading data.
     * @return a count of read bytes
     * @throws ProxyCacheException if error occur while reading source.
     */
    int read(byte[] buffer) throws ProxyCacheException;

    /**
     * Requests cancellation from another thread without closing the read stream there.
     * The owning read thread remains responsible for calling {@link #close()}.
     */
    default void cancel() {
    }

    /**
     * Closes source and release resources. Every opened source should be closed.
     *
     * @throws ProxyCacheException if error occur while closing source.
     */
    void close() throws ProxyCacheException;

    /**
     * Returns source url or {@code null} if it is unknown (e.g. in-memory source).
     *
     * @return source url or {@code null}.
     */
    default String getUrl() {
        return null;
    }

    /**
     * Returns source mime type or {@code null} if it is unknown.
     *
     * @return source mime type or {@code null}.
     * @throws ProxyCacheException if error occur while fetching source data.
     */
    default String getMime() throws ProxyCacheException {
        return null;
    }
}
