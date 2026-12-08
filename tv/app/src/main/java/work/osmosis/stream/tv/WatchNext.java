package work.osmosis.stream.tv;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.tv.TvContract.WatchNextPrograms;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * The TV's "Continue watching" row. The page says which films are begun and not finished; this keeps the app's
 * own entries in the TV's list the same, each with its picture, where it was left and how long it is. Choosing
 * one opens the app with {@link #ACTION_RESUME}, and the page plays it from there.
 */
final class WatchNext {
    static final String ACTION_RESUME = "work.osmosis.stream.tv.RESUME";
    static final String EXTRA_FILM = "film";
    private static final String TAG = "StreamTV";
    private static final Pattern ID = Pattern.compile("\\d{1,12}");
    private static final int MOST = 10;
    private static final long POSTER_MOST_BYTES = 2L * 1024 * 1024;
    /** Small moves are not written: the row shows minutes, and every write wakes the TV's home screen. */
    private static final long MOVE_WORTH_WRITING_MS = 60_000;
    /** A film the owner took out of the row comes back only once it has been watched further. */
    private static final long MOVE_TO_RETURN_MS = 30_000;

    private final Context context;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    WatchNext(Context context) {
        this.context = context.getApplicationContext();
    }

    static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    /** Called on the main thread; the work happens on the app's own worker, one list at a time. */
    void update(String json, String origin, String cookie, String agent) {
        worker.execute(() -> {
            try {
                reconcile(json, origin, cookie, agent);
            } catch (RuntimeException e) {
                // A TV without the list (or one that refuses it) just has no row.
                Log.i(TAG, "watch next: " + e);
            }
        });
    }

    private static final class Film {
        String id;
        String title;
        long position;
        long duration;
        long watchedAt;
        String poster;
    }

    private static final class Row {
        long rowId;
        long position;
    }

    private static final String TAKEN_OUT = "watch-next-taken-out";

    /**
     * The owner took an entry out of the row. Apps may not read that from the TV's list (it hides the column
     * from them), so the TV tells the app instead, and the app remembers which entry it was.
     */
    static void takenOut(Context context, long rowId) {
        synchronized (WatchNext.class) {
            Set<String> out = takenOut(context);
            out.add(String.valueOf(rowId));
            context.getSharedPreferences(TAKEN_OUT, Context.MODE_PRIVATE).edit().putStringSet("rows", out).commit();
        }
        Log.i(TAG, "watch next: entry " + rowId + " taken out by the owner");
    }

    private static Set<String> takenOut(Context context) {
        return new HashSet<>(context.getSharedPreferences(TAKEN_OUT, Context.MODE_PRIVATE)
                .getStringSet("rows", Collections.emptySet()));
    }

    private void reconcile(String json, String origin, String cookie, String agent) {
        Map<String, Film> want = new LinkedHashMap<>();
        try {
            JSONArray list = new JSONArray(json);
            for (int i = 0; i < list.length() && want.size() < MOST; i++) {
                JSONObject o = list.getJSONObject(i);
                Film f = new Film();
                f.id = o.optString("id");
                if (!validId(f.id)) {
                    continue;
                }
                f.title = o.optString("title", "").trim();
                if (f.title.length() > 200) {
                    f.title = f.title.substring(0, 200);
                }
                f.position = Math.max(0, Math.round(o.optDouble("position", 0) * 1000));
                f.duration = Math.max(0, Math.round(o.optDouble("duration", 0) * 1000));
                f.watchedAt = Math.max(0, o.optLong("watchedAt", 0));
                f.poster = o.isNull("poster") ? null : o.optString("poster", null);
                if (f.duration <= 0 || f.position <= 0 || f.position >= f.duration || f.duration > Integer.MAX_VALUE) {
                    continue;
                }
                want.put(f.id, f);
            }
        } catch (org.json.JSONException e) {
            Log.i(TAG, "watch next: not a list");
            return;
        }

        ContentResolver cr = context.getContentResolver();
        Map<String, Row> have = new HashMap<>();
        // Only the app's own entries come back; the column saying whether the owner took one out is not for apps.
        String[] columns = {WatchNextPrograms._ID, WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
                WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS};
        Set<String> out = takenOut(context);
        Set<String> done = new HashSet<>();
        Set<String> seen = new HashSet<>();
        try (Cursor c = cr.query(WatchNextPrograms.CONTENT_URI, columns, null, null, null)) {
            while (c != null && c.moveToNext()) {
                Row r = new Row();
                r.rowId = c.getLong(0);
                String id = c.getString(1);
                r.position = c.getLong(2);
                seen.add(String.valueOf(r.rowId));
                if (!validId(id) || have.containsKey(id)) {
                    // Not one of ours as we write them, or a second copy: it goes.
                    cr.delete(row(r.rowId), null, null);
                    continue;
                }
                have.put(id, r);
            }
        }

        int added = 0, changed = 0, removed = 0;
        for (Map.Entry<String, Row> e : have.entrySet()) {
            if (!want.containsKey(e.getKey())) {
                cr.delete(row(e.getValue().rowId), null, null);
                done.add(String.valueOf(e.getValue().rowId));
                Posters.forget(context, e.getKey());
                removed++;
            }
        }
        for (Film f : want.values()) {
            Row r = have.get(f.id);
            long moved = r == null ? Long.MAX_VALUE : Math.abs(f.position - r.position);
            if (r != null && out.contains(String.valueOf(r.rowId))) {
                if (moved < MOVE_TO_RETURN_MS) {
                    continue;
                }
                // Watched on since it was taken out of the row: it is put back, as a new entry.
                cr.delete(row(r.rowId), null, null);
                done.add(String.valueOf(r.rowId));
                r = null;
            } else if (r != null && moved < MOVE_WORTH_WRITING_MS) {
                continue;
            }
            ContentValues v = values(f, Posters.fetch(context, f.id, f.poster, origin, cookie, agent));
            if (r == null) {
                Uri made = cr.insert(WatchNextPrograms.CONTENT_URI, v);
                if (made != null) {
                    Log.i(TAG, "watch next: film " + f.id + " is entry " + ContentUris.parseId(made));
                }
                added++;
            } else {
                cr.update(row(r.rowId), v, null, null);
                changed++;
            }
        }
        // Forget entries that are gone; one taken out meanwhile (after the list was read) is kept.
        synchronized (WatchNext.class) {
            Set<String> now = takenOut(context);
            Set<String> keep = new HashSet<>(now);
            keep.removeAll(done);
            Set<String> meanwhile = new HashSet<>(now);
            meanwhile.removeAll(out);
            seen.addAll(meanwhile);
            keep.retainAll(seen);
            if (!keep.equals(now)) {
                context.getSharedPreferences(TAKEN_OUT, Context.MODE_PRIVATE).edit().putStringSet("rows", keep).commit();
            }
        }
        if (added + changed + removed > 0) {
            Log.i(TAG, "watch next: " + want.size() + " films (" + added + " added, " + changed + " moved, " + removed + " gone)");
        }
    }

    private static Uri row(long rowId) {
        return ContentUris.withAppendedId(WatchNextPrograms.CONTENT_URI, rowId);
    }

    private ContentValues values(Film f, Uri poster) {
        ContentValues v = new ContentValues();
        v.put(WatchNextPrograms.COLUMN_TYPE, WatchNextPrograms.TYPE_MOVIE);
        v.put(WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE);
        v.put(WatchNextPrograms.COLUMN_TITLE, f.title);
        v.put(WatchNextPrograms.COLUMN_POSTER_ART_URI, poster.toString());
        v.put(WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, WatchNextPrograms.ASPECT_RATIO_16_9);
        v.put(WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, (int) f.position);
        v.put(WatchNextPrograms.COLUMN_DURATION_MILLIS, (int) f.duration);
        v.put(WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, f.watchedAt > 0 ? f.watchedAt : System.currentTimeMillis());
        v.put(WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, f.id);
        v.put(WatchNextPrograms.COLUMN_INTENT_URI, resume(context, f.id).toUri(Intent.URI_INTENT_SCHEME));
        return v;
    }

    /** What choosing a film in the row opens: this app, asked to play that film from where it was left. */
    static Intent resume(Context context, String id) {
        return new Intent(ACTION_RESUME)
                .setComponent(new ComponentName(context, MainActivity.class))
                .putExtra(EXTRA_FILM, id);
    }

    /**
     * The films' pictures. The TV's home screen cannot sign in to Stream, so each picture is fetched by the app
     * (with its sign-in) and handed to the home screen from the app's own files ({@link PosterProvider}).
     */
    static final class Posters {
        private static final Pattern STAMP = Pattern.compile("[A-Za-z0-9]{1,16}");

        static File dir(Context context) {
            return new File(context.getFilesDir(), "posters");
        }

        static void forget(Context context, String id) {
            File[] files = dir(context).listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                if (f.getName().startsWith(id + "-")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }

        /** The picture's address for the home screen; the app's banner when there is none or it cannot be had. */
        static Uri fetch(Context context, String id, String url, String origin, String cookie, String agent) {
            Uri fallback = Uri.parse("android.resource://" + context.getPackageName() + "/drawable/banner");
            if (url == null) {
                return fallback;
            }
            Uri u = Uri.parse(url);
            String stamp = u.getQueryParameter("v");
            String from = u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            if (!from.equals(origin) || u.getPath() == null || !u.getPath().equals("/api/videos/" + id + "/poster")
                    || stamp == null || !STAMP.matcher(stamp).matches()) {
                return fallback;
            }
            String name = id + "-" + stamp + ".jpg";
            File dir = dir(context);
            File file = new File(dir, name);
            if (!file.isFile()) {
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    return fallback;
                }
                if (!download(url, cookie, agent, file)) {
                    return fallback;
                }
                // The film's older pictures go.
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.getName().startsWith(id + "-") && !f.getName().equals(name)) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
            }
            return new Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(PosterProvider.authority(context))
                    .appendPath(name).build();
        }

        private static boolean download(String url, String cookie, String agent, File to) {
            File part = new File(to.getPath() + ".part");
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
                if (c.getResponseCode() != 200) {
                    Log.i(TAG, "watch next: picture HTTP " + c.getResponseCode());
                    return false;
                }
                long total = 0;
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[16 * 1024];
                    for (int n; (n = in.read(buf)) > 0; ) {
                        total += n;
                        if (total > POSTER_MOST_BYTES) {
                            throw new java.io.IOException("picture too large");
                        }
                        out.write(buf, 0, n);
                    }
                }
                return total > 0 && part.renameTo(to);
            } catch (java.io.IOException | RuntimeException e) {
                Log.i(TAG, "watch next: picture not fetched: " + e.getMessage());
                return false;
            } finally {
                if (c != null) {
                    c.disconnect();
                }
                //noinspection ResultOfMethodCallIgnored
                part.delete();
            }
        }
    }
}
