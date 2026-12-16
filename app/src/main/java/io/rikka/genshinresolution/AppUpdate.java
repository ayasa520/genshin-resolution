package io.rikka.genshinresolution;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.text.format.Formatter;
import android.util.Log;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.MutableLiveData;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

public final class AppUpdate extends AndroidViewModel {
    private static final String REPO = "ayasa520/genshin-resolution";
    private static final String LATEST = "https://api.github.com/repos/" + REPO + "/releases/latest";
    static final String RELEASES = "https://github.com/" + REPO + "/releases";

    enum Step { CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, ERROR }
    record State(Step step, String message, int progress) {}
    private record Asset(String version, String url, long size, String digest) {}

    final MutableLiveData<State> state = new MutableLiveData<>();
    final File apk;
    private Thread worker;
    private Asset asset;

    public AppUpdate(Application app) {
        super(app);
        apk = new File(app.getCacheDir(), "updates/assistant.apk");
        check();
    }

    void check() {
        state.setValue(new State(Step.CHECKING, "正在检查 GitHub 正式版…", 0));
        worker = new Thread(() -> {
            try {
                fetchRelease();
            } catch (Exception e) {
                failed("检查更新失败", e);
            }
        }, "CheckAppUpdate");
        worker.start();
    }

    private void failed(String action, Exception e) {
        Log.w("AppUpdate", action, e);
        String reason = e instanceof UnknownHostException || e instanceof SocketTimeoutException
                ? "无法连接 GitHub，请检查网络后重试" : e.getMessage();
        state.postValue(new State(Step.ERROR, reason == null ? action : action + "\n" + reason, 0));
    }

    private static HttpURLConnection connect(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", "GenshinResolution-Android");
        return connection;
    }

    private static InputStream response(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        if (code == 403 || code == 429) throw new IOException("GitHub 暂时限制访问，请稍后重试");
        if (code != 200) throw new IOException("GitHub 请求失败（HTTP " + code + "）");
        return connection.getInputStream();
    }

    private static boolean newer(String version, String installed) throws IOException {
        if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) throw new IOException("无法识别发布版本 " + version);
        String[] latest = version.split("\\.");
        String[] current = installed.split("\\.");
        for (int i = 0; i < latest.length; i++) {
            int diff = Integer.compare(Integer.parseInt(latest[i]), Integer.parseInt(current[i]));
            if (diff != 0) return diff > 0;
        }
        return false;
    }

    private void fetchRelease() throws Exception {
        Application app = getApplication();
        String installed = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        HttpURLConnection connection = connect(LATEST);
        JSONObject release;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response(connection), StandardCharsets.UTF_8))) {
            StringBuilder json = new StringBuilder();
            for (String line; (line = reader.readLine()) != null;) json.append(line);
            release = new JSONObject(json.toString());
        } finally {
            connection.disconnect();
        }

        String tag = release.getString("tag_name");
        String version = tag.startsWith("v") ? tag.substring(1) : tag;
        if (!newer(version, installed)) {
            state.postValue(new State(Step.CURRENT, "当前版本 " + installed + "\nGitHub 最新正式版 " + version, 0));
            return;
        }

        JSONArray assets = release.getJSONArray("assets");
        JSONObject apkFile = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject file = assets.getJSONObject(i);
            if (file.getString("name").endsWith(".apk") && "uploaded".equals(file.getString("state"))) {
                apkFile = file;
                break;
            }
        }
        if (apkFile == null) throw new IOException("发布页暂未提供 APK");
        String url = apkFile.getString("browser_download_url");
        long size = apkFile.getLong("size");
        if (size <= 0 || !url.startsWith(RELEASES + "/download/" + tag + "/") || apkFile.isNull("digest"))
            throw new IOException("GitHub 暂未提供完整的安装包信息");
        asset = new Asset(version, url, size, apkFile.getString("digest"));
        String notes = release.isNull("body") ? "" : release.getString("body").trim()
                .replaceAll("(?m)^#+ +", "").replace("**", "").replace("`", "");
        String summary = installed + "  →  " + version + "    ·    " + Formatter.formatFileSize(app, size);
        state.postValue(new State(Step.AVAILABLE, notes.isEmpty() ? summary : summary + "\n\n" + notes, 0));
    }

    void download() {
        state.setValue(new State(Step.DOWNLOADING, "正在下载 " + asset.version, 0));
        worker = new Thread(() -> {
            try {
                downloadApk();
            } catch (Exception e) {
                failed("更新包下载或校验失败", e);
            }
        }, "DownloadAppUpdate");
        worker.start();
    }

    private void downloadApk() throws Exception {
        File temp = File.createTempFile("update-", ".apk", getApplication().getCacheDir());
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            HttpURLConnection connection = connect(asset.url);
            try (InputStream in = response(connection); OutputStream out = Files.newOutputStream(temp.toPath())) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int last = 0;
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()) return;
                    total += n;
                    if (total > asset.size) throw new IOException("更新包大小不符");
                    sha.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                    int percent = (int) (100 * total / asset.size);
                    if (percent != last) {
                        state.postValue(new State(Step.DOWNLOADING, "正在下载 " + asset.version + "  ·  " + percent + "%", percent));
                        last = percent;
                    }
                }
            } finally {
                connection.disconnect();
            }
            String digest = String.format(Locale.ROOT, "sha256:%064x", new BigInteger(1, sha.digest()));
            if (temp.length() != asset.size || !digest.equals(asset.digest)) throw new IOException("更新包校验和不符");
            verifyApk(temp);
            Files.createDirectories(apk.getParentFile().toPath());
            Files.move(temp.toPath(), apk.toPath(), StandardCopyOption.REPLACE_EXISTING);
            state.postValue(new State(Step.READY, "版本 " + asset.version + " 已下载并通过校验。", 100));
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private void verifyApk(File file) throws Exception {
        PackageManager pm = getApplication().getPackageManager();
        PackageInfo current = pm.getPackageInfo(getApplication().getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo update = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (update == null || !current.packageName.equals(update.packageName)
                || !asset.version.equals(update.versionName) || update.getLongVersionCode() <= current.getLongVersionCode())
            throw new IOException("APK 包名或版本不匹配，无法更新");
        if (update.signingInfo == null || !Arrays.equals(current.signingInfo.getApkContentsSigners(),
                update.signingInfo.getApkContentsSigners()))
            throw new IOException("APK 签名与当前助手不一致，无法覆盖安装");
    }

    @Override protected void onCleared() {
        worker.interrupt();
    }
}
