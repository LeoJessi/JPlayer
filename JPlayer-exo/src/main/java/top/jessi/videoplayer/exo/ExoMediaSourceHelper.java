package top.jessi.videoplayer.exo;

import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import androidx.annotation.OptIn;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;

import java.io.File;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegMediaSourceFactory;
import top.jessi.videoplayer.player.JPlayer;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

@OptIn(markerClass = UnstableApi.class)
public final class ExoMediaSourceHelper {

    private static volatile ExoMediaSourceHelper sInstance;

    private final String mUserAgent;
    private final Context mAppContext;
    private OkHttpClient mOkClient = null;
    private OkHttpClient mDefaultOkClient;
    private long mDefaultClientTimeoutMs;
    private Cache mCache;

    /**
     * HTTP 超时时间（毫秒），由外部通过 {@link #setPrepareTimeoutMs(long)} 统一设置。
     * 默认 15000ms，与 AbstractPlayer 的默认 prepareAsync 超时保持一致。
     */
    private long mPrepareTimeoutMs = 15000L;

    /**
     * 统一设置 HTTP 连接/读取/写入超时时间（毫秒）。
     * 应在创建 MediaSource 之前调用（如在 ExoMediaPlayer.initPlayer() 中）。
     *
     * @param timeoutMs 超时时间（毫秒），<= 0 则不修改当前值
     */
    public synchronized void setPrepareTimeoutMs(long timeoutMs) {
        if (timeoutMs <= 0) return;
        mPrepareTimeoutMs = timeoutMs;
    }

    private ExoMediaSourceHelper(Context context) {
        mAppContext = context.getApplicationContext();
        mUserAgent = Util.getUserAgent(mAppContext, mAppContext.getApplicationInfo().name);
    }

    public static ExoMediaSourceHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ExoMediaSourceHelper.class) {
                if (sInstance == null) {
                    sInstance = new ExoMediaSourceHelper(context);
                }
            }
        }
        return sInstance;
    }

    public synchronized void setOkClient(OkHttpClient client) {
        mOkClient = client;
    }

    public MediaSource getMediaSource(String uri) {
        return getMediaSource(uri, null, false);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false);
    }

    public MediaSource getMediaSource(String uri, boolean isCache) {
        return getMediaSource(uri, null, isCache);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache) {
        return getMediaSource(uri, headers, isCache, -1);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache, int errorCode) {
        return getMediaSource(uri, headers, isCache, errorCode, null);
    }

    MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache, int errorCode,
                               @Nullable TransferListener transferListener) {
        Uri contentUri = Uri.parse(uri);
        Map<String, String> requestHeaders = JPlayer.resolveHeaders(headers, "exo");

        // 对于 rtsp 等特殊协议，使用 DefaultMediaSourceFactory 自动处理
        if ("rtsp".equals(contentUri.getScheme())) {
            MediaItem mediaItem = new MediaItem.Builder()
                    .setUri(contentUri)
                    .setMimeType(MimeTypes.APPLICATION_RTSP)
                    .build();
            return new DefaultMediaSourceFactory(getDataSourceFactory(requestHeaders, transferListener))
                    .createMediaSource(mediaItem);
        }

        int contentType = inferContentType(uri);
        DataSource.Factory upstreamFactory;
        if (isCache) {
            upstreamFactory = getCacheDataSourceFactory(requestHeaders, transferListener);
        } else {
            upstreamFactory = getDataSourceFactory(requestHeaders, transferListener);
        }

        // 构建 MediaItem，根据内容类型设置正确的 mimeType
        MediaItem mediaItem = buildMediaItem(uri, contentType, errorCode);

        // 对于 DASH 和 HLS，使用 DefaultMediaSourceFactory 配合 ExtractorsFactory
        // 对于普通渐进式下载，使用 ProgressiveMediaSource
        if (contentType == C.CONTENT_TYPE_DASH) {
            // DASH: 使用 DefaultMediaSourceFactory
            return new DefaultMediaSourceFactory(upstreamFactory, getExtractorsFactory())
                    .createMediaSource(mediaItem);
        } else if (contentType == C.CONTENT_TYPE_HLS) {
            // HLS: 使用 DefaultMediaSourceFactory
            return new DefaultMediaSourceFactory(upstreamFactory, getExtractorsFactory())
                    .createMediaSource(mediaItem);
        } else {
            // 普通渐进式
            return new ProgressiveMediaSource.Factory(upstreamFactory, getCompatibleExtractorsFactory())
                    .createMediaSource(mediaItem);
        }
    }

    /** 用于未检测到 DRM 的渐进式媒体回退，继续使用原有数据源和请求头。 */
    MediaSource getFfmpegMediaSource(String uri, Map<String, String> headers,
                                     @Nullable TransferListener transferListener) {
        Map<String, String> requestHeaders = JPlayer.resolveHeaders(headers, "exo");
        MediaItem mediaItem = new MediaItem.Builder()
                .setUri(Uri.parse(uri.trim().replace("\\", "")))
                .build();
        return new FfmpegMediaSourceFactory(getDataSourceFactory(requestHeaders, transferListener))
                .createMediaSource(mediaItem);
    }

    private MediaItem buildMediaItem(String uri, int contentType, int errorCode) {
        MediaItem.Builder builder = new MediaItem.Builder()
                .setUri(Uri.parse(uri.trim().replace("\\", "")));

        if (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
        } else if (contentType == C.CONTENT_TYPE_DASH) {
            builder.setMimeType(MimeTypes.APPLICATION_MPD);
        } else if (contentType == C.CONTENT_TYPE_HLS) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
        }

        return builder.build();
    }

    private ExtractorsFactory getExtractorsFactory() {
        return new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 3);
    }

    private ExtractorsFactory getCompatibleExtractorsFactory() {
        DefaultExtractorsFactory delegate = new DefaultExtractorsFactory();
        return new ExtractorsFactory() {
            @Override
            public Extractor[] createExtractors() {
                return replaceMp4Extractor(delegate.createExtractors());
            }

            @Override
            public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
                return replaceMp4Extractor(delegate.createExtractors(uri, responseHeaders));
            }
        };
    }

    private static Extractor[] replaceMp4Extractor(Extractor[] extractors) {
        for (int i = 0; i < extractors.length; i++) {
            if (extractors[i] instanceof androidx.media3.extractor.mp4.FragmentedMp4Extractor) {
                // Match the Media3 1.11.2 DefaultExtractorsFactory defaults, including MFRA seek.
                extractors[i] = new top.jessi.videoplayer.exo.compat.mp4.FragmentedMp4Extractor(
                        new DefaultSubtitleParserFactory(),
                        top.jessi.videoplayer.exo.compat.mp4.FragmentedMp4Extractor
                                .FLAG_READ_MFRA_FOR_SEEK_MAP
                                | top.jessi.videoplayer.exo.compat.mp4.FragmentedMp4Extractor
                                .codecsToParseWithinGopSampleDependenciesAsFlags(
                                        C.VIDEO_CODEC_FLAG_H264 | C.VIDEO_CODEC_FLAG_H265));
            } else if (extractors[i] instanceof androidx.media3.extractor.mp4.Mp4Extractor) {
                extractors[i] = new top.jessi.videoplayer.exo.compat.mp4.Mp4Extractor(
                        new DefaultSubtitleParserFactory(),
                        top.jessi.videoplayer.exo.compat.mp4.Mp4Extractor
                                .codecsToParseWithinGopSampleDependenciesAsFlags(
                                        C.VIDEO_CODEC_FLAG_H264 | C.VIDEO_CODEC_FLAG_H265));
            }
        }
        return extractors;
    }

    private int inferContentType(String fileName) {
        fileName = fileName.toLowerCase();
        if (fileName.contains(".mpd") || fileName.contains("extension=mpd")) {
            return C.CONTENT_TYPE_DASH;
        } else if (fileName.contains(".m3u8") || fileName.contains("extension=m3u8")) {
            return C.CONTENT_TYPE_HLS;
        } else {
            return C.CONTENT_TYPE_OTHER;
        }
    }

    private DataSource.Factory getCacheDataSourceFactory(Map<String, String> headers,
                                                         @Nullable TransferListener transferListener) {
        if (mCache == null) {
            mCache = newCache();
        }
        return new CacheDataSource.Factory()
                .setCache(mCache)
                .setUpstreamDataSourceFactory(getDataSourceFactory(headers, transferListener))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    private Cache newCache() {
        return new SimpleCache(
                new File(mAppContext.getExternalCacheDir(), "exo-video-cache"),
                new LeastRecentlyUsedCacheEvictor(512 * 1024 * 1024),
                new StandaloneDatabaseProvider(mAppContext));
    }

    private DataSource.Factory getDataSourceFactory(Map<String, String> headers,
                                                    @Nullable TransferListener transferListener) {
        return new DefaultDataSource.Factory(mAppContext, getHttpDataSourceFactory(headers))
                .setTransferListener(transferListener);
    }

    private synchronized DataSource.Factory getHttpDataSourceFactory(Map<String, String> headers) {
        OkHttpClient client = mOkClient;
        if (client == null) {
            long timeoutMs = mPrepareTimeoutMs;
            if (mDefaultOkClient == null || mDefaultClientTimeoutMs != timeoutMs) {
                mDefaultOkClient = new OkHttpClient.Builder()
                        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .retryOnConnectionFailure(true)
                        .connectionPool(new ConnectionPool(5, 3, TimeUnit.MINUTES))
                        .build();
                mDefaultClientTimeoutMs = timeoutMs;
            }
            client = mDefaultOkClient;
        }
        Map<String, String> properties = new HashMap<>(headers);
        String userAgent = mUserAgent;
        Iterator<Map.Entry<String, String>> iterator = properties.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, String> entry = iterator.next();
            if ("User-Agent".equalsIgnoreCase(entry.getKey())) {
                if (!TextUtils.isEmpty(entry.getValue())) userAgent = entry.getValue().trim();
                iterator.remove();
            } else if (entry.getValue() == null) {
                iterator.remove();
            } else {
                entry.setValue(entry.getValue().trim());
            }
        }
        return new OkHttpDataSource.Factory(client)
                .setUserAgent(userAgent)
                .setDefaultRequestProperties(properties);
    }

    public void setCache(Cache cache) {
        this.mCache = cache;
    }
}
