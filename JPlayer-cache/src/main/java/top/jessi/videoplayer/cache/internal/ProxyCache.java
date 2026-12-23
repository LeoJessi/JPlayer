package top.jessi.videoplayer.cache.internal;

import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static top.jessi.videoplayer.cache.internal.Preconditions.checkNotNull;
import top.jessi.videoplayer.cache.source.Source;
import top.jessi.videoplayer.cache.Cache;
import top.jessi.videoplayer.cache.ProxyCacheException;
import top.jessi.videoplayer.cache.InterruptedProxyCacheException;

/**
 * Proxy for {@link Source} with caching support ({@link Cache}).
 * <p/>
 * Can be used only for sources with persistent data (that doesn't change with time).
 * Method {@link #read(byte[], long, int)} will be blocked while fetching data from source.
 * Useful for streaming something with caching e.g. streaming video/audio etc.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
class ProxyCache {

    private static final int MAX_READ_SOURCE_ATTEMPTS = 1;

    /**
     * 单次回源最多预读的字节数。
     * <p>源站较慢时，为一个已经没人消费的请求把整集拖完会白白占住带宽与源站连接，
     * 并让缓存文件长期处于打开状态（LRU 也无法回收）。到达该上限后本次回源结束，
     * 后续需要更多数据时由 {@link #readSourceAsync()} 从断点继续。
     */
    private static final long MAX_READ_AHEAD_BYTES = 8L * 1024 * 1024;
    /** 并发离散请求之间的最小回源时间片和读取量，避免小数据块导致频繁重连。 */
    private static final long FAIR_READ_BYTES = 256L * 1024;
    private static final long FAIR_READ_TIME_MS = 1000L;

    /**
     * {@link #read} 等待首个可用字节的最长时长。
     */
    private static final long MAX_WAIT_FOR_SOURCE_MS = 45000L;

    /**
     * 单次回源读取失败后的最大尝试次数（含首次）。
     * <p>源站偶发"假死"（连接不响应也不断开）时，读超时触发后从断点重开连接，
     * 避免一次超时就让整个播放请求失败。
     */
    private static final int MAX_SOURCE_READ_ATTEMPTS = 3;

    private final Source source;
    private final Cache cache;
    private final Object wc = new Object();
    private final Object stopLock = new Object();
    private final AtomicInteger readSourceErrorsCount;
    private volatile Thread sourceReaderThread;
    private volatile boolean stopped;
    private volatile long confirmedEof = -1;
    /** 最近一次回源读取是否已结束（用于在读满预读量后立刻续传，不必等线程终止）。 */
    private volatile boolean sourceReadDone = true;
    private volatile SourceProgress sourceProgress;
    private volatile int percentsAvailable = -1;

    /** 未知长度的完整响应按所有消费者请求过的最远位置限制预读。由 wc 保护。 */
    private long furthestRequestOffset;
    /** 等待缓存的读取按进入顺序调度，不能让后续请求覆盖前一个请求的位置。 */
    private final List<PendingRead> pendingReads = new ArrayList<>();

    private static final class PendingRead {
        final long offset;
        final int length;

        PendingRead(long offset, int length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private static final class SourceProgress {
        final Object attempt;
        final long start;
        final long offset;

        SourceProgress(Object attempt, long start, long offset) {
            this.attempt = attempt;
            this.start = start;
            this.offset = offset;
        }
    }

    public ProxyCache(Source source, Cache cache) {
        this.source = checkNotNull(source);
        this.cache = checkNotNull(cache);
        this.readSourceErrorsCount = new AtomicInteger();
    }

    public int read(byte[] buffer, long offset, int length) throws ProxyCacheException {
        return read(buffer, offset, length, null);
    }

    protected int read(byte[] buffer, long offset, int length, Runnable onSourceProgress)
            throws ProxyCacheException {
        ProxyCacheUtils.assertBuffer(buffer, offset, length);
        if (length == 0) {
            return 0;
        }

        // 有可用数据时允许短读，避免慢速源站必须填满整个缓冲区才能播放。
        int requiredLength = length;
        // 已有数据时不查询源站元数据。
        if (cache.cachedBytes(offset, length) == 0) {
            long sourceLength = cache.isCompleted() ? cache.available() : source.length();
            if (sourceLength >= 0) {
                if (offset >= sourceLength) {
                    return -1;
                }
                requiredLength = (int) Math.min((long) length, sourceLength - offset);
            }
            if (requiredLength == 0) {
                return -1;
            }
        }

        synchronized (wc) {
            furthestRequestOffset = Math.max(furthestRequestOffset, offset);
            wc.notifyAll();
        }

        PendingRead pending = new PendingRead(offset, requiredLength);
        boolean registered = false;
        try {
            boolean cacheHasEnoughData = cache.cachedBytes(offset, requiredLength) > 0;

            if (!cacheHasEnoughData && !cache.isCompleted() && !stopped) {
                synchronized (wc) {
                    pendingReads.add(pending);
                    registered = true;
                    wc.notifyAll();
                }
                // 缓存不够，启动后台线程从源读取
                long waitStartedAt = SystemClock.elapsedRealtime();
                long observedProgress = -1;
                Object observedAttempt = null;
                while (cache.cachedBytes(offset, requiredLength) == 0 && !cache.isCompleted() && !stopped) {
                    long eof = confirmedEof;
                    if (eof >= 0) {
                        if (offset >= eof) return -1;
                        requiredLength = (int) Math.min((long) requiredLength, eof - offset);
                        if (cache.cachedBytes(offset, requiredLength) > 0) break;
                    }
                    readSourceAsync();
                    waitForSourceData();
                    checkReadSourceErrorsCount();
                    SourceProgress progress = sourceProgress;
                    if (progress != null && progress.attempt != observedAttempt) {
                        observedAttempt = progress.attempt;
                        observedProgress = -1;
                    }
                    if (progress != null && progress.start <= offset
                            && progress.offset > observedProgress && progress.offset <= offset) {
                        observedProgress = progress.offset;
                        waitStartedAt = SystemClock.elapsedRealtime();
                        if (onSourceProgress != null) onSourceProgress.run();
                    }
                    if (SystemClock.elapsedRealtime() - waitStartedAt >= MAX_WAIT_FOR_SOURCE_MS
                            && cache.cachedBytes(offset, requiredLength) == 0 && !cache.isCompleted()) {
                        throw new ProxyCacheException("Timeout waiting for source data at offset "
                                + offset + " of " + source.getUrl());
                    }
                }
            }

            if (stopped) throw new ProxyCacheException("Cache is shut down");
            int available = (int) cache.cachedBytes(offset, requiredLength);
            if (available == 0) return -1;
            int read = cache.read(buffer, offset, available);
            if (cache.isCompleted() && percentsAvailable != 100) {
                percentsAvailable = 100;
                onCachePercentsAvailableChanged(100);
            }
            return read;
        } finally {
            if (registered) {
                synchronized (wc) {
                    pendingReads.remove(pending);
                    wc.notifyAll();
                }
            }
        }
    }

    private void checkReadSourceErrorsCount() throws ProxyCacheException {
        int errorsCount = readSourceErrorsCount.get();
        if (errorsCount >= MAX_READ_SOURCE_ATTEMPTS) {
            readSourceErrorsCount.set(0);
            throw new ProxyCacheException("Error reading source " + errorsCount + " times");
        }
    }

    public void shutdown() {
        synchronized (stopLock) {
            Logger.debug("Shutdown proxy for " + source);
            try {
                stopped = true;
                // Interrupting the reader thread alone does not reliably abort an active
                // upstream request. Source.cancel() is the cross-thread-safe
                // cancellation hook; the reader still owns close() in finally.
                source.cancel();
                if (sourceReaderThread != null) {
                    sourceReaderThread.interrupt();
                }
                cache.close();
            } catch (ProxyCacheException e) {
                onError(e);
            }
        }
        synchronized (wc) {
            wc.notifyAll();
        }
    }

    private synchronized void readSourceAsync() throws ProxyCacheException {
        boolean readingInProgress = sourceReaderThread != null
                && sourceReaderThread.getState() != Thread.State.TERMINATED
                && !sourceReadDone;
        if (!stopped && !cache.isCompleted() && !readingInProgress) {
            // 在同步块内置位，避免另一个 read() 并发重复启动读取线程。
            long requestedOffset = -1;
            synchronized (wc) {
                for (PendingRead pending : pendingReads) {
                    if (cache.cachedBytes(pending.offset, pending.length) == 0) {
                        requestedOffset = pending.offset;
                        break;
                    }
                }
            }
            final long startOffset = requestedOffset;
            sourceReadDone = false;
            sourceReaderThread = new Thread(() -> readSource(startOffset), "Source reader for " + source);
            sourceReaderThread.start();
        }
    }

    private void waitForSourceData() throws ProxyCacheException {
        synchronized (wc) {
            try {
                wc.wait(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ProxyCacheException("Waiting source data is interrupted!", e);
            }
        }
    }

    protected final void notifyNewCacheDataAvailable(long cacheAvailable, long sourceAvailable) {
        onCacheAvailable(cacheAvailable, sourceAvailable);

        synchronized (wc) {
            wc.notifyAll();
        }
    }

    protected void onCacheAvailable(long cacheAvailable, long sourceLength) {
        boolean zeroLengthSource = sourceLength == 0;
        int percents = zeroLengthSource ? 100 : (int) ((float) cacheAvailable / sourceLength * 100);
        boolean percentsChanged = percents != percentsAvailable;
        boolean sourceLengthKnown = sourceLength >= 0;
        if (sourceLengthKnown && percentsChanged) {
            onCachePercentsAvailableChanged(percents);
        }
        percentsAvailable = percents;
    }

    protected void onCachePercentsAvailableChanged(int percentsAvailable) {
    }

    private void readSource(long requestedOffset) {
        sourceReadDone = false;
        long sourceAvailable = -1;
        long offset = 0;
        long sourceReadOffset = 0;
        long sourceReadStartedAt = SystemClock.elapsedRealtime();
        try {
            offset = cache.available();
            // 若请求的是更靠后的离散区间（如末尾 moov），从请求位置续传，
            // 避免把整个文件从顺序前缀重下一遍。
            long requestOffset = requestedOffset;
            if (requestOffset > offset) {
                offset = requestOffset;
            }
            sourceAvailable = source.length();
            // 对总长度未知的资源，从头打开完整响应；206 且总长度为 * 时不能凭 EOF 判断资源结束。
            if (sourceAvailable < 0) offset = 0;
            sourceReadOffset = offset;
            byte[] buffer = new byte[ProxyCacheUtils.DEFAULT_BUFFER_SIZE];
            int readBytes;
            boolean reachedEof = false;
            int attempts = 0;
            while (!reachedEof) {
                try {
                    Object attempt = new Object();
                    long attemptStart = offset;
                    long firstByteAt = -1;
                    sourceProgress = null;
                    source.open(offset);
                    sourceAvailable = source.length();
                    boolean hitReadAheadLimit = false;
                    while ((readBytes = source.read(buffer)) != -1) {
                        if (readBytes == 0) continue;
                        synchronized (stopLock) {
                            if (isStopped()) {
                                return;
                            }
                            cache.appendAt(offset, buffer, readBytes);
                        }
                        offset += readBytes;
                        if (firstByteAt < 0) firstByteAt = SystemClock.elapsedRealtime();
                        sourceProgress = new SourceProgress(attempt, attemptStart, offset);
                        notifyNewCacheDataAvailable(cache.available(), sourceAvailable);
                        if (sourceAvailable >= 0
                                && (offset - attemptStart >= FAIR_READ_BYTES
                                || SystemClock.elapsedRealtime() - firstByteAt >= FAIR_READ_TIME_MS)
                                && hasOtherPendingRead(requestOffset, offset)) {
                            return;
                        }
                        if (sourceAvailable < 0 && source.isEofAtResourceEnd()) {
                            // Keep the full response open: reopening an unknown-length response
                            // as a 206 cannot establish whether its EOF ends the resource.
                            synchronized (wc) {
                                while (!isStopped() && offset - furthestRequestOffset >= MAX_READ_AHEAD_BYTES) {
                                    wc.wait(1000);
                                }
                            }
                            if (isStopped()) return;
                            continue;
                        }
                        if (offset - sourceReadOffset >= MAX_READ_AHEAD_BYTES) {
                            hitReadAheadLimit = true;
                            Logger.debug("Source read-ahead limit reached at " + offset
                                    + " of " + sourceAvailable + " for " + source.getUrl());
                            break;
                        }
                    }
                    if (hitReadAheadLimit) {
                        // 读满预读量即结束（非 EOF），后续由 read() 再次发起续传。
                        return;
                    }
                    if (sourceAvailable >= 0 && offset < sourceAvailable) {
                        throw new ProxyCacheException("Unexpected end of source at " + offset
                                + " of " + sourceAvailable);
                    }
                    if (sourceAvailable < 0 && source.isEofAtResourceEnd()) {
                        confirmedEof = offset;
                    }
                    reachedEof = true;
                } catch (Throwable e) {
                    if (stopped || Thread.currentThread().isInterrupted() || cache.isCompleted()) {
                        // 关闭/完成都是预期结束，不当作错误上报。
                        return;
                    }
                    attempts++;
                    if (attempts >= MAX_SOURCE_READ_ATTEMPTS) {
                        readSourceErrorsCount.incrementAndGet();
                        onError(e);
                        return;
                    }
                    Logger.warn("回源读取中断，重试：offset=" + offset + " attempt=" + attempts
                            + " error=" + e.getMessage());
                    closeSource();
                    if (sourceAvailable < 0) offset = 0;
                }
            }
            if (reachedEof) {
                tryComplete();
                if (cache.isCompleted()) {
                    onSourceRead();
                }
            }
        } catch (Throwable e) {
            if (stopped || Thread.currentThread().isInterrupted()) {
                // Shutdown cancellation is expected; avoid reporting it as a proxy error.
                return;
            }
            readSourceErrorsCount.incrementAndGet();
            onError(e);
        } finally {
            closeSource();
            sourceReadDone = true;
            Logger.info("源站读取完成：offset=" + sourceReadOffset
                    + " bytes=" + Math.max(0, offset - sourceReadOffset)
                    + " sourceLength=" + sourceAvailable
                    + " costMs=" + (SystemClock.elapsedRealtime() - sourceReadStartedAt));
            try {
                notifyNewCacheDataAvailable(cache.available(), sourceAvailable);
            } catch (ProxyCacheException e) {
                onError(e);
                synchronized (wc) {
                    wc.notifyAll();
                }
            }
        }
    }

    private void onSourceRead() {
        // guaranteed notify listeners after source read and cache completed
        percentsAvailable = 100;
        onCachePercentsAvailableChanged(percentsAvailable);
    }

    private void tryComplete() throws ProxyCacheException {
        synchronized (stopLock) {
            long length = source.length();
            if (length < 0) {
                length = confirmedEof;
            }
            if (!isStopped() && length >= 0 && cache.available() == length) {
                cache.complete();
            }
        }
    }

    private boolean isStopped() {
        return Thread.currentThread().isInterrupted() || stopped;
    }

    private void closeSource() {
        try {
            source.close();
        } catch (ProxyCacheException e) {
            onError(new ProxyCacheException("Error closing source " + source, e));
        }
    }

    protected final void onError(final Throwable e) {
        boolean interruption = e instanceof InterruptedProxyCacheException;
        if (interruption) {
            Logger.debug("ProxyCache is interrupted");
        } else {
            Logger.error("ProxyCache error");
        }
    }

    private boolean hasOtherPendingRead(long currentOffset, long nextSourceOffset)
            throws ProxyCacheException {
        synchronized (wc) {
            boolean currentSatisfied = true;
            boolean otherWaiting = false;
            for (PendingRead pending : pendingReads) {
                if (pending.offset == currentOffset && cache.cachedBytes(pending.offset, pending.length) == 0) {
                    currentSatisfied = false;
                } else if (pending.offset != currentOffset
                        && cache.cachedBytes(pending.offset, pending.length) == 0
                        && pending.offset != nextSourceOffset) {
                    otherWaiting = true;
                }
            }
            return currentSatisfied && otherWaiting;
        }
    }
}
