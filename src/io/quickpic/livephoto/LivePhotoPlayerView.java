package io.quickpic.livephoto;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 动态照片播放层：盖在看图页上的全屏浮层。
 *
 * 为什么用 TextureView 而不是 VideoView/SurfaceView：
 * SurfaceView 的画面是贴在窗口「后面」的独立图层，只要窗口里还有别的 View
 * 画在同一块区域（看图页的图片就在），就会把画面整个盖住。放到别人的
 * Activity 里必然黑屏。TextureView 是普通 View，参与正常绘制顺序，才能
 * 原地盖在照片上播。
 *
 * 交互：左右滑切换同目录下的其它动态照片，单击暂停/继续，右上角关闭。
 */
public final class LivePhotoPlayerView extends FrameLayout
        implements TextureView.SurfaceTextureListener {

    public interface Listener {
        void onClosed();
    }

    private static final String TAG = "LivePhoto";

    private static final int COVER_MAX = 2048;
    private static final long RENDER_TIMEOUT = 2500L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final TextureView texture;
    private final ImageView cover;
    private final TextView hint;
    private final TextView sound;
    private final TextView close;

    private final Runnable hideHint = new Runnable() {
        @Override public void run() {
            if (hint != null) hint.setVisibility(GONE);
        }
    };

    private MediaPlayer player;
    private Surface surface;
    private Listener listener;
    private File source;
    private File videoFile;
    private String playToken;
    private boolean muted = true;
    private boolean prepared;
    private boolean destroyed;
    private boolean switching;
    private List<String> siblings;

    private float downX;
    private float downY;

    public LivePhotoPlayerView(Context context) {
        super(context);
        setBackgroundColor(0xFF000000);
        setClickable(true);

        texture = new TextureView(context);
        addView(texture, new LayoutParams(-1, -1));
        texture.setSurfaceTextureListener(this);

        cover = new ImageView(context);
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        cover.setBackgroundColor(0xFF000000);
        addView(cover, new LayoutParams(-1, -1));

        TextView badge = new TextView(context);
        badge.setText("LIVE");
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(11);
        badge.setBackgroundColor(0xCCE53935);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        LayoutParams badgeLp = new LayoutParams(-2, -2);
        badgeLp.gravity = Gravity.TOP | Gravity.START;
        badgeLp.topMargin = dp(18);
        badgeLp.leftMargin = dp(12);
        addView(badge, badgeLp);

        close = new TextView(context);
        close.setText("✕");
        close.setTextColor(0xFFFFFFFF);
        close.setTextSize(20);
        close.setPadding(dp(14), dp(6), dp(14), dp(6));
        LayoutParams closeLp = new LayoutParams(-2, -2);
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.topMargin = dp(8);
        closeLp.rightMargin = dp(4);
        close.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                close();
            }
        });
        addView(close, closeLp);

        sound = new TextView(context);
        sound.setText("静音");
        sound.setTextColor(0xCCFFFFFF);
        sound.setTextSize(12);
        sound.setPadding(dp(12), dp(8), dp(12), dp(8));
        LayoutParams soundLp = new LayoutParams(-2, -2);
        soundLp.gravity = Gravity.BOTTOM | Gravity.START;
        soundLp.bottomMargin = dp(14);
        soundLp.leftMargin = dp(8);
        sound.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                muted = !muted;
                if (player != null) player.setVolume(muted ? 0 : 1, muted ? 0 : 1);
                sound.setText(muted ? "静音" : "有声");
            }
        });
        addView(sound, soundLp);

        hint = new TextView(context);
        hint.setTextColor(0xCCFFFFFF);
        hint.setTextSize(12);
        LayoutParams hintLp = new LayoutParams(-2, -2);
        hintLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hintLp.bottomMargin = dp(16);
        addView(hint, hintLp);
    }

    public void setListener(Listener value) {
        listener = value;
    }

    // ------------------------------------------------------------ 播放

    public void play(File file) {
        if (file == null || destroyed) return;
        source = file;
        siblings = null;
        prepared = false;
        release(false);
        // TextureView 的 surface 在切换时必须复用，不能 release；
        // 若还没有（首次），从当前 texture 建一个。
        if (surface == null) {
            try {
                SurfaceTexture st = texture.getSurfaceTexture();
                if (st != null) surface = new Surface(st);
            } catch (Throwable ignored) {
            }
        }
        videoFile = null;
        showHint("正在加载…");
        // 切换时保留上一张封面，避免先闪成黑屏；新封面异步替换，视频出来再淡出
        if (cover.getAnimation() != null) cover.clearAnimation();
        cover.setAlpha(1f);
        cover.setVisibility(VISIBLE);
        loadCover(file);

        final String target = file.getAbsolutePath();
        playToken = target;
        final File cacheDir = new File(getContext().getCacheDir(), "livephoto");
        worker().execute(new Runnable() {
            @Override public void run() {
                File mp4 = null;
                try {
                    LivePhotoInfo info = LivePhotoDetector.detect(new File(target));
                    if (info != null && info.isPlayable()) {
                        File out = new File(cacheDir,
                                LivePhotoExtractor.cacheKey(new File(target), info) + ".mp4");
                        // 命中缓存就别重复切；大小不符说明切坏了，重切
                        if (!out.isFile() || out.length() != info.videoLength) {
                            LivePhotoExtractor.extract(new File(target), info, out);
                        }
                        mp4 = out;
                    }
                } catch (Throwable throwable) {
                    Log.w(TAG, "extract failed " + target, throwable);
                }
                final File result = mp4;
                handler.post(new Runnable() {
                    @Override public void run() {
                        // 快速切换时丢弃过期任务的结果
                        if (destroyed || !target.equals(playToken)) return;
                        if (result == null) {
                            showHint("无法提取动态照片的视频");
                            return;
                        }
                        videoFile = result;
                        Log.i(TAG, "video ready: " + result.getAbsolutePath()
                                + " (" + result.length() + " bytes)");
                        maybeSetupPlayer();
                    }
                });
            }
        });
    }

    private void loadCover(final File file) {
        final String path = file.getAbsolutePath();
        worker().execute(new Runnable() {
            @Override public void run() {
                final Bitmap bitmap = decodeCover(new File(path));
                if (bitmap == null) return;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (destroyed || source == null
                                || !path.equals(source.getAbsolutePath())) {
                            bitmap.recycle();
                            return;
                        }
                        cover.setImageBitmap(bitmap);
                    }
                });
            }
        });
    }

    /** surface 与提取结果都就绪时才接上 MediaPlayer。 */
    private void maybeSetupPlayer() {
        if (destroyed || player != null || surface == null || videoFile == null) return;
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(videoFile.getAbsolutePath());
            mp.setSurface(surface);
            mp.setLooping(false);
            mp.setVolume(muted ? 0 : 1, muted ? 0 : 1);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mp) {
                    prepared = true;
                    applyTransform(mp.getVideoWidth(), mp.getVideoHeight());
                    mp.start();
                    showHint("轻触暂停 · 左右滑动切换");
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            fadeOutCover();
                        }
                    }, RENDER_TIMEOUT);
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) {
                    showHint("播放完毕 · 左右滑动看下一张");
                }
            });
            mp.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override public boolean onInfo(MediaPlayer mp, int what, int extra) {
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        fadeOutCover();
                    }
                    return false;
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    Log.w(TAG, "decode failed what=" + what + " extra=" + extra);
                    showHint("这台机器解不了这个视频（what=" + what + "）");
                    cover.setVisibility(VISIBLE);
                    return true;
                }
            });
            mp.prepareAsync();
            player = mp;
        } catch (Throwable throwable) {
            Log.w(TAG, "setup player failed", throwable);
            showHint("播放失败：" + throwable.getMessage());
        }
    }

    /** TextureView 不会自动按视频比例缩放，这里做 FIT_CENTER。 */
    private void applyTransform(int videoWidth, int videoHeight) {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (videoWidth <= 0 || videoHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return;
        float scale = Math.min(viewWidth / (float) videoWidth, viewHeight / (float) videoHeight);
        float dx = (viewWidth - videoWidth * scale) / 2f;
        float dy = (viewHeight - videoHeight * scale) / 2f;
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        matrix.postTranslate(dx, dy);
        texture.setTransform(matrix);
    }

    private void togglePlay() {
        if (player == null || !prepared) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                showHint("已暂停");
            } else {
                player.start();
                showHint("播放中");
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 左右滑动

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                return true;
            case MotionEvent.ACTION_UP:
                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (Math.abs(dx) > dp(56) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    step(dx < 0 ? 1 : -1);
                } else if (Math.abs(dx) < dp(10) && Math.abs(dy) < dp(10)) {
                    togglePlay();
                }
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /** 在同一目录的图片里，往 dir 方向找下一张动态照片。 */
    private void step(final int dir) {
        if (switching) return;
        switching = true;
        showHint("查找动态照片…");
        final List<String> list = siblings();
        final String current = source == null ? "" : source.getAbsolutePath();
        worker().execute(new Runnable() {
            @Override public void run() {
                int start = list.indexOf(current);
                if (start < 0) start = 0;
                int i = start + dir;
                while (i >= 0 && i < list.size()) {
                    final String candidate = list.get(i);
                    LivePhotoInfo info = null;
                    try {
                        info = LivePhotoDetector.detect(new File(candidate));
                    } catch (Throwable ignored) {
                    }
                    if (info != null && info.isPlayable()) {
                        final String target = candidate;
                        handler.post(new Runnable() {
                            @Override public void run() {
                                switching = false;
                                if (!destroyed) play(new File(target));
                            }
                        });
                        return;
                    }
                    i += dir;
                }
                handler.post(new Runnable() {
                    @Override public void run() {
                        switching = false;
                        showHint(dir > 0 ? "后面没有动态照片了" : "前面没有动态照片了");
                    }
                });
            }
        });
    }

    private List<String> siblings() {
        if (siblings != null) return siblings;
        List<String> result = new ArrayList<String>();
        File dir = source == null ? null : source.getParentFile();
        File[] files = dir == null ? null : dir.listFiles();
        if (files != null) {
            List<File> images = new ArrayList<File>();
            for (File file : files) {
                if (file.isFile() && isImage(file.getName())) images.add(file);
            }
            Collections.sort(images, new Comparator<File>() {
                @Override public int compare(File left, File right) {
                    long a = left.lastModified();
                    long b = right.lastModified();
                    if (a == b) return left.getName().compareTo(right.getName());
                    return a < b ? -1 : 1;
                }
            });
            for (File file : images) result.add(file.getAbsolutePath());
        }
        siblings = result;
        return result;
    }

    private static boolean isImage(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".heic") || lower.endsWith(".heif") || lower.endsWith(".webp")
                || lower.endsWith(".dng") || lower.endsWith(".bmp") || lower.endsWith(".gif");
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if (player != null || surface != null) return;
        try {
            surface = new Surface(texture);
        } catch (Throwable throwable) {
            return;
        }
        maybeSetupPlayer();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        if (player != null && prepared) {
            applyTransform(player.getVideoWidth(), player.getVideoHeight());
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        release(true);
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }

    @Override
    protected void onDetachedFromWindow() {
        release(true);
        super.onDetachedFromWindow();
    }

    public void close() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        release(true);
        if (getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) getParent()).removeView(this);
        }
        if (listener != null) listener.onClosed();
    }

    private void release() {
        release(false);
    }

    /** @param releaseSurface 仅在真正销毁 View 时释放 surface；切换视频只换 MediaPlayer。 */
    private void release(boolean releaseSurface) {
        MediaPlayer mp = player;
        player = null;
        prepared = false;
        if (mp != null) {
            try {
                mp.stop();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
        if (releaseSurface && surface != null) {
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
            surface = null;
        }
    }

    /** 封面平滑淡出，避免切换时黑屏闪烁。 */
    private void fadeOutCover() {
        if (destroyed) return;
        try {
            cover.animate().alpha(0f).setDuration(200)
                    .withEndAction(new Runnable() {
                        @Override public void run() {
                            if (!destroyed) {
                                cover.setVisibility(GONE);
                                cover.setAlpha(1f);
                            }
                        }
                    }).start();
        } catch (Throwable throwable) {
            cover.setVisibility(GONE);
        }
    }

    private void showHint(String text) {
        hint.setText(text);
        hint.setVisibility(VISIBLE);
        handler.removeCallbacks(hideHint);
        handler.postDelayed(hideHint, 1800L);
    }

    private static java.util.concurrent.ExecutorService worker() {
        return LivePhotoUi.worker();
    }

    private Bitmap decodeCover(File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int sample = 1;
        int max = Math.max(bounds.outWidth, bounds.outHeight);
        while (max / sample > COVER_MAX) sample *= 2;

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (bitmap == null) return null;

        int degrees = exifDegrees(file);
        if (degrees == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        try {
            Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                    bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (rotated != bitmap) bitmap.recycle();
            return rotated;
        } catch (Throwable throwable) {
            return bitmap;
        }
    }

    @SuppressWarnings("deprecation")
    private int exifDegrees(File file) {
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            switch (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                case 6: return 90;
                case 3: return 180;
                case 8: return 270;
                default: return 0;
            }
        } catch (Throwable throwable) {
            return 0;
        }
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
