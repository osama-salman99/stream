package work.osmosis.stream.tv;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Hands the films' pictures in the "Continue watching" row to the TV's home screen, which cannot sign in to
 * Stream itself. It gives out nothing but those pictures, only to read, and only by their exact names.
 */
public final class PosterProvider extends ContentProvider {
    private static final Pattern NAME = Pattern.compile("\\d{1,12}-[A-Za-z0-9]{1,16}\\.jpg");

    static String authority(Context context) {
        return context.getPackageName() + ".posters";
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        List<String> path = uri.getPathSegments();
        if (!"r".equals(mode) || path.size() != 1 || !NAME.matcher(path.get(0)).matches()) {
            throw new FileNotFoundException();
        }
        File file = new File(WatchNext.Posters.dir(getContext()), path.get(0));
        if (!file.isFile()) {
            throw new FileNotFoundException();
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
