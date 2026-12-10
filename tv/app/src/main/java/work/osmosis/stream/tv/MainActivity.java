package work.osmosis.stream.tv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.DefaultTimeBar;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.TimeBar;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Formatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Stream on a TV. The app is a window onto Stream (stream.<site>, set when it is built): the page draws the library and is moved through
 * with the remote; this app adds the three things a page cannot do well on a TV:
 *
 * <ul>
 * <li>it plays a video with the TV's own player (MKV, HEVC and surround sound included), started by the page
 *     through {@code window.StreamTV.play};</li>
 * <li>it installs its own updates from {@code /tv.apk}, always through the TV's own "update this app?" question;</li>
 * <li>it says so plainly when Stream cannot be reached, and tries again by itself.</li>
 * </ul>
 *
 * It only ever opens Stream and the sign-in page, and it keeps nothing but the sign-in cookie.
 */
@OptIn(markerClass = UnstableApi.class)
public class MainActivity extends Activity {

    private static final String TAG = "StreamTV";
    private static final String STREAM = BuildConfig.STREAM_URL;
    private static final String SIGN_IN_HOST = BuildConfig.SIGN_IN_HOST;
    /** The account this TV signs in as; it can only watch. Its name is filled in, the password is typed once. */
    private static final String ACCOUNT = BuildConfig.ACCOUNT;
    private static final String INSTALL_RESULT = "work.osmosis.stream.tv.INSTALL_RESULT";
    private static final long LARGEST_INSTALLER = 200L * 1024 * 1024;
    private static final long RETRY_EVERY_MS = 6_000;
    private static final long REPORT_EVERY_MS = 10_000;

    private final Handler main = new Handler(Looper.getMainLooper());

    private WebView web;
    private View offline;
    private Button retry;
    private View stage;
    private PlayerView playerView;
    private TextView title;
    private View trouble;
    private TextView troubleWhy;
    private DefaultTimeBar timeBar;
    private View preview;
    private ImageView previewPicture;
    private TextView previewTime;
    private View subtitles;
    private View playPause;

    private ExoPlayer player;
    private String playingId;
    /** True while the remote's arrows move through the player's buttons; false while they choose a place in the film. */
    private boolean browsing;
    private long lastJump;
    /** A place on the time bar is being chosen (the arrows move it; it is gone to a second after the last press). */
    private boolean scrubbing;
    /** The controls are on screen, or on their way in or out. */
    private boolean controlsShown;
    /** Which small picture the preview holds: -1 none (the time alone), -2 not set up yet. */
    private int previewShown = -2;
    private Storyboard storyboard;
    private final StringBuilder timeText = new StringBuilder();
    private final Formatter timeFormat = new Formatter(timeText, Locale.getDefault());

    /** Where Stream is. Always the real site; only a test build can be pointed at a test copy of it. */
    private String stream = STREAM;

    private boolean loadFailed;
    /** Stream's page has finished loading and can be spoken to. */
    private boolean pageReady;
    /** A film chosen in the TV's "Continue watching" row, kept until the page can be asked to play it. */
    private String resumeFilm;
    private WatchNext watchNext;
    private boolean updating;
    private boolean started;

    // ── Start and stop ──

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        web = findViewById(R.id.web);
        offline = findViewById(R.id.offline);
        retry = findViewById(R.id.retry);
        stage = findViewById(R.id.stage);
        playerView = findViewById(R.id.player);
        title = findViewById(R.id.title);
        trouble = findViewById(R.id.trouble);
        troubleWhy = findViewById(R.id.trouble_why);

        watchNext = new WatchNext(this);
        storyboard = new Storyboard(main);
        setUpPage();
        setUpPlayerView();
        retry.setOnClickListener(v -> tryAgain());

        IntentFilter results = new IntentFilter(INSTALL_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installResult, results, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installResult, results);
        }

        testHooks(getIntent());
        askedToResume(getIntent());
        Log.i(TAG, "version " + BuildConfig.VERSION_CODE + ", browser " + web.getSettings().getUserAgentString());
        web.loadUrl(stream + "/");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (testHooks(intent)) {
            tryAgain();
        }
        askedToResume(intent);
    }

    /** Opened from the TV's "Continue watching" row: the page plays that film from where it was left. */
    private void askedToResume(Intent intent) {
        if (intent == null || !WatchNext.ACTION_RESUME.equals(intent.getAction())) {
            return;
        }
        String id = intent.getStringExtra(WatchNext.EXTRA_FILM);
        if (!WatchNext.validId(id)) {
            Log.i(TAG, "resume refused");
            return;
        }
        Log.i(TAG, "resume " + id);
        resumeFilm = id;
        passOnResume();
    }

    private void passOnResume() {
        if (resumeFilm != null && pageReady && !loadFailed && onStream()) {
            tellPage("resume&&window.streamTv.resume(" + JSONObject.quote(resumeFilm) + ")");
            resumeFilm = null;
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        // Back on screen: the page opens its line to the phone again.
        tellPage("away(false)");
        if (offline.getVisibility() == View.VISIBLE) {
            main.removeCallbacks(retryByItself);
            main.postDelayed(retryByItself, 1_000);
        }
    }

    @Override
    protected void onStop() {
        started = false;
        main.removeCallbacks(retryByItself);
        // Leaving the app (Home, the TV going to sleep) pauses the film and saves where it stands.
        if (player != null) {
            player.pause();
            report("progress", false);
        }
        // Off screen: the phone stops showing a TV it cannot steer.
        tellPage("away(true)");
        CookieManager.getInstance().flush();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(installResult);
        } catch (IllegalArgumentException ignored) {
            // never registered
        }
        if (player != null) {
            player.release();
            player = null;
        }
        if (web != null) {
            ((ViewGroup) web.getParent()).removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /**
     * Test builds only (the emulator check, see tv/check): the app can be pointed at a test copy of Stream and
     * handed a sign-in for it when it is started, and the page can be inspected from the machine running the
     * check. None of this exists in the published app.
     */
    private boolean testHooks(Intent intent) {
        if (!BuildConfig.DEBUG || intent == null) {
            return false;
        }
        WebView.setWebContentsDebuggingEnabled(true);
        String copy = intent.getStringExtra("stream");
        if (copy != null) {
            stream = copy;
        }
        String cookie = intent.getStringExtra("cookie");
        if (cookie != null) {
            CookieManager.getInstance().setCookie(stream + "/", "osmosis_sso=" + cookie + "; Path=/");
            CookieManager.getInstance().flush();
        }
        return copy != null || cookie != null;
    }

    // ── The page ──

    private void setUpPage() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportMultipleWindows(false);
        s.setTextZoom(100);
        // Dark pages, like the app itself: the sign-in page follows the TV's setting, and on a TV whose built-in
        // browser is old that setting reads "light" unless it is told. Newer ones take it from the app's dark theme.
        if (Build.VERSION.SDK_INT >= 29 && Build.VERSION.SDK_INT < 33) {
            darkPages(s);
        }
        // The page lays itself out for a TV when it sees this name, and shows "Update the app" from its number.
        s.setUserAgentString(s.getUserAgentString() + " StreamTV/" + BuildConfig.VERSION_CODE);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setBackgroundColor(getColor(R.color.night));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.addJavascriptInterface(new Bridge(), "StreamTV");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "page: " + m.message());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (allowed(request.getUrl())) {
                    return false;
                }
                // Anything else (a link out, the launcher after signing in) is not for this app: back to Stream.
                Log.i(TAG, "not opened: " + request.getUrl().getHost());
                if (request.isForMainFrame()) {
                    view.loadUrl(stream + "/");
                }
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    Log.i(TAG, "page did not load: " + error.getErrorCode() + " " + error.getDescription());
                    showOffline();
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                if (request.isForMainFrame() && response.getStatusCode() >= 500) {
                    Log.i(TAG, "page did not load: HTTP " + response.getStatusCode());
                    showOffline();
                }
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                pageReady = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Uri u = Uri.parse(url);
                Log.i(TAG, "page: " + u.getHost() + (loadFailed ? " (failed)" : ""));
                if (loadFailed) {
                    return;
                }
                pageReady = ofStream(u);
                passOnResume();
                hideOffline();
                if (signIn(u)) {
                    signInHelp();
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // The page's own process was stopped by the TV (short of memory): start the screen afresh.
                Log.i(TAG, "page process gone; starting again");
                recreate();
                return true;
            }
        });
        web.requestFocus();
    }

    /** The app opens two places and nothing else: Stream and the sign-in page. */
    private boolean allowed(Uri u) {
        return ofStream(u) || signIn(u);
    }

    private boolean ofStream(Uri u) {
        if (u == null || u.getScheme() == null || u.getHost() == null) {
            return false;
        }
        String origin = u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        return stream.equals(origin);
    }

    private static boolean signIn(Uri u) {
        return u != null && "https".equals(u.getScheme()) && SIGN_IN_HOST.equals(u.getHost());
    }

    private boolean onStream() {
        return web != null && web.getUrl() != null && ofStream(Uri.parse(web.getUrl()));
    }

    private boolean onSignIn() {
        return web != null && web.getUrl() != null && signIn(Uri.parse(web.getUrl()));
    }

    /**
     * On the sign-in page: the TV's account name is filled in, the keyboard opens on the password, and Up and Down
     * on the remote move between the fields and the buttons.
     */
    private void signInHelp() {
        String js = "(function(){var u=document.getElementById('u')||document.querySelector('input[name=username]');"
                + "var p=document.getElementById('p')||document.querySelector('input[type=password]');"
                + "if(u&&!u.value){u.value=" + JSONObject.quote(ACCOUNT) + ";u.dispatchEvent(new Event('input',{bubbles:true}));}"
                // Up and Down on the remote step through the fields and buttons (left and right stay with the text).
                + "if(!window.streamTvKeys){window.streamTvKeys=1;document.addEventListener('keydown',function(e){"
                + "if(e.key!=='ArrowDown'&&e.key!=='ArrowUp')return;"
                + "var all=[].slice.call(document.querySelectorAll('input:not([type=hidden]),button,a[href]'))"
                + ".filter(function(x){return x.offsetParent!==null&&!x.disabled});"
                + "var n=all[all.indexOf(document.activeElement)+(e.key==='ArrowDown'?1:-1)];"
                + "if(n){e.preventDefault();n.focus();}},true);}"
                + "if(p){p.focus();return 1;}return 0;})()";
        web.evaluateJavascript(js, found -> {
            if (!"1".equals(found) || web == null) {
                return;
            }
            web.requestFocus();
            main.postDelayed(() -> {
                if (onSignIn()) {
                    InputMethodManager keyboard = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    keyboard.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT);
                }
            }, 400);
        });
    }

    @SuppressWarnings("deprecation")
    private static void darkPages(WebSettings s) {
        s.setForceDark(WebSettings.FORCE_DARK_ON);
    }

    // ── Stream cannot be reached ──

    private void showOffline() {
        loadFailed = true;
        retry.setAlpha(1f);
        if (offline.getVisibility() != View.VISIBLE) {
            // The page stays where it is, under this screen: a page drawn while hidden left its posters blank
            // once it was shown again. It only gives up the remote, so the arrows cannot wander onto it.
            offline.setVisibility(View.VISIBLE);
            web.setFocusable(false);
            retry.requestFocus();
        }
        main.removeCallbacks(retryByItself);
        if (started) {
            main.postDelayed(retryByItself, RETRY_EVERY_MS);
        }
    }

    private void hideOffline() {
        main.removeCallbacks(retryByItself);
        if (offline.getVisibility() == View.VISIBLE) {
            offline.setVisibility(View.GONE);
            web.setFocusable(true);
            web.setFocusableInTouchMode(true);
            web.requestFocus();
        }
    }

    private void tryAgain() {
        main.removeCallbacks(retryByItself);
        loadFailed = false;
        retry.setAlpha(.5f);
        web.loadUrl(stream + "/");
    }

    private final Runnable retryByItself = () -> {
        if (started && offline.getVisibility() == View.VISIBLE) {
            tryAgain();
        }
    };

    // ── What the page may ask of the app ──

    private final class Bridge {

        @JavascriptInterface
        public int version() {
            return BuildConfig.VERSION_CODE;
        }

        @JavascriptInterface
        public void play(String url, String name, double startSeconds, String id) {
            main.post(() -> {
                Uri u = url == null ? null : Uri.parse(url);
                // Only Stream's own page may start the player, and only on one of Stream's own videos.
                if (!started || !onStream() || !ofStream(u) || u.getPath() == null || !u.getPath().startsWith("/api/videos/")) {
                    Log.i(TAG, "play refused");
                    return;
                }
                open(url, name == null ? "" : name, Double.isNaN(startSeconds) ? 0 : Math.max(0, startSeconds), id == null ? "" : id);
            });
        }

        /**
         * A press on the owner's phone, passed on by the page: pause, resume, toggle, back, forward, seek (to
         * {@code value} seconds) or stop. Only while the app is on screen, and only on the film already playing.
         */
        @JavascriptInterface
        public void control(String action, double value) {
            main.post(() -> {
                if (!started || !onStream() || action == null) {
                    Log.i(TAG, "control refused");
                    return;
                }
                if ("stop".equals(action)) {
                    close(false);
                    tellState();
                    return;
                }
                if (player == null || stage.getVisibility() != View.VISIBLE) {
                    tellState();
                    return;
                }
                switch (action) {
                    case "pause" -> player.pause();
                    case "resume" -> {
                        if (player.getPlaybackState() == Player.STATE_IDLE) {
                            player.prepare();
                        }
                        player.play();
                    }
                    case "toggle" -> playOrPause();
                    case "back" -> player.seekBack();
                    case "forward" -> player.seekForward();
                    case "seek" -> {
                        if (Double.isNaN(value) || value < 0) {
                            return;
                        }
                        long to = Math.round(value * 1000);
                        long length = player.getDuration();
                        if (length != C.TIME_UNSET && length > 0) {
                            to = Math.min(to, Math.max(0, length - 1000));
                        }
                        player.seekTo(to);
                    }
                    default -> {
                        Log.i(TAG, "control refused: " + action);
                        return;
                    }
                }
                Log.i(TAG, "control " + action);
                if (action.equals("back") || action.equals("forward") || action.equals("seek")) {
                    Log.i(TAG, "jumped to " + player.getCurrentPosition() / 1000 + " s");
                }
                playerView.showController();
                tellState();
            });
        }

        /**
         * The films begun and not finished, newest first, for the TV's "Continue watching" row (a JSON list of
         * id, title, position and duration in seconds, watchedAt, poster). Only from Stream's own page.
         */
        @JavascriptInterface
        public void watchNext(String json) {
            main.post(() -> {
                if (!onStream() || json == null || json.length() > 64 * 1024) {
                    Log.i(TAG, "watch next refused");
                    return;
                }
                watchNext.update(json, stream, CookieManager.getInstance().getCookie(stream + "/"),
                        web.getSettings().getUserAgentString());
            });
        }

        @JavascriptInterface
        public void update(String url) {
            main.post(() -> {
                Uri u = url == null ? null : Uri.parse(url);
                if (!onStream() || !ofStream(u) || !"/tv.apk".equals(u.getPath())) {
                    Log.i(TAG, "update refused");
                    return;
                }
                MainActivity.this.update(url);
            });
        }
    }

    /** What the player is doing, for the owner's phone: the film, where it stands, how long it is, whether it plays. */
    private void tellState() {
        if (player == null || playingId == null || stage.getVisibility() != View.VISIBLE) {
            tellPage("state(null)");
            return;
        }
        long length = player.getDuration();
        double seconds = Math.max(0, player.getCurrentPosition()) / 1000.0;
        double total = length == C.TIME_UNSET ? 0 : length / 1000.0;
        // Not playing once it ended, stopped or failed: the phone then shows Play and a still clock, as the TV does.
        int state = player.getPlaybackState();
        boolean playing = player.getPlayWhenReady() && player.getPlayerError() == null
                && state != Player.STATE_ENDED && state != Player.STATE_IDLE;
        tellPage("state(" + JSONObject.quote(playingId) + String.format(Locale.US, ",%.1f,%.1f,", seconds, total) + playing + ")");
    }

    private void tellPage(String call) {
        if (web != null) {
            web.evaluateJavascript("window.streamTv&&window.streamTv." + call, null);
        }
    }

    // ── The player ──

    private void setUpPlayerView() {
        playerView.setShowNextButton(false);
        playerView.setShowPreviousButton(false);
        playerView.setShowSubtitleButton(true);
        playerView.setFocusable(true);
        playerView.setFocusableInTouchMode(true);
        // The controls are Stream's own (layout/player_controls.xml), found here once the player has drawn them.
        timeBar = playerView.findViewById(androidx.media3.ui.R.id.exo_progress);
        subtitles = playerView.findViewById(androidx.media3.ui.R.id.exo_subtitle);
        playPause = playerView.findViewById(androidx.media3.ui.R.id.exo_play_pause);
        // Where the remote is, in the log (the emulator check reads it: the screen reader's view of it is not reliable).
        View.OnFocusChangeListener lit = (v, has) -> {
            if (has) {
                Log.i(TAG, "remote on " + (v == playPause ? "play/pause" : v == timeBar ? "the time bar" : "a button"));
            }
        };
        playPause.setOnFocusChangeListener(lit);
        timeBar.setOnFocusChangeListener(lit);
        preview = playerView.findViewById(R.id.preview);
        previewPicture = playerView.findViewById(R.id.preview_picture);
        previewTime = playerView.findViewById(R.id.preview_time);
        preview.setClipToOutline(true);
        timeBar.addListener(new TimeBar.OnScrubListener() {
            @Override
            public void onScrubStart(TimeBar bar, long position) {
                scrubbing = true;
                showPreview(position);
            }

            @Override
            public void onScrubMove(TimeBar bar, long position) {
                showPreview(position);
            }

            @Override
            public void onScrubStop(TimeBar bar, long position, boolean canceled) {
                // The player's own controls have gone there already (or not, when cancelled).
                scrubbing = false;
                hidePreview();
                main.post(MainActivity.this::restFocus);
                if (player == null) {
                    return;
                }
                if (canceled) {
                    Log.i(TAG, "place not taken, still at " + player.getCurrentPosition() / 1000 + " s");
                } else {
                    Log.i(TAG, "jumped to " + player.getCurrentPosition() / 1000 + " s");
                }
            }
        });
        playerView.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) visibility -> {
            boolean shown = visibility == View.VISIBLE;
            controlsShown = shown;
            if (shown) {
                main.post(this::restFocus);
            }
            if (!shown) {
                hidePreview();
                browsing = false;
                // The lit button just went away: keep the remote on the player, never on the page behind it.
                if (stage.getVisibility() == View.VISIBLE) {
                    playerView.requestFocus();
                }
            }
        });
    }

    private void open(String url, String name, double startSeconds, String id) {
        if (player != null) {
            // The film it replaces keeps where it was left, as if closed (a phone can send a new one mid-film).
            report("closed", false);
            player.release();
            player = null;
        }
        Log.i(TAG, "play " + id + " from " + Math.round(startSeconds) + " s");
        playingId = id;
        browsing = false;
        scrubbing = false;
        hidePreview();

        // The film is fetched as the signed-in page would fetch it: same cookie, same name.
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(web.getSettings().getUserAgentString())
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(30_000);
        String cookie = CookieManager.getInstance().getCookie(url);
        if (cookie != null) {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cookie", cookie);
            http.setDefaultRequestProperties(headers);
        }
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(http))
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(30_000)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                .setHandleAudioBecomingNoisy(true)
                // Keeps the Wi-Fi awake for the whole film, however long.
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean playing) {
                Log.i(TAG, playing ? "playing" : "not playing");
                stayAwake(playing);
                // Play/Pause changes its symbol (and is briefly unusable while the film fills): keep the remote on it.
                main.post(MainActivity.this::restFocus);
                tellState();
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                // The subtitles button only for a film that has subtitles.
                if (subtitles != null) {
                    subtitles.setVisibility(tracks.containsType(C.TRACK_TYPE_TEXT) ? View.VISIBLE : View.GONE);
                }
            }

            @Override
            public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
                tellState();
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                Log.i(TAG, "player state " + state + " at " + (player == null ? 0 : player.getCurrentPosition() / 1000) + " s");
                if (state == Player.STATE_ENDED) {
                    close(true);
                } else if (state == Player.STATE_READY) {
                    tellState();
                }
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                Log.i(TAG, "player error " + error.getErrorCodeName(), error);
                troubleWhy.setText(error.getErrorCodeName().replace("ERROR_CODE_", "").replace('_', ' ').toLowerCase(Locale.ROOT));
                trouble.setVisibility(View.VISIBLE);
                playerView.hideController();
                tellState();
            }
        });
        playerView.setPlayer(player);
        player.setMediaItem(new MediaItem.Builder().setUri(url)
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(name).build()).build(), Math.round(startSeconds * 1000));
        player.setPlayWhenReady(true);
        player.prepare();

        title.setText(name);
        title.setVisibility(name.isEmpty() ? View.GONE : View.VISIBLE);
        if (subtitles != null) {
            subtitles.setVisibility(View.GONE);
        }
        // The small pictures for the time bar are asked for now, so they are there by the time a place is chosen.
        storyboard.load(stream, id, CookieManager.getInstance().getCookie(stream + "/"), web.getSettings().getUserAgentString());
        trouble.setVisibility(View.GONE);
        stage.setVisibility(View.VISIBLE);
        web.setFocusable(false);
        playerView.requestFocus();
        playerView.showController();
        main.removeCallbacks(reportByItself);
        main.postDelayed(reportByItself, REPORT_EVERY_MS);
        // The phone hears of the new film at once, not only once it starts (that can take seconds).
        tellState();
    }

    /**
     * While a film plays, the TV's screensaver and sleep timer stay away; paused or closed, they work as usual again.
     * Android TV counts only remote presses as activity, so without this a long film was covered by the screensaver.
     */
    private void stayAwake(boolean on) {
        playerView.setKeepScreenOn(on);
    }

    /** Closes the player and hands the page where the film stands, so "Continue" is right at once. */
    private void close(boolean ended) {
        if (stage.getVisibility() != View.VISIBLE) {
            return;
        }
        main.removeCallbacks(reportByItself);
        if (player != null) {
            report("closed", ended);
            player.release();
            player = null;
        }
        stayAwake(false);
        storyboard.stop();
        scrubbing = false;
        hidePreview();
        playerView.setPlayer(null);
        stage.setVisibility(View.GONE);
        trouble.setVisibility(View.GONE);
        browsing = false;
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        Log.i(TAG, "player closed" + (ended ? " at the end" : ""));
        tellState();
    }

    /** Tells the page where the film stands: {@code progress} while it plays, {@code closed} when the player goes. */
    private void report(String what, boolean ended) {
        if (player == null || playingId == null) {
            return;
        }
        long length = player.getDuration();
        double seconds = Math.max(0, player.getCurrentPosition()) / 1000.0;
        double total = length == C.TIME_UNSET ? 0 : length / 1000.0;
        // A film that never started (it could not be played) keeps the place it had.
        if (total <= 0 && seconds <= 0) {
            if ("closed".equals(what)) {
                tellPage("back&&0");
            }
            return;
        }
        String place = JSONObject.quote(playingId) + String.format(Locale.US, ",%.1f,%.1f", seconds, total);
        tellPage("closed".equals(what) ? "closed(" + place + "," + ended + ")" : "progress(" + place + ")");
    }

    private final Runnable reportByItself = new Runnable() {
        @Override
        public void run() {
            if (player != null && player.isPlaying()) {
                report("progress", false);
                tellState();
            }
            if (player != null) {
                main.postDelayed(this, REPORT_EVERY_MS);
            }
        }
    };

    /**
     * Left and right (and the remote's rewind and fast-forward keys) choose a place on the time bar: each press moves
     * it 10 seconds back or 30 on, a held key faster, and a picture of the film there rides above the bar. The film
     * goes there a second after the last press, or at once on OK; Back leaves it where it was.
     */
    private void scrub(boolean forward, KeyEvent e) {
        long now = e.getEventTime();
        if (e.getRepeatCount() > 0 && now - lastJump < 125) {
            return;
        }
        lastJump = now;
        long length = player.getDuration();
        if (timeBar == null || length == C.TIME_UNSET || length <= 0) {
            // The film's length is not known yet: a plain jump.
            jump(forward, e);
            return;
        }
        playerView.showController();
        restFocus();
        if (!scrubbing) {
            timeBar.setPosition(Math.max(0, player.getCurrentPosition()));
        }
        long step = forward ? 30_000 : 10_000;
        if (e.getRepeatCount() > 0) {
            // Held down, it crosses a long film in about fifteen seconds.
            step = Math.max(step, length / 120);
        }
        timeBar.setKeyTimeIncrement(step);
        timeBar.onKeyDown(forward ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT, e);
    }

    /** Goes to the place being chosen now, without waiting for the second to pass. */
    private void takePlace(KeyEvent e) {
        timeBar.onKeyDown(KeyEvent.KEYCODE_DPAD_CENTER, e);
    }

    /** Leaves the film where it is (Back while choosing a place). */
    private void dropPlace() {
        timeBar.setEnabled(false);
        timeBar.setEnabled(true);
    }

    /** The picture of the film at the place being chosen, above that place on the bar, with its time on it. */
    private void showPreview(long ms) {
        if (preview == null || player == null) {
            return;
        }
        previewTime.setText(Util.getStringForTime(timeText, timeFormat, ms));
        Storyboard.Sheet sheet = storyboard.sheet();
        int index = sheet == null ? -1 : sheet.index(ms);
        if (index != previewShown) {
            previewShown = index;
            if (sheet == null) {
                // No picture (yet): the time alone, as a small chip above the bar.
                previewPicture.setImageDrawable(null);
                previewPicture.setVisibility(View.GONE);
                preview.setBackground(null);
                preview.setForeground(null);
            } else {
                Bitmap picture = sheet.picture(index);
                previewPicture.setImageBitmap(picture);
                previewPicture.setVisibility(View.VISIBLE);
                preview.setBackgroundResource(R.drawable.preview_back);
                preview.setForeground(getDrawable(R.drawable.preview_ring));
            }
        }
        Log.i(TAG, "preview " + playingId + " at " + ms / 1000 + " s" + (sheet == null ? ", time only" : ""));

        // Centred over the place on the bar, kept inside the screen's safe edges.
        preview.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int width = preview.getMeasuredWidth();
        View lane = (View) preview.getParent();
        int[] laneAt = new int[2];
        int[] barAt = new int[2];
        lane.getLocationInWindow(laneAt);
        timeBar.getLocationInWindow(barAt);
        // The bar is drawn inside the view's padding and half the largest knob in from each end (as DefaultTimeBar does).
        int inset = (Math.round(24 * getResources().getDisplayMetrics().density) + 1) / 2;
        int from = barAt[0] - laneAt[0] + timeBar.getPaddingLeft() + inset;
        int span = timeBar.getWidth() - timeBar.getPaddingLeft() - timeBar.getPaddingRight() - 2 * inset;
        long length = Math.max(1, player.getDuration());
        float x = from + span * Math.min(1f, Math.max(0f, ms / (float) length)) - width / 2f;
        preview.setTranslationX(Math.max(0, Math.min(lane.getWidth() - width, x)));
        // It appears at once with the first press (a fade-in lagged behind the press on a slow TV); it fades out.
        preview.animate().cancel();
        preview.setAlpha(1f);
        preview.setVisibility(View.VISIBLE);
    }

    private void hidePreview() {
        previewShown = -2;
        if (preview != null && preview.getVisibility() == View.VISIBLE) {
            preview.animate().cancel();
            preview.animate().alpha(0f).setDuration(180).withEndAction(() -> preview.setVisibility(View.INVISIBLE)).start();
        }
    }

    private void jump(boolean forward, KeyEvent e) {
        // A held arrow keeps jumping, four times a second at most, so the film is not asked for on every repeat.
        long now = e.getEventTime();
        if (e.getRepeatCount() > 0 && now - lastJump < 250) {
            return;
        }
        lastJump = now;
        if (forward) {
            player.seekForward();
        } else {
            player.seekBack();
        }
        Log.i(TAG, "jumped to " + player.getCurrentPosition() / 1000 + " s");
        playerView.showController();
    }

    /**
     * While the arrows choose places in the film (not moving through the buttons), the lit button is Play/Pause, as
     * that is what OK does. The controls fading out and back could leave the time bar lit instead.
     */
    private void restFocus() {
        if (!browsing && stage.getVisibility() == View.VISIBLE && playPause != null && playerView.isControllerFullyVisible()
                && playPause.isShown() && !playPause.isFocused()) {
            playPause.requestFocus();
        }
    }

    private void playOrPause() {
        if (player.getPlaybackState() == Player.STATE_IDLE) {
            player.prepare();
        }
        if (player.getPlayWhenReady()) {
            player.pause();
        } else {
            player.play();
        }
        playerView.showController();
        restFocus();
    }

    // ── The remote ──

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (stage.getVisibility() != View.VISIBLE) {
            return super.dispatchKeyEvent(e);
        }
        int key = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean first = down && e.getRepeatCount() == 0;
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_SPACE;
        if (trouble.getVisibility() == View.VISIBLE || player == null) {
            // "Can't play this video": OK closes it, like Back.
            if (ok) {
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    close(false);
                }
                return true;
            }
            return key == KeyEvent.KEYCODE_BACK ? super.dispatchKeyEvent(e) : true;
        }
        switch (key) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (first) {
                    playOrPause();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (first) {
                    player.play();
                    playerView.showController();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (first) {
                    player.pause();
                    playerView.showController();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (first) {
                    close(false);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (down) {
                    scrub(true, e);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (down) {
                    scrub(false, e);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                // Up or down goes to the player's own buttons (subtitles, sound, the time bar) until they hide again.
                if (down) {
                    browsing = true;
                }
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                // Also with the remote on the time bar itself: the same steps either way.
                if (!browsing || timeBar.isFocused()) {
                    if (down) {
                        scrub(key == KeyEvent.KEYCODE_DPAD_RIGHT, e);
                    }
                    return true;
                }
                break;
            default:
                if (ok && scrubbing) {
                    // OK while a place is being chosen goes there at once.
                    if (first) {
                        takePlace(e);
                    }
                    return true;
                }
                if (ok && !browsing) {
                    if (first) {
                        playOrPause();
                    }
                    return true;
                }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        if (stage.getVisibility() == View.VISIBLE) {
            if (scrubbing && player != null) {
                // Back while choosing a place: the film stays where it is.
                dropPlace();
                return;
            }
            // First Back puts the player's buttons away, the next one closes the film.
            // Still fading in counts as shown: on a slow TV the fade takes a while, and Back then closed the film.
            if (trouble.getVisibility() != View.VISIBLE && player != null && controlsShown && browsing) {
                playerView.hideController();
            } else {
                close(false);
            }
            return;
        }
        if (offline.getVisibility() != View.VISIBLE && onStream()) {
            // The page closes what it has open (a sheet); with nothing open, Back leaves the app.
            web.evaluateJavascript("(window.streamTv&&window.streamTv.back())?1:0", closed -> {
                if (!"1".equals(closed)) {
                    finish();
                }
            });
            return;
        }
        finish();
    }

    // ── Updating the app ──

    /**
     * Fetches the newer installer straight into the TV's installer and hands it over. The TV then asks
     * "update this app?" itself; saying yes closes the app, and "Open" on that screen starts the new one.
     */
    private void update(String url) {
        if (updating) {
            return;
        }
        updating = true;
        tellPage("updateState('downloading',0)");
        String name = web.getSettings().getUserAgentString();
        new Thread(() -> {
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            int id = -1;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15_000);
                c.setReadTimeout(30_000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", name);
                if (c.getResponseCode() != 200) {
                    throw new IOException("HTTP " + c.getResponseCode());
                }
                long size = c.getContentLengthLong();
                if (size > LARGEST_INSTALLER) {
                    throw new IOException("too large: " + size);
                }
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(getPackageName());
                if (size > 0) {
                    params.setSize(size);
                }
                id = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    try (InputStream in = c.getInputStream();
                         OutputStream out = session.openWrite("stream-tv.apk", 0, size > 0 ? size : -1)) {
                        byte[] buffer = new byte[64 * 1024];
                        long done = 0;
                        int shown = -1;
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            done += n;
                            if (done > LARGEST_INSTALLER) {
                                throw new IOException("too large");
                            }
                            out.write(buffer, 0, n);
                            int percent = size > 0 ? (int) (done * 100 / size) : 0;
                            if (percent != shown) {
                                shown = percent;
                                main.post(() -> tellPage("updateState('downloading'," + percent + ")"));
                            }
                        }
                        session.fsync(out);
                    }
                    Intent result = new Intent(INSTALL_RESULT).setPackage(getPackageName());
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    session.commit(PendingIntent.getBroadcast(this, id, result, flags).getIntentSender());
                    Log.i(TAG, "update handed to the TV's installer");
                }
            } catch (Exception e) {
                Log.i(TAG, "update failed: " + e);
                if (id >= 0) {
                    try {
                        installer.abandonSession(id);
                    } catch (RuntimeException ignored) {
                        // already gone
                    }
                }
                main.post(() -> {
                    updating = false;
                    tellPage("updateState('failed',0)");
                });
            }
        }, "update").start();
    }

    /** What the TV's installer answers: first "ask the person", then how it went. */
    private final BroadcastReceiver installResult = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            Log.i(TAG, "install status " + status + " " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent ask = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (ask != null) {
                    tellPage("updateState('installing',100)");
                    startActivity(ask);
                    return;
                }
                status = PackageInstaller.STATUS_FAILURE;
            }
            if (status == PackageInstaller.STATUS_SUCCESS) {
                return;
            }
            updating = false;
            // Saying no to the TV's question is not a failure: the button simply offers the update again.
            tellPage(status == PackageInstaller.STATUS_FAILURE_ABORTED ? "updateState('',0)" : "updateState('failed',0)");
        }
    };
}
