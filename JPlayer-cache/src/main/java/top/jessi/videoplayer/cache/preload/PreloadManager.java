package top.jessi.videoplayer.cache.preload;

import android.content.Context;
import android.os.Looper;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import top.jessi.videoplayer.cache.HttpProxyCacheServer;
import top.jessi.videoplayer.cache.internal.Logger;
import top.jessi.videoplayer.player.BaseVideoView;

/**
 * 预加载引擎：持有线程池、任务表与缓存状态，<b>不持有任何页面状态</b>。
 * <p>
 * 页面相关的状态（url 列表、当前下标、预加载跨度）由每页一个的 {@link PreloadSession} 持有，
 * 通过 {@link #createSession(LifecycleOwner)} 创建。引擎只负责调度与执行。
 * <p>
 * 原理：通过 {@link HttpProxyCacheServer} 的有界 Range 接口将数据直接写入共享缓存，
 * 读取到 {@link #mPreloadLength} 的数据后停止。播放器随后请求同一代理地址时会直接命中缓存，
 * 从而提升起播速度。
 * <p>
 * 典型用法（列表场景）：
 * <pre><code>
 * PreloadManager engine = PreloadManager.getInstance(context);
 * PreloadSession session = engine.createSession(this, videoView); // 自动监听缓冲与页面生命周期
 * session.setUrls(urls);                                 // 数据加载后调用一次
 * session.setCurrentIndex(position);                     // 列表滚动时调用
 * String playUrl = engine.getPlayUrl(url);                // 点击播放时调用
 * </code></pre>
 */
public class PreloadManager {

    private static volatile PreloadManager sInstance;

    /*
     * 默认配置一律包级可见，不作为公开 API：外部引用它们只会写出
     * "把默认值设回默认值"的空操作。DEFAULT_PRELOAD_LENGTH 需要被同包的
     * PreloadTask 读取，因此无法再收窄为 private。
     */

    /**
     * 默认预加载大小：1MB
     * <p>1MB 足够播放器获取元数据和首帧，配合元数据缓存优化可实现秒播。
     */
    static final int DEFAULT_PRELOAD_LENGTH = 1024 * 1024 * 1;

    /**
     * 默认向后（未播方向）预加载条数：6。
     * <p>短视频/短剧流里"下一个"几乎必然会被播放，向后的收益远高于向前。
     * <p>跨度越小，单次滑动消耗的带宽越少。
     */
    static final int DEFAULT_PRELOAD_FORWARD = 6;

    /**
     * 默认向前（已播方向）预加载条数：1。
     * <p>回滑后往往能命中播放器写下的缓存，但留少量余量可以让回滑起播更快。
     */
    static final int DEFAULT_PRELOAD_BACKWARD = 1;

    /**
     * 默认执行线程数：3。
     * <p>多一个线程就多一份与播放器抢带宽的力气，按网络条件调整。
     * <p>预加载直接读取源站并写入共享缓存，不占用代理 socket 线程；执行数仍需控制，
     * 避免多个上游请求与播放器争抢带宽。近端任务优先，远端任务使用低优先级尾部队列。
     * <p>实测 3 个线程可以让预加载窗口覆盖更快，且不会明显拖慢单任务速度。
     */
    static final int DEFAULT_WORKER_COUNT = 3;

    /**
     * 执行线程数硬上界：限制同时访问源站的预加载任务数，避免带宽争抢。
     */
    static final int MAX_WORKER_COUNT = 5;

    /**
     * 执行队列容量。超出后丢弃新任务，待在途任务完成后重新计算窗口，
     * 避免滚动时任务无限堆积。
     * <p>默认跨度最多 {@code DEFAULT_PRELOAD_BACKWARD + DEFAULT_PRELOAD_FORWARD} 条（当前 7 条），
     * 首次进入时还可能包含当前项。队列容量有限，超出的任务会在在途任务完成后重试。
     * <p>改大跨度时仍会产生更多拒绝，但拒绝任务会在容量释放后自动重试。
     */
    private static final int WORK_QUEUE_CAPACITY = 5;

    /** 每个尾部队列最多保留两个待处理任务。 */
    private static final int TAIL_QUEUE_CAPACITY = 2;

    /**
     * 已缓存文件被认为"已就绪"的最小字节数
     */
    private static final long MIN_CACHED_BYTES = 1024L;

    /**
     * 内存中缓存状态记录的条目上限。
     * <p>预加载状态记录（已预加载 / 已查盘 / 下标）必须是有界的：短视频流是无限列表，
     * 若只增不减，长时间滑动后这三个集合会一直增长，造成内存泄漏。
     * <p>超出上限按 LRU 淘汰，被淘汰的 url 最多重做一次磁盘检查，不影响正确性。
     */
    private static final int STATE_CACHE_SIZE = 500;

    /**
     * 没有任何缓存
     */
    private static final int CACHE_STATE_NONE = 0;

    /**
     * 有未预加载完的部分缓存（临时文件）
     */
    private static final int CACHE_STATE_PARTIAL = 1;

    /**
     * 已预加载完成（达到 {@link #mPreloadLength} 或已存在完整缓存文件）
     */
    private static final int CACHE_STATE_COMPLETE = 2;

    private final Context mApplicationContext;

    /**
     * 调度线程：单线程串行，处理预加载跨度重算与任务提交，避免并发竞态
     */
    private final ExecutorService mScheduler;

    /**
     * 执行池：固定线程数 + 有界队列 + 丢弃策略
     */
    private final ThreadPoolExecutor mWorkerPool;

    /** 尾部 Range 执行器：近端队列服务当前/下一集，背景队列服务更远项目。 */
    private final ExecutorService mPriorityTailExecutor;
    private final ExecutorService mTailExecutor;

    /**
     * 所有页面会话
     */
    private final Set<PreloadSession> mSessions = newConcurrentSet();

    /** Serializes task-map commits with session teardown. */
    private final Object mTaskLock = new Object();

    /** Invalidates compute passes that used a stale session snapshot. */
    private final AtomicLong mComputeGeneration = new AtomicLong();

    /**
     * 全局任务表：url -&gt; task
     */
    private final Map<String, PreloadTask> mTasks = new ConcurrentHashMap<>();

    /**
     * 已提交/执行中的 url，避免重复提交
     */
    private final Set<String> mInFlight = newConcurrentSet();

    /** Prevent speculative neighbors from competing during the current video's first attempt. */
    private final Set<String> mPriorityAttemptedUrls = newBoundedSet(STATE_CACHE_SIZE);
    private volatile String mPriorityBarrierUrl;

    /**
     * 队列满时有任务被拒绝；等待在途任务完成释放队列后再重算窗口。
     */
    private final AtomicBoolean mRetryAfterCapacity = new AtomicBoolean();

    /**
     * url -&gt; 列表下标，仅用于日志
     */
    private final Map<String, Integer> mPositions = newBoundedMap(STATE_CACHE_SIZE);

    /**
     * 已预加载完成的 url（内存记录，避免重复磁盘 IO）
     */
    private final Set<String> mPreloadedUrls = newBoundedSet(STATE_CACHE_SIZE);

    /**
     * 已做过磁盘检查的 url（避免重复磁盘 IO）
     */
    private final Set<String> mCheckedUrls = newBoundedSet(STATE_CACHE_SIZE);

    private volatile int mPreloadLength = DEFAULT_PRELOAD_LENGTH;
    private volatile int mPreloadBackward = DEFAULT_PRELOAD_BACKWARD;
    private volatile int mPreloadForward = DEFAULT_PRELOAD_FORWARD;

    /**
     * 执行线程数。volatile：{@link #setWorkerCount(int)} 可能在任意线程调用，
     * 而构造线程池的线程与读取它的线程不同。
     */
    private volatile int mWorkerCount = DEFAULT_WORKER_COUNT;

    /**
     * 预加载事件回调，可为 {@code null}
     */
    private volatile PreloadListener mPreloadListener;

    /** 默认埋点每隔多少次提交打印一行汇总 */
    private static final int REPORT_INTERVAL = 10;

    /**
     * 引擎是否已关闭
     */
    private volatile boolean mShutdown;

    /**
     * 播放器是否正在缓冲。为 {@code true} 时暂停远端项目预加载，保留当前播放视频的任务。
     */
    private volatile boolean mPlaybackBuffering;
    /** Manual status retained for callers that do not bind a player to a session. */
    private boolean mManualPlaybackBuffering;
    private volatile String mCurrentPlaybackUrl;

    private PreloadManager(Context context) {
        mApplicationContext = context.getApplicationContext();
        mScheduler = Executors.newSingleThreadExecutor(r -> new Thread(r, "preload-scheduler"));
        mPriorityTailExecutor = newTailExecutor("preload-tail-priority");
        mTailExecutor = newTailExecutor("preload-tail-background");
        mWorkerPool = new ThreadPoolExecutor(
                mWorkerCount,
                mWorkerCount,
                0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(WORK_QUEUE_CAPACITY),
                new ThreadFactory() {
                    private final AtomicInteger mCount = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        return new Thread(r, "preload-worker-" + mCount.getAndIncrement());
                    }
                },
                // 队列已满时丢弃新任务：窗口会重新计算，稍后重试
                (r, executor) -> {
                    if (r instanceof PreloadTask) {
                        mInFlight.remove(((PreloadTask) r).mRawUrl);
                        mRetryAfterCapacity.set(true);
                    }
                    Logger.info("预加载任务被丢弃（执行队列已满）");
                });
        // 默认埋点：只打日志，业务方调用 setPreloadListener 后可接管
        mPreloadListener = new LogPreloadListener();
    }

    private static ExecutorService newTailExecutor(String threadName) {
        return new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(TAIL_QUEUE_CAPACITY),
                r -> {
                    Thread t = new Thread(r, threadName);
                    t.setPriority(Thread.MIN_PRIORITY);
                    return t;
                });
    }

    private HttpProxyCacheServer getCacheServer() {
        return HttpProxyCacheServer.getInstance(mApplicationContext);
    }

    public static synchronized PreloadManager getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new PreloadManager(context.getApplicationContext());
        }
        return sInstance;
    }

    /**
     * 创建一个线程安全的 Set。
     * <p>不使用 {@link ConcurrentHashMap#newKeySet()}，因为它是 API 24+ 才有的，
     * 而本模块 minSdk 为 21。
     */
    private static <T> Set<T> newConcurrentSet() {
        return Collections.newSetFromMap(new ConcurrentHashMap<T, Boolean>());
    }

    /**
     * 创建一个线程安全、且有 LRU 上限的 Set。
     * <p>用于缓存"已预加载""已查盘"这类只增不减的状态，避免长列表下内存无限增长。
     * <p>{@code accessOrder} 为 {@code true}：读操作（{@code contains}）也算访问，
     * 窗口内正在使用的 url 不会被淘汰。
     */
    static <T> Set<T> newBoundedSet(final int maxSize) {
        return Collections.synchronizedSet(Collections.newSetFromMap(newBoundedMap(maxSize)));
    }

    /**
     * 创建一个线程安全、且有 LRU 上限的 Map。
     */
    static <K, V> Map<K, V> newBoundedMap(final int maxSize) {
        return Collections.synchronizedMap(
                new LinkedHashMap<K, V>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                        return size() > maxSize;
                    }
                });
    }

    // ---------- 配置 ----------

    /**
     * 设置预加载大小（字节），默认 {@link #DEFAULT_PRELOAD_LENGTH}。
     * <p>调用后会触发一次跨度重算。注意：<b>只影响之后创建的任务</b>——
     * 已提交的任务持有创建时的快照，要等它们出窗后重建才会用上新值。
     * <p>调大时，内存中已有"已预加载"记录的 url 不会重新检查；如需重新对齐，
     * 调用 {@link #clearPreloadState()}。
     */
    public PreloadManager setPreloadLength(int preloadLength) {
        if (preloadLength <= 0) return this;
        if (preloadLength == mPreloadLength) return this;
        mPreloadLength = preloadLength;
        scheduleCompute();
        return this;
    }

    /**
     * 设置执行线程数，默认 {@link #DEFAULT_WORKER_COUNT}。
     * <p>调大只能让<b>多个视频同时下载</b>，对单个视频的下载速度没有帮助
     * ——缓存是连续前缀模型，单视频无法并行下载（见 {@link #MAX_WORKER_COUNT}）。
     * <p>线程数会被限制在 {@link #MAX_WORKER_COUNT} 以内。代理侧固定 8 个 socket
     * 线程需要为播放器和两个尾部 Range 队列预留线程，避免起播请求排队。
     *
     * @param workerCount 线程数，{@code <= 0} 时忽略
     */
    public PreloadManager setWorkerCount(int workerCount) {
        if (workerCount <= 0) return this;
        workerCount = Math.min(workerCount, MAX_WORKER_COUNT);
        if (workerCount == mWorkerCount) return this;
        mWorkerCount = workerCount;
        // corePoolSize == maximumPoolSize，且 setCorePoolSize 要求 max >= core，
        // 因此调大必须先改 max，调小必须先改 core
        if (workerCount > mWorkerPool.getCorePoolSize()) {
            mWorkerPool.setMaximumPoolSize(workerCount);
            mWorkerPool.setCorePoolSize(workerCount);
        } else {
            mWorkerPool.setCorePoolSize(workerCount);
            mWorkerPool.setMaximumPoolSize(workerCount);
        }
        scheduleCompute();
        return this;
    }

    /**
     * 执行线程数，默认 {@link #DEFAULT_WORKER_COUNT}，上界 {@link #MAX_WORKER_COUNT}
     */
    public int getWorkerCount() {
        return mWorkerCount;
    }

    /**
     * 设置预加载跨度：以当前下标为中心，向前、向后各预加载几条。
     * <p>跨度为 {@code [当前下标 - backward, 当前下标 + forward]}；当前项仅在尚未预加载时纳入。
     * 默认向前 1 条、向后 6 条。
     * <p>缩小跨度可减少单次滑动预加载的视频数量。
     * <p>某一边填 {@code 0} 表示该方向不预加载：
     * <pre><code>
     * // 只向后预加载 5 条，向前不预加载
     * manager.setPreloadSpan(0, 5);
     * </code></pre>
     *
     * @param backward 向前（已播方向）预加载条数，{@code 0} 表示不预加载
     * @param forward  向后（未播方向）预加载条数，{@code 0} 表示不预加载
     */
    public PreloadManager setPreloadSpan(int backward, int forward) {
        if (backward < 0 || forward < 0) return this;
        if (backward == mPreloadBackward && forward == mPreloadForward) return this;
        mPreloadBackward = backward;
        mPreloadForward = forward;
        scheduleCompute();
        return this;
    }

    /**
     * 预加载大小（字节），默认 {@link #DEFAULT_PRELOAD_LENGTH}
     */
    public int getPreloadLength() {
        return mPreloadLength;
    }

    /**
     * 向前（已播方向）预加载条数，默认 {@link #DEFAULT_PRELOAD_BACKWARD}
     */
    public int getPreloadBackward() {
        return mPreloadBackward;
    }

    /**
     * 向后（未播方向）预加载条数，默认 {@link #DEFAULT_PRELOAD_FORWARD}
     */
    public int getPreloadForward() {
        return mPreloadForward;
    }

    /**
     * 设置预加载事件回调，用于统计命中率。
     * <p>不设置时引擎自带一份日志实现，可在 logcat 里直接看到命中率。
     */
    public PreloadManager setPreloadListener(PreloadListener listener) {
        mPreloadListener = listener;
        return this;
    }

    /**
     * 记录 url 的列表下标（仅用于日志）。
     * <p>只在调度线程调用，直接 {@code put} 即可；不使用 {@code putIfAbsent}，
     * 因为它在低版本 Android 上存在 API 可用性问题。
     */
    void putPosition(String url, int position) {
        mPositions.put(url, position);
    }

    // ---------- 会话 ----------

    /**
     * 为指定页面创建预加载会话，自动绑定其生命周期。
     * <p>页面销毁时会自动释放，无需手动调用。
     */
    public PreloadSession createSession(LifecycleOwner owner) {
        return createSessionInternal(owner, null);
    }

    /**
     * Creates a lifecycle-bound session that observes the player's buffering state.
     * Must be called on the main thread. The observer is removed when the session closes.
     */
    public PreloadSession createSession(LifecycleOwner owner, BaseVideoView<?> player) {
        if (player == null) throw new IllegalArgumentException("player must not be null");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("A player-bound session must be created on the main thread");
        }
        return createSessionInternal(owner, player);
    }

    private PreloadSession createSessionInternal(LifecycleOwner owner, BaseVideoView<?> player) {
        if (owner == null) {
            throw new IllegalArgumentException("owner must not be null");
        }
        // 页面已销毁时创建的会话永远不会收到回调，直接不注册，避免残留在会话集合里
        if (owner.getLifecycle().getCurrentState() == Lifecycle.State.DESTROYED) {
            throw new IllegalStateException("Cannot create preload session for a destroyed owner");
        }
        PreloadSession session = new PreloadSession(this, owner);
        if (player != null) session.bindPlayer(player);
        synchronized (mTaskLock) {
            if (mShutdown) {
                session.close();
                throw new IllegalStateException("PreloadManager is shut down");
            }
            mSessions.add(session);
            mComputeGeneration.incrementAndGet();
            updatePlaybackBufferingLocked();
        }
        scheduleCompute();
        return session;
    }

    void unregisterSession(PreloadSession session) {
        synchronized (mTaskLock) {
            mSessions.remove(session);
            mComputeGeneration.incrementAndGet();
            cancelTasksOutsideActiveSessionsLocked();
            updatePlaybackBufferingLocked();
        }
        scheduleCompute();
    }

    /**
     * 在调度线程上重算预加载跨度。
     * <p>调度线程已关闭时静默忽略：页面销毁等回调可能晚于 {@link #shutdown()} 到达，
     * 直接 {@code execute} 会抛 {@link RejectedExecutionException}。
     */
    void scheduleCompute() {
        if (mShutdown) return;
        final long generation = mComputeGeneration.incrementAndGet();
        try {
            mScheduler.execute(() -> computePreloadSpan(generation));
        } catch (RejectedExecutionException e) {
            // 调度线程已关闭，忽略
        }
    }

    private void computePreloadSpan(long generation) {
        // url -&gt; 与当前下标的距离。同一 url 被多个会话命中时取最小距离。
        Map<String, Integer> desired = new HashMap<>();
        for (PreloadSession session : mSessions) {
            session.collectPreloadSpan(desired);
            String currentUrl = session.getCurrentUrl();
            if (currentUrl != null) {
                // A completed head preload may omit the current URL from the speculative
                // span while its independently queued tail Range is still running.
                desired.put(currentUrl, 0);
            }
        }

        synchronized (mTaskLock) {
            if (generation != mComputeGeneration.get() || mShutdown) return;
            // 取消并移除已出窗的任务
            Iterator<Map.Entry<String, PreloadTask>> iterator = mTasks.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, PreloadTask> entry = iterator.next();
                if (!desired.containsKey(entry.getKey())) {
                    entry.getValue().cancel();
                    iterator.remove();
                    mInFlight.remove(entry.getKey());
                    mPositions.remove(entry.getKey());
                    mPriorityAttemptedUrls.remove(entry.getKey());
                    if (entry.getKey().equals(mPriorityBarrierUrl)) {
                        mPriorityBarrierUrl = null;
                    }
                }
            }

            // 当前视频正在缓冲时不提交新任务：带宽要让给播放器
            if (mPlaybackBuffering || desired.isEmpty()) return;

            // 按"离当前下标的距离"从近到远提交。
            // 执行池只有 DEFAULT_WORKER_COUNT 个线程，队列满时会丢弃队尾任务，
            // 因此必须保证最该预加载的（紧邻当前下标的）先拿到资源，
            // 而不是听任 HashMap 的随机顺序。
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(desired.entrySet());
            Collections.sort(sorted, (a, b) -> {
                // 距离为 0（当前项）绝对优先，确保当前项永远第一个执行
                int cmp = Integer.compare(a.getValue(), b.getValue());
                // 距离相同时按 url 固定顺序，保证多次重算结果稳定，便于对比日志
                return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
            });

            // Start the current video's head and enqueue its tail range before
            // neighboring preloads compete for upstream bandwidth.
            Map.Entry<String, Integer> currentEntry = null;
            for (Map.Entry<String, Integer> entry : sorted) {
                if (entry.getValue() == 0) {
                    currentEntry = entry;
                    break;
                }
            }
            if (currentEntry != null) {
                String currentUrl = currentEntry.getKey();
                if (mPriorityBarrierUrl != null && !mPriorityBarrierUrl.equals(currentUrl)) {
                    // A swipe changed the current item; do not hold the new item behind the old one.
                    mPriorityBarrierUrl = null;
                }
                if (!isPreloaded(currentUrl) && !PreloadTask.isBlackListed(currentUrl)) {
                    if (!mPriorityAttemptedUrls.contains(currentUrl)) {
                        mPriorityAttemptedUrls.add(currentUrl);
                        mPriorityBarrierUrl = currentUrl;
                        submitPreloadTask(currentEntry);
                        return;
                    }
                    if (currentUrl.equals(mPriorityBarrierUrl) && mInFlight.contains(currentUrl)) {
                        return;
                    }
                }
            }

            // 提交入窗且未预加载的任务
            for (Map.Entry<String, Integer> entry : sorted) {
                submitPreloadTask(entry);
            }
        }
    }

    private void submitPreloadTask(Map.Entry<String, Integer> entry) {
        if (mShutdown) return;
        String url = entry.getKey();
        if (isPreloaded(url) || mInFlight.contains(url) || PreloadTask.isBlackListed(url)) return;
        getCacheServer().resumePreloadUrl(url);
        // A completed head task may still own a queued tail job. Do not reset and reuse it:
        // the previous job must retain its own cancellation token and task identity.
        PreloadTask previousTask = mTasks.get(url);
        if (previousTask != null) previousTask.cancel();
        PreloadTask task = newTask(url);
        mTasks.put(url, task);
        Integer position = mPositions.get(url);
        task.mPosition = position != null ? position : -1;
        task.mTailExecutor = entry.getValue() <= 1 ? mPriorityTailExecutor : mTailExecutor;
        mInFlight.add(url);
        PreloadListener listener = mPreloadListener;
        if (listener != null) {
            listener.onPreloadSubmit(url, task.mPosition);
        }
        task.executeOn(mWorkerPool);
    }

    private PreloadTask newTask(String url) {
        PreloadTask task = new PreloadTask();
        final PreloadTask currentTask = task;
        task.mRawUrl = url;
        task.mCacheServer = getCacheServer();
        task.mPreloadLength = mPreloadLength;
        task.mTailExecutor = mTailExecutor;
        task.mListener = (u, preloaded, bytes, costMs) -> {
            PreloadListener listener;
            boolean canceled;
            boolean reportDone = false;
            boolean shouldCompute = false;
            synchronized (mTaskLock) {
                listener = mPreloadListener;
                canceled = currentTask.isCanceled();
                if (mTasks.get(u) == currentTask) {
                    if (preloaded && !canceled) {
                        mPreloadedUrls.add(u);
                        reportDone = true;
                    } else {
                        mCheckedUrls.remove(u);
                    }
                    mInFlight.remove(u);
                    boolean releasePriorityBarrier = u.equals(mPriorityBarrierUrl);
                    if (releasePriorityBarrier) mPriorityBarrierUrl = null;
                    shouldCompute = mRetryAfterCapacity.compareAndSet(true, false)
                            || releasePriorityBarrier;
                }
            }
            if (shouldCompute) scheduleCompute();
            if (listener != null) {
                if (reportDone) {
                    listener.onPreloadDone(u, currentTask.mPosition, bytes, costMs);
                } else if (canceled) {
                    listener.onPreloadCancel(u, currentTask.mPosition, bytes);
                }
            }
        };
        return task;
    }

    /**
     * 通知引擎当前视频是否正在缓冲。
     * <p>缓冲时暂停远端视频的预加载，把带宽让给当前视频；当前视频自己的缓存任务保留，
     * 这样尚未完成的 moov Range 不会在起播期间被取消。可在任意线程调用。
     * <p>绑定播放器的会话自动更新缓冲状态；该方法保留给未绑定播放器的调用方。
     * 手动状态和活跃会话状态独立汇总，调用方应在不再缓冲时传入 false。
     *
     * @param buffering {@code true} 表示正在缓冲，应暂停预加载
     */
    public void setPlaybackBuffering(boolean buffering) {
        synchronized (mTaskLock) {
            mManualPlaybackBuffering = buffering;
            updatePlaybackBufferingLocked();
        }
    }

    void onSessionBufferingChanged() {
        if (mShutdown) return;
        try {
            mScheduler.execute(() -> {
                synchronized (mTaskLock) {
                    if (!mShutdown) updatePlaybackBufferingLocked();
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The engine may shut down while a lifecycle or player callback is being delivered.
        }
    }

    private void updatePlaybackBufferingLocked() {
        boolean buffering = mManualPlaybackBuffering;
        if (!buffering) {
            for (PreloadSession session : mSessions) {
                if (session.isActiveAndBuffering()) {
                    buffering = true;
                    break;
                }
            }
        }
        if (mPlaybackBuffering == buffering) return;
        mPlaybackBuffering = buffering;
        if (buffering) scheduleCancelSpeculative();
        scheduleCompute();
    }

    /**
     * 在调度线程上取消所有任务。
     * <p>不主动触发窗口重算，因此不会立刻重新开始下载；等下次窗口变化时才会按需重试。
     * <p>取消后 {@code mPreloadedUrls} 保留，恢复时只会重试未读满的那部分；
     * 代理的 {@code .download} 临时文件仍在，重试会从断点继续，不会重下。
     */
    private void scheduleCancelSpeculative() {
        if (mShutdown) return;
        try {
            mScheduler.execute(this::cancelSpeculativeTasks);
        } catch (RejectedExecutionException e) {
            // 调度线程已关闭，忽略
        }
    }

    private void cancelSpeculativeTasks() {
        synchronized (mTaskLock) {
            if (!mPlaybackBuffering || mShutdown) return;
            Set<String> desired = new HashSet<>();
            for (PreloadSession session : mSessions) {
                String currentUrl = session.getCurrentUrl();
                if (currentUrl != null) {
                    desired.add(currentUrl);
                }
            }
            String activeUrl = mCurrentPlaybackUrl;
            if (activeUrl != null) {
                desired.add(activeUrl);
            }
            if (desired.isEmpty()) {
                cancelAllTasks();
                return;
            }
            Iterator<Map.Entry<String, PreloadTask>> iterator = mTasks.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, PreloadTask> entry = iterator.next();
                if (desired.contains(entry.getKey())) continue;
                entry.getValue().cancel();
                iterator.remove();
                mInFlight.remove(entry.getKey());
                mPositions.remove(entry.getKey());
                mPriorityAttemptedUrls.remove(entry.getKey());
                if (entry.getKey().equals(mPriorityBarrierUrl)) {
                    mPriorityBarrierUrl = null;
                }
            }
        }
    }

    // ---------- 缓存状态 ----------

    /**
     * 判断该播放地址是否已经预加载。
     * <p>会检查磁盘文件以发现 LRU、系统清理或播放产生的完整缓存，建议在后台线程调用。
     */
    public boolean isPreloaded(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return false;
        synchronized (mTaskLock) {
            if (mPreloadedUrls.contains(rawUrl)) {
                if (getCacheServer().getCacheFile(rawUrl).exists()
                        || getCacheServer().getTempCacheFile(rawUrl).exists()) {
                    return true;
                }
                // LRU or the OS may remove cache files without going through this manager.
                mPreloadedUrls.remove(rawUrl);
                mCheckedUrls.remove(rawUrl);
            }
            if (mCheckedUrls.contains(rawUrl)) {
                if (getCacheServer().isCached(rawUrl)) {
                    mPreloadedUrls.add(rawUrl);
                    mCheckedUrls.remove(rawUrl);
                    return true;
                }
                return false;
            }
            if (cacheState(rawUrl) == CACHE_STATE_COMPLETE) {
                mPreloadedUrls.add(rawUrl);
                return true;
            }
            mCheckedUrls.add(rawUrl);
            return false;
        }
    }

    /**
     * 查询磁盘上的缓存状态。
     * <p>正式缓存文件由代理在源文件读到 EOF 后生成，可以视为完整缓存。
     * 临时文件可能因尾部 Range 写入而变成稀疏文件，不能用物理长度推断头部连续缓存量。
     */
    private int cacheState(String rawUrl) {
        try {
            File cacheFile = getCacheServer().getCacheFile(rawUrl);
            if (cacheFile.exists() && cacheFile.length() >= MIN_CACHED_BYTES) {
                // 正式缓存文件代表代理已经完成整个源文件。
                // 小于 mPreloadLength 的短视频也不能重复预加载。
                return CACHE_STATE_COMPLETE;
            }
            File tempCacheFile = getCacheServer().getTempCacheFile(rawUrl);
            if (tempCacheFile.exists()) {
                long length = tempCacheFile.length();
                // 临时文件可能包含稀疏尾部区间；物理文件长度不代表头部连续缓存长度。
                if (length > 0) return CACHE_STATE_PARTIAL;
            }
        } catch (Exception e) {
            // 忽略：视为无缓存
        }
        return CACHE_STATE_NONE;
    }

    // ---------- 业务接口 ----------

    /**
     * 删除指定 url 的缓存文件
     *
     * @param rawUrl 原始视频地址
     * @return 是否删除成功
     */
    public boolean deleteCacheFile(String rawUrl) {
        synchronized (mTaskLock) {
            mPreloadedUrls.remove(rawUrl);
            mCheckedUrls.remove(rawUrl);
            PreloadTask task = mTasks.remove(rawUrl);
            if (task != null) {
                task.cancel();
                mInFlight.remove(rawUrl);
                mPositions.remove(rawUrl);
            }
            boolean deleted = getCacheServer().clearCacheFile(rawUrl);
            mComputeGeneration.incrementAndGet();
            return deleted;
        }
    }

    /**
     * 清空所有缓存文件，并取消所有在飞的预加载任务。
     * <p>先取消预加载，再由 {@link HttpProxyCacheServer#clearAllCache()} 关闭代理请求并删除文件，
     * 最后清理预加载状态。使用已返回的文件 URI 播放时，调用方需要先停止播放器。
     * <p>不主动触发窗口重算，等下次窗口变化（滑动、前后台切换）时才会按需重新预加载。
     *
     * @return 是否全部删除成功
     */
    public boolean clearAllCache() {
        synchronized (mTaskLock) {
            cancelAllTasks();
            boolean deleted = getCacheServer().clearAllCache();
            clearPreloadState();
            mComputeGeneration.incrementAndGet();
            return deleted;
        }
    }

    /**
     * 清空预加载状态记录。
     * <p>在删除缓存文件后必须调用，否则内存中"已预加载"的记录会与磁盘不一致，
     * 导致后续不再对该 url 发起预加载。
     */
    public void clearPreloadState() {
        synchronized (mTaskLock) {
            mPreloadedUrls.clear();
            mCheckedUrls.clear();
            mPriorityAttemptedUrls.clear();
            mPriorityBarrierUrl = null;
            mCurrentPlaybackUrl = null;
        }
    }

    /**
     * 取消指定 url 的预加载任务
     */
    public void cancelTask(String rawUrl) {
        synchronized (mTaskLock) {
            if (rawUrl != null && rawUrl.equals(mPriorityBarrierUrl)) {
                mPriorityBarrierUrl = null;
            }
            mPriorityAttemptedUrls.remove(rawUrl);
            PreloadTask task = mTasks.get(rawUrl);
            if (task != null) {
                task.cancel();
            }
        }
    }

    /**
     * 取消所有预加载任务，但<b>不</b>关闭引擎，会话与 url 列表保持不变。
     * <p>在删除缓存文件后必须调用：否则仍在执行的任务会继续把数据写进刚被删掉的
     * {@code .download} 文件，缓存清完立刻又被填回来，"清除缓存"等于没做。
     * <p>不主动触发窗口重算，因此不会立刻重新开始下载；等下次窗口变化（滑动、
     * 前后台切换）时才会按需重新预加载。
     */
    public void cancelAllTasks() {
        synchronized (mTaskLock) {
            for (PreloadTask task : mTasks.values()) {
                task.cancel();
            }
            mTasks.clear();
            mInFlight.clear();
            mPositions.clear();
            mPriorityAttemptedUrls.clear();
            mPriorityBarrierUrl = null;
        }
    }

    /**
     * Rejects and closes proxy requests belonging to one page only. This also covers
     * MediaInfoHelper/ExoPlayer requests queued outside {@link PreloadTask}.
     */
    public void cancelPlaybackRequests(PreloadSession session) {
        if (session == null) return;
        Set<String> urls = new HashSet<>(session.getUrlsSnapshot());
        synchronized (mTaskLock) {
            // The current player URL can resolve just before the matching asynchronous
            // preload-list callback publishes its URL snapshot.
            if (mCurrentPlaybackUrl != null) {
                urls.add(mCurrentPlaybackUrl);
            }
            for (PreloadSession other : mSessions) {
                urls.removeAll(other.getUrlsSnapshot());
            }
        }
        getCacheServer().cancelRequestsForUrls(urls);
    }

    private void cancelTasksOutsideActiveSessionsLocked() {
        Set<String> activeUrls = newConcurrentSet();
        for (PreloadSession session : mSessions) {
            session.collectActivePreloadUrls(activeUrls);
        }
        Iterator<Map.Entry<String, PreloadTask>> iterator = mTasks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, PreloadTask> entry = iterator.next();
            if (!activeUrls.contains(entry.getKey())) {
                entry.getValue().cancel();
                iterator.remove();
                mInFlight.remove(entry.getKey());
                mPositions.remove(entry.getKey());
                mPriorityAttemptedUrls.remove(entry.getKey());
                if (entry.getKey().equals(mPriorityBarrierUrl)) {
                    mPriorityBarrierUrl = null;
                }
            }
        }
    }

    /**
     * 获取播放地址，统一走 {@link HttpProxyCacheServer#getProxyUrl(String)}：
     * <ul>
     *   <li>缓存已完整 → 返回 {@code file://} 指向缓存文件，直接播放；</li>
     *   <li>缓存不完整（预加载进行中/边播边存）→ 返回代理地址，由代理从断点续传；</li>
     *   <li>完全没有缓存 → 返回代理地址，由代理<b>边播边缓存</b>。</li>
     * </ul>
     * 前两种是预加载成果的复用；第三种让<b>用户真正看过的视频</b>也进入缓存，
     * 二次进入/重播可秒开——否则会出现"看过的视频永远不缓存，没看过的预加载却缓存了"的倒挂。
     * <p>代理未存活时 {@code getProxyUrl} 内部会退回原始地址直连。
     * <p>部分缓存时保留当前 URL 的缓存请求，使播放请求能复用同一代理缓存。
     */
    public String getPlayUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return rawUrl;
        String previousUrl = mCurrentPlaybackUrl;
        mCurrentPlaybackUrl = rawUrl;
        if (previousUrl != null && !previousUrl.equals(rawUrl)) {
            // 客户端在调用本方法前已 Release 旧播放器（日志顺序：Release 旧 -> getPlayUrl(新) -> Init 新），
            // 因此可以安全地取消旧 URL 仍在进行的代理请求，立即释放被占用的代理线程；
            // 否则这些请求要等看门狗超时才会被回收，期间新页面的起播请求只能排队。
            Logger.info("取消上一页面 URL 的代理请求：" + previousUrl);
            cancelTask(previousUrl);
            getCacheServer().cancelRequestsForUrls(Collections.singletonList(previousUrl));
        }
        boolean fullyCached = getCacheServer().isCached(rawUrl);
        if (fullyCached) {
            mPreloadedUrls.add(rawUrl);
            mCheckedUrls.remove(rawUrl);
            cancelTask(rawUrl);
        } else if (mTasks.containsKey(rawUrl)) {
            Logger.info("播放接管：保留当前 URL 的缓存请求，等待播放器复用已有缓存");
        }
        reportHitOrMiss(rawUrl);
        String playUrl = getCacheServer().getProxyUrl(rawUrl);
        Logger.info("播放地址模式：" + (playUrl.startsWith("file:") ? "完整文件" : "本地代理"));
        return playUrl;
    }

    /**
     * 统计预加载命中情况。<b>只读内存记录，不查盘</b>：本方法在主线程被调用，
     * 不能在这里做磁盘 IO。
     * <p>只统计"尝试过预加载"的 url：既没命中也没未命中的（例如被网络策略拦掉、
     * 在黑名单里）说明压根没预加载，不该计入分母。
     */
    private void reportHitOrMiss(String rawUrl) {
        PreloadListener listener = mPreloadListener;
        if (listener == null) return;
        Integer position = mPositions.get(rawUrl);
        int pos = position != null ? position : -1;
        if (mPreloadedUrls.contains(rawUrl)) {
            listener.onPreloadHit(rawUrl, pos);
        } else if (!mInFlight.contains(rawUrl) && mCheckedUrls.contains(rawUrl)) {
            listener.onPreloadMiss(rawUrl, pos);
        }
    }

    /**
     * 默认埋点实现：累计计数并定期打印一行汇总，供调参时对照。
     * <p>业务方调用 {@link #setPreloadListener(PreloadListener)} 后本实现即被替换。
     */
    private static class LogPreloadListener implements PreloadListener {

        private final AtomicInteger mSubmit = new AtomicInteger();
        private final AtomicInteger mDone = new AtomicInteger();
        private final AtomicInteger mCancel = new AtomicInteger();
        private final AtomicLong mCancelBytes = new AtomicLong();
        private final AtomicInteger mHit = new AtomicInteger();
        private final AtomicInteger mMiss = new AtomicInteger();

        @Override
        public void onPreloadSubmit(String url, int position) {
            report();
        }

        @Override
        public void onPreloadDone(String url, int position, long bytes, long costMs) {
            mDone.incrementAndGet();
        }

        @Override
        public void onPreloadCancel(String url, int position, long bytes) {
            mCancel.incrementAndGet();
            mCancelBytes.addAndGet(bytes);
        }

        @Override
        public void onPreloadHit(String url, int position) {
            mHit.incrementAndGet();
        }

        @Override
        public void onPreloadMiss(String url, int position) {
            mMiss.incrementAndGet();
        }

        private void report() {
            int submit = mSubmit.incrementAndGet();
            if (submit % REPORT_INTERVAL != 0) return;
            int hit = mHit.get();
            int total = hit + mMiss.get();
            Logger.info("预加载统计：提交 " + submit
                    + " 完成 " + mDone.get()
                    + " 取消 " + mCancel.get() + "（浪费 " + (mCancelBytes.get() / 1024) + "KB）"
                    + " 命中 " + hit + "/" + total
                    + (total > 0 ? "（" + (hit * 100 / total) + "%）" : ""));
        }
    }

    /**
     * 释放全部预加载资源（一般在应用退出时调用）
     */
    public void shutdown() {
        List<PreloadSession> sessions;
        synchronized (mTaskLock) {
            if (mShutdown) return;
            for (PreloadTask task : mTasks.values()) {
                try {
                    task.cancel();
                } catch (RuntimeException e) {
                    Logger.warn("Error canceling preload during shutdown: " + e.getMessage());
                }
            }
            // 与 getInstance() 原子地切换状态；不在类锁内调用上游取消逻辑。
            synchronized (PreloadManager.class) {
                mShutdown = true;
                mTasks.clear();
                mInFlight.clear();
                mPositions.clear();
                sessions = new ArrayList<>(mSessions);
                mSessions.clear();
                mManualPlaybackBuffering = false;
                mPlaybackBuffering = false;
                mPreloadedUrls.clear();
                mCheckedUrls.clear();
                // 业务方可能传入持有 Activity 的匿名内部类，不清掉会泄漏
                mPreloadListener = null;
                // 已向旧任务发出取消信号后，才允许其他线程创建新管理器。
                if (sInstance == this) sInstance = null;
            }
        }
        try {
            for (PreloadSession session : sessions) session.close();
        } finally {
            mWorkerPool.shutdownNow();
            mScheduler.shutdownNow();
            mPriorityTailExecutor.shutdownNow();
            mTailExecutor.shutdownNow();
        }
    }
}
