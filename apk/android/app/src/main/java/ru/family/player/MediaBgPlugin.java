package ru.family.player;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Мост между плеером в WebView и фоновым сервисом с уведомлением. */
@CapacitorPlugin(name = "MediaBg")
public class MediaBgPlugin extends Plugin {

    private static MediaBgPlugin instance;

    @Override
    public void load() {
        instance = this;
        watchAudioOutputs();
    }

    /**
     * Наушники: отключили (провод выдернули, блютуз отвалился) — «noisy», плеер ставит паузу;
     * подключили или сменили устройство вывода — «route», плеер перезапускает звук,
     * чтобы он не застревал на старом устройстве.
     */
    private void watchAudioOutputs() {
        android.content.Context ctx = getContext().getApplicationContext();
        android.content.BroadcastReceiver noisy = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                if (android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) emit("noisy");
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(ctx, noisy,
            new android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED);   // системная рассылка

        android.media.AudioManager am = (android.media.AudioManager) ctx.getSystemService(android.content.Context.AUDIO_SERVICE);
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final long since = android.os.SystemClock.elapsedRealtime();
        final Runnable route = () -> emit("route");
        am.registerAudioDeviceCallback(new android.media.AudioDeviceCallback() {
            private void changed(android.media.AudioDeviceInfo[] ds) {
                if (android.os.SystemClock.elapsedRealtime() - since < 1500) return;   // первый вызов — уже подключённые
                boolean out = false;
                for (android.media.AudioDeviceInfo d : ds) if (d.isSink()) out = true;
                if (!out) return;
                h.removeCallbacks(route);
                h.postDelayed(route, 700);   // блютуз подключается в несколько шагов
            }
            @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] ds) { changed(ds); }
            @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] ds) { changed(ds); }
        }, h);
    }

    /** Снята ли с приложения экономия батареи (иначе прошивка может глушить музыку в фоне). */
    @PluginMethod
    public void battery(PluginCall call) {
        JSObject r = new JSObject();
        boolean free = true;
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            android.os.PowerManager pm = (android.os.PowerManager) getContext().getSystemService(android.content.Context.POWER_SERVICE);
            free = pm == null || pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
        }
        r.put("free", free);
        call.resolve(r);
    }

    /** Системный вопрос «Разрешить работу в фоне?», а если прошивка его не даёт — список настроек батареи. */
    @PluginMethod
    public void askBattery(PluginCall call) {
        android.content.Context ctx = getContext();
        try {
            android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:" + ctx.getPackageName()));
            getActivity().startActivity(i);
        } catch (Exception e) {
            try {
                getActivity().startActivity(new android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) { }
        }
        call.resolve();
    }

    /** Для проверки в эмуляторе: изобразить событие наушников. */
    @PluginMethod
    public void simulate(PluginCall call) {
        emit(call.getString("action", "route"));
        call.resolve();
    }

    /** Кнопка в уведомлении / на гарнитуре / на экране блокировки → в JS. */
    static void emit(String action) {
        if (VkPlugin.vkActive) { VkPlugin.remote(action); return; }   // сейчас играет ВК
        MediaBgPlugin p = instance;
        if (p == null) return;
        JSObject data = new JSObject();
        data.put("action", action);
        p.notifyListeners("action", data);
    }

    @PluginMethod
    public void update(PluginCall call) {
        PlaybackService.update(
            getContext(),
            call.getString("title", ""),
            call.getString("artist", ""),
            call.getString("cover", null),
            Boolean.TRUE.equals(call.getBoolean("playing", false))
        );
        call.resolve();
    }

    /** Разделы для экрана машины (Android Auto): items = [{id, title, sub}]. */
    @PluginMethod
    public void car(PluginCall call) {
        java.util.List<String[]> list = new java.util.ArrayList<>();
        try {
            com.getcapacitor.JSArray a = call.getArray("items");
            for (int i = 0; a != null && i < a.length(); i++) {
                org.json.JSONObject o = a.getJSONObject(i);
                list.add(new String[] { o.optString("id"), o.optString("title"), o.optString("sub") });
            }
        } catch (Exception ignored) { }
        PlaybackService.setCarItems(list);
        call.resolve();
    }

    /** Адрес посредника для эквалайзера (см. AudioProxy). */
    @PluginMethod
    public void proxy(PluginCall call) {
        try {
            JSObject r = new JSObject();
            r.put("base", AudioProxy.base());
            call.resolve(r);
        } catch (Exception e) {
            call.reject(String.valueOf(e.getMessage()));
        }
    }

    @PluginMethod
    public void stop(PluginCall call) {
        PlaybackService.stop(getContext());
        call.resolve();
    }
}
