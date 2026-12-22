package top.jessi.videoplayer.cache.internal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
    private static final Pattern RANGE_HEADER_PATTERN = Pattern.compile("[R,r]ange:[ ]?bytes=(\\d*)-");
    private static final Pattern URL_PATTERN = Pattern.compile("GET /(.*) HTTP");

    public final String uri;
    public final long rangeOffset;
    public final boolean partial;

    public GetRequest(String request) {
        checkNotNull(request);
        long offset = findRangeOffset(request);
        this.rangeOffset = Math.max(0, offset);
        this.partial = offset >= 0;
        this.uri = findUri(request);
    }

    private GetRequest(String uri, long rangeOffset, boolean partial) {
        this.uri = uri;
        this.rangeOffset = rangeOffset;
        this.partial = partial;
    }

    /**
     * 返回一个 range 起点被替换的副本，其余字段不变。
     * <p>用于代理容忍越界 Range（客户端算出的偏移超出文件末尾）时，改为从 0 返回整个文件。
     */
    GetRequest withRangeOffset(long rangeOffset) {
        return new GetRequest(this.uri, Math.max(0, rangeOffset), this.partial);
    }

    public static GetRequest read(InputStream inputStream) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8));
        StringBuilder stringRequest = new StringBuilder();
        int character;
        boolean lineEmpty = true;
        while ((character = reader.read()) != -1) {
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
        return new GetRequest(stringRequest.toString());
    }

    private long findRangeOffset(String request) {
        Matcher matcher = RANGE_HEADER_PATTERN.matcher(request);
        if (matcher.find()) {
            String rangeValue = matcher.group(1);
            return Long.parseLong(rangeValue);
        }
        return -1;
    }

    private String findUri(String request) {
        Matcher matcher = URL_PATTERN.matcher(request);
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new IllegalArgumentException("Invalid request `" + request + "`: url not found!");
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
