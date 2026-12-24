package top.jessi.videoplayer.player;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import top.jessi.videoplayer.render.RenderViewFactory;

/**
 * 抽象的播放器，继承此接口扩展自己的播放器
 */
public abstract class AbstractPlayer {

    protected String TAG = "JPlayer";

    /**
     * 视频/音频开始渲染
     */
    public static final int MEDIA_INFO_RENDERING_START = 3;

    /**
     * 缓冲开始
     */
    public static final int MEDIA_INFO_BUFFERING_START = 701;

    /**
     * 缓冲结束
     */
    public static final int MEDIA_INFO_BUFFERING_END = 702;

    /**
     * 视频旋转信息
     */
    public static final int MEDIA_INFO_VIDEO_ROTATION_CHANGED = 10001;

    /**
     * 视频时长变化（HLS VOD 流在解析过程中时长可能从 0 变为正确值）
     * extra 字段携带当前时长（毫秒）
     */
    public static final int MEDIA_INFO_DURATION_CHANGED = 10002;

    /**
     * 播放器事件回调
     */
    protected PlayerEventListener mPlayerEventListener;

    // ==================== prepareAsync 超时检测 ====================
    // 注意：此超时机制为可选功能，子类通过 {@link #isPrepareTimeoutEnabled()} 决定是否启用。
    // 对于已有完善错误处理机制的内核（如 ExoPlayer 的 FFmpeg 回退），可选择不启用。

    /**
     * 用于 prepareAsync 超时检测的 Handler（主线程）
     */
    protected final Handler mHandler = new Handler(Looper.getMainLooper());

    /**
     * 超时检测的 Runnable 引用，用于取消
     */
    private Runnable mPrepareTimeoutRunnable;

    /**
     * 超时时间（毫秒），默认 15 秒。
     */
    private long mPrepareTimeoutMs = 15000L;

    /**
     * 错误最大重试次数，默认 2 次。
     */
    private int mMaxRetryCount = 2;

    /**
     * 子类决定是否启用 prepareAsync 超时检测。
     * 默认启用。对于已有完善错误处理机制的内核（如 ExoPlayer），可重写此方法返回 false。
     *
     * @return true 表示启用超时检测，false 表示不启用
     */
    protected boolean isPrepareTimeoutEnabled() {
        return true;
    }

    /**
     * 子类可自定义超时时间（毫秒），默认 15 秒。
     *
     * @return 超时时间（毫秒）
     */
    protected long getPrepareTimeoutMs() {
        return mPrepareTimeoutMs;
    }

    /**
     * 外部设置 prepareAsync 超时时间（毫秒）。
     * 注意：必须在 {@link #prepareAsync()} 之前调用才能生效。
     *
     * @param timeoutMs 超时时间（毫秒），<= 0 则不修改当前值
     */
    public void setPrepareTimeoutMs(long timeoutMs) {
        if (timeoutMs <= 0) return;
        mPrepareTimeoutMs = timeoutMs;
    }

    /**
     * 获取错误最大重试次数，默认 3 次。
     *
     * @return 最大重试次数
     */
    public int getMaxRetryCount() {
        return mMaxRetryCount;
    }

    /**
     * 外部设置错误最大重试次数。
     * 注意：应在播放前调用才能生效。
     *
     * @param maxRetryCount 最大重试次数，<= 0 则不修改当前值
     */
    public void setMaxRetryCount(int maxRetryCount) {
        if (maxRetryCount <= 0) return;
        mMaxRetryCount = maxRetryCount;
    }

    /**
     * 启动 prepareAsync 超时检测。
     * 应在子类的 prepareAsync() 方法中调用此方法。
     * 如果 {@link #isPrepareTimeoutEnabled()} 返回 false，则不会启动。
     */
    protected final void startPrepareTimeout() {
        if (!isPrepareTimeoutEnabled()) return;
        cancelPrepareTimeout();
        mPrepareTimeoutRunnable = this::onPrepareTimeout;
        mHandler.postDelayed(mPrepareTimeoutRunnable, mPrepareTimeoutMs);
    }

    /**
     * 取消 prepareAsync 超时检测。
     * 应在子类的 onPrepared / onError / reset / release 中调用此方法。
     */
    protected final void cancelPrepareTimeout() {
        if (mPrepareTimeoutRunnable != null) {
            mHandler.removeCallbacks(mPrepareTimeoutRunnable);
            mPrepareTimeoutRunnable = null;
        }
    }

    /**
     * 统一错误通知方法：打印日志并回调 onError。
     * 子类应优先调用此方法，避免重复编写 Log.w 和 null 检查。
     *
     * @param e 异常对象
     */
    protected void notifyError(Exception e) {
        Log.w(TAG, "Player error: " + e.getMessage(), e);
        if (mPlayerEventListener != null) {
            mPlayerEventListener.onError(e);
        }
    }

    /**
     * prepareAsync 超时回调。
     * 子类可重写此方法自定义超时后的行为（如重置播放器、释放资源等）。
     * 默认行为是回调 onError()。
     */
    protected void onPrepareTimeout() {
        notifyError(new Exception("prepareAsync timeout after " + mPrepareTimeoutMs + "ms"));
    }

    /**
     * 外部字幕 Uri 列表，各播放器在适当时机（如 Vout 事件、onPrepared 等）将字幕注入到内核
     */
    protected final List<Uri> mSubtitleUris = new ArrayList<>();

    // ==================== 外部字幕管理 ====================

    /**
     * 添加一个外部字幕（Uri 形式）
     * <p>
     * 支持本地文件 Uri（如 file:///sdcard/sub.srt）和网络 Uri（如 http://example.com/sub.srt）
     * 各播放器需在播放准备阶段（如 Vout 回调、onPrepared 等时机）将字幕注入内核
     *
     * @param uri 字幕文件的 Uri
     */
    public void addSubtitle(Uri uri) {
        if (uri == null) return;
        synchronized (mSubtitleUris) {
            if (!mSubtitleUris.contains(uri)) {
                mSubtitleUris.add(uri);
            }
        }
    }

    /**
     * 添加一个外部字幕（File 形式）
     *
     * @param file 字幕文件
     * @return this 链式调用
     */
    public void addSubtitle(File file) {
        if (file == null || !file.exists()) return;
        addSubtitle(Uri.fromFile(file));
    }

    /**
     * 批量添加外部字幕（Uri 列表）
     *
     * @param uris 字幕 Uri 列表
     * @return this 链式调用
     */
    public void addSubtitles(List<Uri> uris) {
        if (uris == null) return;
        for (Uri uri : uris) {
            addSubtitle(uri);
        }
    }

    /**
     * 批量添加外部字幕（File 列表）
     *
     * @param files 字幕文件列表
     * @return this 链式调用
     */
    public void addSubtitlesByFile(List<File> files) {
        if (files == null) return;
        for (File file : files) {
            addSubtitle(file);
        }
    }

    protected RenderViewFactory mRenderViewFactory = null;

    // 抽象一个渲染器工厂方法，供外部调用获取渲染器工厂实例，如VLC播放器需要提供自己的渲染器工厂来创建SurfaceView或TextureView
    public RenderViewFactory getRenderViewFactory(boolean isTextureView) {
        return mRenderViewFactory;
    }

    /**
     * 初始化播放器实例
     */
    public abstract void initPlayer();

    /**
     * 设置播放地址
     *
     * @param path    播放地址
     * @param headers 播放地址请求头
     */
    public abstract void setDataSource(String path, Map<String, String> headers);

    public abstract void setDataSource(String path);

    /**
     * 用于播放raw和asset里面的视频文件
     */
    public abstract void setDataSource(AssetFileDescriptor fd);

    /**
     * 播放
     */
    public abstract void start();

    /**
     * 暂停
     */
    public abstract void pause();

    /**
     * 播放器暂时停止输出但仍有自动恢复任务时，允许上层记录暂停意图。
     */
    public boolean canPauseDuringRecovery() {
        return false;
    }

    /**
     * 停止
     */
    public abstract void stop();

    /**
     * 准备开始播放（异步）
     */
    public abstract void prepareAsync();

    /**
     * 告知内核本次准备希望恢复的位置。默认仍由上层在准备完成后定位。
     */
    public void setInitialPositionForPrepare(long positionMs) {
    }

    /**
     * 返回本次准备是否已由内核处理初始位置。
     */
    public boolean isInitialPositionHandled() {
        return false;
    }

    /**
     * 重置播放器
     */
    public abstract void reset();

    /**
     * 是否正在播放
     */
    public abstract boolean isPlaying();

    /**
     * 调整进度
     */
    public abstract void seekTo(long time);

    /**
     * 释放播放器
     */
    public abstract void release();

    /**
     * 获取当前播放的位置
     */
    public abstract long getCurrentPosition();

    /**
     * 获取视频总时长
     */
    public abstract long getDuration();

    /**
     * 获取缓冲百分比
     */
    public abstract int getBufferedPercentage();

    /**
     * 设置渲染视频的View,主要用于TextureView
     */
    public abstract void setSurface(Surface surface);

    /**
     * 设置渲染视频的View,主要用于SurfaceView
     */
    public abstract void setDisplay(SurfaceHolder holder);

    /**
     * 设置音量
     */
    public abstract void setVolume(float v1, float v2);

    /**
     * 设置是否循环播放
     */
    public abstract void setLooping(boolean isLooping);

    /**
     * 设置其他播放配置
     */
    public abstract void setOptions();

    /**
     * 设置播放速度
     */
    public abstract void setSpeed(float speed);

    /**
     * 获取播放速度
     */
    public abstract float getSpeed();

    /**
     * 获取当前缓冲的网速
     */
    public abstract long getTcpSpeed();

    /**
     * 获取音轨和字幕轨道信息
     *
     * @return 包含音轨和字幕轨道信息的 TrackInfo 对象
     */
    public abstract TrackInfo getTrackInfo();

    /**
     * 切换音轨或字幕轨道
     *
     * @param trackBean 轨道信息对象，为 null 时禁用字幕（各播放器自行处理）
     * @return true 表示切换成功，false 表示失败
     */
    public abstract boolean setTrack(TrackInfoBean trackBean);

    /**
     * 绑定VideoView
     */
    public void setPlayerEventListener(PlayerEventListener playerEventListener) {
        this.mPlayerEventListener = playerEventListener;
    }

    /**
     * 字幕回调监听 -- 只回调字幕的文本数据 方便字幕的使用与显示
     */
    protected TimedTextListener mTimedTextListener;
    private TimedTextListener mInternalTimedTextListener;

    /** 创建播放器容器使用的字幕层；不支持时返回 null。 */
    public SubtitleLayer createSubtitleLayer(Context context) {
        return null;
    }

    void setInternalTimedTextListener(TimedTextListener listener) {
        mInternalTimedTextListener = listener;
    }

    protected boolean hasTimedTextListeners() {
        return mTimedTextListener != null || mInternalTimedTextListener != null;
    }

    protected void dispatchTimedText(TimedText text) {
        if (mInternalTimedTextListener != null) mInternalTimedTextListener.onTimedText(text);
        if (mTimedTextListener != null) mTimedTextListener.onTimedText(text);
    }

    /**
     * 添加字幕变化监听
     */
    public void setTimedTextListener(TimedTextListener timedTextListener) {
        this.mTimedTextListener = timedTextListener;
    }

    /**
     * 字幕文本回调，回调线程与播放器回调线程一致（通常为主线程）
     */
    public interface TimedTextListener {
        /**
         * @param timedText 当前字幕  text-文本，为空字符串时表示字幕消失
         */
        void onTimedText(TimedText timedText);
    }

    public interface PlayerEventListener {

        void onError(Exception e);

        void onCompletion();

        void onInfo(int what, int extra);

        void onPrepared();

        void onVideoSizeChanged(int width, int height);

    }

}
