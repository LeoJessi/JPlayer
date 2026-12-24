package top.jessi.videoplayer.ijk;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.text.TextUtils;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.util.HashMap;
import java.util.Map;

import top.jessi.videoplayer.extend.MediaInfoHelper;
import top.jessi.videoplayer.extend.subtitle.PlayerSubtitleLayer;
import top.jessi.videoplayer.player.SubtitleLayer;
import top.jessi.videoplayer.player.TimedText;
import top.jessi.videoplayer.player.TrackInfo;
import top.jessi.videoplayer.player.TrackInfoBean;
import top.jessi.videoplayer.player.JPlayer;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;
import tv.danmaku.ijk.media.player.IjkTimedText;
import tv.danmaku.ijk.media.player.misc.ITrackInfo;
import tv.danmaku.ijk.media.player.misc.IjkTrackInfo;
import top.jessi.videoplayer.player.AbstractPlayer;

public class IjkPlayer extends AbstractPlayer implements IMediaPlayer.OnErrorListener,
        IMediaPlayer.OnCompletionListener, IMediaPlayer.OnInfoListener,
        IMediaPlayer.OnBufferingUpdateListener, IMediaPlayer.OnPreparedListener,
        IMediaPlayer.OnVideoSizeChangedListener, IjkMediaPlayer.OnNativeInvokeListener,
        IMediaPlayer.OnTimedTextListener {

    @Override public SubtitleLayer createSubtitleLayer(Context context) {
        return new PlayerSubtitleLayer(context);
    }

    /**
     * IJK 解码模式
     */
    public enum DecodeMode {
        /**
         * 软件解码（FFmpeg）
         * 不添加任何硬解参数，由 FFmpeg 进行软解
         * 兼容性最好，硬解兼容性差的机型推荐使用
         */
        SOFTWARE,
        /**
         * 硬件解码（MediaCodec）
         * 开启 MediaCodec 硬解码，降低 CPU 占用和功耗
         * 适合大部分机型，少数机型硬解异常时需回退到软解
         */
        HARDWARE
    }

    /**
     * 全局默认解码模式，默认 SOFTWARE（软解）
     * 建议在 Application.onCreate() 中调用 {@link #setDefaultDecodeMode(DecodeMode)} 设置
     */
    private static DecodeMode sDefaultDecodeMode = DecodeMode.SOFTWARE;

    /**
     * 实例级别解码模式，未设置时使用全局默认值
     */
    private DecodeMode mDecodeMode = sDefaultDecodeMode;

    private static final String TAG = "JPlayer-IjkPlayer";

    protected IjkMediaPlayer mMediaPlayer;
    private int mBufferedPercent;
    private final Context mAppContext;
    // 保存原始数据源路径，用于 getTrackInfo 中获取媒体信息
    private String mSourcePath;
    private boolean mTrackPreloadEnabled;
    // IJK 轨道切换和字幕回调可能异步到达，禁用后忽略已排队的字幕。
    private volatile boolean mSubtitleDisabled;

    public IjkPlayer(Context context) {
        mAppContext = context;
    }

    /**
     * 设置全局默认解码模式（影响后续创建的所有 IjkPlayer 实例）
     * <p>
     * 建议在 Application.onCreate() 中调用一次
     *
     * @param mode 解码模式
     */
    public static void setDefaultDecodeMode(DecodeMode mode) {
        sDefaultDecodeMode = mode;
    }

    /**
     * 设置当前播放器的解码模式（需在 initPlayer() 之前调用才生效）
     * <p>
     * 优先级高于全局默认值
     *
     * @param mode 解码模式
     * @return 当前 IjkPlayer 实例，支持链式调用
     */
    public IjkPlayer setDecodeMode(DecodeMode mode) {
        mDecodeMode = mode;
        return this;
    }

    /**
     * 获取当前播放器的解码模式
     */
    public DecodeMode getDecodeMode() {
        return mDecodeMode;
    }

    @Override
    public void initPlayer() {
        mSubtitleDisabled = false;
        mMediaPlayer = new IjkMediaPlayer();
        //native日志
        IjkMediaPlayer.native_setLogLevel(JPlayer.getConfig().mIsEnableLog ? IjkMediaPlayer.IJK_LOG_INFO :
                IjkMediaPlayer.IJK_LOG_SILENT);
        setOptions();
        mMediaPlayer.setOnErrorListener(this);
        mMediaPlayer.setOnCompletionListener(this);
        mMediaPlayer.setOnInfoListener(this);
        mMediaPlayer.setOnBufferingUpdateListener(this);
        mMediaPlayer.setOnPreparedListener(this);
        mMediaPlayer.setOnVideoSizeChangedListener(this);
        mMediaPlayer.setOnNativeInvokeListener(this);
        mMediaPlayer.setOnTimedTextListener(this);
    }

    @Override
    public void setOptions() {
        // ==================== CODEC 层：解码模式相关 ====================
        applyCodecOptions();

        // ==================== FORMAT 层：协议/解复用相关 ====================

        // 设置探测流格式的最大时长（微秒），值越小首开越快；默认 10000000（10秒）
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzemaxduration", 100000L);

        // 设置分析流的超时时间（毫秒），避免弱网下长时间阻塞在探测阶段
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration_timeout", 3000L);

        // 设置探测数据大小（字节），减小可以加快首开
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 512 * 1024);

        // 设置解复用阶段的最大帧率，控制内存占用
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "max-fps", 30);

        // 开启非阻塞式网络IO，避免网络抖动时阻塞播放器线程
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "non_block", 1L);

        // 设置网络超时时间（微秒），默认 0 表示无限等待；此处设为 15 秒
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", getPrepareTimeoutMs() * 1000L);

        // 允许的协议白名单，按需开启需要的协议以节省探测开销
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "protocol_whitelist",
                "concat,ffconcat,ijkio,ffio,rtmp,rtsp,async,cache,crypto,file,subfile,dash,http,https,pipe,rtp,tcp," +
                        "tls,udp,data,ijkhttphook,ijkinject,ijklivehook,ijklongurl,ijksegment,ijktcphook,ijkurlhook");

        // 禁用安全模式，允许访问文件描述符
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "safe", 0L);

        // 设置 TCP 接收缓冲区大小（字节），适当增大可提升弱网下的吞吐量
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "recv_buffer_size", 1048576L);

        // ==================== SWS 层：视频缩放/像素格式转换 ====================

        // 设置缩放算法：bilinear 速度快、效果好，适合大多数场景
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_SWS, "sws_flags", "bilinear");

        // ==================== PLAYER 层：播放器行为相关 ====================

        // 设置最小缓冲帧数，达到此帧数后才开始播放；值越少首开越快，但越容易卡顿
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "min-frames", 2);

        // 设置最大缓冲字节数，超过后丢弃多余帧防止延迟累积
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 15728640L);

        // 设置最大缓存时长（微秒），超过后触发丢帧以追赶进度
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max_cached_duration", 15000000L);

        // 关闭播放缓冲，减少首开延迟；适用于低延迟场景（如直播）
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 0L);

        // 开启精准 seek，seek 时定位到精确位置而非最近关键帧
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 1L);

        // 设置丢帧阈值，当音画延迟超过此值时丢帧追赶
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 15L);

        // 视频渲染队列大小，减少渲染延迟
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "video-pictq-size", 3);

        // 开启 OpenGL 渲染（如果设备支持），提升渲染效率
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "overlay-format", IjkMediaPlayer.SDL_FCC_RV32);

        // 不使用视频后处理滤镜，减少 CPU 开销
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "skip_loop_filter", 48L);

        // // 确保字幕解码器启用
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "subtitle", 1L);
        // // 在每个数据包之后启用 I/O 上下文的刷新
        mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "flush_packets", 1);
    }

    /**
     * 根据解码模式设置编解码参数
     */
    private void applyCodecOptions() {
        if (mDecodeMode == DecodeMode.HARDWARE) {
            // 开启硬解码（MediaCodec），大幅降低 CPU 占用和功耗
            mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "mediacodec-all-videos", 1L);
            // 硬解码时自动处理视频旋转
            mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "mediacodec-auto-rotate", 1L);
            // 硬解码时自动处理分辨率切换（如 HLS/DASH 自适应切换）
            mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "mediacodec-handle-resolution-change", 1L);
            // 硬解码使用同步模式，避免异步模式下的额外延迟
            mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "mediacodec-sync", 1L);
        }
        // SOFTWARE 模式下不添加硬解参数，由 FFmpeg 默认软解
    }

    @Override
    public void setDataSource(String path) {
        setDataSource(path, new HashMap<>());
    }

    @Override
    public void setDataSource(String path, Map<String, String> headers) {
        if (mMediaPlayer == null) return;
        mSubtitleDisabled = false;
        if (mSourcePath != null && !mSourcePath.equals(path)) {
            MediaInfoHelper.cancelPreloadTrackNames(this);
            mTrackPreloadEnabled = false;
        }
        headers = JPlayer.resolveHeaders(headers, "ijk");
        this.mSourcePath = path; // 保存原始路径供 getTrackInfo 使用
        try {
            Uri uri = Uri.parse(path);
            if (ContentResolver.SCHEME_ANDROID_RESOURCE.equals(uri.getScheme())) {
                RawDataSourceProvider rawDataSourceProvider = RawDataSourceProvider.create(mAppContext, uri);
                mMediaPlayer.setDataSource(rawDataSourceProvider);
            } else {
                String userAgent = headers.remove("User-Agent");
                if (!TextUtils.isEmpty(userAgent)) {
                    mMediaPlayer.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", userAgent);
                }
                mMediaPlayer.setDataSource(mAppContext, uri, headers);
            }
        } catch (Exception e) {
            notifyError(e);
        }
    }

    @Override
    public void setDataSource(AssetFileDescriptor fd) {
        mTrackPreloadEnabled = false;
        mSubtitleDisabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        mSourcePath = null;
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.setDataSource(new RawDataSourceProvider(fd));
        } catch (Exception e) {
            notifyError(e);
        }
    }

    @Override
    public void pause() {
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.pause();
        } catch (IllegalStateException e) {
            notifyError(e);
        }
    }

    @Override
    public void start() {
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.start();
        } catch (IllegalStateException e) {
            notifyError(e);
        }
    }

    @Override
    public void stop() {
        mTrackPreloadEnabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.stop();
        } catch (IllegalStateException e) {
            notifyError(e);
        }
    }

    @Override
    public void prepareAsync() {
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.prepareAsync();
        } catch (IllegalStateException e) {
            notifyError(e);
            return;
        }

        // 异步获取详细轨道名称，解析完成后释放媒体信息资源。
        mTrackPreloadEnabled = true;
        if (mSourcePath != null && !mSourcePath.isEmpty()) {
            MediaInfoHelper.preloadTrackNames(mAppContext, mSourcePath, this);
        }
    }

    @Override
    public void reset() {
        mTrackPreloadEnabled = false;
        mSubtitleDisabled = false;
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer == null) return;
        mMediaPlayer.reset();
        mMediaPlayer.setOnVideoSizeChangedListener(this);
        setOptions();
    }

    @Override
    public boolean isPlaying() {
        if (mMediaPlayer == null) return false;
        return mMediaPlayer.isPlaying();
    }

    @Override
    public void seekTo(long time) {
        if (mMediaPlayer == null) return;
        try {
            // 边界保护：负数置 0，超过时长则钳位到 duration，
            // 避免 FFmpeg 底层对越界值返回错误导致 onSeekComplete 异常
            long duration = mMediaPlayer.getDuration();
            if (duration <= 0) return;
            if (time >= duration) {
                time = duration - 2000;
            } else if (time < 0) {
                time = 0;
            }
            mMediaPlayer.seekTo((int) time);
        } catch (IllegalStateException e) {
            notifyError(e);
        }
    }

    @Override
    public void release() {
        mTrackPreloadEnabled = false;
        // 取消当前播放器提交的媒体信息预加载；共享 URI 若仍被其他播放器使用则继续保留。
        MediaInfoHelper.cancelPreloadTrackNames(this);
        if (mMediaPlayer == null) return;
        mMediaPlayer.setOnErrorListener(null);
        mMediaPlayer.setOnCompletionListener(null);
        mMediaPlayer.setOnInfoListener(null);
        mMediaPlayer.setOnBufferingUpdateListener(null);
        mMediaPlayer.setOnPreparedListener(null);
        mMediaPlayer.setOnVideoSizeChangedListener(null);
        mMediaPlayer.release();
    }

    @Override
    public long getCurrentPosition() {
        if (mMediaPlayer == null) return 0;
        return mMediaPlayer.getCurrentPosition();
    }

    @Override
    public long getDuration() {
        if (mMediaPlayer == null) return 0;
        return mMediaPlayer.getDuration();
    }

    @Override
    public int getBufferedPercentage() {
        return mBufferedPercent;
    }

    @Override
    public void setSurface(Surface surface) {
        if (mMediaPlayer == null) return;
        mMediaPlayer.setSurface(surface);
    }

    @Override
    public void setDisplay(SurfaceHolder holder) {
        if (mMediaPlayer == null) return;
        mMediaPlayer.setDisplay(holder);
    }

    @Override
    public void setVolume(float v1, float v2) {
        if (mMediaPlayer == null) return;
        mMediaPlayer.setVolume(v1, v2);
    }

    @Override
    public void setLooping(boolean isLooping) {
        if (mMediaPlayer == null) return;
        mMediaPlayer.setLooping(isLooping);
    }

    @Override
    public void setSpeed(float speed) {
        if (mMediaPlayer == null) return;
        mMediaPlayer.setSpeed(speed);
    }

    @Override
    public float getSpeed() {
        if (mMediaPlayer == null) return 1f;
        return mMediaPlayer.getSpeed();
    }

    @Override
    public long getTcpSpeed() {
        if (mMediaPlayer == null) return 0;
        return mMediaPlayer.getTcpSpeed();
    }

    @Override
    public boolean onError(IMediaPlayer mp, int what, int extra) {
        notifyError(new Exception("IJKPlayer error: what=" + what + ", extra=" + extra));
        return true;
    }

    @Override
    public void onCompletion(IMediaPlayer mp) {
        mPlayerEventListener.onCompletion();
    }

    @Override
    public boolean onInfo(IMediaPlayer mp, int what, int extra) {
        if (what == IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
            // 底层已发送 BUFFERING_START 但未发送 BUFFERING_END，
            // 此时视频已开始渲染，说明缓冲已完成，补发 BUFFERING_END
            mPlayerEventListener.onInfo(MEDIA_INFO_BUFFERING_END, 0);
        }
        mPlayerEventListener.onInfo(what, extra);
        return true;
    }

    @Override
    public void onBufferingUpdate(IMediaPlayer mp, int percent) {
        mBufferedPercent = percent;
    }

    @Override
    public void onPrepared(IMediaPlayer mp) {
        mPlayerEventListener.onPrepared();
        // 修复播放纯音频时状态出错问题
        if (!isVideo()) {
            mPlayerEventListener.onInfo(AbstractPlayer.MEDIA_INFO_RENDERING_START, 0);
        }
    }

    private boolean isVideo() {
        if (mMediaPlayer == null) return false;
        IjkTrackInfo[] trackInfo = mMediaPlayer.getTrackInfo();
        if (trackInfo == null) return false;
        for (IjkTrackInfo info : trackInfo) {
            if (info.getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onVideoSizeChanged(IMediaPlayer mp, int width, int height, int sar_num, int sar_den) {
        int videoWidth = mp.getVideoWidth();
        int videoHeight = mp.getVideoHeight();
        if (videoWidth != 0 && videoHeight != 0) {
            mPlayerEventListener.onVideoSizeChanged(videoWidth, videoHeight);
        }
    }

    @Override
    public void onTimedText(IMediaPlayer iMediaPlayer, IjkTimedText ijkTimedText) {
        if (iMediaPlayer != mMediaPlayer || mSubtitleDisabled || !hasTimedTextListeners()) return;
        dispatchTimedText(new TimedText(ijkTimedText == null ? "" : ijkTimedText.getText()));
    }

    @Override
    public boolean onNativeInvoke(int what, Bundle args) {
        return true;
    }

    // ==================== Track Info ====================

    /**
     * 获取音轨和字幕轨道信息。
     * 优先使用 nextlib-mediainfo（FFmpeg）获取详细轨道名称，
     * 如果获取失败则回退到 IJK 自带的 getInfoInline()。
     */
    @Override
    public TrackInfo getTrackInfo() {
        if (mMediaPlayer == null) return null;
        IjkTrackInfo[] trackInfo = mMediaPlayer.getTrackInfo();
        if (trackInfo == null) return null;
        TrackInfo data = new TrackInfo();
        int subtitleSelected = mMediaPlayer.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
        boolean subtitlesDisabled = mSubtitleDisabled;
        int audioSelected = mMediaPlayer.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO);

        // 通过 nextlib-mediainfo 获取详细轨道信息
        MediaInfoHelper.TrackNames trackNames = mSourcePath == null ? null
                : MediaInfoHelper.getCachedTrackNames(mSourcePath);
        if (trackNames == null && mTrackPreloadEnabled && !TextUtils.isEmpty(mSourcePath)) {
            MediaInfoHelper.preloadTrackNames(mAppContext, mSourcePath, this);
        }

        int audioIndex = 0;      // 音频流在 FFmpeg 中的索引
        int subtitleIndex = 0;   // 字幕流在 FFmpeg 中的索引
        int index = 0;
        for (IjkTrackInfo info : trackInfo) {
            if (info.getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                TrackInfoBean t = new TrackInfoBean();
                t.trackId = index;
                t.selected = index == audioSelected;
                // 优先使用 FFmpeg 获取的详细名称
                if (trackNames != null) {
                    t.name = trackNames.getAudioName(audioIndex);
                }
                // 回退到 IJK 自带的名称
                if (t.name == null || t.name.isEmpty()) {
                    t.name = info.getInfoInline();
                }
                data.addAudio(t);
                audioIndex++;
            }
            if (info.getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) {
                TrackInfoBean t = new TrackInfoBean();
                t.trackId = index;
                t.selected = !subtitlesDisabled && index == subtitleSelected;
                // 优先使用 FFmpeg 获取的详细名称
                if (trackNames != null) {
                    t.name = trackNames.getSubtitleName(subtitleIndex);
                }
                // 回退到 IJK 自带的名称
                if (t.name == null || t.name.isEmpty()) {
                    t.name = info.getInfoInline();
                }
                data.addSubtitle(t);
                subtitleIndex++;
            }
            index++;
        }
        if (!data.getSubtitle().isEmpty()) {
            // 禁用字幕
            TrackInfoBean disableBean = new TrackInfoBean();
            disableBean.name = "Disable";
            disableBean.trackId = -1;
            disableBean.trackGroupId = -1;
            disableBean.selected = subtitlesDisabled || subtitleSelected < 0;
            data.addSubtitle(0, disableBean);
        }
        return data;
    }

    /**
     * 切换音轨或字幕轨道
     *
     * @param trackBean 轨道信息对象
     * @return true 表示切换成功，false 表示失败
     */
    @Override
    public boolean setTrack(TrackInfoBean trackBean) {
        if (trackBean == null || mMediaPlayer == null) {
            return false;
        }
        try {
            mMediaPlayer.pause();
            // 保存当前进度，ijk 切换轨道 会有快进几秒
            long progress = getCurrentPosition();
            // 切换轨道
            if (trackBean.trackId == -1 && trackBean.trackGroupId == -1) {
                // 禁用字幕：获取当前选中的字幕轨道并取消选择
                int subtitleSelected = mMediaPlayer.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT);
                if (subtitleSelected >= 0) {
                    mMediaPlayer.deselectTrack(subtitleSelected);
                }
                mSubtitleDisabled = true;
                dispatchTimedText(new TimedText(""));
            } else {
                IjkTrackInfo[] tracks = mMediaPlayer.getTrackInfo();
                boolean subtitle = tracks != null && trackBean.trackId >= 0 && trackBean.trackId < tracks.length
                        && tracks[trackBean.trackId].getTrackType() == ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT;
                mMediaPlayer.selectTrack(trackBean.trackId);
                if (subtitle) mSubtitleDisabled = false;
            }
            new Handler().postDelayed(() -> {
                seekTo(progress);
                start();
            }, 800);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
