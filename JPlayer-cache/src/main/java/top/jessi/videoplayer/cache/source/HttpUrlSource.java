package top.jessi.videoplayer.cache.source;

import android.text.TextUtils;

import top.jessi.videoplayer.cache.headers.EmptyHeadersInjector;
import top.jessi.videoplayer.cache.headers.HeaderInjector;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfoStorage;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfoStorageFactory;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

import static top.jessi.videoplayer.cache.internal.Preconditions.checkNotNull;
import static top.jessi.videoplayer.cache.internal.ProxyCacheUtils.DEFAULT_BUFFER_SIZE;
import static java.net.HttpURLConnection.HTTP_MOVED_PERM;
import static java.net.HttpURLConnection.HTTP_MOVED_TEMP;
import static java.net.HttpURLConnection.HTTP_OK;
import static java.net.HttpURLConnection.HTTP_PARTIAL;
import static java.net.HttpURLConnection.HTTP_SEE_OTHER;
import top.jessi.videoplayer.cache.internal.ProxyCacheUtils;
import top.jessi.videoplayer.cache.internal.Logger;
import top.jessi.videoplayer.cache.sourcestorage.SourceInfo;
import top.jessi.videoplayer.cache.ProxyCacheException;
import top.jessi.videoplayer.cache.InterruptedProxyCacheException;

/**
 * {@link Source} that uses http resource as source for {@code ProxyCache}.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public class HttpUrlSource implements Source {

    private static final int MAX_REDIRECTS = 5;
    private static final int HTTP_TEMP_REDIRECT = 307;
    private static final int HTTP_PERM_REDIRECT = 308;
    private static final Pattern CONTENT_RANGE = Pattern.compile("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$");
    static final long DEFAULT_TIMEOUT_MS = 10_000L;
    /** 读取超时：比连接超时短，让卡死的连接尽快暴露并触发重试。 */
    static final long DEFAULT_READ_TIMEOUT_MS = 6_000L;
    private final SourceInfoStorage sourceInfoStorage;
    private final HeaderInjector headerInjector;
    private final HostnameVerifier hostnameVerifier;
    private final TrustManager[] trustAllCerts;
    private final long timeoutMs;
    private final long readTimeoutMs;
    private volatile SourceInfo sourceInfo;
    private volatile boolean contentInfoFetched;
    private volatile boolean canceled;
    private final Object metadataLock = new Object();
    private volatile HttpURLConnection connection;
    private InputStream inputStream;
    private boolean fullResponse;

    public HttpUrlSource(String url) {
        this(url, SourceInfoStorageFactory.newEmptySourceInfoStorage());
    }

    public HttpUrlSource(String url, SourceInfoStorage sourceInfoStorage) {
        this(url, sourceInfoStorage, new EmptyHeadersInjector());
    }

    public HttpUrlSource(String url, SourceInfoStorage sourceInfoStorage, HeaderInjector headerInjector) {
        this(url, sourceInfoStorage, headerInjector, null, null);
    }

    public HttpUrlSource(String url, SourceInfoStorage sourceInfoStorage, HeaderInjector headerInjector,
                         HostnameVerifier hostnameVerifier, TrustManager[] trustAllCerts) {
        this(url, sourceInfoStorage, headerInjector, hostnameVerifier, trustAllCerts, DEFAULT_TIMEOUT_MS);
    }

    public HttpUrlSource(String url, SourceInfoStorage sourceInfoStorage, HeaderInjector headerInjector,
                         HostnameVerifier hostnameVerifier, TrustManager[] trustAllCerts, long timeoutMs) {
        this(url, sourceInfoStorage, headerInjector, hostnameVerifier, trustAllCerts, timeoutMs,
                DEFAULT_READ_TIMEOUT_MS);
    }

    public HttpUrlSource(String url, SourceInfoStorage sourceInfoStorage, HeaderInjector headerInjector,
                         HostnameVerifier hostnameVerifier, TrustManager[] trustAllCerts, long timeoutMs,
                         long readTimeoutMs) {
        this.sourceInfoStorage = checkNotNull(sourceInfoStorage);
        this.headerInjector = checkNotNull(headerInjector);
        this.hostnameVerifier = hostnameVerifier;
        this.trustAllCerts = trustAllCerts;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.readTimeoutMs = readTimeoutMs > 0 ? readTimeoutMs : DEFAULT_READ_TIMEOUT_MS;
        SourceInfo sourceInfo = sourceInfoStorage.get(url);
        this.sourceInfo = sourceInfo != null ? sourceInfo :
                new SourceInfo(url, Integer.MIN_VALUE, ProxyCacheUtils.getSupposablyMime(url));
    }

    public HttpUrlSource(HttpUrlSource source) {
        // Keep copy metadata isolated: a capped 206 response must not overwrite
        // the parent source's full object length.
        SourceInfo info = source.sourceInfo;
        this.sourceInfo = new SourceInfo(info.url, info.length, info.mime);
        this.sourceInfoStorage = source.sourceInfoStorage;
        this.headerInjector = source.headerInjector;
        this.hostnameVerifier = source.hostnameVerifier;
        this.trustAllCerts = source.trustAllCerts;
        this.timeoutMs = source.timeoutMs;
        this.readTimeoutMs = source.readTimeoutMs;
        this.contentInfoFetched = source.contentInfoFetched;
    }

    @Override
    public synchronized long length() throws ProxyCacheException {
        if (sourceInfo.length == Integer.MIN_VALUE && !contentInfoFetched) {
            fetchContentInfo();
            contentInfoFetched = true;
        }
        return sourceInfo.length;
    }

    @Override
    public long knownLength() {
        return sourceInfo.length;
    }

    /**
     * 直接获取 sourceInfo，不触发网络请求。
     * 用于缓存优化：当有足够缓存时，直接用数据库元数据，避免连源站。
     */
    public SourceInfo getSourceInfoDirect() {
        return sourceInfo;
    }

    @Override
    public void open(long offset) throws ProxyCacheException {
        try {
            connection = openConnection(offset, timeoutMs, readTimeoutMs);
            int responseCode = getResponseCode(offset);
            fullResponse = responseCode == HTTP_OK && offset == 0;
            String mime = connection.getContentType();
            inputStream = new BufferedInputStream(connection.getInputStream(), DEFAULT_BUFFER_SIZE);
            long length = readSourceAvailableBytes(connection, offset, responseCode);
            if (offset > 0) {
                Logger.debug("Source range response: status=" + responseCode
                        + " offset=" + offset
                        + " contentRange=" + connection.getHeaderField("Content-Range")
                        + " contentLength=" + getContentLength(connection)
                        + " sourceLength=" + length);
            }
            this.sourceInfo = new SourceInfo(sourceInfo.url, length, mime);
            this.contentInfoFetched = true;
            persistSourceInfo();
        } catch (IOException e) {
            throw new ProxyCacheException("Error opening connection for " + sourceInfo.url + " with offset " + offset, e);
        }
    }

    @Override
    public boolean isEofAtResourceEnd() {
        return fullResponse;
    }

    private int getResponseCode(long offset) throws IOException, ProxyCacheException {
        int responseCode = connection.getResponseCode();
        if (responseCode < HTTP_OK || responseCode >= 300) {
            throw new ProxyCacheException("Error opening connection for " + sourceInfo.url
                    + " with offset " + offset + ": unexpected response code " + responseCode);
        }
        if (offset > 0 && responseCode == HTTP_OK) {
            // 请求了 Range 但服务端返回 200（忽略 Range），继续读取会导致缓存数据错位
            throw new ProxyCacheException("Error opening connection for " + sourceInfo.url
                    + " with offset " + offset + ": server ignored Range request (responded 200)");
        }
        if (responseCode == HTTP_PARTIAL) {
            validateContentRange(connection, offset);
        } else if (offset > 0) {
            throw new ProxyCacheException("Unexpected response to range request: " + responseCode);
        }
        return responseCode;
    }

    private void validateContentRange(HttpURLConnection connection, long offset)
            throws ProxyCacheException {
        String value = connection.getHeaderField("Content-Range");
        Matcher matcher = CONTENT_RANGE.matcher(value == null ? "" : value.trim());
        if (!matcher.matches()) {
            throw new ProxyCacheException("Invalid Content-Range: " + value);
        }
        try {
            long start = Long.parseLong(matcher.group(1));
            long end = Long.parseLong(matcher.group(2));
            String totalValue = matcher.group(3);
            long total = "*".equals(totalValue) ? -1 : Long.parseLong(totalValue);
            long contentLength = getContentLength(connection);
            if (start != offset || end < start || end == Long.MAX_VALUE
                    || (total >= 0 && end >= total)
                    || (contentLength >= 0 && contentLength != end - start + 1)) {
                throw new ProxyCacheException("Inconsistent Content-Range: " + value);
            }
        } catch (NumberFormatException e) {
            throw new ProxyCacheException("Invalid Content-Range: " + value, e);
        }
    }

    private long readSourceAvailableBytes(HttpURLConnection connection, long offset, int responseCode) throws IOException {
        long contentLength = getContentLength(connection);
        if (responseCode == HTTP_OK) {
            return contentLength;
        }
        if (responseCode == HTTP_PARTIAL) {
            long totalLength = getContentRangeTotalLength(connection.getHeaderField("Content-Range"));
            if (totalLength >= 0) {
                return totalLength;
            }
            // Preserve a previously known full-object length when the server returns
            // a capped 206 range without the total in Content-Range.
            if (sourceInfo.length > 0) {
                return sourceInfo.length;
            }
            // A partial response without a total does not establish the object length.
            return -1;
        }
        return sourceInfo.length;
    }

    private static long getContentRangeTotalLength(String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int separator = contentRange.lastIndexOf('/');
        if (separator < 0 || separator == contentRange.length() - 1) {
            return -1;
        }
        String total = contentRange.substring(separator + 1).trim();
        if (total.isEmpty() || "*".equals(total)) {
            return -1;
        }
        try {
            return Long.parseLong(total);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private long getContentLength(HttpURLConnection connection) {
        String contentLengthValue = connection.getHeaderField("Content-Length");
        if (contentLengthValue == null || contentLengthValue.isEmpty()) {
            return -1;
        }
        try {
            return Long.parseLong(contentLengthValue);
        } catch (NumberFormatException e) {
            Logger.error("Error parsing Content-Length '" + contentLengthValue + "' for " + sourceInfo.url);
            return -1;
        }
    }

    @Override
    public void close() throws ProxyCacheException {
        ProxyCacheUtils.close(inputStream);
        inputStream = null;
        if (connection != null) {
            try {
                connection.disconnect();
            } catch (NullPointerException | IllegalArgumentException e) {
                Logger.error("Error closing connection for " + sourceInfo.url);
            } catch (ArrayIndexOutOfBoundsException e) {
                Logger.error("Error closing connection correctly. Should happen only on Android L. " +
                        "If anybody know how to fix it, please visit https://github.com/danikula/AndroidVideoCache/issues/88. " +
                        "Until good solution is not know, just ignore this issue.");
            }
            connection = null;
        }
    }

    @Override
    public void cancel() {
        synchronized (metadataLock) {
            canceled = true;
        }
        HttpURLConnection activeConnection = connection;
        if (activeConnection != null) {
            // Do not close inputStream here: Android's HttpURLConnection stream close is not
            // safe while another thread is inside read(). The reader closes it in its finally.
            activeConnection.disconnect();
        }
    }

    @Override
    public int read(byte[] buffer) throws ProxyCacheException {
        if (inputStream == null) {
            throw new ProxyCacheException("Error reading data from " + sourceInfo.url + ": connection is absent!");
        }
        try {
            return inputStream.read(buffer, 0, buffer.length);
        } catch (InterruptedIOException e) {
            throw new InterruptedProxyCacheException("Reading source " + sourceInfo.url + " is interrupted", e);
        } catch (IOException e) {
            throw new ProxyCacheException("Error reading data from " + sourceInfo.url, e);
        }
    }

    private void fetchContentInfo() throws ProxyCacheException {
        Logger.debug("Read content info from " + sourceInfo.url);
        HttpURLConnection urlConnection = null;
        InputStream inputStream = null;
        try {
            urlConnection = openConnection(0, timeoutMs, readTimeoutMs);
            int responseCode = getResponseCode(0);
            long length = readSourceAvailableBytes(urlConnection, 0, responseCode);
            String mime = urlConnection.getContentType();
            inputStream = urlConnection.getInputStream();
            this.sourceInfo = new SourceInfo(sourceInfo.url, length, mime);
            persistSourceInfo();
            Logger.debug("Source info fetched: " + sourceInfo);
        } catch (IOException e) {
            Logger.error("Error fetching info from " + sourceInfo.url);
        } finally {
            ProxyCacheUtils.close(inputStream);
            if (urlConnection != null) {
                urlConnection.disconnect();
            }
        }
    }

    private void persistSourceInfo() {
        synchronized (metadataLock) {
            if (!canceled) sourceInfoStorage.put(sourceInfo.url, sourceInfo);
        }
    }

    private HttpURLConnection openConnection(long offset, long timeout, long readTimeout) throws IOException, ProxyCacheException {
        HttpURLConnection connection;
        boolean redirected;
        int redirectCount = 0;
        String url = this.sourceInfo.url;
        URL originalUrl = new URL(url);
        boolean crossedOrigin = false;
        do {
            if (canceled) {
                throw new ProxyCacheException("Source opening was canceled for " + sourceInfo.url);
            }
            Logger.debug("Open connection " + (offset > 0 ? " with offset " + offset : "") + " to " + url);
            URL currentUrl = new URL(url);
            if (!isHttpUrl(currentUrl)) {
                throw new ProxyCacheException("Unsupported redirect protocol");
            }
            connection = (HttpURLConnection) currentUrl.openConnection();
            this.connection = connection;
            // cancel() may run before this connection is published to the other thread.
            if (canceled) {
                connection.disconnect();
                throw new ProxyCacheException("Source opening was canceled for " + sourceInfo.url);
            }
            // 禁用 HttpURLConnection 的自动重定向，由下方手动循环统一处理，
            // 避免自动重定向丢弃 Range 头导致缓存数据错位。
            connection.setInstanceFollowRedirects(false);
            applyHttpsConfiguration(connection);
            injectCustomHeaders(connection, url, crossedOrigin);
            if (offset > 0) {
                connection.setRequestProperty("Range", "bytes=" + offset + "-");
            }
            if (timeout > 0) {
                int t = (int) Math.min(timeout, Integer.MAX_VALUE);
                connection.setConnectTimeout(t);
            }
            if (readTimeout > 0) {
                int t = (int) Math.min(readTimeout, Integer.MAX_VALUE);
                connection.setReadTimeout(t);
            }
            int code = connection.getResponseCode();
            redirected = code == HTTP_MOVED_PERM || code == HTTP_MOVED_TEMP || code == HTTP_SEE_OTHER
                    || code == HTTP_TEMP_REDIRECT || code == HTTP_PERM_REDIRECT;
            if (redirected) {
                String location = connection.getHeaderField("Location");
                if (location == null) {
                    connection.disconnect();
                    throw new ProxyCacheException("Redirect without Location header for " + sourceInfo.url);
                }
                // 兼容相对路径（如 /v2/video.mp4）：自动跟随时由框架解析，手动处理需自行解析
                URL target;
                try {
                    target = new URL(connection.getURL(), location);
                } catch (IOException e) {
                    connection.disconnect();
                    throw e;
                }
                if (!isHttpUrl(target) || ("https".equalsIgnoreCase(currentUrl.getProtocol())
                        && !"https".equalsIgnoreCase(target.getProtocol()))) {
                    connection.disconnect();
                    throw new ProxyCacheException("Unsafe redirect protocol");
                }
                crossedOrigin |= !sameOrigin(originalUrl, target);
                url = target.toString();
                redirectCount++;
                connection.disconnect();
            }
            if (redirectCount > MAX_REDIRECTS) {
                throw new ProxyCacheException("Too many redirects: " + redirectCount);
            }
        } while (redirected);
        return connection;
    }

    private void applyHttpsConfiguration(HttpURLConnection connection) {
        if (!(connection instanceof HttpsURLConnection)) {
            return;
        }
        HttpsURLConnection httpsConnection = (HttpsURLConnection) connection;
        if (hostnameVerifier != null) {
            httpsConnection.setHostnameVerifier(hostnameVerifier);
        }
        if (trustAllCerts != null) {
            SSLSocketFactory socketFactory = createTrustAllSocketFactory(trustAllCerts);
            if (socketFactory != null) {
                httpsConnection.setSSLSocketFactory(socketFactory);
            }
        }
    }

    private static SSLSocketFactory createTrustAllSocketFactory(TrustManager[] trustAllCerts) {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustAllCerts, new SecureRandom());
            return sslContext.getSocketFactory();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            Logger.error("Error creating SSL socket factory: " + e.getMessage());
            return null;
        }
    }

    private static boolean isHttpUrl(URL url) {
        return "http".equalsIgnoreCase(url.getProtocol())
                || "https".equalsIgnoreCase(url.getProtocol());
    }

    private static boolean sameOrigin(URL first, URL second) {
        return first.getProtocol().equalsIgnoreCase(second.getProtocol())
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private static int effectivePort(URL url) {
        return url.getPort() >= 0 ? url.getPort() : url.getDefaultPort();
    }

    private void injectCustomHeaders(HttpURLConnection connection, String url, boolean crossedOrigin) {
        // HeaderInjector can supply arbitrary credential headers (for example X-API-Key).
        // Do not forward any of them after a cross-origin redirect.
        if (crossedOrigin) return;
        Map<String, String> extraHeaders = headerInjector.addHeaders(url);
        for (Map.Entry<String, String> header : extraHeaders.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
    }

    @Override
    public synchronized String getMime() throws ProxyCacheException {
        if (TextUtils.isEmpty(sourceInfo.mime) && !contentInfoFetched) {
            fetchContentInfo();
            contentInfoFetched = true;
        }
        return sourceInfo.mime;
    }

    @Override
    public String getUrl() {
        return sourceInfo.url;
    }

    @Override
    public String toString() {
        return "HttpUrlSource{sourceInfo='" + sourceInfo + "}";
    }
}
