package top.jessi.videoplayer.cache.file;

import android.util.AtomicFile;

import top.jessi.videoplayer.cache.Cache;
import top.jessi.videoplayer.cache.ProxyCacheException;
import top.jessi.videoplayer.cache.internal.Logger;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * {@link Cache} that uses file for storing data.
 * <p>
 * 支持<b>离散区间缓存</b>：除了从 0 开始顺序下载的连续前缀外，还能把文件末尾的
 * 一段（如 MP4 的 moov）写入缓存。这样播放器起播按 Range 请求 moov 时可以直接命中，
 * 不必回源——这是"预加载秒播"的关键。
 * <p>
 * 区间状态通过同名的 {@code .meta} 旁文件持久化，进程重启后仍能识别已缓存的区间。
 *
 * @author Alexey Danilov (danikula@gmail.com).
 */
public class FileCache implements Cache {

    private static final String TEMP_POSTFIX = ".download";
    private static final String META_POSTFIX = ".meta";

    private final DiskUsage diskUsage;
    public File file;
    private RandomAccessFile dataFile;

    /**
     * 从 0 开始的连续缓存长度。
     * <p>顺序下载（预加载 / 边播边存）只扩展这一段；离散写入不影响它。
     * <p>是 {@link #available()} 的返回值，也是"缓存够不够本次请求"的判断基准。
     */
    private long contiguousLength;

    /**
     * 连续前缀之外的离散缓存区间，按起始偏移排序且互不重叠。
     */
    private final List<CacheRange> sparseRanges = new ArrayList<>();

    /** 两次 lastAccess 刷新之间的最小间隔，避免在热路径上频繁做磁盘 IO。 */
    private static final long LAST_ACCESS_UPDATE_INTERVAL_MS = 60_000L;
    private long mLastAccessUpdateTime;
    private static final long META_SAVE_INTERVAL_BYTES = 1024 * 1024;
    private long mUnsavedBytes;

    public FileCache(File file) throws ProxyCacheException {
        this(file, new UnlimitedDiskUsage());
    }

    public FileCache(File file, DiskUsage diskUsage) throws ProxyCacheException {
        try {
            if (diskUsage == null) {
                throw new NullPointerException();
            }
            this.diskUsage = diskUsage;
            File directory = file.getParentFile();
            Files.makeDir(directory);
            synchronized (diskUsage) {
                boolean completed = file.exists();
                this.file = completed ? file : new File(file.getParentFile(), file.getName() + TEMP_POSTFIX);
                this.dataFile = new RandomAccessFile(this.file, completed ? "r" : "rw");
                loadMeta();
                diskUsage.markActive(this.file);
            }
        } catch (IOException e) {
            throw new ProxyCacheException("Error using file " + file + " as disc cache", e);
        }
    }

    /**
     * 从旁文件恢复区间状态。
     * <p>旁文件不存在时退化为"整个文件都是连续前缀"——这对未启用离散缓存的旧缓存是正确的。
     */
    private void loadMeta() {
        File metaFile = metaFile();
        AtomicFile atomicMeta = new AtomicFile(metaFile);
        if (!metaFile.exists() && !new File(metaFile.getPath() + ".bak").exists()) {
            // 临时文件缺少旁文件时无法判断是否含稀疏空洞；从头续拉保证不会命中空洞数据。
            contiguousLength = isTempFile(file) ? 0 : file.length();
            return;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(atomicMeta.openRead(), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3) {
                    long loadedContiguousLength = Long.parseLong(parts[0]);
                    if (loadedContiguousLength < 0 || loadedContiguousLength > file.length()) {
                        throw new IllegalArgumentException("Invalid contiguous cache length");
                    }
                    contiguousLength = loadedContiguousLength;
                    long tailOffset = Long.parseLong(parts[1]);
                    long tailLength = Long.parseLong(parts[2]);
                    if (tailOffset >= 0 && tailLength > 0 && tailOffset <= file.length()
                            && tailLength <= file.length() - tailOffset) {
                        sparseRanges.add(new CacheRange(tailOffset, tailOffset + tailLength));
                    }
                    // 新格式在前三个字段后按 offset/length 成对保存更多区间。
                    for (int i = 3; i + 1 < parts.length; i += 2) {
                        long start = Long.parseLong(parts[i]);
                        long rangeLength = Long.parseLong(parts[i + 1]);
                        long end = start + rangeLength;
                        if (start >= 0 && rangeLength > 0 && start <= file.length()
                                && rangeLength <= file.length() - start) {
                            sparseRanges.add(new CacheRange(start, end));
                        }
                    }
                    normalizeRanges();
                    return;
                }
            }
        } catch (Exception ignored) {
            // 临时文件的区间元数据损坏时不能把稀疏空洞误认为有效缓存。
        }
        contiguousLength = isTempFile(file) ? 0 : file.length();
        sparseRanges.clear();
    }

    private void saveMeta() {
        AtomicFile atomicMeta = new AtomicFile(metaFile());
        FileOutputStream stream = null;
        try {
            // 元数据不能先于其对应的数据落盘，否则异常退出后可能误命中未写入的区间。
            dataFile.getFD().sync();
            stream = atomicMeta.startWrite();
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8));
            writer.write(contiguousLength + " -1 0");
            for (CacheRange range : sparseRanges) {
                writer.write(" " + range.start + " " + (range.end - range.start));
            }
            writer.flush();
            atomicMeta.finishWrite(stream);
            mUnsavedBytes = 0;
        } catch (IOException e) {
            if (stream != null) atomicMeta.failWrite(stream);
            Logger.warn("Error saving cache metadata: " + e.getMessage());
        }
    }

    private File metaFile() {
        return new File(file.getParentFile(), file.getName() + META_POSTFIX);
    }

    @Override
    public synchronized long available() throws ProxyCacheException {
        return contiguousLength;
    }

    @Override
    public synchronized int read(byte[] buffer, long offset, int length) throws ProxyCacheException {
        try {
            dataFile.seek(offset);
            int read = dataFile.read(buffer, 0, length);
            updateLastAccess();
            return read;
        } catch (IOException e) {
            String format = "Error reading %d bytes with offset %d from file[%d bytes] to buffer[%d bytes]";
            throw new ProxyCacheException(String.format(format, length, offset, available(), buffer.length), e);
        }
    }

    @Override
    public synchronized void append(byte[] data, int length) throws ProxyCacheException {
        // 顺序追加等价于在连续前缀末尾写入；isCompleted 检查在 appendAt 内
        appendAt(contiguousLength, data, length);
    }

    /**
     * 在指定偏移写入数据。
     * <p>{@code offset == contiguousLength} 时扩展连续前缀；{@code offset > contiguousLength}
     * 时记录为离散区间（并合并相邻区间）；{@code offset < contiguousLength} 时视为重叠写入，忽略。
     */
    @Override
    public synchronized void appendAt(long offset, byte[] data, int length) throws ProxyCacheException {
        try {
            if (isCompleted()) {
                throw new ProxyCacheException("Error append cache: cache file " + file + " is completed!");
            }
            if (offset < 0 || offset > Long.MAX_VALUE - length) {
                throw new ProxyCacheException("Error append cache: invalid offset " + offset);
            }
            if (length < 0 || length > data.length) {
                throw new ProxyCacheException("Error append cache: invalid length " + length);
            }
            if (length == 0) {
                return;
            }
            dataFile.seek(offset);
            dataFile.write(data, 0, length);
            updateContiguous(offset, length);
            mUnsavedBytes += length;
            if (mUnsavedBytes >= META_SAVE_INTERVAL_BYTES) {
                saveMeta();
            }
            updateLastAccess();
        } catch (IOException e) {
            throw new ProxyCacheException("Error writing " + length + " bytes at " + offset + " to " + file, e);
        }
    }

    private void updateContiguous(long offset, int length) {
        long end = offset + length;
        if (offset <= contiguousLength) {
            contiguousLength = Math.max(contiguousLength, end);
        } else {
            sparseRanges.add(new CacheRange(offset, end));
        }
        normalizeRanges();
    }

    /**
     * 判断 {@code [offset, offset + length)} 是否完全落在已缓存的区间内。
     */
    @Override
    public synchronized boolean isCached(long offset, long length) throws ProxyCacheException {
        if (offset < 0 || length < 0) {
            return false;
        }
        if (offset > Long.MAX_VALUE - length) {
            return false;
        }
        long end = offset + length;
        if (end <= contiguousLength) {
            return true;
        }
        for (CacheRange range : sparseRanges) {
            if (offset < range.start) {
                return false;
            }
            if (offset >= range.start && end <= range.end) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized long cachedBytes(long offset, long maxLength) {
        if (offset < 0 || maxLength <= 0) return 0;
        if (offset < contiguousLength) {
            return Math.min(maxLength, contiguousLength - offset);
        }
        for (CacheRange range : sparseRanges) {
            if (offset < range.start) break;
            if (offset < range.end) return Math.min(maxLength, range.end - offset);
        }
        return 0;
    }

    @Override
    public synchronized void close() throws ProxyCacheException {
        try {
            if (mUnsavedBytes > 0 && isTempFile(file)) {
                saveMeta();
            }
            dataFile.close();
            diskUsage.markInactive(file);
            diskUsage.touch(file);
        } catch (IOException e) {
            throw new ProxyCacheException("Error closing file " + file, e);
        }
    }

    /**
     * 刷新访问时间，让 LRU 能正确识别"最近被使用过"的文件。
     * <p>做了节流：调用频率远高于此时间间隔时直接返回，避免每读一个缓冲块
     * 就触发一次磁盘 IO 和全量 trim。
     */
    private void updateLastAccess() {
        long now = System.currentTimeMillis();
        if (now - mLastAccessUpdateTime < LAST_ACCESS_UPDATE_INTERVAL_MS) {
            return;
        }
        mLastAccessUpdateTime = now;
        try {
            diskUsage.touch(file);
        } catch (IOException e) {
            Logger.warn("Error updating cache last access: " + e.getMessage());
        }
    }

    @Override
    public synchronized void complete() throws ProxyCacheException {
        synchronized (diskUsage) {
            completeLocked();
        }
    }

    private void completeLocked() throws ProxyCacheException {
        if (isCompleted()) {
            return;
        }

        File tempMetaFile = metaFile();
        try {
            // 稀疏文件可能保留超过有效连续区间的旧尾部，完成文件不能包含这些字节。
            dataFile.setLength(contiguousLength);
        } catch (IOException e) {
            throw new ProxyCacheException("Error truncating completed cache " + file, e);
        }
        close();
        String fileName = file.getName().substring(0, file.getName().length() - TEMP_POSTFIX.length());
        File completedFile = new File(file.getParentFile(), fileName);
        boolean renamed = file.renameTo(completedFile);
        if (!renamed) {
            throw new ProxyCacheException("Error renaming file " + file + " to " + completedFile + " for completion!");
        }
        file = completedFile;
        try {
            dataFile = new RandomAccessFile(file, "r");
            diskUsage.markActive(file);
            diskUsage.touch(file);
        } catch (IOException e) {
            throw new ProxyCacheException("Error opening " + file + " as disc cache", e);
        }
        // 完成后整个文件都是连续的，离散区间不再需要
        contiguousLength = file.length();
        sparseRanges.clear();
        if (tempMetaFile.exists()) {
            // 完成文件整体连续，不再需要临时下载阶段的旁文件。
            tempMetaFile.delete();
        }
        File backupMetaFile = new File(tempMetaFile.getPath() + ".bak");
        if (backupMetaFile.exists()) {
            backupMetaFile.delete();
        }
        File pendingMetaFile = new File(tempMetaFile.getPath() + ".new");
        if (pendingMetaFile.exists()) {
            pendingMetaFile.delete();
        }
    }

    /**
     * 合并重叠/相邻区间，并把与连续前缀相连的区间吸收到前缀中。
     */
    private void normalizeRanges() {
        if (sparseRanges.isEmpty()) {
            return;
        }
        Collections.sort(sparseRanges, new Comparator<CacheRange>() {
            @Override
            public int compare(CacheRange left, CacheRange right) {
                return Long.compare(left.start, right.start);
            }
        });
        List<CacheRange> merged = new ArrayList<>(sparseRanges.size());
        for (CacheRange range : sparseRanges) {
            if (range.end <= contiguousLength) {
                continue;
            }
            if (range.start <= contiguousLength) {
                contiguousLength = Math.max(contiguousLength, range.end);
                continue;
            }
            if (merged.isEmpty() || range.start > merged.get(merged.size() - 1).end) {
                merged.add(new CacheRange(range.start, range.end));
            } else {
                CacheRange previous = merged.get(merged.size() - 1);
                previous.end = Math.max(previous.end, range.end);
            }
        }
        sparseRanges.clear();
        sparseRanges.addAll(merged);
    }

    private static final class CacheRange {
        private final long start;
        private long end;

        private CacheRange(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }

    @Override
    public synchronized boolean isCompleted() {
        return !isTempFile(file);
    }

    /**
     * Returns file to be used fo caching. It may as original file passed in constructor as some temp file for not completed cache.
     *
     * @return file for caching.
     */
    public File getFile() {
        return file;
    }

    private boolean isTempFile(File file) {
        return file.getName().endsWith(TEMP_POSTFIX);
    }

}
