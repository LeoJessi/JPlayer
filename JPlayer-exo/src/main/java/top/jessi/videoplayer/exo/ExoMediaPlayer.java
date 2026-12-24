package top.jessi.videoplayer.exo;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.TrafficStats;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;

import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary;
import top.jessi.videoplayer.extend.MediaInfoHelper;
import top.jessi.videoplayer.extend.subtitle.PlayerSubtitleLayer;
import top.jessi.videoplayer.player.SubtitleLayer;
import top.jessi.videoplayer.player.AbstractPlayer;
import top.jessi.videoplayer.player.TimedText;
import top.jessi.videoplayer.player.TrackInfo;
import top.jessi.videoplayer.player.TrackInfoBean;

@OptIn(markerClass = UnstableApi.class)
public class ExoMediaPlayer extends AbstractPlayer implements Player.Listener {

    @Override public SubtitleLayer createSubtitleLayer(Context context) {
        return new PlayerSubtitleLayer(context);
    }

    private static final String TAG = "ExoMediaPlayer";
    protected Context mAppContext;
    protected ExoPlayer mMediaPlayer;
    protected MediaSource mMediaSource;
    protected ExoMediaSourceHelper mMediaSourceHelper;
    protected ExoTrackNameProvider trackNameProvider;
    private PlaybackParameters mSpeedPlaybackParameters;
    private boolean mIsPreparing;
    private LoadControl mLoadControl;
    private DefaultRenderersFactory mRenderersFactory;
    private DefaultTrackSelector mTrackSelector;

    private int errorCode = -100;
    private Map<String, String> headers;
    // 保存原始数据源路径，用于 getTrackInfo 中获取媒体信息（path 会在播放开始后被置空）
    private String mSourcePath;
    private boolean mTrackPreloadEnabled;
    // 标记是否已尝试过 FFmpeg 软解回退
    private boolean mTriedFfmpegFallback = false;
    private static final int EXTRACTOR_DEFAULT = 0;
    private static final int EXTRACTOR_FFMPEG_HARDWARE = 1;
    private static final int EXTRACTOR_FFMPEG_SOFTWARE = 2;
    private int mExtractorMode = EXTRACTOR_DEFAULT;
    // 保存当前 Surface，用于 Player 重建后重新绑定
    private Surface mCurrentSurface = null;
    private long lastSpeedBytes = 0;
    // 网络错误重试计数器
    private int mNetworkRetryCount = 0;
    private Runnable mPendingRetry;
    private Handler mPlaybackHandler;
    private final Runnable mPrepareWatchdog = this::onPrepareTimeout;
    private final Runnable mFirstFrameWatchdog = this::onFirstFrameTimeout;
    private final Runnable mBufferingWatchdog = this::onBufferingTimeout;
    private final Runnable mStablePlaybackWatchdog = this::onStablePlayback;
    private boolean mPrepareWatchdogScheduled;
    private boolean mFirstFrameWatchdogScheduled;
    private boolean mBufferingWatchdogScheduled;
    private boolean mStablePlaybackWatchdogScheduled;
    private boolean mPreparedReported;
    private boolean mRenderingReported;
    private boolean mFirstFrameRendered;
    private long mInitialPositionMs = C.TIME_UNSET;
    private boolean mInitialPositionHandled;
    private long mScheduledPrepareTimeoutMs;
    private long mFfmpegPrepareStartedAtMs = C.TIME_UNSET;
    private long mFfmpegReadyAtMs = C.TIME_UNSET;
    private Format mSelectedAudioFormat;
    private Format mSelectedSubtitleFormat;
    private boolean mAudioSelectionUsesFfmpeg;
    private boolean mSubtitleSelectionUsesFfmpeg;
    private boolean mRestoreAudioSelection;
    private boolean mRestoreSubtitleSelection;
    private long mLastBufferPosition;
    private long mLastPlaybackPosition;
    private long mLastTransferredBytes;
    private long mStablePlaybackPosition;
    // 数据源在加载线程回调，缓冲监测在播放器线程读取。
    private final AtomicLong mTransferredBytes = new AtomicLong();
    private final TransferListener mTransferListener = new TransferListener() {
        @Override
        public void onTransferInitializing(DataSource source, DataSpec dataSpec, boolean isNetwork) { }

        @Override
        public void onTransferStart(DataSource source, DataSpec dataSpec, boolean isNetwork) { }

        @Override
        public void onBytesTransferred(DataSource source, DataSpec dataSpec, boolean isNetwork, int bytesTransferred) {
            if (bytesTransferred > 0) mTransferredBytes.addAndGet(bytesTransferred);
        }

        @Override
        public void onTransferEnd(DataSource source, DataSpec dataSpec, boolean isNetwork) { }
    };
    private static final long STABLE_PLAYBACK_MS = 10000L;
    // 标记是否已释放，阻止延迟重试
    private volatile boolean mIsReleased = false;
    // 重试延迟按 1、2、4 秒递增，最大为 32 秒。
    private static final long BASE_RETRY_DELAY_MS = 1000L;

    public ExoMediaPlayer(Context context) {
        mAppContext = context.getApplicationContext();
        mMediaSourceHelper = top.jessi.videoplayer.exo.ExoMediaSourceHelper.getInstance(context);
    }

    @Override
    public void initPlayer() {
        // 将 prepareAsync 超时时间同步到 HTTP 数据源，统一控制连接/读取/写入超时
        mMediaSourceHelper.setPrepareTimeoutMs(getPrepareTimeoutMs());
        if (mRenderersFactory == null) {
            // 使用 NextRenderersFactory，集成 FFmpeg 软解能力
            // 支持 H265/HEVC 视频解码和 AAC 音频解码，解决设备兼容性问题
            mRenderersFactory = new NextRenderersFactory(mAppContext);
            // 硬解失败时自动回退到列表中下一个解码器
            mRenderersFactory.setEnableDecoderFallback(true);
            // 默认使用 ON 模式：硬解优先，失败后通过 onPlayerError 自动切换到 FFmpeg
            mRenderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        }
        if (mTrackSelector == null) {
            mTrackSelector = new DefaultTrackSelector(mAppContext);
        }
        if (mLoadControl == null) {
            mLoadControl = new DefaultLoadControl();
        }
        // 保持原有默认行为，容器兼容回退时单独禁用隧道模式。
        setTunnelingEnabled(true);
        mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                .setLoadControl(mLoadControl)
                .setRenderersFactory(mRenderersFactory)
                .setTrackSelector(mTrackSelector).build();
        mPlaybackHandler = new Handler(mMediaPlayer.getApplicationLooper());

        setOptions();

        mMediaPlayer.addListener(this);
        mIsReleased = false;
    }

    public DefaultTrackSelector getTrackSelector() {
        return mTrackSelector;
    }

    @Override
    public void setDataSource(String path) {
        setDataSource(path, new HashMap<>());
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        if (mSourcePath != null && !mSourcePath.equals(path)) {
            cancelExoPrepareTimeout();
            cancelPendingRetry();
            cancelPlaybackWatchdogs();
            mIsPreparing = false;
            resetReportedState();
            mNetworkRetryCount = 0;
            mInitialPositionMs = C.TIME_UNSET;
            mInitialPositionHandled = false;
            errorCode = -1;
            MediaInfoHelper.cancelPreloadTrackNames(this);
            mTrackPreloadEnabled = false;
            clearRememberedTrackSelections();
            if (mExtractorMode != EXTRACTOR_DEFAULT || mTriedFfmpegFallback) {
                if (mTriedFfmpegFallback && mMediaPlayer != null) {
                    rebuildPlayer(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON, true);
                } else {
                    setTunnelingEnabled(true);
                }
                mExtractorMode = EXTRACTOR_DEFAULT;
                mTriedFfmpegFallback = false;
            }
        }
        this.headers = headers;
        this.mSourcePath = path; // 保存原始路径供 getTrackInfo 使用
        mMediaSource = mExtractorMode == EXTRACTOR_DEFAULT
                ? mMediaSourceHelper.getMediaSource(path, headers, false, errorCode, mTransferListener)
                : mMediaSourceHelper.getFfmpegMediaSource(path, headers, mTransferListener);
        errorCode = -1;
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        //no support
    }

    @Override
    public void start() {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.setPlayWhenReady(true);
    }

    @Override
    public void pause() {
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.setPlayWhenReady(false);
    }

    @Override
    public boolean canPauseDuringRecovery() {
        return mPendingRetry != null && mMediaPlayer != null && mMediaPlayer.getPlayWhenReady();
    }

    @Override
    public void stop() {
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        mIsPreparing = false;
        resetReportedState();
        mInitialPositionMs = C.TIME_UNSET;
        mInitialPositionHandled = false;
        mFfmpegPrepareStartedAtMs = C.TIME_UNSET;
        mFfmpegReadyAtMs = C.TIME_UNSET;
        mRestoreAudioSelection = false;
        mRestoreSubtitleSelection = false;
        mNetworkRetryCount = 0;
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.stop();
    }

    @Override
    public void prepareAsync() {
        prepareSource(false, C.TIME_UNSET);
    }

    @Override
    public void setInitialPositionForPrepare(long positionMs) {
        mInitialPositionMs = positionMs > 0 ? positionMs : C.TIME_UNSET;
        mInitialPositionHandled = false;
    }

    @Override
    public boolean isInitialPositionHandled() {
        // 新解析器也必须确认支持定位，否则上层沿用准备完成后的原有处理。
        return mInitialPositionHandled && mMediaPlayer != null
                && mMediaPlayer.isCurrentMediaItemSeekable();
    }

    private void prepareSource(boolean recovery, long positionMs) {
        if (mMediaPlayer == null)
            return;
        if (mMediaSource == null) return;
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        if (!recovery) {
            resetReportedState();
            mNetworkRetryCount = 0;
        }
        mRestoreAudioSelection = mSelectedAudioFormat != null;
        mRestoreSubtitleSelection = mSelectedSubtitleFormat != null;
        if (mSpeedPlaybackParameters != null) {
            mMediaPlayer.setPlaybackParameters(mSpeedPlaybackParameters);
        }
        ExoPlayer player = mMediaPlayer;
        mIsPreparing = true;
        mFirstFrameRendered = false;
        startExoPrepareTimeout();
        if (recovery && positionMs != C.TIME_UNSET) {
            player.setMediaSource(mMediaSource, Math.max(0L, positionMs));
        } else {
            player.setMediaSource(mMediaSource);
        }
        if (mExtractorMode != EXTRACTOR_DEFAULT) {
            mFfmpegPrepareStartedAtMs = SystemClock.elapsedRealtime();
            mFfmpegReadyAtMs = C.TIME_UNSET;
            Log.i(TAG, "FFmpeg prepare: initialPositionMs="
                    + (recovery && positionMs != C.TIME_UNSET ? positionMs : "default")
                    + ", requestedPositionMs="
                    + (mInitialPositionMs == C.TIME_UNSET ? "none" : mInitialPositionMs)
                    + ", initialPositionHandled=" + mInitialPositionHandled);
        }
        player.prepare();
        mTrackPreloadEnabled = true;

        // 异步获取详细轨道名称，解析完成后释放媒体信息资源。
        if (mSourcePath != null && !mSourcePath.isEmpty()) {
            MediaInfoHelper.preloadTrackNames(mAppContext, mSourcePath, this);
        }
        if (recovery && mMediaPlayer == player && mRenderingReported && mPlayerEventListener != null
                && mIsPreparing && player.getPlayWhenReady()) {
            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, 0);
        }
    }

    @Override
    public void reset() {
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        resetReportedState();
        mRestoreAudioSelection = false;
        mRestoreSubtitleSelection = false;
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        boolean rebuildRenderers = mExtractorMode == EXTRACTOR_FFMPEG_SOFTWARE
                || mTriedFfmpegFallback;
        boolean restoreTunneling = mExtractorMode != EXTRACTOR_DEFAULT;
        if (mMediaPlayer != null) {
            mMediaPlayer.stop();
            mMediaPlayer.clearMediaItems();
            mIsPreparing = false;
            if (rebuildRenderers) {
                rebuildPlayer(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON, true);
            } else if (restoreTunneling) {
                setTunnelingEnabled(true);
            }
        }
        lastTotalRxBytes = 0;
        lastTimeStamp = 0;
        lastSpeedBytes = 0;
        // 重置网络错误重试计数器
        mNetworkRetryCount = 0;
        mInitialPositionMs = C.TIME_UNSET;
        mInitialPositionHandled = false;
        mFfmpegPrepareStartedAtMs = C.TIME_UNSET;
        mFfmpegReadyAtMs = C.TIME_UNSET;
        // 切换播放源时重置 FFmpeg 回退标志，下次播放重新尝试硬解
        mTriedFfmpegFallback = false;
        mExtractorMode = EXTRACTOR_DEFAULT;
        // 恢复为 ON 模式（硬解优先）
        if (mRenderersFactory != null) {
            mRenderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        }
    }

    @Override
    public boolean isPlaying() {
        if (mMediaPlayer == null)
            return false;
        int state = mMediaPlayer.getPlaybackState();
        switch (state) {
            case Player.STATE_BUFFERING:
            case Player.STATE_READY:
                return mMediaPlayer.getPlayWhenReady();
            case Player.STATE_IDLE:
            case Player.STATE_ENDED:
            default:
                return false;
        }
    }

    @Override
    public void seekTo(long time) {
        if (mMediaPlayer == null) return;
        // 边界保护：负数置 0，超过时长则钳位到 duration
        // ExoPlayer 内部已有 clamp，但显式钳位可在 duration 尚未加载完时提供一致行为，
        long duration = mMediaPlayer.getDuration();
        if (duration <= 0) return;
        if (time >= duration) {
            time = duration - 2000;
        } else if (time < 0) {
            time = 0;
        }
        mMediaPlayer.seekTo(time);
    }

    @Override
    public void release() {
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        mTrackPreloadEnabled = false;
        // 取消当前播放器提交的媒体信息预加载；共享 URI 若仍被其他播放器使用则继续保留。
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mIsReleased = true; // 标记已释放，阻止延迟重试
        clearRememberedTrackSelections();
        if (mMediaPlayer != null) {
            mMediaPlayer.removeListener(this);
            mMediaPlayer.setVideoSurface(null);
            mMediaPlayer.clearMediaItems();
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
        // 移到 if 外面，确保无论如何都重置
        mIsPreparing = false;
        resetReportedState();
        mSourcePath = null;
        mMediaSource = null;
        mCurrentSurface = null;
        lastTotalRxBytes = 0;
        lastTimeStamp = 0;
        lastSpeedBytes = 0;
        mSpeedPlaybackParameters = null;
        mNetworkRetryCount = 0;
        mInitialPositionMs = C.TIME_UNSET;
        mInitialPositionHandled = false;
        mFfmpegPrepareStartedAtMs = C.TIME_UNSET;
        mFfmpegReadyAtMs = C.TIME_UNSET;
        mExtractorMode = EXTRACTOR_DEFAULT;
        mTriedFfmpegFallback = false;
        if (mRenderersFactory != null) {
            mRenderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        }
        mPlaybackHandler = null;
    }

    @Override
    public long getCurrentPosition() {
        if (mMediaPlayer == null)
            return 0;
        return mMediaPlayer.getCurrentPosition();
    }

    @Override
    public long getDuration() {
        if (mMediaPlayer == null)
            return 0;
        return mMediaPlayer.getDuration();
    }

    @Override
    public int getBufferedPercentage() {
        return mMediaPlayer == null ? 0 : mMediaPlayer.getBufferedPercentage();
    }

    @Override
    public void setSurface(Surface surface) {
        if (mCurrentSurface != surface) {
            mFirstFrameRendered = false;
            cancelFirstFrameWatchdog();
        }
        mCurrentSurface = surface;
        if (mMediaPlayer != null) {
            mMediaPlayer.setVideoSurface(surface);
            maybeReportRenderingStart();
            updatePlaybackWatchdogs();
        }
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        if (holder == null)
            setSurface(null);
        else
            setSurface(holder.getSurface());
    }

    @Override
    public void setVolume(float leftVolume, float rightVolume) {
        if (mMediaPlayer != null)
            mMediaPlayer.setVolume((leftVolume + rightVolume) / 2);
    }

    @Override
    public void setLooping(boolean isLooping) {
        if (mMediaPlayer != null)
            mMediaPlayer.setRepeatMode(isLooping ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
    }

    @Override
    public void setOptions() {
        //准备好就开始播放
        mMediaPlayer.setPlayWhenReady(true);
    }

    @Override
    public void setSpeed(float speed) {
        PlaybackParameters playbackParameters = new PlaybackParameters(speed);
        mSpeedPlaybackParameters = playbackParameters;
        if (mMediaPlayer != null) {
            mMediaPlayer.setPlaybackParameters(playbackParameters);
        }
    }

    @Override
    public float getSpeed() {
        if (mSpeedPlaybackParameters != null) {
            return mSpeedPlaybackParameters.speed;
        }
        return 1f;
    }

    private long lastTotalRxBytes = 0;

    private long lastTimeStamp = 0;

    private boolean unsupported() {
        if (mAppContext == null) {
            return true;
        }
        return TrafficStats.getUidRxBytes(mAppContext.getApplicationInfo().uid) == TrafficStats.UNSUPPORTED;
    }

    @Override
    public long getTcpSpeed() {
        if (mAppContext == null || unsupported()) {
            return 0;
        }
        long total = TrafficStats.getTotalRxBytes();
        long time = System.currentTimeMillis();
        long timeDiff = time - lastTimeStamp;
        // 避免除以零，同时过滤掉时间差过小的情况（< 100ms 视为同一次采样）
        if (timeDiff < 100) {
            return lastSpeedBytes;
        }
        long diff = total - lastTotalRxBytes;
        long speed = (diff * 1000) / timeDiff; // 转换为字节/秒
        lastTimeStamp = time;
        lastTotalRxBytes = total;
        lastSpeedBytes = speed;
        return speed;
    }

    @Override
    public void onTracksChanged(Tracks tracks) {
        if (trackNameProvider == null)
            trackNameProvider = new ExoTrackNameProvider(mAppContext.getResources());
        restoreTrackSelections(tracks);
        maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        ExoPlayer player = mMediaPlayer;
        if (player == null || mIsReleased) return;
        if (mIsPreparing) {
            if (playbackState == Player.STATE_READY) {
                cancelExoPrepareTimeout();
                mIsPreparing = false;
                if (mExtractorMode != EXTRACTOR_DEFAULT) {
                    mFfmpegReadyAtMs = SystemClock.elapsedRealtime();
                    Log.i(TAG, "FFmpeg ready: prepareElapsedMs="
                            + (mFfmpegPrepareStartedAtMs == C.TIME_UNSET ? -1
                            : mFfmpegReadyAtMs - mFfmpegPrepareStartedAtMs)
                            + ", positionMs=" + player.getCurrentPosition()
                            + ", seekable=" + player.isCurrentMediaItemSeekable()
                            + ", initialPositionHandled=" + isInitialPositionHandled());
                }
                boolean firstPreparation = !mPreparedReported;
                mPreparedReported = true;
                if (mPlayerEventListener != null) {
                    if (firstPreparation) mPlayerEventListener.onPrepared();
                    else if (mRenderingReported && player.getPlayWhenReady()) {
                        mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                    }
                }
                if (mMediaPlayer != player || mIsReleased || !mPreparedReported) return;
                maybeReportRenderingStart();
                updatePlaybackWatchdogs();
            } else if (playbackState == Player.STATE_ENDED) {
                cancelExoPrepareTimeout();
                cancelPlaybackWatchdogs();
                mIsPreparing = false;
                if (mPlayerEventListener != null) mPlayerEventListener.onCompletion();
            }
            return;
        }
        if (mPlayerEventListener != null) {
            switch (playbackState) {
                case Player.STATE_BUFFERING:
                    if (mRenderingReported && player.getPlayWhenReady()) {
                        mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
                    }
                    break;
                case Player.STATE_READY:
                    if (mRenderingReported && player.getPlayWhenReady()) {
                        mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                    }
                    break;
                case Player.STATE_ENDED:
                    mPlayerEventListener.onCompletion();
                    break;
                default:
                    break;
            }
        }
        if (mMediaPlayer != player || mIsReleased) return;
        maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
        if (mIsPreparing) {
            if (playWhenReady) startExoPrepareTimeout();
            else cancelExoPrepareTimeout();
        }
        maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        if (isPlaying) maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onPlaybackSuppressionReasonChanged(int playbackSuppressionReason) {
        maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition,
                                        int reason) {
        // seek 后的帧属于新的渲染周期，不能沿用跳转前的首帧状态。
        if (reason != Player.DISCONTINUITY_REASON_SEEK
                || (oldPosition.mediaItemIndex == newPosition.mediaItemIndex
                && oldPosition.positionMs == newPosition.positionMs)) return;
        mFirstFrameRendered = false;
        cancelFirstFrameWatchdog();
        cancelBufferingWatchdog();
        cancelStablePlaybackWatchdog();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onRenderedFirstFrame() {
        mFirstFrameRendered = true;
        if (mMediaPlayer != null && mExtractorMode != EXTRACTOR_DEFAULT) {
            long now = SystemClock.elapsedRealtime();
            Log.i(TAG, "FFmpeg first frame: sinceReadyMs="
                    + (mFfmpegReadyAtMs == C.TIME_UNSET ? -1 : now - mFfmpegReadyAtMs)
                    + ", sincePrepareMs=" + (mFfmpegPrepareStartedAtMs == C.TIME_UNSET ? -1
                    : now - mFfmpegPrepareStartedAtMs)
                    + ", positionMs=" + mMediaPlayer.getCurrentPosition());
        }
        cancelFirstFrameWatchdog();
        maybeReportRenderingStart();
        updatePlaybackWatchdogs();
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        cancelExoPrepareTimeout();
        cancelPlaybackWatchdogs();
        Log.w(TAG, "playerError code=" + error.errorCode + " name="
                + error.getErrorCodeName() + " causeType="
                + (error.getCause() == null ? "none" : error.getCause().getClass().getName()));
        errorCode = error.errorCode;
        boolean decoderError = isDecoderError(error);
        // 普通媒体在解码或容器解析失败时，优先尝试替换容器解析器。
        if (mExtractorMode == EXTRACTOR_DEFAULT && (decoderError || isContainerParsingError(error))
                && canUseFfmpegExtractor()) {
            startFfmpegExtractorFallback(EXTRACTOR_FFMPEG_HARDWARE);
            return;
        }
        if (decoderError) {
            if (mExtractorMode == EXTRACTOR_FFMPEG_HARDWARE) {
                if (canUseFfmpegExtractor() && supportsFailedRendererWithFfmpeg(error)) {
                    startFfmpegExtractorFallback(EXTRACTOR_FFMPEG_SOFTWARE);
                } else {
                    reportTerminalError(error);
                }
                return;
            }
            // 如果还没尝试过 FFmpeg 回退，则切换到 PREFER 模式重新播放
            if (!mTriedFfmpegFallback && mSourcePath != null) {
                Log.w(TAG, "Hardware decoder failed, fallback to FFmpeg software decoder");
                mTriedFfmpegFallback = true;
                long position = rebuildPlayer(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER, true);
                // 重新设置数据源并播放（使用 mSourcePath 保持路径持久化）
                setDataSource(mSourcePath, headers);
                prepareSource(true, position);
                return;
            }
            // 已经尝试过 FFmpeg 或者没有路径，上报错误
            reportTerminalError(error);
            return;
        }
        // 鉴权失败交由上层处理，其余非解码器错误使用退避重试。
        if (mSourcePath != null && !isHttpAuthenticationError(error)) {
            retryWithBackoff(error);
        } else {
            reportTerminalError(error);
        }
    }

    /**
     * 带指数退避的通用错误重试
     * 延迟策略：从 1 秒开始递增退避，最大 32 秒。
     * 使用 mSourcePath（永久保存原始路径），避免 path 被置 null 后无法继续重试
     */
    private void retryWithBackoff(PlaybackException error) {
        if (mIsReleased || mSourcePath == null || mNetworkRetryCount >= getMaxRetryCount()) {
            Log.w(TAG, "Retry exhausted (count=" + mNetworkRetryCount + "), reporting error");
            mNetworkRetryCount = 0;
            if (mMediaPlayer != null) {
                reportTerminalError(error);
            }
            return;
        }
        mNetworkRetryCount++;
        long delay = BASE_RETRY_DELAY_MS * (1L << Math.min(mNetworkRetryCount - 1, 5));
        Log.i(TAG, "Error detected, retry #" + mNetworkRetryCount + " after " + delay + "ms");
        final long retryPosition = mPreparedReported && !mMediaPlayer.isCurrentMediaItemLive()
                ? mMediaPlayer.getCurrentPosition()
                : !mPreparedReported && mInitialPositionHandled ? mInitialPositionMs : C.TIME_UNSET;
        // 使用 Handler 延迟重试，避免立即重试
        cancelPendingRetry();
        mPendingRetry = () -> {
            mPendingRetry = null;
            // 如果 Player 已释放，取消重试
            if (mIsReleased || mMediaPlayer == null || mSourcePath == null) return;
            setDataSource(mSourcePath, headers);
            prepareSource(true, retryPosition);
        };
        mPlaybackHandler.postDelayed(mPendingRetry, delay);
        if (mRenderingReported && mPlayerEventListener != null && mMediaPlayer.getPlayWhenReady()) {
            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
        }
    }

    private static boolean isHttpAuthenticationError(PlaybackException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) cause).responseCode;
                return code == 401 || code == 403;
            }
        }
        return false;
    }

    private void cancelPendingRetry() {
        if (mPendingRetry != null) {
            if (mPlaybackHandler != null) mPlaybackHandler.removeCallbacks(mPendingRetry);
            mPendingRetry = null;
        }
    }

    private void startExoPrepareTimeout() {
        if (mPrepareWatchdogScheduled || mPlaybackHandler == null || mMediaPlayer == null
                || !mIsPreparing || !mMediaPlayer.getPlayWhenReady() || !isPrepareTimeoutEnabled()) return;
        mPrepareWatchdogScheduled = true;
        // 回退时如果准备阶段还需定位，给予与播放中缓冲相同的观察时间。
        mScheduledPrepareTimeoutMs = mExtractorMode != EXTRACTOR_DEFAULT
                && !mPreparedReported && mInitialPositionHandled
                ? getBufferingTimeoutMs() : getPrepareTimeoutMs();
        mPlaybackHandler.postDelayed(mPrepareWatchdog, mScheduledPrepareTimeoutMs);
    }

    private void cancelExoPrepareTimeout() {
        if (mPlaybackHandler != null) mPlaybackHandler.removeCallbacks(mPrepareWatchdog);
        mPrepareWatchdogScheduled = false;
    }

    private void resetReportedState() {
        mPreparedReported = false;
        mRenderingReported = false;
        mFirstFrameRendered = false;
    }

    private boolean hasSelectedTrack(int type) {
        if (mMediaPlayer == null) return false;
        for (Tracks.Group group : mMediaPlayer.getCurrentTracks().getGroups()) {
            if (group.getType() == type && group.isSelected()) return true;
        }
        return false;
    }

    private void maybeReportRenderingStart() {
        if (mRenderingReported || !mPreparedReported || mIsPreparing || mIsReleased
                || mMediaPlayer == null || mPlayerEventListener == null
                || mMediaPlayer.getPlaybackState() != Player.STATE_READY
                || !mMediaPlayer.isPlaying()) return;
        boolean video = hasSelectedTrack(C.TRACK_TYPE_VIDEO);
        boolean surfaceAvailable = mCurrentSurface != null && mCurrentSurface.isValid();
        if (video && surfaceAvailable) {
            if (!mFirstFrameRendered) return;
        } else if (!hasSelectedTrack(C.TRACK_TYPE_AUDIO)) {
            return;
        }
        mRenderingReported = true;
        mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
    }

    private void updatePlaybackWatchdogs() {
        if (mPlaybackHandler == null || mMediaPlayer == null || mIsReleased) return;
        boolean readyToPlay = mPreparedReported && !mIsPreparing && mMediaPlayer.getPlayWhenReady()
                && mMediaPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE;
        int state = mMediaPlayer.getPlaybackState();
        boolean waitForFrame = readyToPlay && state == Player.STATE_READY && !mFirstFrameRendered
                && mCurrentSurface != null && mCurrentSurface.isValid() && hasSelectedTrack(C.TRACK_TYPE_VIDEO);
        if (waitForFrame && isPrepareTimeoutEnabled()) {
            if (!mFirstFrameWatchdogScheduled) {
                mFirstFrameWatchdogScheduled = true;
                mPlaybackHandler.postDelayed(mFirstFrameWatchdog, getPrepareTimeoutMs());
            }
        } else {
            cancelFirstFrameWatchdog();
        }

        if (readyToPlay && state == Player.STATE_BUFFERING && isPrepareTimeoutEnabled()
                && canMonitorPlaybackTransfers()) {
            if (!mBufferingWatchdogScheduled) {
                mBufferingWatchdogScheduled = true;
                mLastBufferPosition = mMediaPlayer.getBufferedPosition();
                mLastPlaybackPosition = mMediaPlayer.getCurrentPosition();
                mLastTransferredBytes = mTransferredBytes.get();
                mPlaybackHandler.postDelayed(mBufferingWatchdog, getBufferingTimeoutMs());
            }
        } else {
            cancelBufferingWatchdog();
        }

        boolean hasVideo = hasSelectedTrack(C.TRACK_TYPE_VIDEO);
        boolean audioWithoutSurface = (mCurrentSurface == null || !mCurrentSurface.isValid())
                && hasSelectedTrack(C.TRACK_TYPE_AUDIO);
        boolean rendering = hasVideo ? mFirstFrameRendered || audioWithoutSurface
                : hasSelectedTrack(C.TRACK_TYPE_AUDIO);
        if (mNetworkRetryCount > 0 && mMediaPlayer.isPlaying() && rendering) {
            if (!mStablePlaybackWatchdogScheduled) {
                mStablePlaybackWatchdogScheduled = true;
                mStablePlaybackPosition = mMediaPlayer.getCurrentPosition();
                mPlaybackHandler.postDelayed(mStablePlaybackWatchdog, STABLE_PLAYBACK_MS);
            }
        } else {
            cancelStablePlaybackWatchdog();
        }
    }

    private long getBufferingTimeoutMs() {
        long timeout = getPrepareTimeoutMs();
        return timeout > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : timeout * 2;
    }

    private void onFirstFrameTimeout() {
        mFirstFrameWatchdogScheduled = false;
        if (mMediaPlayer == null || mIsReleased || !mPreparedReported || mIsPreparing
                || mMediaPlayer.getPlaybackState() != Player.STATE_READY || !mMediaPlayer.isPlaying()
                || mFirstFrameRendered || mCurrentSurface == null || !mCurrentSurface.isValid()
                || !hasSelectedTrack(C.TRACK_TYPE_VIDEO)) return;
        handlePlaybackStall("Video first frame timeout after " + getPrepareTimeoutMs() + "ms");
    }

    private void onBufferingTimeout() {
        mBufferingWatchdogScheduled = false;
        if (mMediaPlayer == null || mIsReleased || !mPreparedReported || mIsPreparing
                || mMediaPlayer.getPlaybackState() != Player.STATE_BUFFERING
                || !mMediaPlayer.getPlayWhenReady()
                || mMediaPlayer.getPlaybackSuppressionReason() != Player.PLAYBACK_SUPPRESSION_REASON_NONE
                || !canMonitorPlaybackTransfers()) return;
        long bufferedPosition = mMediaPlayer.getBufferedPosition();
        long position = mMediaPlayer.getCurrentPosition();
        if (bufferedPosition > mLastBufferPosition || position > mLastPlaybackPosition
                || mTransferredBytes.get() != mLastTransferredBytes) {
            updatePlaybackWatchdogs();
            return;
        }
        handlePlaybackStall("Buffering stalled for " + getBufferingTimeoutMs() + "ms");
    }

    private void onStablePlayback() {
        mStablePlaybackWatchdogScheduled = false;
        if (mMediaPlayer == null || mIsReleased || !mMediaPlayer.isPlaying()) return;
        if (mMediaPlayer.getCurrentPosition() > mStablePlaybackPosition) mNetworkRetryCount = 0;
        updatePlaybackWatchdogs();
    }

    private void cancelFirstFrameWatchdog() {
        if (mPlaybackHandler != null) mPlaybackHandler.removeCallbacks(mFirstFrameWatchdog);
        mFirstFrameWatchdogScheduled = false;
    }

    private void cancelBufferingWatchdog() {
        if (mPlaybackHandler != null) mPlaybackHandler.removeCallbacks(mBufferingWatchdog);
        mBufferingWatchdogScheduled = false;
    }

    private void cancelStablePlaybackWatchdog() {
        if (mPlaybackHandler != null) mPlaybackHandler.removeCallbacks(mStablePlaybackWatchdog);
        mStablePlaybackWatchdogScheduled = false;
    }

    private void cancelPlaybackWatchdogs() {
        cancelFirstFrameWatchdog();
        cancelBufferingWatchdog();
        cancelStablePlaybackWatchdog();
    }

    private void handlePlaybackStall(String message) {
        Log.w(TAG, message);
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        if (tryFfmpegExtractorFallback()) return;
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mIsPreparing = false;
        mMediaPlayer.stop();
        notifyError(new Exception(message));
    }

    private void reportTerminalError(PlaybackException error) {
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mIsPreparing = false;
        notifyError(error);
    }

    @Override
    protected void onPrepareTimeout() {
        mPrepareWatchdogScheduled = false;
        if (!mIsPreparing || mIsReleased || mMediaPlayer == null || !mMediaPlayer.getPlayWhenReady()) return;
        long timeoutMs = mScheduledPrepareTimeoutMs;
        cancelExoPrepareTimeout();
        cancelPendingRetry();
        cancelPlaybackWatchdogs();
        Log.w(TAG, "prepareAsync timeout after " + timeoutMs + "ms");
        if (tryFfmpegExtractorFallback()) return;
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mIsPreparing = false;
        mMediaPlayer.stop();
        notifyError(new Exception("prepareAsync timeout after " + timeoutMs + "ms"));
    }

    /** 普通媒体准备超时时，依次尝试 FFmpeg 容器解析和软解。 */
    private boolean tryFfmpegExtractorFallback() {
        if (!canUseFfmpegExtractor() || mExtractorMode == EXTRACTOR_FFMPEG_SOFTWARE) return false;
        if (mExtractorMode == EXTRACTOR_FFMPEG_HARDWARE) {
            if (!supportsSelectedMediaWithFfmpeg()) return false;
            startFfmpegExtractorFallback(EXTRACTOR_FFMPEG_SOFTWARE);
            return true;
        }
        startFfmpegExtractorFallback(EXTRACTOR_FFMPEG_HARDWARE);
        return true;
    }

    private boolean canUseFfmpegExtractor() {
        // NextLib 的 ReopeningDataSource 使用 API 24 的 Math.addExact。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mSourcePath == null
                || mMediaPlayer == null || mMediaSource == null || !FfmpegLibrary.isAvailable()) return false;
        // HLS、DASH、RTSP 等使用各自的数据源，不能作为普通文件重新解析。
        if (mExtractorMode == EXTRACTOR_DEFAULT && !(mMediaSource instanceof ProgressiveMediaSource)) return false;
        String scheme = Uri.parse(mSourcePath).getScheme();
        if (!isObservedDataSourceScheme(scheme)) return false;
        if (mMediaPlayer.isCurrentMediaItemLive() || mMediaPlayer.isCurrentMediaItemDynamic()
                || mMediaPlayer.getDuration() == C.TIME_UNSET || mMediaPlayer.getDuration() <= 0) return false;
        MediaItem.LocalConfiguration config = mMediaSource.getMediaItem().localConfiguration;
        if (config == null || config.drmConfiguration != null) return false;
        boolean selectedMedia = false;
        for (Tracks.Group group : mMediaPlayer.getCurrentTracks().getGroups()) {
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) return false;
                if (group.isTrackSelected(i) && (MimeTypes.isVideo(format.sampleMimeType)
                        || MimeTypes.isAudio(format.sampleMimeType))) selectedMedia = true;
            }
        }
        return selectedMedia;
    }

    private boolean canMonitorPlaybackTransfers() {
        // RTSP 等可能不经过此 DataSource；DRM 授权请求也无法由此观察。
        if (mSourcePath == null || mMediaSource == null || mMediaPlayer == null
                || !isObservedDataSourceScheme(Uri.parse(mSourcePath).getScheme())) return false;
        MediaItem.LocalConfiguration config = mMediaSource.getMediaItem().localConfiguration;
        if (config == null || config.drmConfiguration != null) return false;
        for (Tracks.Group group : mMediaPlayer.getCurrentTracks().getGroups()) {
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE) return false;
            }
        }
        return hasSelectedTrack(C.TRACK_TYPE_VIDEO) || hasSelectedTrack(C.TRACK_TYPE_AUDIO);
    }

    private static boolean isObservedDataSourceScheme(String scheme) {
        return scheme == null || scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")
                || scheme.equalsIgnoreCase("file") || scheme.equalsIgnoreCase("content")
                || scheme.equalsIgnoreCase("asset") || scheme.equalsIgnoreCase("android.resource")
                || scheme.equalsIgnoreCase("rawresource") || scheme.equalsIgnoreCase("data");
    }

    private boolean supportsSelectedMediaWithFfmpeg() {
        for (Tracks.Group group : mMediaPlayer.getCurrentTracks().getGroups()) {
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                String mimeType = group.getTrackFormat(i).sampleMimeType;
                if ((MimeTypes.isVideo(mimeType) || MimeTypes.isAudio(mimeType))
                        && FfmpegLibrary.supportsFormat(mimeType)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean supportsFailedRendererWithFfmpeg(PlaybackException error) {
        if (error instanceof ExoPlaybackException) {
            Format format = ((ExoPlaybackException) error).rendererFormat;
            if (format != null && format.sampleMimeType != null) {
                String mimeType = format.sampleMimeType;
                return (MimeTypes.isVideo(mimeType) || MimeTypes.isAudio(mimeType))
                        && FfmpegLibrary.supportsFormat(mimeType);
            }
        }
        return supportsSelectedMediaWithFfmpeg();
    }

    private static boolean isContainerParsingError(PlaybackException error) {
        if (error.errorCode != PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                && error.errorCode != PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) return false;
        // 部分解析器会把读网异常包装为 ParserException；网络故障应走重试而非更换解析器。
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.HttpDataSourceException || cause instanceof SocketException
                    || cause instanceof InterruptedIOException || cause instanceof UnknownHostException) return false;
        }
        return true;
    }

    private void startFfmpegExtractorFallback(int mode) {
        boolean useInitialPosition = !mPreparedReported && mInitialPositionMs != C.TIME_UNSET
                && (mInitialPositionHandled || mMediaPlayer.isCurrentMediaItemSeekable());
        if (useInitialPosition && !mInitialPositionHandled) {
            long durationMs = mMediaPlayer.getDuration();
            if (durationMs > 0 && mInitialPositionMs >= durationMs) {
                mInitialPositionMs = Math.max(0L, durationMs - 2000L);
            }
            mInitialPositionHandled = true;
        }
        mExtractorMode = mode;
        mNetworkRetryCount = 0;
        mTriedFfmpegFallback = mode == EXTRACTOR_FFMPEG_SOFTWARE;
        int rendererMode = mode == EXTRACTOR_FFMPEG_SOFTWARE
                ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                : DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON;
        Log.w(TAG, "Retrying with FFmpeg extractor; decoder="
                + (mode == EXTRACTOR_FFMPEG_SOFTWARE ? "software preferred" : "hardware preferred"));
        long position = rebuildPlayer(rendererMode, false);
        if (useInitialPosition) position = mInitialPositionMs;
        mMediaSource = mMediaSourceHelper.getFfmpegMediaSource(mSourcePath, headers, mTransferListener);
        prepareSource(true, position);
    }

    private void setTunnelingEnabled(boolean enabled) {
        if (mTrackSelector != null) {
            mTrackSelector.setParameters(mTrackSelector.buildUponParameters().setTunnelingEnabled(enabled));
        }
    }

    /** 重建渲染器时保留播放器状态和 Surface，返回原播放位置。 */
    private long rebuildPlayer(int rendererMode, boolean tunnelingEnabled) {
        cancelExoPrepareTimeout();
        cancelPlaybackWatchdogs();
        Looper looper = mMediaPlayer.getApplicationLooper();
        boolean playWhenReady = mMediaPlayer.getPlayWhenReady();
        float volume = mMediaPlayer.getVolume();
        int repeatMode = mMediaPlayer.getRepeatMode();
        long position = mMediaPlayer.isCurrentMediaItemLive()
                ? C.TIME_UNSET : mMediaPlayer.getCurrentPosition();
        PlaybackParameters playbackParameters = mMediaPlayer.getPlaybackParameters();
        mMediaPlayer.removeListener(this);
        mMediaPlayer.release();
        mRenderersFactory.setExtensionRendererMode(rendererMode);
        setTunnelingEnabled(tunnelingEnabled);
        mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                .setLooper(looper)
                .setLoadControl(mLoadControl)
                .setRenderersFactory(mRenderersFactory)
                .setTrackSelector(mTrackSelector).build();
        mMediaPlayer.addListener(this);
        mMediaPlayer.setPlayWhenReady(playWhenReady);
        mMediaPlayer.setVolume(volume);
        mMediaPlayer.setRepeatMode(repeatMode);
        mMediaPlayer.setPlaybackParameters(playbackParameters);
        if (mCurrentSurface != null) mMediaPlayer.setVideoSurface(mCurrentSurface);
        return position;
    }

    /**
     * 判断是否为解码器相关错误（硬解不支持该格式/编码）
     * 这类错误重试无意义，应直接上报给上层处理
     */
    private boolean isDecoderError(@NonNull PlaybackException error) {
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
            case PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
                return true;
            default:
                break;
        }
        Throwable cause = error.getCause();
        while (cause != null) {
            if (cause instanceof IllegalStateException) {
                String msg = cause.getMessage();
                if (msg != null && (msg.contains("dequeueOutputBuffer")
                        || msg.contains("configure")
                        || msg.contains("start"))) {
                    return true;
                }
            }
            // MediaCodec 相关的 MediaCodecVideoDecoderException
            String className = cause.getClass().getSimpleName();
            if (className.contains("MediaCodec")
                    && (className.contains("Decoder") || className.contains("Renderer"))) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    @Override
    public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onVideoSizeChanged(videoSize.width, videoSize.height);
            if (videoSize.unappliedRotationDegrees > 0) {
                mPlayerEventListener.onInfo(MEDIA_INFO_VIDEO_ROTATION_CHANGED, videoSize.unappliedRotationDegrees);
            }
        }
    }

    @Override
    public void onCues(@NonNull CueGroup cueGroup) {
        Player.Listener.super.onCues(cueGroup);
        if (!hasTimedTextListeners()) return;
        // 禁用后可能仍有排队中的旧字幕回调，不能重新显示字幕。
        if (mTrackSelector != null && mTrackSelector.getParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return;
        List<Cue> cues = cueGroup.cues;
        String subtitle = "";
        if (!cues.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Cue cue : cues) {
                if (cue.text != null) sb.append(cue.text).append("\n");
            }
            subtitle = sb.toString().trim();
        }
        TimedText timedText = new TimedText(subtitle);
        dispatchTimedText(timedText);
    }

    // ==================== Track Info ====================

    private void clearRememberedTrackSelections() {
        boolean clearAudio = mSelectedAudioFormat != null;
        boolean clearSubtitle = mSelectedSubtitleFormat != null;
        mSelectedAudioFormat = null;
        mSelectedSubtitleFormat = null;
        mRestoreAudioSelection = false;
        mRestoreSubtitleSelection = false;
        if (mTrackSelector != null && (clearAudio || clearSubtitle)) {
            DefaultTrackSelector.Parameters.Builder builder = mTrackSelector.buildUponParameters();
            if (clearAudio) builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO);
            if (clearSubtitle) builder.clearOverridesOfType(C.TRACK_TYPE_TEXT);
            mTrackSelector.setParameters(builder);
        }
    }

    private void restoreTrackSelections(Tracks tracks) {
        if (mTrackSelector == null || (!mRestoreAudioSelection && !mRestoreSubtitleSelection)) return;
        DefaultTrackSelector.Parameters.Builder builder = mTrackSelector.buildUponParameters();
        boolean changed = false;
        if (mRestoreAudioSelection && tracks.containsType(C.TRACK_TYPE_AUDIO)) {
            mRestoreAudioSelection = false;
            restoreTrackSelection(builder, tracks, C.TRACK_TYPE_AUDIO, mSelectedAudioFormat,
                    mAudioSelectionUsesFfmpeg == (mExtractorMode != EXTRACTOR_DEFAULT));
            changed = true;
        }
        if (mRestoreSubtitleSelection && tracks.containsType(C.TRACK_TYPE_TEXT)) {
            mRestoreSubtitleSelection = false;
            restoreTrackSelection(builder, tracks, C.TRACK_TYPE_TEXT, mSelectedSubtitleFormat,
                    mSubtitleSelectionUsesFfmpeg == (mExtractorMode != EXTRACTOR_DEFAULT));
            changed = true;
        }
        if (changed) mTrackSelector.setParameters(builder);
    }

    private void restoreTrackSelection(DefaultTrackSelector.Parameters.Builder builder, Tracks tracks,
                                       int type, Format previous, boolean sameExtractor) {
        TrackGroup bestGroup = null;
        Format bestFormat = null;
        int bestIndex = -1;
        int bestScore = 0;
        boolean ambiguous = false;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != type) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i, true)) continue;
                Format candidate = group.getTrackFormat(i);
                int score = trackMatchScore(previous, candidate, sameExtractor);
                if (score > bestScore) {
                    bestScore = score;
                    bestGroup = group.getMediaTrackGroup();
                    bestFormat = candidate;
                    bestIndex = i;
                    ambiguous = false;
                } else if (score > 0 && score == bestScore) {
                    ambiguous = true;
                }
            }
        }
        builder.clearOverridesOfType(type);
        if (bestGroup != null && !ambiguous) {
            builder.setTrackTypeDisabled(type, false);
            builder.setOverrideForType(new TrackSelectionOverride(bestGroup, bestIndex));
            if (type == C.TRACK_TYPE_AUDIO) {
                mSelectedAudioFormat = bestFormat;
                mAudioSelectionUsesFfmpeg = mExtractorMode != EXTRACTOR_DEFAULT;
            } else {
                mSelectedSubtitleFormat = bestFormat;
                mSubtitleSelectionUsesFfmpeg = mExtractorMode != EXTRACTOR_DEFAULT;
            }
        } else {
            Log.w(TAG, "Cannot uniquely restore track selection for type=" + type);
        }
    }

    private static int trackMatchScore(Format previous, Format candidate, boolean sameExtractor) {
        if (previous == null) return 0;
        if (!TextUtils.isEmpty(previous.language) && !TextUtils.isEmpty(candidate.language)
                && !previous.language.equalsIgnoreCase(candidate.language)) return 0;
        if (!TextUtils.isEmpty(previous.label) && !TextUtils.isEmpty(candidate.label)
                && !previous.label.equalsIgnoreCase(candidate.label)) return 0;
        int score = 0;
        // 不同解析器生成的轨道 ID 未必可比较，跨解析器仅按语言或标签匹配。
        if (sameExtractor && !TextUtils.isEmpty(previous.id) && previous.id.equals(candidate.id)) score += 100;
        if (!TextUtils.isEmpty(previous.language) && previous.language.equalsIgnoreCase(candidate.language)) score += 40;
        if (!TextUtils.isEmpty(previous.label) && previous.label.equalsIgnoreCase(candidate.label)) score += 50;
        if (score > 0 && !TextUtils.isEmpty(previous.sampleMimeType)
                && previous.sampleMimeType.equals(candidate.sampleMimeType)) score += 5;
        return score;
    }

    /**
     * 获取音轨和字幕轨道信息。
     * 使用 nextlib-mediainfo 通过 FFmpeg 获取详细的轨道名称。
     */
    @Override
    public TrackInfo getTrackInfo() {
        TrackInfo data = new TrackInfo();
        if (mMediaPlayer == null || mTrackSelector == null) {
            return data;
        }
        MappingTrackSelector.MappedTrackInfo trackInfo = mTrackSelector.getCurrentMappedTrackInfo();
        if (trackInfo == null) {
            return data;
        }
        boolean subtitlesDisabled = mTrackSelector.getParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT);

        // 获取当前选中的轨道ID
        String currentAudioId = "";
        String currentSubtitleId = "";
        for (Tracks.Group group : mMediaPlayer.getCurrentTracks().getGroups()) {
            if (!group.isSelected()) continue;
            for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                if (!group.isTrackSelected(trackIndex)) continue;
                Format format = group.getTrackFormat(trackIndex);
                if (MimeTypes.isAudio(format.sampleMimeType)) {
                    currentAudioId = format.id;
                }
                if (MimeTypes.isText(format.sampleMimeType)) {
                    currentSubtitleId = format.id;
                }
            }
        }

        // 通过 nextlib-mediainfo 获取详细轨道信息
        // 使用 mSourcePath 而不是 path，因为 path 在播放开始后会变为 null
        MediaInfoHelper.TrackNames trackNames = mSourcePath == null ? null
                : MediaInfoHelper.getCachedTrackNames(mSourcePath);
        if (trackNames == null && mTrackPreloadEnabled && !TextUtils.isEmpty(mSourcePath)) {
            MediaInfoHelper.preloadTrackNames(mAppContext, mSourcePath, this);
        }
        for (int groupArrayIndex = 0; groupArrayIndex < trackInfo.getRendererCount(); groupArrayIndex++) {
            TrackGroupArray groupArray = trackInfo.getTrackGroups(groupArrayIndex);
            for (int groupIndex = 0; groupIndex < groupArray.length; groupIndex++) {
                TrackGroup group = groupArray.get(groupIndex);
                for (int formatIndex = 0; formatIndex < group.length; formatIndex++) {
                    Format format = group.getFormat(formatIndex);
                    if (MimeTypes.isAudio(format.sampleMimeType)) {
                        TrackInfoBean t = new TrackInfoBean();
                        t.trackId = formatIndex;
                        t.selected = !TextUtils.isEmpty(currentAudioId) && currentAudioId.equals(format.id);
                        t.trackGroupId = groupIndex;
                        t.renderId = groupArrayIndex;
                        // 使用 FFmpeg 获取的详细名称
                        if (trackNames != null) {
                            t.name = trackNames.getAudioName(groupIndex);
                        }
                        // 如果 FFmpeg 没有获取到，回退到 ExoPlayer 的简单名称
                        if (t.name == null || t.name.isEmpty()) {
                            if (trackNameProvider == null) {
                                trackNameProvider = new ExoTrackNameProvider(mAppContext.getResources());
                            }
                            String trackName = trackNameProvider.getTrackName(format);
                            t.name = trackName.contains("Track ") ? trackName + (groupIndex + 1) : trackName;
                        }
                        data.addAudio(t);
                    } else if (MimeTypes.isText(format.sampleMimeType)) {
                        TrackInfoBean t = new TrackInfoBean();
                        t.trackId = formatIndex;
                        t.selected = !subtitlesDisabled && !TextUtils.isEmpty(currentSubtitleId)
                                && currentSubtitleId.equals(format.id);
                        t.trackGroupId = groupIndex;
                        t.renderId = groupArrayIndex;
                        // 使用 FFmpeg 获取的详细名称
                        if (trackNames != null) {
                            t.name = trackNames.getSubtitleName(groupIndex);
                        }
                        // 如果 FFmpeg 没有获取到，回退到 ExoPlayer 的简单名称
                        if (t.name == null || t.name.isEmpty()) {
                            if (trackNameProvider == null) {
                                trackNameProvider = new ExoTrackNameProvider(mAppContext.getResources());
                            }
                            t.name = trackNameProvider.getTrackName(format);
                        }
                        data.addSubtitle(t);
                    }
                }
            }
        }
        if (!data.getSubtitle().isEmpty()) {
            // 禁用字幕
            TrackInfoBean firstSubtitle = data.getSubtitle().get(0);
            TrackInfoBean disableBean = new TrackInfoBean();
            disableBean.name = "Disable";
            disableBean.trackId = -1;
            disableBean.trackGroupId = -1;
            disableBean.renderId = firstSubtitle.renderId;
            disableBean.selected = subtitlesDisabled;
            data.addSubtitle(0, disableBean);
        }
        return data;
    }

    /**
     * 切换音轨或字幕轨道
     *
     * @param trackBean 轨道信息对象，为 null 时禁用字幕
     * @return true 表示切换成功，false 表示失败
     */
    @Override
    public boolean setTrack(TrackInfoBean trackBean) {
        if (mTrackSelector == null) {
            return false;
        }
        MappingTrackSelector.MappedTrackInfo trackInfo = mTrackSelector.getCurrentMappedTrackInfo();
        if (trackInfo == null) {
            return false;
        }

        try {
            if (trackBean == null || (trackBean.trackId == -1 && trackBean.trackGroupId == -1)) {
                // 按轨道类型禁用字幕，避免渲染器重排后禁用错误的索引。
                for (int renderIndex = 0; renderIndex < trackInfo.getRendererCount(); renderIndex++) {
                    if (trackInfo.getRendererType(renderIndex) == C.TRACK_TYPE_TEXT) {
                        DefaultTrackSelector.Parameters.Builder parametersBuilder =
                                mTrackSelector.getParameters().buildUpon();
                        parametersBuilder.clearOverridesOfType(C.TRACK_TYPE_TEXT);
                        parametersBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
                        mSelectedSubtitleFormat = null;
                        mRestoreSubtitleSelection = false;
                        mTrackSelector.setParameters(parametersBuilder);
                        TimedText timedText = new TimedText("");
                        dispatchTimedText(timedText);
                        return true;
                    }
                }
                return false;
            } else {
                int type = trackInfo.getRendererType(trackBean.renderId);
                if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_TEXT) return false;
                TrackGroupArray trackGroupArray = trackInfo.getTrackGroups(trackBean.renderId);
                TrackGroup group = trackGroupArray.get(trackBean.trackGroupId);
                Format selected = group.getFormat(trackBean.trackId);
                DefaultTrackSelector.Parameters.Builder parametersBuilder = mTrackSelector.buildUponParameters();
                parametersBuilder.setTrackTypeDisabled(type, false);
                parametersBuilder.setOverrideForType(new TrackSelectionOverride(group, trackBean.trackId));
                if (type == C.TRACK_TYPE_AUDIO) {
                    mSelectedAudioFormat = selected;
                    mAudioSelectionUsesFfmpeg = mExtractorMode != EXTRACTOR_DEFAULT;
                    mRestoreAudioSelection = false;
                } else {
                    mSelectedSubtitleFormat = selected;
                    mSubtitleSelectionUsesFfmpeg = mExtractorMode != EXTRACTOR_DEFAULT;
                    mRestoreSubtitleSelection = false;
                }
                mTrackSelector.setParameters(parametersBuilder);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }
}
