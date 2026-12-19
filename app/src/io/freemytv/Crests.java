package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Club crests for the football tabs: each game brings the address of its teams' crests (ESPN's), downloaded once, saved
 * on disk and kept in memory at a small size (the list) or a large one (the Flamengo card).
 */
final class Crests {
    private Crests() {}

    static final int SMALL = 96, LARGE = 320;
    private static final long RETRY_MS = 10 * 60_000L;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> MEMORY = new LruCache<>(110);
    private static final Set<String> LOADING = new HashSet<>();
    private static final Map<String, Long> FAILED = new HashMap<>();
    /** Called on the main thread when a crest arrives, so the screen draws it. */
    static volatile Runnable listener;

    /** The crest if it is ready; otherwise null, and it is fetched in the background (the listener runs when it arrives). */
    static Bitmap get(Context c, String url, int size) {
        if (url == null || url.isEmpty()) return null;
        String key = url + "#" + size;
        Bitmap b = MEMORY.get(key);
        if (b != null) return b;
        synchronized (LOADING) {
            Long failed = FAILED.get(key);
            if (failed != null && System.currentTimeMillis() - failed < RETRY_MS) return null;
            if (!LOADING.add(key)) return null;
        }
        final Context app = c.getApplicationContext();
        POOL.execute(() -> load(app, url, size, key));
        return null;
    }

    private static String name(String url) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", d[i]));
            return sb.append(".png").toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(url.hashCode()) + ".png";
        }
    }

    private static void load(Context c, String url, int size, String key) {
        Bitmap result = null;
        try {
            File dir = new File(c.getFilesDir(), "crests2");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File file = new File(dir, name(url));
            if (!file.exists() || file.length() == 0) {
                if (url.startsWith("asset:")) copyAsset(c, url.substring(6), file); else download(url, file);
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), bounds);
            BitmapFactory.Options o = new BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= size) sample *= 2;
            o.inSampleSize = sample;
            Bitmap raw = BitmapFactory.decodeFile(file.getPath(), o);
            if (raw == null) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                throw new IOException("bad crest");
            }
            float scale = Math.min(1f, size / (float) Math.max(raw.getWidth(), raw.getHeight()));
            result = scale < 1 ? Bitmap.createScaledBitmap(raw, Math.max(1, Math.round(raw.getWidth() * scale)),
                    Math.max(1, Math.round(raw.getHeight() * scale)), true) : raw;
        } catch (IOException | RuntimeException e) {
            AppLog.w("crest " + url + ": " + e.getMessage());
        }
        synchronized (LOADING) {
            LOADING.remove(key);
            if (result == null) FAILED.put(key, System.currentTimeMillis()); else FAILED.remove(key);
        }
        if (result != null) {
            MEMORY.put(key, result);
            MAIN.post(() -> {
                Runnable l = listener;
                if (l != null) l.run();
            });
        }
    }

    /** A picture shipped in the app (assets/...), copied once like a downloaded crest. */
    private static void copyAsset(Context c, String path, File file) throws IOException {
        try (InputStream in = c.getAssets().open(path); FileOutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        }
    }

    private static void download(String url, File file) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(12000);
        c.setRequestProperty("User-Agent", "FreeMyTV");
        File tmp = new File(file.getPath() + ".tmp");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            }
            if (!tmp.renameTo(file)) throw new IOException("rename");
        } finally {
            c.disconnect();
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }
}
