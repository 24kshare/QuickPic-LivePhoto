package io.quickpic.livephoto;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.Toast;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 看图页菜单接入点。
 *
 * 由 scripts/patch_livephoto.py 注入到查看器控制器：
 *   com.alensw.ui.c.as  (新版，GalleryActivity 走这条)
 *   com.alensw.ui.c.dp  (旧版)
 *
 * 关键点：快图的 CommonFile 是混淆过的 bean，a()/b()/g() 谁是路径谁是 MIME
 * 不能靠猜（实测 a() 返回 image/jpeg）。所以这里直接接收对象，反射把所有
 * String 字段/方法都取出来，挑「磁盘上真实存在」的那个当路径。
 */
public final class LivePhotoUi {

    private static final String TAG = "LivePhoto";

    /** 诊断模式：非动态照片也显示菜单项，点击后弹出识别原因。正式包必须为 false。 */
    private static final boolean DIAG = false;

    /** 把「动态照片」放到标题栏当图标按钮，一点即播（否则要先进菜单）。 */
    private static final boolean ACTION_ITEM = true;

    private static final int MENU_ID = 0x00F0A0C1;
    private static final int MENU_ORDER = 1000;
    private static final String TITLE = "动态照片";
    private static final String TITLE_DIAG = "动态照片(检测)";

    private static final Map<String, LivePhotoInfo> CACHE = new HashMap<String, LivePhotoInfo>();
    private static final int CACHE_MAX = 64;

    // 路径 -> 1 是动态照片 / 0 不是。
    // 关键：bf/e.c(index) 每次都 new 一个 File，绝不能用 File 对象做缓存 key，
    // 否则每帧都当成新格子重新探测 + postInvalidate，陷入无限重绘。统一用路径字符串。
    private static final Map<String, Integer> BADGE_STATE =
            Collections.synchronizedMap(new HashMap<String, Integer>());
    private static final HashSet<String> PENDING = new HashSet<String>();
    private static final int BADGE_MAX = 2048;

    private static volatile ExecutorService WORKER;
    private static final Map<Class<?>, Field> ADAPTER_FIELDS =
            Collections.synchronizedMap(new HashMap<Class<?>, Field>());
    // 不同网格的 adapter 类不同（bf 图片网格=bq，z 网格=ae，bz 文件夹网格=ci），
    // 都注入了 lpFile(int)。Method 必须按 adapter 的 Class 缓存，不能只缓存一个。
    private static final Map<Class<?>, Method> LP_FILE_METHODS =
            Collections.synchronizedMap(new HashMap<Class<?>, Method>());
    private static final java.util.Set<Class<?>> LP_FILE_MISSING =
            Collections.synchronizedSet(new HashSet<Class<?>>());
    private static Paint BG_PAINT;
    private static Paint TEXT_PAINT;
    private static final RectF BOX = new RectF();

    private LivePhotoUi() {
    }

    public static int menuId() {
        return MENU_ID;
    }

    // ------------------------------------------------------------ 注入入口

    /** as 版：直接拿到控制器持有的文件 bean。 */
    public static void configure(Context context, Menu menu, Object file) {
        LAST_CONTEXT = context;
        String path = resolve(file);
        Log.i(TAG, "configure[v28] file=" + describe(file) + " -> path=" + path);
        configure(context, menu, path);
    }

    public static void onMenu(Context context, Object file) {
        LAST_CONTEXT = context;
        String path = resolve(file);
        Log.i(TAG, "menu click file=" + describe(file) + " -> path=" + path);
        onMenu(context, path);
    }

    /** dp 版：老查看器只给了字符串。 */
    public static void configure(Context context, Menu menu, String path) {
        Log.i(TAG, "configure[v28] entered, path=" + path + " menu=" + (menu != null));
        try {
            if (menu == null) return;
            if (menu.findItem(MENU_ID) != null) menu.removeItem(MENU_ID);

            LivePhotoInfo info = inspect(path);
            boolean live = info != null && info.isPlayable();
            if (!live && !DIAG) return;

            MenuItem item = menu.add(Menu.NONE, MENU_ID, MENU_ORDER,
                    live ? TITLE : TITLE_DIAG);
            if (live) {
                item.setIcon(new LiveBadgeDrawable(context));
                if (ACTION_ITEM) item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
                maybeAutoPlay(context, path);
            } else {
                item.setIcon(android.R.drawable.ic_menu_slideshow);
                item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
            }
        } catch (Throwable throwable) {
            Log.e(TAG, "configure failed", throwable);
        }
    }

    public static void onMenu(Context context, String path) {
        Log.i(TAG, "menu click[v28]: " + path);
        LivePhotoInfo info = inspect(path);
        if (info == null || !info.isPlayable()) {
            String reason = path == null || path.length() == 0 ? "路径为空" : String.valueOf(info);
            Toast.makeText(context, "未识别: " + reason, Toast.LENGTH_LONG).show();
            return;
        }
        play(context, path);
    }

    // ------------------------------------------------------------ 播放

    /** 自动播放只对「新打开的一张」生效，默认开关关闭。 */
    private static volatile String LAST_AUTO_PATH;
    private static final String PREF_AUTOPLAY = "livephoto_autoplay";

    /** 设置项：是否在打开动态照片时自动跳播放页。默认关（点击播放）。 */
    public static boolean autoPlay(Context context) {
        try {
            android.content.SharedPreferences prefs =
                    android.preference.PreferenceManager.getDefaultSharedPreferences(context);
            return prefs.getBoolean(PREF_AUTOPLAY, false);
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static void maybeAutoPlay(Context context, String path) {
        if (path == null || !(context instanceof Activity)) return;
        if (path.equals(LAST_AUTO_PATH)) return;
        LAST_AUTO_PATH = path;
        if (!autoPlay(context)) return;
        final Activity activity = (Activity) context;
        final String target = path;
        activity.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (!activity.isFinishing()) play(activity, target);
                } catch (Throwable ignored) {
                }
            }
        }, 300L);
    }

    /**
     * 回到 v13 架构：点 LIVE 按钮 → 跳独立播放页，不盖浮层。
     * 这样看图页的原生左右滑动完全不受影响。看图页没有可挂的翻页回调，
     * 浮层方案要跟随原生翻页就必须拦截手势，必然丢掉原生动画。
     */
    public static void play(Context context, String path) {
        if (path == null || path.length() == 0) return;
        Intent intent = new Intent(context, LivePhotoActivity.class);
        intent.putExtra(LivePhotoActivity.EXTRA_PATH, path);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        try {
            context.startActivity(intent);
        } catch (Throwable throwable) {
            Log.e(TAG, "startActivity failed", throwable);
            Toast.makeText(context, "无法打开动态照片页", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ 路径解析

    private static String resolve(Object file) {
        return resolve(file, true);
    }

    private static String resolve(Object file, boolean verbose) {
        if (file == null) return null;
        if (file instanceof String) {
            String text = (String) file;
            return new File(text).isFile() ? text : null;
        }
        if (file instanceof File) {
            File direct = (File) file;
            return direct.isFile() ? direct.getAbsolutePath() : null;
        }
        if (file instanceof Uri) {
            return pathOf((Uri) file);
        }

        List<String> candidates = new ArrayList<String>();
        List<String> trace = new ArrayList<String>();
        collectStrings(file, candidates, trace);
        if (verbose) Log.i(TAG, "resolve probe " + describe(file) + " " + trace);

        // 1) 直接就是完整路径
        for (String candidate : candidates) {
            if (candidate != null && candidate.length() > 0 && new File(candidate).isFile()) {
                return candidate;
            }
        }

        // 2) 目录 + 文件名（LocalFile 是 k=目录、c=文件名 分开存的）
        for (String dir : candidates) {
            if (dir == null || dir.length() == 0) continue;
            for (String name : candidates) {
                if (name == null || name.length() == 0 || name.equals(dir)) continue;
                if (name.indexOf('/') >= 0) continue;
                File combined = new File(dir, name);
                if (combined.isFile()) return combined.getAbsolutePath();
            }
        }

        if (verbose) Log.w(TAG, "resolve failed, candidates=" + candidates);
        return null;
    }

    /** 反射收集所有可能的字符串值：公开无参方法 + 全层级 String 字段。 */
    private static void collectStrings(Object file, List<String> out, List<String> trace) {
        Class<?> type = file.getClass();

        try {
            for (Method method : type.getMethods()) {
                if (method.getParameterTypes().length != 0) continue;
                if (method.getReturnType() != String.class) continue;
                if ("toString".equals(method.getName()) || "hashCode".equals(method.getName())) {
                    continue;
                }
                try {
                    Object value = method.invoke(file);
                    if (value != null) {
                        trace.add(method.getName() + "()=" + value);
                        add(out, (String) value);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            Field[] fields;
            try {
                fields = current.getDeclaredFields();
            } catch (Throwable throwable) {
                break;
            }
            for (Field field : fields) {
                if (field.getType() != String.class) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(file);
                    if (value != null) {
                        trace.add(field.getName() + "=" + value);
                        add(out, (String) value);
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        // content:// 兜底：从 Uri 反查 MediaStore 的绝对路径
        String fromUri = pathOfUri(file);
        if (fromUri != null) {
            trace.add("uriPath=" + fromUri);
            add(out, fromUri);
        }
    }

    private static void add(List<String> out, String value) {
        if (value == null || value.length() == 0) return;
        if (!out.contains(value)) out.add(value);
    }

    private static String pathOf(Uri uri) {
        if (uri == null) return null;
        try {
            if ("file".equals(uri.getScheme())) {
                String path = uri.getPath();
                return path != null && new File(path).isFile() ? path : null;
            }
            if ("content".equals(uri.getScheme())) return queryPath(uri);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String pathOfUri(Object file) {
        try {
            Method method = file.getClass().getMethod("i");
            Object result = method.invoke(file);
            if (result instanceof Uri) return pathOf((Uri) result);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String queryPath(Uri uri) {
        Cursor cursor = null;
        try {
            Context context = currentContext();
            if (context == null) return null;
            cursor = context.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DATA}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Context currentContext() {
        return LAST_CONTEXT;
    }

    private static volatile Context LAST_CONTEXT;

    private static String describe(Object file) {
        if (file == null) return "null";
        try {
            return file.getClass().getName();
        } catch (Throwable throwable) {
            return "?";
        }
    }

    // ------------------------------------------------------------ 网格角标

    /**
     * 由 ImageGridView 的单元格绘制流程调用（每帧、每个可见格子一次）。
     *
     * 位置：ImageGridView.a(Canvas,int,RectF) 的唯一出口之前，
     * 此时缩略图已经画完，这里再盖一个 LIVE 角标。
     *
     * 同步探测：v19 用异步 worker + postInvalidate 触发二次重绘，但这套机制
     * 在真机网格上不稳定——只有点击/返回碰巧重绘的那一格才显示角标，
     * 进相册时完全不显示。改为第一次绘制就同步 inspect 并直接画：
     * inspect 自带按 (path,size,mtime) 的缓存，命中后是纯内存比较，很快。
     */
    /** 文件夹网格的 adapter：格子是目录，永远不会有单图角标，直接跳过。 */
    private static final java.util.Set<Class<?>> NO_BADGE_ADAPTERS =
            java.util.Collections.newSetFromMap(
                    new java.util.WeakHashMap<Class<?>, Boolean>());

    public static void drawBadge(Object grid, Canvas canvas, int index, RectF rect) {
        Object adapter = adapterOf(grid);
        if (adapter == null) return;
        String an = shortName(adapter.getClass().getName());
        if (NO_BADGE_ADAPTERS.contains(adapter.getClass())) return;
        try {
            Object cell = cellAt(grid, index);
            if (cell == null) {
                logBadge(an, index, "CELL_NULL", null);
                return;
            }
            String path = cellPath(cell);
            if (path == null || path.length() == 0) {
                // 文件夹网格的格子是目录（com.alensw.a.e 继承 File，isFile() 为 false）。
                // v24 及之前这里每帧每格都调 dumpCell() 做全量反射诊断（getMethod /
                // getDeclaredFields / c(0)），文件夹网格首屏因此明显卡顿。
                // 现在只记一条去重日志，并把这类 adapter 记下来，后续帧直接跳过。
                if (cell instanceof File && !((File) cell).isFile()) {
                    NO_BADGE_ADAPTERS.add(adapter.getClass());
                }
                logBadge(an, index, "UNRESOLVED", null);
                return;
            }
            Integer state = BADGE_STATE.get(path);
            if (state == null) {
                // 同步探测，结果立刻可用于本次绘制，绝不依赖二次重绘
                LivePhotoInfo info = inspect(path, true);
                state = (info != null && info.isPlayable()) ? 1 : 0;
                if (BADGE_STATE.size() > BADGE_MAX) BADGE_STATE.clear();
                BADGE_STATE.put(path, Integer.valueOf(state));
            }
            if (state.intValue() == 1) {
                paintBadge(canvas, rect);
                logBadge(an, index, "PAINT", path);
            } else {
                logBadge(an, index, "NO_LIVE", path);
            }
        } catch (Throwable throwable) {
            logBadge(an, index, "ERROR", throwable.toString());
        }
    }

    private static String shortName(String adapterName) {
        if (adapterName == null || adapterName.equals("?")) return "?";
        int dot = adapterName.lastIndexOf('.');
        return dot >= 0 ? adapterName.substring(dot + 1) : adapterName;
    }

    /**
     * 按「adapter + 结果类别」去重，每类只留 2 条样例，避免文件夹网格那种
     * 每帧每格刷屏把真实情况冲掉。日志总量很小，logcat 不会覆盖。
     */
    private static final java.util.Map<String, Integer> BADGE_SEEN =
            new java.util.HashMap<String, Integer>();

    private static void logBadge(String adapter, int index, String kind, String detail) {
        String key = adapter + "|" + kind;
        synchronized (BADGE_SEEN) {
            Integer count = BADGE_SEEN.get(key);
            int seen = count == null ? 0 : count.intValue();
            if (seen >= 2) return;
            BADGE_SEEN.put(key, Integer.valueOf(seen + 1));
        }
        Log.i(TAG, "badge [" + adapter + "] idx=" + index + " " + kind
                + (detail == null ? "" : " " + detail));
    }

    private static String absOf(Object file) {
        try {
            if (file instanceof File) return ((File) file).getAbsolutePath();
        } catch (Throwable ignored) {
        }
        return "?";
    }

    /** 把格子对象（com.alensw.a.e）的真实结构摊开，供一次定位。 */
    private static String dumpCell(Object cell) {
        StringBuilder sb = new StringBuilder();
        sb.append("cls=").append(describe(cell));
        try {
            if (cell instanceof File) sb.append(" abs=").append(((File) cell).getAbsolutePath());
        } catch (Throwable t) { sb.append(" abs=ERR(").append(t).append(")"); }
        // c() 取子项：e.c(0) 是该文件代表的第一项
        try {
            java.lang.reflect.Method c = cell.getClass().getMethod("c", int.class);
            Object child = c.invoke(cell, Integer.valueOf(0));
            if (child instanceof File) {
                sb.append(" c0=").append(((File) child).getAbsolutePath());
            } else {
                sb.append(" c0=").append(child);
            }
        } catch (Throwable t) { sb.append(" c0=ERR(").append(t.getClass().getSimpleName()).append(")"); }
        // g(0) 文件名
        try {
            java.lang.reflect.Method g = cell.getClass().getMethod("g", int.class);
            sb.append(" g0=").append(g.invoke(cell, Integer.valueOf(0)));
        } catch (Throwable t) { sb.append(" g0=NA"); }
        // 所有 String 字段
        try {
            for (Class<?> cls = cell.getClass(); cls != null && cls != Object.class;
                 cls = cls.getSuperclass()) {
                for (java.lang.reflect.Field field : cls.getDeclaredFields()) {
                    if (field.getType() != String.class) continue;
                    if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                    try {
                        field.setAccessible(true);
                        Object v = field.get(cell);
                        if (v != null) sb.append(" f:").append(field.getName()).append("=").append(v);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String adapterName(Object grid) {
        Object adapter = adapterOf(grid);
        return adapter == null ? "adapter=null" : "adapter=" + adapter.getClass().getName();
    }

    private static Object adapterOf(Object grid) {
        try {
            // 按 grid 的实际类缓存 Field：文件夹网格和图片网格可能不是同一个
            // View 类，全局只缓存一个 Field 会对另一个类反射失败，adapter 恒为 null。
            Class<?> type = grid.getClass();
            Field field = ADAPTER_FIELDS.get(type);
            if (field == null) {
                try {
                    field = type.getDeclaredField("r");
                } catch (Throwable noDirect) {
                    // r 可能在父类里
                    Class<?> c = type;
                    while (c != null && field == null) {
                        try { field = c.getDeclaredField("r"); }
                        catch (Throwable ignored) { c = c.getSuperclass(); }
                    }
                }
                if (field == null) return null;
                field.setAccessible(true);
                ADAPTER_FIELDS.put(type, field);
            }
            return field.get(grid);
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 调 adapter.lpFile(index)，返回 cell 对象（File / String / CommonFile / e 都可能）。 */
    private static Object cellAt(Object grid, int index) {
        try {
            Object adapter = adapterOf(grid);
            if (adapter == null) return null;
            Class<?> type = adapter.getClass();
            Method method = LP_FILE_METHODS.get(type);
            if (method == null) {
                if (LP_FILE_MISSING.contains(type)) return null;
                try {
                    method = type.getMethod("lpFile", int.class);
                    method.setAccessible(true);
                    LP_FILE_METHODS.put(type, method);
                } catch (Throwable throwable) {
                    // 这个网格的 adapter 没有 lpFile（例如别的封面网格），记一次就别再试
                    LP_FILE_MISSING.add(type);
                    return null;
                }
            }
            return method.invoke(adapter, Integer.valueOf(index));
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** cell 对象 -> 磁盘上的真实路径。bq 注入返回 File；ae 返回 CommonFile；ci 返回 e。 */
    private static String cellPath(Object cell) {
        if (cell == null) return null;
        try {
            if (cell instanceof String) {
                String text = (String) cell;
                return new File(text).isFile() ? text : null;
            }
            if (cell instanceof File) {
                File file = (File) cell;
                return file.isFile() ? file.getAbsolutePath() : null;
            }
        } catch (Throwable ignored) {
        }
        // CommonFile / e：走多候选反射解析，挑磁盘上真实存在的那个
        return resolve(cell, false);
    }

    /** 后台探测单个路径是否动态照片；结果按路径缓存，完成后让网格重画一次。 */
    private static void schedule(final Object grid, final String path) {
        if (path == null || path.length() == 0) return;
        synchronized (PENDING) {
            if (!PENDING.add(path)) return;
        }
        worker().execute(new Runnable() {
            @Override public void run() {
                try {
                    LivePhotoInfo info = inspect(path, false);
                    int state = info != null && info.isPlayable() ? 1 : 0;
                    if (BADGE_STATE.size() > BADGE_MAX) BADGE_STATE.clear();
                    BADGE_STATE.put(path, Integer.valueOf(state));
                } finally {
                    synchronized (PENDING) {
                        PENDING.remove(path);
                    }
                    try {
                        ((View) grid).postInvalidate();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    static ExecutorService worker() {
        ExecutorService service = WORKER;
        if (service == null) {
            synchronized (LivePhotoUi.class) {
                service = WORKER;
                if (service == null) {
                    service = Executors.newSingleThreadExecutor();
                    WORKER = service;
                }
            }
        }
        return service;
    }

    private static void paintBadge(Canvas canvas, RectF rect) {
        float width = rect.width();
        if (width < 36f) return;
        if (BG_PAINT == null) {
            BG_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
            BG_PAINT.setColor(0xC8E53935);
            TEXT_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
            TEXT_PAINT.setColor(0xFFFFFFFF);
            TEXT_PAINT.setTypeface(Typeface.DEFAULT_BOLD);
        }
        float size = Math.max(15f, Math.min(36f, width * 0.105f));
        TEXT_PAINT.setTextSize(size);
        String label = "LIVE";
        float textWidth = TEXT_PAINT.measureText(label);
        float padH = size * 0.34f;
        float padV = size * 0.18f;
        float boxWidth = textWidth + padH * 2f;
        float boxHeight = size + padV * 2f;
        float margin = Math.max(4f, width * 0.045f);
        float left = rect.left + margin;
        float top = rect.top + margin;
        BOX.set(left, top, left + boxWidth, top + boxHeight);
        float radius = boxHeight * 0.5f;
        canvas.drawRoundRect(BOX, radius, radius, BG_PAINT);

        Paint.FontMetrics metrics = TEXT_PAINT.getFontMetrics();
        float baseline = top + (boxHeight - (metrics.descent - metrics.ascent)) / 2f
                - metrics.ascent;
        canvas.drawText(label, left + padH, baseline, TEXT_PAINT);
    }

    /** 标题栏上的 LIVE 小胶囊图标。 */
    static final class LiveBadgeDrawable extends Drawable {

        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int width;
        private final int height;
        private final RectF box = new RectF();

        LiveBadgeDrawable(Context context) {
            float density = context.getResources().getDisplayMetrics().density;
            width = Math.round(30f * density);
            height = Math.round(17f * density);
            bg.setColor(0xFFE53935);
            fg.setColor(0xFFFFFFFF);
            fg.setTypeface(Typeface.DEFAULT_BOLD);
            fg.setTextSize(10f * density);
            fg.setTextAlign(Paint.Align.CENTER);
        }

        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.width() <= 0 || bounds.height() <= 0) return;
            // 标题栏给多大地方不一定，按 30:17 的比例居中缩放，别被拉成方块
            float pillHeight = Math.min(bounds.height() * 0.86f,
                    bounds.width() * height / (float) width);
            float pillWidth = pillHeight * width / (float) height;
            float left = bounds.centerX() - pillWidth / 2f;
            float top = bounds.centerY() - pillHeight / 2f;
            box.set(left, top, left + pillWidth, top + pillHeight);
            float radius = pillHeight / 2f;
            canvas.drawRoundRect(box, radius, radius, bg);
            fg.setTextSize(pillHeight * 0.52f);
            Paint.FontMetrics metrics = fg.getFontMetrics();
            canvas.drawText("LIVE", box.centerX(),
                    box.centerY() - (metrics.ascent + metrics.descent) / 2f, fg);
        }

        @Override public void setAlpha(int alpha) {
            bg.setAlpha(alpha);
            fg.setAlpha(alpha);
        }

        @Override public void setColorFilter(ColorFilter filter) {
            bg.setColorFilter(filter);
            fg.setColorFilter(filter);
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override public int getIntrinsicWidth() {
            return width;
        }

        @Override public int getIntrinsicHeight() {
            return height;
        }
    }

    // ------------------------------------------------------------ 检测

    private static LivePhotoInfo inspect(String path) {
        return inspect(path, true);
    }

    private static LivePhotoInfo inspect(String path, boolean verbose) {
        if (path == null || path.length() == 0) return null;
        File file = new File(path);
        if (!file.isFile() || file.length() < 1024) {
            Log.i(TAG, "skip: not a readable file " + path);
            return null;
        }
        String key = path + "|" + file.length() + "|" + file.lastModified();
        LivePhotoInfo cached = CACHE.get(key);
        if (cached != null) return cached;

        LivePhotoInfo info = LivePhotoDetector.detect(file);
        if (verbose) Log.i(TAG, "detect " + path + " -> " + info);
        if (CACHE.size() > CACHE_MAX) CACHE.clear();
        CACHE.put(key, info);
        return info;
    }
}
