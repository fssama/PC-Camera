package org.pccamera.source;

import android.annotation.SuppressLint;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

final class CaptureCamera implements AutoCloseable {
    private final CameraManager manager;
    private final Connection link;
    private final IntSupplier displayAngle;
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("pc-camera-capture");
    private final Handler handler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader preview;
    private ImageReader still;
    private int sensorAngle;
    private boolean front;
    private boolean continuousFocus;
    private int pending;
    private int photoAngle;
    private long exposureTime;
    private long lastLocalPreview;
    private byte[] yuv;

    interface Listener {
        void ready(CaptureCamera source);
        void preview(CaptureCamera source, byte[] jpeg, int turns);
        void problem(CaptureCamera source, String message);
    }

    CaptureCamera(CameraManager manager, Connection link, IntSupplier angle, Listener listener) {
        this.manager = manager;
        this.link = link;
        this.displayAngle = angle;
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void start(boolean useFront) { handler.post(() -> open(useFront)); }

    @SuppressLint("MissingPermission")
    private void open(boolean useFront) {
        if (closed.get()) return;
        try {
            int facing = useFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                front = useFront;
                Integer orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                sensorAngle = orientation == null ? 0 : orientation;
                int[] modes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                continuousFocus = modes != null && Arrays.stream(modes)
                    .anyMatch(mode -> mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
                if (yuvSizes == null || jpegSizes == null) continue;
                Size liveSize = Arrays.stream(yuvSizes)
                    .filter(size -> area(size) <= 1_500_000 && size.getWidth() % 2 == 0 && size.getHeight() % 2 == 0)
                    .min(Comparator.comparingLong(size -> Math.abs(area(size) - 307200L))).orElse(null);
                Size[] photos = Arrays.stream(jpegSizes).filter(size -> area(size) <= 24_000_000L)
                    .sorted(Comparator.comparingLong(CaptureCamera::area).reversed()).toArray(Size[]::new);
                if (liveSize == null || photos.length == 0) continue;
                List<Size> choices = new ArrayList<>();
                choices.add(photos[0]);
                for (long limit : new long[]{8_000_000, 2_100_000}) {
                    for (Size candidate : photos) {
                        if (area(candidate) <= limit) {
                            if (!choices.contains(candidate)) choices.add(candidate);
                            break;
                        }
                    }
                }
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice opened) {
                        if (closed.get()) { opened.close(); return; }
                        device = opened;
                        configure(liveSize, choices, 0);
                    }

                    @Override public void onDisconnected(CameraDevice camera) {
                        camera.close();
                        report("相机已断开。");
                    }

                    @Override public void onError(CameraDevice camera, int error) {
                        camera.close();
                        report("无法打开相机。请关闭占用相机的应用后重试。");
                    }
                }, handler);
                return;
            }
            report("未找到所选镜头，试试切换另一面。");
        } catch (CameraAccessException | SecurityException error) {
            report("无法打开相机。请检查相机权限和系统相机开关。");
        }
    }

    private static long area(Size size) { return (long) size.getWidth() * size.getHeight(); }

    private void configure(Size liveSize, List<Size> choices, int index) {
        if (closed.get()) return;
        if (index == choices.size()) {
            report("此设备无法同时开启预览和静态拍照。");
            return;
        }
        if (preview != null) preview.close();
        if (still != null) still.close();
        Size photo = choices.get(index);
        try {
            preview = ImageReader.newInstance(liveSize.getWidth(), liveSize.getHeight(), ImageFormat.YUV_420_888, 3);
            still = ImageReader.newInstance(photo.getWidth(), photo.getHeight(), ImageFormat.JPEG, 2);
            preview.setOnImageAvailableListener(this::sendPreview, handler);
            still.setOnImageAvailableListener(this::sendPhoto, handler);
            device.createCaptureSession(Arrays.asList(preview.getSurface(), still.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession configured) {
                        if (closed.get()) { configured.close(); return; }
                        session = configured;
                        try {
                            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            request.addTarget(preview.getSurface());
                            focus(request);
                            configured.setRepeatingRequest(request.build(), null, handler);
                            listener.ready(CaptureCamera.this);
                        } catch (CameraAccessException | IllegalStateException error) {
                            configured.close();
                            report("无法启动预览。");
                        }
                    }

                    @Override public void onConfigureFailed(CameraCaptureSession failed) {
                        failed.close();
                        configure(liveSize, choices, index + 1);
                    }
                }, handler);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            configure(liveSize, choices, index + 1);
        }
    }

    void capture(int id) {
        if (closed.get() || !handler.post(() -> takePhoto(id))) link.photoError(id);
    }

    private void focus(CaptureRequest.Builder request) {
        if (continuousFocus) request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
    }

    private void takePhoto(int id) {
        if (closed.get() || session == null || pending != 0) { link.photoError(id); return; }
        pending = id;
        photoAngle = turns();
        exposureTime = 0;
        try {
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(still.getSurface());
            request.set(CaptureRequest.JPEG_ORIENTATION, 0);
            request.set(CaptureRequest.JPEG_QUALITY, (byte) 96);
            focus(request);
            session.capture(request.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession source, CaptureRequest req, long timestamp, long frame) {
                    if (pending == id) exposureTime = timestamp;
                }

                @Override public void onCaptureFailed(CameraCaptureSession source, CaptureRequest req, CaptureFailure failure) {
                    failPhoto(id);
                }
            }, handler);
            handler.postDelayed(() -> failPhoto(id), 6200);
        } catch (CameraAccessException | IllegalStateException error) {
            failPhoto(id);
        }
    }

    private void failPhoto(int id) {
        if (pending == id) {
            pending = 0;
            link.photoError(id);
        }
    }

    private void sendPhoto(ImageReader reader) {
        try (Image image = reader.acquireNextImage()) {
            if (closed.get() || image == null || pending == 0 ||
                (exposureTime != 0 && image.getTimestamp() != exposureTime)) return;
            int id = pending;
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            if (buffer.remaining() == 0 || buffer.remaining() > 16 * 1024 * 1024) {
                failPhoto(id);
                return;
            }
            byte[] jpeg = new byte[buffer.remaining()];
            buffer.get(jpeg);
            byte[] pixels = PixelJpeg.withoutMetadata(jpeg);
            if (pixels == null) {
                failPhoto(id);
                return;
            }
            pending = 0;
            link.photo(id, photoAngle, pixels);
        } catch (IllegalStateException ignored) { }
    }

    private int turns() {
        int angle = displayAngle.getAsInt();
        return ((sensorAngle + (front ? angle : -angle) + 360) % 360) / 90;
    }

    private void sendPreview(ImageReader reader) {
        boolean reserved = false;
        try (Image image = reader.acquireLatestImage()) {
            if (closed.get() || image == null) return;
            reserved = link.reservePreview();
            if (!reserved) return;

            int width = image.getWidth();
            int height = image.getHeight();
            int length = width * height * 3 / 2;
            if (yuv == null || yuv.length != length) yuv = new byte[length];
            Image.Plane[] planes = image.getPlanes();
            Image.Plane luma = planes[0];
            ByteBuffer y = luma.getBuffer();
            int yStart = y.position();
            for (int row = 0; row < height; row++) {
                int source = yStart + row * luma.getRowStride();
                y.position(source);
                y.get(yuv, row * width, width);
            }
            ByteBuffer u = planes[1].getBuffer();
            ByteBuffer v = planes[2].getBuffer();
            int uStart = u.position(), vStart = v.position();
            int uv = width * height;
            for (int row = 0; row < height / 2; row++) {
                int uRow = uStart + row * planes[1].getRowStride();
                int vRow = vStart + row * planes[2].getRowStride();
                for (int col = 0; col < width / 2; col++) {
                    yuv[uv++] = v.get(vRow + col * planes[2].getPixelStride());
                    yuv[uv++] = u.get(uRow + col * planes[1].getPixelStride());
                }
            }

            ByteArrayOutputStream jpeg = new ByteArrayOutputStream(40_000);
            if (!new YuvImage(yuv, ImageFormat.NV21, width, height, null)
                .compressToJpeg(new Rect(0, 0, width, height), 76, jpeg)) return;
            byte[] data = jpeg.toByteArray();
            if (data.length > 512 * 1024) return;
            int rotation = turns();
            link.preview(rotation, data);
            reserved = false;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastLocalPreview >= 190) {
                lastLocalPreview = now;
                listener.preview(this, data, rotation);
            }
        } catch (IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
        } finally {
            if (reserved) link.cancelPreview();
        }
    }

    private void report(String message) {
        if (!closed.get()) listener.problem(this, message);
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        handler.post(() -> {
            if (session != null) session.close();
            if (device != null) device.close();
            if (preview != null) preview.close();
            if (still != null) still.close();
            thread.quitSafely();
        });
    }
}
