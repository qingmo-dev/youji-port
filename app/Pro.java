package com.wandertrace;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 自动化增强：目标自动停止、实况面板、路线内缩、自然度预设、
 * 成绩历史、路线预设、配置导入导出、模块版本自检。
 *
 * 全部通过反射访问 MainActivity / Config，避免编译期依赖被改过的 smali。
 */
public final class Pro {

    private static final String PREFS = "wandertrace_pro";
    private static final double METERS_PER_DEG = 111320.0;

    private static LinearLayout card;
    private static TextView panel;
    private static TextView selfCheck;
    private static EditText targetKm;
    private static EditText targetMin;
    private static SeekBar shrinkBar;
    private static TextView shrinkLabel;
    private static Spinner nature;
    private static Switch autoStop;
    private static TextView whitelistLabel;
    private static Button whitelistButton;

    private static double[][] originalPoints;
    private static boolean lastEnabled;
    private static long lastStart;
    private static boolean historyRecorded = true;

    private Pro() {}

    // ---------------------------------------------------------------- 反射工具

    private static Object field(Object target, String name) {
        if (target == null) return null;
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (Throwable ignored) {
                type = type.getSuperclass();
            }
        }
        return null;
    }

    private static void setField(Object target, String name, Object value) {
        if (target == null) return;
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (Throwable ignored) {
                type = type.getSuperclass();
            }
        }
    }

    private static void call(Object target, String name) {
        if (target == null) return;
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Method m = type.getDeclaredMethod(name);
                m.setAccessible(true);
                m.invoke(target);
                return;
            } catch (Throwable ignored) {
                type = type.getSuperclass();
            }
        }
    }

    private static Object cfg(Activity activity) { return field(activity, "cfg"); }
    private static Object active(Activity activity) { return field(activity, "active"); }

    private static double num(Object target, String name, double fallback) {
        Object v = field(target, name);
        return v instanceof Number ? ((Number) v).doubleValue() : fallback;
    }

    private static boolean flag(Object target, String name) {
        Object v = field(target, name);
        return v instanceof Boolean && (Boolean) v;
    }

    private static long numLong(Object target, String name) {
        Object v = field(target, name);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private static SharedPreferences prefs(Activity activity) {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int drawable(Activity activity, String name) {
        return activity.getResources().getIdentifier(name, "drawable", activity.getPackageName());
    }

    private static int color(Activity activity, String name) {
        return activity.getResources().getIdentifier(name, "color", activity.getPackageName());
    }

    private static int dp(Activity activity, float value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------------------------------------------------------- 安装

    public static void install(Activity activity) {
        try {
            if (card != null) return;
            buildCard(activity);
            loadPrefs(activity);
            applySelfCheck(activity);
        } catch (Throwable ignored) {
        }
    }

    private static LinearLayout content(Activity activity) {
        View scroll = activity.findViewById(id(activity, "pageEditor"));
        if (!(scroll instanceof ViewGroup)) return null;
        ViewGroup group = (ViewGroup) scroll;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof LinearLayout) return (LinearLayout) child;
        }
        return null;
    }

    private static int id(Activity activity, String name) {
        return activity.getResources().getIdentifier(name, "id", activity.getPackageName());
    }

    private static void styleField(Activity activity, TextView view) {
        int textColor = activity.getResources().getColor(color(activity, "text"));
        view.setTextColor(textColor);
        view.setTextSize(15);
        view.setBackgroundResource(drawable(activity, "bg_action"));
        int pad = dp(activity, 10);
        view.setPadding(pad, pad, pad, pad);
    }

    private static TextView label(Activity activity, String text, int sizeSp, int colorRes) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(sizeSp);
        if (colorRes != 0) view.setTextColor(activity.getResources().getColor(colorRes));
        return view;
    }

    private static void buildCard(Activity activity) {
        LinearLayout parent = content(activity);
        if (parent == null) return;

        int sub = color(activity, "sub");
        int text = color(activity, "text");

        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(drawable(activity, "bg_card"));
        int pad = dp(activity, 14);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.topMargin = dp(activity, 12);
        card.setLayoutParams(cardParams);
        card.setElevation(0f);
        card.setId(View.generateViewId());

        card.addView(label(activity, "自动化", 16, text));

        panel = label(activity, "开始模拟后这里显示实时进度。", 12, sub);
        panel.setPadding(0, dp(activity, 6), 0, 0);
        card.addView(panel);

        selfCheck = label(activity, "", 12, sub);
        selfCheck.setPadding(0, dp(activity, 6), 0, 0);
        selfCheck.setVisibility(View.GONE);
        card.addView(selfCheck);

        // 自动停止
        autoStop = new Switch(activity);
        autoStop.setText("跑够目标就自动停止");
        autoStop.setTextColor(text);
        autoStop.setPadding(0, dp(activity, 10), 0, 0);
        card.addView(autoStop);

        LinearLayout targetRow = new LinearLayout(activity);
        targetRow.setOrientation(LinearLayout.HORIZONTAL);
        targetRow.setPadding(0, dp(activity, 6), 0, 0);

        targetKm = new EditText(activity);
        styleField(activity, targetKm);
        targetKm.setHint("目标公里数");
        targetKm.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        targetKm.setText("1.25");
        targetKm.setSingleLine(true);
        LinearLayout.LayoutParams kmParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        targetKm.setLayoutParams(kmParams);

        targetMin = new EditText(activity);
        styleField(activity, targetMin);
        targetMin.setHint("目标分钟");
        targetMin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        targetMin.setText("0");
        targetMin.setSingleLine(true);
        LinearLayout.LayoutParams minParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        minParams.leftMargin = dp(activity, 8);
        targetMin.setLayoutParams(minParams);

        targetRow.addView(targetKm);
        targetRow.addView(targetMin);
        card.addView(targetRow);

        // 路线内缩
        shrinkLabel = label(activity, "路线内缩 0.0 米", 13, text);
        shrinkLabel.setPadding(0, dp(activity, 12), 0, 0);
        card.addView(shrinkLabel);

        shrinkBar = new SeekBar(activity);
        shrinkBar.setMax(60);
        shrinkBar.setProgress(0);
        int accent = activity.getResources().getColor(color(activity, "accentDeep"));
        shrinkBar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
        shrinkBar.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
        shrinkBar.setPadding(0, dp(activity, 6), 0, dp(activity, 6));
        card.addView(shrinkBar);

        // 自然度
        card.addView(spacerTitle(activity, "轨迹自然度"));
        nature = new Spinner(activity);
        final String[] presets = new String[]{"慢跑", "快跑", "骑行"};
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity,
                android.R.layout.simple_spinner_item, presets);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        nature.setAdapter(adapter);
        nature.setBackgroundResource(drawable(activity, "bg_action"));
        int spad = dp(activity, 8);
        nature.setPadding(spad, spad, spad, spad);
        card.addView(nature);

        // 白名单
        whitelistLabel = spacerTitle(activity, "只喂这些 App（不选=全部）");
        card.addView(whitelistLabel);
        whitelistButton = wideButton(activity, "选择 App（当前：全部）", new View.OnClickListener() {
            public void onClick(View v) { showWhitelist((Activity) v.getContext()); }
        });
        card.addView(whitelistButton);

        // 按钮组
        LinearLayout row1 = buttons(activity);
        row1.addView(actionButton(activity, "成绩历史", new View.OnClickListener() {
            public void onClick(View v) { showHistory((Activity) v.getContext()); }
        }));
        row1.addView(actionButton(activity, "路线预设", new View.OnClickListener() {
            public void onClick(View v) { showPresets((Activity) v.getContext()); }
        }));
        card.addView(row1);

        LinearLayout row2 = buttons(activity);
        row2.addView(actionButton(activity, "导出配置", new View.OnClickListener() {
            public void onClick(View v) { exportConfig((Activity) v.getContext()); }
        }));
        row2.addView(actionButton(activity, "导入配置", new View.OnClickListener() {
            public void onClick(View v) { importConfig((Activity) v.getContext()); }
        }));
        card.addView(row2);

        parent.addView(card);
    }

    private static TextView spacerTitle(Activity activity, String text) {
        TextView view = label(activity, text, 13, color(activity, "text"));
        view.setPadding(0, dp(activity, 14), 0, dp(activity, 4));
        return view;
    }

    private static LinearLayout buttons(Activity activity) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(activity, 10), 0, 0);
        return row;
    }

    private static Button wideButton(Activity activity, String text, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setBackgroundResource(drawable(activity, "bg_action"));
        button.setTextColor(activity.getResources().getColor(color(activity, "accentDeep")));
        button.setStateListAnimator(null);
        button.setElevation(0f);
        button.setShadowLayer(0, 0, 0, 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(activity, 6);
        button.setLayoutParams(params);
        button.setOnClickListener(listener);
        return button;
    }

    private static Button actionButton(Activity activity, String text, View.OnClickListener listener) {
        Button button = new Button(activity);
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setBackgroundResource(drawable(activity, "bg_action"));
        button.setTextColor(activity.getResources().getColor(color(activity, "accentDeep")));
        button.setStateListAnimator(null);
        button.setElevation(0f);
        button.setShadowLayer(0, 0, 0, 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        button.setLayoutParams(params);
        button.setOnClickListener(listener);
        return button;
    }

    // ---------------------------------------------------------------- 偏好设置

    private static void loadPrefs(final Activity activity) {
        final SharedPreferences p = prefs(activity);
        autoStop.setChecked(p.getBoolean("auto_stop", true));
        targetKm.setText(String.format(Locale.CHINA, "%.2f", p.getFloat("target_km", 1.25f)));
        targetMin.setText(String.format(Locale.CHINA, "%.0f", p.getFloat("target_min", 0f)));
        shrinkBar.setProgress(p.getInt("shrink", 0));
        nature.setSelection(p.getInt("nature", 0));
        updateShrinkLabel();

        autoStop.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                p.edit().putBoolean("auto_stop", checked).apply();
            }
        });
        targetKm.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View view, boolean focused) {
                if (!focused) p.edit().putFloat("target_km", (float) number(targetKm, 1.25)).apply();
            }
        });
        targetMin.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View view, boolean focused) {
                if (!focused) p.edit().putFloat("target_min", (float) number(targetMin, 0)).apply();
            }
        });
        shrinkBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                updateShrinkLabel();
                if (fromUser) p.edit().putInt("shrink", value).apply();
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {
                applyShrink(activity);
                call(activity, "syncPoints");
            }
        });
        refreshWhitelistLabel(activity);
        pushWhitelist(activity);
        nature.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                p.edit().putInt("nature", position).apply();
            }
            public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private static double number(EditText field, double fallback) {
        try {
            String text = field.getText().toString().trim();
            if (text.isEmpty()) return fallback;
            return Double.parseDouble(text);
        } catch (Throwable error) {
            return fallback;
        }
    }

    private static double shrinkMeters() {
        return shrinkBar == null ? 0 : shrinkBar.getProgress() / 10.0;
    }

    private static void updateShrinkLabel() {
        if (shrinkLabel == null) return;
        shrinkLabel.setText(String.format(Locale.CHINA, "路线内缩 %.1f 米", shrinkMeters()));
    }

    // ---------------------------------------------------------------- 路线内缩

    private static void applyShrink(Activity activity) {
        Object cfg = cfg(activity);
        if (cfg == null) return;
        Object points = field(cfg, "points");
        if (!(points instanceof double[][])) return;
        if (originalPoints == null) originalPoints = copy((double[][]) points);
        double meters = shrinkMeters();
        double[][] source = originalPoints;
        double[][] target = (double[][]) points;
        if (target.length != source.length) return;
        if (meters <= 0) {
            for (int i = 0; i < source.length; i++) {
                target[i][0] = source[i][0];
                target[i][1] = source[i][1];
            }
            return;
        }
        double sumLat = 0, sumLon = 0;
        for (double[] point : source) { sumLat += point[0]; sumLon += point[1]; }
        double centerLat = sumLat / source.length;
        double centerLon = sumLon / source.length;
        double lonScale = Math.cos(Math.toRadians(centerLat));
        for (int i = 0; i < source.length; i++) {
            double dLat = source[i][0] - centerLat;
            double dLon = source[i][1] - centerLon;
            double dy = dLat * METERS_PER_DEG;
            double dx = dLon * METERS_PER_DEG * lonScale;
            double length = Math.sqrt(dx * dx + dy * dy);
            double scale = length > meters ? (length - meters) / length : 0.0;
            target[i][0] = centerLat + dLat * scale;
            target[i][1] = centerLon + dLon * scale;
        }
    }

    private static double[][] copy(double[][] source) {
        double[][] result = new double[source.length][];
        for (int i = 0; i < source.length; i++) {
            double[] point = source[i];
            result[i] = new double[point.length];
            for (int j = 0; j < point.length; j++) result[i][j] = point[j];
        }
        return result;
    }

    // ---------------------------------------------------------------- 启动前

    public static void beforeStart(Activity activity) {
        try {
            Object cfg = cfg(activity);
            if (cfg == null) return;
            applyShrink(activity);
            applyNature(cfg, nature == null ? 0 : nature.getSelectedItemPosition());
        } catch (Throwable ignored) {
        }
    }

    private static void applyNature(Object cfg, int position) {
        double accuracy, jitter, random;
        if (position == 1) { accuracy = 4.0; jitter = 1.6; random = 12.0; }
        else if (position == 2) { accuracy = 5.0; jitter = 3.0; random = 18.0; }
        else { accuracy = 6.0; jitter = 2.4; random = 8.0; }
        setField(cfg, "accuracy", accuracy);
        setField(cfg, "jitterMeters", jitter);
        setField(cfg, "speedRandomPercent", random);
    }

    // ---------------------------------------------------------------- 每秒 tick

    public static void tick(Activity activity) {
        try {
            if (card == null) install(activity);
            Object active = active(activity);
            if (active == null) return;
            boolean enabled = flag(active, "enabled");
            double speedKmh = num(active, "speedKmh", 0);
            long startTime = numLong(active, "startTime");
            long now = System.currentTimeMillis();

            if (enabled) {
                if (!lastEnabled || startTime != lastStart) {
                    lastEnabled = true;
                    lastStart = startTime;
                    historyRecorded = false;
                }
                double elapsed = startTime > 0 ? (now - startTime) / 1000.0 : 0;
                double meters = speedKmh / 3.6 * elapsed;
                double targetMeters = targetKm == null ? 0 : number(targetKm, 1.25) * 1000.0;
                double limitSeconds = targetMin == null ? 0 : number(targetMin, 0) * 60.0;
                if (panel != null) panel.setText(summary(meters, elapsed, speedKmh / 3.6, targetMeters, limitSeconds));
                if (autoStop != null && autoStop.isChecked()) {
                    if (targetMeters > 0 && meters >= targetMeters) {
                        finish(activity, "已跑满目标距离", meters, elapsed);
                    } else if (limitSeconds > 0 && elapsed >= limitSeconds) {
                        finish(activity, "已跑满目标时长", meters, elapsed);
                    }
                }
            } else {
                if (lastEnabled && !historyRecorded) {
                    record(activity, active);
                    historyRecorded = true;
                }
                lastEnabled = false;
                if (panel != null) panel.setText("开始模拟后这里显示实时进度。");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String summary(double meters, double elapsed, double mps, double targetMeters, double limitSeconds) {
        StringBuilder text = new StringBuilder();
        text.append(String.format(Locale.CHINA, "已跑 %.2f km · %s", meters / 1000.0, clock(elapsed)));
        text.append(String.format(Locale.CHINA, " · %.1f m/s", mps));
        double remain = 0;
        if (targetMeters > 0) remain = Math.max(0, (targetMeters - meters) / Math.max(0.1, mps));
        else if (limitSeconds > 0) remain = Math.max(0, limitSeconds - elapsed);
        if (remain > 0) text.append(" · 还需 ").append(clock(remain));
        return text.toString();
    }

    private static String clock(double seconds) {
        int total = (int) Math.max(0, seconds);
        return String.format(Locale.CHINA, "%d:%02d", total / 60, total % 60);
    }

    private static void finish(Activity activity, String reason, double meters, double elapsed) {
        historyRecorded = false;
        call(activity, "stopSpoof");
        Toast.makeText(activity, reason, Toast.LENGTH_LONG).show();
        if (panel != null) panel.setText(String.format(Locale.CHINA,
                "已自动停止 · 共 %.2f km · %s", meters / 1000.0, clock(elapsed)));
    }

    // ---------------------------------------------------------------- 成绩历史

    private static void record(Activity activity, Object active) {
        try {
            double speedKmh = num(active, "speedKmh", 0);
            long startTime = numLong(active, "startTime");
            double elapsed = startTime > 0 ? (System.currentTimeMillis() - startTime) / 1000.0 : 0;
            if (elapsed < 30) return;
            double meters = speedKmh / 3.6 * elapsed;
            JSONObject item = new JSONObject();
            item.put("t", System.currentTimeMillis());
            item.put("m", Math.round(meters));
            item.put("s", Math.round(elapsed));
            item.put("v", speedKmh);
            item.put("c", num(active, "cadenceSpm", 0));
            JSONArray history = history(activity);
            JSONArray next = new JSONArray();
            next.put(item);
            for (int i = 0; i < history.length() && i < 29; i++) next.put(history.get(i));
            prefs(activity).edit().putString("history", next.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray history(Activity activity) {
        try {
            return new JSONArray(prefs(activity).getString("history", "[]"));
        } catch (Throwable error) {
            return new JSONArray();
        }
    }

    private static void showHistory(final Activity activity) {
        JSONArray items = history(activity);
        StringBuilder text = new StringBuilder();
        if (items.length() == 0) text.append("还没有记录。跑一次回来就有了。");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            long time = item.optLong("t");
            double meters = item.optDouble("m");
            double seconds = item.optDouble("s");
            double speed = item.optDouble("v");
            double cadence = item.optDouble("c");
            text.append(String.format(Locale.CHINA, "%s  %.2f km / %s / %.1f m/s / 步频 %.0f\n",
                    clockText(time), meters / 1000.0, clock(seconds), speed / 3.6, cadence));
        }
        new AlertDialog.Builder(activity)
                .setTitle("成绩历史")
                .setMessage(text.toString())
                .setPositiveButton("关闭", null)
                .setNeutralButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        prefs(activity).edit().remove("history").apply();
                    }
                })
                .show();
    }

    private static String clockText(long millis) {
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
        return format.format(new java.util.Date(millis));
    }

    // ---------------------------------------------------------------- 路线预设

    private static void showPresets(final Activity activity) {
        final JSONArray presets = presets(activity);
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < presets.length(); i++) {
            JSONObject item = presets.optJSONObject(i);
            if (item != null) names.add(item.optString("name"));
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("路线预设")
                .setNegativeButton("关闭", null)
                .setPositiveButton("保存当前", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        askName(activity);
                    }
                });
        if (!names.isEmpty()) {
            builder.setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface dialog, int which) {
                    loadPreset(activity, which);
                }
            });
        }
        builder.show();
    }

    private static void askName(final Activity activity) {
        final EditText input = new EditText(activity);
        input.setHint("预设名称，例如 操场A");
        input.setText("操场A");
        new AlertDialog.Builder(activity)
                .setTitle("保存为预设")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        savePreset(activity, input.getText().toString().trim());
                    }
                })
                .show();
    }

    private static JSONArray presets(Activity activity) {
        try {
            return new JSONArray(prefs(activity).getString("presets", "[]"));
        } catch (Throwable error) {
            return new JSONArray();
        }
    }

    private static void savePreset(Activity activity, String name) {
        Object cfg = cfg(activity);
        if (cfg == null || name.isEmpty()) return;
        try {
            Method toJson = cfg.getClass().getMethod("toJson");
            toJson.setAccessible(true);
            String json = (String) toJson.invoke(cfg);
            JSONArray current = presets(activity);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("name", name);
            item.put("json", json);
            next.put(item);
            for (int i = 0; i < current.length() && i < 19; i++) {
                JSONObject old = current.optJSONObject(i);
                if (old != null && name.equals(old.optString("name"))) continue;
                next.put(old);
            }
            prefs(activity).edit().putString("presets", next.toString()).apply();
            Toast.makeText(activity, "已保存：" + name, Toast.LENGTH_SHORT).show();
        } catch (Throwable error) {
            Toast.makeText(activity, "保存失败", Toast.LENGTH_SHORT).show();
        }
    }

    private static void loadPreset(Activity activity, int index) {
        JSONArray presets = presets(activity);
        JSONObject item = presets.optJSONObject(index);
        if (item == null) return;
        try {
            String json = item.optString("json");
            Class<?> configType = Class.forName("com.wandertrace.Config");
            Method fromJson = configType.getMethod("fromJson", String.class);
            fromJson.setAccessible(true);
            Object parsed = fromJson.invoke(null, json);
            Object cfg = cfg(activity);
            if (cfg == null || parsed == null) return;
            copyFields(parsed, cfg);
            setField(cfg, "enabled", false);
            call(activity, "saveDraft");
            call(activity, "fill");
            Toast.makeText(activity, "已载入：" + item.optString("name"), Toast.LENGTH_SHORT).show();
        } catch (Throwable error) {
            Toast.makeText(activity, "载入失败", Toast.LENGTH_SHORT).show();
        }
    }

    private static void copyFields(Object source, Object target) {
        Class<?> type = source.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (java.lang.reflect.Modifier.isFinal(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(source);
                    if (value instanceof double[][]) value = copy((double[][]) value);
                    field.set(target, value);
                } catch (Throwable ignored) {
                }
            }
            type = type.getSuperclass();
        }
    }

    // ---------------------------------------------------------------- 白名单

    private static final List<String> appLabels = new ArrayList<>();
    private static final List<Integer> appUids = new ArrayList<>();

    private static String whitelistRaw(Activity activity) {
        return prefs(activity).getString("whitelist", "");
    }

    private static void refreshWhitelistLabel(Activity activity) {
        if (whitelistButton == null) return;
        String raw = whitelistRaw(activity);
        if (raw.isEmpty()) {
            whitelistButton.setText("选择 App（当前：全部）");
        } else {
            whitelistButton.setText("选择 App（已选 " + raw.split(",").length + " 个）");
        }
    }

    private static void loadAppList(Activity activity) {
        appLabels.clear();
        appUids.clear();
        try {
            android.content.pm.PackageManager pm = activity.getPackageManager();
            String self = activity.getPackageName();
            List<android.content.pm.ApplicationInfo> all = pm.getInstalledApplications(0);
            for (android.content.pm.ApplicationInfo info : all) {
                if (info.packageName.equals(self)) continue;
                boolean launchable = pm.getLaunchIntentForPackage(info.packageName) != null;
                boolean user = (info.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0;
                if (!launchable && !user) continue;
                CharSequence label;
                try {
                    label = pm.getApplicationLabel(info);
                } catch (Throwable error) {
                    label = info.packageName;
                }
                appLabels.add(label + "  (" + info.packageName + ")");
                appUids.add(info.uid);
            }
        } catch (Throwable ignored) {
        }
        if (appLabels.size() < 4) {
            appLabels.clear();
            appUids.clear();
            String list = readRoot("/data/system/packages.list");
            for (String line : list.split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) continue;
                try {
                    int uid = Integer.parseInt(parts[1]);
                    if (uid >= 10000) continue;
                    appLabels.add(parts[0]);
                    appUids.add(uid);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void showWhitelist(final Activity activity) {
        loadAppList(activity);
        if (appLabels.isEmpty()) {
            Toast.makeText(activity, "读不到应用列表", Toast.LENGTH_SHORT).show();
            return;
        }
        final String raw = whitelistRaw(activity);
        final boolean[] checked = new boolean[appLabels.size()];
        for (int i = 0; i < appLabels.size(); i++) {
            checked[i] = raw.contains(String.valueOf(appUids.get(i)));
        }

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 12);
        box.setPadding(pad, dp(activity, 4), pad, 0);

        final EditText search = new EditText(activity);
        search.setHint("搜索应用名或包名");
        search.setSingleLine(true);
        styleField(activity, search);
        box.addView(search);

        final ListView list = new ListView(activity);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        list.setDividerHeight(0);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 340));
        listParams.topMargin = dp(activity, 8);
        list.setLayoutParams(listParams);
        box.addView(list);

        final List<Integer> visible = new ArrayList<>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(activity,
                android.R.layout.simple_list_item_multiple_choice, new ArrayList<String>());
        list.setAdapter(adapter);

        final Runnable rebuild = new Runnable() {
            public void run() {
                String query = search.getText().toString().trim().toLowerCase(Locale.CHINA);
                visible.clear();
                adapter.clear();
                for (int i = 0; i < appLabels.size(); i++) {
                    String label = appLabels.get(i);
                    if (!query.isEmpty() && !label.toLowerCase(Locale.CHINA).contains(query)) continue;
                    visible.add(i);
                    adapter.add(label);
                }
                adapter.notifyDataSetChanged();
                for (int i = 0; i < visible.size(); i++) {
                    list.setItemChecked(i, checked[visible.get(i)]);
                }
            }
        };
        rebuild.run();

        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(android.text.Editable s) { rebuild.run(); }
        });

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= visible.size()) return;
                int index = visible.get(position);
                checked[index] = !checked[index];
                list.setItemChecked(position, checked[index]);
            }
        });

        new AlertDialog.Builder(activity)
                .setTitle("只给勾选的 App 下发步频")
                .setView(box)
                .setNegativeButton("取消", null)
                .setNeutralButton("全部", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        prefs(activity).edit().putString("whitelist", "").apply();
                        refreshWhitelistLabel(activity);
                        pushWhitelist(activity);
                    }
                })
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        StringBuilder value = new StringBuilder();
                        for (int i = 0; i < checked.length; i++) {
                            if (!checked[i]) continue;
                            if (value.length() > 0) value.append(',');
                            value.append(appUids.get(i));
                        }
                        prefs(activity).edit().putString("whitelist", value.toString()).apply();
                        refreshWhitelistLabel(activity);
                        pushWhitelist(activity);
                    }
                })
                .show();
    }

    /** 把勾选的 uid 写到模块目录，原生层每 2 秒读一次；空列表则删除文件恢复全局。 */
    private static void pushWhitelist(final Activity activity) {
        final String raw = whitelistRaw(activity);
        new Thread(new Runnable() {
            public void run() {
                Process process = null;
                try {
                    if (raw.isEmpty()) {
                        process = new ProcessBuilder(new String[]{"su", "-c",
                                "rm -f /data/misc/wandertrace/whitelist.txt"}).redirectErrorStream(true).start();
                    } else {
                        process = new ProcessBuilder(new String[]{"su", "-c",
                                "cat > /data/misc/wandertrace/whitelist.txt"}).redirectErrorStream(true).start();
                        java.io.OutputStream out = process.getOutputStream();
                        for (String uid : raw.split(",")) out.write((uid + "\n").getBytes());
                        out.flush();
                        out.close();
                    }
                    process.waitFor();
                } catch (Throwable ignored) {
                } finally {
                    if (process != null) try { process.destroy(); } catch (Throwable ignored) {}
                }
            }
        }).start();
    }

    // ---------------------------------------------------------------- 配置导入导出

    private static void exportConfig(Activity activity) {
        Object cfg = cfg(activity);
        if (cfg == null) return;
        try {
            Method toJson = cfg.getClass().getMethod("toJson");
            toJson.setAccessible(true);
            String json = (String) toJson.invoke(cfg);
            ClipboardManager manager = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            manager.setPrimaryClip(ClipData.newPlainText("游迹配置", json));
            Toast.makeText(activity, "配置已复制到剪贴板", Toast.LENGTH_SHORT).show();
        } catch (Throwable error) {
            Toast.makeText(activity, "导出失败", Toast.LENGTH_SHORT).show();
        }
    }

    private static void importConfig(final Activity activity) {
        final EditText input = new EditText(activity);
        input.setHint("粘贴配置 JSON");
        input.setMinLines(3);
        new AlertDialog.Builder(activity)
                .setTitle("导入配置")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        applyImported(activity, input.getText().toString().trim());
                    }
                })
                .show();
    }

    private static void applyImported(Activity activity, String json) {
        try {
            Class<?> configType = Class.forName("com.wandertrace.Config");
            Method fromJson = configType.getMethod("fromJson", String.class);
            fromJson.setAccessible(true);
            Object parsed = fromJson.invoke(null, json);
            Object cfg = cfg(activity);
            if (parsed == null || cfg == null) return;
            copyFields(parsed, cfg);
            setField(cfg, "enabled", false);
            originalPoints = null;
            call(activity, "saveDraft");
            call(activity, "fill");
            Toast.makeText(activity, "配置已导入", Toast.LENGTH_SHORT).show();
        } catch (Throwable error) {
            Toast.makeText(activity, "配置格式不对", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- 模块自检

    private static void applySelfCheck(final Activity activity) {
        new Thread(new Runnable() {
            public void run() {
                final String message = check(activity);
                if (message == null) return;
                activity.runOnUiThread(new Runnable() {
                    public void run() {
                        if (selfCheck == null) return;
                        selfCheck.setText(message);
                        selfCheck.setTextColor(Color.parseColor("#c0392b"));
                        selfCheck.setVisibility(View.VISIBLE);
                    }
                });
            }
        }).start();
    }

    private static String check(Activity activity) {
        try {
            String status = readRoot("/data/misc/wandertrace/status.json");
            if (status == null || status.isEmpty()) return "读不到模块状态：请确认 ROOT 已授权、模块已启用。";
            JSONObject root = new JSONObject(status);
            int moduleCode = root.optInt("moduleVersionCode", -1);
            int appCode = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionCode;
            if (moduleCode < 0) return null;
            if (moduleCode < appCode) {
                return String.format(Locale.CHINA,
                        "模块还是旧版本（模块 %d / 应用 %d）→ 请重启一次手机或 LSPosed「重启系统」，否则原生层改动不生效。",
                        moduleCode, appCode);
            }
            return null;
        } catch (Throwable error) {
            return null;
        }
    }

    private static String readRoot(String path) {
        StringBuilder text = new StringBuilder(4096);
        Process process = null;
        try {
            process = new ProcessBuilder(new String[]{"su", "-c", "cat " + path})
                    .redirectErrorStream(true).start();
            InputStream stream = process.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream));
            String line;
            while ((line = reader.readLine()) != null) text.append(line).append('\n');
            process.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (process != null) try { process.destroy(); } catch (Throwable ignored) {}
        }
        return text.toString();
    }
}
