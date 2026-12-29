package io.quickpic.livephoto;

import android.app.Activity;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;

/**
 * 独立播放页（v13 架构）。
 *
 * 回到这个方案的原因：原位浮层必须自己拦截左右滑动才能切换动态照片，
 * 一旦拦截就丢掉了看图页原生的滑动动画；看图页又没有可挂的翻页回调，
 * 无法让浮层跟随原生翻页。这是架构层面的冲突，不是 TextureView 的缺陷。
 *
 * 这里用 VideoView 在独立界面播放，看图页的原生滑动完全不受影响。
 * 播完停在最后一帧，不循环。
 */
public class LivePhotoActivity extends Activity {

    public static final String EXTRA_PATH = "livephoto_path";

    private static final String TAG = "LivePhoto";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private VideoView video;
    private TextView hint;
    private File cacheMp4;

    private float downX;
    private float downY;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        video = new VideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1));

        TextView badge = new TextView(this);
        badge.setText("LIVE");
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(11);
        badge.setBackgroundColor(0xCCE53935);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(-2, -2);
        badgeLp.gravity = Gravity.TOP | Gravity.END;
        badgeLp.topMargin = dp(18);
        badgeLp.rightMargin = dp(12);
        root.addView(badge, badgeLp);

        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextColor(0xFFFFFFFF);
        close.setTextSize(20);
        close.setPadding(dp(14), dp(6), dp(14), dp(6));
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(-2, -2);
        closeLp.gravity = Gravity.TOP | Gravity.START;
        closeLp.topMargin = dp(8);
        closeLp.leftMargin = dp(4);
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                finish();
            }
        });
        root.addView(close, closeLp);

        hint = new TextView(this);
        hint.setTextColor(0xCCFFFFFF);
        hint.setTextSize(12);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(-2, -2);
        hintLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hintLp.bottomMargin = dp(16);
        root.addView(hint, hintLp);

        root.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getX();
                        downY = event.getY();
                        return true;
                    case MotionEvent.ACTION_UP:
                        float dx = event.getX() - downX;
                        float dy = event.getY() - downY;
                        if (Math.abs(dx) > dp(60) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            finish();
                        } else if (Math.abs(dx) < dp(10) && Math.abs(dy) < dp(10)) {
                            toggle();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        setContentView(root);

        String path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PATH);
        final File file = path == null ? null : new File(path);
        if (file == null || !file.isFile()) {
            showHint("找不到图片");
            return;
        }
        prepare(file);
    }

    /** 后台切出内嵌 MP4，再交给 VideoView；跟 v12/v13 完全一致的流程。 */
    private void prepare(final File file) {
        showHint("正在加载…");
        new Thread(new Runnable() {
            @Override public void run() {
                File mp4 = null;
                try {
                    LivePhotoInfo info = LivePhotoDetector.detect(file);
                    if (info != null && info.isPlayable()) {
                        File dir = new File(getCacheDir(), "livephoto");
                        File out = new File(dir, LivePhotoExtractor.cacheKey(file, info) + ".mp4");
                        if (!out.isFile() || out.length() != info.videoLength) {
                            LivePhotoExtractor.extract(file, info, out);
                        }
                        mp4 = out;
                        android.util.Log.i(TAG, "video ready: " + out.getAbsolutePath()
                                + " (" + out.length() + " bytes)");
                    }
                } catch (Throwable throwable) {
                    android.util.Log.w(TAG, "extract failed", throwable);
                }
                final File result = mp4;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (isFinishing()) return;
                        if (result == null) {
                            showHint("无法提取动态照片的视频");
                            return;
                        }
                        cacheMp4 = result;
                        video.setVideoPath(result.getAbsolutePath());
                        video.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                            @Override public void onPrepared(MediaPlayer mp) {
                                mp.setLooping(false);
                                mp.start();
                                showHint("轻触暂停 · 左右滑动退出");
                            }
                        });
                        video.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                            @Override public void onCompletion(MediaPlayer mp) {
                                showHint("播放完毕 · 左右滑动退出");
                            }
                        });
                        video.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                                android.util.Log.w(TAG, "decode failed what=" + what + " extra=" + extra);
                                showHint("这台机器解不了这个视频");
                                return true;
                            }
                        });
                    }
                });
            }
        }, "livephoto-prepare").start();
    }

    private void toggle() {
        if (cacheMp4 == null) return;
        if (video.isPlaying()) {
            video.pause();
            showHint("已暂停");
        } else {
            video.resume();
            showHint("播放中");
        }
    }

    private void showHint(String text) {
        hint.setText(text);
        hint.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideHint);
        handler.postDelayed(hideHint, 2200L);
    }

    private final Runnable hideHint = new Runnable() {
        @Override public void run() {
            hint.setVisibility(View.GONE);
        }
    };

    @Override
    protected void onPause() {
        super.onPause();
        if (video != null && video.isPlaying()) video.pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (video != null) video.stopPlayback();
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
