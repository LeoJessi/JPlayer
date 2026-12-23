package top.jessi.videoplayer.cache.internal;

import top.jessi.videoplayer.cache.file.DiskUsage;
import top.jessi.videoplayer.cache.file.FileNameGenerator;
import top.jessi.videoplayer.cache.headers.HeaderInjector;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfoStorage;

import java.io.File;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.TrustManager;
import top.jessi.videoplayer.cache.source.SourceFactory;

/**
 * Configuration for proxy cache.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public class Config {

    public final File cacheRoot;
    public final FileNameGenerator fileNameGenerator;
    public final DiskUsage diskUsage;
    public final SourceInfoStorage sourceInfoStorage;
    public final HeaderInjector headerInjector;
    public final HostnameVerifier hostnameVerifier;
    public final TrustManager[] trustAllCerts;
    public final SourceFactory sourceFactory;
    /** 本地代理 socket 的读超时（毫秒），{@code 0} 表示不设置。 */
    public final int socketTimeoutMs;
    /** 是否容忍越界 Range（客户端算出的偏移超出文件末尾时改为返回整个文件，而不是 416）。 */
    public final boolean tolerateOutOfRangeRange;
    public final File requestStateRoot;

    public Config(File cacheRoot, FileNameGenerator fileNameGenerator, DiskUsage diskUsage, SourceInfoStorage sourceInfoStorage,
           HeaderInjector headerInjector, HostnameVerifier hostnameVerifier, TrustManager[] trustAllCerts,
           SourceFactory sourceFactory, int socketTimeoutMs, boolean tolerateOutOfRangeRange) {
        this(cacheRoot, fileNameGenerator, diskUsage, sourceInfoStorage, headerInjector,
                hostnameVerifier, trustAllCerts, sourceFactory, socketTimeoutMs,
                tolerateOutOfRangeRange, cacheRoot);
    }

    public Config(File cacheRoot, FileNameGenerator fileNameGenerator, DiskUsage diskUsage, SourceInfoStorage sourceInfoStorage,
           HeaderInjector headerInjector, HostnameVerifier hostnameVerifier, TrustManager[] trustAllCerts,
           SourceFactory sourceFactory, int socketTimeoutMs, boolean tolerateOutOfRangeRange, File requestStateRoot) {
        this.cacheRoot = cacheRoot;
        this.fileNameGenerator = fileNameGenerator;
        this.diskUsage = diskUsage;
        this.sourceInfoStorage = sourceInfoStorage;
        this.headerInjector = headerInjector;
        this.hostnameVerifier = hostnameVerifier;
        this.trustAllCerts = trustAllCerts;
        this.sourceFactory = sourceFactory;
        this.socketTimeoutMs = socketTimeoutMs;
        this.tolerateOutOfRangeRange = tolerateOutOfRangeRange;
        this.requestStateRoot = requestStateRoot;
    }

    public File generateCacheFile(String url) {
        String name = fileNameGenerator.generate(url);
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Cache file name must be a single file name");
        }
        return new File(cacheRoot, name);
    }

}
