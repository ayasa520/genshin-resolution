package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;

interface IFileWorker {
    void destroy() = 16777114;
    String execute(String game, int user, String action, int width, int height, in ParcelFileDescriptor backup) = 1;
}
