package io.github.abdurazaaqmohammed.feature.system;

import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Environment;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.reandroid.apk.APKLogger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.feature.apk.InstallUtil;
import io.github.abdurazaaqmohammed.feature.apk.SignWrapper;
import io.github.abdurazaaqmohammed.ui.common.util.DialogUtil;
import io.github.abdurazaaqmohammed.ui.editor.FilePickerDialog;
import io.github.abdurazaaqmohammed.ui.main.ApkManifestEditor;
import io.github.abdurazaaqmohammed.ui.main.MainActivity;
import io.github.abdurazaaqmohammed.util.io.FileUtils;
import io.github.abdurazaaqmohammed.util.io.ProgressManager;
import io.github.abdurazaaqmohammed.util.misc.AppExecutors;
import io.github.abdurazaaqmohammed.util.misc.ErrorUtil;
import io.github.codehasan.colorpicker.extensions.Extensions;
import mt.modder.hub.apkCloner.util.ApkCloner;

/**
 * 个性化工具：自定义本软件的包名、应用名称、图标。
 *
 * <p>Android 不允许修改已安装应用的包名，所以做法是：取出当前安装包 → 改包名 / 名称 / 图标 →
 * 用你设置的签名重新签名 → 作为一个新应用安装。新应用的数据与原应用相互独立。
 */
public final class PersonalizeDialog {
    private static final Pattern PACKAGE_RE =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");

    private final MainActivity main;
    private byte[] iconBytes;
    private ImageView iconPreview;
    private TextView iconStatus;

    private PersonalizeDialog(MainActivity main) {
        this.main = main;
    }

    public static void show(MainActivity main) {
        new PersonalizeDialog(main).build();
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                main.getResources().getDisplayMetrics()));
    }

    private void build() {
        String curLabel = main.getApplicationInfo().loadLabel(main.getPackageManager()).toString();
        String curPkg = main.getPackageName();

        LinearLayout root = new LinearLayout(main);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(12), dp(22), dp(4));

        TextView tip = new TextView(main);
        tip.setText(R.string.personalize_hint);
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tip.setAlpha(0.75f);
        root.addView(tip);

        EditText nameEt = field(root, main.getString(R.string.personalize_app_name), curLabel);
        EditText pkgEt = field(root, main.getString(R.string.personalize_package), curPkg);
        pkgEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        pkgEt.setTypeface(Typeface.MONOSPACE);

        LinearLayout iconRow = new LinearLayout(main);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        iconRow.setPadding(0, dp(14), 0, dp(4));
        iconPreview = new ImageView(main);
        iconPreview.setImageDrawable(main.getApplicationInfo().loadIcon(main.getPackageManager()));
        iconPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iconRow.addView(iconPreview, new LinearLayout.LayoutParams(dp(56), dp(56)));

        iconStatus = new TextView(main);
        iconStatus.setText(R.string.personalize_icon_default);
        iconStatus.setPadding(dp(14), 0, dp(8), 0);
        iconRow.addView(iconStatus, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView pick = new TextView(main);
        pick.setText(R.string.personalize_choose_icon);
        pick.setTypeface(Typeface.DEFAULT_BOLD);
        pick.setPadding(dp(12), dp(8), dp(12), dp(8));
        pick.setOnClickListener(v -> pickIcon());
        iconRow.addView(pick);
        root.addView(iconRow);

        AlertDialog ad = main.dialogUtil.getDialogBuilder()
                .setTitle(R.string.personalize_title)
                .setView(root)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.personalize_generate, null)
                .create();
        ad.show();
        DialogUtil.keepButtonsHorizontal(ad);
        // 校验失败时不关闭对话框
        ad.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = nameEt.getText().toString().trim();
            String pkg = pkgEt.getText().toString().trim();
            if (label.isEmpty()) label = curLabel;
            if (!PACKAGE_RE.matcher(pkg).matches()) {
                pkgEt.setError(main.getString(R.string.personalize_pkg_invalid));
                return;
            }
            if (pkg.equals(curPkg)) {
                pkgEt.setError(main.getString(R.string.personalize_pkg_same));
                return;
            }
            ad.dismiss();
            start(label, curLabel, pkg, curPkg);
        });
    }

    private EditText field(LinearLayout parent, String hint, String value) {
        TextView cap = new TextView(main);
        cap.setText(hint);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        cap.setPadding(0, dp(14), 0, 0);
        parent.addView(cap);
        EditText et = new EditText(main);
        et.setSingleLine(true);
        et.setText(value);
        et.setSelectAllOnFocus(true);
        parent.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return et;
    }

    // ---------------------------------------------------------------- icon

    private void pickIcon() {
        FilePickerDialog.Properties p = new FilePickerDialog.Properties();
        p.selection_mode = FilePickerDialog.SINGLE_MODE;
        p.selection_type = FilePickerDialog.FILE_SELECT;
        p.root = new File(Environment.getExternalStorageDirectory().getPath());
        p.offset = new File(Environment.getExternalStorageDirectory().getPath());
        p.preferenceKey = "icon";
        p.extensions = new String[]{"png", "webp", "jpg", "jpeg"};
        FilePickerDialog fpd = new FilePickerDialog(main, p);
        fpd.setTitle(main.getString(R.string.select_icon));
        fpd.setDialogSelectionListener(files -> {
            try (InputStream is = FileUtils.getInputStream(files[0])) {
                Bitmap src = BitmapFactory.decodeStream(is);
                if (src == null) throw new IllegalArgumentException("Not an image");
                // 居中裁成正方形并缩放到 512px，避免异形图在启动器里被拉伸
                int side = Math.min(src.getWidth(), src.getHeight());
                Bitmap sq = Bitmap.createBitmap(src,
                        (src.getWidth() - side) / 2, (src.getHeight() - side) / 2, side, side);
                Bitmap scaled = Bitmap.createScaledBitmap(sq, 512, 512, true);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.PNG, 100, bos);
                iconBytes = bos.toByteArray();
                iconPreview.setImageBitmap(scaled);
                iconStatus.setText(new File(files[0]).getName());
            } catch (Exception e) {
                new ErrorUtil(main).showError(e);
            }
        });
        fpd.show();
    }

    // ------------------------------------------------------------ pipeline

    private void start(String newLabel, String oldLabel, String newPkg, String oldPkg) {
        SignWrapper.requireAuth(main, sw -> run(sw, newLabel, oldLabel, newPkg, oldPkg));
    }

    private File outputDir() {
        File dir = new File(Environment.getExternalStorageDirectory(), "MPManager/personalize");
        if (dir.isDirectory() || dir.mkdirs()) return dir;
        File fallback = main.getExternalFilesDir(null);
        return fallback != null ? fallback : main.getCacheDir();
    }

    private void run(SignWrapper sw, String newLabel, String oldLabel, String newPkg, String oldPkg) {
        ProgressManager pm = new ProgressManager(main, false).show();
        APKLogger logger = pm.getLogger();
        final byte[] icon = iconBytes;
        AppExecutors.io().execute(() -> {
            File work = new File(main.getCacheDir(), "personalize");
            try {
                deleteRecursive(work);
                if (!work.mkdirs()) throw new java.io.IOException("Cannot create " + work);

                ApplicationInfo ai = main.getApplicationInfo();
                List<String> sources = new ArrayList<>();
                sources.add(ai.sourceDir);
                if (ai.splitSourceDirs != null) Collections.addAll(sources, ai.splitSourceDirs);

                File outDir = outputDir();
                String safeName = newLabel.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
                List<File> results = new ArrayList<>();

                for (int i = 0; i < sources.size(); i++) {
                    boolean isBase = i == 0;
                    File in = new File(work, isBase ? "base.apk" : "split" + i + ".apk");
                    logger.logMessage("Copy " + new File(sources.get(i)).getName());
                    copy(new File(sources.get(i)), in);

                    ApkCloner cloner = new ApkCloner(main, new ApkCloner.ApkClonerCallBack() {
                        @Override public void onMessage(String msg) { logger.logMessage(msg); }
                        @Override public void onProgress(int progress, int total) { pm.setProgress(progress, total); }
                    });
                    cloner.setPath(in.getAbsolutePath(), oldPkg, newPkg);
                    cloner.processApk();
                    File cloned = new File(in.getAbsolutePath().replace(".apk", "_clone.apk"));
                    in.delete();

                    if (isBase) {
                        ApkManifestEditor editor = new ApkManifestEditor(main, main.dialogUtil, main.uiHelper);
                        if (!newLabel.equals(oldLabel)) {
                            logger.logMessage("Label -> " + newLabel);
                            editor.applyAppLabel(cloned, newLabel);
                        }
                        if (icon != null) {
                            logger.logMessage("Icon");
                            editor.applyLauncherIconTo(cloned, icon);
                        }
                    }
                    logger.logMessage("Sign " + cloned.getName());
                    sw.signApk(cloned);

                    File dest = new File(outDir, isBase ? safeName + "_" + newPkg + ".apk"
                            : safeName + "_" + newPkg + "_split" + i + ".apk");
                    copy(cloned, dest);
                    cloned.delete();
                    results.add(dest);
                }
                deleteRecursive(work);
                pm.dismiss();
                main.handler.post(() -> {
                    Extensions.showMessage(main, main.getString(R.string.personalize_done,
                            results.get(0).getParent()));
                    if (results.size() == 1) InstallUtil.installApkWithDialog(main, results.get(0));
                    else InstallUtil.installSplitApksWithDialog(main, results, safeName);
                });
            } catch (Exception e) {
                pm.dismiss();
                deleteRecursive(work);
                main.handler.post(() -> new ErrorUtil(main).showError(e));
            }
        });
    }

    private static void copy(File from, File to) throws java.io.IOException {
        try (InputStream is = new FileInputStream(from); FileOutputStream os = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }
}
