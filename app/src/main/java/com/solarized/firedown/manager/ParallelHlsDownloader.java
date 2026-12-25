package com.solarized.firedown.manager;

import android.util.Log;

import com.solarized.firedown.okhttp.SafeHeaders;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * High-speed, site-agnostic parallel HLS VOD segment downloader.
 *
 * <p>Native FFmpeg fetches HLS segments strictly one-by-one, so on overseas
 * CDNs that throttle single connections to ~200–350 KB/s, downloads crawl even
 * on fast 5G/Wi-Fi links. This class downloads up to {@link #MAX_WORKERS}
 * segments concurrently over OkHttp (reusing warm TLS connections and passing
 * through TSInterceptor for PNG-disguised TS segments), supports unencrypted
 * and standard AES-128 encrypted VOD playlists, writes completed segments in
 * exact order through a bounded sliding window (low RAM even for 3 GB+ files),
 * and produces a local MPEG-TS file ready for instant local FFmpeg remux.
 */
final class ParallelHlsDownloader {

    private static final String TAG = "ParallelHlsDownloader";
    private static final int MAX_WORKERS = 10;
    private static final int WINDOW_SIZE = 16;
    private static final int MAX_SEGMENT_RETRIES = 4;
    private static final long MAX_PLAYLIST_BYTES = 8L * 1024 * 1024;
    private static final Pattern ATTR_URI = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern ATTR_IV = Pattern.compile("IV=0[xX]([0-9a-fA-F]+)");
    private static final Pattern ATTR_METHOD = Pattern.compile("METHOD=([^,\\s]+)");
    private static final Pattern ATTR_BANDWIDTH = Pattern.compile("BANDWIDTH=(\\d+)");

    private final CopyOnWriteArrayList<Call> mActiveCalls = new CopyOnWriteArrayList<>();
    private final AtomicBoolean mCancelled = new AtomicBoolean(false);

    static final class Segment {
        final String url;
        final int sequence;
        final String keyUrl;      // null if unencrypted
        final byte[] explicitIv;  // null -> derive from media sequence

        Segment(String url, int sequence, String keyUrl, byte[] explicitIv) {
            this.url = url;
            this.sequence = sequence;
            this.keyUrl = keyUrl;
            this.explicitIv = explicitIv;
        }
    }

    static final class ParsedPlaylist {
        final List<Segment> segments;
        final double totalDurationSec;

        ParsedPlaylist(List<Segment> segments, double totalDurationSec) {
            this.segments = segments;
            this.totalDurationSec = totalDurationSec;
        }
    }

    interface ProgressHook {
        void onProgress(int percent, long downloadedBytes, long totalSegmentsCompleted, long totalSegments);
        boolean isStopped();
    }

    void cancel() {
        mCancelled.set(true);
        for (Call c : mActiveCalls) {
            try { c.cancel(); } catch (Exception ignored) {}
        }
    }

    /**
     * Resolves a master or media HLS playlist and downloads all VOD segments
     * in parallel into {@code destTsFile}.
     *
     * @return true if ALL segments completed and were written to {@code destTsFile};
     *         false if unsupported (live, fMP4, byte-range, non-AES-128) or failed,
     *         in which case caller should fall back seamlessly to native FFmpeg.
     */
    boolean downloadToTs(
            OkHttpClient client,
            String playlistUrl,
            String initialText,
            Map<String, String> headers,
            File destTsFile,
            ProgressHook hook
    ) {
        try {
            HttpUrl baseUrl = HttpUrl.parse(playlistUrl);
            if (baseUrl == null) return false;

            String text = initialText;
            if (text == null || text.isEmpty()) {
                FetchResult res = fetchText(client, playlistUrl, headers);
                if (res == null) return false;
                text = res.text;
                baseUrl = res.finalUrl;
            }
            if (!text.trim().startsWith("#EXTM3U")) return false;

            // If master playlist, pick the highest-bandwidth variant automatically
            if (text.contains("#EXT-X-STREAM-INF")) {
                String variantUrl = pickBestVariantUrl(text, baseUrl);
                if (variantUrl == null) return false;
                Log.i(TAG, "Master playlist -> selected variant: " + variantUrl);
                FetchResult varRes = fetchText(client, variantUrl, headers);
                if (varRes == null) return false;
                text = varRes.text;
                baseUrl = varRes.finalUrl;
            }

            ParsedPlaylist playlist = parseVodMediaPlaylist(text, baseUrl);
            if (playlist == null || playlist.segments.isEmpty()) {
                return false;
            }

            int total = playlist.segments.size();
            int workers = Math.min(MAX_WORKERS, Math.max(1, total));
            Log.i(TAG, "Starting parallel HLS VOD download: " + total + " segments, " + workers + " workers");

            // Pre-warm encryption keys cache
            Map<String, byte[]> keyCache = new ConcurrentHashMap<>();
            Map<String, String> cleanHeaders = new HashMap<>(headers);
            cleanHeaders.remove("Range");
            cleanHeaders.remove("range");

            // Bounded sliding-window buffers: prevents unbounded memory usage on long 1080p videos
            Map<Integer, byte[]> ready = new ConcurrentHashMap<>();
            Object writeLock = new Object();
            AtomicInteger nextWrite = new AtomicInteger(0);
            AtomicInteger nextDispatch = new AtomicInteger(0);
            AtomicInteger completedCount = new AtomicInteger(0);
            AtomicBoolean failed = new AtomicBoolean(false);
            Semaphore windowPermits = new Semaphore(WINDOW_SIZE);

            destTsFile.getParentFile().mkdirs();
            long bytesWritten = 0;

            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(destTsFile, false), 256 * 1024)) {
                ExecutorService pool = Executors.newFixedThreadPool(workers);
                List<Future<?>> futures = new ArrayList<>(workers);

                for (int w = 0; w < workers; w++) {
                    futures.add(pool.submit(() -> {
                        while (!mCancelled.get() && !hook.isStopped() && !failed.get()) {
                            int idx = nextDispatch.getAndIncrement();
                            if (idx >= total) break;

                            try {
                                windowPermits.acquire();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            if (mCancelled.get() || hook.isStopped() || failed.get()) {
                                windowPermits.release();
                                return;
                            }

                            Segment seg = playlist.segments.get(idx);
                            byte[] data = fetchSegmentWithRetry(client, seg, cleanHeaders, keyCache, hook);
                            if (data == null) {
                                failed.set(true);
                                windowPermits.release();
                                synchronized (writeLock) { writeLock.notifyAll(); }
                                return;
                            }
                            ready.put(idx, data);
                            synchronized (writeLock) {
                                writeLock.notifyAll();
                            }
                        }
                    }));
                }

                // Writer loop on current thread: flushes segments strictly in order 0..total-1
                while (nextWrite.get() < total) {
                    if (mCancelled.get() || hook.isStopped() || failed.get()) {
                        break;
                    }
                    int idx = nextWrite.get();
                    byte[] chunk = ready.remove(idx);
                    if (chunk == null) {
                        synchronized (writeLock) {
                            while (!ready.containsKey(idx)
                                    && !mCancelled.get()
                                    && !hook.isStopped()
                                    && !failed.get()) {
                                try {
                                    writeLock.wait(250);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                            }
                        }
                        continue;
                    }
                    out.write(chunk);
                    bytesWritten += chunk.length;
                    int done = completedCount.incrementAndGet();
                    nextWrite.incrementAndGet();
                    windowPermits.release();

                    int pct = Math.min(99, (done * 100) / total);
                    hook.onProgress(pct, bytesWritten, done, total);
                }

                out.flush();
                pool.shutdownNow();
                for (Future<?> f : futures) {
                    try { f.get(3, TimeUnit.SECONDS); } catch (Exception ignored) {}
                }
            }

            if (mCancelled.get() || hook.isStopped() || failed.get() || completedCount.get() != total) {
                destTsFile.delete();
                return false;
            }
            Log.i(TAG, "Parallel HLS VOD complete: " + total + " segments, " + bytesWritten + " bytes");
            return true;

        } catch (Exception e) {
            Log.w(TAG, "Parallel HLS failed, falling back to native FFmpeg", e);
            destTsFile.delete();
            return false;
        }
    }

    private byte[] fetchSegmentWithRetry(
            OkHttpClient client,
            Segment seg,
            Map<String, String> headers,
            Map<String, byte[]> keyCache,
            ProgressHook hook
    ) {
        for (int attempt = 0; attempt <= MAX_SEGMENT_RETRIES; attempt++) {
            if (mCancelled.get() || hook.isStopped()) return null;
            Request req = new Request.Builder()
                    .url(seg.url)
                    .headers(SafeHeaders.of(headers))
                    .build();
            Call call = client.newCall(req);
            mActiveCalls.add(call);
            try (Response resp = call.execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    if (resp.code() == 403 || resp.code() == 404) {
                        Log.w(TAG, "Segment HTTP " + resp.code() + " -> " + seg.url);
                        return null;
                    }
                    throw new IOException("HTTP " + resp.code());
                }
                byte[] raw = resp.body().bytes();
                if (seg.keyUrl != null) {
                    byte[] key = keyCache.get(seg.keyUrl);
                    if (key == null) {
                        key = fetchKeyBytes(client, seg.keyUrl, headers);
                        if (key == null) return null;
                        keyCache.put(seg.keyUrl, key);
                    }
                    byte[] iv = seg.explicitIv != null ? seg.explicitIv : seqToIv(seg.sequence);
                    return decryptAes128(raw, key, iv);
                }
                return raw;
            } catch (Exception e) {
                if (mCancelled.get() || hook.isStopped()) return null;
                if (attempt == MAX_SEGMENT_RETRIES) {
                    Log.w(TAG, "Segment failed permanently after retries: " + seg.url, e);
                    return null;
                }
                try {
                    Thread.sleep(300L << attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            } finally {
                mActiveCalls.remove(call);
            }
        }
        return null;
    }

    private byte[] fetchKeyBytes(OkHttpClient client, String keyUrl, Map<String, String> headers) {
        Request req = new Request.Builder().url(keyUrl).headers(SafeHeaders.of(headers)).build();
        Call call = client.newCall(req);
        mActiveCalls.add(call);
        try (Response resp = call.execute()) {
            if (!resp.isSuccessful() || resp.body() == null) return null;
            byte[] key = resp.body().bytes();
            return key.length == 16 ? key : null;
        } catch (Exception e) {
            Log.w(TAG, "AES key fetch failed: " + keyUrl, e);
            return null;
        } finally {
            mActiveCalls.remove(call);
        }
    }

    private static byte[] decryptAes128(byte[] data, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data);
    }

    private static byte[] seqToIv(int seq) {
        ByteBuffer buf = ByteBuffer.allocate(16);
        buf.putLong(0L);
        buf.putLong(seq & 0xFFFFFFFFL);
        return buf.array();
    }

    private static final class FetchResult {
        final String text;
        final HttpUrl finalUrl;
        FetchResult(String text, HttpUrl finalUrl) { this.text = text; this.finalUrl = finalUrl; }
    }

    private FetchResult fetchText(OkHttpClient client, String url, Map<String, String> headers) {
        Map<String, String> clean = new HashMap<>(headers);
        clean.remove("Range");
        clean.remove("range");
        Request req = new Request.Builder().url(url).headers(SafeHeaders.of(clean)).build();
        Call call = client.newCall(req);
        mActiveCalls.add(call);
        try (Response resp = call.execute()) {
            ResponseBody body = resp.body();
            if (!resp.isSuccessful() || body == null) return null;
            InputStream in = body.byteStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_PLAYLIST_BYTES) return null;
                baos.write(buf, 0, n);
            }
            return new FetchResult(baos.toString("UTF-8"), resp.request().url());
        } catch (Exception e) {
            return null;
        } finally {
            mActiveCalls.remove(call);
        }
    }

    private static String pickBestVariantUrl(String masterText, HttpUrl baseUrl) {
        String[] lines = masterText.split("\\r?\\n");
        long bestBw = -1;
        String bestUrl = null;
        long pendingBw = -1;
        boolean awaitingUri = false;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                awaitingUri = true;
                Matcher m = ATTR_BANDWIDTH.matcher(line);
                pendingBw = m.find() ? Long.parseLong(m.group(1)) : 0L;
            } else if (awaitingUri && !line.startsWith("#")) {
                awaitingUri = false;
                HttpUrl resolved = baseUrl.resolve(line);
                if (resolved != null && pendingBw >= bestBw) {
                    bestBw = pendingBw;
                    bestUrl = resolved.toString();
                }
            }
        }
        return bestUrl;
    }

    private static ParsedPlaylist parseVodMediaPlaylist(String text, HttpUrl baseUrl) {
        if (!text.contains("#EXT-X-ENDLIST")) {
            return null; // Live stream -> native FFmpeg
        }
        if (text.contains("#EXT-X-MAP") || text.contains("#EXT-X-BYTERANGE")) {
            return null; // fMP4 init / byte-range -> native FFmpeg
        }

        List<Segment> segments = new ArrayList<>();
        String[] lines = text.split("\\r?\\n");
        int seq = 0;
        String activeKeyUrl = null;
        byte[] activeIv = null;
        double durationSum = 0.0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    seq = Integer.parseInt(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {}
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Matcher mm = ATTR_METHOD.matcher(line);
                String method = mm.find() ? mm.group(1).toUpperCase(Locale.ROOT) : "NONE";
                if ("NONE".equals(method)) {
                    activeKeyUrl = null;
                    activeIv = null;
                } else if ("AES-128".equals(method)) {
                    Matcher mu = ATTR_URI.matcher(line);
                    if (!mu.find()) return null;
                    HttpUrl keyResolved = baseUrl.resolve(mu.group(1));
                    if (keyResolved == null) return null;
                    activeKeyUrl = keyResolved.toString();
                    Matcher miv = ATTR_IV.matcher(line);
                    activeIv = miv.find() ? hexToBytes(miv.group(1)) : null;
                } else {
                    // SAMPLE-AES / FairPlay / unknown encryption -> fall back to FFmpeg
                    return null;
                }
            } else if (line.startsWith("#EXTINF:")) {
                int comma = line.indexOf(',');
                String durStr = (comma > 8 ? line.substring(8, comma) : line.substring(8)).trim();
                try { durationSum += Double.parseDouble(durStr); } catch (NumberFormatException ignored) {}
            } else if (!line.startsWith("#")) {
                HttpUrl resolved = baseUrl.resolve(line);
                if (resolved == null) return null;
                segments.add(new Segment(resolved.toString(), seq++, activeKeyUrl, activeIv));
            }
        }
        return new ParsedPlaylist(segments, durationSum);
    }

    private static byte[] hexToBytes(String hex) {
        String padded = hex.length() >= 32 ? hex.substring(hex.length() - 32)
                : "00000000000000000000000000000000".substring(hex.length()) + hex;
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (byte) Integer.parseInt(padded.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
