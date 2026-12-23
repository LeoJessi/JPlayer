package top.jessi.videoplayer.cache.internal;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.HashSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Session-scoped cancellation state. Callers serialize all access. */
public final class BlockedUrlStore {
    private static final int MEMORY_LIMIT = 256;
    private static final int LOOKUP_CACHE_LIMIT = 256;
    private static final long SPILL_RETRY_DELAY_MS = 60_000L;
    private static final Object LOCK_REGISTRY_LOCK = new Object();
    private static final Set<String> ACTIVE_LOCKS = new HashSet<>();
    private final File directory;
    private final Set<String> memory = new HashSet<>();
    private final Map<String, Boolean> lookupCache = new LinkedHashMap<String, Boolean>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > LOOKUP_CACHE_LIMIT;
        }
    };
    private SQLiteDatabase database;
    private File databaseFile;
    private File lockFile;
    private RandomAccessFile lockHandle;
    private FileLock sessionLock;
    private long nextSpillRetryAt;
    private boolean failClosed;

    public BlockedUrlStore(File cacheRoot) {
        directory = new File(cacheRoot, ".request-state");
    }

    public void addAll(Collection<String> urls) {
        if (failClosed) return;
        if (database == null) {
            for (String url : urls) if (url != null && !url.isEmpty()) memory.add(url);
            if (memory.size() > MEMORY_LIMIT && SystemClock.elapsedRealtime() >= nextSpillRetryAt) spill();
            return;
        }
        try {
            database.beginTransaction();
            try {
                for (String url : urls) {
                    if (url != null && !url.isEmpty()) {
                        database.execSQL("INSERT OR IGNORE INTO blocked(url) VALUES (?)", new Object[]{url});
                    }
                }
                database.setTransactionSuccessful();
            } finally {
                database.endTransaction();
            }
            lookupCache.clear();
        } catch (RuntimeException e) {
            recoverToMemory(e);
            if (!failClosed) {
                for (String url : urls) if (url != null && !url.isEmpty()) memory.add(url);
            }
        }
    }

    public boolean contains(String url) {
        if (failClosed) return true;
        if (database == null) return memory.contains(url);
        Boolean cached = lookupCache.get(url);
        if (cached != null) return cached;
        try (Cursor cursor = database.rawQuery("SELECT 1 FROM blocked WHERE url = ? LIMIT 1", new String[]{url})) {
            boolean result = cursor.moveToFirst();
            lookupCache.put(url, result);
            return result;
        } catch (RuntimeException e) {
            recoverToMemory(e);
            return failClosed || memory.contains(url);
        }
    }

    public boolean remove(String url) {
        if (failClosed) return false;
        if (database == null) return memory.remove(url);
        try {
            int count = database.delete("blocked", "url = ?", new String[]{url});
            lookupCache.put(url, false);
            return count != 0;
        } catch (RuntimeException e) {
            recoverToMemory(e);
            if (!failClosed) memory.remove(url);
            // A failed delete may already have taken effect; preserve the sequence floor.
            return !failClosed;
        }
    }

    private void spill() {
        SQLiteDatabase candidate = null;
        File file = null;
        File candidateLockFile = null;
        RandomAccessFile candidateLockHandle = null;
        FileLock candidateLock = null;
        try {
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new IOException("Cannot create request-state directory");
            }
            // Publish the database only after taking its companion lock, so another process
            // can safely remove databases left by crashed sessions without touching this one.
            candidateLockFile = File.createTempFile("blocked-", ".lock", directory);
            candidateLockHandle = new RandomAccessFile(candidateLockFile, "rw");
            candidateLock = candidateLockHandle.getChannel().lock();
            synchronized (LOCK_REGISTRY_LOCK) {
                ACTIVE_LOCKS.add(candidateLockFile.getAbsolutePath());
            }
            cleanupStaleDatabases();
            String lockPath = candidateLockFile.getPath();
            file = new File(lockPath.substring(0, lockPath.length() - 5) + ".db");
            candidate = SQLiteDatabase.openOrCreateDatabase(file, null);
            try (Cursor cursor = candidate.rawQuery("PRAGMA journal_mode=MEMORY", null)) {
                cursor.moveToFirst();
            }
            candidate.execSQL("PRAGMA synchronous=OFF");
            candidate.execSQL("PRAGMA cache_size=-256");
            candidate.execSQL("CREATE TABLE blocked (url TEXT PRIMARY KEY NOT NULL)");
            candidate.beginTransaction();
            try {
                for (String url : memory) {
                    candidate.execSQL("INSERT OR IGNORE INTO blocked(url) VALUES (?)", new Object[]{url});
                }
                candidate.setTransactionSuccessful();
            } finally {
                candidate.endTransaction();
            }
            database = candidate;
            databaseFile = file;
            lockFile = candidateLockFile;
            lockHandle = candidateLockHandle;
            sessionLock = candidateLock;
            memory.clear();
        } catch (IOException | RuntimeException e) {
            if (candidate != null) try { candidate.close(); } catch (RuntimeException ignored) { }
            deleteFiles(file);
            releaseLock(candidateLock, candidateLockHandle, candidateLockFile);
            nextSpillRetryAt = SystemClock.elapsedRealtime() + SPILL_RETRY_DELAY_MS;
            Logger.warn("Unable to move canceled URL state to temporary storage; retaining it in memory");
        }
    }

    private void recoverToMemory(RuntimeException failure) {
        Set<String> recovered = new HashSet<>();
        try (Cursor cursor = database.rawQuery("SELECT url FROM blocked", null)) {
            while (cursor.moveToNext()) recovered.add(cursor.getString(0));
            memory.addAll(recovered);
        } catch (RuntimeException e) {
            // Never accidentally reopen a canceled URL when its state cannot be read.
            failClosed = true;
        } finally {
            try { database.close(); } catch (RuntimeException ignored) { }
            database = null;
            deleteFiles(databaseFile);
            databaseFile = null;
            releaseSessionLock();
            lookupCache.clear();
            nextSpillRetryAt = SystemClock.elapsedRealtime() + SPILL_RETRY_DELAY_MS;
        }
        Logger.warn((failClosed ? "Canceled URL state unavailable; proxy requests are blocked"
                : "Canceled URL state recovered in memory after a storage error") + ": " + failure.getClass().getSimpleName());
    }

    public void close() {
        if (database != null) try { database.close(); } catch (RuntimeException ignored) { }
        database = null;
        deleteFiles(databaseFile);
        databaseFile = null;
        releaseSessionLock();
        memory.clear();
        lookupCache.clear();
        directory.delete(); // Succeeds only when no other server is using it.
    }

    private static void deleteFiles(File file) {
        if (file == null) return;
        file.delete();
        new File(file.getPath() + "-journal").delete();
        new File(file.getPath() + "-wal").delete();
        new File(file.getPath() + "-shm").delete();
    }

    private void releaseSessionLock() {
        releaseLock(sessionLock, lockHandle, lockFile);
        sessionLock = null;
        lockHandle = null;
        lockFile = null;
    }

    private static void releaseLock(FileLock lock, RandomAccessFile handle, File lockFile) {
        synchronized (LOCK_REGISTRY_LOCK) {
            try { if (lock != null) lock.release(); } catch (IOException ignored) { }
            try { if (handle != null) handle.close(); } catch (IOException ignored) { }
            if (lockFile != null) {
                ACTIVE_LOCKS.remove(lockFile.getAbsolutePath());
                lockFile.delete();
            }
        }
    }

    private void cleanupStaleDatabases() {
        File[] files = directory.listFiles((dir, name) -> name.startsWith("blocked-") && name.endsWith(".db"));
        if (files == null) return;
        for (File file : files) {
            String path = file.getPath();
            File guard = new File(path.substring(0, path.length() - 3) + ".lock");
            // An absent lock file is left alone: do not race another session's cleanup.
            if (!guard.isFile()) continue;
            synchronized (LOCK_REGISTRY_LOCK) {
                if (ACTIVE_LOCKS.contains(guard.getAbsolutePath())) continue;
                try (RandomAccessFile handle = new RandomAccessFile(guard, "rw")) {
                    FileLock lock = handle.getChannel().tryLock();
                    if (lock != null) {
                        try { deleteFiles(file); } finally { lock.release(); }
                        guard.delete();
                    }
                } catch (IOException | OverlappingFileLockException ignored) {
                    // A live session owns this file, or it cannot be safely inspected.
                }
            }
        }
    }
}
