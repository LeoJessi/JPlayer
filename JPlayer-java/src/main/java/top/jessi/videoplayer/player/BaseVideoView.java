package top.jessi.videoplayer.player;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import top.jessi.videoplayer.R;
import top.jessi.videoplayer.controller.BaseVideoController;
import top.jessi.videoplayer.controller.MediaPlayerControl;
import top.jessi.videoplayer.player.PlayState;
import top.jessi.videoplayer.render.IRenderView;
import top.jessi.videoplayer.render.RenderViewFactory;
import top.jessi.videoplayer.render.TextureRenderViewFactory;
import top.jessi.videoplayer.player.PlayState;
import top.jessi.videoplayer.util.L;
import top.jessi.videoplayer.util.PlayerUtils;

/**
 * 带泛型的播放器，可继承 AbstractPlayer 扩展自己的播放器
 * Created by Doikki on 2017/4/7.
 */
public class BaseVideoView<P extends AbstractPlayer> extends FrameLayout
        implements MediaPlayerControl, AbstractPlayer.PlayerEventListener {

    protected P mMediaPlayer;//播放器
    protected PlayerFactory<P> mPlayerFactory;//工厂类，用于实例化播放核心
    @Nullable
    protected BaseVideoController mVideoController;//控制器

    /**
     * 真正承载播放器视图的容器
     */
    protected FrameLayout mPlayerContainer;
    @Nullable private SubtitleLayer mSubtitleLayer;
    @Nullable private String mSubtitlePath;
    @Nullable private File mSubtitleCacheDirectory;
    @Nullable private SubtitleLayer.OnErrorListener mSubtitleErrorListener;
    private boolean mSubtitleEnabled = true;
    private int mSubtitleDelay;
    private float mSubtitleTextSizePx;
    private float mSubtitleOutlineWidthPx;
    private int mSubtitleOutlineColor = Color.BLACK;
    private int mSubtitleBackgroundColor = Color.TRANSPARENT;
    private int mSubtitleBackgroundResource;
    private int mSubtitleLeftMarginPx;
    private int mSubtitleTopMarginPx;
    private int mSubtitleRightMarginPx;
    private int mSubtitleBottomMarginPx;

    protected IRenderView mRenderView;
    protected RenderViewFactory mRenderViewFactory;

    public static final int SCREEN_SCALE_DEFAULT = 0;
    public static final int SCREEN_SCALE_16_9 = 1;
    public static final int SCREEN_SCALE_4_3 = 2;
    public static final int SCREEN_SCALE_MATCH_PARENT = 3;
    public static final int SCREEN_SCALE_ORIGINAL = 4;
    public static final int SCREEN_SCALE_CENTER_CROP = 5;
    protected int mCurrentScreenScaleType;

    protected int[] mVideoSize = {0, 0};

    protected boolean mIsMute;//是否静音

    //--------- data sources ---------//
    protected String mUrl;//当前播放视频的地址
    protected String mProgressKey = null;
    protected Map<String, String> mHeaders;//当前视频地址的请求头
    protected AssetFileDescriptor mAssetFileDescriptor;//assets文件

    protected long mCurrentPosition;//当前正在播放视频的位置

    //播放器的各种状态
    public static final int STATE_ERROR = -1;
    public static final int STATE_IDLE = 0;
    public static final int STATE_PREPARING = 1;
    public static final int STATE_PREPARED = 2;
    public static final int STATE_PLAYING = 3;
    public static final int STATE_PAUSED = 4;
    public static final int STATE_PLAYBACK_COMPLETED = 5;
    public static final int STATE_BUFFERING = 6;
    public static final int STATE_BUFFERED = 7;
    public static final int STATE_START_ABORT = 8;//开始播放中止
    protected int mCurrentPlayState = STATE_IDLE;//当前播放器的状态

    public static final int PLAYER_NORMAL = 10;        // 普通播放器
    public static final int PLAYER_FULL_SCREEN = 11;   // 全屏播放器
    public static final int PLAYER_TINY_SCREEN = 12;   // 小屏播放器
    protected int mCurrentPlayerState = PLAYER_NORMAL;

    protected boolean mIsFullScreen;//是否处于全屏状态

    protected boolean mIsTinyScreen;//是否处于小屏状态
    protected int[] mTinyScreenSize = {0, 0};

    /**
     * 监听系统中音频焦点改变，见{@link #setEnableAudioFocus(boolean)}
     */
    protected boolean mEnableAudioFocus;
    @Nullable
    protected AudioFocusHelper mAudioFocusHelper;

    /**
     * 超时时间配置，在 initPlayer 之前应用到 mMediaPlayer
     */
    private long mPrepareTimeoutMs;

    /**
     * 最大重试次数配置，在 initPlayer 之前应用到 mMediaPlayer
     */
    private int mMaxRetryCount;

    /**
     * OnStateChangeListener集合，保存了所有开发者设置的监听器
     */
    protected List<OnStateChangeListener> mOnStateChangeListeners;
    private final CopyOnWriteArrayList<PlaybackStateObserver> mPlaybackStateObservers = new CopyOnWriteArrayList<>();

    /**
     * 进度管理器，设置之后播放器会记录播放进度，以便下次播放恢复进度
     */
    @Nullable
    protected ProgressManager mProgressManager;

    /**
     * 循环播放
     */
    protected boolean mIsLooping;

    /**
     * {@link #mPlayerContainer}背景色，默认黑色
     */
    private int mPlayerBackgroundColor;

    public BaseVideoView(@NonNull Context context) {
        this(context, null);
    }

    public BaseVideoView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public BaseVideoView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        mSubtitleTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18,
                getResources().getDisplayMetrics());
        mSubtitleBottomMarginPx = Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 32,
                getResources().getDisplayMetrics()));

        //读取全局配置
        JPlayerConfig config = JPlayer.getConfig();
        mEnableAudioFocus = config.mEnableAudioFocus;
        mProgressManager = config.mProgressManager;
        mPlayerFactory = config.mPlayerFactory;
        mCurrentScreenScaleType = config.mScreenScaleType;
        mRenderViewFactory = config.mRenderViewFactory;

        //读取xml中的配置，并综合全局配置
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.BaseVideoView);
        mEnableAudioFocus = a.getBoolean(R.styleable.BaseVideoView_enableAudioFocus, mEnableAudioFocus);
        mIsLooping = a.getBoolean(R.styleable.BaseVideoView_looping, false);
        mCurrentScreenScaleType = a.getInt(R.styleable.BaseVideoView_screenScaleType, mCurrentScreenScaleType);
        mPlayerBackgroundColor = a.getColor(R.styleable.BaseVideoView_playerBackgroundColor, Color.BLACK);
        a.recycle();

        initView();
    }

    /**
     * 初始化播放器视图
     */
    protected void initView() {
        mPlayerContainer = new FrameLayout(getContext());
        mPlayerContainer.setBackgroundColor(mPlayerBackgroundColor);
        LayoutParams params = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        this.addView(mPlayerContainer, params);
    }

    /**
     * 设置{@link #mPlayerContainer}的背景色
     */
    public void setPlayerBackgroundColor(int color) {
        mPlayerContainer.setBackgroundColor(color);
    }

    /**
     * 开始播放，注意：调用此方法后必须调用{@link #release()}释放播放器，否则会导致内存泄漏
     */
    @Override
    public void start() {
        if (mMediaPlayer == null) {
            startPlay();
        } else {
            startInPlaybackState();
        }
        // if (isInIdleState() || isInStartAbortState()) {
        //     startPlay();
        // } else if (isInPlaybackState()) {
        //     startInPlaybackState();
        // }
    }

    /**
     * 第一次播放
     *
     * @return 是否成功开始播放
     */
    protected boolean startPlay() {
        //如果要显示移动网络提示则不继续播放
        if (showNetWarning()) {
            //中止播放
            setPlayState(STATE_START_ABORT);
            return false;
        }
        //监听音频焦点改变
        if (mEnableAudioFocus) {
            mAudioFocusHelper = new AudioFocusHelper(this);
        }
        //读取播放进度
        if (mProgressManager != null) {
            mCurrentPosition = mProgressManager.getSavedProgress(mProgressKey == null ? mUrl : mProgressKey);
        }
        initPlayer();
        addDisplay();
        startPrepare(false);
        return true;
    }

    /**
     * 是否显示移动网络提示，可在Controller中配置
     */
    protected boolean showNetWarning() {
        //播放本地数据源时不检测网络
        if (isLocalDataSource()) return false;
        return mVideoController != null && mVideoController.showNetWarning();
    }

    /**
     * 判断是否为本地数据源，包括 本地文件、Asset、raw
     */
    protected boolean isLocalDataSource() {
        if (mAssetFileDescriptor != null) {
            return true;
        } else if (!TextUtils.isEmpty(mUrl)) {
            Uri uri = Uri.parse(mUrl);
            return ContentResolver.SCHEME_ANDROID_RESOURCE.equals(uri.getScheme())
                    || ContentResolver.SCHEME_FILE.equals(uri.getScheme())
                    || "rawresource".equals(uri.getScheme());
        }
        return false;
    }

    /**
     * 初始化播放器
     */
    protected void initPlayer() {
        mMediaPlayer = mPlayerFactory.createPlayer(getContext());
        mMediaPlayer.setPlayerEventListener(this);
        setInitOptions();
        mMediaPlayer.initPlayer();
        setOptions();
        initSubtitleLayer();
    }

    private void initSubtitleLayer() {
        mSubtitleLayer = mMediaPlayer.createSubtitleLayer(getContext());
        if (mSubtitleLayer == null) return;
        mSubtitleLayer.setPlayer(mMediaPlayer);
        mSubtitleLayer.setEnabled(mSubtitleEnabled);
        mSubtitleLayer.setSubtitleDelay(mSubtitleDelay);
        mSubtitleLayer.setTextSize(mSubtitleTextSizePx);
        mSubtitleLayer.setOutline(mSubtitleOutlineWidthPx, mSubtitleOutlineColor);
        if (mSubtitleBackgroundResource != 0) {
            mSubtitleLayer.setBackgroundResource(mSubtitleBackgroundResource);
        } else {
            mSubtitleLayer.setBackgroundColor(mSubtitleBackgroundColor);
        }
        mSubtitleLayer.setCacheDirectory(mSubtitleCacheDirectory);
        mSubtitleLayer.setOnErrorListener(exception -> {
            if (mSubtitleErrorListener != null) mSubtitleErrorListener.onSubtitleError(exception);
        });
        View view = mSubtitleLayer.getView();
        LayoutParams params = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        applySubtitleMargins(params);
        int index = mVideoController == null ? mPlayerContainer.getChildCount()
                : mPlayerContainer.indexOfChild(mVideoController);
        mPlayerContainer.addView(view, index < 0 ? mPlayerContainer.getChildCount() : index, params);
        mMediaPlayer.setInternalTimedTextListener(mSubtitleLayer::onTimedText);
        if (!TextUtils.isEmpty(mSubtitlePath)) mSubtitleLayer.setSubtitlePath(mSubtitlePath);
    }

    /** 启用或隐藏 IJK / Exo 的字幕显示层。 */
    public void setSubtitleEnabled(boolean enabled) {
        mSubtitleEnabled = enabled;
        if (mSubtitleLayer != null) mSubtitleLayer.setEnabled(enabled);
    }

    /** 设置外挂字幕路径；传 null 或空字符串切换回内嵌字幕。 */
    public void setSubtitlePath(@Nullable String path) {
        mSubtitlePath = path;
        if (mSubtitleLayer != null) mSubtitleLayer.setSubtitlePath(path);
    }

    /** 字幕加载失败时在主线程回调；仅适用于支持外挂字幕的字幕层。 */
    public void setOnSubtitleErrorListener(@Nullable SubtitleLayer.OnErrorListener listener) {
        mSubtitleErrorListener = listener;
    }

    /** 设置外挂字幕相对原始时间的绝对延时（毫秒）。 */
    public void setSubtitleDelay(int milliseconds) {
        mSubtitleDelay = milliseconds;
        if (mSubtitleLayer != null) mSubtitleLayer.setSubtitleDelay(milliseconds);
    }

    /** 设置字幕文字大小，单位 px。 */
    public void setSubtitleTextSize(float px) {
        mSubtitleTextSizePx = px;
        if (mSubtitleLayer != null) mSubtitleLayer.setTextSize(px);
    }

    /** 设置字幕描边；宽度单位为 px，0 表示关闭。 */
    public void setSubtitleOutline(float widthPx, int color) {
        if (Float.isNaN(widthPx) || Float.isInfinite(widthPx) || widthPx < 0) {
            throw new IllegalArgumentException("Subtitle outline width must be finite and non-negative");
        }
        mSubtitleOutlineWidthPx = widthPx;
        mSubtitleOutlineColor = color;
        if (mSubtitleLayer != null) mSubtitleLayer.setOutline(widthPx, color);
    }

    /** 设置字幕区域背景颜色，支持透明度；默认透明。 */
    public void setSubtitleBackgroundColor(int color) {
        mSubtitleBackgroundResource = 0;
        mSubtitleBackgroundColor = color;
        if (mSubtitleLayer != null) mSubtitleLayer.setBackgroundColor(color);
    }

    /** 设置字幕区域背景资源；传入 0 清除背景。 */
    public void setSubtitleBackgroundResource(int resourceId) {
        mSubtitleBackgroundResource = resourceId;
        if (resourceId == 0) mSubtitleBackgroundColor = Color.TRANSPARENT;
        if (mSubtitleLayer != null) mSubtitleLayer.setBackgroundResource(resourceId);
    }

    /** 设置字幕层相对播放器容器的四边边距，单位 px。 */
    public void setSubtitleMargins(int leftPx, int topPx, int rightPx, int bottomPx) {
        mSubtitleLeftMarginPx = Math.max(0, leftPx);
        mSubtitleTopMarginPx = Math.max(0, topPx);
        mSubtitleRightMarginPx = Math.max(0, rightPx);
        mSubtitleBottomMarginPx = Math.max(0, bottomPx);
        updateSubtitleMargins();
    }

    private void updateSubtitleMargins() {
        if (mSubtitleLayer != null) {
            View view = mSubtitleLayer.getView();
            LayoutParams params = (LayoutParams) view.getLayoutParams();
            applySubtitleMargins(params);
            view.setLayoutParams(params);
        }
    }

    private void applySubtitleMargins(LayoutParams params) {
        params.setMargins(mSubtitleLeftMarginPx, mSubtitleTopMarginPx,
                mSubtitleRightMarginPx, mSubtitleBottomMarginPx);
    }

    /** 设置远程外挂字幕缓存目录；null 表示不缓存。 */
    public void setSubtitleCacheDirectory(@Nullable File directory) {
        mSubtitleCacheDirectory = directory;
        if (mSubtitleLayer != null) mSubtitleLayer.setCacheDirectory(directory);
    }

    /**
     * 初始化之前的配置项
     */
    protected void setInitOptions() {
        // 如果用户在 start() 之前设置了超时和重试次数，在 initPlayer 之前应用
        if (mPrepareTimeoutMs > 0) {
            mMediaPlayer.setPrepareTimeoutMs(mPrepareTimeoutMs);
        }
        if (mMaxRetryCount > 0) {
            mMediaPlayer.setMaxRetryCount(mMaxRetryCount);
        }
    }

    /**
     * 初始化之后的配置项
     */
    protected void setOptions() {
        mMediaPlayer.setLooping(mIsLooping);
        float volume = mIsMute ? 0.0f : 1.0f;
        mMediaPlayer.setVolume(volume, volume);
    }

    /**
     * 初始化视频渲染View
     */
    protected void addDisplay() {
        if (mRenderView != null) {
            mPlayerContainer.removeView(mRenderView.getView());
            mRenderView.release();
        }
        // 因为VLC特殊的原因，他的TextureView或者SurfaceView是在其内部实现的，所以增加这样的判断，来获取正确的RenderViewFactory
        RenderViewFactory tempRenderViewFactory;
        if (mRenderViewFactory instanceof TextureRenderViewFactory) {
            tempRenderViewFactory = mMediaPlayer.getRenderViewFactory(true);
        } else {
            tempRenderViewFactory = mMediaPlayer.getRenderViewFactory(false);
        }
        if (tempRenderViewFactory != null) mRenderViewFactory = tempRenderViewFactory;
        mRenderView = mRenderViewFactory.createRenderView(getContext());
        mRenderView.attachToPlayer(mMediaPlayer);
        LayoutParams params = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        mPlayerContainer.addView(mRenderView.getView(), 0, params);
    }

    /**
     * 开始准备播放（直接播放）
     */
    protected void startPrepare(boolean reset) {
        if (reset) {
            mMediaPlayer.reset();
            //重新设置option，media player reset之后，option会失效
            setOptions();
        }
        if (prepareDataSource()) {
            mMediaPlayer.setInitialPositionForPrepare(mCurrentPosition);
            mMediaPlayer.prepareAsync();
            setPlayState(STATE_PREPARING);
            setPlayerState(isFullScreen() ? PLAYER_FULL_SCREEN : isTinyScreen() ? PLAYER_TINY_SCREEN : PLAYER_NORMAL);
        }
    }

    /**
     * 设置播放数据
     *
     * @return 播放数据是否设置成功
     */
    protected boolean prepareDataSource() {
        if (mAssetFileDescriptor != null) {
            mMediaPlayer.setDataSource(mAssetFileDescriptor);
            return true;
        } else if (!TextUtils.isEmpty(mUrl)) {
            mMediaPlayer.setDataSource(mUrl, mHeaders);
            return true;
        }
        return false;
    }

    /**
     * 播放状态下开始播放
     * <p>
     * 当检测到 URL 变化时调用，暂停当前播放，设置新数据源并异步准备。
     * 保留 MediaPlayer、RenderView 和 Surface 实例，仅替换数据源。
     * 不需要 detachViews，因为 Surface 在切换过程中始终有效。
     */
    protected void startInPlaybackState() {
        saveProgress();
        if (mSubtitleLayer != null) mSubtitleLayer.clear();
        mMediaPlayer.reset();
        //重新设置option，media player reset之后，option会失效
        setOptions();
        mCurrentPosition = 0;
        if (prepareDataSource()) {
            if (mProgressManager != null) {
                mCurrentPosition = mProgressManager.getSavedProgress(mProgressKey == null ? mUrl : mProgressKey);
            }
            mMediaPlayer.setInitialPositionForPrepare(mCurrentPosition);
            mMediaPlayer.prepareAsync();
            setPlayState(STATE_PREPARING);
            setPlayerState(isFullScreen() ? PLAYER_FULL_SCREEN : isTinyScreen() ? PLAYER_TINY_SCREEN : PLAYER_NORMAL);
        }
    }

    /**
     * 暂停播放
     */
    @Override
    public void pause() {
        if (isInPlaybackState()
                && (mMediaPlayer.isPlaying() || mMediaPlayer.canPauseDuringRecovery())) {
            mMediaPlayer.pause();
            setPlayState(STATE_PAUSED);
            if (mAudioFocusHelper != null && !isMute()) {
                mAudioFocusHelper.abandonFocus();
            }
            mPlayerContainer.setKeepScreenOn(false);
        }
    }

    /**
     * 停止播放
     * <p>
     * 与 pause() 不同，stop() 会调用底层播放器的 stop()，
     * 对于 VLC 播放器，这会 detachViews 解除视频输出与 Surface 的绑定，
     * 避免页面切换时 native 层继续向已销毁的 Surface 渲染帧导致闪烁。
     * <p>
     * 调用 stop() 后可通过 start() + prepareAsync() 重新播放，
     * 或直接调用 release() 释放资源。
     */
    public void stop() {
        if (isInPlaybackState()) {
            mMediaPlayer.stop();
            setPlayState(STATE_PAUSED);
            if (mAudioFocusHelper != null && !isMute()) {
                mAudioFocusHelper.abandonFocus();
            }
            mPlayerContainer.setKeepScreenOn(false);
        }
    }

    /**
     * 继续播放
     */
    public void resume() {
        if (isInPlaybackState() && !mMediaPlayer.isPlaying()
                && !mMediaPlayer.canPauseDuringRecovery()) {
            mMediaPlayer.start();
            setPlayState(STATE_PLAYING);
            if (mAudioFocusHelper != null && !isMute()) {
                mAudioFocusHelper.requestFocus();
            }
            mPlayerContainer.setKeepScreenOn(true);
        }
    }

    /**
     * 释放播放器
     */
    public void release() {
        // 无条件释放，避免状态判断导致泄漏或退出后音频继续
        if (mSubtitleLayer != null) {
            if (mMediaPlayer != null) mMediaPlayer.setInternalTimedTextListener(null);
            mSubtitleLayer.release();
            mPlayerContainer.removeView(mSubtitleLayer.getView());
            mSubtitleLayer = null;
        }
        //释放播放器
        if (mMediaPlayer != null) {
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
        //释放renderView
        if (mRenderView != null) {
            mPlayerContainer.removeView(mRenderView.getView());
            mRenderView.release();
            mRenderView = null;
        }
        //释放Assets资源
        if (mAssetFileDescriptor != null) {
            try {
                mAssetFileDescriptor.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
            mAssetFileDescriptor = null;
        }
        //关闭AudioFocus监听
        if (mAudioFocusHelper != null) {
            mAudioFocusHelper.abandonFocus();
            mAudioFocusHelper = null;
        }
        //关闭屏幕常亮
        mPlayerContainer.setKeepScreenOn(false);
        //保存播放进度
        saveProgress();
        //重置播放进度
        mCurrentPosition = 0;
        //切换转态
        setPlayState(STATE_IDLE);
    }

    /**
     * 保存播放进度
     */
    protected void saveProgress() {
        if (mProgressManager != null && mCurrentPosition > 0) {
            L.d("saveProgress: " + mCurrentPosition);
            mProgressManager.saveProgress(mProgressKey == null ? mUrl : mProgressKey, mCurrentPosition);
        }
    }

    /**
     * 是否处于播放状态
     */
    public boolean isInPlaybackState() {
        return mMediaPlayer != null
                && mCurrentPlayState != STATE_ERROR
                && mCurrentPlayState != STATE_IDLE
                && mCurrentPlayState != STATE_PREPARING
                && mCurrentPlayState != STATE_START_ABORT
                && mCurrentPlayState != STATE_PLAYBACK_COMPLETED;
    }

    /**
     * 是否处于未播放状态
     */
    protected boolean isInIdleState() {
        return mCurrentPlayState == STATE_IDLE;
    }

    /**
     * 播放中止状态
     */
    private boolean isInStartAbortState() {
        return mCurrentPlayState == STATE_START_ABORT;
    }

    /**
     * 播放器实例
     */
    public AbstractPlayer getMediaPlayer() {
        return mMediaPlayer;
    }

    /**
     * 播放工厂实例
     */
    public PlayerFactory<P> getPlayerFactory() {
        return mPlayerFactory;
    }

    /**
     * 重新播放
     *
     * @param resetPosition 是否从头开始播放
     */
    @Override
    public void replay(boolean resetPosition) {
        if (resetPosition) {
            mCurrentPosition = 0;
        }
        addDisplay();
        startPrepare(true);
    }

    /**
     * 获取视频总时长
     */
    @Override
    public long getDuration() {
        if (isInPlaybackState()) {
            return mMediaPlayer.getDuration();
        }
        return 0;
    }

    /**
     * 获取当前播放的位置
     */
    @Override
    public long getCurrentPosition() {
        if (isInPlaybackState()) {
            mCurrentPosition = mMediaPlayer.getCurrentPosition();
            return mCurrentPosition;
        }
        return 0;
    }

    /**
     * 调整播放进度
     */
    @Override
    public void seekTo(long pos) {
        if (isInPlaybackState()) {
            mMediaPlayer.seekTo(pos);
        }
    }

    /**
     * 是否处于播放状态
     */
    @Override
    public boolean isPlaying() {
        return isInPlaybackState()
                && (mMediaPlayer.isPlaying() || mMediaPlayer.canPauseDuringRecovery());
    }

    /**
     * 获取当前缓冲百分比
     */
    @Override
    public int getBufferedPercentage() {
        return mMediaPlayer != null ? mMediaPlayer.getBufferedPercentage() : 0;
    }

    /**
     * 设置静音
     */
    @Override
    public void setMute(boolean isMute) {
        this.mIsMute = isMute;
        if (mMediaPlayer != null) {
            float volume = isMute ? 0.0f : 1.0f;
            mMediaPlayer.setVolume(volume, volume);
        }
    }

    /**
     * 是否处于静音状态
     */
    @Override
    public boolean isMute() {
        return mIsMute;
    }

    /**
     * 视频缓冲完毕，准备开始播放时回调
     */
    @Override
    public void onPrepared() {
        boolean initialPositionHandled = mMediaPlayer != null && mMediaPlayer.isInitialPositionHandled();
        setPlayState(STATE_PREPARED);
        if (!isMute() && mAudioFocusHelper != null) {
            mAudioFocusHelper.requestFocus();
        }
        if (!initialPositionHandled && mCurrentPosition > 0) {
            seekTo(mCurrentPosition);
        }
    }

    /**
     * 播放信息回调，播放中的缓冲开始与结束，开始渲染视频第一帧，视频旋转信息
     */
    @Override
    public void onInfo(int what, int extra) {
        switch (what) {
            case AbstractPlayer.MEDIA_INFO_BUFFERING_START:
                setPlayState(STATE_BUFFERING);
                break;
            case AbstractPlayer.MEDIA_INFO_BUFFERING_END:
                setPlayState(STATE_BUFFERED);
                break;
            case AbstractPlayer.MEDIA_INFO_RENDERING_START: // 视频/音频开始渲染
                setPlayState(STATE_PLAYING);
                mPlayerContainer.setKeepScreenOn(true);
                break;
            case AbstractPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED:
                if (mRenderView != null) mRenderView.setVideoRotation(extra);
                break;
        }
    }

    /**
     * 视频播放出错回调
     */
    @Override
    public void onError(Exception e) {
        mPlayerContainer.setKeepScreenOn(false);
        setPlayState(PlayState.error(e.getMessage(), e));
    }

    /**
     * 视频播放完成回调
     */
    @Override
    public void onCompletion() {
        mPlayerContainer.setKeepScreenOn(false);
        mCurrentPosition = 0;
        if (mProgressManager != null) {
            //播放完成，清除进度
            mProgressManager.saveProgress(mProgressKey == null ? mUrl : mProgressKey, 0);
        }
        setPlayState(STATE_PLAYBACK_COMPLETED);
    }

    /**
     * 获取当前播放器的状态
     */
    public int getCurrentPlayerState() {
        return mCurrentPlayerState;
    }

    /**
     * 获取当前的播放状态
     */
    public int getCurrentPlayState() {
        return mCurrentPlayState;
    }

    /**
     * 获取缓冲速度
     */
    @Override
    public long getTcpSpeed() {
        return mMediaPlayer != null ? mMediaPlayer.getTcpSpeed() : 0;
    }

    /**
     * 设置播放速度
     */
    @Override
    public void setSpeed(float speed) {
        if (isInPlaybackState()) {
            mMediaPlayer.setSpeed(speed);
        }
    }

    @Override
    public float getSpeed() {
        if (isInPlaybackState()) {
            return mMediaPlayer.getSpeed();
        }
        return 1f;
    }

    /**
     * 设置视频地址
     */
    public void setUrl(String url) {
        setUrl(url, null);
    }

    /**
     * 设置包含请求头信息的视频地址
     *
     * @param url     视频地址
     * @param headers 请求头
     */
    public void setUrl(String url, Map<String, String> headers) {
        mAssetFileDescriptor = null;
        mUrl = url;
        mHeaders = headers;
    }

    /**
     * 用于播放assets里面的视频文件
     */
    public void setAssetFileDescriptor(AssetFileDescriptor fd) {
        mUrl = null;
        this.mAssetFileDescriptor = fd;
    }

    public void setProgressKey(String key) {
        mProgressKey = key;
    }

    /**
     * 一开始播放就seek到预先设置好的位置
     */
    public void skipPositionWhenPlay(int position) {
        this.mCurrentPosition = position;
    }

    /**
     * 设置音量 0.0f-1.0f 之间
     *
     * @param v1 左声道音量
     * @param v2 右声道音量
     */
    public void setVolume(float v1, float v2) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setVolume(v1, v2);
        }
    }

    /**
     * 设置 prepareAsync 超时时间（毫秒），默认 15 秒。
     * 配置值会在 {@link #setInitOptions()} 中应用到播放器。
     *
     * @param timeoutMs 超时时间（毫秒），<= 0 则不修改
     */
    public void setPrepareTimeoutMs(long timeoutMs) {
        if (timeoutMs <= 0) return;
        mPrepareTimeoutMs = timeoutMs;
    }

    /**
     * 设置错误最大重试次数，默认 3 次。
     * 配置值会在 {@link #setInitOptions()} 中应用到播放器。
     *
     * @param maxRetryCount 最大重试次数，<= 0 则不修改
     */
    public void setMaxRetryCount(int maxRetryCount) {
        if (maxRetryCount <= 0) return;
        mMaxRetryCount = maxRetryCount;
    }

    /**
     * 设置进度管理器，用于保存播放进度
     */
    public void setProgressManager(@Nullable ProgressManager progressManager) {
        this.mProgressManager = progressManager;
    }

    /**
     * 循环播放， 默认不循环播放
     */
    public void setLooping(boolean looping) {
        mIsLooping = looping;
        if (mMediaPlayer != null) {
            mMediaPlayer.setLooping(looping);
        }
    }

    /**
     * 是否开启AudioFocus监听， 默认开启，用于监听其它地方是否获取音频焦点，如果有其它地方获取了
     * 音频焦点，此播放器将做出相应反应，具体实现见{@link AudioFocusHelper}
     */
    public void setEnableAudioFocus(boolean enableAudioFocus) {
        mEnableAudioFocus = enableAudioFocus;
    }

    /**
     * 自定义播放核心，继承{@link PlayerFactory}实现自己的播放核心
     */
    public void setPlayerFactory(PlayerFactory<P> playerFactory) {
        if (playerFactory == null) {
            throw new IllegalArgumentException("PlayerFactory can not be null!");
        }
        mPlayerFactory = playerFactory;
    }

    /**
     * 自定义RenderView，继承{@link RenderViewFactory}实现自己的RenderView
     */
    public void setRenderViewFactory(RenderViewFactory renderViewFactory) {
        if (renderViewFactory == null) {
            throw new IllegalArgumentException("RenderViewFactory can not be null!");
        }
        mRenderViewFactory = renderViewFactory;
    }

    /**
     * 进入全屏
     */
    @Override
    public void startFullScreen() {
        if (mIsFullScreen)
            return;

        ViewGroup decorView = getDecorView();
        if (decorView == null)
            return;

        mIsFullScreen = true;

        //隐藏NavigationBar和StatusBar
        hideSysBar(decorView);

        //从当前FrameLayout中移除播放器视图
        this.removeView(mPlayerContainer);
        //将播放器视图添加到DecorView中即实现了全屏
        decorView.addView(mPlayerContainer);

        setPlayerState(PLAYER_FULL_SCREEN);
    }

    private void hideSysBar(ViewGroup decorView) {
        int uiOptions = decorView.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            uiOptions |= View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            uiOptions |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        decorView.setSystemUiVisibility(uiOptions);
        getActivity().getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus && mIsFullScreen) {
            //重新获得焦点时保持全屏状态
            hideSysBar(getDecorView());
        }
    }

    /**
     * 退出全屏
     */
    @Override
    public void stopFullScreen() {
        if (!mIsFullScreen)
            return;

        ViewGroup decorView = getDecorView();
        if (decorView == null)
            return;

        mIsFullScreen = false;

        //显示NavigationBar和StatusBar
        showSysBar(decorView);

        //把播放器视图从DecorView中移除并添加到当前FrameLayout中即退出了全屏
        decorView.removeView(mPlayerContainer);
        this.addView(mPlayerContainer);

        setPlayerState(PLAYER_NORMAL);
    }

    private void showSysBar(ViewGroup decorView) {
        int uiOptions = decorView.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            uiOptions &= ~View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            uiOptions &= ~View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        decorView.setSystemUiVisibility(uiOptions);
        getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    /**
     * 获取DecorView
     */
    protected ViewGroup getDecorView() {
        Activity activity = getActivity();
        if (activity == null) return null;
        return (ViewGroup) activity.getWindow().getDecorView();
    }

    /**
     * 获取activity中的content view,其id为android.R.id.content
     */
    protected ViewGroup getContentView() {
        Activity activity = getActivity();
        if (activity == null) return null;
        return activity.findViewById(android.R.id.content);
    }

    /**
     * 获取Activity，优先通过Controller去获取Activity
     */
    protected Activity getActivity() {
        Activity activity;
        if (mVideoController != null) {
            activity = PlayerUtils.scanForActivity(mVideoController.getContext());
            if (activity == null) {
                activity = PlayerUtils.scanForActivity(getContext());
            }
        } else {
            activity = PlayerUtils.scanForActivity(getContext());
        }
        return activity;
    }

    /**
     * 判断是否处于全屏状态
     */
    @Override
    public boolean isFullScreen() {
        return mIsFullScreen;
    }

    /**
     * 开启小屏
     */
    public void startTinyScreen() {
        if (mIsTinyScreen) return;
        ViewGroup contentView = getContentView();
        if (contentView == null) return;
        this.removeView(mPlayerContainer);
        int width = mTinyScreenSize[0];
        if (width <= 0) {
            width = PlayerUtils.getScreenWidth(getContext(), false) / 2;
        }

        int height = mTinyScreenSize[1];
        if (height <= 0) {
            height = width * 9 / 16;
        }

        LayoutParams params = new LayoutParams(width, height);
        params.gravity = Gravity.BOTTOM | Gravity.END;
        contentView.addView(mPlayerContainer, params);
        mIsTinyScreen = true;
        setPlayerState(PLAYER_TINY_SCREEN);
    }

    /**
     * 退出小屏
     */
    public void stopTinyScreen() {
        if (!mIsTinyScreen) return;

        ViewGroup contentView = getContentView();
        if (contentView == null) return;
        contentView.removeView(mPlayerContainer);
        LayoutParams params = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        this.addView(mPlayerContainer, params);

        mIsTinyScreen = false;
        setPlayerState(PLAYER_NORMAL);
    }

    public boolean isTinyScreen() {
        return mIsTinyScreen;
    }

    @Override
    public void onVideoSizeChanged(int videoWidth, int videoHeight) {
        mVideoSize[0] = videoWidth;
        mVideoSize[1] = videoHeight;

        if (mRenderView != null) {
            mRenderView.setScaleType(mCurrentScreenScaleType);
            mRenderView.setVideoSize(videoWidth, videoHeight);
        }
    }

    /**
     * 设置控制器，传null表示移除控制器
     */
    public void setVideoController(@Nullable BaseVideoController mediaController) {
        mPlayerContainer.removeView(mVideoController);
        mVideoController = mediaController;
        if (mediaController != null) {
            mediaController.setMediaPlayer(this);
            LayoutParams params = new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            mPlayerContainer.addView(mVideoController, params);
        }
    }

    /**
     * 设置视频比例
     */
    @Override
    public void setScreenScaleType(int screenScaleType) {
        mCurrentScreenScaleType = screenScaleType;
        if (mRenderView != null) {
            mRenderView.setScaleType(screenScaleType);
        }
    }

    /**
     * 设置镜像旋转，暂不支持SurfaceView
     */
    @Override
    public void setMirrorRotation(boolean enable) {
        if (mRenderView != null) {
            mRenderView.getView().setScaleX(enable ? -1 : 1);
        }
    }

    /**
     * 截图，暂不支持SurfaceView
     */
    @Override
    public Bitmap doScreenShot() {
        if (mRenderView != null) {
            return mRenderView.doScreenShot();
        }
        return null;
    }

    /**
     * 获取视频宽高,其中width: mVideoSize[0], height: mVideoSize[1]
     */
    @Override
    public int[] getVideoSize() {
        return mVideoSize;
    }

    /**
     * 旋转视频画面
     *
     * @param rotation 角度
     */
    @Override
    public void setRotation(float rotation) {
        if (mRenderView != null) {
            mRenderView.setVideoRotation((int) rotation);
        }
    }

    /**
     * 设置小屏的宽高
     *
     * @param tinyScreenSize 其中tinyScreenSize[0]是宽，tinyScreenSize[1]是高
     */
    public void setTinyScreenSize(int[] tinyScreenSize) {
        this.mTinyScreenSize = tinyScreenSize;
    }

    /**
     * 向Controller设置播放状态，用于控制Controller的ui展示
     */
    protected void setPlayState(int playState) {
        setPlayState(PlayState.of(playState));
    }

    /**
     * 向Controller设置播放状态（包含详细状态信息），用于控制Controller的ui展示
     */
    protected void setPlayState(PlayState playState) {
        mCurrentPlayState = playState.getState();
        for (PlaybackStateObserver observer : mPlaybackStateObservers) {
            observer.onPlayStateChanged(playState);
        }
        if (mSubtitleLayer != null && (mCurrentPlayState == STATE_ERROR
                || mCurrentPlayState == STATE_PLAYBACK_COMPLETED)) mSubtitleLayer.clear();
        if (mVideoController != null) {
            mVideoController.setPlayState(playState);
        }
        if (mOnStateChangeListeners != null) {
            for (OnStateChangeListener l : PlayerUtils.getSnapshot(mOnStateChangeListeners)) {
                if (l != null) {
                    l.onPlayStateChanged(playState);
                }
            }
        }
    }

    /**
     * 向Controller设置播放器状态，包含全屏状态和非全屏状态
     */
    protected void setPlayerState(int playerState) {
        mCurrentPlayerState = playerState;
        if (mVideoController != null) {
            mVideoController.setPlayerState(playerState);
        }
        if (mOnStateChangeListeners != null) {
            for (OnStateChangeListener l : PlayerUtils.getSnapshot(mOnStateChangeListeners)) {
                if (l != null) {
                    l.onPlayerStateChanged(playerState);
                }
            }
        }
    }

    /**
     * 播放状态改变监听器
     */
    public interface OnStateChangeListener {
        void onPlayerStateChanged(int playerState);

        void onPlayStateChanged(PlayState playState);
    }

    /** Playback observers are independent of the replaceable UI listener collection. */
    public interface PlaybackStateObserver {
        void onPlayStateChanged(PlayState playState);
    }

    /** Register and remove playback observers on the main thread. */
    public void addPlaybackStateObserver(@NonNull PlaybackStateObserver observer) {
        mPlaybackStateObservers.addIfAbsent(observer);
    }

    public void removePlaybackStateObserver(@NonNull PlaybackStateObserver observer) {
        mPlaybackStateObservers.remove(observer);
    }

    /**
     * OnStateChangeListener的空实现。用的时候只需要重写需要的方法
     */
    public static class SimpleOnStateChangeListener implements OnStateChangeListener {
        @Override
        public void onPlayerStateChanged(int playerState) {

        }

        @Override
        public void onPlayStateChanged(PlayState playState) {

        }
    }

    /**
     * 添加一个播放状态监听器，播放状态发生变化时将会调用。
     */
    public void addOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners == null) {
            mOnStateChangeListeners = new ArrayList<>();
        }
        mOnStateChangeListeners.add(listener);
    }

    /**
     * 移除某个播放状态监听
     */
    public void removeOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners != null) {
            mOnStateChangeListeners.remove(listener);
        }
    }

    /**
     * 设置一个播放状态监听器，播放状态发生变化时将会调用，
     * 如果你想同时设置多个监听器，推荐 {@link #addOnStateChangeListener(OnStateChangeListener)}。
     */
    public void setOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners == null) {
            mOnStateChangeListeners = new ArrayList<>();
        } else {
            mOnStateChangeListeners.clear();
        }
        mOnStateChangeListeners.add(listener);
    }

    /**
     * 移除所有播放状态监听
     */
    public void clearOnStateChangeListeners() {
        if (mOnStateChangeListeners != null) {
            mOnStateChangeListeners.clear();
        }
    }

    /**
     * 改变返回键逻辑，用于activity
     */
    public boolean onBackPressed() {
        return mVideoController != null && mVideoController.onBackPressed();
    }

    @Override
    protected Parcelable onSaveInstanceState() {
        L.d("onSaveInstanceState: " + mCurrentPosition);
        //activity切到后台后可能被系统回收，故在此处进行进度保存
        saveProgress();
        return super.onSaveInstanceState();
    }
}
