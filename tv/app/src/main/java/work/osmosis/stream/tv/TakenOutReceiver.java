package work.osmosis.stream.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.tv.TvContract;

/**
 * The TV says the owner took one of the app's films out of its "Continue watching" row. It stays out until the
 * film is watched further ({@link WatchNext}).
 */
public final class TakenOutReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!TvContract.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED.equals(intent.getAction())) {
            return;
        }
        long rowId = intent.getLongExtra(TvContract.EXTRA_WATCH_NEXT_PROGRAM_ID, -1);
        if (rowId > 0) {
            WatchNext.takenOut(context, rowId);
        }
    }
}
