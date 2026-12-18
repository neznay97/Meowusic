package ru.family.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Handler;
import android.os.Bundle;
import android.os.IBinder;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import androidx.media.MediaBrowserServiceCompat;
import java.util.ArrayList;
import java.util.List;
import android.os.Looper;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Фоновый сервис плеера. Пока он работает, Android не замораживает приложение
 * и музыка в WebView продолжает играть со свёрнутым приложением и выключенным экраном.
 * Заодно даёт уведомление-плеер и управление с экрана блокировки и гарнитуры.
 */
public class PlaybackService extends MediaBrowserServiceCompat {

    private static final String CHANNEL = "playback";
    private static final int NOTIF_ID = 1;
    private static final String A_TOGGLE = "ru.family.player.TOGGLE";
    private static final String A_NEXT = "ru.family.player.NEXT";
    private static final String A_PREV = "ru.family.player.PREV";

    private static volatile PlaybackService running;
    private static String title = "", artist = "", coverUrl = null;
    private static boolean playing = false;

    private MediaSessionCompat session;
    private boolean fg = false;            // уведомление показано (сервис на переднем плане)
    private Bitmap cover;
    private String loadedCover;
    private final Handler main = new Handler(Looper.getMainLooper());

    // ---------- вызовы из плагина ----------

    static void update(Context ctx, String t, String a, String c, boolean p) {
        title = t; artist = a; coverUrl = c; playing = p;
        PlaybackService s = running;
        if (s != null && (s.fg || !p)) {
            s.main.post(s::refresh);
        } else if (p) {   // в том числе когда сервис уже поднят машиной (Android Auto), но ещё без уведомления
            try {
                ContextCompat.startForegroundService(ctx, new Intent(ctx, PlaybackService.class));
            } catch (Exception ignored) {
                // запуск из фона запрещён системой: запустим при следующем обновлении из приложения
            }
        }
    }

    static void stop(Context ctx) {
        PlaybackService s = running;
        if (s != null) s.main.post(() -> {
            ServiceCompat.stopForeground(s, ServiceCompat.STOP_FOREGROUND_REMOVE);
            s.fg = false;
            s.stopSelf();
        });
    }

    // ---------- жизненный цикл ----------

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Плеер", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
        session = new MediaSessionCompat(this, "Meowsic");
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { MediaBgPlugin.emit("play"); }
            @Override public void onPause() { MediaBgPlugin.emit("pause"); }
            @Override public void onSkipToNext() { MediaBgPlugin.emit("next"); }
            @Override public void onSkipToPrevious() { MediaBgPlugin.emit("prev"); }
            @Override public void onStop() { MediaBgPlugin.emit("pause"); }
            // Android Auto: выбрали раздел на экране машины
            @Override public void onPlayFromMediaId(String mediaId, Bundle extras) { MediaBgPlugin.emit("car:" + mediaId); }
        });
        session.setActive(true);
        setSessionToken(session.getSessionToken());
        refresh();
    }

    // ---------- Android Auto: что показывать на экране машины ----------

    /** Разделы приходят из приложения: [id, название, подпись]. */
    private static final List<String[]> carItems = new ArrayList<>();

    static void setCarItems(List<String[]> items) {
        synchronized (carItems) { carItems.clear(); carItems.addAll(items); }
        PlaybackService s = running;
        if (s != null) s.main.post(() -> s.notifyChildrenChanged("root"));
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        return new BrowserRoot("root", null);
    }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowserCompat.MediaItem>> result) {
        List<MediaBrowserCompat.MediaItem> out = new ArrayList<>();
        if ("root".equals(parentId)) {
            synchronized (carItems) {
                for (String[] it : carItems) out.add(item(it[0], it[1], it[2]));
            }
            if (out.isEmpty()) out.add(item("open", "Открой Meowsic на телефоне", "и разделы появятся здесь"));
        }
        result.sendResult(out);
    }

    private static MediaBrowserCompat.MediaItem item(String id, String title, String sub) {
        return new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
            .setMediaId(id).setTitle(title).setSubtitle(sub).build(), MediaBrowserCompat.MediaItem.FLAG_PLAYABLE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent != null ? intent.getAction() : null;
        if (A_TOGGLE.equals(act)) MediaBgPlugin.emit(playing ? "pause" : "play");
        else if (A_NEXT.equals(act)) MediaBgPlugin.emit("next");
        else if (A_PREV.equals(act)) MediaBgPlugin.emit("prev");

        fg = true;
        ServiceCompat.startForeground(this, NOTIF_ID, build(),
            Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0);
        refresh();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // смахнули из недавних: WebView уничтожен, играть нечему
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = null;
        main.removeCallbacks(releaseAwake);
        holdAwake(false);
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return super.onBind(intent); }   // Android Auto подключается сюда

    // ---------- уведомление и сессия ----------

    // ---------- не даём телефону «уснуть» посреди песни ----------
    // С выключенным экраном Android усыпляет процессор и Wi-Fi в паузах между кусками загрузки,
    // поток трека обрывается и музыка замолкает. Пока играем — держим их бодрыми.
    private android.os.PowerManager.WakeLock cpuLock;
    private android.net.wifi.WifiManager.WifiLock wifiLock;

    @SuppressWarnings("deprecation")
    private void holdAwake(boolean on) {
        try {
            if (cpuLock == null) {
                cpuLock = ((android.os.PowerManager) getSystemService(POWER_SERVICE))
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Meowsic:play");
                cpuLock.setReferenceCounted(false);
            }
            if (wifiLock == null) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    // как у обычных музыкальных плееров (ExoPlayer): Wi-Fi не отключается, но и не «разгоняется»
                    wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Meowsic:play");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (on) {
                cpuLock.acquire(6 * 60 * 60 * 1000L);   // страховка: не дольше 6 часов подряд
                if (wifiLock != null) wifiLock.acquire();
            } else {
                if (cpuLock.isHeld()) cpuLock.release();
                if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            }
        } catch (Exception ignored) { }
    }

    /** Пауза: отпускаем не сразу — между треками плеер на мгновение «останавливается». */
    private final Runnable releaseAwake = () -> holdAwake(false);

    private void refresh() {
        main.removeCallbacks(releaseAwake);
        if (playing) holdAwake(true); else main.postDelayed(releaseAwake, 2 * 60 * 1000);
        if (coverUrl != null && !coverUrl.equals(loadedCover)) loadCover(coverUrl);
        session.setMetadata(new MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, cover)
            .build());
        session.setPlaybackState(new PlaybackStateCompat.Builder()
            .setActions(PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE | PlaybackStateCompat.ACTION_PLAY_PAUSE
                | PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID
                | PlaybackStateCompat.ACTION_SKIP_TO_NEXT | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
            .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
            .build());
        if (fg) try {
            NotificationManagerCompat.from(this).notify(NOTIF_ID, build());
        } catch (SecurityException ignored) {
            // нет разрешения на уведомления: сервис всё равно держит музыку
        }
    }

    private PendingIntent action(String a, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(a);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification build() {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle(title.isEmpty() ? "Meowsic" : title)
            .setContentText(artist)
            .setLargeIcon(cover)
            .setContentIntent(content)
            .setOngoing(playing)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(android.R.drawable.ic_media_previous, "Назад", action(A_PREV, 1))
            .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playing ? "Пауза" : "Играть", action(A_TOGGLE, 2))
            .addAction(android.R.drawable.ic_media_next, "Дальше", action(A_NEXT, 3))
            .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2))
            .build();
    }

    private void loadCover(String url) {
        loadedCover = url;
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                try (InputStream in = c.getInputStream()) { bmp = BitmapFactory.decodeStream(in); }
            } catch (Exception ignored) { }
            final Bitmap result = bmp;
            main.post(() -> {
                if (!url.equals(loadedCover)) return;   // уже другой трек
                cover = result;
                if (running != null) refresh();
            });
        }).start();
    }
}
