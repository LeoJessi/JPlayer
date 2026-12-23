package top.jessi.videoplayer.exo;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.LoadControl;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.MappingTrackSelector;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;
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
    protected top.jessi.videoplayer.exo.ExoMediaSourceHelper mMediaSourceHelper;
    protected top.jessi.videoplayer.exo.ExoTrackNameProvider trackNameProvider;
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
    // 保存当前 Surface，用于 Player 重建后重新绑定
    private Surface mCurrentSurface = null;
    private long lastSpeedBytes = 0;
    // 网络错误重试计数器
    private int mNetworkRetryCount = 0;
    // 标记是否已释放，阻止延迟重试
    private volatile boolean mIsReleased = false;
    // 重试退避延迟基数（ms），实际延迟 = BASE_RETRY_DELAY_MS * (2 ^ retryCount)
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
        mTrackSelector.setParameters(
                mTrackSelector.buildUponParameters()
                        .setTunnelingEnabled(true)
        );
        mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                .setLoadControl(mLoadControl)
                .setRenderersFactory(mRenderersFactory)
                .setTrackSelector(mTrackSelector).build();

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
            MediaInfoHelper.cancelPreloadTrackNames(this);
            mTrackPreloadEnabled = false;
        }
        this.headers = headers;
        this.mSourcePath = path; // 保存原始路径供 getTrackInfo 使用
        mMediaSource = mMediaSourceHelper.getMediaSource(path, headers, false, errorCode);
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
    public void stop() {
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer == null)
            return;
        mMediaPlayer.stop();
    }

    @Override
    public void prepareAsync() {
        if (mMediaPlayer == null)
            return;
        if (mMediaSource == null) return;
        if (mSpeedPlaybackParameters != null) {
            mMediaPlayer.setPlaybackParameters(mSpeedPlaybackParameters);
        }
        mIsPreparing = true;
        mMediaPlayer.setMediaSource(mMediaSource);
        mMediaPlayer.prepare();
        mTrackPreloadEnabled = true;

        // 异步获取详细轨道名称，解析完成后释放媒体信息资源。
        if (mSourcePath != null && !mSourcePath.isEmpty()) {
            MediaInfoHelper.preloadTrackNames(mAppContext, mSourcePath, this);
        }
    }

    @Override
    public void reset() {
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer != null) {
            mMediaPlayer.stop();
            mMediaPlayer.clearMediaItems();
            mIsPreparing = false;
        }
        lastTotalRxBytes = 0;
        lastTimeStamp = 0;
        lastSpeedBytes = 0;
        // 重置网络错误重试计数器
        mNetworkRetryCount = 0;
        // 切换播放源时重置 FFmpeg 回退标志，下次播放重新尝试硬解
        mTriedFfmpegFallback = false;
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
        mTrackPreloadEnabled = false;
        // 取消当前播放器提交的媒体信息预加载；共享 URI 若仍被其他播放器使用则继续保留。
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mIsReleased = true; // 标记已释放，阻止延迟重试
        if (mMediaPlayer != null) {
            mMediaPlayer.removeListener(this);
            mMediaPlayer.setVideoSurface(null);
            mMediaPlayer.clearMediaItems();
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
        // 移到 if 外面，确保无论如何都重置
        mIsPreparing = false;
        mSourcePath = null;
        mMediaSource = null;
        lastTotalRxBytes = 0;
        lastTimeStamp = 0;
        lastSpeedBytes = 0;
        mSpeedPlaybackParameters = null;
        mNetworkRetryCount = 0;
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
        mCurrentSurface = surface;
        if (mMediaPlayer != null) {
            mMediaPlayer.setVideoSurface(surface);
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
    }

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        if (mPlayerEventListener == null) return;
        if (mIsPreparing) {
            if (playbackState == Player.STATE_READY) {
                mPlayerEventListener.onPrepared();
                mPlayerEventListener.onInfo(MEDIA_INFO_RENDERING_START, 0);
                mIsPreparing = false;
            }
            return;
        }
        switch (playbackState) {
            case Player.STATE_BUFFERING:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_START, getBufferedPercentage());
                break;
            case Player.STATE_READY:
                mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, getBufferedPercentage());
                break;
            case Player.STATE_ENDED:
                mPlayerEventListener.onCompletion();
                break;
            case Player.STATE_IDLE:
                break;
        }
    }

    @Override
    public void onPlayerError(@NonNull PlaybackException error) {
        errorCode = error.errorCode;
        // 解码器错误处理：硬解失败后自动切换到 FFmpeg 软解
        if (isDecoderError(error)) {
            // 如果还没尝试过 FFmpeg 回退，则切换到 PREFER 模式重新播放
            if (!mTriedFfmpegFallback && mSourcePath != null) {
                Log.w(TAG, "Hardware decoder failed, fallback to FFmpeg software decoder");
                mTriedFfmpegFallback = true;
                // 切换到 PREFER 模式（FFmpeg 优先）
                mRenderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER);
                // 重新创建 Player 以应用新的渲染器模式
                if (mMediaPlayer != null) {
                    mMediaPlayer.release();
                }
                mMediaPlayer = new ExoPlayer.Builder(mAppContext)
                        .setLoadControl(mLoadControl)
                        .setRenderersFactory(mRenderersFactory)
                        .setTrackSelector(mTrackSelector).build();
                mMediaPlayer.addListener(this);
                setOptions();
                // 重新绑定 Surface（关键！否则视频无画面）
                if (mCurrentSurface != null) {
                    mMediaPlayer.setVideoSurface(mCurrentSurface);
                }
                // 重新设置数据源并播放（使用 mSourcePath 保持路径持久化）
                setDataSource(mSourcePath, headers);
                prepareAsync();
                start();
                return;
            }
            // 已经尝试过 FFmpeg 或者没有路径，上报错误
            notifyError(error);
            return;
        }
        // 非解码器错误，统一使用带退避的重试机制
        if (mSourcePath != null) {
            retryWithBackoff(error);
        } else {
            notifyError(error);
        }
    }

    /**
     * 带指数退避的通用错误重试
     * 延迟策略：1s, 2s, 4s（递增退避，避免频繁重试加重服务器负担）
     * 使用 mSourcePath（永久保存原始路径），避免 path 被置 null 后无法继续重试
     */
    private void retryWithBackoff(PlaybackException error) {
        if (mIsReleased || mSourcePath == null || mNetworkRetryCount >= getMaxRetryCount()) {
            Log.w(TAG, "Retry exhausted (count=" + mNetworkRetryCount + "), reporting error");
            mNetworkRetryCount = 0;
            if (mMediaPlayer != null) {
                notifyError(error);
            }
            return;
        }
        mNetworkRetryCount++;
        long delay = BASE_RETRY_DELAY_MS * (1L << (mNetworkRetryCount - 1));
        Log.i(TAG, "Error detected, retry #" + mNetworkRetryCount + " after " + delay + "ms");
        // 使用 Handler 延迟重试，避免立即重试
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            // 如果 Player 已释放，取消重试
            if (mIsReleased || mMediaPlayer == null || mSourcePath == null) return;
            setDataSource(mSourcePath, headers);
            prepareAsync();
            start();
        }, delay);
    }

    /**
     * 判断是否为解码器相关错误（硬解不支持该格式/编码）
     * 这类错误重试无意义，应直接上报给上层处理
     */
    private boolean isDecoderError(@NonNull PlaybackException error) {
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
                        t.selected = !TextUtils.isEmpty(currentSubtitleId) && currentSubtitleId.equals(format.id);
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
            disableBean.selected = false;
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
                // 禁用字幕渲染器
                for (int renderIndex = 0; renderIndex < trackInfo.getRendererCount(); renderIndex++) {
                    if (trackInfo.getRendererType(renderIndex) == C.TRACK_TYPE_TEXT) {
                        DefaultTrackSelector.Parameters.Builder parametersBuilder =
                                mTrackSelector.getParameters().buildUpon();
                        parametersBuilder.setRendererDisabled(renderIndex, true);
                        mTrackSelector.setParameters(parametersBuilder);
                        TimedText timedText = new TimedText("");
                        dispatchTimedText(timedText);
                        return true;
                    }
                }
                return false;
            } else {
                TrackGroupArray trackGroupArray = trackInfo.getTrackGroups(trackBean.renderId);
                DefaultTrackSelector.SelectionOverride override = new DefaultTrackSelector.SelectionOverride(
                        trackBean.trackGroupId, trackBean.trackId);
                DefaultTrackSelector.Parameters.Builder parametersBuilder = mTrackSelector.buildUponParameters();
                parametersBuilder.setRendererDisabled(trackBean.renderId, false);
                parametersBuilder.setSelectionOverride(trackBean.renderId, trackGroupArray, override);
                mTrackSelector.setParameters(parametersBuilder);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }
}
