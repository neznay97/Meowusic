package ru.family.player;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * ВК Музыка без сайта ВК.
 * Окно ВК показывается только для входа (QR / подтверждение в приложении ВК / пароль — на странице самого ВК).
 * После входа берём токен так же, как его берёт сам vk.com (login.vk.com/?act=web_token по кукам входа),
 * и запрашиваем списки треков через API ВК. Играет их наш плеер.
 */
@CapacitorPlugin(name = "VkView")
public class VkPlugin extends Plugin {

    private static final String LOGIN_URL = "https://vk.ru/login";
    private static final String WEB_APP_ID = "6287487";        // веб-версия vk.com
    private static final String API_V = "5.274";
    private static final String DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static VkPlugin instance;
    /** Раньше музыку ВК играл сайт ВК; теперь всё играет наш плеер, так что всегда false. */
    static volatile boolean vkActive = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private LinearLayout root;
    private WebView web;

    private String token;
    private long tokenExp;   // мс
    private long uid;

    @Override
    public void load() { instance = this; }

    // ---------- вызовы из JS ----------

    /** Запрос к API ВК: {method, params} → {data: "<json-строка ответа>", uid}. Без входа — reject("auth"). */
    @PluginMethod
    public void api(PluginCall call) {
        String method = call.getString("method", "");
        JSObject params = call.getObject("params", new JSObject());
        net.execute(() -> {
            try {
                String tok = token(false);
                String res = callApi(method, params, tok);
                if (isAuthError(res)) { tok = token(true); res = callApi(method, params, tok); }
                if (isAuthError(res)) throw new AuthException();
                JSObject out = new JSObject();
                out.put("data", res);
                out.put("uid", uid);
                call.resolve(out);
            } catch (AuthException e) {
                call.reject("auth: " + e.getMessage(), "auth");
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()), "net");
            }
        });
    }

    /** Окно входа в ВК. Закрывается само, как только вход удался (событие vkAuth). */
    @PluginMethod
    public void login(PluginCall call) {
        main.post(() -> {
            ensureView();
            root.setVisibility(View.VISIBLE);
            root.bringToFront();
            skipDone = false;
            web.loadUrl(LOGIN_URL);
            call.resolve();
        });
    }

    @PluginMethod
    public void show(PluginCall call) { login(call); }

    @PluginMethod
    public void hide(PluginCall call) {
        main.post(() -> { hideView(); call.resolve(); });
    }

    @PluginMethod
    public void logout(PluginCall call) {
        token = null; tokenExp = 0; uid = 0;
        main.post(() -> {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            if (web != null) web.clearCache(true);
            call.resolve();
        });
    }

    /** Старые методы (когда играл сайт ВК) — оставлены, чтобы старый JS не падал. */
    @PluginMethod public void pause(PluginCall call) { call.resolve(); }
    @PluginMethod public void control(PluginCall call) { call.resolve(); }

    // ---------- из MainActivity и сервиса ----------

    static boolean handleBack() {
        VkPlugin p = instance;
        if (p == null || p.root == null || p.root.getVisibility() != View.VISIBLE) return false;
        if (p.web.canGoBack()) p.web.goBack(); else p.hideView();
        return true;
    }

    static void remote(String action) { /* музыку ВК теперь играет наш плеер */ }

    // ---------- токен и API ----------

    private static class AuthException extends Exception {
        AuthException() { super("нет входа"); }
        AuthException(String m) { super(m); }
    }

    /**
     * Токен: сначала по кукам напрямую, а если не вышло — просим саму страницу vk.com
     * сделать тот же запрос, что делает сайт (браузер сам подставит все куки входа).
     * onPage=true — выполнить на открытой сейчас странице (окно входа), иначе тихо открыть vk.com в фоне.
     */
    private synchronized String token(boolean force) throws Exception { return token(force, false); }

    private synchronized String token(boolean force, boolean onPage) throws Exception {
        if (!force && token != null && System.currentTimeMillis() < tokenExp - 60_000) return token;
        try { return parseToken(nativeTokenJson()); }
        catch (AuthException e) { return parseToken(pageTokenJson(onPage)); }
    }

    /**
     * На странице vk.com: 1) тот же запрос токена, что делает сайт; 2) если не дали — ищем токен,
     * который сайт уже хранит у себя (localStorage / sessionStorage / код страницы).
     */
    private static final String TOKEN_JS =
        "(function(){function send(o){FPVK.token(JSON.stringify(o))}" +
        "var found=null,keys=[];" +
        "try{[localStorage,sessionStorage].forEach(function(s){for(var i=0;i<s.length;i++){var k=s.key(i),v=s.getItem(k)||'';keys.push(k);" +
        "var m=!found&&v.match(/vk1\\.a\\.[\\w\\-]+/);if(m)found=m[0]}})}catch(e){}" +
        "if(!found){try{var m=document.documentElement.innerHTML.match(/vk1\\.a\\.[\\w\\-]+/);if(m)found=m[0]}catch(e){}}" +
        "function fin(o){if(o.type!=='okay'&&found)o={type:'okay',data:{access_token:found}};" +
        "if(o.type!=='okay')o.error_info=(o.error_info||'нет токена')+' | '+location.host+' | ключей: '+keys.length;send(o)}" +
        "var D=/vk\\.ru$/.test(location.hostname)?'vk.ru':'vk.com';" +
        "try{fetch('https://login.'+D+'/?act=web_token',{method:'POST',credentials:'include'," +
        "headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'version=1&app_id=" + WEB_APP_ID + "'})" +
        ".then(function(r){return r.text()}).then(function(t){var o;try{o=JSON.parse(t)}catch(e){o={type:'error',error_info:'ответ: '+t.slice(0,60)}}fin(o)})" +
        ".catch(function(e){fin({type:'error',error_info:'fetch: '+e})})}catch(e){fin({type:'error',error_info:String(e)})}})()";

    /**
     * Стартовый экран входа ВК с QR-кодом: один раз жмём «Другие способы входа» (номер / почта / приложение ВК).
     * Только один раз за открытие окна и только эту кнопку: дальше человек всё делает сам,
     * иначе автоклик на следующих экранах мог бы лишний раз запрашивать код — ВК за это блокирует ([9]).
     */
    private static final String SKIP_QR_JS =
        "(function(n){if(window.__fpskip)return;window.__fpskip=1;function f(){" +
        "if(document.querySelector('input[type=tel],input[type=password],input[name=login],input[autocomplete=one-time-code]')){FPVK.skipped();return}" +
        "var b=[].slice.call(document.querySelectorAll('button,a,[role=button]')).filter(function(e){" +
        "return e.offsetWidth&&/^\\s*(other sign-in options|другие способы входа|войти другим способом)\\s*$/i.test(e.innerText||'')})[0];" +
        "if(b){FPVK.skipped();b.click();return}if(n-->0)setTimeout(f,500)}f()})(20)";
    private volatile boolean skipDone;

    /** До загрузки страниц vk.com: подхватываем ответ на запрос токена, который делает сам сайт. */
    private static final String SNIFF_JS =
        "(function(){if(window.__fpvk)return;window.__fpvk=1;" +
        "function chk(u,t){try{if(String(u).indexOf('act=web_token')>=0&&window.FPVK)FPVK.seen(t)}catch(e){}}" +
        "var f=window.fetch;if(f)window.fetch=function(i,o){var p=f.apply(this,arguments);" +
        "try{var u=typeof i==='string'?i:(i&&i.url)||'';if(u.indexOf('act=web_token')>=0)p.then(function(r){r.clone().text().then(function(t){chk(u,t)})})}catch(e){}return p};" +
        "var X=XMLHttpRequest.prototype,op=X.open,sd=X.send;X.open=function(m,u){this.__fpu=u;return op.apply(this,arguments)};" +
        "X.send=function(){var x=this;if(x.__fpu&&String(x.__fpu).indexOf('act=web_token')>=0)x.addEventListener('load',function(){chk(x.__fpu,x.responseText)});return sd.apply(this,arguments)}" +
        "})()";

    private volatile String pageResult;
    private volatile java.util.concurrent.CountDownLatch latch;
    private volatile boolean pendingTokenJs = false;

    private class Bridge {
        @android.webkit.JavascriptInterface
        public void skipped() { skipDone = true; }

        @android.webkit.JavascriptInterface
        public void token(String s) {
            pageResult = s;
            java.util.concurrent.CountDownLatch l = latch;
            if (l != null) l.countDown();
        }

        /** Сам сайт получил токен — забираем, и если открыто окно входа, закрываем его. */
        @android.webkit.JavascriptInterface
        public void seen(String s) {
            try {
                synchronized (VkPlugin.this) { parseToken(s); }
                main.post(() -> {
                    if (overlayVisible()) hideView();
                    notifyListeners("vkAuth", new JSObject());
                });
            } catch (Exception ignored) { }
        }
    }

    private boolean overlayVisible() { return root != null && root.getVisibility() == View.VISIBLE; }

    private String pageTokenJson(boolean onPage) throws Exception {
        java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
        final String[] skip = { null };
        latch = l;
        pageResult = null;
        main.post(() -> {
            ensureView();
            String u = web.getUrl() == null ? "" : web.getUrl();
            if (isVkPage(u)) web.evaluateJavascript(TOKEN_JS, null);
            else if (overlayVisible()) { skip[0] = "идёт вход"; l.countDown(); }   // не мешаем входу
            else { pendingTokenJs = true; web.loadUrl("https://" + vkDomain + "/robots.txt"); }   // окно скрыто — тихо
        });
        if (!l.await(20, java.util.concurrent.TimeUnit.SECONDS)) throw new AuthException("ВК не ответил");
        if (skip[0] != null) throw new AuthException(skip[0]);
        return pageResult;
    }

    private String parseToken(String json) throws Exception {
        JSONObject o = new JSONObject(json == null ? "{}" : json);
        if (!"okay".equals(o.optString("type"))) throw new AuthException(o.optString("error_info", "нет входа"));
        JSONObject d = o.getJSONObject("data");
        token = d.getString("access_token");
        uid = d.optLong("user_id", 0);
        long exp = d.optLong("expires", 0);
        tokenExp = exp > 0 ? exp * 1000 : System.currentTimeMillis() + 30 * 60_000;
        return token;
    }

    /** ВК переехал на vk.ru (vk.com перекидывает туда); токен выдаёт login.<домен> только своему сайту. */
    private static volatile String vkDomain = "vk.ru";

    /** Есть ли сессия ВК (кука remixsid появляется только после входа). */
    private static boolean hasSession() {
        for (String d : new String[] { "https://vk.ru/", "https://vk.com/" }) {
            String c = CookieManager.getInstance().getCookie(d);
            if (c != null && c.matches("(?s).*\\bremixsid=[^;D][^;]*.*")) return true;   // не пустая и не DELETED
        }
        return false;
    }

    private static boolean isVkPage(String url) {
        if (url == null) return false;
        String h = Uri.parse(url).getHost();
        return "vk.ru".equals(h) || "vk.com".equals(h);
    }

    private String nativeTokenJson() throws Exception {
        String other = vkDomain.equals("vk.ru") ? "vk.com" : "vk.ru";
        for (String d : new String[] { vkDomain, other }) {
            String cookies = CookieManager.getInstance().getCookie("https://login." + d + "/");
            if (cookies == null || cookies.isEmpty()) continue;
            HttpURLConnection c = (HttpURLConnection) new URL("https://login." + d + "/?act=web_token").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            c.setRequestProperty("Origin", "https://" + d);
            c.setRequestProperty("Referer", "https://" + d + "/");
            c.setRequestProperty("User-Agent", DESKTOP_UA);
            c.setRequestProperty("Cookie", cookies);
            write(c, "version=1&app_id=" + WEB_APP_ID);
            String res = read(c);
            if ("okay".equals(new JSONObject(res).optString("type"))) return res;
        }
        throw new AuthException();
    }

    private String callApi(String method, JSObject params, String tok) throws Exception {
        StringBuilder body = new StringBuilder("v=" + API_V + "&access_token=" + enc(tok));
        for (Iterator<String> it = params.keys(); it.hasNext(); ) {
            String k = it.next();
            body.append('&').append(enc(k)).append('=').append(enc(String.valueOf(params.get(k))));
        }
        HttpURLConnection c = (HttpURLConnection) new URL("https://api." + vkDomain + "/method/" + method).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        c.setRequestProperty("Origin", "https://" + vkDomain);
        c.setRequestProperty("Referer", "https://" + vkDomain + "/");
        c.setRequestProperty("User-Agent", DESKTOP_UA);
        write(c, body.toString());
        return read(c);
    }

    private static boolean isAuthError(String res) {
        try {
            JSONObject e = new JSONObject(res).optJSONObject("error");
            return e != null && e.optInt("error_code") == 5;
        } catch (Exception ex) { return false; }
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }

    private static void write(HttpURLConnection c, String body) throws Exception {
        try (OutputStream os = c.getOutputStream()) { os.write(body.getBytes(StandardCharsets.UTF_8)); }
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream is = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        for (int n; (n = is.read(buf)) > 0; ) bo.write(buf, 0, n);
        is.close();
        return bo.toString("UTF-8");
    }

    /** После каждой загруженной страницы во время входа: если токен уже выдаётся — вход удался. */
    private void checkLoggedIn(String url) {
        // промежуточные страницы входа — не трогаем
        String path = Uri.parse(url).getPath() == null ? "" : Uri.parse(url).getPath().toLowerCase();
        if (path.matches(".*(login|join|restore|auth|challenge|blank|captcha).*")) return;
        net.execute(() -> {
            try {
                Thread.sleep(2500);                 // сайт сам запрашивает токен — даём ему успеть
                if (!overlayVisible()) return;      // уже закрыли (токен подхватили у сайта)
                token(true, true);
                main.post(() -> {
                    hideView();
                    notifyListeners("vkAuth", new JSObject());
                });
            } catch (Exception e) {
                // в ВК вошли (открыта страница vk.com), но токена нет: закрываем окно и показываем причину
                String why = String.valueOf(e.getMessage());
                if (!hasSession()) return;          // ещё не вошли (страница входа) — окно не трогаем
                main.post(() -> {
                    if (!overlayVisible()) return;
                    hideView();
                    JSObject o = new JSObject();
                    o.put("error", why);
                    notifyListeners("vkAuthFail", o);
                });
            }
        });
    }

    // ---------- окно входа ----------

    @SuppressLint("SetJavaScriptEnabled")
    private void ensureView() {
        if (root != null) return;
        Activity act = getActivity();
        ViewGroup content = act.findViewById(android.R.id.content);

        root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#09090B"));
        root.setClickable(true);

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), 0, dp(16), 0);
        TextView back = new TextView(act);
        back.setText("‹");
        back.setTextColor(Color.parseColor("#FFB347"));
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        back.setTypeface(Typeface.DEFAULT_BOLD);
        back.setPadding(dp(10), 0, dp(14), dp(4));
        back.setOnClickListener(v -> hideView());
        TextView title = new TextView(act);
        title.setText("Вход в ВК");
        title.setTextColor(Color.parseColor("#F4F4F5"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(back);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));

        web = new WebView(act);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setSupportMultipleWindows(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // Полная версия: она сама выписывает куки login.vk.com, по которым потом выдаётся токен
        s.setUserAgentString(DESKTOP_UA);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setBackgroundColor(Color.parseColor("#09090B"));
        web.addJavascriptInterface(new Bridge(), "FPVK");   // сюда страница vk.com отдаёт ответ с токеном
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(web, SNIFF_JS,
                new java.util.HashSet<>(java.util.Arrays.asList("https://vk.ru", "https://vk.com")));
        }

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String scheme = u.getScheme() == null ? "" : u.getScheme();
                if (scheme.equals("http") || scheme.equals("https")) return false;
                // vk://, intent:// (подтверждение входа в приложении ВК): отдаём системе
                try {
                    Intent i = scheme.equals("intent") ? Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) : new Intent(Intent.ACTION_VIEW, u);
                    getActivity().startActivity(i);
                } catch (Exception ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                if (isVkPage(url)) vkDomain = Uri.parse(url).getHost();   // запоминаем, на каком домене живёт ВК
                if (pendingTokenJs && isVkPage(url) && !overlayVisible()) {
                    pendingTokenJs = false;
                    view.evaluateJavascript(TOKEN_JS, null);
                    return;
                }
                if (root != null && root.getVisibility() == View.VISIBLE && isVkPage(url)) {
                    if (!hasSession() && !skipDone) view.evaluateJavascript(SKIP_QR_JS, null);   // на телефоне QR бесполезен
                    checkLoggedIn(url);
                }
            }
        });

        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets b = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        content.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ViewCompat.requestApplyInsets(root);
    }

    private void hideView() {
        if (root != null) {
            root.setVisibility(View.GONE);
            if (web != null) web.loadUrl("about:blank");
        }
        CookieManager.getInstance().flush();
    }

    private int dp(int v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }
}
