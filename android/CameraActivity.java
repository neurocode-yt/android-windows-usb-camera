package org.usbcamera.renolink;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

public final class CameraActivity extends Activity {
    private CameraStreamService service;
    private boolean bound;
    private boolean started;
    private boolean draggingCrop;
    private Surface surface;
    private SurfaceView preview;
    private CheckBox showPreview;
    private TextView status;
    private TextView cropLabel;
    private SeekBar crop;
    private Button reset;
    private Button sleep;
    private Button stop;

    private final ServiceConnection binding = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((CameraStreamService.LocalBinder) binder).service();
            service.setListener(CameraActivity.this::updateState);
            connectPreview();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            updateState("Camera disconnected", false, 100);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(createControls());
        if (state != null) showPreview.setChecked(state.getBoolean("preview", true));
        updateState("Waiting for Windows…", false, 100);
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        Intent target = new Intent(this, CameraStreamService.class);
        String channel = getIntent().getStringExtra("channel");
        if (!started && channel != null) {
            started = true;
            startForegroundService(target.putExtra("channel", channel));
        }
        if (!bound) bound = bindService(target, binding, 0);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("preview", showPreview.isChecked());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onStop() {
        if (service != null) {
            service.setListener(null);
            service.setPreviewSurface(null);
            service = null;
        }
        if (bound) {
            unbindService(binding);
            bound = false;
        }
        super.onStop();
    }

    private View createControls() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xffeef1f5);
        int padding = dp(14);
        layout.setPadding(padding, padding, padding, padding);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(padding + safe.left, padding + safe.top, padding + safe.right, padding + safe.bottom);
            return insets;
        });
        status = label("Waiting for Windows…", 16);
        layout.addView(status);

        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackgroundColor(0xff102538);
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, 0, 1);
        space.setMargins(0, dp(7), 0, dp(5));
        layout.addView(viewport, space);
        preview = new SurfaceView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                int height = MeasureSpec.getSize(heightSpec);
                width = Math.min(width, height * 16 / 9);
                setMeasuredDimension(width, width * 9 / 16);
            }
        };
        viewport.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                surface = holder.getSurface();
                connectPreview();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                surface = null;
                connectPreview();
            }
        });

        showPreview = new CheckBox(this);
        showPreview.setText("Show phone preview");
        showPreview.setTextColor(0xff102538);
        showPreview.setChecked(true);
        showPreview.setOnCheckedChangeListener((button, checked) -> {
            preview.setVisibility(checked ? View.VISIBLE : View.INVISIBLE);
            connectPreview();
        });
        layout.addView(showPreview);

        LinearLayout cropRow = new LinearLayout(this);
        cropRow.setGravity(Gravity.CENTER_VERTICAL);
        cropLabel = label("Center crop · 100%", 14);
        cropRow.addView(cropLabel, new LinearLayout.LayoutParams(0, -2, 1));
        reset = button("Reset crop", () -> {
            if (service != null) service.setCrop(100);
        });
        cropRow.addView(reset);
        layout.addView(cropRow);
        crop = new SeekBar(this);
        crop.setContentDescription("Center crop retained area");
        crop.setMin(40);
        crop.setMax(100);
        crop.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingCrop = true; }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser) {
                    showCrop(value);
                    if (!draggingCrop && service != null) service.setCrop(value);
                }
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                draggingCrop = false;
                if (service != null) service.setCrop(bar.getProgress());
            }
        });
        layout.addView(crop);

        LinearLayout actions = new LinearLayout(this);
        sleep = button("Phone screen off", () -> {
            if (service != null) service.sleepPhone();
        });
        stop = button("Stop camera", () -> {
            if (service != null) service.requestStop();
            finish();
        });
        actions.addView(sleep, new LinearLayout.LayoutParams(0, -2, 1));
        actions.addView(stop, new LinearLayout.LayoutParams(0, -2, 1));
        layout.addView(actions);
        return layout;
    }

    private void connectPreview() {
        if (service != null) service.setPreviewSurface(showPreview.isChecked() ? surface : null);
    }

    private void updateState(String text, boolean live, int value) {
        status.setText(text);
        sleep.setEnabled(live);
        stop.setEnabled(live);
        crop.setEnabled(live);
        reset.setEnabled(live);
        if (!draggingCrop) {
            crop.setProgress(value);
            showCrop(value);
        }
    }

    private void showCrop(int value) { cropLabel.setText("Center crop · " + value + "%"); }

    private TextView label(String text, float size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(Color.rgb(16, 37, 56));
        return view;
    }

    private Button button(String text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
