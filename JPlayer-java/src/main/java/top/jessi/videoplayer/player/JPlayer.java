package top.jessi.videoplayer.player;

import android.app.Application;

import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import top.jessi.videoplayer.util.L;

/**
 * 视频播放器管理器，管理当前正在播放的VideoView，以及播放器配置
 * 你也可以用来保存常驻内存的VideoView，但是要注意通过Application Context创建，
 * 以免内存泄漏
 */
public class JPlayer {

    /**
     * 保存VideoView的容器
     */
    private final LinkedHashMap<String, VideoView> mVideoViews = new LinkedHashMap<>();

    /**
     * 是否在移动网络下直接播放视频
     */
    private boolean mPlayOnMobileNetwork;

    /**
     * JPlayer实例
     */
    private static volatile JPlayer sInstance;

    /**
     * JPlayerConfig实例
     */
    private static volatile JPlayerConfig sConfig;

    private JPlayer() {
        mPlayOnMobileNetwork = getConfig().mPlayOnMobileNetwork;
    }

    /**
     * 设置JPlayerConfig
     */
    public static void setConfig(JPlayerConfig config) {
        if (sConfig == null) {
            synchronized (JPlayerConfig.class) {
                if (sConfig == null) {
                    sConfig = config == null ? JPlayerConfig.newBuilder().build() : config;
                }
            }
        }
    }

    /**
     * 获取JPlayerConfig
     */
    public static JPlayerConfig getConfig() {
        setConfig(null);
        return sConfig;
    }

    /** 获取非空的请求头值；存在不同大小写的同名键时优先使用标准拼写。 */
    public static String getHeaderValue(Map<String, String> headers, String name) {
        if (headers == null) return null;
        String selectedKey = null;
        String value = null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            String candidate = entry.getValue();
            if (!name.equalsIgnoreCase(key) || candidate == null || candidate.trim().isEmpty()) continue;
            if (selectedKey == null || name.equals(key)
                    || (!name.equals(selectedKey) && key.compareTo(selectedKey) < 0)) {
                selectedKey = key;
                value = candidate.trim();
            }
        }
        return value;
    }

    /** 返回独立的请求头副本，非空单媒体 User-Agent 优先于全局默认值。 */
    public static Map<String, String> resolveHeaders(Map<String, String> headers) {
        return resolveHeaders(headers, null);
    }

    /** 仅在使用全局 User-Agent 时，根据配置追加当前内核名称。 */
    public static Map<String, String> resolveHeaders(Map<String, String> headers, String playerName) {
        Map<String, String> result = headers == null ? new HashMap<>() : new HashMap<>(headers);
        String userAgent = getHeaderValue(result, "User-Agent");
        Iterator<String> iterator = result.keySet().iterator();
        while (iterator.hasNext()) {
            if ("User-Agent".equalsIgnoreCase(iterator.next())) iterator.remove();
        }
        if (userAgent == null) {
            JPlayerConfig config = getConfig();
            userAgent = config.mUserAgent;
            if (userAgent != null && config.mAppendPlayerNameToUserAgent
                    && playerName != null && !playerName.isEmpty()) {
                userAgent += "-" + playerName;
            }
        }
        if (userAgent != null) result.put("User-Agent", userAgent);
        return result;
    }

    /**
     * 获取是否在移动网络下直接播放视频配置
     */
    public boolean playOnMobileNetwork() {
        return mPlayOnMobileNetwork;
    }

    /**
     * 设置是否在移动网络下直接播放视频
     */
    public void setPlayOnMobileNetwork(boolean playOnMobileNetwork) {
        mPlayOnMobileNetwork = playOnMobileNetwork;
    }

    public static JPlayer instance() {
        if (sInstance == null) {
            synchronized (JPlayer.class) {
                if (sInstance == null) {
                    sInstance = new JPlayer();
                }
            }
        }
        return sInstance;
    }

    /**
     * 添加VideoView
     * @param tag 相同tag的VideoView只会保存一个，如果tag相同则会release并移除前一个
     */
    public void add(VideoView videoView, String tag) {
        if (!(videoView.getContext() instanceof Application)) {
            L.w("The Context of this VideoView is not an Application Context," +
                    "you must remove it after release,or it will lead to memory leek.");
        }
        VideoView old = get(tag);
        if (old != null) {
            old.release();
            remove(tag);
        }
        mVideoViews.put(tag, videoView);
    }

    public VideoView get(String tag) {
        return mVideoViews.get(tag);
    }

    public void remove(String tag) {
        mVideoViews.remove(tag);
    }

    public void removeAll() {
        mVideoViews.clear();
    }

    /**
     * 释放掉和tag关联的VideoView，并将其从JPlayer中移除
     */
    public void releaseByTag(String tag) {
        releaseByTag(tag, true);
    }

    public void releaseByTag(String tag, boolean isRemove) {
        VideoView videoView = get(tag);
        if (videoView != null) {
            videoView.release();
            if (isRemove) {
                remove(tag);
            }
        }
    }

    public boolean onBackPress(String tag) {
        VideoView videoView = get(tag);
        if (videoView == null) return false;
        return videoView.onBackPressed();
    }

}
