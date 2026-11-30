package org.pccamera.source;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.hardware.camera2.CameraAccessException;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity implements Connection.Listener, CaptureCamera.Listener {
    private static final int CAMERA_PERMISSION = 20;
    private static final int TEXT = 0xFFEBF1F4;
    private static final int MUTED = 0xFFA8BCC7;
    private static final int ACCENT = 0xFF68E7C2;
    private EditText address;
    private Spinner lens;
    private Button connect, forgetTrust;
    private TextView status;
    private ImageView preview;
    private Connection link;
    private CaptureCamera camera;
    private SharedPreferences preferences;
    private List<CameraLenses> lenses = Collections.emptyList();
    private boolean connected, releasingCamera;
    private final ExecutorService localPreview = Executors.newSingleThreadExecutor();
    private final AtomicBoolean previewBusy = new AtomicBoolean();
    private volatile int angle;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        preferences = getSharedPreferences("lan-connection", MODE_PRIVATE);
        updateAngle();
        getWindow().setStatusBarColor(0xFF111922);
        getWindow().setNavigationBarColor(0xFF111922);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF111922);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(19), dp(22), dp(24));
        scroll.addView(content);
        if (Build.VERSION.SDK_INT >= 30) scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 35) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });

        TextView title = text("局域网相机", 26, TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        content.addView(title);
        add(content, text("先在电脑端启动连接，再输入地址。电脑端点「允许连接」后才会共享画面。", 14, MUTED), 8);
        add(content, text("电脑端地址", 13, MUTED), 20);
        address = field("192.168.x.x", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 15);
        address.setSingleLine(true);
        address.setText(preferences.getString("last-address", ""));
        add(content, address, 5);
        add(content, text("镜头", 13, MUTED), 11);
        lens = new Spinner(this, Spinner.MODE_DROPDOWN);
        lens.setMinimumHeight(dp(46));
        lens.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (connected) switchCamera();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        add(content, lens, 5);
        connect = new Button(this);
        connect.setText("连接并共享画面");
        connect.setTextColor(0xFF102820);
        connect.setTypeface(null, android.graphics.Typeface.BOLD);
        connect.setBackground(shape(ACCENT, 8));
        connect.setMinimumHeight(dp(49));
        connect.setOnClickListener(view -> {
            if (link != null) disconnect("已停止共享。");
            else begin();
        });
        add(content, connect, 9);
        forgetTrust = new Button(this);
        forgetTrust.setText("重置信任");
        forgetTrust.setVisibility(View.GONE);
        forgetTrust.setOnClickListener(view -> {
            String host = ipv4(address.getText().toString().trim());
            if (host == null) { status.setText("请输入要重置信任的电脑地址。"); return; }
            new android.app.AlertDialog.Builder(this).setTitle("重置电脑信任")
                .setMessage("确认 " + host + " 是你的电脑后，再重新建立信任。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重置", (dialog, button) -> {
                    preferences.edit().remove("fingerprint:" + host).apply();
                    forgetTrust.setVisibility(View.GONE);
                    status.setText("信任已重置，可以重新连接。");
                }).show();
        });
        add(content, forgetTrust, 4);

        status = text("未连接。退出此页面会停止共享。", 14, MUTED);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, status, 13);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("共享画面");
        preview.setBackground(shape(0xFF080E14, 8));
        LinearLayout.LayoutParams box = new LinearLayout.LayoutParams(-1, dp(225));
        box.topMargin = dp(10);
        content.addView(preview, box);
        setContentView(scroll);
        refreshLenses();
    }

    private void refreshLenses() {
        int selection = lens.getSelectedItemPosition();
        try {
            lenses = CameraLenses.list((CameraManager) getSystemService(Context.CAMERA_SERVICE));
        } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
            lenses = Collections.emptyList();
        }
        lens.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, lenses));
        if (selection >= 0 && selection < lenses.size()) lens.setSelection(selection);
    }

    private void begin() {
        String host = ipv4(address.getText().toString().trim());
        if (host == null) { status.setText("请输入电脑端显示的 IPv4 地址。"); return; }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        if (lenses.isEmpty()) refreshLenses();
        if (lens.getSelectedItem() == null) { status.setText("系统未开放可用镜头。"); return; }

        InputMethodManager keyboard = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(address.getWindowToken(), 0);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        address.setEnabled(false);
        lens.setEnabled(false);
        forgetTrust.setVisibility(View.GONE);
        connect.setText("停止共享");
        status.setText("正在连接电脑…");
        preferences.edit().putString("last-address", host).apply();
        link = new Connection(host, new Connection.Fingerprints() {
            @Override public String read(String endpoint) {
                return preferences.getString("fingerprint:" + endpoint, null);
            }
            @Override public void remember(String endpoint, String fingerprint) {
                preferences.edit().putString("fingerprint:" + endpoint, fingerprint).apply();
            }
        }, this);
        link.start();
    }

    private static String ipv4(String text) {
        if (!text.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return null;
        StringBuilder canonical = new StringBuilder();
        for (String octet : text.split("\\.")) {
            int value = Integer.parseInt(octet);
            if (value > 255) return null;
            if (canonical.length() != 0) canonical.append('.');
            canonical.append(value);
        }
        return canonical.toString();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            refreshLenses();
            begin();
        }
        else status.setText("相机权限未开启。");
    }

    @Override public void waitingForApproval(Connection source) {
        runOnUiThread(() -> {
            if (link == source) status.setText("请在电脑端点击「允许连接」。");
        });
    }

    @Override public void connected(Connection source) {
        runOnUiThread(() -> {
            if (link != source) return;
            connected = true;
            List<String> labels = new ArrayList<>();
            for (CameraLenses choice : lenses) labels.add(choice.toString());
            source.lensList(labels);
            lens.setEnabled(true);
            switchCamera();
        });
    }

    private void switchCamera() {
        if (!connected || releasingCamera || link == null) return;
        status.setText("正在启动所选镜头…");
        preview.setImageDrawable(null);
        if (camera != null) {
            releaseCamera();
            return;
        }
        CameraLenses selected = (CameraLenses) lens.getSelectedItem();
        if (selected == null) return;
        link.activeLens(lens.getSelectedItemPosition());
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        camera = new CaptureCamera(manager, link, () -> angle, this);
        camera.start(selected);
    }

    private void releaseCamera() {
        CaptureCamera previous = camera;
        if (previous == null) return;
        camera = null;
        releasingCamera = true;
        previous.close(() -> runOnUiThread(() -> {
            releasingCamera = false;
            if (connected && camera == null) switchCamera();
        }));
    }

    @Override public void requestPhoto(Connection source, int id) {
        runOnUiThread(() -> {
            if (link != source) return;
            if (camera == null) source.photoError(id);
            else camera.capture(id);
        });
    }

    @Override public void selectLens(Connection source, int index) {
        runOnUiThread(() -> {
            if (link == source && connected && index >= 0 && index < lenses.size() &&
                lens.getSelectedItemPosition() != index)
                lens.setSelection(index);
        });
    }

    @Override public void disconnected(Connection source, String message) {
        runOnUiThread(() -> {
            if (link != source) return;
            disconnect(message);
            if (message.contains("重置信任")) forgetTrust.setVisibility(View.VISIBLE);
        });
    }

    @Override public void ready(CaptureCamera source, boolean fullResolution) {
        runOnUiThread(() -> {
            if (camera == source) status.setText(fullResolution
                ? "正在共享 · 可以在电脑端拍照" : "正在共享 · 这个镜头按预览尺寸拍照");
        });
    }

    @Override public void preview(CaptureCamera source, byte[] jpeg, int turns) {
        if (!previewBusy.compareAndSet(false, true)) return;
        try {
            localPreview.execute(() -> {
                Bitmap decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                if (decoded == null) { previewBusy.set(false); return; }
                Bitmap shown = decoded;
                if (turns != 0) {
                    Matrix rotation = new Matrix();
                    rotation.postRotate(turns * 90);
                    shown = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), rotation, true);
                    if (shown != decoded) decoded.recycle();
                }
                Bitmap image = shown;
                runOnUiThread(() -> {
                    if (camera == source) preview.setImageBitmap(image);
                    else image.recycle();
                    previewBusy.set(false);
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) { previewBusy.set(false); }
    }

    @Override public void problem(CaptureCamera source, String message) {
        runOnUiThread(() -> {
            if (camera == source) status.setText(message + " 可直接切换其他镜头。");
        });
    }

    private void disconnect(String message) {
        Connection oldLink = link;
        connected = false;
        link = null;
        if (oldLink != null) oldLink.close();
        releaseCamera();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        address.setEnabled(true);
        lens.setEnabled(true);
        connect.setText("连接并共享画面");
        preview.setImageDrawable(null);
        status.setText(message);
    }

    @Override protected void onDestroy() {
        localPreview.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onStop() {
        if (link != null) disconnect("已停止共享。");
        super.onStop();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        updateAngle();
    }

    @SuppressWarnings("deprecation") private void updateAngle() {
        angle = getWindowManager().getDefaultDisplay().getRotation() * 90;
    }

    private int dp(float value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private GradientDrawable shape(int color, float radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private TextView text(String text, float size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private EditText field(String hint, int type, int limit) {
        EditText input = new EditText(this);
        input.setInputType(type);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setTextSize(16);
        input.setHint(hint);
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setBackground(shape(0xFF25343D, 7));
        input.setMinimumHeight(dp(46));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        return input;
    }

    private void add(LinearLayout container, View view, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        container.addView(view, params);
    }
}
