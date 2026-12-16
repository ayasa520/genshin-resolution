package io.rikka.genshinresolution;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;
import androidx.fragment.app.DialogFragment;
import androidx.lifecycle.ViewModelProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;

public final class UpdateDialog extends DialogFragment {
    private AppUpdate update;
    private final ActivityResultLauncher<Intent> permission = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (canInstall() && update.state.getValue().step() == AppUpdate.Step.READY) install();
            });

    @Override public Dialog onCreateDialog(Bundle saved) {
        update = new ViewModelProvider(this).get(AppUpdate.class);
        View content = getLayoutInflater().inflate(R.layout.dialog_update, null);
        TextView message = content.findViewById(R.id.update_message);
        LinearProgressIndicator progress = content.findViewById(R.id.update_progress);
        AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.action_check_update)
                .setView(content)
                .setNegativeButton(R.string.action_cancel_update, null)
                .setPositiveButton(R.string.action_download_update, null)
                .setNeutralButton(R.string.action_open_releases, null)
                .create();
        update.state.observe(this, state -> {
            boolean checking = state.step() == AppUpdate.Step.CHECKING;
            boolean downloading = state.step() == AppUpdate.Step.DOWNLOADING;
            message.setText(state.message());
            progress.setIndeterminate(checking || downloading && state.progress() == 0);
            progress.setVisibility(checking || downloading ? View.VISIBLE : View.GONE);
            if (downloading && state.progress() > 0) progress.setProgressCompat(state.progress(), true);

            Button action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            Button releases = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            boolean current = state.step() == AppUpdate.Step.CURRENT;
            dialog.setTitle(switch (state.step()) {
                case CHECKING -> R.string.action_check_update;
                case AVAILABLE -> R.string.update_available;
                case CURRENT -> R.string.update_current;
                case DOWNLOADING -> R.string.update_downloading;
                case READY -> R.string.update_ready;
                case ERROR -> R.string.update_error;
            });
            cancel.setText(current ? R.string.action_close_update : R.string.action_cancel_update);
            action.setVisibility(checking || downloading || current ? View.GONE : View.VISIBLE);
            releases.setVisibility(state.step() == AppUpdate.Step.ERROR ? View.VISIBLE : View.GONE);
            switch (state.step()) {
                case AVAILABLE -> {
                    action.setText(R.string.action_download_update);
                    action.setOnClickListener(v -> update.download());
                }
                case READY -> {
                    boolean allowed = canInstall();
                    if (!allowed) message.append(getString(R.string.update_permission));
                    action.setText(allowed ? R.string.action_install_update : R.string.action_allow_install);
                    action.setOnClickListener(v -> install());
                }
                case ERROR -> {
                    releases.setOnClickListener(v -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(AppUpdate.RELEASES))));
                    action.setText(R.string.action_retry_update);
                    action.setOnClickListener(v -> update.check());
                }
            }
        });
        return dialog;
    }

    private boolean canInstall() {
        return requireContext().getPackageManager().canRequestPackageInstalls();
    }

    private void install() {
        String pkg = requireContext().getPackageName();
        if (!canInstall()) {
            open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + pkg)));
            return;
        }
        Uri uri = FileProvider.getUriForFile(requireContext(), pkg + ".updates", update.apk);
        open(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void open(Intent intent) {
        try {
            if (Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES.equals(intent.getAction())) permission.launch(intent);
            else startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            update.state.setValue(new AppUpdate.State(AppUpdate.Step.ERROR, getString(R.string.update_open_failed), 0));
        }
    }
}
