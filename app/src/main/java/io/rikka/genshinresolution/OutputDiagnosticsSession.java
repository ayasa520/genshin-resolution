package io.rikka.genshinresolution;

import android.util.Log;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;
import java.util.concurrent.Callable;

public final class OutputDiagnosticsSession extends ViewModel {
    record State(boolean running, String report, String error) {}

    private final MutableLiveData<State> state = new MutableLiveData<>(new State(false, "", ""));

    LiveData<State> state() {
        return state;
    }

    State current() {
        return state.getValue();
    }

    void start(Callable<String> capture) {
        if (current().running()) return;
        state.setValue(new State(true, "", ""));
        // The game can rotate the display as it opens. Keep the in-flight capture
        // and its result across the assistant Activity's configuration changes.
        new Thread(() -> {
            try {
                state.postValue(new State(false, capture.call(), ""));
            } catch (Exception e) {
                Log.w("GenshinFileEditor", OutputDiagnostics.ACTION, e);
                String message = e.getMessage();
                state.postValue(new State(false, "", message == null || message.trim().isEmpty() ? e.toString() : message));
            }
        }, "GenshinOutputDiagnostics").start();
    }
}
