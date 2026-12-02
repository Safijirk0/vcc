package ru.vcc.remote;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Просмотр снимка экрана ПК. */
public final class ScreenshotActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private Handler ui;
    private Prefs prefs;
    private ImageView image;
    private ProgressBar progress;
    private TextView error;
    private TextView meta;
    private Button refresh;
    private boolean destroyed;
    private boolean loading;
    private Bitmap bitmap;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_screenshot);

        prefs = new Prefs(this);
        ui = new Handler(Looper.getMainLooper());
        image = (ImageView) findViewById(R.id.screenshotImage);
        progress = (ProgressBar) findViewById(R.id.screenshotProgress);
        error = (TextView) findViewById(R.id.screenshotError);
        meta = (TextView) findViewById(R.id.screenshotMeta);
        refresh = (Button) findViewById(R.id.btnRefresh);

        findViewById(R.id.btnClose).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                load();
            }
        });

        if (!prefs.isConfigured()) {
            showError(getString(R.string.status_not_configured));
            refresh.setEnabled(false);
            return;
        }
        load();
    }

    private void load() {
        if (loading) return;
        loading = true;
        progress.setVisibility(View.VISIBLE);
        error.setVisibility(View.GONE);
        image.setVisibility(View.GONE);
        meta.setText(R.string.screenshot_loading);
        refresh.setEnabled(false);

        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final byte[] bytes = Api.screenshot(prefs);
                    final Bitmap decoded = decode(bytes);
                    if (decoded == null) {
                        throw new IllegalStateException("decode");
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) {
                                decoded.recycle();
                                return;
                            }
                            if (bitmap != null && bitmap != decoded) {
                                bitmap.recycle();
                            }
                            bitmap = decoded;
                            image.setImageBitmap(decoded);
                            image.setVisibility(View.VISIBLE);
                            progress.setVisibility(View.GONE);
                            error.setVisibility(View.GONE);
                            loading = false;
                            refresh.setEnabled(true);
                            String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                                    .format(new Date());
                            meta.setText(getString(R.string.screenshot_updated, time));
                        }
                    });
                } catch (final Api.ApiError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            loading = false;
                            refresh.setEnabled(true);
                            String reason;
                            if (e.code == 403) {
                                reason = getString(R.string.screenshot_disabled);
                            } else if (e.code == 404) {
                                reason = getString(R.string.screenshot_unsupported);
                            } else {
                                reason = Api.message(ScreenshotActivity.this, e);
                            }
                            showError(getString(R.string.screenshot_error, reason));
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            loading = false;
                            refresh.setEnabled(true);
                            showError(getString(R.string.screenshot_error,
                                    getString(R.string.screenshot_decode_error)));
                        }
                    });
                }
            }
        });
    }

    private void showError(String message) {
        progress.setVisibility(View.GONE);
        image.setVisibility(View.GONE);
        error.setText(message);
        error.setVisibility(View.VISIBLE);
        meta.setText(R.string.screenshot_title);
        refresh.setEnabled(true);
    }

    private Bitmap decode(byte[] bytes) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int maxWidth = getResources().getDisplayMetrics().widthPixels;
        int maxHeight = getResources().getDisplayMetrics().heightPixels;
        int sample = 1;
        while (bounds.outWidth / sample > maxWidth * 2
                || bounds.outHeight / sample > maxHeight * 2) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        if (bitmap != null) {
            bitmap.recycle();
            bitmap = null;
        }
        super.onDestroy();
    }
}
