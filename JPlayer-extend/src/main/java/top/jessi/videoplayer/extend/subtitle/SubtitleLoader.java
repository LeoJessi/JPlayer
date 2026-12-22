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

import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import top.jessi.videoplayer.extend.subtitle.exception.FatalParsingException;
import top.jessi.videoplayer.extend.subtitle.format.FormatASS;
import top.jessi.videoplayer.extend.subtitle.format.FormatSRT;
import top.jessi.videoplayer.extend.subtitle.format.FormatSTL;
import top.jessi.videoplayer.extend.subtitle.format.FormatTTML;
import top.jessi.videoplayer.extend.subtitle.format.TimedTextFileFormat;
import top.jessi.videoplayer.extend.subtitle.model.TimedTextObject;
import top.jessi.videoplayer.extend.subtitle.runtime.AppTaskExecutor;

import org.mozilla.universalchardet.UniversalDetector;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;

/**
 * @author AveryZhong.
 */
public class SubtitleLoader {
    private static final String TAG = SubtitleLoader.class.getSimpleName();
    private static final int MAX_SUBTITLE_BYTES = 8 * 1024 * 1024;

    private SubtitleLoader() {
        throw new AssertionError("No instance for you.");
    }

    public static void loadSubtitle(final String path, final Callback callback) {
        if (TextUtils.isEmpty(path)) {
            return;
        }
        if (path.startsWith("http://")
                || path.startsWith("https://")) {
            loadFromRemoteAsync(path, callback);
        } else {
            loadFromLocalAsync(path, callback);
        }
    }

    private static void loadFromRemoteAsync(final String remoteSubtitlePath,
                                            final Callback callback) {
        AppTaskExecutor.deskIO().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final SubtitleLoadSuccessResult subtitleLoadSuccessResult = loadFromRemote(remoteSubtitlePath);
                    if (callback != null) {
                        AppTaskExecutor.mainThread().execute(new Runnable() {
                            @Override
                            public void run() {
                                callback.onSuccess(subtitleLoadSuccessResult);
                            }
                        });
                    }

                } catch (final Exception e) {
                    e.printStackTrace();
                    if (callback != null) {
                        AppTaskExecutor.mainThread().execute(new Runnable() {
                            @Override
                            public void run() {
                                callback.onError(e);
                            }
                        });
                    }

                }
            }
        });
    }

    private static void loadFromLocalAsync(final String localSubtitlePath,
                                           final Callback callback) {
        AppTaskExecutor.deskIO().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final SubtitleLoadSuccessResult subtitleLoadSuccessResult = loadFromLocal(localSubtitlePath);
                    if (callback != null) {
                        AppTaskExecutor.mainThread().execute(new Runnable() {
                            @Override
                            public void run() {
                                callback.onSuccess(subtitleLoadSuccessResult);
                            }
                        });
                    }

                } catch (final Exception e) {
                    e.printStackTrace();
                    if (callback != null) {
                        AppTaskExecutor.mainThread().execute(new Runnable() {
                            @Override
                            public void run() {
                                callback.onError(e);
                            }
                        });
                    }

                }
            }
        });
    }

    public SubtitleLoadSuccessResult loadSubtitle(String path) {
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        try {
            if (path.startsWith("http://")
                    || path.startsWith("https://")) {
                return loadFromRemote(path);
            } else {
                return loadFromLocal(path);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    private static SubtitleLoadSuccessResult loadFromRemote(final String remoteSubtitlePath)
            throws IOException, FatalParsingException, Exception {
        String referer = "";
        if (remoteSubtitlePath.contains("alicloud") || remoteSubtitlePath.contains("aliyundrive")) {
            referer = "https://www.aliyundrive.com/";
        } else if (remoteSubtitlePath.contains("assrt.net")) {
            referer = "https://secure.assrt.net/";
        }
        String ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/94.0" +
                ".4606.54 Safari/537.36";
        byte[] bytes;
        String contentDispostion;
        URL requestUrl = new URL(remoteSubtitlePath);
        int redirects = 0;
        while (true) {
            String scheme = requestUrl.getProtocol();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IOException("Unsupported subtitle URL scheme: " + scheme);
            }
            HttpURLConnection connection = (HttpURLConnection) requestUrl.openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Referer", referer);
            connection.setRequestProperty("User-Agent", ua);
            try {
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (TextUtils.isEmpty(location) || ++redirects > 5) {
                        throw new IOException("Invalid or excessive subtitle redirects");
                    }
                    requestUrl = new URL(requestUrl, location);
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new IOException("Subtitle request failed: HTTP " + status);
                }
                contentDispostion = connection.getHeaderField("Content-Disposition");
                if (contentDispostion == null) contentDispostion = "";
                if (connection.getContentLength() > MAX_SUBTITLE_BYTES) {
                    throw new IOException("Subtitle exceeds size limit");
                }
                try (InputStream input = connection.getInputStream()) {
                    bytes = readLimited(input);
                }
                break;
            } finally {
                connection.disconnect();
            }
        }
        String filename = "";
        String[] cd = contentDispostion.split(";");
        if (cd.length > 1) {
            String filenameInfo = cd[1];
            filenameInfo = filenameInfo.trim();
            if (filenameInfo.startsWith("filename=")) {
                filename = filenameInfo.replace("filename=", "");
                filename = filename.replace("\"", "");
            } else if (filenameInfo.startsWith("filename*=")) {
                filename = filenameInfo.substring(filenameInfo.lastIndexOf("''") + 2);
            }
            filename = filename.trim();
            filename = URLDecoder.decode(filename, "UTF-8");
        }
        String filePath = filename;
        if (filename == null || filename.length() < 1) {
            Uri uri = Uri.parse(remoteSubtitlePath);
            filePath = uri.getPath();
        }
        SubtitleLoadSuccessResult subtitleLoadSuccessResult = new SubtitleLoadSuccessResult();
        subtitleLoadSuccessResult.timedTextObject = loadAndParse(bytes, filePath, subtitleLoadSuccessResult);
        prepareIndex(subtitleLoadSuccessResult);
        subtitleLoadSuccessResult.fileName = TextUtils.isEmpty(filename) && !TextUtils.isEmpty(filePath)
                ? filePath.substring(filePath.lastIndexOf('/') + 1) : filename;
        subtitleLoadSuccessResult.bytes = bytes;
        subtitleLoadSuccessResult.subtitlePath = remoteSubtitlePath;
        return subtitleLoadSuccessResult;
    }

    private static SubtitleLoadSuccessResult loadFromLocal(final String localSubtitlePath)
            throws IOException, FatalParsingException {
        Log.d(TAG, "parseLocal: localSubtitlePath = " + localSubtitlePath);
        File file = new File(localSubtitlePath);
        if (!file.exists()) {
            Log.d(TAG, "parseLocal: localSubtitlePath = " + localSubtitlePath + " file not exsits");
            throw new IOException("Subtitle file does not exist");
        }
        byte[] bytes;
        try (InputStream input = new FileInputStream(file)) {
            bytes = readLimited(input);
        }
        String filePath = file.getPath();
        SubtitleLoadSuccessResult subtitleLoadSuccessResult = new SubtitleLoadSuccessResult();
        subtitleLoadSuccessResult.timedTextObject = loadAndParse(bytes, filePath, null);
        prepareIndex(subtitleLoadSuccessResult);
        String fileName = filePath == null ? "" : filePath.substring(filePath.lastIndexOf("/") + 1);
        subtitleLoadSuccessResult.fileName = fileName;
        subtitleLoadSuccessResult.subtitlePath = localSubtitlePath;
        return subtitleLoadSuccessResult;
    }

    private static byte[] readLimited(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int count;
        while ((count = input.read(chunk)) != -1) {
            if (count > MAX_SUBTITLE_BYTES - output.size()) throw new IOException("Subtitle exceeds size limit");
            output.write(chunk, 0, count);
        }
        return output.toByteArray();
    }

    private static TimedTextObject loadAndParse(final byte[] data, final String filePath,
                                                 SubtitleLoadSuccessResult remoteResult)
            throws IOException, FatalParsingException {
        String fileName = filePath == null ? "" : filePath.substring(filePath.lastIndexOf("/") + 1);
        String ext = "";
        if (fileName.lastIndexOf(".") > 0) {
            ext = fileName.substring(fileName.lastIndexOf("."));
        }
        Log.d(TAG, "parse: name = " + fileName + ", ext = " + ext);
        if (".stl".equalsIgnoreCase(ext)) {
            return new FormatSTL().parseFile(fileName, new ByteArrayInputStream(data));
        }
        String content = decodeText(data);
        if (remoteResult != null) remoteResult.content = content;
        String normalizedText = content.replaceFirst("(?i)^(<\\?xml[^>]*encoding\\s*=\\s*['\"])[^'\"]+", "$1UTF-8");
        if (".ttml".equalsIgnoreCase(ext) && data.length > 2 * 1024 * 1024) {
            throw new IOException("TTML subtitle exceeds size limit");
        }
        checkTextLimits(normalizedText);
        byte[] normalized = normalizedText.getBytes("UTF-8");
        try (InputStream newInputStream = new ByteArrayInputStream(normalized)) {
            if (".srt".equalsIgnoreCase(ext)) {
                return new FormatSRT().parseFile(fileName, newInputStream);
            } else if (".ass".equalsIgnoreCase(ext) || ".ssa".equalsIgnoreCase(ext)) {
                return new FormatASS().parseFile(fileName, newInputStream);
            } else if (".ttml".equalsIgnoreCase(ext)) {
                return new FormatTTML().parseFile(fileName, newInputStream);
            }
        }
        TimedTextFileFormat[] arr = {new FormatSRT(), new FormatASS(), new FormatTTML(), new FormatSTL()};
        for (TimedTextFileFormat oneFormat : arr) {
            if (oneFormat instanceof FormatTTML && data.length > 2 * 1024 * 1024) continue;
            try (InputStream candidate = new ByteArrayInputStream(oneFormat instanceof FormatSTL ? data : normalized)) {
                TimedTextObject obj = oneFormat.parseFile(fileName, candidate);
                if (obj != null && obj.captions != null && !obj.captions.isEmpty()) return obj;
            } catch (Exception e) {
                continue;
            }
        }
        throw new IOException("Unsupported or invalid subtitle format");
    }

    private static void prepareIndex(SubtitleLoadSuccessResult result) throws IOException {
        if (result.timedTextObject == null || result.timedTextObject.captions == null) {
            throw new IOException("Subtitle parsing produced no data");
        }
        result.index = new SubtitleIndex(result.timedTextObject.captions);
        if (result.index.subtitles.isEmpty()) throw new IOException("Subtitle contains no valid cues");
    }

    private static void checkTextLimits(String text) throws IOException {
        int lineLength = 0;
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                lineLength = 0;
                if (++lines > 200000) throw new IOException("Subtitle has too many lines");
            } else if (++lineLength > 65536) {
                throw new IOException("Subtitle line exceeds size limit");
            }
        }
    }

    private static String decodeText(byte[] data) throws IOException {
        UniversalDetector detector = new UniversalDetector(null);
        detector.handleData(data, 0, data.length);
        detector.dataEnd();
        String encoding = detector.getDetectedCharset();
        StringBuilder text = new StringBuilder();
        try (UnicodeReader reader = new UnicodeReader(new ByteArrayInputStream(data), encoding == null ? "UTF-8" : encoding)) {
            char[] chars = new char[4096];
            int read;
            while ((read = reader.read(chars)) != -1) text.append(chars, 0, read);
        }
        return text.toString();
    }

    public interface Callback {
        void onSuccess(SubtitleLoadSuccessResult SubtitleLoadSuccessResult);

        void onError(Exception exception);
    }
}
