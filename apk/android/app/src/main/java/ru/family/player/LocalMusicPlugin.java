package ru.family.player;

import android.Manifest;
import android.content.ContentUris;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;

/** Музыка, которая лежит на телефоне (всё, что видит медиатека Android). */
@CapacitorPlugin(
    name = "LocalMusic",
    permissions = {
        @Permission(alias = "audio13", strings = { Manifest.permission.READ_MEDIA_AUDIO }),
        @Permission(alias = "storage", strings = { Manifest.permission.READ_EXTERNAL_STORAGE }),
        @Permission(alias = "write", strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE })
    }
)
public class LocalMusicPlugin extends Plugin {

    // ---------- трекерные модули (MOD, XM, IT, S3M…) ----------
    // Android не считает их музыкой, поэтому медиатека их не видит. Пользователь один раз
    // выбирает папку через системное окно, и мы читаем модули из неё (и из подпапок).

    private static final String PREFS = "mods";
    private static final java.util.Set<String> MOD_EXT = new java.util.HashSet<>(java.util.Arrays.asList(
        "mod", "xm", "it", "s3m", "mptm", "stm", "669", "mtm", "med", "okt", "far", "ult", "dmf", "ams", "dbm", "mdl", "psm", "umx", "mo3"));

    @PluginMethod
    public void pickModFolder(PluginCall call) {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, i, "modFolderPicked");
    }

    @com.getcapacitor.annotation.ActivityCallback
    private void modFolderPicked(PluginCall call, androidx.activity.result.ActivityResult res) {
        if (res.getResultCode() != android.app.Activity.RESULT_OK || res.getData() == null || res.getData().getData() == null) {
            call.reject("cancel", "cancel");
            return;
        }
        Uri tree = res.getData().getData();
        try {
            getContext().getContentResolver().takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
        android.content.SharedPreferences p = getContext().getSharedPreferences(PREFS, 0);
        java.util.Set<String> s = new java.util.HashSet<>(p.getStringSet("trees", new java.util.HashSet<>()));
        s.add(tree.toString());
        p.edit().putStringSet("trees", s).apply();
        listMods(call);
    }

    @PluginMethod
    public void forgetModFolders(PluginCall call) {
        android.content.SharedPreferences p = getContext().getSharedPreferences(PREFS, 0);
        for (String t : p.getStringSet("trees", new java.util.HashSet<>())) {
            try { getContext().getContentResolver().releasePersistableUriPermission(Uri.parse(t), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
        }
        p.edit().remove("trees").apply();
        call.resolve();
    }

    @PluginMethod
    public void listMods(PluginCall call) {
        getBridge().execute(() -> {
            JSArray out = new JSArray();
            java.util.Set<String> trees = getContext().getSharedPreferences(PREFS, 0).getStringSet("trees", new java.util.HashSet<>());
            for (String t : trees) {
                try {
                    Uri tree = Uri.parse(t);
                    String rootId = android.provider.DocumentsContract.getTreeDocumentId(tree);
                    walk(tree, rootId, null, 0, out);
                } catch (Exception ignored) { /* папку удалили или доступ отозван */ }
            }
            JSObject r = new JSObject();
            r.put("tracks", out);
            r.put("folders", trees.size());
            call.resolve(r);
        });
    }

    /** Содержимое модуля (они маленькие) — base64, его разбирает libopenmpt в WebView. */
    @PluginMethod
    public void readMod(PluginCall call) {
        String u = call.getString("uri");
        getBridge().execute(() -> {
            try (java.io.InputStream in = getContext().getContentResolver().openInputStream(Uri.parse(u))) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 64 * 1024 * 1024) throw new Exception("Слишком большой файл");
                }
                JSObject r = new JSObject();
                r.put("data", android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    private void walk(Uri tree, String docId, String folder, int depth, JSArray out) {
        if (depth > 5 || out.length() > 5000) return;
        Uri kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] proj = { "document_id", "_display_name", "mime_type", "_size" };
        try (Cursor c = getContext().getContentResolver().query(kids, proj, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(tree, id, name, depth + 1, out);
                    continue;
                }
                if (name == null) continue;
                int dot = name.lastIndexOf('.');
                String ext = dot > 0 ? name.substring(dot + 1).toLowerCase() : "";
                String pre = name.contains(".") ? name.substring(0, name.indexOf('.')).toLowerCase() : "";
                if (!MOD_EXT.contains(ext) && !MOD_EXT.contains(pre)) continue;   // бывает и «mod.название» (амига)
                JSObject t = new JSObject();
                t.put("id", id.hashCode());
                t.put("name", name);
                t.put("ext", MOD_EXT.contains(ext) ? ext : pre);
                t.put("size", c.getLong(3));
                t.put("folder", folder == null ? "Модули" : folder);
                t.put("uri", android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                out.put(t);
            }
        } catch (Exception ignored) { }
    }

    // ---------- скачивание в Music/Meowsic ----------

    @PluginMethod
    public void download(PluginCall call) {
        if (Build.VERSION.SDK_INT < 29 && getPermissionState("write") != PermissionState.GRANTED) {
            requestPermissionForAlias("write", call, "writeDone");
            return;
        }
        doDownload(call);
    }

    @PermissionCallback
    private void writeDone(PluginCall call) {
        if (getPermissionState("write") == PermissionState.GRANTED) doDownload(call);
        else call.reject("permission", "permission");
    }

    private static String clean(String s) {
        s = s == null ? "" : s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        return s.length() > 80 ? s.substring(0, 80).trim() : s;
    }

    private void doDownload(PluginCall call) {
        String url = call.getString("url");
        String title = call.getString("title", "Трек");
        String artist = call.getString("artist", "");
        if (url == null || !url.startsWith("http")) { call.reject("Нет ссылки на трек"); return; }
        getBridge().execute(() -> {
            java.net.HttpURLConnection c = null;
            Uri item = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(20000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36");
                if (c.getResponseCode() >= 400) throw new Exception("Сервер не отдал трек (" + c.getResponseCode() + ")");
                String name = clean(artist.isEmpty() ? title : artist + " - " + title);
                if (name.isEmpty()) name = "Трек";
                java.io.OutputStream out;
                java.io.File file = null;
                if (Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentValues v = new android.content.ContentValues();
                    v.put(MediaStore.Audio.Media.DISPLAY_NAME, name + ".mp3");
                    v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg");
                    v.put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/Meowsic");
                    v.put(MediaStore.Audio.Media.TITLE, title);
                    v.put(MediaStore.Audio.Media.ARTIST, artist);
                    v.put(MediaStore.Audio.Media.IS_PENDING, 1);
                    item = getContext().getContentResolver().insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                    if (item == null) throw new Exception("Android не дал создать файл");
                    out = getContext().getContentResolver().openOutputStream(item);
                } else {
                    java.io.File dir = new java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC), "Meowsic");
                    dir.mkdirs();
                    file = new java.io.File(dir, name + ".mp3");
                    out = new java.io.FileOutputStream(file);
                }
                try (java.io.InputStream in = c.getInputStream(); java.io.OutputStream o = out) {
                    byte[] buf = new byte[64 * 1024];
                    for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                }
                if (item != null) {
                    android.content.ContentValues done = new android.content.ContentValues();
                    done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                    getContext().getContentResolver().update(item, done, null, null);
                } else {
                    android.media.MediaScannerConnection.scanFile(getContext(), new String[] { file.getAbsolutePath() }, new String[] { "audio/mpeg" }, null);
                }
                JSObject r = new JSObject();
                r.put("name", name);
                call.resolve(r);
            } catch (Exception e) {
                if (item != null) try { getContext().getContentResolver().delete(item, null, null); } catch (Exception ignored) {}
                call.reject(String.valueOf(e.getMessage()));
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }

    private String alias() {
        return Build.VERSION.SDK_INT >= 33 ? "audio13" : "storage";
    }

    @PluginMethod
    public void list(PluginCall call) {
        if (getPermissionState(alias()) != PermissionState.GRANTED) {
            if (Boolean.TRUE.equals(call.getBoolean("ask", false))) requestPermissionForAlias(alias(), call, "permDone");
            else call.reject("permission", "permission");
            return;
        }
        query(call);
    }

    @PermissionCallback
    private void permDone(PluginCall call) {
        if (getPermissionState(alias()) == PermissionState.GRANTED) query(call);
        else call.reject("permission", "permission");
    }

    private void query(PluginCall call) {
        getBridge().execute(() -> {
            try {
                Uri base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
                String[] proj = Build.VERSION.SDK_INT >= 29
                    ? new String[] { "_id", "title", "artist", "album", "album_id", "duration", "_data", "relative_path" }
                    : new String[] { "_id", "title", "artist", "album", "album_id", "duration", "_data" };
                JSArray out = new JSArray();
                try (Cursor c = getContext().getContentResolver().query(
                        // только песни: .mp3 от 3 МБ (без записей звонков, голосовых, рингтонов)
                        base, proj, "duration >= 20000 AND _size >= 3145728 AND _display_name LIKE '%.mp3'",
                        null, "title COLLATE NOCASE")) {
                    while (c != null && c.moveToNext()) {
                        long id = c.getLong(0);
                        String data = c.getString(6);
                        String folder = null;
                        if (proj.length > 7) folder = c.getString(7);
                        if (folder == null && data != null) {
                            File p = new File(data).getParentFile();
                            if (p != null) folder = p.getName();
                        }
                        if (folder != null) {
                            folder = folder.replaceAll("/+$", "");
                            int slash = folder.lastIndexOf('/');
                            if (slash >= 0) folder = folder.substring(slash + 1);
                        }
                        String artist = c.getString(2);
                        if ("<unknown>".equals(artist)) artist = "";
                        JSObject t = new JSObject();
                        t.put("id", id);
                        t.put("title", c.getString(1));
                        t.put("artist", artist == null ? "" : artist);
                        t.put("album", c.getString(3));
                        t.put("duration", c.getLong(5) / 1000.0);
                        t.put("folder", folder == null || folder.isEmpty() ? "Телефон" : folder);
                        t.put("uri", ContentUris.withAppendedId(base, id).toString());
                        t.put("art", "content://media/external/audio/albumart/" + c.getLong(4));
                        out.put(t);
                    }
                }
                JSObject r = new JSObject();
                r.put("tracks", out);
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }
}
