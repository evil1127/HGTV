// SPDX-License-Identifier: GPL-3.0-only
package hgtv.preload;

import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 预载模块：由 tools/patch.py 插进官方 APK 的三个位置调用。
 *
 *  - 取播放地址（StreamInfo stream(String id, int quality)）的入口 / 出口：
 *      streamBefore 命中已预载的那一集就直接交出地址（不再向平台要）；
 *      streamAfter 记下这一集，并在后台把这一集与后面 {@link #AHEAD} 集整集下载到磁盘。
 *  - 分段读取（Range range(long start, long end)）的入口 / 出口：
 *      rangeBefore 磁盘上已有就直接交出；rangeAfter 把播放器自己读到的字节也存下来。
 *  - 取详情（Detail detail(String seriesId)）的出口：detailAfter 记下集数列表。
 *
 * 全部通过反射按「类型」找字段与方法，不依赖混淆后的名字；任何一步出错都只会让预载停用，
 * 不会影响官方原本的播放流程（所有入口都吞掉异常并返回 null）。
 */
public final class Hooks {
    private static final String TAG = "HGTV";
    private static final int AHEAD = 2;
    /** 播放器最近这么久内还在向网络要数据，就算它忙，预载先让路。 */
    private static final long PLAYER_BUSY_MS = 4_000L;
    /** 每下完一块歇一下，别把 CDN 打满。 */
    private static final long CHUNK_PAUSE_MS = 300L;
    private static final int CHUNK = 1024 * 1024;
    private static final long INCOMPLETE_TTL = 4 * 60_000L;
    private static final long MIN_FREE = 300L * 1024 * 1024;
    /** 没下完的那一集只在取到地址后这段时间内交出去（地址还新鲜）；更久的就让官方重取。 */
    private static final long FRESH_TTL = 120_000L;
    /** 打开剧集页时，可能会点的几集先取好地址、下好开头这么多字节。 */
    private static final int HEAD_BYTES = 2 * 1024 * 1024;

    /**
     * 预载暂时关闭（2026-10-31，以 1.2.9.1 实测）：
     *  - 1.2.9.1 的播放器不再走被挂钩的分段读取，预载以为播放器闲着，全速下载，和播放器抢同一个 CDN 连线；
     *  - 预载下载的集数 ID 与播放器实际要的对不上，从没命中过（log 里没有任何 Preload hit / served from disk）；
     *  - 官方 1.2.9.1 自己已会提前取下一集地址。
     * 改回 true 前要先解决上面两点。
     */
    private static volatile boolean enabled = false;
    private static final ThreadLocal<Boolean> INTERNAL = new ThreadLocal<>();
    private static final ThreadLocal<Object[]> STREAM_CALL = new ThreadLocal<>();
    private static final ThreadLocal<Object[]> RANGE_CALL = new ThreadLocal<>();

    private static volatile Object repository;
    private static volatile Method streamMethod;
    private static volatile Class<?> streamClass;
    private static volatile Class<?> videoClass;
    private static volatile Constructor<?> videoConstructor;
    private static volatile Field videoStreamField;
    private static volatile Field videoHttpField;
    private static volatile Object httpClient;
    private static volatile Method rangeMethod;
    private static volatile Constructor<?> rangeConstructor;
    private static volatile Field rangeBytesField;
    private static volatile Field rangeTotalField;

    /** 已知的集数列表（详情页取到的），最多留几部剧。 */
    private static final List<List<String>> SERIES = new ArrayList<>();
    /** 键：剧集 ID + ":" + 清晰度。 */
    private static final Map<String, Entry> BY_KEY = new ConcurrentHashMap<>();
    /** 键：播放地址。 */
    private static final Map<String, Entry> BY_URL = new ConcurrentHashMap<>();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hgtv-preload");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });
    private static final AtomicLong WINDOW = new AtomicLong();
    private static volatile boolean cleaned;
    private static volatile String lastId;
    private static volatile int lastQuality;
    private static volatile long lastPlayAt;
    private static volatile long lastRangeAt;
    /** 播放器最近一次真的走网络（磁盘没有）的时间。 */
    private static volatile long lastNetAt;
    /** CDN 限流（429）或连续出错时，到这个时间之前都不预载。 */
    private static volatile long pausedUntil;

    private Hooks() {}

    // ───────────────────────────── 入口：取播放地址 ─────────────────────────────

    public static Object streamBefore(Object repo, String id, int quality) {
        if (repo != null) repository = repo;   // 修补版：预载关着也要记下内容仓库（失败时清它快取的播放地址）
        if (id != null) { FETCHED_AT.put(id, System.currentTimeMillis()); if (FETCHED_AT.size() > 200) FETCHED_AT.clear(); }
        if (!Boolean.TRUE.equals(REFETCHING.get())) {
            Object[] ex = STREAM_EXTRA.get();
            STREAM_EXTRA.remove();
            Object[] call = new Object[3 + (ex == null ? 0 : ex.length)];
            call[0] = repo; call[1] = id; call[2] = quality;
            if (ex != null) System.arraycopy(ex, 0, call, 3, ex.length);
            LAST_CALL.set(call);
        }
        if (!enabled || Boolean.TRUE.equals(INTERNAL.get())) return null;
        try {
            STREAM_CALL.set(new Object[]{repo, id, quality, System.currentTimeMillis()});
            repository = repo;
            Entry e = BY_KEY.get(key(id, quality));
            lastId = id; lastQuality = quality;
            rememberWatched(id);
            if (e != null && !e.closed && e.complete()) {
                log("Preload hit " + key(id, quality));
                STREAM_CALL.remove();
                schedule(id, quality);
                return e.stream;
            }
        } catch (Throwable t) { fail("streamBefore", t); }
        return null;
    }

    public static void streamAfter(Object result) {
        if (result != null && !Boolean.TRUE.equals(REFETCHING.get())) refetchIfBad(result);
        if (!enabled || result == null || Boolean.TRUE.equals(INTERNAL.get())) return;
        try {
            Object[] call = STREAM_CALL.get();
            STREAM_CALL.remove();
            if (call == null) return;
            String id = (String) call[1];
            int quality = (Integer) call[2];
            log("Stream fetched " + key(id, quality) + " in " + (System.currentTimeMillis() - (Long) call[3]) + "ms");
            learnStream(call[0], result);
            entryFor(key(id, quality), result);
            schedule(id, quality);
        } catch (Throwable t) { fail("streamAfter", t); }
    }

    // ───────────────────────────── 入口：分段读取 ─────────────────────────────

    public static Object rangeBefore(Object video, long start, long end) {
        if (!enabled || Boolean.TRUE.equals(INTERNAL.get())) return null;
        try {
            RANGE_CALL.set(new Object[]{video, start});
            lastRangeAt = System.currentTimeMillis();
            if (videoClass == null) {
                learnVideo(video);
                // 第一次认出播放器的读取方式之前排的任务下不了：认出之后把这一轮重排一次。
                if (lastId != null) schedule(lastId, lastQuality);
            } else if (videoHttpField != null) {
                Object http = videoHttpField.get(video);
                if (http != null) httpClient = http;
            }
            String url = urlOfVideo(video);
            Entry e = url == null ? null : BY_URL.get(url);
            byte[] bytes = e == null || rangeConstructor == null ? null : e.read(start, end);
            if (bytes == null) { lastNetAt = System.currentTimeMillis(); return null; }
            if (start == 0) log("Preload served from disk " + e.key);
            return rangeConstructor.newInstance(bytes, e.total);
        } catch (Throwable t) { fail("rangeBefore", t); }
        return null;
    }

    public static void rangeAfter(Object result) {
        if (!enabled || result == null || Boolean.TRUE.equals(INTERNAL.get())) return;
        try {
            Object[] call = RANGE_CALL.get();
            RANGE_CALL.remove();
            if (call == null) return;
            learnRange(result);
            String url = urlOfVideo(call[0]);
            Entry e = url == null ? null : BY_URL.get(url);
            if (e != null) e.offer((Long) call[1], (byte[]) rangeBytesField.get(result), rangeTotalField.getLong(result));
        } catch (Throwable t) { fail("rangeAfter", t); }
    }

    // ───────────────────────────── 入口：详情（集数列表） ─────────────────────────────

    /** 取详情方法的入口：记下内容仓库（还没播过任何一集时，预热也要用它取地址）。 */
    public static void repoSeen(Object repo) {
        if (!enabled || repo == null || Boolean.TRUE.equals(INTERNAL.get())) return;
        try {
            if (repository == null) repository = repo;
            if (streamMethod == null) {
                Method found = null; int count = 0;
                for (Method m : allMethods(repo.getClass())) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length != 2 || p[0] != String.class || p[1] != int.class || Modifier.isStatic(m.getModifiers())) continue;
                    if (looksLikeStream(m.getReturnType())) { found = m; count++; }
                }
                if (count == 1) { found.setAccessible(true); streamMethod = found; streamClass = found.getReturnType(); }
            }
        } catch (Throwable t) { fail("repoSeen", t); }
    }

    private static boolean looksLikeStream(Class<?> c) {
        if (c.isPrimitive() || c.getName().startsWith("java.")) return false;
        int strings = 0, bytes = 0;
        for (Field f : allFields(c)) { if (f.getType() == String.class) strings++; if (f.getType() == byte[].class) bytes++; }
        return strings >= 1 && bytes == 1;
    }

    public static void detailAfter(Object detail) {
        if (!enabled || detail == null) return;
        try {
            for (Field f : allFields(detail.getClass())) {
                if (!List.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object value = f.get(detail);
                if (!(value instanceof List) || ((List<?>) value).isEmpty()) continue;
                List<?> list = (List<?>) value;
                boolean ids = true;
                for (Object o : list) if (!(o instanceof String) || !((String) o).matches("[0-9]{6,30}")) { ids = false; break; }
                if (!ids) continue;
                List<String> copy = new ArrayList<>();
                for (Object o : list) copy.add((String) o);
                synchronized (SERIES) {
                    SERIES.remove(copy);
                    SERIES.add(0, copy);
                    while (SERIES.size() > 6) SERIES.remove(SERIES.size() - 1);
                }
                return;
            }
        } catch (Throwable t) { fail("detailAfter", t); }
    }

    // ───────────────────────────── 后台预载 ─────────────────────────────

    /**
     * 打开剧集页时的预热：第 1 集、上次看到的那一集和它的下一集，先取好地址、下好开头。
     * 点下去时「正在获取播放地址」那段等待就省掉了。正在播放时不做（详情也可能是播放器里取的）。
     */
    private static void warm(List<String> episodes) {
        if (Boolean.TRUE.equals(INTERNAL.get()) || repository == null || streamMethod == null) return;
        long now = System.currentTimeMillis();
        // 播放中（或刚播完几分钟内）取到的详情多半是播放器自己要的，不打扰正在进行的预载。
        if (now - lastPlayAt < 180_000 || now - lastRangeAt < 60_000) return;
        final int quality = lastQuality > 0 ? lastQuality : 1080;
        final List<String> picks = new ArrayList<>();
        String watched = lastWatched(episodes);
        if (watched != null) {
            picks.add(watched);
            int i = episodes.indexOf(watched);
            if (i >= 0 && i + 1 < episodes.size()) picks.add(episodes.get(i + 1));
        }
        if (!picks.contains(episodes.get(0))) picks.add(episodes.get(0));
        final long ticket = WINDOW.incrementAndGet();
        Set<String> keep = new LinkedHashSet<>();
        for (String id : picks) keep.add(key(id, quality));
        // 同一部剧已经预载好的那几集也留着（刚看完退回剧集页时，后面几集不用重下）。
        for (String k : BY_KEY.keySet()) if (episodes.contains(k.substring(0, k.indexOf(':')))) keep.add(k);
        prune(keep);
        WORKER.execute(() -> {
            INTERNAL.set(Boolean.TRUE);
            try {
                cleanOnce();
                for (String id : picks) {
                    if (WINDOW.get() != ticket) return;
                    String k = key(id, quality);
                    Entry e = BY_KEY.get(k);
                    if (e == null || !e.servable()) {
                        long t0 = System.currentTimeMillis();
                        Object stream = fetchStream(id, quality);
                        if (stream == null) { log("Warm failed " + k); continue; }
                        e = entryFor(k, stream);
                        if (e == null) continue;
                        log("Warm prepared " + k + " in " + (System.currentTimeMillis() - t0) + "ms");
                    }
                    download(e, ticket, HEAD_BYTES);
                }
            } catch (Throwable t) {
                log("Warm stopped: " + t);
            } finally {
                INTERNAL.remove();
            }
        });
    }

    private static void prune(Set<String> keep) {
        for (Iterator<Map.Entry<String, Entry>> it = BY_KEY.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Entry> item = it.next();
            if (!keep.contains(item.getKey())) { it.remove(); BY_URL.remove(item.getValue().url); item.getValue().close(); }
        }
    }

    private static void schedule(String currentId, int quality) {
        lastPlayAt = System.currentTimeMillis();
        final List<String> window = new ArrayList<>();
        synchronized (SERIES) {
            for (List<String> list : SERIES) {
                int index = list.indexOf(currentId);
                if (index < 0) continue;
                for (int i = index + 1; i <= index + AHEAD && i < list.size(); i++) window.add(list.get(i));
                break;
            }
        }
        final long ticket = WINDOW.incrementAndGet();
        final String currentKey = key(currentId, quality);
        // 只留下当前这一集与后面几集，其余的删掉。
        Set<String> keep = new LinkedHashSet<>();
        keep.add(currentKey);
        for (String id : window) keep.add(key(id, quality));
        prune(keep);
        WORKER.execute(() -> {
            INTERNAL.set(Boolean.TRUE);
            try {
                cleanOnce();
                // 正在播的这一集不另外下载：播放器自己读到的字节 rangeAfter 会顺手存下来，
                // 再抓一遍等于对同一个文件发两倍请求，最容易被 CDN 限流（429）。
                for (String id : window) {
                    if (WINDOW.get() != ticket) return;
                    String k = key(id, quality);
                    Entry e = BY_KEY.get(k);
                    if (!waitForIdle(ticket)) return;
                    if (e == null || !e.usable()) {
                        Object stream = fetchStream(id, quality);
                        if (stream == null) { log("Preload failed " + k + ": no stream"); continue; }
                        e = entryFor(k, stream);
                        if (e == null) continue;
                        log("Preload prepared " + k);
                    }
                    if (download(e, ticket, Long.MAX_VALUE)) log("Preload complete " + k);
                    else if (System.currentTimeMillis() < pausedUntil) return;
                }
            } catch (Throwable t) {
                log("Preload stopped: " + t);
            } finally {
                INTERNAL.remove();
            }
        });
    }

    /** 等到播放器不忙、也不在限流暂停期内。返回 false 表示这一轮已作废（换集了）。 */
    private static boolean waitForIdle(long ticket) {
        try {
            while (WINDOW.get() == ticket) {
                long now = System.currentTimeMillis();
                if (now >= pausedUntil && now - lastNetAt >= PLAYER_BUSY_MS) return true;
                Thread.sleep(1_000L);
            }
        } catch (InterruptedException ignored) {}
        return false;
    }

    private static Object fetchStream(String id, int quality) {
        Object repo = repository; Method m = streamMethod;
        if (repo == null || m == null) return null;
        try { return m.invoke(repo, id, quality); }
        catch (Throwable t) { log("Preload stream error " + id + ": " + rootMessage(t)); return null; }
    }

    /** 用官方自己的分段读取把整集原始字节下载到磁盘。返回是否已完整。 */
    private static boolean download(Entry e, long ticket, long limit) {
        if (e.file == null || e.complete()) return e.complete();
        if (videoConstructor == null || httpClient == null || rangeMethod == null) return false;
        for (int attempt = 1; attempt <= 2 && !e.complete() && WINDOW.get() == ticket && !e.closed && e.filled < limit; attempt++) {
            Object video = null;
            try {
                video = newVideo(e);
                while (!e.complete() && WINDOW.get() == ticket && !e.closed && e.filled < limit) {
                    if (!waitForIdle(ticket)) return e.complete();
                    long start = e.filled;
                    long end = e.total > 0 ? Math.min(e.total, start + CHUNK) - 1 : start + 256 * 1024 - 1;
                    Object range = rangeMethod.invoke(video, start, end);
                    learnRange(range);
                    if (!e.offer(start, (byte[]) rangeBytesField.get(range), rangeTotalField.getLong(range))) break;
                    Thread.sleep(CHUNK_PAUSE_MS);
                }
            } catch (InterruptedException ie) {
                return e.complete();
            } catch (Throwable t) {
                String why = rootMessage(t);
                boolean limited = why.contains("429");
                // 被限流就整整停 2 分钟；其他错误停 30 秒，不连着重试（第二次也失败才放弃这一集）。
                pausedUntil = System.currentTimeMillis() + (limited ? 120_000L : 30_000L);
                log("Preload download error " + e.key + " attempt " + attempt + " at " + e.filled + "/" + e.total + ": " + why
                        + " → pause " + (limited ? 120 : 30) + "s");
                if (limited) return e.complete();
            } finally {
                if (video instanceof Closeable) try { ((Closeable) video).close(); } catch (Throwable ignored) {}
            }
        }
        return e.complete();
    }

    // ───────────────────────────── 反射：按类型认出官方的类 ─────────────────────────────

    private static void learnStream(Object repo, Object stream) {
        if (streamClass == null) streamClass = stream.getClass();
        if (streamMethod == null) {
            for (Method m : allMethods(repo.getClass())) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == streamClass && p.length == 2 && p[0] == String.class && p[1] == int.class
                        && !Modifier.isStatic(m.getModifiers())) {
                    m.setAccessible(true); streamMethod = m; break;
                }
            }
        }
    }

    private static void learnVideo(Object video) throws Exception {
        if (videoClass != null) return;
        Class<?> c = video.getClass();
        // 构造参数随版本会变（1.2.6：连接 + 地址；1.2.7 起又多一个「id:清晰度」字串），
        // 只要求其中有一个 StreamInfo、一个连接对象，其余的字串 / 基本型别按类型补。
        Class<?> httpType = null;
        for (Constructor<?> k : c.getDeclaredConstructors()) {
            Class<?>[] p = k.getParameterTypes();
            boolean hasStream = false; Class<?> other = null; boolean ok = true;
            for (Class<?> t : p) {
                if (streamClass != null && t == streamClass) hasStream = true;
                else if (t == String.class || t.isPrimitive()) continue;
                else if (other == null) other = t;
                else ok = false;
            }
            if (hasStream && other != null && ok) { k.setAccessible(true); videoConstructor = k; httpType = other; }
        }
        if (videoConstructor == null) throw new IllegalStateException("video constructor not found");
        for (Field f : allFields(c)) {
            if (f.getType() == streamClass) { f.setAccessible(true); videoStreamField = f; }
            if (f.getType() == httpType) { f.setAccessible(true); videoHttpField = f; }
        }
        if (videoStreamField == null || videoHttpField == null) throw new IllegalStateException("video fields not found");
        httpClient = videoHttpField.get(video);
        for (Method m : allMethods(c)) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == long.class && p[1] == long.class && m.getReturnType() != void.class
                    && !m.getReturnType().isPrimitive()) { m.setAccessible(true); rangeMethod = m; }
        }
        videoClass = c;
    }

    private static Object newVideo(Entry e) throws Exception {
        Class<?>[] p = videoConstructor.getParameterTypes();
        Object[] args = new Object[p.length];
        for (int i = 0; i < p.length; i++) {
            Class<?> t = p[i];
            if (t == streamClass) args[i] = e.stream;
            else if (t == String.class) args[i] = e.key;
            else if (t == boolean.class) args[i] = false;
            else if (t == int.class) args[i] = 0;
            else if (t == long.class) args[i] = 0L;
            else if (t.isPrimitive()) throw new IllegalStateException("unsupported constructor param " + t);
            else args[i] = httpClient;
        }
        return videoConstructor.newInstance(args);
    }

    private static void learnRange(Object range) throws Exception {
        if (rangeConstructor != null) return;
        Class<?> c = range.getClass();
        for (Field f : allFields(c)) {
            if (f.getType() == byte[].class) { f.setAccessible(true); rangeBytesField = f; }
            if (f.getType() == long.class) { f.setAccessible(true); rangeTotalField = f; }
        }
        Constructor<?> k = c.getDeclaredConstructor(byte[].class, long.class);
        k.setAccessible(true);
        rangeConstructor = k;
    }

    private static String urlOfVideo(Object video) throws Exception {
        Field f = videoStreamField;
        if (f == null) return null;
        return urlOf(f.get(video));
    }

    private static String urlOf(Object stream) throws Exception {
        if (stream == null) return null;
        for (Field f : allFields(stream.getClass())) {
            if (f.getType() != String.class) continue;
            f.setAccessible(true);
            Object v = f.get(stream);
            if (v instanceof String && (((String) v).startsWith("http://") || ((String) v).startsWith("https://"))) return (String) v;
        }
        return null;
    }

    private static Entry entryFor(String key, Object stream) throws Exception {
        String url = urlOf(stream);
        if (url == null) return null;
        Entry old = BY_KEY.get(key);
        if (old != null && old.url.equals(url)) return old;
        if (old != null) { BY_URL.remove(old.url); old.close(); }
        Entry e = new Entry(key, url, stream, newFile());
        BY_KEY.put(key, e);
        BY_URL.put(url, e);
        return e;
    }

    // ───────────────────────────── 磁盘缓存 ─────────────────────────────

    private static File cacheDir() {
        String override = System.getProperty("hgtv.preload.dir");
        if (override != null) { File d = new File(override); d.mkdirs(); return d; }
        try {
            Object app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            File base = (File) app.getClass().getMethod("getCacheDir").invoke(app);
            File dir = new File(base, "hgtv-preload");
            dir.mkdirs();
            return dir;
        } catch (Throwable t) { return null; }
    }

    private static File newFile() {
        File dir = cacheDir();
        if (dir == null || dir.getUsableSpace() < MIN_FREE) return null;
        return new File(dir, java.util.UUID.randomUUID() + ".bin");
    }

    private static void cleanOnce() {
        if (cleaned) return;
        cleaned = true;
        File dir = cacheDir();
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        Set<File> inUse = new LinkedHashSet<>();
        for (Entry e : BY_KEY.values()) if (e.file != null) inUse.add(e.file);
        for (File f : files) if (!inUse.contains(f)) f.delete();
    }

    private static final class Entry {
        final String key, url; final Object stream; final File file; final long createdAt = System.currentTimeMillis();
        volatile long total, filled; volatile boolean closed;
        private RandomAccessFile access;

        Entry(String key, String url, Object stream, File file) { this.key = key; this.url = url; this.stream = stream; this.file = file; }

        boolean complete() { return total > 0 && filled >= total; }
        boolean usable() { return !closed && (complete() || System.currentTimeMillis() - createdAt < INCOMPLETE_TTL); }
        /** 可以直接交给播放器：整集已在磁盘上，或地址取到还不久（没过期）。 */
        boolean servable() { return !closed && (complete() || System.currentTimeMillis() - createdAt < FRESH_TTL); }

        synchronized boolean offer(long start, byte[] bytes, long size) {
            if (closed || file == null || bytes == null || bytes.length == 0) return false;
            if (total == 0) total = size; else if (size != total) return false;
            long end = Math.min(total, start + bytes.length);
            if (start > filled || end <= filled) return start <= filled;
            try {
                if (access == null) access = new RandomAccessFile(file, "rw");
                access.seek(filled);
                access.write(bytes, (int) (filled - start), (int) (end - filled));
                filled = end;
                return true;
            } catch (Throwable t) { return false; }
        }

        /** 整段 [start, end] 都在磁盘上时返回这段字节，否则 null。 */
        synchronized byte[] read(long start, long end) {
            if (closed || access == null || start < 0) return null;
            long last = Math.min(end, total - 1);
            if (last < start || last >= filled) return null;
            byte[] out = new byte[(int) (last - start + 1)];
            try { access.seek(start); access.readFully(out); return out; } catch (Throwable t) { return null; }
        }

        synchronized void close() {
            closed = true;
            try { if (access != null) access.close(); } catch (Throwable ignored) {}
            if (file != null) file.delete();
        }
    }

    // ───────────────────────────── 上次看到哪一集（按剧记，存在缓存目录） ─────────────────────────────

    private static final java.util.Properties WATCHED = new java.util.Properties();
    private static volatile boolean watchedLoaded;

    private static File watchedFile() {
        File dir = cacheDir();
        return dir == null ? null : new File(dir.getParentFile(), "hgtv-preload-watched.properties");
    }

    private static synchronized void loadWatched() {
        if (watchedLoaded) return;
        watchedLoaded = true;
        File f = watchedFile();
        if (f == null || !f.exists()) return;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { WATCHED.load(in); } catch (Throwable ignored) {}
    }

    private static synchronized void rememberWatched(String id) {
        String series = null;
        synchronized (SERIES) { for (List<String> list : SERIES) if (list.contains(id)) { series = list.get(0); break; } }
        if (series == null) return;
        loadWatched();
        if (id.equals(WATCHED.getProperty(series))) return;
        WATCHED.setProperty(series, id);
        while (WATCHED.size() > 200) WATCHED.remove(WATCHED.keys().nextElement());
        File f = watchedFile();
        if (f == null) return;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) { WATCHED.store(out, null); } catch (Throwable ignored) {}
    }

    private static synchronized String lastWatched(List<String> episodes) {
        loadWatched();
        String id = WATCHED.getProperty(episodes.get(0));
        return id != null && episodes.contains(id) ? id : null;
    }

    // ═════════════════════════════ 修补版功能（2026-11）═════════════════════════════
    //  1. 启动清理：删 dns-v1.txt（作者存的 DNS）与 playback-v1 里没下完的 .tmp。
    //  2. 失败时清 DNS：播放失败（连不上 / 本地准备超时 / 缓冲停住）就清这一集用到的伺服器；
    //     同一集 3 分钟内失败 2 次就全部清。同一台 30 秒内最多清一次。
    //  3. 大陆公共 DNS 查到的结果只用 60 秒，不留到下次。
    //  4. 主线路 / 备用线路轮替：同一集重取地址时 main_url 与 backup_url_1 轮流用。
    //  5. 诊断页：电视上开一个只读网页 http://<电视IP>:18321/diag，内容是修补事件 + 本 App 的 log。

    private static final int DIAG_PORT = 18321;
    private static final int EVENT_MAX = 300;
    private static final java.util.ArrayDeque<String> EVENTS = new java.util.ArrayDeque<>();
    private static volatile File diagFile;
    private static volatile File appCacheDir;
    private static volatile String appVersion = "?";
    private static final long STARTED = System.currentTimeMillis();
    private static final java.util.concurrent.atomic.AtomicInteger DNS_CLEARS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger LINE_SWITCHES = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger FAILURES = new java.util.concurrent.atomic.AtomicInteger();

    /** 记一条修补事件：内存保留最近 300 条，同时写进 files/hgtv-fix-diag.txt（重开 App 也看得到）。 */
    static void ev(String what) {
        String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) + " " + what;
        synchronized (EVENTS) {
            EVENTS.addLast(line);
            while (EVENTS.size() > EVENT_MAX) EVENTS.removeFirst();
            File f = diagFile;
            if (f != null) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, true)) { out.write((line + "\n").getBytes("UTF-8")); } catch (Throwable ignored) {}
            }
        }
        log("[fix] " + what);
    }

    // ───────────── 1. 启动 ─────────────

    /** 插在 Application.onCreate 最前面（作者读 DNS / 播放缓存之前）。 */
    public static void onAppStart(Object app) {
        try {
            android.content.Context ctx = (android.content.Context) app;
            File cache = ctx.getCacheDir();
            appCacheDir = cache;
            File files = ctx.getFilesDir();
            File df = new File(files, "hgtv-fix-diag.txt");
            synchronized (EVENTS) {
                // 只留上次最后 300 行，避免档案越长越大
                List<String> old = new ArrayList<>();
                if (df.exists()) {
                    try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(df), "UTF-8"))) {
                        for (String l; (l = r.readLine()) != null; ) old.add(l);
                    } catch (Throwable ignored) {}
                }
                int from = Math.max(0, old.size() - EVENT_MAX);
                StringBuilder keep = new StringBuilder();
                for (int i = from; i < old.size(); i++) { EVENTS.addLast(old.get(i)); keep.append(old.get(i)).append('\n'); }
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(df, false)) { out.write(keep.toString().getBytes("UTF-8")); } catch (Throwable ignored) {}
                diagFile = df;
            }
            new File(files, "hgtv-nodes.txt").delete();   // 11-04 前的纪录被「假成功」污染（v26 记了 8 次成功），换新档重学
            Osd.init(app, files);
            nodesFile = new File(files, "hgtv-nodes-v2.txt");
            loadNodes();
            try {
                android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
                appVersion = pi.versionName + "（安装于 " + new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(new java.util.Date(pi.lastUpdateTime)) + "）";
            } catch (Throwable ignored) {}
            boolean dns = new File(cache, "dns-v1.txt").delete();
            // 作者把「播放地址（url-）、影片开头（head-）、索引（idx-）」都存在 playback-v1，重开 App 也照用。
            // 地址过期 / 节点坏掉 / 开头档坏掉时会一直卡在同一秒（#21：要清缓存才好）。启动时整个清掉。
            int pb = deleteAll(new File(cache, "playback-v1"), "");
            ev("=== App 启动 " + appVersion + "：清 DNS 档=" + dns + "，清播放暂存=" + pb + " 个");
            startDiag();
        } catch (Throwable t) { log("onAppStart failed: " + rootMessage(t)); }
    }

    /** 删掉 dir 底下「以 prefix 开头、且档名含 key」的档案。 */
    private static int deleteMatching(File dir, String prefix, String key) {
        int n = 0;
        File[] list = dir == null ? null : dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) n += deleteMatching(f, prefix, key);
            else if (f.getName().startsWith(prefix) && f.getName().contains(key) && f.delete()) n++;
        }
        return n;
    }

    /** 删掉 dir 底下档名以 prefix 开头的档案（prefix 空字串 = 全部），回传删掉几个。 */
    private static int deleteAll(File dir, String prefix) {
        int n = 0;
        File[] list = dir == null ? null : dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) n += deleteAll(f, prefix);
            else if (f.getName().startsWith(prefix) && f.delete()) n++;
        }
        return n;
    }

    private static int deleteTmp(File dir) {
        int n = 0;
        File[] list = dir == null ? null : dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) n += deleteTmp(f);
            else if (f.getName().endsWith(".tmp") && f.delete()) n++;
        }
        return n;
    }

    // ───────────── 2 / 3. DNS ─────────────

    private static volatile Object dnsInstance;
    private static volatile Method dnsPersist;
    private static final List<Map<?, ?>> DNS_MAPS = new ArrayList<>();
    private static final Map<String, Long> HOST_CLEARED = new ConcurrentHashMap<>();

    /** 插在作者 DNS 查询方法（OkHttp Dns.lookup）最前面：认出它的快取。 */
    public static void dnsSeen(Object dns) {
        if (dnsInstance != null || dns == null) return;
        try {
            Class<?> c = dns.getClass();
            synchronized (DNS_MAPS) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) || !Map.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object m = f.get(null);
                    if (m instanceof Map) DNS_MAPS.add((Map<?, ?>) m);
                }
            }
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.getParameterTypes().length != 0 || m.getReturnType() != void.class) continue;
                m.setAccessible(true); dnsPersist = m; break;
            }
            dnsInstance = dns;
        } catch (Throwable t) { log("dnsSeen failed: " + rootMessage(t)); }
    }

    /** 插在「改问大陆公共 DNS」那一支：这个结果 60 秒后丢掉，下次重新问系统 DNS。 */
    public static void dnsPublic(final String host) {
        if (host == null) return;
        ev("系统 DNS 查不到，改用大陆公共 DNS：" + host + "（60 秒后作废）");
        Thread t = new Thread(() -> {
            try { Thread.sleep(60_000L); } catch (InterruptedException ignored) {}
            dropHost(host);
        }, "hgtv-dns-expire");
        t.setDaemon(true); t.start();
    }

    private static boolean dropHost(String host) {
        boolean any = false;
        synchronized (DNS_MAPS) { for (Map<?, ?> m : DNS_MAPS) any |= m.remove(host) != null; }
        persistDns();
        return any;
    }

    private static void persistDns() {
        try { Object d = dnsInstance; Method m = dnsPersist; if (d != null && m != null) m.invoke(d); } catch (Throwable ignored) {}
    }

    static void clearHost(String host, String why) {
        if (host == null || host.isEmpty()) return;
        long now = System.currentTimeMillis();
        Long last = HOST_CLEARED.get(host);
        if (last != null && now - last < 30_000L) return;
        HOST_CLEARED.put(host, now);
        dropHost(host);
        DNS_CLEARS.incrementAndGet();
        ev("清 DNS " + host + "（" + why + "）");
    }

    static void clearAllDns(String why) {
        synchronized (DNS_MAPS) { for (Map<?, ?> m : DNS_MAPS) m.clear(); }
        File cache = appCacheDir;
        if (cache != null) new File(cache, "dns-v1.txt").delete();
        persistDns();
        DNS_CLEARS.incrementAndGet();
        ev("清全部 DNS（" + why + "）");
    }

    // ───────────── 2. 播放失败 ─────────────

    private static volatile String curFid = "";
    private static final Map<String, List<Long>> FAILS = new ConcurrentHashMap<>();
    private static volatile long lastTmpClean;

    /** 插在作者的播放失败上报（stage = playback_io / playback_prepare / playback_stall_buffer …）最前面。 */
    public static void onFailure(Throwable error, String stage) {
        try {
            if (stage != null && stage.contains("prepare") && System.currentTimeMillis() - lastSkipAt < 3_000L) {
                // 是我们自己跳过坏节点造成的「失败」：不是网络问题，不清 DNS、不算连续失败，只丢掉这集快取的地址让作者重取。
                lastSkipAt = 0;
                lastDrop = 0;
                dropCachedStreams(curPlayId);
                if (appCacheDir != null && curPlayId != null) deleteMatching(new File(appCacheDir, "playback-v1"), "url-", curPlayId);
                return;
            }
            FAILURES.incrementAndGet();
            if (stage != null && (stage.contains("stall") || stage.contains("io"))) revokeIfFresh(stage);
            String fid = curFid;
            Line line = LINES.get(fid);
            ev("播放失败 stage=" + stage + " err=" + (error == null ? "-" : rootMessage(error))
                    + " 线路=" + (line == null ? "?" : (line.usingBackup ? "备用 " : "主 ") + line.current()));
            Osd.problem(osdProblem(stage, error), "自動重試（2 秒後，主／備線路輪流）");
            if (stage != null && stage.contains("prepare")) prepareFailed(error);
            if (stage == null || !(stage.contains("io") || stage.contains("prepare") || stage.contains("stall") || stage.contains("source"))) return;
            if (line != null && line.current().contains(".")) clearHost(line.current(), stage);
            // 2. 记住哪条线路刚出事：主线路失败 → 接下来 10 分钟每集先用备用；备用失败 → 回到先用主线路。
            if (STICKY_LINE && line != null) {
                boolean was = System.currentTimeMillis() < preferBackupUntil;
                preferBackupUntil = line.usingBackup ? 0 : System.currentTimeMillis() + 10 * 60_000L;
                boolean now = System.currentTimeMillis() < preferBackupUntil;
                if (was != now) ev(now ? "主线路刚失败：接下来 10 分钟每集先用备用线路" : "备用线路也失败：改回先用主线路");
            }
            // 1. 只清「这一集」的快取地址 / 地址档，别的集（尤其背景已准备好的下一集）不动。
            String id = curPlayId;
            int dropped = dropCachedStreams(id);
            int files = 0;
            if (appCacheDir != null && id != null && !id.isEmpty()) {
                File pb = new File(appCacheDir, "playback-v1");
                files = deleteMatching(pb, "url-", id) + deleteTmp(pb);
            }
            if (dropped + files > 0) ev("只丢掉这一集（" + (id == null ? "?" : id) + "）的快取地址 " + dropped + " 个、地址档 " + files + " 个，其他集保留");
            else if (repository == null) ev("（还没认出内容仓库，记忆体里的播放地址没清到）");
            List<Long> times = FAILS.get(fid);
            if (times == null) { times = new ArrayList<>(); FAILS.put(fid, times); }
            long now = System.currentTimeMillis();
            synchronized (times) {
                times.add(now);
                for (Iterator<Long> it = times.iterator(); it.hasNext(); ) if (now - it.next() > 180_000L) it.remove();
                if (times.size() >= 2) { times.clear(); clearAllDns("同一集 3 分钟内失败 2 次"); }
            }
        } catch (Throwable t) { log("onFailure hook failed: " + rootMessage(t)); }
    }

    // ───────────── 播放缓冲（TvBufferProfile 建构子） ─────────────

    /** 至少存 90 秒（短剧约一集）。 */
    public static int bufferMin(String profile, int ms) { return Math.max(ms, 90_000); }

    public static int bufferMax(String profile, int ms) { return Math.max(ms, 120_000); }

    /** 容量 64 MB；作者判定为低阶装置（low-end）时不加，避免记忆体不足。 */
    public static int bufferBytes(String profile, int bytes) {
        return "low-end".equals(profile) ? bytes : Math.max(bytes, 64 * 1024 * 1024);
    }

    // ───────────── 自动重试（作者重试用完、显示「重试」按钮时） ─────────────

    private static final int AUTO_RETRY_MAX = 30;
    private static final long AUTO_RETRY_RESET_MS = 10 * 60_000L;
    private static android.os.Handler retryHandler;
    private static String retryId;
    private static int retryCount;
    private static long retryLast;
    private static Object phoneCard;

    /** 插在手机播放页设定错误卡片的方法最前面（null = 卡片收掉了）。 */
    public static void errorCard(Object card) { phoneCard = card; }

    /** 插在作者「显示重试提示」的方法最前面（主执行绪）。action = 按下「重试」会执行的动作。 */
    public static void autoRetry(final Object page, String message, final Object action) {
        try {
            if (!(page instanceof android.app.Activity) || action == null) return;
            long now = System.currentTimeMillis();
            String id = curPlayId;
            boolean same = id == null ? retryId == null : id.equals(retryId);
            if (!same || now - retryLast > AUTO_RETRY_RESET_MS) retryCount = 0;
            retryId = id;
            retryLast = now;
            if (retryCount >= AUTO_RETRY_MAX) { ev("自动重试已满 " + AUTO_RETRY_MAX + " 轮，停下来等人按"); return; }
            // 前 5 轮等 2 秒，之后等 10 秒，别一直敲平台
            final long wait = retryCount < 5 ? 2_000L : 10_000L;
            if (retryHandler == null) retryHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            retryHandler.removeCallbacksAndMessages(null);
            // 等作者把提示画完，再记下「现在这个提示」，之后才分得出它还在不在
            retryHandler.post(new Runnable() {
                @Override public void run() {
                    final Object token = hintToken(page, action);
                    if (token == null) return;
                    retryHandler.postDelayed(new Runnable() {
                        @Override public void run() { fireRetry((android.app.Activity) page, action, token, this); }
                    }, wait);
                }
            });
        } catch (Throwable t) { log("autoRetry failed: " + rootMessage(t)); }
    }

    private static void fireRetry(android.app.Activity page, Object action, Object token, Runnable self) {
        try {
            // 使用者已离开、换集或自己按了重试 → 提示不在了，什么都不做
            if (page.isFinishing() || hintToken(page, action) != token) return;
            // 切到别的 App 或正开着选单：先等着，回来再试
            if (!page.hasWindowFocus()) { retryHandler.postDelayed(self, 2_000L); return; }
            for (Class<?> i : action.getClass().getInterfaces()) {
                for (Method m : i.getMethods()) {
                    if (m.getParameterTypes().length != 0) continue;
                    retryCount++;
                    retryLast = System.currentTimeMillis();
                    ev("自动重试第 " + retryCount + " 轮（不用手动按）");
                    m.setAccessible(true);
                    m.invoke(action);
                    return;
                }
            }
        } catch (Throwable t) { log("fireRetry failed: " + rootMessage(t)); }
    }

    /** 画面上目前这个提示的代表物：电视版是播放页记着的重试动作，手机版是错误卡片。提示不在了就是 null。 */
    private static Object hintToken(Object page, Object action) {
        try {
            if (page.getClass().getName().contains(".phone.")) return phoneCard;
            for (Field f : page.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !f.getType().isInterface() || !f.getType().isInstance(action)) continue;
                f.setAccessible(true);
                if (f.get(page) == action) return action;
            }
        } catch (Throwable t) { log("hintToken failed: " + rootMessage(t)); }
        return null;
    }

    /** 播放失败 → 画面提示的「问题」文字（繁体）。 */
    private static String osdProblem(String stage, Throwable error) {
        String m = error == null ? "" : rootMessage(error);
        if (m.contains("ModelBlank") || m.contains("空响应")) return "紅果暫時不給播放地址（空回應）";
        if (m.contains("403") || m.contains("Expired")) return "播放地址過期";
        String s = stage == null ? "" : stage;
        if (s.contains("stall_buffer")) return "播放中卡住（10 秒沒載入）";
        if (s.contains("stall_frame")) return "畫面停住了";
        if (s.contains("prepare")) return "起播失敗（" + (m.contains("Timeout") || m.contains("timed out") ? "逾時" : "連線中斷") + "）";
        if (s.contains("decod")) return "解碼錯誤";
        if (s.contains("io") || s.contains("source")) return "讀取影片中斷";
        return "播放出錯（" + s + "）";
    }

    private static volatile long lastDrop;
    /** 正在起播的那一集 ID（作者「起播准备」读到的那一个，不含背景暖机）。 */
    private static volatile String curPlayId;
    /** 这个时间之前，每集第一次取地址先用备用线路。 */
    private static volatile long preferBackupUntil;
    /** 2026-11-02 实测关闭：备用线路并不比主线路稳（失败 6 次 vs 3 次），只会来回切换。改回单纯的主 / 备轮流。 */
    private static final boolean STICKY_LINE = false;
    /** 每一集最后一次向平台取到播放地址的时间（不论是起播还是背景暖机）。 */
    private static final Map<String, Long> FETCHED_AT = new ConcurrentHashMap<>();
    /** 预先取好的地址放超过这么久才要起播，就先换一个新的。 */
    // 11-02 实测：30 秒会把每一集背景暖机的地址都丢掉（暖机都在 44~48 秒前），而且新地址一样会卡 → 放宽到 5 分钟，只防真的过期。
    private static final long STALE_URL_MS = 300_000L;

    /**
     * 插在作者「起播准备」最前面（拿到这次要播的集数 ID 与「背景准备好的读取器」之后）。
     * 实测：每集第一次起播常失败、重取新地址后几秒就好 → 背景预先取的地址放久了会失效。
     * 这里：地址是 30 秒以前取的，就把它（含背景准备好的读取器）丢掉，回传 true 让作者当成没有、重新取新地址起播。
     */
    public static boolean playStarting(String id, Object pooledReader) {
        if (id == null || id.isEmpty()) return false;
        curPlayId = id;
        try {
            long now0 = System.currentTimeMillis();
            Long st = SWITCH_START.get(id);
            if (st == null || now0 - st > 10 * 60_000L) SWITCH_START.put(id, now0);
            Long t = FETCHED_AT.get(id);
            long age = t == null ? -1 : System.currentTimeMillis() - t;
            if (pooledReader != null) {
                String ph = readerHost(pooledReader);
                if (isBad(ph) && !hasBytes(pooledReader)) {
                    if (pooledReader instanceof Closeable) try { ((Closeable) pooledReader).close(); } catch (Throwable ignored) {}
                    lastDrop = 0;
                    int dropped = dropCachedStreams(id);
                    ev("背景准备的读取器连的是坏节点 " + ph + "，丢掉重取（快取地址 " + dropped + " 个）");
                    return true;
                }
            }
            if (age < STALE_URL_MS) {
                if (pooledReader != null) { recordWait(id, true); provisionalOk(readerHost(pooledReader)); }
                return false;
            }
            lastDrop = 0;
            int dropped = dropCachedStreams(id);
            int files = appCacheDir == null ? 0 : deleteMatching(new File(appCacheDir, "playback-v1"), "url-", id);
            boolean hadReader = pooledReader != null;
            if (pooledReader instanceof Closeable) try { ((Closeable) pooledReader).close(); } catch (Throwable ignored) {}
            ev("起播前换新地址：第 " + id + " 集的地址已放 " + age / 1000 + " 秒（丢掉快取 " + dropped + " 个、地址档 " + files + " 个" + (hadReader ? "、背景读取器 1 个" : "") + "）");
            FETCHED_AT.remove(id);
            return true;
        } catch (Throwable e) { log("playStarting failed: " + rootMessage(e)); return false; }
    }
    private static volatile long lastDiskDrop;

    /** 插在作者「取播放地址 / 读快取地址」的方法最前面：记下内容仓库，失败时才清得到它快取的地址。 */
    public static void repoCapture(Object repo) {
        if (repo != null) repository = repo;
    }

    /**
     * 作者把取到的播放地址快取在内容仓库里（失效前一直重用）。缓冲卡住时作者只清连线池、用同一个地址重载，
     * 同一个坏节点就会一直卡在同一秒。这里把快取里的播放地址丢掉，逼重载时重新取（会经过 pickLine 轮替线路）。
     */
    static int dropCachedStreams(String id) {
        long now = System.currentTimeMillis();
        if (now - lastDrop < 3_000L) return 0;
        lastDrop = now;
        Object repo = repository;
        if (repo == null || id == null || id.isEmpty()) return 0;
        String prefix = id + ":";
        int n = 0;
        try {
            for (Field f : allFields(repo.getClass())) {
                if (!Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object m = f.get(repo);
                if (!(m instanceof Map)) continue;
                for (Iterator<? extends Map.Entry<?, ?>> it = ((Map<?, ?>) m).entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<?, ?> en = it.next();
                    Object k = en.getKey(), v = en.getValue();
                    if (!(k instanceof String) || !(((String) k).equals(id) || ((String) k).startsWith(prefix))) continue;
                    if (v != null && holdsStream(v.getClass())) { it.remove(); n++; }
                }
            }
        } catch (Throwable t) { log("dropCachedStreams failed: " + rootMessage(t)); }
        return n;
    }

    private static boolean holdsStream(Class<?> c) {
        if (c.getName().startsWith("java.")) return false;
        if (looksLikeStream(c)) return true;
        for (Field f : allFields(c)) if (!f.getType().isPrimitive() && !f.getType().getName().startsWith("java.") && looksLikeStream(f.getType())) return true;
        return false;
    }

    // ───────────── 6. 起播准备限时 ─────────────
    // 起播前作者会先抓影片开头（约 2 MB）。这一步原本跟一般下载共用 25 秒总时限，卡死时要等满 25 秒才放弃。
    // 只给前景起播 16 秒：超过就关掉这个读取器，作者会当成失败、重取地址（轮替线路）再来。一般播放中的下载不受影响。

    // 11-02 实测成功的起播用了 1~10 秒，12 秒太紧 → 16 秒。
    private static final long PREPARE_LIMIT_MS = 16_000L;
    private static final java.util.concurrent.ScheduledExecutorService WATCH = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hgtv-prepare-watch");
        t.setDaemon(true);
        return t;
    });

    /** 插在作者「起播准备」方法最前面。 */
    /**
     * 2026-11-02 起只挂在「前景起播」那一处（作者起播准备方法里呼叫读取器准备的地方），背景暖机不经过这里。
     * （11-01 版挂在读取器自己的准备方法上，连背景暖机一起砍，已撤掉。）
     */
    private static final boolean PREPARE_LIMIT_ON = true;

    /** 一次前景起播准备：哪个读取器、几点开始、连到哪个 CDN 节点。 */
    private static final class Prep {
        final Object reader; final long start = System.currentTimeMillis(); final String host; final String rewrittenFrom;
        volatile java.util.concurrent.ScheduledFuture<?> watch; volatile boolean done;
        Prep(Object reader, String host, String rewrittenFrom) { this.reader = reader; this.host = host; this.rewrittenFrom = rewrittenFrom; }
        String secs() { return String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - start) / 1000.0); }
    }
    private static volatile Prep curPrep;
    /** 每个 CDN 节点：{成功次数, 失败次数, 成功总毫秒, 成功最慢毫秒}（这次启动以来）。 */
    private static final Map<String, long[]> NODE_STATS = new java.util.TreeMap<>();

    private static void nodeStat(String host, boolean ok, long ms) {
        synchronized (NODE_STATS) {
            long[] s = NODE_STATS.get(host);
            if (s == null) { s = new long[4]; NODE_STATS.put(host, s); }
            if (ok) { s[0]++; s[2] += ms; if (ms > s[3]) s[3] = ms; } else s[1]++;
        }
    }

    /** 结束一次起播准备（成功 / 逾时 / 其他失败），记事件 + 节点统计。只会结算一次。 */
    private static boolean finishPrep(Prep p, String how, boolean ok) {
        if (p == null) return false;
        synchronized (p) { if (p.done) return false; p.done = true; }
        java.util.concurrent.ScheduledFuture<?> f = p.watch;
        if (f != null) f.cancel(false);
        if (curPrep == p) curPrep = null;
        nodeStat(p.host, ok, System.currentTimeMillis() - p.start);
        String via = p.rewrittenFrom == null ? "" : "（由坏节点 " + p.rewrittenFrom + " 换过来）";
        String total = "";
        if (ok) { long w = recordWait(curPlayId, false); if (w >= 0) total = String.format(java.util.Locale.US, "，这集共等 %.1f 秒", w / 1000.0); }
        ev((ok ? "起播成功" : "起播" + how) + "：节点 " + p.host + via + " 用时 " + p.secs() + " 秒" + total);
        if (ok) Osd.ok("開始播放（起播 " + p.secs() + " 秒）");
        else if (how.startsWith("超过")) Osd.problem("起播超過 " + PREPARE_LIMIT_MS / 1000 + " 秒（節點 " + Osd.host(p.host) + "）", "放棄這次，重抓地址");
        else if (how.startsWith("跳过")) Osd.problem("節點 " + Osd.host(p.host) + " 不能用", "跳過，馬上重抓地址");
        else if (how.startsWith("中断")) Osd.problem("起播被中斷（節點 " + Osd.host(p.host) + "）", "重抓地址");
        if (p.rewrittenFrom != null && !ok) {
            REWRITE_OFF.put(suffixOf(p.rewrittenFrom), System.currentTimeMillis() + BAD_MS);
            ev("换节点没成功：" + p.rewrittenFrom + " → " + p.host + "，30 分钟内这一组改成直接放弃坏节点");
        } else if (ok) {
            provisionalOk(p.host);
        } else {
            health(p.host, false);
        }
        return true;
    }

    // ───────────── 7. 坏节点：自动认出、换成同组好节点，换不了就马上放弃 ─────────────
    // 11-02 实测：v26-reading-videocdn302 起播 9 次 0 成功（每次卡满 16 秒），其他节点 9 次 8 成功、多数 2 秒内。

    private static final long BAD_MS = 30 * 60_000L;

    // ───── 暂定成功：起播后播满 30 秒没卡才算节点成功；60 秒内就卡住 → 收回、记一次失败 ─────
    // 11-04 实测：v26 起播常常 0 秒「成功」（开头在快取里），16 秒后就缓冲卡住；当成功会让它解除封锁。
    private static final long CONFIRM_MS = 30_000L, REVOKE_MS = 60_000L;
    private static final class Pending { final String host; final long at = System.currentTimeMillis(); Pending(String h) { host = h; } }
    private static volatile Pending pendingOk;

    static void provisionalOk(final String host) {
        if (host == null || "?".equals(host)) return;
        final Pending p = new Pending(host);
        Pending old = pendingOk;
        pendingOk = p;
        if (old != null && old != p && System.currentTimeMillis() - old.at >= CONFIRM_MS) health(old.host, true);
        try {
            WATCH.schedule(() -> {
                if (pendingOk != p) return;
                pendingOk = null;
                health(p.host, true);
            }, CONFIRM_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) { health(host, true); }
    }

    /** 播放中卡住时呼叫：刚起播（60 秒内）的节点收回成功、记一次失败。 */
    static void revokeIfFresh(String stage) {
        Pending p = pendingOk;
        if (p == null) return;
        long age = System.currentTimeMillis() - p.at;
        if (age >= REVOKE_MS) return;
        pendingOk = null;
        ev("收回起播成功：节点 " + p.host + " 起播 " + age / 1000 + " 秒后就卡住（" + stage + "），记一次失败");
        Osd.problem("節點 " + Osd.host(p.host) + " 起播後 " + age / 1000 + " 秒就卡住", "記一次失敗，之後避開它");
        health(p.host, false);
    }
    /** 方案 2（把坏节点网址换成同组好节点）：11-02 实测 CDN 回 403，网址签名绑主机名，关掉。 */
    private static final boolean REWRITE_ON = false;
    private static volatile long lastSkipAt;

    // ───── 取到坏节点地址：当场重取（主 / 备轮流），拿到好节点才交给作者 ─────
    private static final ThreadLocal<Object[]> LAST_CALL = new ThreadLocal<>();
    private static final ThreadLocal<Object[]> STREAM_EXTRA = new ThreadLocal<>();

    /** 1.3.x：取地址方法多了 (long 期限, 回调物件) 两个参数，插在 streamBefore 前面先记下来，当场重取时照原样带回去。 */
    public static void streamExtra(long a, Object b) {
        if (!Boolean.TRUE.equals(REFETCHING.get())) STREAM_EXTRA.set(new Object[]{a, b});
    }

    /** 1.3.5：(String, int, long, 回调, List)。 */
    public static void streamExtra(long a, Object b, Object c) {
        if (!Boolean.TRUE.equals(REFETCHING.get())) STREAM_EXTRA.set(new Object[]{a, b, c});
    }
    /** 1.3.7.1：(String, int, 播放物件, List)，没有 long 了。 */
    public static void streamExtraObj(Object a, Object b) {
        if (!Boolean.TRUE.equals(REFETCHING.get())) STREAM_EXTRA.set(new Object[]{a, b});
    }
    /** 1.3.8：(String, int, 播放物件, List, boolean)。 */
    public static void streamExtraObj(Object a, Object b, boolean c) {
        if (!Boolean.TRUE.equals(REFETCHING.get())) STREAM_EXTRA.set(new Object[]{a, b, c});
    }
    private static final ThreadLocal<Boolean> REFETCHING = new ThreadLocal<>();
    private static volatile Method fetchMethod;
    private static final int REFETCH_MAX = 5;
    private static final long REFETCH_BUDGET_MS = 8_000L;

    /** 找出「取播放地址」的方法：就是正在呼叫 streamAfter 的那一个（从呼叫堆叠认，不靠混淆后的名字）。 */
    private static Method fetchMethodOf(Object repo, Class<?> resultType) {
        Method m = fetchMethod;
        if (m != null) return m;
        StackTraceElement[] st = Thread.currentThread().getStackTrace();
        for (StackTraceElement e : st) {
            if (!e.getClassName().equals(repo.getClass().getName())) continue;
            for (Method c : allMethods(repo.getClass())) {
                Class<?>[] p = c.getParameterTypes();
                // 第 3 个参数起：1.3.x 是 (long, 物件…)，1.3.7.1 起是 (物件, List)，除了第 3 个可以是 long 以外都不能是基本型别
                boolean shape = p.length == 2 || p.length >= 4;
                // 1.3.8 起最后多一个 boolean
                for (int i = 2; shape && i < p.length; i++) if (p[i].isPrimitive() && !(i == 2 && p[i] == long.class) && !(i == p.length - 1 && i >= 4 && p[i] == boolean.class)) shape = false;
                if (c.getName().equals(e.getMethodName()) && shape && p[0] == String.class && p[1] == int.class
                        && resultType.isAssignableFrom(c.getReturnType()) && !Modifier.isStatic(c.getModifiers())) {
                    c.setAccessible(true); fetchMethod = c; return c;
                }
            }
        }
        // 1.4.1.4 起：取地址入口是静态 (仓库, String, int, 物件, List, boolean)，堆叠上是别的工具类
        for (StackTraceElement e : st) {
            Class<?> k;
            try { k = Class.forName(e.getClassName(), false, repo.getClass().getClassLoader()); } catch (Throwable t) { continue; }
            for (Method c : allMethods(k)) {
                if (!c.getName().equals(e.getMethodName()) || !Modifier.isStatic(c.getModifiers())) continue;
                Class<?>[] p = c.getParameterTypes();
                if (p.length < 3 || p[0].isPrimitive() || !p[0].isInstance(repo) || p[1] != String.class || p[2] != int.class) continue;
                if (!resultType.isAssignableFrom(c.getReturnType())) continue;
                boolean shape = true;
                for (int i = 3; shape && i < p.length; i++) if (p[i].isPrimitive() && !(i == p.length - 1 && p[i] == boolean.class)) shape = false;
                if (shape) { c.setAccessible(true); fetchMethod = c; return c; }
            }
        }
        return null;
    }

    private static void refetchIfBad(Object result) {
        try {
            String host = readerHost(result);
            firstSeen(host);
            // 1.3.5.1 起同一批地址里有好几个备用网址：先在这批里重新排序（好节点排前面、慢节点排最后），不用多打一次接口
            String moved = reorderUrls(result, host);
            if (moved != null) {
                ev("取到坏节点地址，改用同一批里的 " + moved.replace(".qznovelvod.com", "") + "（慢节点 " + host.replace(".qznovelvod.com", "") + " 排到最后，不用重抓）");
                Osd.problem("拿到慢節點 " + Osd.host(host), "改用同一批的備用網址 " + Osd.host(moved));
                Osd.ok("已換好（不用重抓）");
                return;
            }
            if (!isBad(host)) return;
            Object[] call = LAST_CALL.get();
            if (call == null || call[0] == null || call[1] == null) return;
            Method m = fetchMethodOf(call[0], result.getClass());
            if (m == null) { ev("取到坏节点 " + host + " 的地址，但找不到取地址的方法，交给作者重取"); Osd.problem("拿到慢節點 " + Osd.host(host), "無法當場重抓，交給 App 自動重試"); return; }
            long start = System.currentTimeMillis();
            StringBuilder tried = new StringBuilder(host.replace(".qznovelvod.com", ""));
            REFETCHING.set(Boolean.TRUE);
            try {
                for (int i = 1; i <= REFETCH_MAX && System.currentTimeMillis() - start < REFETCH_BUDGET_MS; i++) {
                    Object r;
                    try {
                        int np = m.getParameterTypes().length;
                        if (Modifier.isStatic(m.getModifiers())) {
                            // 静态入口：第一个参数就是仓库，call 整组照原样带回去
                            if (call.length != np) { ev("当场重取：取地址参数对不上（要 " + np + " 个，记到 " + call.length + " 个），交给作者重取"); return; }
                            r = m.invoke(null, call.clone());
                        } else {
                            if (call.length != np + 1) { ev("当场重取：取地址参数对不上（要 " + np + " 个，记到 " + (call.length - 1) + " 个），交给作者重取"); return; }
                            Object[] args = new Object[np];
                            System.arraycopy(call, 1, args, 0, np);
                            r = m.invoke(call[0], args);
                        }
                    }
                    catch (Throwable e) { ev("当场重取地址失败：" + rootMessage(e)); return; }
                    if (r == null) return;
                    String h = readerHost(r);
                    firstSeen(h);
                    tried.append(" → ").append(h.replace(".qznovelvod.com", ""));
                    if (!isBad(h)) {
                        copyFields(r, result);
                        String secs = String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - start) / 1000.0);
                        ev("取到坏节点地址，当场重取 " + i + " 次换到好节点（" + tried + "，花 " + secs + " 秒）");
                        Osd.problem("拿到慢節點 " + Osd.host(host), "當場重抓 " + i + " 次，換到 " + Osd.host(h));
                        Osd.ok("已換好（花 " + secs + " 秒）");
                        return;
                    }
                }
                ev("取到坏节点地址，当场重取 " + REFETCH_MAX + " 次都是坏节点（" + tried + "），交给作者重取");
                Osd.problem("拿到慢節點 " + Osd.host(host), "當場重抓 " + REFETCH_MAX + " 次都是慢節點，交給 App 自動重試");
            } finally { REFETCHING.remove(); }
        } catch (Throwable t) { log("refetchIfBad failed: " + rootMessage(t)); }
    }

    /**
     * 串流资讯里「主网址（String）＋ 备用网址清单（List<String>）」重新排序：
     * 不是坏节点的排前面、坏节点排最后（同一类里维持原顺序）。
     * 主网址是坏节点、而清单里有好节点 → 把好节点换成主网址，回传它的主机名；其他情况回传 null。
     */
    private static String reorderUrls(Object result, String mainHost) {
        try {
            Field mainF = null, listF = null;
            String main = null;
            List<?> alts = null;
            for (Field f : allFields(result.getClass())) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object v = f.get(result);
                if (mainF == null && v instanceof String && ((String) v).startsWith("http")) { mainF = f; main = (String) v; }
                else if (listF == null && v instanceof List && !((List<?>) v).isEmpty()) {
                    boolean urls = true;
                    for (Object o : (List<?>) v) if (!(o instanceof String) || !((String) o).startsWith("http")) { urls = false; break; }
                    if (urls) { listF = f; alts = (List<?>) v; }
                }
            }
            if (mainF == null || listF == null) return null;
            List<String> all = new ArrayList<>();
            all.add(main);
            for (Object o : alts) if (!all.contains(o)) all.add((String) o);
            List<String> good = new ArrayList<>(), bad = new ArrayList<>();
            StringBuilder seen = new StringBuilder();
            for (String u : all) {
                String h = hostOfUrl(u);
                firstSeen(h);
                if (seen.length() > 0) seen.append("、");
                seen.append(h.replace(".qznovelvod.com", ""));
                (isBad(h) ? bad : good).add(u);
            }
            if (bad.isEmpty()) return null;                       // 都是好节点，不用动
            String newMain = isBad(mainHost) && !good.isEmpty() ? good.get(0) : main;
            List<String> order = new ArrayList<>();
            for (String u : good) if (!u.equals(newMain)) order.add(u);
            for (String u : bad) if (!u.equals(newMain)) order.add(u);
            listF.set(result, order);
            if (newMain.equals(main)) {
                ev("同一批地址（" + seen + "）：慢节点排到最后");
                return null;
            }
            mainF.set(result, newMain);
            return hostOfUrl(newMain);
        } catch (Throwable t) { log("reorderUrls failed: " + rootMessage(t)); return null; }
    }

    private static String hostOfUrl(String u) {
        try { String h = new java.net.URI(u).getHost(); return h == null ? "?" : h; } catch (Throwable t) { return "?"; }
    }

    private static void copyFields(Object from, Object to) throws IllegalAccessException {
        for (Class<?> c = to.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                f.set(to, f.get(from));
            }
        }
    }
    /** 节点健康：{连续失败次数, 最后成功时间, 坏到这个时间, 累计成功次数}；存在 files/hgtv-nodes.txt，重开 App 还记得。 */
    private static final Map<String, long[]> HEALTH = new ConcurrentHashMap<>();
    /** 同组（例如 -reading-videocdn302.qznovelvod.com）换节点失败过：到这个时间前不再换。 */
    private static final Map<String, Long> REWRITE_OFF = new ConcurrentHashMap<>();
    /** 换过的网址 → 原本的坏节点。 */
    private static final Map<String, String> REWRITTEN = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > 100; }
    });
    private static final java.util.Set<String> IP_LOGGED = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static void health(String host, boolean ok) {
        if (host == null || "?".equals(host)) return;
        long now = System.currentTimeMillis();
        long[] h = HEALTH.get(host);
        if (h == null) { h = new long[4]; HEALTH.put(host, h); }
        synchronized (h) {
            if (ok) {
                if (h[2] > now) ev("节点 " + host + " 恢复正常");
                h[0] = 0; h[1] = now; h[2] = 0; h[3]++;
            } else {
                h[0]++;
                boolean recentOk = h[1] > 0 && now - h[1] < BAD_MS;
                int need = h[3] > 0 ? 3 : 2;   // 成功过的节点要连续失败 3 次才停用（减少误判），从没成功过的 2 次
                if (h[0] >= need && !recentOk && h[2] <= now) {
                    h[2] = now + BAD_MS;
                    ev("认定坏节点：" + host + "（连续失败 " + h[0] + " 次、30 分钟内没成功过）→ 接下来 30 分钟避开它");
                    Osd.action("節點 " + Osd.host(host) + " 連續失敗 " + h[0] + " 次，之後 30 分鐘避開它");
                }
            }
        }
        saveNodes();
    }

    private static long[] healthOf(String host) {
        long[] h = HEALTH.get(host);
        if (h == null) { h = new long[4]; HEALTH.put(host, h); }
        return h;
    }

    /** 中国移动的 IP（39.128.0.0/10、2409:8000::/20）。11-02 实测台湾连过去起播几乎都卡死。 */
    private static boolean chinaMobile(java.net.InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 0xff) == 39 && (b[1] & 0xff) >= 128 && (b[1] & 0xff) < 192;
        return b.length == 16 && (b[0] & 0xff) == 0x24 && (b[1] & 0xff) == 0x09 && (b[2] & 0xf0) == 0x80;
    }

    /** 节点第一次出现：记下 IP；全部是中国移动、又从没成功过 → 直接当坏节点（成功过一次就不再套这条）。 */
    private static void firstSeen(String host) {
        if (host == null || "?".equals(host) || !IP_LOGGED.add(host)) return;
        try {
            java.net.InetAddress[] all = java.net.InetAddress.getAllByName(host);
            StringBuilder b = new StringBuilder();
            boolean cm = all.length > 0;
            for (java.net.InetAddress a : all) { if (b.length() > 0) b.append(", "); b.append(a.getHostAddress()); if (!chinaMobile(a)) cm = false; }
            ev("节点 IP：" + host + " → " + b + (cm ? "（全是中国移动）" : ""));
            if (cm) {
                long[] h = healthOf(host);
                synchronized (h) {
                    if (h[3] == 0 && h[2] <= System.currentTimeMillis()) {
                        h[2] = System.currentTimeMillis() + BAD_MS;
                        ev("认定坏节点：" + host + "（全是中国移动 IP、从没成功过，台湾连过去很慢）→ 接下来 30 分钟避开它");
                    }
                }
                saveNodes();
            }
        } catch (Throwable e) { ev("节点 IP：" + host + " → 解析失败 " + rootMessage(e)); }
    }

    // ───── 换集等待时间（诊断页最上面的摘要用） ─────
    private static final Map<String, Long> SWITCH_START = new ConcurrentHashMap<>();
    /** 最近 30 次换集（这次开 App 以来，不存档）：{等了几毫秒, 是否预载直接播(1/0)}。 */
    private static final java.util.ArrayDeque<long[]> WAITS = new java.util.ArrayDeque<>();

    static long recordWait(String id, boolean preload) {
        Long st = id == null ? null : SWITCH_START.remove(id);
        if (st == null) return -1;
        long ms = Math.max(0, System.currentTimeMillis() - st);
        addWait(ms, preload);
        return ms;
    }

    private static void addWait(long ms, boolean preload) {
        synchronized (WAITS) { WAITS.addLast(new long[]{ms, preload ? 1 : 0}); while (WAITS.size() > 30) WAITS.removeFirst(); }
    }

    /** 插在作者「预载好的下一集直接接上播」那一处：这次换集不用等。 */
    public static void seamlessSwitch() {
        try {
            addWait(0, true);
            Osd.ok("下一集已接上");
            Pending p = pendingOk;   // 换到下一集了：上一集的暂定成功不再等，播够 30 秒就确认，不够就放掉
            pendingOk = null;
            if (p != null && System.currentTimeMillis() - p.at >= CONFIRM_MS) health(p.host, true);
        } catch (Throwable ignored) {}
    }

    private static String summary() {
        StringBuilder b = new StringBuilder();
        synchronized (WAITS) {
            if (WAITS.isEmpty()) b.append("这次开 App 以来还没换过集");
            else {
                int pre = 0, slow = 0, fast = 0; long sum = 0, max = 0;
                for (long[] w : WAITS) {
                    if (w[1] == 1) { pre++; fast++; continue; }
                    slow++; sum += w[0]; max = Math.max(max, w[0]); if (w[0] <= 5000) fast++;
                }
                b.append("最近 ").append(WAITS.size()).append(" 次换集：预载直接播 ").append(pre).append(" 次");
                if (slow > 0) b.append(String.format(java.util.Locale.US, "、重新起播 %d 次（平均等 %.1f 秒、最久 %.1f 秒）", slow, sum / 1000.0 / slow, max / 1000.0));
                b.append(String.format(java.util.Locale.US, "；5 秒内 %d%%", fast * 100 / WAITS.size()));
            }
        }
        StringBuilder bad = new StringBuilder();
        for (Map.Entry<String, long[]> e : HEALTH.entrySet()) if (isBad(e.getKey())) { if (bad.length() > 0) bad.append("、"); bad.append(e.getKey().replace(".qznovelvod.com", "")); }
        b.append("；避开中的坏节点：").append(bad.length() == 0 ? "无" : bad.toString());
        return b.toString();
    }

    // ───── 存档：files/hgtv-nodes.txt ─────
    private static volatile File nodesFile;

    private static void saveNodes() {
        File f = nodesFile;
        if (f == null) return;
        try {
            StringBuilder b = new StringBuilder();
            long old = System.currentTimeMillis() - 7L * 24 * 3600_000L;
            for (Map.Entry<String, long[]> e : HEALTH.entrySet()) {
                long[] h = e.getValue();
                if (h[1] < old && h[2] < System.currentTimeMillis() && h[3] == 0 && h[0] == 0) continue;
                b.append("N\t").append(e.getKey()).append('\t').append(h[0]).append('\t').append(h[1]).append('\t').append(h[2]).append('\t').append(h[3]).append('\n');
            }
            synchronized (HEALTH) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, false)) { out.write(b.toString().getBytes("UTF-8")); }
            }
        } catch (Throwable ignored) {}
    }

    private static void loadNodes() {
        File f = nodesFile;
        if (f == null || !f.exists()) return;
        int n = 0, bad = 0;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
            for (String l; (l = r.readLine()) != null; ) {
                String[] s = l.split("\t");
                try {
                    if (s.length == 6 && "N".equals(s[0])) {
                        HEALTH.put(s[1], new long[]{Long.parseLong(s[2]), Long.parseLong(s[3]), Long.parseLong(s[4]), Long.parseLong(s[5])});
                        n++; if (isBad(s[1])) bad++;
                    }
                } catch (NumberFormatException ignored) {}
            }
        } catch (Throwable ignored) {}
        if (n > 0) ev("读回节点纪录 " + n + " 个（其中避开中 " + bad + " 个）");
    }

    static boolean isBad(String host) {
        long[] h = host == null ? null : HEALTH.get(host);
        return h != null && h[2] > System.currentTimeMillis();
    }

    /** vN-reading-videocdn302.qznovelvod.com → -reading-videocdn302.qznovelvod.com（同一组节点）。 */
    private static String suffixOf(String host) {
        int i = host.indexOf('-');
        return i < 0 ? host : host.substring(i);
    }

    /** 已知好用的同组节点（11-02 实测 0.1 秒起播），同组还没有成功纪录时拿来试。试失败一次就整组停用 30 分钟。 */
    private static final String[] FALLBACK_PREFIX = {"v3", "v11"};

    /** 同组里 3 天内成功过、现在不是坏节点、成功次数最多的；都没有就试备选清单。 */
    private static String goodSibling(String bad) {
        String suf = suffixOf(bad);
        Long off = REWRITE_OFF.get(suf);
        if (off != null && off > System.currentTimeMillis()) return null;
        String best = null; long bestOk = 0; long now = System.currentTimeMillis();
        for (Map.Entry<String, long[]> e : HEALTH.entrySet()) {
            String h = e.getKey();
            if (h.equals(bad) || !suffixOf(h).equals(suf) || isBad(h)) continue;
            long[] v = e.getValue();
            if (v[3] == 0 || now - v[1] > 3L * 24 * 3600_000L) continue;
            if (best == null || v[3] > bestOk) { best = h; bestOk = v[3]; }
        }
        if (best != null) return best;
        if (!"-reading-videocdn302.qznovelvod.com".equals(suf)) return null;
        for (String pre : FALLBACK_PREFIX) {
            String h = pre + suf;
            if (h.equals(bad) || isBad(h)) continue;
            long[] v = HEALTH.get(h);
            if (v != null && v[0] > 0 && v[3] == 0) continue;   // 试过、失败过、从没成功
            return h;
        }
        return null;
    }

    /** 如果 holder（串流资讯 / 读取器）里的网址连的是坏节点，就把主机名换成同组好节点。回传换成的主机名。 */
    static String rewriteBadNode(Object holder, String where) {
        if (!REWRITE_ON) return null;
        try {
            String url = findUrl(holder, 0);
            if (url == null) return null;
            String host = new java.net.URI(url).getHost();
            if (host == null || !isBad(host)) return null;
            String good = goodSibling(host);
            if (good == null) return null;
            int i = url.indexOf(host);
            String nu = url.substring(0, i) + good + url.substring(i + host.length());
            if (replaceUrl(holder, url, nu, 0)) {
                REWRITTEN.put(nu, host);
                ev("换节点（" + where + "）：" + host + " → " + good);
                return good;
            }
        } catch (Throwable t) { log("rewriteBadNode failed: " + rootMessage(t)); }
        return null;
    }

    private static boolean replaceUrl(Object o, String old, String nu, int depth) throws IllegalAccessException {
        if (o == null || depth > 2) return false;
        boolean done = false;
        for (Field f : allFields(o.getClass())) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            f.setAccessible(true);
            Object v = f.get(o);
            if (v instanceof String && old.equals(v)) { f.set(o, nu); done = true; }
        }
        if (done) return true;
        for (Field f : allFields(o.getClass())) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            String cn = f.getType().getName();
            if (cn.startsWith("java.") || cn.startsWith("android.") || f.getType().isArray()) continue;
            f.setAccessible(true);
            if (replaceUrl(f.get(o), old, nu, depth + 1)) return true;
        }
        return false;
    }

    /** 读取器身上有没有已经抓好的资料（byte[] 不是空的）＝ 已经准备好了。 */
    private static boolean hasBytes(Object reader) {
        try {
            for (Field f : allFields(reader.getClass())) {
                if (f.getType() != byte[].class || java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object v = f.get(reader);
                if (v instanceof byte[] && ((byte[]) v).length > 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 从读取器身上找出影片网址的主机名（读取器 → 串流资讯 → http 网址，最多找两层）。 */
    static String readerHost(Object reader) {
        try {
            String u = findUrl(reader, 0);
            if (u != null) { String h = new java.net.URI(u).getHost(); if (h != null) return h; }
        } catch (Throwable ignored) {}
        return "?";
    }
    private static String findUrl(Object o, int depth) throws IllegalAccessException {
        if (o == null || depth > 2) return null;
        for (Field f : allFields(o.getClass())) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            f.setAccessible(true);
            Object v = f.get(o);
            if (v instanceof String) { String s = (String) v; if (s.startsWith("http")) return s; }
        }
        for (Field f : allFields(o.getClass())) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            String cn = f.getType().getName();
            if (cn.startsWith("java.") || cn.startsWith("android.") || f.getType().isArray()) continue;
            f.setAccessible(true);
            String u = findUrl(f.get(o), depth + 1);
            if (u != null) return u;
        }
        return null;
    }

    public static void prepareBegin(final Object reader) {
        if (!PREPARE_LIMIT_ON || reader == null) return;
        try {
            Prep old = curPrep;
            if (old != null && old.reader != reader) finishPrep(old, "中断", false);
            String host = readerHost(reader);
            firstSeen(host);
            String from = null;
            if (isBad(host)) {
                String good = rewriteBadNode(reader, "起播前");
                if (good != null) { from = host; host = good; firstSeen(good); }
            } else {
                try { String u = findUrl(reader, 0); if (u != null) from = REWRITTEN.get(u); } catch (Throwable ignored) {}
            }
            final Prep p = new Prep(reader, host, from);
            curPrep = p;
            if (from == null && isBad(host)) {
                p.watch = WATCH.schedule(() -> {
                    if (!finishPrep(p, "跳过（坏节点），马上改重取地址", false)) return;
                    lastSkipAt = System.currentTimeMillis();
                    try { if (reader instanceof Closeable) ((Closeable) reader).close(); } catch (Throwable ignored) {}
                }, 50, java.util.concurrent.TimeUnit.MILLISECONDS);
                return;
            }
            p.watch = WATCH.schedule(() -> {
                if (!finishPrep(p, "超过 " + PREPARE_LIMIT_MS / 1000 + " 秒，提早放弃、改重取地址", false)) return;
                try { if (reader instanceof Closeable) ((Closeable) reader).close(); } catch (Throwable ignored) {}
            }, PREPARE_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) { log("prepareBegin failed: " + rootMessage(t)); }
    }

    /** 插在前景呼叫读取器准备之后（正常完成才会走到）。 */
    public static void prepareEnd(Object reader) {
        try {
            Prep p = curPrep;
            if (p != null && p.reader == reader) finishPrep(p, "", true);
        } catch (Throwable ignored) {}
    }

    /** onFailure 用：起播准备失败（不是逾时）时结算。 */
    static void prepareFailed(Throwable error) {
        Prep p = curPrep;
        if (p != null) finishPrep(p, "失败（" + (error == null ? "-" : rootMessage(error)) + "）", false);
    }

    // ───────────── 4. 主 / 备线路轮替 ─────────────

    private static final class Line {
        String mainHost = "-", backupHost = "-"; int fetches; long last; boolean usingBackup;
        String current() { return usingBackup ? backupHost : mainHost; }
    }
    private static final Map<String, Line> LINES = new ConcurrentHashMap<>();

    /** 插在作者解析 main_url 之前（参数是这一档影片的 JSONObject）。同一集重取地址时主 / 备轮流。 */
    public static void pickLine(Object video) {
        try {
            // 1.2.x 用 org.json.JSONObject；1.3.x 作者换成自己的 JSON 类（里面是一个 HashMap），两种都支援。
            final org.json.JSONObject jo = video instanceof org.json.JSONObject ? (org.json.JSONObject) video : null;
            final Map<Object, Object> mo = jo == null ? jsonMap(video) : null;
            if (jo == null && mo == null) return;
            String fid = jstr(jo, mo, "file_id");
            if (fid.isEmpty()) fid = jstr(jo, mo, "file_hash");
            String main = jstr(jo, mo, "main_url");
            // 平台的 main_url / backup_url_1 是加密字串（作者用 key_seed 解），这里不解，直接把备用那串放进 main_url 让作者照常解。
            String backupRaw = jstr(jo, mo, "backup_url_1");
            String backup = plainUrl(backupRaw);
            long now = System.currentTimeMillis();
            Line l = LINES.get(fid);
            if (l == null || now - l.last > 180_000L) { l = new Line(); LINES.put(fid, l); }
            if (LINES.size() > 50) LINES.clear();
            l.fetches++; l.last = now;
            l.mainHost = main.isEmpty() ? "-" : (plainUrl(main).isEmpty() ? "(加密)" : hostOf(plainUrl(main)));
            l.backupHost = backupRaw.isEmpty() ? "-" : (backup.isEmpty() ? "(加密)" : hostOf(backup));
            curFid = fid;
            boolean preferBackup = now < preferBackupUntil;
            boolean wantBackup = ((l.fetches % 2 == 0) != preferBackup) && !backupRaw.isEmpty() && !backupRaw.equals(main);
            if (wantBackup) {
                if (jo != null) jo.put("main_url", backupRaw); else mo.put("main_url", backupRaw);
                l.usingBackup = true;
                LINE_SWITCHES.incrementAndGet();
                ev("线路 第" + l.fetches + "次取地址 → 备用 " + l.backupHost + (preferBackup && l.fetches == 1 ? "（主线路最近失败过，先用备用）" : "（主 " + l.mainHost + "）"));
                Osd.action("改用備用線路重抓地址（第 " + l.fetches + " 次）");
            } else {
                l.usingBackup = false;
                if (l.fetches > 1) { ev("线路 第" + l.fetches + "次取地址 → 主 " + l.mainHost); Osd.action("改用主線路重抓地址（第 " + l.fetches + " 次）"); }
            }
        } catch (Throwable t) { log("pickLine failed: " + rootMessage(t)); }
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> jsonMap(Object o) {
        if (o == null) return null;
        try {
            for (Field f : allFields(o.getClass())) {
                if (Modifier.isStatic(f.getModifiers()) || !Map.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                Object v = f.get(o);
                if (v instanceof Map && ((Map<?, ?>) v).containsKey("main_url")) return (Map<Object, Object>) v;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String jstr(org.json.JSONObject jo, Map<Object, Object> mo, String k) {
        Object v = jo != null ? jo.opt(k) : mo.get(k);
        String s = v == null ? "" : String.valueOf(v);
        return "null".equals(s) ? "" : s;
    }

    /** 平台的网址可能是明文、带 \/ 跳脱，或 base64。统一转成明文网址；转不了就回传空字串。 */
    private static String plainUrl(String s) {
        if (s == null) return "";
        s = s.trim().replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&");
        if (s.startsWith("http")) return s;
        if (s.isEmpty()) return "";
        try {
            String d = new String(android.util.Base64.decode(s, android.util.Base64.DEFAULT), "UTF-8").trim();
            return d.startsWith("http") ? d : "";
        } catch (Throwable t) { return ""; }
    }

    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return "-";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^https?://([^/:?#]+)").matcher(url);
        return m.find() ? m.group(1) : "(?)";
    }

    // ───────────── 5. 诊断页 ─────────────

    private static volatile boolean diagStarted;

    private static void startDiag() {
        if (diagStarted) return;
        diagStarted = true;
        Thread t = new Thread(() -> {
            try (java.net.ServerSocket server = new java.net.ServerSocket(DIAG_PORT)) {
                ev("诊断页已开：http://<电视IP>:" + DIAG_PORT + "/diag");
                while (true) {
                    try (java.net.Socket s = server.accept()) {
                        s.setSoTimeout(5_000);
                        java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), "UTF-8"));
                        String first = in.readLine();
                        String body;
                        if (first != null && first.startsWith("GET /osd/on")) { Osd.setOn(true); body = "画面提示：已开启\n"; }
                        else if (first != null && first.startsWith("GET /osd/off")) { Osd.setOn(false); body = "画面提示：已关闭\n"; }
                        else body = first != null && first.startsWith("GET /diag") ? report() : "HGTV 修补版：请开 /diag\n";
                        byte[] bytes = body.getBytes("UTF-8");
                        java.io.OutputStream out = s.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: " + bytes.length + "\r\n\r\n").getBytes("UTF-8"));
                        out.write(bytes);
                        out.flush();
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable e) { ev("诊断页开不起来：" + rootMessage(e)); }
        }, "hgtv-diag");
        t.setDaemon(true);
        t.start();
    }

    private static String report() {
        StringBuilder b = new StringBuilder();
        b.append("HGTV 修补版诊断（修补项：DNS/暂存清理(只清该集)、主备轮流、起播前换新地址(>5分钟)、前景起播限16秒、闲置连线15秒、不自动降画质、自动重试不停(每2秒)、坏节点当场重取/跳过、起播播满30秒才算成功）\n");
        b.append("★ ").append(summary()).append('\n');
        b.append("线路偏好：").append(System.currentTimeMillis() < preferBackupUntil ? "先用备用（主线路最近失败）" : "先用主线路").append("  目前起播集数 ").append(curPlayId).append('\n');
        b.append("画面提示：").append(Osd.state()).append('\n');
        b.append("版本 ").append(appVersion).append("  装置 ").append(android.os.Build.MODEL).append(" Android ").append(android.os.Build.VERSION.RELEASE).append('\n');
        b.append("现在 ").append(new java.util.Date()).append("  已运行 ").append((System.currentTimeMillis() - STARTED) / 60_000L).append(" 分钟\n");
        b.append("清 DNS ").append(DNS_CLEARS.get()).append(" 次 / 换备用线路 ").append(LINE_SWITCHES.get()).append(" 次 / 播放失败 ").append(FAILURES.get()).append(" 次\n");
        Line l = LINES.get(curFid);
        if (l != null) b.append("目前这集：主 ").append(l.mainHost).append(" / 备 ").append(l.backupHost).append(" / 正在用 ").append(l.usingBackup ? "备用" : "主").append(" / 取地址 ").append(l.fetches).append(" 次\n");
        b.append("\n===== 起播节点统计（这次启动以来；成功平均 / 最慢） =====\n");
        synchronized (NODE_STATS) {
            if (NODE_STATS.isEmpty()) b.append("（还没有起播纪录）\n");
            for (Map.Entry<String, long[]> e : NODE_STATS.entrySet()) {
                long[] s = e.getValue();
                b.append(e.getKey()).append("  成功 ").append(s[0]);
                if (s[0] > 0) b.append(String.format(java.util.Locale.US, "（平均 %.1f 秒、最慢 %.1f 秒）", s[2] / 1000.0 / s[0], s[3] / 1000.0));
                b.append("  失败 ").append(s[1]).append(isBad(e.getKey()) ? "  【坏节点，避开中】" : "").append('\n');
            }
        }
        b.append("\n===== 修补事件（最近 ").append(EVENT_MAX).append(" 条，含之前启动的） =====\n");
        synchronized (EVENTS) { for (String e : EVENTS) b.append(e).append('\n'); }
        b.append("\n===== 本 App 的 log（最近 800 行） =====\n");
        b.append(appLog());
        return b.toString();
    }

    private static String appLog() {
        int pid = android.os.Process.myPid();
        String[][] tries = { {"logcat", "-d", "-v", "time", "-t", "800", "--pid=" + pid}, {"logcat", "-d", "-v", "time", "-t", "3000"} };
        for (String[] cmd : tries) {
            try {
                java.lang.Process p = Runtime.getRuntime().exec(cmd);
                StringBuilder out = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), "UTF-8"))) {
                    String needle = "(" + pid + ")";
                    for (String line; (line = r.readLine()) != null; ) {
                        if (cmd.length == 6 && !line.contains(needle) && !line.contains(" " + pid + " ")) continue;
                        out.append(line).append('\n');
                    }
                }
                p.waitFor();
                if (out.length() > 0) return out.toString();
            } catch (Throwable ignored) {}
        }
        return "（读不到 log）\n";
    }

    // ───────────────────────────── 工具 ─────────────────────────────

    private static String key(String id, int quality) { return id + ":" + quality; }

    private static List<Field> allFields(Class<?> c) {
        List<Field> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass())
            for (Field f : k.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers())) out.add(f);
        return out;
    }

    private static List<Method> allMethods(Class<?> c) {
        List<Method> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass())
            for (Method m : k.getDeclaredMethods()) out.add(m);
        return out;
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private static void fail(String where, Throwable t) {
        enabled = false;
        log("Preload disabled at " + where + ": " + rootMessage(t));
    }

    private static void log(String line) { try { Log.i(TAG, line); } catch (Throwable ignored) {} }
}
