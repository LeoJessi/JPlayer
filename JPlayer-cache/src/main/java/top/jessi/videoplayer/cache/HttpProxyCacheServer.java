package top.jessi.videoplayer.cache;

import android.content.Context;
import android.net.Uri;
import android.os.Looper;

import top.jessi.videoplayer.cache.file.DiskUsage;
import top.jessi.videoplayer.cache.file.FileNameGenerator;
import top.jessi.videoplayer.cache.file.Md5FileNameGenerator;
import top.jessi.videoplayer.cache.file.TotalCountLruDiskUsage;
import top.jessi.videoplayer.cache.file.TotalSizeLruDiskUsage;
import top.jessi.videoplayer.cache.headers.EmptyHeadersInjector;
import top.jessi.videoplayer.cache.headers.HeaderInjector;
import top.jessi.videoplayer.player.JPlayer;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfoStorage;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfoStorageFactory;

import java.io.File;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.TrustManager;

import static top.jessi.videoplayer.cache.internal.Preconditions.checkAllNotNull;
import static top.jessi.videoplayer.cache.internal.Preconditions.checkNotNull;
import top.jessi.videoplayer.cache.source.SourceFactory;
import top.jessi.videoplayer.cache.source.HttpUrlSourceFactory;
import top.jessi.videoplayer.cache.internal.Config;
import top.jessi.videoplayer.cache.internal.GetRequest;
import top.jessi.videoplayer.cache.internal.Pinger;
import top.jessi.videoplayer.cache.internal.HttpProxyCacheServerClients;
import top.jessi.videoplayer.cache.internal.IgnoreHostProxySelector;
import top.jessi.videoplayer.cache.internal.ProxyCacheUtils;
import top.jessi.videoplayer.cache.internal.StorageUtils;
import top.jessi.videoplayer.cache.internal.Logger;
import top.jessi.videoplayer.cache.internal.BlockedUrlStore;

/**
 * Simple lightweight proxy server with file caching support that handles HTTP requests.
 * Typical usage:
 * <pre><code>
 * public onCreate(Bundle state) {
 *      super.onCreate(state);
 *
 *      HttpProxyCacheServer proxy = getProxy();
 *      String proxyUrl = proxy.getProxyUrl(VIDEO_URL);
 *      videoView.setVideoPath(proxyUrl);
 * }
 *
 * private HttpProxyCacheServer getProxy() {
 * // should return single instance of HttpProxyCacheServer shared for whole app.
 * }
 * </code></pre>
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public class HttpProxyCacheServer {

    /** Receives source metadata discovered while a bounded cache range is opened. */
    public interface RangePreloadListener {
        void onSourceLengthKnown(long sourceLength);
    }

    private static final String PROXY_HOST = "127.0.0.1";

    private static volatile HttpProxyCacheServer sInstance;

    private final Object clientsLock = new Object();
    private final String proxyToken = UUID.randomUUID().toString();
    private final ExecutorService socketProcessor = new ThreadPoolExecutor(8, 8, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(32));
    private final Map<String, HttpProxyCacheServerClients> clientsMap = new ConcurrentHashMap<>();
    /** URL request admission state, guarded by clientsLock. */
    private final BlockedUrlStore mBlockedRequestUrls;
    private final Map<String, Long> mRequestSequenceFloor = new HashMap<>();
    private long mAcceptedRequestSequence;
    private long mGlobalRequestSequenceFloor;
    /** Accepted sockets which can still be waiting for admission. */
    private final TreeSet<Long> mPendingRequestSequences = new TreeSet<>();
    private final ServerSocket serverSocket;
    private final int port;
    private final Thread waitConnectionThread;
    private final Config config;
    private final Pinger pinger;
    private volatile boolean mShutdown;

    public HttpProxyCacheServer(Context context) {
        this(new Builder(context).buildConfig());
    }

    /**
     * Returns the process-wide shared instance, creating it on first call.
     * <p>
     * Use this instead of building multiple {@link HttpProxyCacheServer} instances:
     * each instance opens its own local port and may use a different cache directory,
     * which makes preload and playback hit different caches.
     *
     * @param context any context; its application context is used.
     * @return the shared {@link HttpProxyCacheServer} instance.
     */
    public static synchronized HttpProxyCacheServer getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new Builder(context.getApplicationContext()).build();
        }
        return sInstance;
    }

    private HttpProxyCacheServer(Config config) {
        this.config = checkNotNull(config);
        this.mBlockedRequestUrls = new BlockedUrlStore(config.requestStateRoot);
        try {
            InetAddress inetAddress = InetAddress.getByName(PROXY_HOST);
            this.serverSocket = new ServerSocket(0, 8, inetAddress);
            this.port = serverSocket.getLocalPort();
            IgnoreHostProxySelector.install(PROXY_HOST, port);
            this.pinger = new Pinger(PROXY_HOST, port);
            CountDownLatch startSignal = new CountDownLatch(1);
            this.waitConnectionThread = new Thread(new WaitRequestsRunnable(startSignal));
            this.waitConnectionThread.start();
            startSignal.await(); // freeze thread, wait for server starts
        } catch (IOException | InterruptedException e) {
            socketProcessor.shutdown();
            throw new IllegalStateException("Error starting local proxy server", e);
        }
    }

    /**
     * Returns url that wrap original url and should be used for client (MediaPlayer, ExoPlayer, etc).
     * <p>
     * If file for this url is fully cached (it means method {@link #isCached(String)} returns {@code true})
     * then file:// uri to cached file will be returned.
     * <p>
     * Calling this method has same effect as calling {@link #getProxyUrl(String, boolean)} with 2nd parameter set to {@code true}.
     *
     * @param url a url to file that should be cached.
     * @return a wrapped by proxy url if file is not fully cached or url pointed to cache file otherwise.
     */
    public String getProxyUrl(String url) {
        return getProxyUrl(url, true);
    }

    /**
     * Returns url that wrap original url and should be used for client (MediaPlayer, ExoPlayer, etc).
     * <p>
     * If parameter {@code allowCachedFileUri} is {@code true} and file for this url is fully cached
     * (it means method {@link #isCached(String)} returns {@code true}) then file:// uri to cached file will be returned.
     *
     * @param url                a url to file that should be cached.
     * @param allowCachedFileUri {@code true} if allow to return file:// uri if url is fully cached
     * @return a wrapped by proxy url if file is not fully cached or url pointed to cache file otherwise (if {@code allowCachedFileUri} is {@code true}).
     */
    public String getProxyUrl(String url, boolean allowCachedFileUri) {
        if (url != null) {
            resumeRequestUrl(url);
        }
        if (allowCachedFileUri && isCached(url)) {
            File cacheFile = getCacheFile(url);
            touchFileSafely(cacheFile);
            return Uri.fromFile(cacheFile).toString();
        }
        // 服务端构造完成后已经监听本地端口，避免每次获取播放地址都同步 Ping。
        return !mShutdown && !serverSocket.isClosed() ? appendToProxyUrl(url) : url;
    }

    public void registerCacheListener(CacheListener cacheListener, String url) {
        checkAllNotNull(cacheListener, url);
        synchronized (clientsLock) {
            try {
                getClients(url).registerCacheListener(cacheListener);
            } catch (ProxyCacheException e) {
                Logger.warn("Error registering cache listener");
            }
        }
    }

    public void unregisterCacheListener(CacheListener cacheListener, String url) {
        checkAllNotNull(cacheListener, url);
        synchronized (clientsLock) {
            HttpProxyCacheServerClients clients = clientsMap.get(url);
            if (clients != null) {
                clients.unregisterCacheListener(cacheListener);
                removeIdleClientsLocked(url, clients);
            }
        }
    }

    public void unregisterCacheListener(CacheListener cacheListener) {
        checkNotNull(cacheListener);
        synchronized (clientsLock) {
            for (Map.Entry<String, HttpProxyCacheServerClients> entry : clientsMap.entrySet()) {
                entry.getValue().unregisterCacheListener(cacheListener);
                removeIdleClientsLocked(entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * Checks is cache contains fully cached file for particular url.
     *
     * @param url an url cache file will be checked for.
     * @return {@code true} if cache contains fully cached file for passed in parameters url.
     */
    public boolean isCached(String url) {
        checkNotNull(url, "Url can't be null!");
        return getCacheFile(url).exists();
    }

    public void shutdown() {
        synchronized (HttpProxyCacheServer.class) {
            if (mShutdown) {
                return;
            }
            mShutdown = true;
            Logger.info("Shutdown proxy server");

            shutdownClients();

            synchronized (clientsLock) {
                mBlockedRequestUrls.close();
            }

            config.sourceInfoStorage.release();

            waitConnectionThread.interrupt();
            try {
                if (!serverSocket.isClosed()) {
                    serverSocket.close();
                }
            } catch (IOException e) {
                onError(new ProxyCacheException("Error shutting down proxy server", e));
            } finally {
                // 关闭尚未开始处理的 accepted socket，避免 shutdownNow 丢弃任务时泄漏 socket。
                for (Runnable pending : socketProcessor.shutdownNow()) {
                    if (pending instanceof SocketProcessorRunnable) {
                        SocketProcessorRunnable task = (SocketProcessorRunnable) pending;
                        finishPendingRequest(task.requestSequence);
                        releaseSocket(task.socket);
                    }
                }
                config.diskUsage.shutdown();
                pinger.shutdown();
                if (sInstance == this) {
                    sInstance = null;
                }
            }
        }
    }

    private String appendToProxyUrl(String url) {
        return String.format(Locale.US, "http://%s:%d/%s/%s", PROXY_HOST, port,
                proxyToken, ProxyCacheUtils.encode(url));
    }

    public File getCacheFile(String url) {
        return config.generateCacheFile(url);
    }

    public File getTempCacheFile(String url) {
        File file = getCacheFile(url);
        return new File(file.getParentFile(), file.getName() + ".download");
    }

    public File getCacheRoot() {
        return config.cacheRoot;
    }

    /**
     * 直接从源站读取指定 Range 并写入该 URL 的共享稀疏缓存。
     * <p>与代理播放的顺序 SourceReader 分开，避免尾部 moov Range 排在头部下载之后。
     */
    public long preloadRange(String url, long offset, long maxBytes, AtomicBoolean canceled)
            throws ProxyCacheException {
        return preloadRange(url, offset, maxBytes, canceled, null);
    }

    /**
     * Directly reads a bounded source range into the URL's shared sparse cache.
     * The listener runs on the calling thread after the source response exposes its length.
     */
    public long preloadRange(String url, long offset, long maxBytes, AtomicBoolean canceled,
                             RangePreloadListener listener) throws ProxyCacheException {
        checkNotNull(url);
        checkNotNull(canceled);
        if (offset < 0 || maxBytes <= 0 || canceled.get()) {
            return 0;
        }
        HttpProxyCacheServerClients clients;
        synchronized (clientsLock) {
            if (mShutdown || !isRequestUrlOpenLocked(url) || canceled.get()) {
                return 0;
            }
            clients = getClients(url);
            clients.reserve();
        }
        try {
            return clients.preloadRange(offset, maxBytes, canceled, listener);
        } finally {
            releaseClients(url, clients);
        }
    }

    /** Re-opens a URL for a new speculative preload task. */
    public void resumePreloadUrl(String url) {
        resumeRequestUrl(url);
    }

    private void resumeRequestUrl(String url) {
        if (url == null || mShutdown) return;
        synchronized (clientsLock) {
            if (mShutdown) return;
            if (mBlockedRequestUrls.remove(url)) {
                mRequestSequenceFloor.put(url, mAcceptedRequestSequence);
                pruneRequestFloorsLocked();
            }
        }
    }

    private boolean isRequestUrlOpenLocked(String url) {
        return !mShutdown && !mBlockedRequestUrls.contains(url);
    }

    /**
     * 取消指定 URL 正在执行的独立 Range 缓存任务。
     */
    public void cancelRangePreload(String url) {
        if (url == null) {
            return;
        }
        HttpProxyCacheServerClients clients = clientsMap.get(url);
        if (clients != null) {
            clients.cancelRangePreload();
        }
    }

    /**
     * Stops active proxy readers and rejects queued sockets for the supplied URLs only.
     * Large cancellation histories use temporary disk storage and can perform synchronous I/O.
     */
    public void cancelRequestsForUrls(Collection<String> urls) {
        if (urls == null || urls.isEmpty()) return;
        synchronized (clientsLock) {
            if (mShutdown) return;
            mBlockedRequestUrls.addAll(urls);
            for (String url : urls) {
                if (url == null || url.isEmpty()) continue;
                mRequestSequenceFloor.put(url, mAcceptedRequestSequence);
                HttpProxyCacheServerClients clients = clientsMap.remove(url);
                if (clients != null) {
                    clients.shutdown();
                }
            }
            pruneRequestFloorsLocked();
        }
    }

    /**
     * Cancels independent range-preload sources for this URL.
     * @deprecated Use {@link #cancelRangePreload(String)} to make the task-scoped behavior clear.
     */
    @Deprecated
    public void cancelPreload(String url) {
        if (url == null) {
            return;
        }
        HttpProxyCacheServerClients clients = clientsMap.get(url);
        if (clients != null) {
            clients.cancelPreload();
        }
    }

    /**
     * Returns total disk space (in bytes) currently occupied by cache.
     * <p>
     * Both completed cache files and unfinished {@code .download} temp files are counted.
     * The result is a real-time snapshot.
     *
     * @return total size in bytes of all cache files, or {@code 0} if the cache directory is missing.
     * @throws IllegalStateException if called on the main thread, because this method performs disk IO.
     */
    public long getCacheSize() {
        checkNotMainThread();
        return countDirSize(config.cacheRoot);
    }

    /**
     * Deletes all cache files, including unfinished {@code .download} temp files.
     * <p>
     * Active proxy requests are stopped before deletion. Players using a previously returned
     * file URI are outside the proxy's control and should be stopped by the caller first.
     *
     * @return {@code true} if all cache files were deleted successfully.
     */
    public boolean clearAllCache() {
        synchronized (clientsLock) {
            mGlobalRequestSequenceFloor = mAcceptedRequestSequence;
            mRequestSequenceFloor.clear();
            for (HttpProxyCacheServerClients clients : clientsMap.values()) {
                clients.shutdown();
            }
            clientsMap.clear();
            boolean deleted = StorageUtils.deleteFiles(config.cacheRoot);
            config.sourceInfoStorage.clear();
            return deleted;
        }
    }

    /**
     * Deletes both the completed cache file and the unfinished {@code .download}
     * temp file for the given url. Active proxy requests for the URL are stopped.
     * Callers should first stop players using a previously returned file URI.
     *
     * @param url the original video url.
     * @return {@code true} if all related files were deleted successfully.
     */
    public boolean clearCacheFile(String url) {
        synchronized (clientsLock) {
            return clearCacheFileLocked(url);
        }
    }

    private boolean clearCacheFileLocked(String url) {
        checkNotNull(url);
        mRequestSequenceFloor.put(url, mAcceptedRequestSequence);
        pruneRequestFloorsLocked();
        HttpProxyCacheServerClients clients = clientsMap.remove(url);
        if (clients != null) clients.shutdown();
        File tempFile = getTempCacheFile(url);
        File cacheFile = getCacheFile(url);
        File tempMetaFile = new File(tempFile.getParentFile(), tempFile.getName() + ".meta");
        File cacheMetaFile = new File(cacheFile.getParentFile(), cacheFile.getName() + ".meta");
        // 两个文件都尝试删除，避免因其中一个失败而漏删另一个
        boolean deletedTemp = StorageUtils.deleteFile(tempFile.getAbsolutePath());
        boolean deletedCache = StorageUtils.deleteFile(cacheFile.getAbsolutePath());
        boolean deletedTempMeta = StorageUtils.deleteFile(tempMetaFile.getAbsolutePath());
        boolean deletedCacheMeta = StorageUtils.deleteFile(cacheMetaFile.getAbsolutePath());
        boolean deletedTempBackup = StorageUtils.deleteFile(tempMetaFile.getAbsolutePath() + ".bak");
        boolean deletedCacheBackup = StorageUtils.deleteFile(cacheMetaFile.getAbsolutePath() + ".bak");
        boolean deletedTempPending = StorageUtils.deleteFile(tempMetaFile.getAbsolutePath() + ".new");
        boolean deletedCachePending = StorageUtils.deleteFile(cacheMetaFile.getAbsolutePath() + ".new");
        config.sourceInfoStorage.remove(url);
        return deletedTemp && deletedCache && deletedTempMeta && deletedCacheMeta
                && deletedTempBackup && deletedCacheBackup && deletedTempPending && deletedCachePending;
    }

    private static void checkNotMainThread() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("getCacheSize() performs disk IO and must not be called on the main thread");
        }
    }

    private static long countDirSize(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0L;
        }
        long total = 0;
        for (File file : files) {
            if (file.isFile()) {
                total += file.length();
            }
        }
        return total;
    }

    private void touchFileSafely(File cacheFile) {
        try {
            config.diskUsage.touch(cacheFile);
        } catch (IOException e) {
            Logger.error("Error touching file " + cacheFile);
        }
    }

    private void shutdownClients() {
        synchronized (clientsLock) {
            for (HttpProxyCacheServerClients clients : clientsMap.values()) {
                clients.shutdown();
            }
            clientsMap.clear();
        }
    }

    private void waitForRequest() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Socket socket = serverSocket.accept();
                Logger.debug("Accept new socket " + socket);
                configureSocket(socket);
                long requestSequence;
                synchronized (clientsLock) {
                    requestSequence = ++mAcceptedRequestSequence;
                    mPendingRequestSequences.add(requestSequence);
                }
                try {
                    socketProcessor.execute(new SocketProcessorRunnable(socket, requestSequence));
                } catch (RejectedExecutionException e) {
                    finishPendingRequest(requestSequence);
                    releaseSocket(socket);
                    if (mShutdown) {
                        break;
                    }
                    Logger.warn("Proxy socket task rejected");
                }
            }
        } catch (IOException e) {
            onError(new ProxyCacheException("Error during waiting connection", e));
        }
    }

    /**
     * 为已接受的 socket 设置读超时。
     * <p>没有该超时，一个连上来却不发完整 HTTP 请求的客户端会永久占住一个代理线程。
     */
    private void configureSocket(Socket socket) {
        if (config.socketTimeoutMs <= 0) {
            return;
        }
        try {
            socket.setSoTimeout(config.socketTimeoutMs);
        } catch (SocketException e) {
            Logger.warn("Unable to set socket timeout: " + e.getMessage());
        }
    }

    private void processSocket(Socket socket, long requestSequence) {
        try {
            GetRequest request = GetRequest.read(socket);
            String url;
            if (pinger.isPingRequest(request.uri)) {
                url = request.uri;
            } else {
                String prefix = proxyToken + "/";
                if (!request.uri.startsWith(prefix)) return;
                try {
                    url = ProxyCacheUtils.decode(request.uri.substring(prefix.length()));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Invalid encoded proxy URL", e);
                }
            }
            HttpProxyCacheServerClients clients = null;
            synchronized (clientsLock) {
                if (!isRequestAllowedLocked(url, requestSequence)) {
                    Logger.debug("Reject stale/canceled proxy URL: " + url);
                    return;
                }
                if (!pinger.isPingRequest(url)) {
                    clients = getClients(url);
                    clients.reserve();
                }
                // The sequence floor is only needed until admission is decided.
                finishPendingRequest(requestSequence);
            }
            Logger.debug("Request to cache proxy: partial=" + request.partial
                    + " offset=" + request.rangeOffset);
            if (pinger.isPingRequest(url)) {
                pinger.responseToPing(socket);
            } else {
                if (clients == null) return;
                try {
                    clients.processRequest(request, socket);
                } finally {
                    releaseClients(url, clients);
                }
            }
        } catch (EOFException e) {
            Logger.debug("Client closed socket before sending complete request headers.");
        } catch (SocketException e) {
            // There is no way to determine that client closed connection http://stackoverflow.com/a/10241044/999458
            // So just to prevent log flooding don't log stacktrace
            Logger.debug("Closing socket… Socket is closed by client.");
        } catch (ProxyCacheException | IOException e) {
            onError(new ProxyCacheException("Error processing request", e));
        } finally {
            finishPendingRequest(requestSequence);
            releaseSocket(socket);
            Logger.debug("Opened connections: " + getClientsCount());
        }
    }

    private boolean isRequestAllowedLocked(String url, long requestSequence) {
        if (mShutdown) return false;
        if (requestSequence <= mGlobalRequestSequenceFloor) return false;
        if (mBlockedRequestUrls.contains(url)) return false;
        Long minimumSequence = mRequestSequenceFloor.get(url);
        return minimumSequence == null || requestSequence > minimumSequence;
    }

    private void finishPendingRequest(long sequence) {
        synchronized (clientsLock) {
            mPendingRequestSequences.remove(sequence);
            pruneRequestFloorsLocked();
        }
    }

    private void pruneRequestFloorsLocked() {
        long oldest = mPendingRequestSequences.isEmpty()
                ? Long.MAX_VALUE : mPendingRequestSequences.first();
        Iterator<Map.Entry<String, Long>> iterator = mRequestSequenceFloor.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue() < oldest) iterator.remove();
        }
    }

    private void releaseClients(String url, HttpProxyCacheServerClients clients) {
        synchronized (clientsLock) {
            if (clients.releaseReservationAndIsIdle()) removeIdleClientsLocked(url, clients);
        }
    }

    private void removeIdleClientsLocked(String url, HttpProxyCacheServerClients clients) {
        if (clients.isIdle() && clientsMap.get(url) == clients) clientsMap.remove(url);
    }

    private HttpProxyCacheServerClients getClients(String url) throws ProxyCacheException {
        synchronized (clientsLock) {
            HttpProxyCacheServerClients clients = clientsMap.get(url);
            if (clients == null) {
                clients = new HttpProxyCacheServerClients(url, config);
                clientsMap.put(url, clients);
            }
            return clients;
        }
    }

    private int getClientsCount() {
        synchronized (clientsLock) {
            int count = 0;
            for (HttpProxyCacheServerClients clients : clientsMap.values()) {
                count += clients.getClientsCount();
            }
            return count;
        }
    }

    private void releaseSocket(Socket socket) {
        closeSocketInput(socket);
        closeSocketOutput(socket);
        closeSocket(socket);
    }

    private void closeSocketInput(Socket socket) {
        try {
            if (!socket.isInputShutdown()) {
                socket.shutdownInput();
            }
        } catch (SocketException e) {
            // There is no way to determine that client closed connection http://stackoverflow.com/a/10241044/999458
            // So just to prevent log flooding don't log stacktrace
            Logger.debug("Releasing input stream… Socket is closed by client.");
        } catch (IOException e) {
            onError(new ProxyCacheException("Error closing socket input stream", e));
        }
    }

    private void closeSocketOutput(Socket socket) {
        try {
            if (!socket.isOutputShutdown()) {
                socket.shutdownOutput();
            }
        } catch (IOException e) {
            Logger.warn("Failed to close socket on proxy side: {}. It seems client have already closed connection.");
        }
    }

    private void closeSocket(Socket socket) {
        try {
            if (!socket.isClosed()) {
                socket.close();
            }
        } catch (IOException e) {
            onError(new ProxyCacheException("Error closing socket", e));
        }
    }

    private void onError(Throwable e) {
        Logger.error("HttpProxyCacheServer error");
    }

    private final class WaitRequestsRunnable implements Runnable {

        private final CountDownLatch startSignal;

        public WaitRequestsRunnable(CountDownLatch startSignal) {
            this.startSignal = startSignal;
        }

        @Override
        public void run() {
            startSignal.countDown();
            waitForRequest();
        }
    }

    private final class SocketProcessorRunnable implements Runnable {

        private final Socket socket;
        private final long requestSequence;

        public SocketProcessorRunnable(Socket socket, long requestSequence) {
            this.socket = socket;
            this.requestSequence = requestSequence;
        }

        @Override
        public void run() {
            processSocket(socket, requestSequence);
        }
    }

    /**
     * Builder for {@link HttpProxyCacheServer}.
     */
    public static final class Builder {

        private static final long DEFAULT_MAX_SIZE = 512 * 1024 * 1024;
        private static final long DEFAULT_SOURCE_TIMEOUT_MS = 10_000L;
        /** 源站读取超时：比连接超时短，让卡死的连接尽快暴露并触发重试。 */
        private static final long DEFAULT_SOURCE_READ_TIMEOUT_MS = 6_000L;
        private static final int DEFAULT_SOCKET_TIMEOUT_MS = 8000;

        private File cacheRoot;
        private final File requestStateRoot;
        private FileNameGenerator fileNameGenerator;
        private DiskUsage diskUsage;
        private SourceInfoStorage sourceInfoStorage;
        private HeaderInjector headerInjector;
        private HostnameVerifier hostnameVerifier;
        private TrustManager[] trustAllCerts;
        private SourceFactory sourceFactory;
        private long sourceTimeoutMs = DEFAULT_SOURCE_TIMEOUT_MS;
        private long sourceReadTimeoutMs = DEFAULT_SOURCE_READ_TIMEOUT_MS;
        private int socketTimeoutMs = DEFAULT_SOCKET_TIMEOUT_MS;
        private boolean tolerateOutOfRangeRange = false;

        public Builder(Context context) {
            File internalCache = context.getCacheDir();
            if (internalCache == null) internalCache = context.getFilesDir();
            if (internalCache == null) internalCache = new File(context.getApplicationInfo().dataDir, "cache");
            this.requestStateRoot = internalCache;
            this.sourceInfoStorage = SourceInfoStorageFactory.newSourceInfoStorage(context);
            this.cacheRoot = StorageUtils.getIndividualCacheDirectory(context);
            this.diskUsage = new TotalSizeLruDiskUsage(DEFAULT_MAX_SIZE);
            this.fileNameGenerator = new Md5FileNameGenerator();
            this.headerInjector = new EmptyHeadersInjector();
        }

        /**
         * Overrides default cache folder to be used for caching files.
         * <p>
         * By default AndroidVideoCache uses
         * '/Android/data/[app_package_name]/cache/video-cache/' if card is mounted and app has appropriate permission
         * or 'video-cache' subdirectory in default application's cache directory otherwise.
         * </p>
         * Cache files are stored in a dedicated {@code video-cache} child directory. Existing
         * files directly in the supplied directory are not moved or deleted.
         *
         * @param file parent directory for the dedicated cache directory, can't be null.
         * @return a builder.
         */
        public Builder cacheDirectory(File file) {
            this.cacheRoot = new File(checkNotNull(file), "video-cache");
            return this;
        }

        /**
         * Overrides default cache file name generator {@link Md5FileNameGenerator} .
         *
         * @param fileNameGenerator a new file name generator.
         * @return a builder.
         */
        public Builder fileNameGenerator(FileNameGenerator fileNameGenerator) {
            this.fileNameGenerator = checkNotNull(fileNameGenerator);
            return this;
        }

        /**
         * Sets max cache size in bytes.
         * <p>
         * All files that exceeds limit will be deleted using LRU strategy.
         * Default value is 512 Mb.
         * </p>
         * Note this method overrides result of calling {@link #maxCacheFilesCount(int)}
         *
         * @param maxSize max cache size in bytes.
         * @return a builder.
         */
        public Builder maxCacheSize(long maxSize) {
            this.diskUsage = new TotalSizeLruDiskUsage(maxSize);
            return this;
        }

        /**
         * Sets max cache files count.
         * All files that exceeds limit will be deleted using LRU strategy.
         * Note this method overrides result of calling {@link #maxCacheSize(long)}
         *
         * @param count max cache files count.
         * @return a builder.
         */
        public Builder maxCacheFilesCount(int count) {
            this.diskUsage = new TotalCountLruDiskUsage(count);
            return this;
        }

        /**
         * Set custom DiskUsage logic for handling when to keep or clean cache.
         *
         * @param diskUsage a disk usage strategy, cant be {@code null}.
         * @return a builder.
         */
        public Builder diskUsage(DiskUsage diskUsage) {
            this.diskUsage = checkNotNull(diskUsage);
            return this;
        }

        /**
         * Add headers along the request to the server
         * <p>If no non-empty User-Agent is supplied, the global player User-Agent is used.
         *
         * @param headerInjector to inject header base on url
         * @return a builder
         */
        public Builder headerInjector(HeaderInjector headerInjector) {
            this.headerInjector = checkNotNull(headerInjector);
            return this;
        }

        /**
         * Sets a custom {@link HostnameVerifier} for HTTPS connections.
         * <p>
         * Can be useful for servers using a self-signed or otherwise untrusted certificate.
         * Disabled by default.
         *
         * @param hostnameVerifier a hostname verifier, can be {@code null} to disable.
         * @return a builder.
         */
        public Builder hostnameVerifier(HostnameVerifier hostnameVerifier) {
            this.hostnameVerifier = hostnameVerifier;
            return this;
        }

        /**
         * Sets {@link TrustManager}s trusting any certificate for HTTPS connections.
         * <p>
         * <b>Note:</b> this is insecure and should only be used for servers with a self-signed
         * or otherwise untrusted certificate.
         * Disabled by default.
         *
         * @param trustAllCerts trust managers, can be {@code null} to disable.
         * @return a builder.
         */
        public Builder trustAllCerts(TrustManager[] trustAllCerts) {
            this.trustAllCerts = trustAllCerts;
            return this;
        }

        /**
         * Sets the {@link SourceFactory} used to read remote content.
         * <p>
         * By default {@link HttpUrlSourceFactory} is used. A custom factory can be supplied
         * to read content from another source.
         * <p>
         * Note: if this method is not called, the {@link #hostnameVerifier} and {@link #trustAllCerts}
         * settings are applied to the default {@link HttpUrlSourceFactory}.
         *
         * @param sourceFactory a source factory, can't be {@code null}.
         * @return a builder.
         */
        public Builder sourceFactory(SourceFactory sourceFactory) {
            this.sourceFactory = checkNotNull(sourceFactory);
            return this;
        }

        /**
         * Sets the timeout (in milliseconds) for network connections opened by the default
         * {@link HttpUrlSourceFactory}.
         * <p>
         * Default value is {@value #DEFAULT_SOURCE_TIMEOUT_MS} ms.
         * <p>
         * <b>Note:</b> this setting only applies when the default {@link HttpUrlSourceFactory} is used.
         * If a custom {@link SourceFactory} is set via {@link #sourceFactory(SourceFactory)}, the timeout
         * must be configured inside that factory.
         *
         * @param timeoutMs timeout in milliseconds, {@code <= 0} keeps the current value.
         * @return a builder.
         */
        public Builder sourceTimeoutMs(long timeoutMs) {
            if (timeoutMs > 0) {
                this.sourceTimeoutMs = timeoutMs;
            }
            return this;
        }

        /**
         * Sets the read timeout (in milliseconds) for sockets accepted by the local proxy.
         * <p>Without it a client that connects but never sends a complete HTTP request can
         * pin a proxy worker thread forever.
         * <p>Default value is {@value #DEFAULT_SOCKET_TIMEOUT_MS} ms.
         *
         * @param timeoutMs timeout in milliseconds, {@code <= 0} keeps the current value.
         * @return a builder.
         */
        public Builder socketTimeoutMs(long timeoutMs) {
            if (timeoutMs > 0) {
                this.socketTimeoutMs = (int) Math.min(timeoutMs, Integer.MAX_VALUE);
            }
            return this;
        }

        /**
         * Sets the read timeout (in milliseconds) for connections opened to the media source.
         * <p>Kept shorter than the connect timeout so a stalled source is detected quickly and
         * the cache reader can retry instead of blocking until the caller gives up.
         * <p>Default value is {@value #DEFAULT_SOURCE_READ_TIMEOUT_MS} ms.
         *
         * @param timeoutMs timeout in milliseconds, {@code <= 0} keeps the current value.
         * @return a builder.
         */
        public Builder sourceReadTimeoutMs(long timeoutMs) {
            if (timeoutMs > 0) {
                this.sourceReadTimeoutMs = timeoutMs;
            }
            return this;
        }

        /**
         * Sets whether an out-of-range {@code Range} request should be tolerated.
         * <p>When enabled, a request whose start offset is beyond the end of the media
         * is answered with the whole file starting at 0 instead of {@code 416}, so the client's
         * extractor can re-parse the file instead of failing the playback.
         * <p>Disabled by default, returning HTTP {@code 416 RANGE NOT SATISFIABLE}.
         *
         * @param tolerate {@code true} to answer with the whole file, {@code false} to return 416.
         * @return a builder.
         */
        public Builder tolerateOutOfRangeRange(boolean tolerate) {
            this.tolerateOutOfRangeRange = tolerate;
            return this;
        }

        /**
         * Builds new instance of {@link HttpProxyCacheServer}.
         *
         * @return proxy cache. Only single instance should be used across whole app.
         */
        public HttpProxyCacheServer build() {
            Config config = buildConfig();
            return new HttpProxyCacheServer(config);
        }

        private Config buildConfig() {
            SourceFactory sourceFactory = this.sourceFactory != null ? this.sourceFactory
                    : new HttpUrlSourceFactory(hostnameVerifier, trustAllCerts, sourceTimeoutMs,
                            sourceReadTimeoutMs);
            HeaderInjector customInjector = headerInjector;
            HeaderInjector upstreamHeaders = new HeaderInjector() {
                @Override
                public Map<String, String> addHeaders(String url) {
                    return JPlayer.resolveHeaders(checkNotNull(customInjector.addHeaders(url)), "cache");
                }
            };
            return new Config(cacheRoot, fileNameGenerator, diskUsage, sourceInfoStorage, upstreamHeaders,
                    hostnameVerifier, trustAllCerts, sourceFactory, socketTimeoutMs, tolerateOutOfRangeRange,
                    requestStateRoot);
        }

    }
}
