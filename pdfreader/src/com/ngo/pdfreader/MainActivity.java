package com.ngo.pdfreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PrintManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.view.Menu;
import android.view.MenuItem;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * PDF Читатель 1.8.0.
 * Просмотр — PDF.js 4.10.38 (Mozilla) в WebView, файл подаётся локальным
 * HTTP-сервером (LocalHttpServer) с поддержкой Range. Редактор аннотаций —
 * встроенный редактор PDF.js; сохранение — через saveDocument() + JS-мост.
 * Печать — системный диалог Android, страницы рендерит PdfRenderer.
 * Галерея (1.1.0): папки с PDF по всей памяти телефона (нужен доступ ко
 * всем файлам), миниатюры, создание/удаление/переименование папок,
 * перенос файлов между папками, свайп влево/вправо между PDF в папке,
 * масштаб не меньше экрана (gallery-viewer.js).
 */
public class MainActivity extends Activity {
    private static final int REQ_OPEN = 1001;
    private static final int REQ_SAVE_AS = 1002;
    private static final int REQ_ALL_FILES = 1003;
    private static final int MENU_OPEN = Menu.FIRST + 1;
    private static final int MENU_SAVE = Menu.FIRST + 2;
    private static final int MENU_PRINT = Menu.FIRST + 3;
    private static final int MENU_SHARE = Menu.FIRST + 4;
    private static final int MENU_HOME = Menu.FIRST + 5;
    private static final int MENU_GALLERY = Menu.FIRST + 6;
    private static final int MENU_ABOUT = Menu.FIRST + 7;

    private WebView webView;
    private LocalHttpServer server;
    private int serverPort;
    private File currentPdfFile;
    private File currentPdfOriginalFile;
    private Uri currentPdfUri;
    private String currentPdfName;
    private boolean viewerActive;
    // Упрощённый просмотрщик (fallback): если PDF.js за 8 секунд не
    // сообщил, что документ загружен (старый WebView, как на Huawei,
    // где PDF.js 4 не запускается), страницы показывает встроенный
    // просмотрщик картинками через PdfRenderer.
    private volatile boolean viewerLoadedOk;
    private int viewerOpenSeq;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String currentScreen = "home";
    // Есть ли в галерее шаг назад (папка → Папки, Папки → Все PDF).
    // Обновляется из gallery.html при каждом показе экрана.
    private volatile boolean galleryCanGoBack = false;
    private int restorePage = 1;
    // Автопроверка обновлений — один раз за запуск программы, чтобы
    // окно обновления не появлялось снова после каждого возврата
    // из просмотрщика в галерею.
    private volatile boolean updAutoChecked = false;

    // Gallery state.
    private List<File> galleryFiles = new ArrayList<File>();
    private int galleryIndex;
    private boolean galleryMode;
    private volatile boolean scanning;
    // Скан кэшируется: полный обход памяти — только при запуске и после
    // изменений папок/файлов, а не при каждом возврате в галерею.
    private String lastScanJson = null;
    private String galleryStateView = "";
    private String galleryStateFolder = "";
    // Счётчик загрузок просмотрщика: WebView не перезагружает страницу
    // по loadUrl с тем же URL, поэтому при повторном открытии URL
    // должен меняться.
    private int viewerLoadSeq = 0;

    // Save flow state (filled from the JS bridge thread).
    private final Object saveLock = new Object();
    private ByteArrayOutputStream saveBuffer;
    private int saveExpectedChunks;
    private int saveReceivedChunks;
    private byte[] pendingSaveBytes;

    // Программа всегда на весь экран: строка состояния телефона
    // (время, батарея, значки) скрыта. Панель навигации с кнопкой
    // «Назад» (треугольник) остаётся — ею пользователь возвращается
    // по экранам. Системные диалоги (печать, доступ к файлам) могут
    // вернуть строку состояния, поэтому прячем её заново при каждом
    // возврате фокуса и в onResume.
    private void hideStatusBar() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideStatusBar();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideStatusBar();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hideStatusBar();
        setContentView(R.layout.activity_main);
        webView = findViewById(R.id.webview);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        webView.addJavascriptInterface(new PdfBridge(), "Android");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.contains("/web/viewer.html")) {
                    String js = readAssetText("gallery-viewer.js");
                    if (js != null) view.evaluateJavascript(js, null);
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        try {
            server = new LocalHttpServer(this);
            server.setPageSource(new LocalHttpServer.PageSource() {
                @Override public String docInfoJson() { return fallbackDocInfoJson(); }
                @Override public byte[] pageJpeg(int page, int width) { return fallbackPageJpeg(page, width); }
            });
            server.start();
            serverPort = server.getPort();
        } catch (Exception e) {
            toast("Не удалось запустить внутренний сервер: " + e.getMessage());
        }
        // Запуск — сразу в галерею (главный экран программы).
        loadGallery();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onPause() {
        super.onPause();
        rememberPage();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Треугольник «Назад» на телефоне НЕ сворачивает программу:
        // он возвращает на предыдущий экран внутри приложения.
        // Просмотр → галерея (на тот экран, откуда открыли файл),
        // папка → «Папки», «Папки» → «Все PDF», «Все PDF» → выход.
        if (viewerActive) { loadGallery(); return; }
        if ("home".equals(currentScreen)) { loadGallery(); return; }
        if ("gallery".equals(currentScreen)) {
            // Галерея — одна страница WebView: если есть шаг назад
            // (папка → Папки, Папки → Все PDF) — просим её саму
            // вернуться; если мы уже на «Все PDF» — выходим.
            if (galleryCanGoBack) {
                try {
                    webView.evaluateJavascript("goBack()", null);
                    return;
                } catch (Exception ignored) {}
            }
        }
        super.onBackPressed();
    }

    // ---------- navigation ----------

    private String baseUrl() { return "http://127.0.0.1:" + serverPort; }

    private void loadHome() {
        viewerActive = false;
        currentScreen = "home";
        if (serverPort > 0) webView.loadUrl(baseUrl() + "/home.html");
    }

    // true — только при возврате в галерею из просмотрщика: тогда
    // галерея восстанавливает позицию прокрутки, где был открыт файл.
    // При обычном запуске и других переходах — false, список с начала.
    private boolean returningFromViewer = false;

    private void loadGallery() {
        returningFromViewer = viewerActive;
        viewerActive = false;
        currentScreen = "gallery";
        if (serverPort > 0) webView.loadUrl(baseUrl() + "/gallery.html");
    }

    private void loadViewer() {
        viewerActive = true;
        currentScreen = "viewer";
        // pagemode=none: боковая панель (миниатюры) не открывается сама —
        // ни из сохранённой настройки, ни из PageMode самого PDF.
        // &v=N: WebView не перезагружает страницу по loadUrl с тем же URL,
        // поэтому при повторном открытии адрес должен отличаться.
        String url = baseUrl() + "/web/viewer.html?file=/doc.pdf&v=" + (++viewerLoadSeq);
        if (restorePage > 1) url += "#page=" + restorePage + "&pagemode=none";
        else url += "#pagemode=none";
        webView.loadUrl(url);
        // Сторожевой таймер упрощённого просмотрщика: gallery-viewer.js
        // ставит viewerLoadedOk, когда PDF.js реально загрузил документ.
        // Нет сигнала за 8 секунд — PDF.js на этом телефоне не работает,
        // открываем упрощённый просмотрщик (страницы картинками).
        viewerLoadedOk = false;
        final int seq = ++viewerOpenSeq;
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (viewerActive && !viewerLoadedOk && seq == viewerOpenSeq) {
                    loadFallbackViewer();
                }
            }
        }, 8000);
    }

    private void loadFallbackViewer() {
        // viewerActive остаётся true: треугольник «Назад» из упрощённого
        // просмотрщика ведёт в галерею, как из обычного.
        currentScreen = "viewer";
        toast("Обычный просмотрщик не открылся — открываю упрощённый");
        if (serverPort > 0) webView.loadUrl(baseUrl() + "/fallback.html?v=" + (++viewerLoadSeq));
    }

    // ---------- упрощённый просмотрщик: страницы через PdfRenderer ----------

    // Файл для упрощённого просмотрщика: оригинал (его точно читает
    // PdfRenderer — им же делаются миниатюры), а если оригинала нет
    // (файл открыт из другого приложения) — копия current.pdf.
    private File fallbackFile() {
        if (currentPdfOriginalFile != null && currentPdfOriginalFile.exists()) return currentPdfOriginalFile;
        return currentPdfFile;
    }

    // Размер картинки страницы: ширина — запрошенная (400..1600),
    // высота — по пропорциям страницы; общий предел ~4,2 Мпикс,
    // чтобы не повторить OOM, как было в печати 1.4.0.
    // Чистая математика без Android — проверяется обычным Java-тестом.
    static int[] fallbackPageSize(int pageW, int pageH, int wantW) {
        if (pageW <= 0 || pageH <= 0) return new int[]{0, 0};
        int w = Math.max(400, Math.min(1600, wantW));
        long h = Math.round((double) w * pageH / pageW);
        long maxPx = 4200000L;
        if ((long) w * h > maxPx) {
            double k = Math.sqrt((double) maxPx / ((double) w * h));
            w = Math.max(1, (int) (w * k));
            h = Math.max(1, (int) (h * k));
        }
        return new int[]{w, (int) h};
    }

    private String fallbackDocInfoJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("name", currentPdfName == null ? "" : currentPdfName);
            File f = fallbackFile();
            if (f == null || !f.exists()) { o.put("pages", 0); return o.toString(); }
            ParcelFileDescriptor fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            PdfRenderer r = new PdfRenderer(fd);
            try {
                o.put("pages", r.getPageCount());
            } finally {
                r.close();
            }
            return o.toString();
        } catch (Throwable t) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", currentPdfName == null ? "" : currentPdfName);
                o.put("pages", 0);
                return o.toString();
            } catch (Exception e) {
                return "{\"pages\":0}";
            }
        }
    }

    private byte[] fallbackPageJpeg(int pageNum, int wantW) {
        File f = fallbackFile();
        if (f == null || !f.exists()) return null;
        ParcelFileDescriptor fd = null;
        PdfRenderer r = null;
        PdfRenderer.Page page = null;
        Bitmap bmp = null;
        try {
            fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            r = new PdfRenderer(fd);
            if (pageNum < 1 || pageNum > r.getPageCount()) return null;
            page = r.openPage(pageNum - 1);
            int[] size = fallbackPageSize(page.getWidth(), page.getHeight(), wantW);
            if (size[0] <= 0 || size[1] <= 0) return null;
            bmp = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
            // Белый фон обязателен: у страниц с прозрачным фоном
            // без заливки картинка получается чёрной.
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (bmp != null) bmp.recycle();
            if (page != null) page.close();
            if (r != null) r.close();
            if (fd != null) try { fd.close(); } catch (Exception ignored) {}
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Uri uri = intent.getData();
        if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (uri != null && (Intent.ACTION_VIEW.equals(action) || Intent.ACTION_SEND.equals(action))) {
            openPdfFromUri(uri, null, 1);
        }
    }

    // ---------- opening files ----------

    private void openFilePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        startActivityForResult(i, REQ_OPEN);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ALL_FILES) {
            if (hasAllFilesAccess()) loadGallery();
            else toast("Без доступа к файлам галерея не работает");
            return;
        }
        if (resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_OPEN) {
            openPdfFromUri(uri, null, 1);
        } else if (requestCode == REQ_SAVE_AS) {
            if (pendingSaveBytes != null) writeBytesToUri(uri, pendingSaveBytes);
            pendingSaveBytes = null;
        }
    }

    private void openPdfFromUri(Uri uri, String nameHint, int page) {
        try {
            if ("content".equals(uri.getScheme())) {
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {}
            }
            String name = nameHint != null ? nameHint : displayName(uri);
            File cache = new File(getCacheDir(), "current.pdf");
            InputStream in;
            if ("file".equals(uri.getScheme())) {
                in = new FileInputStream(new File(uri.getPath()));
            } else {
                in = getContentResolver().openInputStream(uri);
            }
            if (in == null) { toast("Не удалось открыть файл"); return; }
            copyStream(in, cache);
            in.close();
            finishOpen(cache, uri, null, name, page, false);
        } catch (Exception e) {
            toast("Не удалось открыть PDF: " + e.getMessage());
        }
    }

    private void openPdfFromFile(File f) {
        try {
            File cache = new File(getCacheDir(), "current.pdf");
            InputStream in = new FileInputStream(f);
            copyStream(in, cache);
            in.close();
            finishOpen(cache, Uri.fromFile(f), f, f.getName(), 1, galleryMode);
        } catch (Exception e) {
            toast("Не удалось открыть PDF: " + e.getMessage());
        }
    }

    private void finishOpen(File cache, Uri uri, File originalFile,
                            String name, int page, boolean keepGalleryMode) {
        currentPdfFile = cache;
        currentPdfUri = uri;
        currentPdfOriginalFile = originalFile;
        currentPdfName = name;
        restorePage = page > 0 ? page : 1;
        galleryMode = keepGalleryMode;
        if (server != null) server.setDocFile(cache);
        addRecent(uri, name);
        loadViewer();
    }

    private static void copyStream(InputStream in, File dst) throws java.io.IOException {
        OutputStream out = new FileOutputStream(dst);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        out.close();
    }

    private String displayName(Uri uri) {
        if ("content".equals(uri.getScheme())) {
            Cursor c = null;
            try {
                c = getContentResolver().query(uri,
                        new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.isEmpty()) return n;
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
        String p = uri.getLastPathSegment();
        return p != null ? p : "document.pdf";
    }

    // ---------- recent files ----------

    private SharedPreferences prefs() {
        return getSharedPreferences("pdfreader", MODE_PRIVATE);
    }

    private JSONArray recentArray() {
        try {
            String s = prefs().getString("recent_json", "[]");
            return new JSONArray(s);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void addRecent(Uri uri, String name) {
        try {
            JSONArray arr = recentArray();
            JSONArray out = new JSONArray();
            JSONObject me = new JSONObject();
            me.put("uri", uri.toString());
            me.put("name", name);
            me.put("page", 1);
            out.put(me);
            for (int i = 0; i < arr.length() && out.length() < 20; i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!uri.toString().equals(o.optString("uri"))) out.put(o);
            }
            prefs().edit().putString("recent_json", out.toString()).apply();
        } catch (Exception ignored) {}
    }

    private void rememberPage() {
        if (!viewerActive || currentPdfUri == null) return;
        try {
            webView.evaluateJavascript("PDFViewerApplication ? PDFViewerApplication.page : 1",
                    new ValueCallback<String>() {
                        @Override public void onReceiveValue(String value) {
                            try {
                                int page = Integer.parseInt(value.trim());
                                JSONArray arr = recentArray();
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject o = arr.getJSONObject(i);
                                    if (currentPdfUri.toString().equals(o.optString("uri"))) {
                                        o.put("page", page);
                                    }
                                }
                                prefs().edit().putString("recent_json", arr.toString()).apply();
                            } catch (Exception ignored) {}
                        }
                    });
        } catch (Exception ignored) {}
    }

    // ---------- gallery: storage access ----------

    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    private void requestAllFilesAccess() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, REQ_ALL_FILES);
        } catch (Exception e) {
            try {
                Intent i2 = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                startActivityForResult(i2, REQ_ALL_FILES);
            } catch (Exception e2) {
                toast("Не удалось открыть настройки доступа к файлам");
            }
        }
    }

    private void openGallery() {
        if (!hasAllFilesAccess()) {
            new AlertDialog.Builder(this)
                    .setTitle("Доступ к файлам")
                    .setMessage("Галерея показывает папки с PDF по всей памяти телефона. Для этого нужен доступ ко всем файлам — без него видны только файлы, открытые вручную.")
                    .setPositiveButton("Разрешить", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface d, int w) {
                            requestAllFilesAccess();
                        }
                    })
                    .setNegativeButton("Отмена", null)
                    .show();
            return;
        }
        loadGallery();
    }

    private static boolean isProtectedFolder(File f) {
        // Папку Download нельзя переименовывать и удалять.
        return f != null && "/storage/emulated/0/Download".equals(f.getAbsolutePath());
    }

    private static String validateName(String name) {
        if (name == null) return "Пустое имя";
        String n = name.trim();
        if (n.isEmpty()) return "Пустое имя";
        if (n.equals(".") || n.equals("..")) return "Недопустимое имя";
        if (n.contains("/") || n.contains("\\") || n.contains(":") || n.contains("*")
                || n.contains("?") || n.contains("\"") || n.contains("<")
                || n.contains(">") || n.contains("|")) {
            return "В имени нельзя использовать / \\ : * ? \" < > |";
        }
        return null;
    }

    private void startScan() {
        if (scanning) return;
        scanning = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File root = Environment.getExternalStorageDirectory();
                    Map<String, List<File>> byFolder = new HashMap<String, List<File>>();
                    ArrayDeque<File> stack = new ArrayDeque<File>();
                    stack.push(root);
                    int visited = 0;
                    Set<String> exclFiles = excludedFiles();
                    Set<String> exclFolders = excludedFolders();
                    while (!stack.isEmpty() && visited < 30000) {
                        File dir = stack.pop();
                        visited++;
                        // Исключённая папка не сканируется и не обходится:
                        // её файлы не появляются в галерее.
                        if (isExcludedDir(dir.getAbsolutePath(), exclFolders)) continue;
                        File[] kids = dir.listFiles();
                        if (kids == null) continue;
                        for (File k : kids) {
                            if (k.isDirectory()) {
                                String n = k.getName();
                                if (n.equals("Android") || n.startsWith(".")) continue;
                                stack.push(k);
                            } else if (k.getName().toLowerCase(Locale.US).endsWith(".pdf")) {
                                if (isExcludedFile(k.getAbsolutePath(), exclFiles, exclFolders)) continue;
                                String parent = k.getParent();
                                List<File> l = byFolder.get(parent);
                                if (l == null) { l = new ArrayList<File>(); byFolder.put(parent, l); }
                                l.add(k);
                            }
                        }
                    }
                    JSONArray arr = new JSONArray();
                    List<String> paths = new ArrayList<String>(byFolder.keySet());
                    final Map<String, Long> latest = new HashMap<String, Long>();
                    final Map<String, String> cover = new HashMap<String, String>();
                    List<File> allFiles = new ArrayList<File>();
                    for (String p : paths) {
                        long m = 0;
                        String coverPath = null;
                        for (File f : byFolder.get(p)) {
                            allFiles.add(f);
                            if (f.lastModified() >= m) { m = f.lastModified(); coverPath = f.getAbsolutePath(); }
                        }
                        latest.put(p, m);
                        cover.put(p, coverPath);
                    }
                    Collections.sort(allFiles, new Comparator<File>() {
                        @Override public int compare(File a, File b) {
                            return Long.compare(b.lastModified(), a.lastModified());
                        }
                    });
                    Collections.sort(paths, new Comparator<String>() {
                        @Override public int compare(String a, String b) {
                            return Long.compare(latest.get(b), latest.get(a));
                        }
                    });
                    for (String p : paths) {
                        JSONObject o = new JSONObject();
                        o.put("path", p);
                        o.put("name", new File(p).getName());
                        o.put("count", byFolder.get(p).size());
                        o.put("latest", latest.get(p));
                        o.put("cover", cover.get(p));
                        arr.put(o);
                    }
                    JSONArray filesArr = new JSONArray();
                    for (File f : allFiles) {
                        JSONObject o = new JSONObject();
                        o.put("path", f.getAbsolutePath());
                        o.put("name", f.getName());
                        o.put("size", f.length());
                        o.put("mtime", f.lastModified());
                        filesArr.put(o);
                    }
                    JSONObject result = new JSONObject();
                    result.put("folders", arr);
                    result.put("files", filesArr);
                    final String json = result.toString().replace("<", "\\u003c");
                    lastScanJson = json;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try {
                                webView.evaluateJavascript(
                                        "window.__onScan && window.__onScan(" + json + ")", null);
                            } catch (Exception ignored) {}
                        }
                    });
                } catch (Exception ignored) {
                } finally {
                    scanning = false;
                }
            }
        }).start();
    }

    // ---------- исключённые файлы и папки ----------
    // Хранятся в SharedPreferences как JSON {"files":[...], "folders":[...]}.
    // Файл исключён, если он сам в списке или лежит в исключённой папке;
    // папка исключена, если она сама в списке или внутри исключённой папки.
    // Проверка по префиксу пути (с '/' на конце) — без Android-зависимостей,
    // поэтому логику можно прогнать обычным Java-тестом.
    static boolean isExcludedDir(String dirPath, Set<String> exclFolders) {
        for (String f : exclFolders) {
            if (dirPath.equals(f) || dirPath.startsWith(f + "/")) return true;
        }
        return false;
    }

    static boolean isExcludedFile(String filePath, Set<String> exclFiles, Set<String> exclFolders) {
        if (exclFiles.contains(filePath)) return true;
        int slash = filePath.lastIndexOf('/');
        String parent = slash > 0 ? filePath.substring(0, slash) : filePath;
        return isExcludedDir(parent, exclFolders);
    }

    private JSONObject excludedJson() {
        try {
            String s = prefs().getString("excluded_json", "");
            if (s == null || s.isEmpty()) return new JSONObject();
            return new JSONObject(s);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void saveExcluded(JSONObject o) {
        prefs().edit().putString("excluded_json", o.toString()).apply();
    }

    private Set<String> excludedFiles() {
        Set<String> out = new HashSet<String>();
        try {
            JSONArray a = excludedJson().optJSONArray("files");
            if (a != null) for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {}
        return out;
    }

    private Set<String> excludedFolders() {
        Set<String> out = new HashSet<String>();
        try {
            JSONArray a = excludedJson().optJSONArray("folders");
            if (a != null) for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {}
        return out;
    }

    private static List<File> listPdfFiles(File folder) {
        List<File> out = new ArrayList<File>();
        if (folder == null) return out;
        File[] kids = folder.listFiles();
        if (kids == null) return out;
        for (File k : kids) {
            if (!k.isDirectory() && k.getName().toLowerCase(Locale.US).endsWith(".pdf")) out.add(k);
        }
        Collections.sort(out, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return out;
    }

    private String listFilesJson(String folderPath) {
        try {
            // Открытая папка могла быть исключена после входа в неё:
            // тогда показываем пусто, а не её файлы.
            if (isExcludedDir(folderPath, excludedFolders())) return "[]";
            Set<String> exclFiles = excludedFiles();
            Set<String> exclFolders = excludedFolders();
            JSONArray arr = new JSONArray();
            for (File f : listPdfFiles(new File(folderPath))) {
                if (isExcludedFile(f.getAbsolutePath(), exclFiles, exclFolders)) continue;
                JSONObject o = new JSONObject();
                o.put("path", f.getAbsolutePath());
                o.put("name", f.getName());
                o.put("size", f.length());
                o.put("mtime", f.lastModified());
                arr.put(o);
            }
            return arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    private String thumbFor(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) return "";
            // |v2 — миниатюры пересоздаются один раз: с 1.7.0 рендер
            // идёт на белом фоне (страницы с прозрачным фоном раньше
            // получались чёрными, как у документа СберБанка).
            String key = sha256(path + "|" + f.lastModified() + "|" + f.length() + "|v2");
            File dir = new File(getCacheDir(), "thumbs");
            dir.mkdirs();
            File out = new File(dir, key + ".jpg");
            if (!out.exists()) {
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer r = new PdfRenderer(fd);
                try {
                    if (r.getPageCount() == 0) return "";
                    PdfRenderer.Page page = r.openPage(0);
                    try {
                        int w = 240;
                        int h = Math.max(1, (int) (240.0 * page.getHeight() / page.getWidth()));
                        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        bmp.eraseColor(Color.WHITE);
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        FileOutputStream fos = new FileOutputStream(out);
                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, fos);
                        fos.close();
                        bmp.recycle();
                    } finally {
                        page.close();
                    }
                } finally {
                    r.close();
                }
            }
            byte[] bytes = readFileBytes(out);
            return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] h = d.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static byte[] readFileBytes(File f) throws java.io.IOException {
        InputStream in = new FileInputStream(f);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[65536];
        int n;
        while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
        in.close();
        return buf.toByteArray();
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    private static boolean copyFile(File src, File dst) {
        try {
            InputStream in = new FileInputStream(src);
            OutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            in.close();
            out.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- gallery: swipe between PDFs ----------

    private void openGalleryPdf(final String path) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                File f = new File(path);
                // Если JS передал порядок текущего экрана (setGalleryList),
                // свайп идёт в этом порядке; иначе — файлы из папки этого PDF.
                boolean inList = false;
                for (File g : galleryFiles) {
                    if (g.getAbsolutePath().equals(f.getAbsolutePath())) { inList = true; break; }
                }
                if (!inList) {
                    galleryFiles = listPdfFiles(f.getParentFile());
                }
                galleryIndex = 0;
                for (int i = 0; i < galleryFiles.size(); i++) {
                    if (galleryFiles.get(i).getAbsolutePath().equals(f.getAbsolutePath())) {
                        galleryIndex = i;
                        break;
                    }
                }
                galleryMode = true;
                openPdfFromFile(f);
            }
        });
    }

    // ---------- menu ----------

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, MENU_OPEN, 0, "Открыть PDF");
        menu.add(0, MENU_GALLERY, 0, "Галерея PDF");
        menu.add(0, MENU_SAVE, 0, "Сохранить");
        menu.add(0, MENU_PRINT, 0, "Печать");
        menu.add(0, MENU_SHARE, 0, "Поделиться");
        menu.add(0, MENU_HOME, 0, "Главная");
        menu.add(0, MENU_ABOUT, 0, "О программе");
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == MENU_OPEN) { openFilePicker(); return true; }
        if (id == MENU_GALLERY) { openGallery(); return true; }
        if (id == MENU_SAVE) { saveEditedPdf(); return true; }
        if (id == MENU_PRINT) { printPdf(); return true; }
        if (id == MENU_SHARE) { sharePdf(); return true; }
        if (id == MENU_HOME) { loadGallery(); return true; }
        if (id == MENU_ABOUT) {
            new AlertDialog.Builder(this)
                    .setTitle("PDF Читатель 1.8.0")
                    .setMessage("Просмотр, поиск, пометки и печать PDF.\n\nДвижок: PDF.js 4.10.38 (Mozilla, Apache 2.0).\nПечать — через системный диалог Android: выберите принтер, страницы и копии.\nГалерея — папки с PDF по памяти телефона, свайп влево/вправо листает файлы.")
                    .setPositiveButton("OK", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    // ---------- printing ----------

    private void printPdf() {
        // Печать открытого файла. В 1.5.0 печатался исходный файл
        // (currentPdfOriginalFile) — но на телефоне пользователя
        // диалог печати всё равно не открывался, а печать галочками
        // из галереи работала. Отличие этих двух путей: галерея
        // передаёт PrintDocumentAdapter файлы из памяти телефона
        // напрямую. Здесь делаем то же самое, но надёжнее: копируем
        // исходник во временный файл в кэше (print.pdf) и печатаем
        // его — служба печати получает стабильный файл, который
        // никто не перезаписывает, пока идёт задание. Если и это
        // не сработает — печатаем сам исходник напрямую.
        File src = currentPdfOriginalFile;
        if (src == null || !src.exists()) src = currentPdfFile;
        if (src == null || !src.exists()) {
            toast("Сначала откройте PDF");
            return;
        }
        rememberPage();
        ArrayList<File> one = new ArrayList<File>();
        File tmp = new File(getCacheDir(), "print.pdf");
        try {
            java.io.InputStream in = new java.io.FileInputStream(src);
            copyStream(in, tmp);
            in.close();
            one.add(tmp);
        } catch (Exception e) {
            one.add(src);
        }
        printFiles(one);
    }

    // Печать одного или нескольких файлов одним заданием: страницы всех
    // файлов идут подряд в одном документе (см. PdfPrintAdapter).
    private void printFiles(List<File> files) {
        ArrayList<File> existing = new ArrayList<File>();
        for (File f : files) {
            if (f != null && f.exists()) existing.add(f);
        }
        if (existing.isEmpty()) {
            toast("Нет файлов для печати");
            return;
        }
        String jobName;
        if (existing.size() == 1) {
            jobName = existing.get(0).getName();
        } else {
            jobName = existing.get(0).getName() + " и ещё " + (existing.size() - 1);
        }
        PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
        pm.print(jobName, new PdfPrintAdapter(this, existing, jobName), null);
    }

    // ---------- sharing ----------

    private void sharePdf() {
        if (currentPdfFile == null || !currentPdfFile.exists()) {
            toast("Сначала откройте PDF");
            return;
        }
        try {
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            String name = currentPdfName != null ? currentPdfName : "document.pdf";
            File dst = new File(dir, name.replace('/', '_'));
            copyFile(currentPdfFile, dst);
            Uri uri = Uri.parse("content://com.ngo.pdfreader.fileprovider/shared/" + dst.getName());
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("application/pdf");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Поделиться PDF"));
        } catch (Exception e) {
            toast("Не удалось поделиться: " + e.getMessage());
        }
    }

    // Массовая отправка: несколько PDF одним сообщением (ACTION_SEND_MULTIPLE).
    // Имена в папке shared/ делаются уникальными: одинаковые имена из
    // разных папок иначе перезаписали бы друг друга.
    private void shareFilesUi(String jsonPaths) {
        try {
            JSONArray arr = new JSONArray(jsonPaths);
            if (arr.length() == 0) { toast("Ничего не выбрано"); return; }
            File dir = new File(getCacheDir(), "shared");
            dir.mkdirs();
            ArrayList<Uri> uris = new ArrayList<Uri>();
            for (int i = 0; i < arr.length(); i++) {
                File src = new File(arr.getString(i));
                if (!src.exists()) continue;
                File dst = new File(dir, uniqueSharedName(dir, src.getName()));
                if (!copyFile(src, dst)) continue;
                uris.add(Uri.parse("content://com.ngo.pdfreader.fileprovider/shared/" + dst.getName()));
            }
            if (uris.isEmpty()) { toast("Не удалось подготовить файлы"); return; }
            Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
            intent.setType("application/pdf");
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "Поделиться PDF"));
        } catch (Exception e) {
            toast("Не удалось поделиться: " + e.getMessage());
        }
    }

    private static String uniqueSharedName(File dir, String name) {
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        File f = new File(dir, name);
        int i = 2;
        while (f.exists()) {
            f = new File(dir, base + " (" + i + ")" + ext);
            i++;
        }
        return f.getName();
    }

    // ---------- saving edited PDF ----------

    private void saveEditedPdf() {
        if (!viewerActive || currentPdfFile == null) {
            toast("Сначала откройте PDF");
            return;
        }
        String js = "(function(){"
                + "if(!window.PDFViewerApplication || !PDFViewerApplication.pdfDocument)"
                + "{ Android.toast('Документ ещё не загружен'); return; }"
                + "PDFViewerApplication.pdfDocument.saveDocument().then(function(data){"
                + "var CH=200000; var total=Math.ceil(data.length/CH);"
                + "Android.saveBegin(total, data.length);"
                + "for(var i=0;i<total;i++){"
                + "var chunk=data.subarray(i*CH, Math.min(data.length,(i+1)*CH));"
                + "var bin='';"
                + "for(var j=0;j<chunk.length;j+=8192){"
                + "bin+=String.fromCharCode.apply(null, chunk.subarray(j, Math.min(chunk.length,j+8192)));}"
                + "Android.savePart(i, btoa(bin));}"
                + "Android.saveEnd();"
                + "}).catch(function(e){ Android.toast('Не удалось сохранить: '+e); });"
                + "})();";
        webView.evaluateJavascript(js, null);
    }

    private void finishSave(byte[] bytes) {
        try {
            FileOutputStream fos = new FileOutputStream(currentPdfFile);
            fos.write(bytes);
            fos.close();
            if (server != null) server.setDocFile(currentPdfFile);
        } catch (Exception e) {
            toast("Не удалось сохранить копию: " + e.getMessage());
            return;
        }
        // Файл из галереи пишется напрямую по своему пути.
        if (currentPdfOriginalFile != null) {
            try {
                FileOutputStream fos2 = new FileOutputStream(currentPdfOriginalFile);
                fos2.write(bytes);
                fos2.close();
                toast("Сохранено");
                return;
            } catch (Exception e) {
                // fall through to Save As
            }
        }
        if (currentPdfUri != null && writeBytesToUri(currentPdfUri, bytes)) {
            toast("Сохранено");
            return;
        }
        pendingSaveBytes = bytes;
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        i.putExtra(Intent.EXTRA_TITLE, currentPdfName != null ? currentPdfName : "document.pdf");
        startActivityForResult(i, REQ_SAVE_AS);
        toast("Исходный файл недоступен для записи — выберите, куда сохранить");
    }

    private boolean writeBytesToUri(Uri uri, byte[] bytes) {
        try {
            OutputStream out = getContentResolver().openOutputStream(uri, "wt");
            if (out == null) return false;
            out.write(bytes);
            out.close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- helpers ----------

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    private String readAssetText(String name) {
        try {
            InputStream in = getAssets().open(name);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
            in.close();
            return new String(buf.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    /** Bridge called from home.html, gallery.html and from the save script. */
    public class PdfBridge {
        @JavascriptInterface public void openFile() {
            runOnUiThread(new Runnable() {
                @Override public void run() { openFilePicker(); }
            });
        }
        @JavascriptInterface public void openGallery() {
            runOnUiThread(new Runnable() {
                @Override public void run() { MainActivity.this.openGallery(); }
            });
        }
        @JavascriptInterface public void goHome() {
            runOnUiThread(new Runnable() {
                @Override public void run() { loadGallery(); }
            });
        }
        @JavascriptInterface public void closeApp() {
            runOnUiThread(new Runnable() {
                @Override public void run() { finish(); }
            });
        }
        // Галерея сообщает, есть ли куда возвращаться (папка → Папки,
        // Папки → Все PDF). false — на «Все PDF», там Назад выходит.
        @JavascriptInterface public void setGalleryCanGoBack(final boolean can) {
            galleryCanGoBack = can;
        }
        @JavascriptInterface public void pickRecent() {
            runOnUiThread(new Runnable() {
                @Override public void run() { loadHome(); }
            });
        }
        @JavascriptInterface public String getRecentJson() {
            return recentArray().toString();
        }
        @JavascriptInterface public void openRecent(final int index) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        JSONObject o = recentArray().getJSONObject(index);
                        openPdfFromUri(Uri.parse(o.getString("uri")),
                                o.optString("name"), o.optInt("page", 1));
                    } catch (Exception e) {
                        toast("Не удалось открыть недавний файл — откройте его заново");
                    }
                }
            });
        }
        @JavascriptInterface public boolean hasAllFilesAccess() {
            return MainActivity.this.hasAllFilesAccess();
        }
        @JavascriptInterface public void requestAllFilesAccess() {
            runOnUiThread(new Runnable() {
                @Override public void run() { MainActivity.this.requestAllFilesAccess(); }
            });
        }
        @JavascriptInterface public void requestScan() {
            startScan();
        }
        @JavascriptInterface public String getScanCache() {
            return lastScanJson == null ? "" : lastScanJson;
        }
        @JavascriptInterface public void saveGalleryState(final String view, final String folderPath) {
            galleryStateView = view == null ? "" : view;
            galleryStateFolder = folderPath == null ? "" : folderPath;
        }
        // Позиция прокрутки галереи: сохраняется перед открытием файла,
        // читается один раз при возврате из просмотрщика. При обычном
        // запуске (не из просмотрщика) — всегда 0, список с начала.
        @JavascriptInterface public void saveGalleryScroll(final int y) {
            prefs().edit().putInt("gallery_scroll", Math.max(0, y)).apply();
        }
        @JavascriptInterface public int getGalleryScroll() {
            if (!returningFromViewer) return 0;
            returningFromViewer = false;
            return prefs().getInt("gallery_scroll", 0);
        }
        @JavascriptInterface public String getGalleryState() {
            try {
                JSONObject o = new JSONObject();
                o.put("view", galleryStateView);
                o.put("folder", galleryStateFolder);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }
        @JavascriptInterface public String listFiles(final String folderPath) {
            return listFilesJson(folderPath);
        }
        @JavascriptInterface public String thumbFor(final String path) {
            return MainActivity.this.thumbFor(path);
        }
        @JavascriptInterface public String createFolder(final String parent, final String name) {
            String err = validateName(name);
            if (err != null) return err;
            File dir = new File(parent, name.trim());
            if (dir.exists()) return "Папка с таким именем уже есть";
            return dir.mkdirs() ? "ok" : "Не удалось создать папку";
        }
        @JavascriptInterface public String renameFolder(final String path, final String newName) {
            String err = validateName(newName);
            if (err != null) return err;
            File f = new File(path);
            if (isProtectedFolder(f)) return "Папку Download переименовывать нельзя";
            File dest = new File(f.getParent(), newName.trim());
            if (dest.exists()) return "Папка с таким именем уже есть";
            return f.renameTo(dest) ? "ok" : "Не удалось переименовать папку";
        }
        @JavascriptInterface public String deleteFolder(final String path) {
            File f = new File(path);
            if (isProtectedFolder(f)) return "Папку Download удалять нельзя";
            return deleteRecursive(f) ? "ok" : "Не удалось удалить папку";
        }
        @JavascriptInterface public String renameFile(final String path, final String newName) {
            String err = validateName(newName);
            if (err != null) return err;
            String n = newName.trim();
            if (!n.toLowerCase(Locale.US).endsWith(".pdf")) n += ".pdf";
            File f = new File(path);
            File dest = new File(f.getParent(), n);
            if (dest.exists()) return "Файл с таким именем уже есть";
            return f.renameTo(dest) ? "ok" : "Не удалось переименовать файл";
        }
        @JavascriptInterface public String deleteFile(final String path) {
            File f = new File(path);
            return f.delete() ? "ok" : "Не удалось удалить файл";
        }
        @JavascriptInterface public String moveFile(final String path, final String destFolder) {
            File f = new File(path);
            File dest = new File(destFolder, f.getName());
            if (dest.exists()) return "В этой папке файл с таким именем уже есть";
            if (f.renameTo(dest)) return "ok";
            if (copyFile(f, dest) && f.delete()) return "ok";
            return "Не удалось перенести файл";
        }
        // ---------- массовый выбор: отправить / перенести / копировать / удалить ----------
        @JavascriptInterface public void shareFiles(final String jsonPaths) {
            runOnUiThread(new Runnable() {
                @Override public void run() { shareFilesUi(jsonPaths); }
            });
        }
        @JavascriptInterface public void printFiles(final String jsonPaths) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        JSONArray arr = new JSONArray(jsonPaths);
                        ArrayList<File> files = new ArrayList<File>();
                        for (int i = 0; i < arr.length(); i++) files.add(new File(arr.getString(i)));
                        MainActivity.this.printFiles(files);
                    } catch (Exception e) {
                        toast("Не удалось отправить на печать: " + e.getMessage());
                    }
                }
            });
        }
        // Сведения о файле: имя, размер, дата, путь, число страниц
        // и размер первой страницы (мм) — для меню «Сведения» в галерее.
        @JavascriptInterface public String fileInfo(final String path) {
            try {
                File f = new File(path);
                if (!f.exists()) return "{\"error\":\"Файл не найден\"}";
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("size", f.length());
                o.put("mtime", f.lastModified());
                o.put("path", f.getAbsolutePath());
                int pages = 0;
                double wMm = 0, hMm = 0;
                try {
                    ParcelFileDescriptor fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
                    PdfRenderer r = new PdfRenderer(fd);
                    pages = r.getPageCount();
                    if (pages > 0) {
                        PdfRenderer.Page p0 = r.openPage(0);
                        wMm = p0.getWidth() * 25.4 / 72.0;
                        hMm = p0.getHeight() * 25.4 / 72.0;
                        p0.close();
                    }
                    r.close();
                } catch (Exception ignored) {}
                o.put("pages", pages);
                o.put("widthMm", Math.round(wMm * 10) / 10.0);
                o.put("heightMm", Math.round(hMm * 10) / 10.0);
                return o.toString();
            } catch (Exception e) {
                return "{\"error\":\"" + e.getMessage() + "\"}";
            }
        }
        // Настройки галереи: тема (light/dark) и сортировка — хранятся
        // в SharedPreferences, применяются при загрузке галереи.
        @JavascriptInterface public String getSetting(final String key, final String def) {
            return prefs().getString(key, def);
        }
        @JavascriptInterface public void setSetting(final String key, final String value) {
            prefs().edit().putString(key, value).apply();
        }
        // ---------- исключённые ----------
        // Добавить файлы/папки в список исключённых: они пропадают из
        // галереи и больше не сканируются. Папка исключается целиком
        // (вместе с подпапками). После вызова JS делает requestScan —
        // галерея сразу перерисовывается без исключённых.
        @JavascriptInterface public String excludePaths(final String jsonPaths) {
            try {
                JSONObject o = excludedJson();
                JSONArray files = o.optJSONArray("files");
                JSONArray folders = o.optJSONArray("folders");
                if (files == null) { files = new JSONArray(); o.put("files", files); }
                if (folders == null) { folders = new JSONArray(); o.put("folders", folders); }
                Set<String> fSet = excludedFiles();
                Set<String> dSet = excludedFolders();
                int added = 0;
                JSONArray arr = new JSONArray(jsonPaths);
                for (int i = 0; i < arr.length(); i++) {
                    String p = arr.getString(i);
                    File f = new File(p);
                    if (f.isDirectory()) {
                        if (dSet.add(p)) { folders.put(p); added++; }
                    } else {
                        if (fSet.add(p)) { files.put(p); added++; }
                    }
                }
                saveExcluded(o);
                return "Исключено: " + added;
            } catch (Exception e) {
                return "Ошибка: " + e.getMessage();
            }
        }
        // Вернуть из исключённых: убрать пути из списка. JS после
        // вызова делает requestScan — папка сразу сканируется заново,
        // и новые файлы, появившиеся пока она была исключена, находятся.
        @JavascriptInterface public String restorePaths(final String jsonPaths) {
            try {
                JSONObject o = excludedJson();
                JSONArray arr = new JSONArray(jsonPaths);
                Set<String> drop = new HashSet<String>();
                for (int i = 0; i < arr.length(); i++) drop.add(arr.getString(i));
                JSONObject out = new JSONObject();
                JSONArray files = new JSONArray();
                JSONArray folders = new JSONArray();
                JSONArray oldFiles = o.optJSONArray("files");
                JSONArray oldFolders = o.optJSONArray("folders");
                if (oldFiles != null) for (int i = 0; i < oldFiles.length(); i++) {
                    String p = oldFiles.getString(i);
                    if (!drop.contains(p)) files.put(p);
                }
                if (oldFolders != null) for (int i = 0; i < oldFolders.length(); i++) {
                    String p = oldFolders.getString(i);
                    if (!drop.contains(p)) folders.put(p);
                }
                out.put("files", files);
                out.put("folders", folders);
                saveExcluded(out);
                return "Восстановлено: " + drop.size();
            } catch (Exception e) {
                return "Ошибка: " + e.getMessage();
            }
        }
        // Список исключённых для экрана «Исключённые»:
        // [{path, name, type:"file"|"folder"}].
        @JavascriptInterface public String getExcluded() {
            try {
                JSONArray out = new JSONArray();
                JSONObject o = excludedJson();
                JSONArray files = o.optJSONArray("files");
                JSONArray folders = o.optJSONArray("folders");
                if (files != null) for (int i = 0; i < files.length(); i++) {
                    String p = files.getString(i);
                    JSONObject item = new JSONObject();
                    item.put("path", p);
                    item.put("name", new File(p).getName());
                    item.put("type", "file");
                    out.put(item);
                }
                if (folders != null) for (int i = 0; i < folders.length(); i++) {
                    String p = folders.getString(i);
                    JSONObject item = new JSONObject();
                    item.put("path", p);
                    item.put("name", new File(p).getName());
                    item.put("type", "folder");
                    out.put(item);
                }
                return out.toString();
            } catch (Exception e) {
                return "[]";
            }
        }
        @JavascriptInterface public String moveFiles(final String jsonPaths, final String destFolder) {
            int moved = 0, skipped = 0, failed = 0;
            try {
                JSONArray arr = new JSONArray(jsonPaths);
                for (int i = 0; i < arr.length(); i++) {
                    File f = new File(arr.getString(i));
                    File dest = new File(destFolder, f.getName());
                    if (dest.exists()) { skipped++; continue; }
                    if (f.renameTo(dest)) { moved++; continue; }
                    if (copyFile(f, dest) && f.delete()) moved++; else failed++;
                }
            } catch (Exception e) { return "Ошибка: " + e.getMessage(); }
            return "Перенесено: " + moved
                    + (skipped > 0 ? " • уже есть: " + skipped : "")
                    + (failed > 0 ? " • не удалось: " + failed : "");
        }
        @JavascriptInterface public String copyFiles(final String jsonPaths, final String destFolder) {
            int copied = 0, skipped = 0, failed = 0;
            try {
                JSONArray arr = new JSONArray(jsonPaths);
                for (int i = 0; i < arr.length(); i++) {
                    File f = new File(arr.getString(i));
                    File dest = new File(destFolder, f.getName());
                    if (dest.exists()) { skipped++; continue; }
                    if (copyFile(f, dest)) copied++; else failed++;
                }
            } catch (Exception e) { return "Ошибка: " + e.getMessage(); }
            return "Скопировано: " + copied
                    + (skipped > 0 ? " • уже есть: " + skipped : "")
                    + (failed > 0 ? " • не удалось: " + failed : "");
        }
        @JavascriptInterface public String deleteFiles(final String jsonPaths) {
            int deleted = 0, failed = 0;
            try {
                JSONArray arr = new JSONArray(jsonPaths);
                for (int i = 0; i < arr.length(); i++) {
                    File f = new File(arr.getString(i));
                    if (f.delete()) deleted++; else failed++;
                }
            } catch (Exception e) { return "Ошибка: " + e.getMessage(); }
            return "Удалено: " + deleted + (failed > 0 ? " • не удалось: " + failed : "");
        }
        @JavascriptInterface public void openGalleryPdf(final String path) {
            MainActivity.this.openGalleryPdf(path);
        }
        // Сигнал из gallery-viewer.js: PDF.js реально загрузил документ.
        // Без него за 8 секунд сработает упрощённый просмотрщик.
        @JavascriptInterface public void viewerLoaded() {
            viewerLoadedOk = true;
        }
        // «Отправить» в контекстном меню открытого файла (рядом с
        // «Печать»): отправляет текущий PDF через системный выбор
        // приложения, как кнопка «Отправить» при выборе галочками.
        @JavascriptInterface public void shareCurrentPdf() {
            runOnUiThread(new Runnable() {
                @Override public void run() { sharePdf(); }
            });
        }

        /* ===== Обновления программы из релизов GitHub =====
           Репозиторий: https://github.com/alenjk93-del/PDFReader
           Новые версии публикуются как GitHub Releases, APK прикладывается
           к релизу файлом PDFReader-vX.Y.Z.apk; версия определяется по имени.
           Скачанный APK перед установкой проверяется: пакет должен быть
           тот же, код версии — новее установленного, а подпись — совпадать
           с подписью установленной программы. */
        private static final String UPD_RELEASES_API = "https://api.github.com/repos/alenjk93-del/PDFReader/releases?per_page=30";
        private static final String UPD_APK_NAME = "PDFReader-update.apk";

        @JavascriptInterface public String updVersion() {
            try {
                PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return "{\"name\":" + JSONObject.quote(pi.versionName) + ",\"code\":" + pi.versionCode + "}";
            } catch (Exception e) { return "{\"name\":\"?\",\"code\":0}"; }
        }

        private String updHttpGet(String urlStr) throws Exception {
            HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android)");
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setConnectTimeout(30000); c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return bos.toString("UTF-8");
        }

        private int updCmpVer(String a, String b) {
            String[] pa = a.split("\\."), pb = b.split("\\.");
            int len = Math.max(pa.length, pb.length);
            for (int i = 0; i < len; i++) {
                int va = i < pa.length ? Integer.parseInt(pa[i]) : 0;
                int vb = i < pb.length ? Integer.parseInt(pb[i]) : 0;
                if (va != vb) return va < vb ? -1 : 1;
            }
            return 0;
        }

        private void updJs(final String js) {
            runOnUiThread(new Runnable() { @Override public void run() {
                if (webView != null) webView.evaluateJavascript(js, null);
            }});
        }

        @JavascriptInterface public void updAutoCheck() {
            if (updAutoChecked) return;
            updAutoChecked = true;
            updCheckInternal(true);
        }

        @JavascriptInterface public void updCheck() {
            updCheckInternal(false);
        }

        private void updCheckInternal(final boolean auto) {
            new Thread(new Runnable() { @Override public void run() {
                String out;
                try {
                    String json = updHttpGet(UPD_RELEASES_API);
                    JSONArray rels = new JSONArray(json);
                    Pattern pat = Pattern.compile("(?i)PDFReader-v([0-9]+(?:\\.[0-9]+)*)\\.apk");
                    String bestName = null, bestVer = null, bestHref = null; long bestSize = 0;
                    for (int i = 0; i < rels.length(); i++) {
                        JSONObject rel = rels.optJSONObject(i);
                        if (rel == null || rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) continue;
                        JSONArray assets = rel.optJSONArray("assets");
                        if (assets == null) continue;
                        for (int j = 0; j < assets.length(); j++) {
                            JSONObject a = assets.optJSONObject(j);
                            if (a == null) continue;
                            String name = a.optString("name", "");
                            Matcher m = pat.matcher(name);
                            if (!m.matches()) continue;
                            String ver = m.group(1);
                            if (bestVer == null || updCmpVer(ver, bestVer) > 0) {
                                bestVer = ver; bestName = name;
                                bestHref = a.optString("browser_download_url", "");
                                bestSize = a.optLong("size", 0);
                            }
                        }
                    }
                    if (bestName == null || bestHref == null || bestHref.length() == 0) {
                        out = "{\"ok\":false,\"error\":\"Нет опубликованных обновлений\"}";
                    } else {
                        out = "{\"ok\":true,\"name\":" + JSONObject.quote(bestName) + ",\"version\":" + JSONObject.quote(bestVer) + ",\"size\":" + bestSize + ",\"href\":" + JSONObject.quote(bestHref) + "}";
                    }
                } catch (Exception e) {
                    out = "{\"ok\":false,\"error\":" + JSONObject.quote("Не удалось проверить обновления: " + e.getMessage()) + "}";
                }
                updJs("window.__updCheckResult && window.__updCheckResult(" + out + "," + auto + ")");
            }}).start();
        }

        @JavascriptInterface public void updDownload(final String href) {
            new Thread(new Runnable() { @Override public void run() {
                File dir = new File(getCacheDir(), "shared"); dir.mkdirs();
                File outFile = new File(dir, UPD_APK_NAME);
                try {
                    if (href == null || !href.startsWith("https://github.com/alenjk93-del/PDFReader/releases/download/")) {
                        throw new Exception("неверная ссылка обновления");
                    }
                    String url = href;
                    HttpURLConnection c = null;
                    int code = 0;
                    for (int hop = 0; hop < 6; hop++) {
                        c = (HttpURLConnection) new URL(url).openConnection();
                        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android)");
                        c.setConnectTimeout(30000); c.setReadTimeout(60000);
                        c.setInstanceFollowRedirects(false);
                        code = c.getResponseCode();
                        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                            String loc = c.getHeaderField("Location");
                            c.disconnect();
                            if (loc == null || loc.length() == 0) throw new Exception("HTTP " + code);
                            url = new URL(new URL(url), loc).toString();
                            continue;
                        }
                        break;
                    }
                    if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
                    long total = c.getContentLengthLong();
                    InputStream in = c.getInputStream();
                    FileOutputStream fos = new FileOutputStream(outFile);
                    byte[] buf = new byte[32768]; int n; long done = 0;
                    long lastReport = System.currentTimeMillis(), lastBytes = 0;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n); done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastReport >= 400) {
                            long kbps = (done - lastBytes) * 1000 / Math.max(1, now - lastReport) / 1024;
                            final long d = done, t2 = total, s = kbps;
                            updJs("window.__updProgress && window.__updProgress(" + d + "," + t2 + "," + s + ")");
                            lastReport = now; lastBytes = done;
                        }
                    }
                    fos.close(); in.close();
                    PackageManager pm = getPackageManager();
                    PackageInfo arch = pm.getPackageArchiveInfo(outFile.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                    if (arch == null) throw new Exception("не удалось прочитать скачанный файл");
                    if (!getPackageName().equals(arch.packageName)) throw new Exception("скачанный файл — другая программа");
                    PackageInfo inst = pm.getPackageInfo(getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                    if (arch.versionCode <= inst.versionCode) throw new Exception("скачанная версия не новее установленной");
                    String sArch = updSigner(arch), sInst = updSigner(inst);
                    if (sArch == null || sInst == null || !sArch.equals(sInst)) throw new Exception("подпись файла не совпадает с установленной программой");
                    updJs("window.__updDownloadDone && window.__updDownloadDone({\"ok\":true,\"versionName\":" + JSONObject.quote(arch.versionName) + ",\"versionCode\":" + arch.versionCode + "})");
                } catch (Exception e) {
                    try { outFile.delete(); } catch (Exception ignored) {}
                    updJs("window.__updDownloadDone && window.__updDownloadDone({\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "})");
                }
            }}).start();
        }

        private String updSigner(PackageInfo pi) {
            try {
                if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
                    Signature[] sigs = pi.signingInfo.getApkContentsSigners();
                    if (sigs != null && sigs.length > 0) return Base64.encodeToString(sigs[0].toByteArray(), Base64.NO_WRAP);
                }
                if (pi.signatures != null && pi.signatures.length > 0) return Base64.encodeToString(pi.signatures[0].toByteArray(), Base64.NO_WRAP);
            } catch (Exception ignored) {}
            return null;
        }

        @JavascriptInterface public void updInstall() {
            runOnUiThread(new Runnable() { @Override public void run() {
                try {
                    Uri uri = Uri.parse("content://com.ngo.pdfreader.fileprovider/shared/" + UPD_APK_NAME);
                    Intent it = new Intent(Intent.ACTION_VIEW);
                    it.setDataAndType(uri, "application/vnd.android.package-archive");
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(it);
                } catch (Exception e) { toast("Не удалось начать установку: " + e.getMessage()); }
            }});
        }

        @JavascriptInterface public void setGalleryList(final String jsonPaths) {
            try {
                JSONArray arr = new JSONArray(jsonPaths);
                List<File> list = new ArrayList<File>();
                for (int i = 0; i < arr.length(); i++) list.add(new File(arr.getString(i)));
                galleryFiles = list;
            } catch (Exception ignored) {}
        }
        @JavascriptInterface public boolean isGalleryMode() {
            return galleryMode;
        }
        // Готовит следующий/предыдущий файл к открытию В ТОМ ЖЕ
        // просмотрщике: копирует его в current.pdf и обновляет состояние.
        // Сам документ открывает уже JS через PDFViewerApplication.open()
        // без перезагрузки страницы — поэтому перелистывание плавное,
        // без тёмной паузы и прыжков. Возвращает имя файла (для
        // заголовка) или "" при ошибке.
        @JavascriptInterface public String prepareNextFile(final int delta) {
            if (!galleryMode || galleryFiles.isEmpty()) return "";
            galleryIndex = (galleryIndex + delta + galleryFiles.size()) % galleryFiles.size();
            File f = galleryFiles.get(galleryIndex);
            try {
                File cache = new File(getCacheDir(), "current.pdf");
                InputStream in = new FileInputStream(f);
                copyStream(in, cache);
                in.close();
                currentPdfFile = cache;
                currentPdfUri = Uri.fromFile(f);
                currentPdfOriginalFile = f;
                currentPdfName = f.getName();
                restorePage = 1;
                if (server != null) server.setDocFile(cache);
                addRecent(currentPdfUri, currentPdfName);
            } catch (Exception e) {
                toast("Не удалось открыть PDF: " + e.getMessage());
                return "";
            }
            toast((galleryIndex + 1) + " из " + galleryFiles.size() + " • " + f.getName());
            return f.getName();
        }
        // Запасной путь: открыть текущий файл полной перезагрузкой
        // просмотрщика (старый механизм). Используется, только если
        // открытие на месте в JS почему-то не удалось.
        @JavascriptInterface public void reopenCurrent() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!galleryMode || galleryFiles.isEmpty()) return;
                    openPdfFromFile(galleryFiles.get(galleryIndex));
                }
            });
        }
        @JavascriptInterface public void toast(final String msg) {
            MainActivity.this.toast(msg);
        }
        @JavascriptInterface public void saveBegin(int totalChunks, int totalBytes) {
            synchronized (saveLock) {
                saveBuffer = new ByteArrayOutputStream(totalBytes);
                saveExpectedChunks = totalChunks;
                saveReceivedChunks = 0;
            }
        }
        @JavascriptInterface public void savePart(int index, String base64) {
            synchronized (saveLock) {
                if (saveBuffer == null) return;
                try {
                    byte[] chunk = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
                    saveBuffer.write(chunk);
                    saveReceivedChunks++;
                } catch (Exception ignored) {}
            }
        }
        @JavascriptInterface public void saveEnd() {
            final byte[] bytes;
            synchronized (saveLock) {
                if (saveBuffer == null || saveReceivedChunks != saveExpectedChunks) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this,
                                    "Сохранение прервано: получено не всё",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                bytes = saveBuffer.toByteArray();
                saveBuffer = null;
            }
            runOnUiThread(new Runnable() {
                @Override public void run() { finishSave(bytes); }
            });
        }
    }
}
