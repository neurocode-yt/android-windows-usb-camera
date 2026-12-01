package org.usbcamera.renolink;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.Consumer;

final class ChromaPanel extends LinearLayout {
    private static final int INK = 0xff102538;
    private static final int WHITE = 0xfff5f5f2;
    private static final int BLACK = 0xff000000;
    private final Consumer<ChromaSettings> changed;
    private final Runnable choosePhoto;
    private final CheckBox enabled;
    private final LinearLayout options;
    private final Button key;
    private final Button background;
    private final Slider intensity;
    private final Slider cleanup;
    private final Slider feather;
    private int keyColor;
    private int backgroundColor;
    private Bitmap image;
    private boolean loading;

    ChromaPanel(Context context, Consumer<ChromaSettings> changed, Runnable choosePhoto) {
        super(context);
        this.changed = changed;
        this.choosePhoto = choosePhoto;
        setOrientation(VERTICAL);
        int padding = dp(10);
        setPadding(padding, dp(4), padding, dp(8));
        setBackgroundColor(0xffe2eae9);

        enabled = new CheckBox(context);
        enabled.setText("Green screen");
        enabled.setTextColor(INK);
        enabled.setTextSize(16);
        enabled.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addView(enabled);
        options = new LinearLayout(context);
        options.setOrientation(VERTICAL);
        addView(options);

        LinearLayout colors = new LinearLayout(context);
        colors.setGravity(Gravity.CENTER_VERTICAL);
        key = button(this::selectKey);
        background = button(this::selectBackground);
        colors.addView(key, new LayoutParams(0, -2, 1));
        colors.addView(background, new LayoutParams(0, -2, 1));
        options.addView(colors);
        intensity = new Slider("Intensity");
        cleanup = new Slider("Clean up edge");
        feather = new Slider("Feather edge");

        enabled.setOnCheckedChangeListener((button, checked) -> {
            options.setVisibility(checked ? View.VISIBLE : View.GONE);
            apply();
        });
        load(ChromaSettings.DEFAULT);
    }

    void load(ChromaSettings value) {
        loading = true;
        enabled.setChecked(value.enabled());
        options.setVisibility(value.enabled() ? View.VISIBLE : View.GONE);
        keyColor = value.keyColor();
        backgroundColor = value.backgroundColor();
        image = value.backgroundImage();
        intensity.set(value.intensity());
        cleanup.set(value.cleanup());
        feather.set(value.feather());
        refreshLabels();
        loading = false;
    }

    void setPhoto(Bitmap photo) {
        image = photo;
        refreshLabels();
        apply();
    }

    private void apply() {
        if (loading) return;
        changed.accept(new ChromaSettings(enabled.isChecked(), keyColor, intensity.value(), cleanup.value(),
                feather.value(), backgroundColor, image));
    }

    private void refreshLabels() {
        String name = switch (keyColor) {
            case ChromaSettings.GREEN -> "Green";
            case ChromaSettings.BLUE -> "Blue";
            default -> String.format(Locale.ROOT, "#%06X", keyColor & 0xffffff);
        };
        key.setText("Key · " + name);
        String backdrop = image != null ? "Photo" : switch (backgroundColor) {
            case WHITE -> "White";
            case BLACK -> "Black";
            case ChromaSettings.SOLID_GREEN_BACKGROUND -> "Solid green";
            default -> "Charcoal";
        };
        background.setText("Background · " + backdrop);
    }

    private void selectKey() {
        new AlertDialog.Builder(getContext()).setTitle("Key color")
                .setItems(new String[]{"Green", "Blue", "Custom hex color"}, (dialog, which) -> {
                    if (which == 2) customKey();
                    else updateKey(which == 0 ? ChromaSettings.GREEN : ChromaSettings.BLUE);
                }).show();
    }

    private void customKey() {
        EditText field = new EditText(getContext());
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        field.setText(String.format(Locale.ROOT, "#%06X", keyColor & 0xffffff));
        field.selectAll();
        LinearLayout padded = new LinearLayout(getContext());
        padded.setPadding(dp(20), 0, dp(20), 0);
        padded.addView(field, new LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(getContext()).setTitle("Custom key color")
                .setView(padded).setPositiveButton("Use color", null).setNegativeButton("Cancel", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String hex = field.getText().toString().trim();
            if (!hex.matches("#?[0-9a-fA-F]{6}")) {
                field.setError("Enter six hex digits, like #00FF00");
                return;
            }
            updateKey(Color.parseColor(hex.startsWith("#") ? hex : "#" + hex));
            dialog.dismiss();
        }));
        dialog.show();
    }

    private void updateKey(int value) {
        keyColor = value;
        refreshLabels();
        apply();
    }

    private void selectBackground() {
        new AlertDialog.Builder(getContext()).setTitle("Replacement background")
                .setItems(new String[]{"Charcoal", "Black", "White", "Solid green", "Choose photo"}, (dialog, which) -> {
                    if (which == 4) {
                        choosePhoto.run();
                        return;
                    }
                    backgroundColor = switch (which) {
                        case 1 -> BLACK;
                        case 2 -> WHITE;
                        case 3 -> ChromaSettings.SOLID_GREEN_BACKGROUND;
                        default -> ChromaSettings.DEFAULT_BACKGROUND;
                    };
                    image = null;
                    refreshLabels();
                    apply();
                }).show();
    }

    private Button button(Runnable action) {
        Button view = new Button(getContext());
        view.setAllCaps(false);
        view.setTextColor(INK);
        view.setOnClickListener(button -> action.run());
        return view;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private final class Slider {
        private final String title;
        private final TextView label;
        private final SeekBar bar;

        Slider(String title) {
            this.title = title;
            label = new TextView(getContext());
            label.setTextColor(INK);
            label.setTextSize(13);
            options.addView(label);
            bar = new SeekBar(getContext());
            bar.setMax(100);
            bar.setContentDescription(title);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar view, int value, boolean fromUser) {
                    label.setText(title + " · " + value);
                    if (fromUser) apply();
                }
                @Override public void onStartTrackingTouch(SeekBar view) { }
                @Override public void onStopTrackingTouch(SeekBar view) { }
            });
            options.addView(bar, new LayoutParams(-1, dp(36)));
        }

        int value() { return bar.getProgress(); }

        void set(int value) {
            bar.setProgress(value);
            label.setText(title + " · " + value);
        }
    }
}
