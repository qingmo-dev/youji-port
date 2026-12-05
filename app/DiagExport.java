package com.wandertrace;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 一键导出诊断：把模块状态、配置、机型信息打包成文本，复制到剪贴板并存成文件。 */
public final class DiagExport {

    private DiagExport() {}

    public static void export(final Activity activity) {
        final String report = build(activity);
        String path = write(activity, report);
        copy(activity, report);
        new AlertDialog.Builder(activity)
                .setTitle("诊断日志已导出")
                .setMessage("已复制到剪贴板，可直接粘贴发送。\n\n文件：" + path)
                .setPositiveButton("分享", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        share(activity, report);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static String build(Activity activity) {
        StringBuilder out = new StringBuilder(8192);
        out.append("游迹诊断报告\n");
        out.append("时间：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date())).append('\n');
        out.append("机型：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        out.append("系统：Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            out.append("游迹版本：").append(info.versionName).append(" (").append(info.versionCode).append(")\n");
        } catch (Throwable ignored) {
        }
        out.append('\n').append("===== config.json =====\n").append(readPath("/data/misc/wandertrace/config.json")).append('\n');
        out.append("===== status.json =====\n").append(readPath("/data/misc/wandertrace/status.json")).append('\n');
        return out.toString();
    }

    /** 先直读（模块已 chmod 0644 时），失败再走 su。 */
    private static String readPath(String path) {
        try {
            File file = new File(path);
            if (file.canRead()) return readFile(file);
        } catch (Throwable ignored) {
        }
        String viaRoot = readProcess(new String[]{"su", "-c", "cat " + path});
        if (viaRoot != null && viaRoot.trim().length() > 0) return viaRoot;
        return "(读取失败：" + path + ")";
    }

    private static String readFile(File file) {
        StringBuilder text = new StringBuilder(4096);
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader(file));
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
        } catch (Throwable ignored) {
        } finally {
            if (reader != null) try { reader.close(); } catch (Throwable ignored) {}
        }
        return text.toString().trim();
    }

    private static String readProcess(String[] command) {
        StringBuilder text = new StringBuilder(4096);
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            InputStream stream = process.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream));
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
            process.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (process != null) try { process.destroy(); } catch (Throwable ignored) {}
        }
        return text.toString().trim();
    }

    private static String write(Activity activity, String report) {
        String name = "wandertrace-diag-" + new SimpleDateFormat("MMdd-HHmmss", Locale.CHINA).format(new Date()) + ".txt";
        try {
            File dir = activity.getExternalFilesDir(null);
            if (dir == null) dir = activity.getFilesDir();
            File target = new File(dir, name);
            OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(target), "UTF-8");
            writer.write(report);
            writer.close();
            return target.getAbsolutePath();
        } catch (Throwable error) {
            return "(写入失败：" + error.getMessage() + ")";
        }
    }

    private static void copy(Activity activity, String report) {
        try {
            ClipboardManager manager = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            manager.setPrimaryClip(ClipData.newPlainText("游迹诊断", report));
            Toast.makeText(activity, "诊断日志已复制", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static void share(Activity activity, String report) {
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TEXT, report);
            activity.startActivity(Intent.createChooser(intent, "分享诊断日志"));
        } catch (Throwable ignored) {
        }
    }
}
