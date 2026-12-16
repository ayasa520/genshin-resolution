package io.rikka.genshinresolution;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.widget.TextViewCompat;
import androidx.lifecycle.ViewModelProvider;
import androidx.transition.TransitionManager;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends AppCompatActivity {
    private static final int REQUEST_SHIZUKU = 81;
    private static final String SUPPORTED_VERSION = "7.3.0";
    private static final String ROOT_STARTED = "GENSHIN_ROOT_OK";

    private final List<String> games = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private final List<String> versions = new ArrayList<>();
    private String pkg = "";

    private View rootView;
    private MaterialToolbar toolbar;
    private LinearProgressIndicator progress;
    private Chip chipGame, chipAuth;
    private TextView textOutputLabel, textOutputValue, textGrade, textBannerVersion;
    private View bannerVersion, bannerRepair;
    private MaterialButton btnRead, btnRepair, btnOutputDiagnostics;
    private MaterialSwitch switchFps120;
    private Boolean fps120;

    private ViewGroup cardScene, cardBackbuffer;
    private TextView textSceneStatus, textSceneDetails, noticeSceneReadonly;
    private View btnSceneDetailsToggle;
    private ImageView iconSceneChevron;

    private TextView textBackbufferStatus, noticeBackbufferRoot, textBackbufferValues;
    private View btnBackbufferDetailsToggle, backbufferDetailsBody;
    private ImageView iconBackbufferChevron;

    private SizeInput sceneInput, outputInput;
    private Snackbar activeSnackbar;
    private OutputDiagnosticsSession diagnostics;

    private boolean busy, sceneReady, outputReady, sceneDefault, outputDefault;
    private boolean sceneReadOnly, shellReadOnly, outputIncremental;
    private boolean sceneDetailsExpanded, backbufferDetailsExpanded;
    private boolean useShizuku, permissionPending;
    private String permissionAction = "status";

    private final Shizuku.OnRequestPermissionResultListener permissionResult = (code, result) -> {
        if (code != REQUEST_SHIZUKU || !permissionPending) return;
        permissionPending = false;
        updateControls();
        if (result == PackageManager.PERMISSION_GRANTED && useShizuku) run(permissionAction);
        else showSnackbar(getString(R.string.err_shizuku_denied), Snackbar.LENGTH_LONG);
    };

    private final Shizuku.OnBinderDeadListener binderDead = () -> {
        if (!useShizuku) return;
        permissionPending = false;
        sceneReady = outputReady = false;
        updateControls();
        showSnackbar(getString(R.string.err_shizuku_disconnected), Snackbar.LENGTH_LONG);
    };

    @Override protected void onCreate(Bundle saved) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(saved);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);

        diagnostics = new ViewModelProvider(this).get(OutputDiagnosticsSession.class);
        detectGames();
        bindViews();
        applyResponsiveLayout();
        applyWindowInsets();
        setupListeners();

        useShizuku = getPreferences(MODE_PRIVATE).getBoolean("useShizuku", false);
        Shizuku.addRequestPermissionResultListener(permissionResult);
        Shizuku.addBinderDeadListener(binderDead);

        permissionPending = saved != null && saved.getBoolean("permissionPending");
        if (saved != null) permissionAction = saved.getString("permissionAction", "status");
        sceneDetailsExpanded = saved != null && saved.getBoolean("sceneDetailsExpanded");
        backbufferDetailsExpanded = saved != null && saved.getBoolean("backbufferDetailsExpanded");

        String savedGame = saved == null
                ? getPreferences(MODE_PRIVATE).getString("game", "")
                : saved.getString("game", "");
        int index = games.indexOf(savedGame);
        select(games.isEmpty() ? -1 : Math.max(0, index));

        if (saved != null) {
            sceneInput.fill(saved.getString("width", ""), saved.getString("height", ""));
            outputInput.fill(saved.getString("outputWidth", ""), saved.getString("outputHeight", ""));
            setDetailsExpanded(cardScene, textSceneDetails, iconSceneChevron, sceneDetailsExpanded, false);
            setDetailsExpanded(cardBackbuffer, backbufferDetailsBody, iconBackbufferChevron, backbufferDetailsExpanded, false);
            if (saved.getBoolean("read")) run("status");
        }
        diagnostics.state().observe(this, state -> {
            updateControls();
            if (!state.error().isEmpty()) showSnackbar(state.error(), Snackbar.LENGTH_LONG);
        });
    }

    private void detectGames() {
        games.clear();
        versions.clear();
        labels.clear();
        int[] serverNames = {R.string.server_global, R.string.server_cn, R.string.server_bilibili};
        for (int i = 0; i < GradeWorker.GAMES.size(); i++) {
            String candidate = GradeWorker.GAMES.get(i);
            try {
                PackageInfo info = getPackageManager().getPackageInfo(candidate, 0);
                String version = info.versionName == null ? "" : info.versionName.split("_", 2)[0];
                games.add(candidate);
                versions.add(version);
                labels.add(getString(R.string.game_label_format, getString(serverNames[i]), version));
            } catch (PackageManager.NameNotFoundException ignored) {}
        }
    }

    // A game can be upgraded or installed while the helper is in the background.
    // Keep unsaved input when only a different server changed.
    private void refreshGames() {
        int previous = games.indexOf(pkg);
        String version = previous < 0 ? null : versions.get(previous);
        detectGames();
        int current = games.indexOf(pkg);
        if (current < 0 || !versions.get(current).equals(version)) {
            select(games.isEmpty() ? -1 : Math.max(0, current));
        } else {
            chipGame.setCloseIconVisible(games.size() > 1);
            updateControls();
        }
    }

    @Override protected void onRestart() {
        super.onRestart();
        if (!isBusy() && !permissionPending) refreshGames();
    }

    private void bindViews() {
        rootView = findViewById(R.id.root);
        toolbar = findViewById(R.id.toolbar);
        progress = findViewById(R.id.progress);
        chipGame = findViewById(R.id.chip_game);
        chipAuth = findViewById(R.id.chip_auth);

        textOutputLabel = findViewById(R.id.text_output_label);
        textOutputValue = findViewById(R.id.text_output_value);
        textGrade = findViewById(R.id.text_grade);
        btnRead = findViewById(R.id.btn_read);

        bannerVersion = findViewById(R.id.banner_version);
        textBannerVersion = findViewById(R.id.text_banner_version);
        bannerRepair = findViewById(R.id.banner_repair);
        btnRepair = findViewById(R.id.btn_repair);

        cardScene = findViewById(R.id.card_scene);
        switchFps120 = findViewById(R.id.switch_fps_120);
        textSceneStatus = findViewById(R.id.text_scene_status);
        noticeSceneReadonly = findViewById(R.id.notice_scene_readonly);
        btnSceneDetailsToggle = findViewById(R.id.btn_scene_details_toggle);
        textSceneDetails = findViewById(R.id.text_scene_details);
        iconSceneChevron = findViewById(R.id.icon_scene_chevron);

        cardBackbuffer = findViewById(R.id.card_backbuffer);
        textBackbufferStatus = findViewById(R.id.text_backbuffer_status);
        noticeBackbufferRoot = findViewById(R.id.notice_backbuffer_root);
        btnBackbufferDetailsToggle = findViewById(R.id.btn_backbuffer_details_toggle);
        backbufferDetailsBody = findViewById(R.id.backbuffer_details_body);
        textBackbufferValues = findViewById(R.id.text_backbuffer_values);
        iconBackbufferChevron = findViewById(R.id.icon_backbuffer_chevron);
        btnOutputDiagnostics = findViewById(R.id.btn_output_diagnostics);

        sceneInput = new SizeInput(
                findViewById(R.id.til_scene_width), findViewById(R.id.edit_scene_width),
                findViewById(R.id.til_scene_height), findViewById(R.id.edit_scene_height),
                findViewById(R.id.presets_scene), false,
                findViewById(R.id.btn_scene_apply), findViewById(R.id.btn_scene_restore),
                "apply", v -> run("defaults"));

        outputInput = new SizeInput(
                findViewById(R.id.til_backbuffer_width), findViewById(R.id.edit_backbuffer_width),
                findViewById(R.id.til_backbuffer_height), findViewById(R.id.edit_backbuffer_height),
                findViewById(R.id.presets_backbuffer), true,
                findViewById(R.id.btn_backbuffer_apply), findViewById(R.id.btn_backbuffer_restore),
                "applyOutput", v -> run("restoreOutput"));
    }

    private void applyResponsiveLayout() {
        View content = findViewById(R.id.content_container);
        int maxWidth = getResources().getDimensionPixelSize(R.dimen.content_max_width);
        int available = getResources().getDisplayMetrics().widthPixels;
        ViewGroup.LayoutParams contentLp = content.getLayoutParams();
        contentLp.width = Math.min(available, maxWidth);
        content.setLayoutParams(contentLp);

        boolean wide = getResources().getBoolean(R.bool.is_wide_layout);
        LinearLayout cards = findViewById(R.id.cards_container);
        cards.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        int gap = dp(16);
        if (wide) {
            LinearLayout.LayoutParams sceneLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sceneLp.setMarginEnd(gap);
            cardScene.setLayoutParams(sceneLp);
            cardBackbuffer.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            LinearLayout.LayoutParams sceneLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sceneLp.bottomMargin = gap;
            cardScene.setLayoutParams(sceneLp);
            cardBackbuffer.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void applyWindowInsets() {
        View appBar = findViewById(R.id.app_bar);
        View scroll = findViewById(R.id.scroll_view);
        int scrollBaseBottom = scroll.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(rootView, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            appBar.setPadding(bars.left, bars.top, bars.right, 0);
            scroll.setPadding(bars.left, 0, bars.right, scrollBaseBottom + Math.max(bars.bottom, ime.bottom));
            return windowInsets;
        });
    }

    private void setupListeners() {
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() != R.id.check_update) return false;
            new UpdateDialog().show(getSupportFragmentManager(), "update");
            return true;
        });
        chipGame.setCloseIconContentDescription(getString(R.string.choose_game_title));
        chipAuth.setCloseIconContentDescription(getString(R.string.auth_title));
        chipGame.setOnClickListener(v -> chooseGame());
        chipGame.setOnCloseIconClickListener(v -> chooseGame());
        chipAuth.setOnClickListener(v -> chooseAuth());
        chipAuth.setOnCloseIconClickListener(v -> chooseAuth());
        btnRead.setOnClickListener(v -> run("status"));
        btnRepair.setOnClickListener(v -> run("repairAccess"));
        btnOutputDiagnostics.setOnClickListener(v -> openOutputDiagnostics());
        switchFps120.setOnCheckedChangeListener((button, checked) -> {
            // Only a successful read or write changes the displayed state.
            if (checked == Boolean.TRUE.equals(fps120)) return;
            button.setChecked(!checked);
            if (checked) {
                run("enable120");
            } else {
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.fps_120_title)
                        .setMessage(R.string.fps_120_disable_hint)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.fps_120_disable, (dialog, which) -> run("disable120"))
                        .show();
            }
        });

        btnSceneDetailsToggle.setOnClickListener(v -> {
            sceneDetailsExpanded = !sceneDetailsExpanded;
            setDetailsExpanded(cardScene, textSceneDetails, iconSceneChevron, sceneDetailsExpanded, true);
        });
        btnBackbufferDetailsToggle.setOnClickListener(v -> {
            backbufferDetailsExpanded = !backbufferDetailsExpanded;
            setDetailsExpanded(cardBackbuffer, backbufferDetailsBody, iconBackbufferChevron, backbufferDetailsExpanded, true);
        });
    }

    private void setDetailsExpanded(ViewGroup container, View body, ImageView chevron, boolean expanded, boolean animate) {
        if (animate) {
            TransitionManager.beginDelayedTransition(container);
            chevron.animate().rotation(expanded ? 180f : 0f).setDuration(200).start();
        } else {
            chevron.setRotation(expanded ? 180f : 0f);
        }
        body.setVisibility(expanded ? View.VISIBLE : View.GONE);
    }

    private int[] screenPixels() {
        Rect bounds = getWindowManager().getMaximumWindowMetrics().getBounds();
        int w = bounds.width(), h = bounds.height();
        return new int[]{Math.max(w, h), Math.min(w, h)};
    }

    private final class SizeInput {
        private record PresetChip(Chip chip, ResolutionPresets.Preset preset) {}

        final TextInputLayout widthLayout, heightLayout;
        final TextInputEditText width, height;
        final List<PresetChip> presets = new ArrayList<>();
        final MaterialButton apply, restore;

        SizeInput(TextInputLayout widthLayout, TextInputEditText width,
                  TextInputLayout heightLayout, TextInputEditText height,
                  ChipGroup presetGroup, boolean backbuffer,
                  MaterialButton apply, MaterialButton restore,
                  String action, View.OnClickListener restoreClick) {
            this.widthLayout = widthLayout;
            this.width = width;
            this.heightLayout = heightLayout;
            this.height = height;
            this.apply = apply;
            this.restore = restore;

            int[] pixels = screenPixels();
            for (ResolutionPresets.Preset preset : ResolutionPresets.forScreen(pixels[0], pixels[1], backbuffer)) {
                Chip chip = (Chip) getLayoutInflater().inflate(R.layout.item_preset_chip, presetGroup, false);
                chip.setText(getString(preset.isNative() ? R.string.preset_native : R.string.preset_size,
                        preset.width(), preset.height()));
                if (preset.isNative()) {
                    chip.setChipIconResource(R.drawable.ic_screen);
                    chip.setChipIconVisible(true);
                }
                chip.setOnClickListener(v -> {
                    fill(String.valueOf(preset.width()), String.valueOf(preset.height()));
                    clearErrors();
                    syncPresetSelection();
                });
                presetGroup.addView(chip);
                presets.add(new PresetChip(chip, preset));
            }

            apply.setOnClickListener(v -> run(action));
            restore.setOnClickListener(restoreClick);

            watchField(width, widthLayout);
            watchField(height, heightLayout);
            height.setOnEditorActionListener((tv, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    tv.clearFocus();
                    InputMethodManager imm = getSystemService(InputMethodManager.class);
                    if (imm != null) imm.hideSoftInputFromWindow(tv.getWindowToken(), 0);
                    return true;
                }
                return false;
            });
        }

        private void watchField(TextInputEditText field, TextInputLayout layout) {
            field.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(Editable s) {
                    if (layout.isErrorEnabled()) {
                        layout.setError(null);
                        layout.setErrorEnabled(false);
                    }
                    syncPresetSelection();
                }
            });
        }

        void syncPresetSelection() {
            CharSequence wRaw = width.getText(), hRaw = height.getText();
            String w = wRaw == null ? "" : wRaw.toString().trim();
            String h = hRaw == null ? "" : hRaw.toString().trim();
            for (PresetChip entry : presets) {
                boolean match = w.equals(String.valueOf(entry.preset.width()))
                        && h.equals(String.valueOf(entry.preset.height()));
                if (entry.chip.isChecked() != match) entry.chip.setChecked(match);
            }
        }

        void clearErrors() {
            widthLayout.setError(null);
            widthLayout.setErrorEnabled(false);
            heightLayout.setError(null);
            heightLayout.setErrorEnabled(false);
        }

        void fill(String w, String h) {
            width.setText(w);
            height.setText(h);
            syncPresetSelection();
        }

        boolean empty() {
            return width.length() == 0 && height.length() == 0;
        }

        void enable(boolean ready, boolean writable, boolean canRestore) {
            boolean busy = isBusy();
            boolean editable = !busy && !pkg.isEmpty() && writable;
            widthLayout.setEnabled(editable);
            heightLayout.setEnabled(editable);
            width.setEnabled(editable);
            height.setEnabled(editable);
            for (PresetChip entry : presets) entry.chip.setEnabled(editable);
            apply.setEnabled(!busy && ready && writable);
            restore.setEnabled(!busy && ready && writable && canRestore);
        }
    }

    private void select(int index) {
        pkg = index < 0 ? "" : games.get(index);
        sceneReady = outputReady = sceneDefault = outputDefault = false;
        fps120 = null;
        sceneReadOnly = shellReadOnly = outputIncremental = false;

        chipGame.setText(index < 0 ? getString(R.string.game_not_found) : labels.get(index));
        chipGame.setCloseIconVisible(games.size() > 1);
        chipAuth.setText(useShizuku ? R.string.auth_shizuku : R.string.auth_root);
        if (index >= 0 && !versions.get(index).isEmpty() && !SUPPORTED_VERSION.equals(versions.get(index))) {
            textBannerVersion.setText(getString(R.string.banner_version_mismatch, versions.get(index)));
            bannerVersion.setVisibility(View.VISIBLE);
        } else {
            bannerVersion.setVisibility(View.GONE);
        }

        setOutputDisplay(getString(index < 0 ? R.string.status_install_hint : R.string.status_unread));
        textGrade.setVisibility(View.GONE);

        setStatusText(textSceneStatus, getString(R.string.state_unread), false, false);
        setStatusText(textBackbufferStatus, getString(R.string.state_unread), false, false);
        noticeSceneReadonly.setVisibility(View.GONE);
        updateBackbufferRootNotice();

        btnSceneDetailsToggle.setVisibility(View.GONE);
        btnBackbufferDetailsToggle.setVisibility(View.GONE);
        sceneDetailsExpanded = backbufferDetailsExpanded = false;
        setDetailsExpanded(cardScene, textSceneDetails, iconSceneChevron, false, false);
        setDetailsExpanded(cardBackbuffer, backbufferDetailsBody, iconBackbufferChevron, false, false);

        sceneInput.fill("", "");
        sceneInput.clearErrors();
        outputInput.fill("", "");
        outputInput.clearErrors();

        bannerRepair.setVisibility(View.GONE);
        getPreferences(MODE_PRIVATE).edit().putString("game", pkg).apply();
        updateControls();
    }

    private void chooseGame() {
        if (games.size() < 2) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.choose_game_title)
                .setSingleChoiceItems(labels.toArray(new String[0]), games.indexOf(pkg), (dialog, item) -> {
                    dialog.dismiss();
                    select(item);
                })
                .show();
    }

    private void chooseAuth() {
        String[] modes = {getString(R.string.auth_root), getString(R.string.auth_shizuku)};
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auth_title)
                .setSingleChoiceItems(modes, useShizuku ? 1 : 0, (dialog, item) -> {
                    dialog.dismiss();
                    useShizuku = item == 1;
                    getPreferences(MODE_PRIVATE).edit().putBoolean("useShizuku", useShizuku).apply();
                    select(games.indexOf(pkg));
                })
                .show();
    }

    private boolean isBusy() {
        return busy || diagnostics.current().running();
    }

    private void updateControls() {
        boolean busy = isBusy();
        toolbar.getMenu().findItem(R.id.check_update).setEnabled(!busy && !permissionPending);
        progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
        chipAuth.setEnabled(!busy && !permissionPending);
        chipGame.setEnabled(!busy && !permissionPending && !games.isEmpty());
        chipGame.setClickable(!busy && !permissionPending && games.size() > 1);
        btnRead.setEnabled(!busy && !permissionPending && !pkg.isEmpty());
        sceneInput.enable(sceneReady, !sceneReadOnly, !sceneDefault);
        switchFps120.setChecked(Boolean.TRUE.equals(fps120));
        switchFps120.setEnabled(!busy && !permissionPending && sceneReady && !sceneReadOnly && fps120 != null);
        outputInput.enable(outputReady, !shellReadOnly, !outputDefault);
        btnRepair.setEnabled(!busy);
        OutputDiagnosticsSession.State diagnostic = diagnostics.current();
        btnOutputDiagnostics.setEnabled(!busy && !permissionPending && !pkg.isEmpty());
        btnOutputDiagnostics.setText(diagnostic.running() ? R.string.action_collecting_diagnostics
                : diagnostic.report().isEmpty() ? R.string.action_collect_diagnostics : R.string.action_view_diagnostics);
    }

    private void setOutputDisplay(String raw) {
        int onContainer = MaterialColors.getColor(textOutputValue,
                com.google.android.material.R.attr.colorOnPrimaryContainer);
        String[] parts = raw.split("\\R", 2);
        if (parts.length == 2) {
            textOutputLabel.setText(parts[0].trim());
            textOutputValue.setText(parts[1].trim());
            textOutputValue.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall);
        } else {
            textOutputLabel.setText(R.string.status_label_default);
            textOutputValue.setText(raw);
            textOutputValue.setTextAppearance(raw.length() > 10
                    ? com.google.android.material.R.style.TextAppearance_Material3_TitleMedium
                    : com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall);
        }
        textOutputValue.setTextColor(onContainer);
    }

    private void setStatusText(TextView view, String text, boolean accent, boolean error) {
        view.setText(text);
        int attr = error ? androidx.appcompat.R.attr.colorError
                : accent ? androidx.appcompat.R.attr.colorPrimary
                : com.google.android.material.R.attr.colorOnSurfaceVariant;
        view.setTextColor(MaterialColors.getColor(view, attr));
    }

    private void updateBackbufferRootNotice() {
        noticeBackbufferRoot.setVisibility(shellReadOnly || outputIncremental || !outputReady ? View.VISIBLE : View.GONE);
        int bgAttr = shellReadOnly
                ? com.google.android.material.R.attr.colorErrorContainer
                : com.google.android.material.R.attr.colorSurfaceContainerHigh;
        int fgAttr = shellReadOnly
                ? com.google.android.material.R.attr.colorOnErrorContainer
                : com.google.android.material.R.attr.colorOnSurfaceVariant;
        int bg = MaterialColors.getColor(noticeBackbufferRoot, bgAttr);
        int fg = MaterialColors.getColor(noticeBackbufferRoot, fgAttr);
        noticeBackbufferRoot.setBackgroundTintList(ColorStateList.valueOf(bg));
        TextViewCompat.setCompoundDrawableTintList(noticeBackbufferRoot, ColorStateList.valueOf(fg));
        noticeBackbufferRoot.setTextColor(fg);
        int message = shellReadOnly ? R.string.backbuffer_adb_readonly
                : outputIncremental ? R.string.backbuffer_incremental : R.string.backbuffer_root_required;
        noticeBackbufferRoot.setText(message);
    }

    private void showSnackbar(String text, int duration) {
        if (text == null || text.isEmpty()) return;
        if (activeSnackbar != null) activeSnackbar.dismiss();
        activeSnackbar = Snackbar.make(rootView, text, duration);
        activeSnackbar.setTextMaxLines(4);
        activeSnackbar.show();
    }

    private void openOutputDiagnostics() {
        String report = diagnostics.current().report();
        if (report.isEmpty()) {
            confirmOutputDiagnostics();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.output_diagnostics_title)
                .setMessage(report)
                .setNeutralButton(R.string.action_collect_again, (dialog, which) -> confirmOutputDiagnostics())
                .setNegativeButton(R.string.action_copy_diagnostics, (dialog, which) -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.output_diagnostics_title), report));
                    showSnackbar(getString(R.string.msg_diagnostics_copied), Snackbar.LENGTH_SHORT);
                })
                .setPositiveButton(R.string.action_share_diagnostics, (dialog, which) -> {
                    Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, report);
                    startActivity(Intent.createChooser(share, getString(R.string.action_share_diagnostics)));
                })
                .show();
    }

    private void confirmOutputDiagnostics() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.output_diagnostics_title)
                .setMessage(getString(R.string.output_diagnostics_instructions, OutputDiagnostics.DURATION_SECONDS))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.action_open_game_and_collect, (dialog, which) -> run(OutputDiagnostics.ACTION))
                .show();
    }

    private void captureOutput() {
        // The game can put this Activity into the background or recreate it with
        // a new orientation, so the worker only needs the application context.
        Context context = getApplicationContext();
        String game = pkg;
        int user = android.os.Process.myUid() / 100000;
        boolean shizuku = useShizuku;
        diagnostics.start(() -> {
            PackageManager packages = context.getPackageManager();
            String appVersion = packages.getPackageInfo(context.getPackageName(), 0).versionName;
            String gameVersion = packages.getPackageInfo(game, 0).versionName;
            JSONObject result = execute(context, shizuku, game, user, OutputDiagnostics.ACTION, 0, 0);
            return "Assistant version: " + appVersion + "\nGame version: " + gameVersion + "\n\n"
                    + result.getString("diagnostics");
        });
    }

    private int readNumber(TextInputLayout layout, TextInputEditText field, int limit) {
        CharSequence raw = field.getText();
        try {
            int n = Integer.parseInt(raw == null ? "" : raw.toString().trim());
            if (n > 0 && n <= limit) {
                layout.setError(null);
                layout.setErrorEnabled(false);
                return n;
            }
        } catch (NumberFormatException ignored) {}
        layout.setError(getString(R.string.err_int_range, limit));
        field.requestFocus();
        return 0;
    }

    private void run(String action) {
        if (isBusy() || permissionPending) return;
        if (action.equals("status")) refreshGames();
        if (pkg.isEmpty()) return;
        boolean collect = OutputDiagnostics.ACTION.equals(action);
        if (useShizuku) {
            try {
                if (!Shizuku.pingBinder()) {
                    showSnackbar(getString(R.string.err_shizuku_not_running), Snackbar.LENGTH_LONG);
                    return;
                }
                if (Shizuku.isPreV11()) {
                    showSnackbar(getString(R.string.err_shizuku_old), Snackbar.LENGTH_LONG);
                    return;
                }
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    permissionPending = true;
                    permissionAction = collect ? action : "status";
                    updateControls();
                    Shizuku.requestPermission(REQUEST_SHIZUKU);
                    return;
                }
            } catch (RuntimeException e) {
                permissionPending = false;
                updateControls();
                showSnackbar(getString(R.string.err_shizuku_generic, String.valueOf(e.getMessage())),
                        Snackbar.LENGTH_LONG);
                return;
            }
        }

        if (collect) {
            captureOutput();
            return;
        }
        int width = 0, height = 0;
        if (action.equals("apply") || action.equals("applyOutput")) {
            boolean isOutput = action.equals("applyOutput");
            SizeInput input = isOutput ? outputInput : sceneInput;
            int limit = isOutput ? 65535 : 1 << 24;
            int w = readNumber(input.widthLayout, input.width, limit);
            if (w == 0) return;
            int h = readNumber(input.heightLayout, input.height, limit);
            if (h == 0) return;
            if (isOutput && (long) w * h > Integer.MAX_VALUE) {
                input.heightLayout.setError(getString(R.string.err_pixel_overflow));
                input.height.requestFocus();
                return;
            }
            width = w;
            height = h;
        }

        int user = android.os.Process.myUid() / 100000;
        final int w = width, h = height;
        final String selectedGame = pkg;
        final boolean shizuku = useShizuku;
        busy = true;
        updateControls();

        new Thread(() -> {
            try {
                JSONObject result = execute(this, shizuku, selectedGame, user, action, w, h);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    showResult(action, result);
                    updateControls();
                });
            } catch (Exception e) {
                android.util.Log.w("GenshinFileEditor", action, e);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    if (action.equals("status")) {
                        sceneReady = outputReady = false;
                        fps120 = null;
                        sceneReadOnly = shellReadOnly = outputIncremental = false;
                        setStatusText(textSceneStatus, getString(R.string.state_unread), false, false);
                        setStatusText(textBackbufferStatus, getString(R.string.state_unread), false, false);
                        setOutputDisplay(getString(R.string.status_unavailable));
                        textGrade.setVisibility(View.GONE);
                        btnSceneDetailsToggle.setVisibility(View.GONE);
                        textSceneDetails.setVisibility(View.GONE);
                        btnBackbufferDetailsToggle.setVisibility(View.GONE);
                        backbufferDetailsBody.setVisibility(View.GONE);
                        noticeSceneReadonly.setVisibility(View.GONE);
                        updateBackbufferRootNotice();
                    }
                    String msg = e.getMessage() == null || e.getMessage().isEmpty()
                            ? e.getClass().getSimpleName()
                            : e.getMessage();
                    showSnackbar(msg, Snackbar.LENGTH_LONG);
                    updateControls();
                });
            }
        }, "GenshinFileEditor").start();
    }

    private static JSONObject execute(Context context, boolean shizuku, String pkg, int user, String action,
                                      int width, int height) throws Exception {
        JSONObject result = shizuku
                ? ShizukuGateway.execute(context, pkg, user, action, width, height)
                : rootExecute(context, pkg, user, action, width, height);
        if (result.has("error")) throw new IOException(result.getString("error"));
        return result;
    }

    private static JSONObject rootExecute(Context context, String pkg, int user, String action, int w, int h)
            throws Exception {
        String apk = context.getApplicationInfo().sourceDir.replace("'", "'\\''");
        String args = " " + w + " " + h;
        // Some root managers inherit Android's per-app data mounts.
        String command = "echo " + ROOT_STARTED + "; export CLASSPATH='" + apk + "'; set --; "
                + "if [ ! -d /data/user/" + user + "/" + pkg + " ] && [ -x /system/bin/nsenter ]; "
                + "then set -- /system/bin/nsenter -t 1 -m --; fi; "
                + "exec \"$@\" /system/bin/app_process /system/bin "
                + PixelWorker.class.getName() + " " + pkg + " " + user + " " + action + args;
        Process proc = startSu(context, command);
        StringBuilder output = new StringBuilder();
        try (BufferedReader lines = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) output.append(line).append('\n');
        }
        int code = proc.waitFor();
        boolean rootStarted = false;
        StringBuilder detail = new StringBuilder();
        for (String line : output.toString().split("\\R")) {
            if (line.equals(ROOT_STARTED)) {
                rootStarted = true;
                continue;
            }
            if (code == 0 && line.startsWith(PixelWorker.PREFIX)) {
                return new JSONObject(line.substring(PixelWorker.PREFIX.length()));
            }
            if (!line.isEmpty()) {
                if (detail.length() > 0) detail.append('\n');
                detail.append(line);
            }
        }
        String info = detail.toString().trim();
        if (!rootStarted) {
            if (info.isEmpty() || isRootDeniedText(info)) {
                throw new IOException(context.getString(R.string.err_root_denied));
            }
            throw new IOException(context.getString(R.string.err_root_exec_failed, info));
        }
        if (!info.isEmpty()) throw new IOException(context.getString(R.string.err_root_exec_failed, info));
        throw new IOException(context.getString(R.string.err_root_no_output));
    }

    private static Process startSu(Context context, String command) throws IOException {
        IOException firstError = null;
        IOException lastError = null;
        for (String binary : new String[]{"su", "/system/bin/su", "/sbin/su"}) {
            try {
                return new ProcessBuilder(binary, "-c", command).redirectErrorStream(true).start();
            } catch (IOException e) {
                if (firstError == null) firstError = e;
                lastError = e;
            }
        }
        if (isSuUnavailable(firstError) || isSuUnavailable(lastError)) {
            throw new IOException(context.getString(R.string.err_root_denied), firstError);
        }
        throw firstError;
    }

    private static boolean isSuUnavailable(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("Permission denied")
                    || msg.contains("No such file or directory")
                    || msg.contains("error=13")
                    || msg.contains("error=2"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRootDeniedText(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("permission denied")
                || lower.contains("not allowed")
                || lower.contains("denied");
    }

    private void showResult(String action, JSONObject result) {
        JSONArray sizes = result.optJSONArray("sizes");
        sceneReady = sizes != null && sizes.length() > 0;
        sceneDefault = result.optBoolean("default");
        fps120 = result.has("fps120") ? result.optBoolean("fps120") : null;
        if (action.equals("enable120") && Boolean.TRUE.equals(fps120))
            Toast.makeText(this, R.string.fps_120_enabled, Toast.LENGTH_LONG).show();

        if (sceneReady) {
            List<String> rows = new ArrayList<>();
            for (int i = 0; i < sizes.length(); i++) rows.add(sizes.optString(i));
            if (sceneDefault) {
                setStatusText(textSceneStatus, getString(R.string.state_default), false, false);
            } else if (rows.size() == 1) {
                setStatusText(textSceneStatus, getString(R.string.state_px_format, rows.get(0)), true, false);
            } else {
                setStatusText(textSceneStatus, getString(R.string.state_custom_multi), true, false);
            }
            if (rows.size() > 1) {
                btnSceneDetailsToggle.setVisibility(View.VISIBLE);
                textSceneDetails.setText(getString(R.string.state_px_format, String.join("  ·  ", rows)));
                textSceneDetails.setVisibility(sceneDetailsExpanded ? View.VISIBLE : View.GONE);
            } else {
                btnSceneDetailsToggle.setVisibility(View.GONE);
                textSceneDetails.setVisibility(View.GONE);
            }
            boolean syncScene = action.equals("status") || action.equals("restore") || action.equals("defaults");
            if (syncScene) {
                if (!sceneDefault && rows.size() == 1) {
                    String[] pair = rows.get(0).split(" × ");
                    if (pair.length == 2) sceneInput.fill(pair[0], pair[1]);
                } else {
                    sceneInput.fill("", "");
                }
            }
        } else {
            setStatusText(textSceneStatus, result.optString("sceneError", getString(R.string.err_scene_read)),
                    false, true);
            btnSceneDetailsToggle.setVisibility(View.GONE);
            textSceneDetails.setVisibility(View.GONE);
        }

        boolean shell = result.optInt("uid") == 2000;
        if (useShizuku) {
            chipAuth.setText(shell ? R.string.auth_shizuku_adb : R.string.auth_shizuku_root);
        }
        sceneReadOnly = sceneReady && !result.optBoolean("sceneWritable", true);
        if (sceneReadOnly) {
            sceneReady = false;
            noticeSceneReadonly.setVisibility(View.VISIBLE);
        } else {
            noticeSceneReadonly.setVisibility(View.GONE);
        }

        JSONObject values = result.optJSONObject("outputBudget");
        outputReady = values != null;
        boolean stale = outputReady && values.optBoolean("stale");
        outputDefault = outputReady && !stale && values.optBoolean("default");
        outputIncremental = outputReady && values.optBoolean("incremental");
        if (stale) {
            setStatusText(textBackbufferStatus, getString(R.string.backbuffer_stale), false, true);
            btnBackbufferDetailsToggle.setVisibility(View.GONE);
            backbufferDetailsBody.setVisibility(View.GONE);
            if (action.equals("status")) outputInput.fill("", "");
        } else if (outputReady) {
            int wInt = values.optInt("width"), hInt = values.optInt("height");
            int stdW = values.optInt("standardWidth"), stdH = values.optInt("standardHeight");
            int oldW = values.optInt("resolutionOldWidth"), oldH = values.optInt("resolutionOldHeight");
            String newArgs = values.optString("newArguments");
            String oldArgs = values.optString("oldArguments");
            String w = String.valueOf(wInt), h = String.valueOf(hInt);
            String tabletPx = getString(R.string.state_wh_px_format, wInt, hInt);

            String detailValues = getString(R.string.state_wh_px_format, stdW, stdH)
                    + "\n" + tabletPx
                    + "\n" + newArgs
                    + "\n" + getString(R.string.state_wh_px_format, oldW, oldH)
                    + "\n" + oldArgs;
            textBackbufferValues.setText(detailValues);
            btnBackbufferDetailsToggle.setVisibility(View.VISIBLE);
            backbufferDetailsBody.setVisibility(backbufferDetailsExpanded ? View.VISIBLE : View.GONE);

            if (outputDefault) {
                setStatusText(textBackbufferStatus, getString(R.string.state_default), false, false);
            } else {
                boolean uniform = stdW == wInt && stdH == hInt
                        && oldW == wInt && oldH == hInt
                        && tabletPx.equals(newArgs) && tabletPx.equals(oldArgs);
                setStatusText(textBackbufferStatus,
                        uniform ? tabletPx : getString(R.string.state_partial_modified, w, h),
                        true, false);
            }
            if (action.equals("status") || action.equals("restoreOutput")) {
                if (outputDefault) outputInput.fill("", "");
                else outputInput.fill(w, h);
            }
        } else {
            setStatusText(textBackbufferStatus,
                    result.optString("budgetError", getString(R.string.err_backbuffer_read)),
                    false, true);
            btnBackbufferDetailsToggle.setVisibility(View.GONE);
            backbufferDetailsBody.setVisibility(View.GONE);
        }

        shellReadOnly = shell;
        if (shell) outputReady = false;
        updateBackbufferRootNotice();

        if (action.equals("status")) {
            int selectedGrade = result.optInt("grade", -1);
            if (selectedGrade >= 0) {
                textGrade.setVisibility(View.VISIBLE);
                textGrade.setText(selectedGrade > 0
                        ? getString(R.string.grade_level, selectedGrade)
                        : getString(R.string.grade_auto));
            } else {
                textGrade.setVisibility(View.GONE);
            }
            setOutputDisplay(result.optString("output", getString(R.string.err_output_read)));
        } else if (result.optBoolean("changed") || (outputReady && values.optBoolean("changed"))) {
            setOutputDisplay(getString(R.string.status_restart_hint));
        }

        bannerRepair.setVisibility(result.optBoolean("repairAccess") ? View.VISIBLE : View.GONE);

        String info = switch (action) {
            case "apply" -> getString(result.optBoolean("changed")
                    ? R.string.msg_scene_applied : R.string.msg_scene_unchanged);
            case "restore", "defaults" -> getString(R.string.msg_scene_restored);
            case "applyOutput" -> getString(outputReady && values.optBoolean("changed")
                    ? R.string.msg_backbuffer_applied : R.string.msg_backbuffer_unchanged);
            case "restoreOutput" -> getString(R.string.msg_backbuffer_restored);
            case "repairAccess" -> getString(R.string.msg_access_repaired);
            default -> "";
        };
        if (!info.isEmpty()) showSnackbar(info, Snackbar.LENGTH_SHORT);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("permissionPending", permissionPending);
        out.putString("permissionAction", permissionAction);
        out.putString("game", pkg);
        CharSequence sw = sceneInput.width.getText(), sh = sceneInput.height.getText();
        CharSequence ow = outputInput.width.getText(), oh = outputInput.height.getText();
        out.putString("width", sw == null ? "" : sw.toString());
        out.putString("height", sh == null ? "" : sh.toString());
        out.putString("outputWidth", ow == null ? "" : ow.toString());
        out.putString("outputHeight", oh == null ? "" : oh.toString());
        out.putBoolean("read", !isBusy() && (sceneReady || outputReady || shellReadOnly));
        out.putBoolean("sceneDetailsExpanded", sceneDetailsExpanded);
        out.putBoolean("backbufferDetailsExpanded", backbufferDetailsExpanded);
    }

    @Override protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionResult);
        Shizuku.removeBinderDeadListener(binderDead);
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
