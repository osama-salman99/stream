package work.osmosis.stream.tv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The small pictures through a film, for the picture above the time bar while a place is being chosen. Stream
 * keeps them on one sheet per film ({@code /api/videos/{id}/storyboard}): it answers 202 while it is still making
 * the sheet (ask again shortly), 404 when there will be none, and the sheet with its layout in headers once it is
 * ready. The sheet is asked for as soon as a film opens, so it is usually there by the time it is needed.
 *
 * Fetched like the films and the posters: Stream's own address only (built here, never taken from the page), with
 * the page's sign-in and the app's browser name, no redirects followed, and a cap on the size.
 */
final class Storyboard {
    private static final String TAG = "StreamTV";
    private static final long MOST_BYTES = 8L * 1024 * 1024;
    private static final long ASK_AGAIN_MS = 5_000;
    /** About five minutes of "still making it" before giving up for this opening of the film. */
    private static final int MOST_ASKS = 60;

    /** A sheet that has arrived: its picture and where each small picture sits on it. */
    static final class Sheet {
        final String id;
        final Bitmap image;
        final double every;
        final int count, columns, width, height;

        Sheet(String id, Bitmap image, double every, int count, int columns, int width, int height) {
            this.id = id;
            this.image = image;
            this.every = every;
            this.count = count;
            this.columns = columns;
            this.width = width;
            this.height = height;
        }

        /** Which small picture shows the film at this many milliseconds. */
        int index(long ms) {
            int i = (int) Math.floor(Math.max(0, ms) / 1000.0 / every);
            return Math.max(0, Math.min(count - 1, i));
        }

        Bitmap picture(int index) {
            return Bitmap.createBitmap(image, (index % columns) * width, (index / columns) * height, width, height);
        }
    }

    private final Handler main;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "storyboard");
        t.setDaemon(true);
        return t;
    });
    /** The film whose sheet is wanted now; a sheet for any other is dropped. */
    private volatile String wanted;
    /** Each opening of a film asks afresh; asks from an earlier opening stop. */
    private volatile int opening;
    /** Main thread only. */
    private Sheet sheet;

    Storyboard(Handler main) {
        this.main = main;
    }

    /** The sheet of the film now open, or null while there is none (yet). Main thread. */
    Sheet sheet() {
        return sheet != null && sheet.id.equals(wanted) ? sheet : null;
    }

    /** A film opens: its sheet is fetched (kept if it is the one already here). Main thread. */
    void load(String origin, String id, String cookie, String agent) {
        if (!WatchNext.validId(id)) {
            wanted = null;
            sheet = null;
            return;
        }
        wanted = id;
        if (sheet != null && sheet.id.equals(id)) {
            return;
        }
        sheet = null;
        String url = origin + "/api/videos/" + id + "/storyboard";
        int mine = ++opening;
        worker.execute(() -> ask(url, id, cookie, agent, mine, 1));
    }

    /** The player closed: nothing more is fetched. The sheet stays, in case the same film is opened again. */
    void stop() {
        wanted = null;
        opening++;
    }

    private void ask(String url, String id, String cookie, String agent, int mine, int asks) {
        if (mine != opening || !id.equals(wanted)) {
            return;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(20_000);
            if (cookie != null) {
                c.setRequestProperty("Cookie", cookie);
            }
            if (agent != null) {
                c.setRequestProperty("User-Agent", agent);
            }
            int code = c.getResponseCode();
            if (code == 202) {
                if (asks < MOST_ASKS) {
                    worker.schedule(() -> ask(url, id, cookie, agent, mine, asks + 1), ASK_AGAIN_MS, TimeUnit.MILLISECONDS);
                } else {
                    Log.i(TAG, "storyboard " + id + ": still being made, given up");
                }
                return;
            }
            if (code != 200) {
                Log.i(TAG, "storyboard " + id + ": " + (code == 404 ? "none" : "HTTP " + code));
                return;
            }
            double every = Double.parseDouble(header(c, "X-Every"));
            int count = Integer.parseInt(header(c, "X-Count"));
            int columns = Integer.parseInt(header(c, "X-Columns"));
            String[] tile = header(c, "X-Tile").toLowerCase(Locale.ROOT).split("x");
            int width = Integer.parseInt(tile[0].trim());
            int height = Integer.parseInt(tile[1].trim());
            int rows = (count + columns - 1) / Math.max(1, columns);
            if (!(every > 0) || count < 1 || count > 1000 || columns < 1 || columns > 100
                    || width < 1 || width > 1000 || height < 1 || height > 1000) {
                throw new IOException("odd layout");
            }
            byte[] bytes = read(c);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (image == null || image.getWidth() < columns * width || image.getHeight() < rows * height) {
                throw new IOException("not a sheet of that layout");
            }
            Sheet s = new Sheet(id, image, every, count, columns, width, height);
            main.post(() -> {
                if (mine == opening && id.equals(wanted)) {
                    sheet = s;
                    Log.i(TAG, "storyboard " + id + ": ready, " + count + " pictures");
                }
            });
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "storyboard " + id + ": not fetched: " + e.getMessage());
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String header(HttpURLConnection c, String name) throws IOException {
        String v = c.getHeaderField(name);
        if (v == null) {
            throw new IOException("no " + name);
        }
        return v.trim();
    }

    private static byte[] read(HttpURLConnection c) throws IOException {
        long size = c.getContentLengthLong();
        if (size > MOST_BYTES) {
            throw new IOException("too large");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(size > 0 ? (int) size : 256 * 1024);
        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[32 * 1024];
            long total = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > MOST_BYTES) {
                    throw new IOException("too large");
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }
}
