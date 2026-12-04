package pl.Soundwave.apka;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * Przechowuje adres API i token sesji, żeby natywny odtwarzacz (Android Auto)
 * mógł korzystać z tego samego konta co aplikacja w telefonie — oraz ostatnią
 * sesję odtwarzacza z telefonu, żeby auto mogło ją wznowić.
 *
 * Token NIE jest przekazywany przez JavascriptInterface — MainActivity odczytuje
 * go z localStorage przez evaluateJavascript i zapisuje tutaj. Ta droga jest
 * jednokierunkowa i nie zależy od mostu Capacitora, który potrafił się nie
 * zarejestrować (patrz historia MediaSession w v101).
 */
public final class SoundwaveAuth {

    private static final String TAG = "SoundwaveAuth";
    private static final String PREFS = "soundwave_auth";
    private static final String PREFS_PLAYER = "soundwave_player";
    private static final String DEFAULT_API = "https://muzyka.komodaoskara.pl";

    private SoundwaveAuth() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String api(Context ctx) {
        String v = prefs(ctx).getString("api", "");
        return (v == null || v.isEmpty()) ? DEFAULT_API : v;
    }

    public static String token(Context ctx) {
        String v = prefs(ctx).getString("token", "");
        return v == null ? "" : v;
    }

    public static boolean hasToken(Context ctx) {
        return !token(ctx).isEmpty();
    }

    /**
     * Ostatnia sesja odtwarzacza z aplikacji w telefonie (localStorage sw_session,
     * JSON). Android Auto wznawia z niej, gdy sam nie grał nic nowszego.
     */
    public static String webSession(Context ctx) {
        String v = prefs(ctx).getString("web_session", "");
        return v == null ? "" : v;
    }

    public static void save(Context ctx, String api, String token) {
        if (token == null) token = "";
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (api != null && !api.isEmpty()) e.putString("api", api);
        e.putString("token", token);
        e.apply();
    }

    /**
     * Odczytuje adres API i token z localStorage strony i zapisuje je lokalnie.
     *
     * Ten kawałek JS celowo mieszka w pliku .java, a nie w łatce tekstowej
     * w workflow — przy trzech poziomach cudzysłowów (YAML → Python → Java → JS)
     * każda zmiana byłaby zgadywanką.
     */
    public static void syncFromWebView(final Context ctx, WebView webView) {
        if (webView == null) return;
        final String js =
            "(function(){try{return JSON.stringify({"
          + "api:(typeof API!=='undefined'?API:''),"
          + "token:(localStorage.getItem('sw_token')||''),"
          + "session:(localStorage.getItem('sw_session')||'')"
          + "});}catch(e){return '{}';}})()";
        try {
            webView.evaluateJavascript(js, new ValueCallback<String>() {
                @Override public void onReceiveValue(String value) {
                    saveFromJs(ctx, value);
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "syncFromWebView: " + e);
        }
    }

    /**
     * Zamienia ostatnią sesję z Android Auto (soundwave_player.state) na format
     * localStorage.sw_session (v2) rozumiany przez frontend aplikacji.
     */
    public static String nativeSessionAsWebJson(Context ctx) {
        try {
            String raw = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_PLAYER, Context.MODE_PRIVATE)
                    .getString("state", "");
            if (raw == null || raw.isEmpty()) return "";
            JSONObject st = new JSONObject(raw);
            JSONArray items = st.optJSONArray("items");
            long savedAt = st.optLong("savedAt", 0);
            if (items == null || items.length() == 0 || savedAt <= 0) return "";
            int idx = st.optInt("index", 0);
            if (idx < 0 || idx >= items.length()) idx = 0;
            JSONObject cur = items.optJSONObject(idx);
            if (cur == null || cur.optString("id", "").isEmpty()) return "";
            long posMs = Math.max(0, st.optLong("positionMs", 0));
            double curSec = Math.floor(posMs / 100.0) / 10.0;
            JSONObject web = new JSONObject();
            web.put("v", 2);
            web.put("cur", cur);
            web.put("queue", items);
            web.put("qIdx", idx);
            web.put("currentTime", curSec);
            web.put("savedAt", savedAt);
            return web.toString();
        } catch (Exception e) {
            Log.w(TAG, "nativeSessionAsWebJson: " + e);
            return "";
        }
    }

    /**
     * Dwukierunkowa synchronizacja między WebView a Android Auto (wywoływana w
     * MainActivity.onResume oraz po zatrzymaniu odtwarzania w aucie):
     * - jeśli sesja z Android Auto jest nowsza niż sw_session na telefonie (i telefon
     *   nie gra aktywnie czegoś innego), wgrywa ją do localStorage oraz odświeża
     *   odtwarzacz w aplikacji przez window._swApplyNativeSession;
     * - w przeciwnym razie odczytuje stan z telefonu tak jak syncFromWebView.
     */
    public static void syncWithWebView(final Context ctx, final WebView webView) {
        if (webView == null) return;
        final String nativeJson = nativeSessionAsWebJson(ctx);
        final String expectedToken = token(ctx);
        if (nativeJson.isEmpty() || expectedToken.isEmpty()) {
            syncFromWebView(ctx, webView);
            return;
        }
        final String js =
            "(function(){try{"
          + "var tok=localStorage.getItem('sw_token')||'';"
          + "var api=(typeof API!=='undefined'?API:'');"
          + "var nat=JSON.parse(" + JSONObject.quote(nativeJson) + ");"
          + "var exp=" + JSONObject.quote(expectedToken) + ";"
          + "if(tok && tok===exp && nat && nat.savedAt){"
          +   "var curS=null;try{curS=JSON.parse(localStorage.getItem('sw_session')||'null');}catch(e){}"
          +   "var curTs=(curS&&curS.savedAt)?Number(curS.savedAt):0;"
          +   "var playing=(typeof aud!=='undefined'&&aud&&!aud.paused);"
          +   "if(!playing && nat.savedAt>curTs){"
          +     "if(typeof window._swApplyNativeSession==='function'){window._swApplyNativeSession(nat);}"
          +     "else{localStorage.setItem('sw_session',JSON.stringify(nat));}"
          +   "}"
          + "}"
          + "return JSON.stringify({api:api,token:tok,session:(localStorage.getItem('sw_session')||'')});"
          + "}catch(e){return '{}';}})()";
        try {
            webView.evaluateJavascript(js, new ValueCallback<String>() {
                @Override public void onReceiveValue(String value) {
                    saveFromJs(ctx, value);
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "syncWithWebView: " + e);
        }
    }

    /** Bezpieczne wywołanie syncWithWebView z dowolnego wątku (np. z SoundwaveMediaService). */
    public static void pushNativeToWebView(final Context ctx, final WebView webView) {
        if (webView == null) return;
        try {
            webView.post(new Runnable() {
                @Override public void run() {
                    syncWithWebView(ctx, webView);
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "pushNativeToWebView: " + e);
        }
    }

    /**
     * Zapisuje dane zwrócone przez evaluateJavascript.
     *
     * evaluateJavascript oddaje wynik zakodowany jako JSON, więc string z JS
     * przychodzi jako string JSON-owy ZAWIERAJĄCY JSON — stąd podwójne
     * parsowanie. Bez tego dostalibyśmy dosłowne cudzysłowy w tokenie.
     */
    public static void saveFromJs(Context ctx, String jsResult) {
        if (jsResult == null || jsResult.isEmpty() || "null".equals(jsResult)) return;
        try {
            Object first = new JSONTokener(jsResult).nextValue();
            String inner = (first instanceof String) ? (String) first : jsResult;
            JSONObject o = new JSONObject(inner);
            String token = o.optString("token", "");
            if (token.isEmpty()) return;                    // niezalogowany — nie kasujemy starego
            save(ctx, o.optString("api", ""), token);
            String session = o.optString("session", "");
            if (!session.isEmpty()) {
                prefs(ctx).edit().putString("web_session", session).apply();
            }
            Log.d(TAG, "Dane logowania przekazane do odtwarzacza natywnego");
        } catch (Exception e) {
            Log.w(TAG, "Nie udało się odczytać danych logowania: " + e);
        }
    }
}
