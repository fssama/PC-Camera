package org.pccamera.source;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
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
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.Locale;

public final class MainActivity extends Activity implements Connection.Listener, CaptureCamera.Listener {
    private static final int CAMERA_PERMISSION = 20;
    private static final int TEXT = 0xFFEBF1F4;
    private static final int MUTED = 0xFFA8BCC7;
    private static final int ACCENT = 0xFF68E7C2;
    private EditText address, code;
    private Spinner lens;
    private Button connect;
    private TextView status;
    private ImageView preview;
    private Connection link;
    private CaptureCamera camera;
    private volatile int angle;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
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
        add(content, text("在电脑端启动连接，再输入本机地址和配对码。", 14, MUTED), 8);
        add(content, text("电脑端地址", 13, MUTED), 20);
        address = field("192.168.x.x", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 15);
        address.setSingleLine(true);
        add(content, address, 5);
        add(content, text("配对码", 13, MUTED), 11);
        code = field("输入电脑端显示的配对码", InputType.TYPE_CLASS_TEXT |
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 48);
        code.setSingleLine(true);
        add(content, code, 5);
        lens = new Spinner(this, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
            new String[]{"后置镜头", "前置镜头"});
        lens.setAdapter(adapter);
        lens.setMinimumHeight(dp(46));
        add(content, lens, 7);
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
    }

    private void begin() {
        String host = address.getText().toString().trim();
        String pair = code.getText().toString().replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (!ipv4(host)) { status.setText("请输入电脑端显示的 IPv4 地址。"); return; }
        if (!pair.matches("[0-9A-F]{24}")) { status.setText("配对码应为电脑端显示的 6 组字符。"); return; }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }

        InputMethodManager keyboard = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(code.getWindowToken(), 0);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        address.setEnabled(false);
        code.setEnabled(false);
        lens.setEnabled(false);
        connect.setText("停止共享");
        status.setText("正在加密配对…");
        link = new Connection(host, pair, this);
        link.start();
    }

    private static boolean ipv4(String text) {
        if (!text.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String octet : text.split("\\."))
            if (Integer.parseInt(octet) > 255) return false;
        return true;
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) begin();
        else status.setText("相机权限未开启。");
    }

    @Override public void connected(Connection source) {
        runOnUiThread(() -> {
            if (link != source) return;
            status.setText("配对成功，正在启动相机…");
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            camera = new CaptureCamera(manager, source, () -> angle, this);
            camera.start(lens.getSelectedItemPosition() == 1);
        });
    }

    @Override public void requestPhoto(Connection source, int id) {
        runOnUiThread(() -> {
            if (link != source) return;
            if (camera == null) source.photoError(id);
            else camera.capture(id);
        });
    }

    @Override public void disconnected(Connection source, String message) {
        runOnUiThread(() -> { if (link == source) disconnect(message); });
    }

    @Override public void ready(CaptureCamera source) {
        runOnUiThread(() -> {
            if (camera == source) status.setText("正在共享 · 可以在电脑端拍照");
        });
    }

    @Override public void preview(CaptureCamera source, byte[] jpeg, int turns) {
        Bitmap decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (decoded == null) return;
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
        });
    }

    @Override public void problem(CaptureCamera source, String message) {
        runOnUiThread(() -> { if (camera == source) disconnect(message); });
    }

    private void disconnect(String message) {
        CaptureCamera oldCamera = camera;
        Connection oldLink = link;
        camera = null;
        link = null;
        if (oldLink != null) oldLink.close();
        if (oldCamera != null) oldCamera.close();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        address.setEnabled(true);
        code.setEnabled(true);
        lens.setEnabled(true);
        connect.setText("连接并共享画面");
        preview.setImageDrawable(null);
        status.setText(message);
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
