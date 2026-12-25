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
import java.util.concurrent.atomic.AtomicLong;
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
 * <p>Uses {@link TurboHttp} (up to {@link #MAX_WORKERS} distinct HTTP/1.1 TCP
 * connections, never multiplexed onto one throttled HTTP/2 socket) with a
 * bounded sliding window ({@link #WINDOW_SIZE}) so memory stays low even on
 * multi-GB 1080p videos. Supports unencrypted and standard AES-128 encrypted
 * VOD playlists, unwraps PNG-disguised TS segments via {@code TSInterceptor},
 * reports real-time combined byte throughput from all active workers, and
 * falls back cleanly to native FFmpeg for live, fMP4, byte-range, separate
 * audio-rendition, or unsupported playlists.
 */
final class ParallelHlsDownloader {

    private static final String TAG = "ParallelHlsDownloader";
    private static final int MAX_WORKERS = 12;
    private static final int WINDOW_SIZE = 24;
    private static final int MAX_SEGMENT_RETRIES = 5;
    private static final int READ_BUF_BYTES = 65536;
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

    boolean downloadToTs(
            OkHttpClient baseClient,
            String playlistUrl,
            String initialText,
            Map<String, String> headers,
            File destTsFile,
            ProgressHook hook
    ) {
        OkHttpClient client = TurboHttp.client(baseClient);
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

            // If master playlist, skip separate-audio muxing cases cleanly and
            // otherwise pick the highest-bandwidth variant automatically.
            if (text.contains("#EXT-X-STREAM-INF")) {
                if (text.contains("#EXT-X-MEDIA") && text.contains("TYPE=AUDIO")) {
                    Log.i(TAG, "Master playlist has separate audio group -> delegating to FFmpeg");
                    return false;
                }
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
            Log.i(TAG, "Starting Turbo parallel HLS VOD: " + total + " segments, " + workers + " HTTP/1.1 sockets");

            Map<String, byte[]> keyCache = new ConcurrentHashMap<>();
            Map<String, String> cleanHeaders = new HashMap<>(headers);
            cleanHeaders.remove("Range");
            cleanHeaders.remove("range");

            Map<Integer, byte[]> ready = new ConcurrentHashMap<>();
            Object writeLock = new Object();
            AtomicInteger nextWrite = new AtomicInteger(0);
            AtomicInteger nextDispatch = new AtomicInteger(0);
            AtomicInteger completedCount = new AtomicInteger(0);
            AtomicLong liveBytesDownloaded = new AtomicLong(0);
            AtomicBoolean failed = new AtomicBoolean(false);
            Semaphore windowPermits = new Semaphore(WINDOW_SIZE);

            File parent = destTsFile.getParentFile();
            if (parent != null) parent.mkdirs();

            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(destTsFile, false), 512 * 1024)) {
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
                            byte[] data = fetchSegmentWithRetry(
                                    client, seg, cleanHeaders, keyCache, liveBytesDownloaded, completedCount, total, hook);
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

                // Flush completed segments strictly in sequence 0..total-1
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
                    int done = completedCount.incrementAndGet();
                    nextWrite.incrementAndGet();
                    windowPermits.release();

                    int pct = Math.min(99, (done * 100) / total);
                    hook.onProgress(pct, liveBytesDownloaded.get(), done, total);
                }

                out.flush();
                pool.shutdownNow();
                for (Future<?> f : futures) {
                    try { f.get(3, TimeUnit.SECONDS); } catch (Exception ignored) {}
                }
            }

            if (mCancelled.get() || hook.isStopped()) {
                TurboHttp.evictIdle();
                return false;
            }
            if (failed.get() || nextWrite.get() < total) {
                return false;
            }
            return destTsFile.exists() && destTsFile.length() > 0;
        } catch (Exception e) {
            Log.w(TAG, "Parallel HLS download failed; falling back to FFmpeg", e);
            return false;
        }
    }

    private byte[] fetchSegmentWithRetry(
            OkHttpClient client,
            Segment seg,
            Map<String, String> headers,
            Map<String, byte[]> keyCache,
            AtomicLong liveBytesDownloaded,
            AtomicInteger completedCount,
            int totalSegments,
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
            long countedThisAttempt = 0;
            try (Response resp = call.execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    if (resp.code() == 403 || resp.code() == 404) {
                        Log.w(TAG, "Segment HTTP " + resp.code() + " -> " + seg.url);
                        return null;
                    }
                    throw new IOException("HTTP " + resp.code());
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream(256 * 1024);
                byte[] buf = new byte[READ_BUF_BYTES];
                try (InputStream in = resp.body().byteStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (mCancelled.get() || hook.isStopped()) {
                            return null;
                        }
                        baos.write(buf, 0, n);
                        countedThisAttempt += n;
                        long combined = liveBytesDownloaded.addAndGet(n);
                        int done = completedCount.get();
                        int pct = Math.min(99, (done * 100) / totalSegments);
                        hook.onProgress(pct, combined, done, totalSegments);
                    }
                }
                byte[] raw = baos.toByteArray();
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
                // Roll back partial bytes from failed attempt so speed stays accurate
                if (countedThisAttempt > 0) {
                    liveBytesDownloaded.addAndGet(-countedThisAttempt);
                }
                if (mCancelled.get() || hook.isStopped()) return null;
                if (attempt == MAX_SEGMENT_RETRIES) {
                    Log.w(TAG, "Segment failed permanently after retries: " + seg.url, e);
                    return null;
                }
                try {
                    Thread.sleep(Math.min(4000L, 250L << attempt));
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
                Matcher m = ATTR_BANDWIDTH.matcher(line);
                pendingBw = m.find() ? Long.parseLong(m.group(1)) : 0;
                awaitingUri = true;
            } else if (awaitingUri && !line.startsWith("#")) {
                HttpUrl resolved = baseUrl.resolve(line);
                if (resolved != null && pendingBw >= bestBw) {
                    bestBw = pendingBw;
                    bestUrl = resolved.toString();
                }
                awaitingUri = false;
            }
        }
        return bestUrl;
    }

    static ParsedPlaylist parseVodMediaPlaylist(String text, HttpUrl baseUrl) {
        if (!text.contains("#EXT-X-ENDLIST")) {
            return null;
        }
        if (text.contains("#EXT-X-MAP") || text.contains("#EXT-X-BYTERANGE")) {
            return null;
        }

        String[] lines = text.split("\\r?\\n");
        List<Segment> segments = new ArrayList<>();
        int mediaSequence = 0;
        String currentKeyUrl = null;
        byte[] currentIv = null;
        double totalDuration = 0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    mediaSequence = Integer.parseInt(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (NumberFormatException ignored) {}
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Matcher methodMatcher = ATTR_METHOD.matcher(line);
                String method = methodMatcher.find() ? methodMatcher.group(1).trim().toUpperCase(Locale.ROOT) : "NONE";
                if ("NONE".equals(method)) {
                    currentKeyUrl = null;
                    currentIv = null;
                } else if ("AES-128".equals(method)) {
                    Matcher uriMatcher = ATTR_URI.matcher(line);
                    if (!uriMatcher.find()) return null;
                    HttpUrl resolvedKey = baseUrl.resolve(uriMatcher.group(1));
                    if (resolvedKey == null) return null;
                    currentKeyUrl = resolvedKey.toString();

                    Matcher ivMatcher = ATTR_IV.matcher(line);
                    if (ivMatcher.find()) {
                        currentIv = parseHexIv(ivMatcher.group(1));
                        if (currentIv == null) return null;
                    } else {
                        currentIv = null;
                    }
                } else {
                    return null;
                }
            } else if (line.startsWith("#EXTINF:")) {
                try {
                    String rest = line.substring("#EXTINF:".length());
                    int comma = rest.indexOf(',');
                    totalDuration += Double.parseDouble((comma >= 0 ? rest.substring(0, comma) : rest).trim());
                } catch (Exception ignored) {}
            } else if (!line.startsWith("#")) {
                HttpUrl resolved = baseUrl.resolve(line);
                if (resolved == null) return null;
                segments.add(new Segment(resolved.toString(), mediaSequence + segments.size(), currentKeyUrl, currentIv));
            }
        }
        return new ParsedPlaylist(segments, totalDuration);
    }

    private static byte[] parseHexIv(String hex) {
        String clean = hex.trim();
        if (clean.length() > 32) return null;
        while (clean.length() < 32) clean = "0" + clean;
        byte[] out = new byte[16];
        try {
            for (int i = 0; i < 16; i++) {
                out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
