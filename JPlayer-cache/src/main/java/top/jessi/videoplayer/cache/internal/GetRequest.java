package top.jessi.videoplayer.cache.internal;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static top.jessi.videoplayer.cache.internal.Preconditions.checkNotNull;

/**
 * Model for Http GET request.
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public class GetRequest {

    private static final int MAX_REQUEST_CHARS = 32 * 1024;
    private static final long MAX_HEADER_TIME_MS = 15000;
    private static final Pattern RANGE_HEADER_PATTERN = Pattern.compile(
            "(?im)^range[ \\t]*:[ \\t]*bytes=(\\d*)-(\\d*)[ \\t]*\\r?$");
    private static final Pattern URL_PATTERN = Pattern.compile("GET /(.*) HTTP");

    public final String uri;
    public final long rangeOffset;
    public final boolean partial;
    public final long rangeEnd;
    private final boolean suffix;

    public GetRequest(String request) {
        checkNotNull(request);
        Matcher matcher = RANGE_HEADER_PATTERN.matcher(request);
        long start = 0;
        long end = -1;
        boolean isSuffix = false;
        boolean hasRange = false;
        if (matcher.find()) {
            String first = matcher.group(1);
            String last = matcher.group(2);
            if (!matcher.find() && (!first.isEmpty() || !last.isEmpty())) {
                try {
                    isSuffix = first.isEmpty();
                    start = Long.parseLong(isSuffix ? last : first);
                    end = isSuffix || last.isEmpty() ? -1 : Long.parseLong(last);
                    hasRange = isSuffix || end < 0 || end >= start;
                } catch (NumberFormatException ignored) {
                    hasRange = false;
                }
            }
        }
        this.rangeOffset = start;
        this.rangeEnd = end;
        this.suffix = isSuffix;
        this.partial = hasRange;
        this.uri = findUri(request);
    }

    private GetRequest(String uri, long rangeOffset, long rangeEnd, boolean partial) {
        this.uri = uri;
        this.rangeOffset = rangeOffset;
        this.rangeEnd = rangeEnd;
        this.suffix = false;
        this.partial = partial;
    }

    /**
     * 返回一个从指定起点到文件末尾的 Range 请求副本。
     * <p>用于代理容忍越界 Range（客户端算出的偏移超出文件末尾）时，改为从 0 返回整个文件。
     */
    GetRequest withRangeOffset(long rangeOffset) {
        return new GetRequest(this.uri, Math.max(0, rangeOffset), -1, this.partial);
    }

    /** Resolve a single range after the representation length is known. */
    GetRequest resolveRange(long length) {
        if (!partial || length < 0) return new GetRequest(uri, 0, -1, false);
        long start = suffix ? (rangeOffset == 0 ? length : Math.max(0, length - rangeOffset))
                : rangeOffset;
        long end = rangeEnd < 0 ? length - 1 : Math.min(rangeEnd, length - 1);
        return new GetRequest(uri, start, end, true);
    }

    public static GetRequest read(InputStream inputStream) throws IOException {
        return read(inputStream, null);
    }

    public static GetRequest read(Socket socket) throws IOException {
        int timeout = socket.getSoTimeout();
        try {
            return read(socket.getInputStream(), socket);
        } finally {
            if (!socket.isClosed()) socket.setSoTimeout(timeout);
        }
    }

    private static GetRequest read(InputStream inputStream, Socket socket) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        StringBuilder stringRequest = new StringBuilder();
        int character;
        boolean lineEmpty = true;
        long start = System.nanoTime();
        int configuredTimeout = socket == null ? 0 : socket.getSoTimeout();
        while (true) {
            if (socket != null) {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                long remaining = MAX_HEADER_TIME_MS - elapsed;
                if (remaining <= 0) throw new SocketTimeoutException("HTTP request header timeout");
                int timeout = (int) Math.max(1, configuredTimeout > 0
                        ? Math.min(configuredTimeout, remaining) : remaining);
                if (socket.getSoTimeout() != timeout) socket.setSoTimeout(timeout);
            }
            character = reader.read();
            if (character == -1) {
                // A player may disconnect immediately after opening a socket, especially
                // during a rapid item switch. An incomplete header is not a valid request.
                throw new EOFException("Client closed connection before completing request headers");
            }
            if (stringRequest.length() >= MAX_REQUEST_CHARS) {
                throw new IOException("HTTP request headers exceed the size limit");
            }
            stringRequest.append((char) character);
            if (character == '\n') {
                if (lineEmpty) {
                    break;
                }
                lineEmpty = true;
            } else if (character != '\r') {
                lineEmpty = false;
            }
        }
        try {
            return new GetRequest(stringRequest.toString());
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid HTTP request", e);
        }
    }

    private String findUri(String request) {
        Matcher matcher = URL_PATTERN.matcher(request);
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new IllegalArgumentException("Invalid HTTP request: URL not found");
    }

    @Override
    public String toString() {
        return "GetRequest{" +
                "rangeOffset=" + rangeOffset +
                ", partial=" + partial +
                ", uri='" + uri + '\'' +
                '}';
    }
}
