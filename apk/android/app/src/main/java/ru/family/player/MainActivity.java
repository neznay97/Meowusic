package ru.family.player;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(MediaBgPlugin.class);
        registerPlugin(VkPlugin.class);
        registerPlugin(LocalMusicPlugin.class);
        super.onCreate(savedInstanceState);

        // Посредник эквалайзера живёт на адресе самого приложения (https://localhost/_px/…)
        getBridge().setWebViewClient(new com.getcapacitor.BridgeWebViewClient(getBridge()) {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest request) {
                android.webkit.WebResourceResponse r = AudioProxy.intercept(request);
                return r != null ? r : super.shouldInterceptRequest(view, request);
            }
        });

        // «Назад» (в том числе свайп от края экрана): сначала закрываем открытый полный плеер,
        // а потом просто сворачиваем приложение, как музыкальные приложения, а не закрываем его.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (VkPlugin.handleBack()) return;          // открыто окно ВК
                WebView wv = getBridge() != null ? getBridge().getWebView() : null;
                if (wv == null) { moveTaskToBack(true); return; }
                // сначала спрашиваем страницу: закрыть плеер, поиск, настройки…
                wv.evaluateJavascript("(window.fpBack && window.fpBack()) ? 1 : 0", r -> {
                    if ("1".equals(r)) return;
                    if (wv.canGoBack()) wv.goBack(); else moveTaskToBack(true);
                });
            }
        });

        // Android 13+: разрешение на уведомление с кнопками плеера
        if (Build.VERSION.SDK_INT >= 33
            && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[] { Manifest.permission.POST_NOTIFICATIONS }, 1);
        }
    }

    @Override
    public void onDestroy() {
        // Приложение закрыли совсем (смахнули из недавних): играть больше нечему
        PlaybackService.stop(this);
        super.onDestroy();
    }
}
