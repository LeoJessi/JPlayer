/*
 *                       Copyright (C) of Avery
 *
 *                              _ooOoo_
 *                             o8888888o
 *                             88" . "88
 *                             (| -_- |)
 *                             O\  =  /O
 *                          ____/`- -'\____
 *                        .'  \\|     |//  `.
 *                       /  \\|||  :  |||//  \
 *                      /  _||||| -:- |||||-  \
 *                      |   | \\\  -  /// |   |
 *                      | \_|  ''\- -/''  |   |
 *                      \  .-\__  `-`  ___/-. /
 *                    ___`. .' /- -.- -\  `. . __
 *                 ."" '<  `.___\_<|>_/___.'  >'"".
 *                | | :  `- \`.;`\ _ /`;.`/ - ` : | |
 *                \  \ `-.   \_ __\ /__ _/   .-` /  /
 *           ======`-.____`-.___\_____/___.-`____.-'======
 *                              `=- -='
 *           ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
 *              Buddha bless, there will never be bug!!!
 */

package top.jessi.videoplayer.extend.subtitle;

import android.os.Handler;
import android.os.Message;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import top.jessi.videoplayer.extend.subtitle.model.Subtitle;
import top.jessi.videoplayer.extend.subtitle.runtime.AppTaskExecutor;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import top.jessi.videoplayer.player.AbstractPlayer;

/**
 * @author AveryZhong.
 */

public class DefaultSubtitleEngine implements SubtitleEngine {
    private static final String TAG = DefaultSubtitleEngine.class.getSimpleName();
    private static final int MSG_REFRESH = 0x888;
    private static final int REFRESH_INTERVAL = 100;

    @Nullable
    private volatile Handler mWorkHandler;
    @Nullable
    private volatile List<Subtitle> mSubtitles;
    private SubtitleIndex mIndex;
    private AbstractPlayer mMediaPlayer;
    private OnSubtitlePreparedListener mOnSubtitlePreparedListener;
    private OnSubtitleChangeListener mOnSubtitleChangeListener;
    private OnActiveSubtitlesListener mOnActiveSubtitlesListener;
    private OnSubtitleErrorListener mOnSubtitleErrorListener;
    private volatile int mSubtitleDelay;
    @Nullable
    private File mSubtitleCacheDirectory;
    private final AtomicInteger mLoadGeneration = new AtomicInteger();
    private List<Subtitle> mLastActiveSubtitles;
    private boolean mHasRendered;

    /**
     * 设置相对于原始字幕时间的延时，单位为毫秒。
     */
    public void setInitialSubtitleDelay(int milliseconds) {
        setSubtitleDelay(milliseconds);
    }

    /**
     * 设置远程字幕缓存目录；传入 null 则不缓存。
     */
    public void setSubtitleCacheDirectory(@Nullable File directory) {
        mSubtitleCacheDirectory = directory;
    }

    public DefaultSubtitleEngine() {

    }

    @Override
    public void bindToMediaPlayer(AbstractPlayer mediaPlayer) {
        mMediaPlayer = mediaPlayer;
    }

    @Override
    public void setSubtitlePath(final String path) {
        initWorkThread();
        reset();
        final int loadGeneration = mLoadGeneration.get();
        if (TextUtils.isEmpty(path)) {
            Log.w(TAG, "loadSubtitleFromRemote: path is null.");
            return;
        }

        SubtitleLoader.loadSubtitle(path, new SubtitleLoader.Callback() {
            @Override
            public void onSuccess(final SubtitleLoadSuccessResult subtitleLoadSuccessResult) {
                if (loadGeneration != mLoadGeneration.get()) return;
                if (subtitleLoadSuccessResult == null) {
                    Log.d(TAG, "onSuccess: subtitleLoadSuccessResult is null.");
                    return;
                }
                if (subtitleLoadSuccessResult.timedTextObject == null) {
                    Log.d(TAG, "onSuccess: timedTextObject is null.");
                    return;
                }
                SubtitleIndex index = subtitleLoadSuccessResult.index;
                if (index == null) {
                    Log.e(TAG, "Missing subtitle index");
                    return;
                }
                mIndex = index;
                mSubtitles = index.subtitles;
                notifyPrepared();

                String subtitlePath = subtitleLoadSuccessResult.subtitlePath;
                File cacheDir = mSubtitleCacheDirectory;
                if (cacheDir != null && !TextUtils.isEmpty(subtitleLoadSuccessResult.fileName)
                        && subtitleLoadSuccessResult.bytes != null
                        && (subtitlePath.startsWith("http://") || subtitlePath.startsWith("https://"))) {
                    AppTaskExecutor.deskIO().execute(() -> cacheSubtitle(cacheDir, subtitleLoadSuccessResult, loadGeneration));
                }
            }

            @Override
            public void onError(final Exception exception) {
                if (loadGeneration != mLoadGeneration.get()) return;
                Log.e(TAG, "Subtitle load failed", exception);
                if (mOnSubtitleErrorListener != null) mOnSubtitleErrorListener.onSubtitleError(exception);
            }
        });
    }

    @Override
    public void setSubtitleDelay(Integer milliseconds) {
        mSubtitleDelay = milliseconds;
    }

    private String playSubtitleCacheKey;

    public void setPlaySubtitleCacheKey(String cacheKey) {
        playSubtitleCacheKey = cacheKey;
    }

    public String getPlaySubtitleCacheKey() {
        return playSubtitleCacheKey;
    }

    @Override
    public void reset() {
        mLoadGeneration.incrementAndGet();
        stop();
        mSubtitles = null;
        mIndex = null;
        mHasRendered = false;
        mLastActiveSubtitles = null;
    }

    @Override
    public void start() {
        Log.d(TAG, "start: ");
        if (mMediaPlayer == null) {
            Log.w(TAG, "MediaPlayer is not bind, You must bind MediaPlayer to "
                    + SubtitleEngine.class.getSimpleName()
                    + " before start() method be called,"
                    + " you can do this by call " +
                    "bindToMediaPlayer(MediaPlayer mediaPlayer) method.");
            return;
        }
        stop();
        mHasRendered = false;
        if (mWorkHandler != null) {
            mWorkHandler.sendEmptyMessageDelayed(MSG_REFRESH, REFRESH_INTERVAL);
        }

    }

    @Override
    public void pause() {
        stop();
    }

    @Override
    public void resume() {
        start();
    }

    @Override
    public void stop() {
        if (mWorkHandler != null) {
            mWorkHandler.removeMessages(MSG_REFRESH);
        }
    }

    @Override
    public void destroy() {
        Log.d(TAG, "destroy: ");
        stopWorkThread();
        reset();

    }

    private void initWorkThread() {
        stopWorkThread();
        final Looper workLooper = Looper.getMainLooper();
        mWorkHandler = new Handler(workLooper, new Handler.Callback() {
            @Override
            public boolean handleMessage(final Message msg) {
                if (mWorkHandler != msg.getTarget()) return true;
                try {
                    if (mMediaPlayer != null && mMediaPlayer.isPlaying()) {
                        long position = mMediaPlayer.getCurrentPosition();
                        List<Subtitle> active = mIndex == null ? java.util.Collections.emptyList()
                                : mIndex.findAll(position - (long) mSubtitleDelay);
                        if (!mHasRendered || !active.equals(mLastActiveSubtitles)) {
                            mHasRendered = true;
                            mLastActiveSubtitles = active;
                            notifyRefreshUI(active);
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Subtitle refresh failed", e);
                } finally {
                    if (mWorkHandler == msg.getTarget()) {
                        mWorkHandler.sendEmptyMessageDelayed(MSG_REFRESH, REFRESH_INTERVAL);
                    }
                }
                return true;
            }
        });
    }

    private void stopWorkThread() {
        if (mWorkHandler != null) {
            mWorkHandler.removeCallbacksAndMessages(null);
            mWorkHandler = null;
        }
    }

    public void invalidateRenderedSubtitle() {
        mHasRendered = false;
    }

    private void cacheSubtitle(File directory, SubtitleLoadSuccessResult result, int generation) {
        File temporary = null;
        try {
            if (generation != mLoadGeneration.get()) return;
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new IOException("Cannot create subtitle cache directory");
            }
            String name = new File(result.fileName).getName();
            String key = UUID.nameUUIDFromBytes(result.subtitlePath.getBytes("UTF-8")).toString();
            File destination = new File(directory, key + "-" + name);
            temporary = File.createTempFile("subtitle-", ".tmp", directory);
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(result.bytes);
            }
            if (generation == mLoadGeneration.get() && !temporary.renameTo(destination)) {
                throw new IOException("Cannot replace cached subtitle");
            }
        } catch (IOException e) {
            Log.w(TAG, "Unable to cache subtitle", e);
        } finally {
            if (temporary != null && temporary.exists()) temporary.delete();
        }
    }

    private void notifyRefreshUI(final List<Subtitle> active) {
        final int generation = mLoadGeneration.get();
        AppTaskExecutor.mainThread().execute(() -> {
            if (generation != mLoadGeneration.get()) return;
            if (mOnActiveSubtitlesListener != null) mOnActiveSubtitlesListener.onActiveSubtitles(active);
            if (generation == mLoadGeneration.get() && mOnSubtitleChangeListener != null) {
                mOnSubtitleChangeListener.onSubtitleChanged(active.isEmpty() ? null : active.get(0));
            }
        });
    }

    private void notifyPrepared() {
        if (mOnSubtitlePreparedListener != null) {
            mOnSubtitlePreparedListener.onSubtitlePrepared(mSubtitles);
        }
    }

    @Override
    public void setOnSubtitlePreparedListener(final OnSubtitlePreparedListener listener) {
        mOnSubtitlePreparedListener = listener;
    }

    @Override
    public void setOnSubtitleChangeListener(final OnSubtitleChangeListener listener) {
        mOnSubtitleChangeListener = listener;
    }

    public void setOnSubtitleErrorListener(@Nullable OnSubtitleErrorListener listener) {
        mOnSubtitleErrorListener = listener;
    }

    public interface OnActiveSubtitlesListener {
        void onActiveSubtitles(List<Subtitle> subtitles);
    }

    public void setOnActiveSubtitlesListener(@Nullable OnActiveSubtitlesListener listener) {
        mOnActiveSubtitlesListener = listener;
    }

}
