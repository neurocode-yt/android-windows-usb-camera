package org.usbcamera.renolink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.MediaStore;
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
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

public final class CameraActivity extends Activity {
    private static final int PICK_BACKGROUND = 32;
    private static final int PICK_MOTION = 33;
    private CameraStreamService service;
    private boolean bound;
    private boolean started;
    private Surface surface;
    private SurfaceView preview;
    private CheckBox showPreview;
    private TextView status;
    private CropOverlay crop;
    private Framing framing = Framing.DEFAULT;
    private float aspect = 16f / 9;
    private int surfaceWidth;
    private int surfaceHeight;
    private boolean live;
    private Button edit;
    private Button left;
    private Button right;
    private Button auto;
    private TextView angle;
    private Button reset;
    private LinearLayout effects;
    private CheckBox mirror;
    private TextView vividLabel;
    private SeekBar vivid;
    private boolean draggingVivid;
    private Button look;
    private SeekBar exposure;
    private TextView exposureLabel;
    private boolean draggingExposure;
    private Button sleep;
    private Button stop;
    private ChromaPanel chromaPanel;
    private ChromaSettings shownChroma;
    private Bitmap pendingBackground;
    private Uri pendingMotion;

    private final ServiceConnection binding = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((CameraStreamService.LocalBinder) binder).service();
            if (pendingBackground != null) {
                service.setBackgroundPhoto(pendingBackground);
                pendingBackground = null;
            }
            if (pendingMotion != null) {
                service.setBackgroundMotion(pendingMotion);
                pendingMotion = null;
            }
            service.setListener(CameraActivity.this::updateState);
            connectPreview();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            updateState("Camera disconnected", false, Framing.DEFAULT);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(createControls());
        if (state != null) {
            showPreview.setChecked(state.getBoolean("preview", true));
            updatePreview();
        }
        updateState("Waiting for Windows…", false, Framing.DEFAULT);
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        Intent target = new Intent(this, CameraStreamService.class);
        String channel = getIntent().getStringExtra("channel");
        if (!started && channel != null) {
            started = true;
            startForegroundService(target.putExtra("channel", channel)
                    .putExtra("profile", getIntent().getStringExtra("profile"))
                    .putExtra("shape", getIntent().getStringExtra("shape"))
                    .putExtra("lens", getIntent().getStringExtra("lens"))
                    .putExtra("mirror", getIntent().getBooleanExtra("mirror", false))
                    .putExtra("vivid", getIntent().getIntExtra("vivid", 0))
                    .putExtra("look", getIntent().getIntExtra("look", 0))
                    .putExtra("exposure", getIntent().getIntExtra("exposure", 50))
                    .putExtra("phone_preview", getIntent().getBooleanExtra("phone_preview", true))
                    .putExtra("chroma", getIntent().getStringExtra("chroma"))
                    .putExtra("framing", getIntent().getIntExtra("framing", Framing.DEFAULT.pack())));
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

        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        layout.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackgroundColor(0xff102538);
        LinearLayout.LayoutParams space = landscape ? new LinearLayout.LayoutParams(0, -1, 1.45f)
                : new LinearLayout.LayoutParams(-1, 0, 1);
        space.setMargins(0, dp(7), landscape ? dp(10) : 0, dp(5));
        body.addView(viewport, space);
        preview = new SurfaceView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                int height = MeasureSpec.getSize(heightSpec);
                width = Math.min(width, Math.round(height * aspect));
                setMeasuredDimension(width, Math.round(width / aspect));
            }
        };
        viewport.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        crop = new CropOverlay(this, this::setFraming);
        viewport.addView(crop, new FrameLayout.LayoutParams(-1, -1));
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

        ScrollView scroll = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int heightLimit = getResources().getDisplayMetrics().heightPixels / 2;
                super.onMeasure(widthSpec, landscape ? heightSpec
                        : MeasureSpec.makeMeasureSpec(Math.min(heightLimit, MeasureSpec.getSize(heightSpec)), MeasureSpec.AT_MOST));
            }
        };
        body.addView(scroll, landscape ? new LinearLayout.LayoutParams(0, -1, 1)
                : new LinearLayout.LayoutParams(-1, -2));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(controls);
        chromaPanel = new ChromaPanel(this, (command, value) -> {
            if (service != null) service.setChromaValue(command, value);
        }, this::pickBackground, this::pickMotion);
        chromaPanel.setVisibility(View.GONE);

        showPreview = new CheckBox(this);
        showPreview.setText("Show phone preview");
        showPreview.setTextColor(0xff102538);
        showPreview.setChecked(true);
        showPreview.setOnClickListener(button -> {
            if (service != null) service.setPhonePreview(showPreview.isChecked());
            updatePreview();
            refreshFraming();
        });
        controls.addView(showPreview);

        LinearLayout turns = new LinearLayout(this);
        turns.setGravity(Gravity.CENTER_VERTICAL);
        left = button("Rotate left", () -> rotate(-1));
        right = button("Rotate right", () -> rotate(1));
        auto = button("Auto upright", () -> setFraming(framing.auto(true)));
        angle = label("0°", 14);
        angle.setGravity(Gravity.CENTER);
        turns.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        turns.addView(angle, new LinearLayout.LayoutParams(dp(48), -2));
        turns.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        turns.addView(auto, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(turns);
        LinearLayout cropActions = new LinearLayout(this);
        edit = button("Edit square crop", () -> setFraming(framing.edit(!framing.editing())
                .crop(framing.editing() || framing.cropped())));
        reset = button("Reset square", () -> setFraming(framing.editing()
                ? new Framing(framing.quarterTurns(), true, .5f, .5f, 1, framing.cropped(), framing.automatic())
                : framing.crop(false)));
        cropActions.addView(edit, new LinearLayout.LayoutParams(0, -2, 1));
        cropActions.addView(reset, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(cropActions);

        effects = new LinearLayout(this);
        effects.setOrientation(LinearLayout.VERTICAL);
        mirror = new CheckBox(this);
        mirror.setText("Mirror video");
        mirror.setTextColor(0xff102538);
        mirror.setOnClickListener(view -> {
            if (service != null) service.setMirror(mirror.isChecked());
        });
        effects.addView(mirror);
        look = button("Look · Original", () -> {
            if (service == null) return;
            new AlertDialog.Builder(this).setTitle("Camera look")
                    .setSingleChoiceItems(VideoEffects.LOOKS, service.effects().look(), (dialog, which) -> {
                        if (service != null) service.setLook(which);
                        dialog.dismiss();
                    }).show();
        });
        effects.addView(look);
        vividLabel = label("Filter strength · 0%", 14);
        effects.addView(vividLabel);
        vivid = new SeekBar(this);
        vivid.setMax(100);
        vivid.setContentDescription("Filter strength");
        vivid.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                vividLabel.setText("Filter strength · " + value + "%");
                if (fromUser && service != null) service.setVivid(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingVivid = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) { draggingVivid = false; }
        });
        effects.addView(vivid, new LinearLayout.LayoutParams(-1, dp(36)));
        exposureLabel = label("Exposure · 0", 14);
        effects.addView(exposureLabel);
        exposure = new SeekBar(this);
        exposure.setMax(100);
        exposure.setProgress(50);
        exposure.setContentDescription("Exposure");
        exposure.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                exposureLabel.setText("Exposure · " + (value > 50 ? "+" : "") + (2 * (value - 50)));
                if (fromUser && service != null) service.setExposure(value);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingExposure = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) { draggingExposure = false; }
        });
        effects.addView(exposure, new LinearLayout.LayoutParams(-1, dp(36)));
        controls.addView(effects);
        controls.addView(chromaPanel);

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
        controls.addView(actions);
        return layout;
    }

    @SuppressWarnings("deprecation")
    private void pickBackground() {
        Intent picker = new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*");
        try {
            startActivityForResult(picker, PICK_BACKGROUND);
        } catch (ActivityNotFoundException unavailable) {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE), PICK_BACKGROUND);
        }
    }

    @SuppressWarnings("deprecation")
    private void pickMotion() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/mp4", "image/gif"});
        startActivityForResult(picker, PICK_MOTION);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (requestCode == PICK_MOTION) {
            if (service == null) pendingMotion = data.getData();
            else service.setBackgroundMotion(data.getData());
            return;
        }
        if (requestCode != PICK_BACKGROUND) return;
        ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), data.getData());
        new Thread(() -> {
            try {
                Bitmap photo = BackgroundPhoto.decode(source);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (service == null) pendingBackground = photo;
                    else service.setBackgroundPhoto(photo);
                });
            } catch (Exception error) {
                runOnUiThread(() -> Toast.makeText(this, "Could not open that photo", Toast.LENGTH_SHORT).show());
            }
        }, "reno-background").start();
    }

    private void connectPreview() {
        if (service != null) service.setPreviewSurface(showPreview.isChecked() ? surface : null);
    }

    private void updatePreview() {
        preview.setVisibility(showPreview.isChecked() ? View.VISIBLE : View.INVISIBLE);
        connectPreview();
    }

    private void updateState(String text, boolean live, Framing value) {
        this.live = live;
        status.setText(text);
        chromaPanel.setVisibility(live && service != null && service.isChromaMode() ? View.VISIBLE : View.GONE);
        if (service != null) {
            if (shownChroma != service.chromaSettings()) {
                shownChroma = service.chromaSettings();
                chromaPanel.load(shownChroma);
            }
            if (showPreview.isChecked() != service.phonePreview()) {
                showPreview.setChecked(service.phonePreview());
                updatePreview();
            }
        }
        sleep.setEnabled(live);
        stop.setEnabled(live);
        if (service != null && service.videoWidth() > 0 && (surfaceWidth != service.videoWidth()
                || surfaceHeight != service.videoHeight())) {
            surfaceWidth = service.videoWidth();
            surfaceHeight = service.videoHeight();
            aspect = surfaceWidth / (float) surfaceHeight;
            preview.getHolder().setFixedSize(surfaceWidth, surfaceHeight);
            preview.requestLayout();
        }
        framing = value;
        refreshFraming();
    }

    private void refreshFraming() {
        boolean square = live && service != null && service.isSquare();
        boolean rotation = live && service != null && service.canFrame();
        effects.setVisibility(rotation ? View.VISIBLE : View.GONE);
        if (rotation) {
            VideoEffects settings = service.effects();
            mirror.setChecked(settings.mirrored());
            look.setText("Look · " + VideoEffects.LOOKS[settings.look()]);
            if (!draggingVivid) vivid.setProgress(settings.vivid());
            vivid.setEnabled(settings.look() != 0);
            if (!draggingExposure) exposure.setProgress(settings.exposure());
        }
        crop.show(framing, rotation && framing.editing() && showPreview.isChecked(), aspect);
        edit.setVisibility(rotation ? View.VISIBLE : View.GONE);
        edit.setEnabled(showPreview.isChecked() || framing.editing());
        edit.setText(framing.editing() ? "Apply crop" : "Edit square crop");
        reset.setVisibility(rotation && (framing.editing() || (framing.cropped() && !square)) ? View.VISIBLE : View.GONE);
        reset.setText(framing.editing() ? "Reset square" : "Clear crop");
        left.setEnabled(rotation);
        right.setEnabled(rotation);
        auto.setEnabled(rotation && !framing.automatic());
        angle.setText(framing.quarterTurns() * 90 + "°");
    }

    private void rotate(int direction) {
        if (service != null) setFraming(framing.rotate(direction, service.effects().mirrored()).auto(false));
    }

    private void setFraming(Framing value) {
        if (!live || service == null) return;
        framing = value;
        refreshFraming();
        service.setFraming(value);
    }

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
