package org.pccamera.source;

import android.annotation.SuppressLint;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Build;
import android.util.Range;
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
    private Range<Integer> fpsRange;
    private CameraLenses lens;
    private boolean opening;
    private Runnable afterClose;
    private int pending;
    private int photoAngle;
    private long exposureTime;
    private long lastLocalPreview;
    private byte[] yuv;
    private final ByteArrayOutputStream jpegBuffer = new ByteArrayOutputStream(40_000);

    interface Listener {
        void ready(CaptureCamera source, boolean fullResolution);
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

    void start(CameraLenses selected) { handler.post(() -> open(selected)); }

    @SuppressLint("MissingPermission")
    private void open(CameraLenses selected) {
        if (closed.get()) return;
        try {
            lens = selected;
            CameraCharacteristics control = manager.getCameraCharacteristics(lens.cameraId);
            CameraCharacteristics info = lens.physicalId == null ? control : manager.getCameraCharacteristics(lens.physicalId);
            front = Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(info.get(CameraCharacteristics.LENS_FACING));
            Integer orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorAngle = orientation == null ? 0 : orientation;
            int[] modes = control.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            continuousFocus = modes != null && Arrays.stream(modes)
                .anyMatch(mode -> mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            fpsRange = preferredFps(control.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] yuvSizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
            Size liveSize = yuvSizes == null ? null : Arrays.stream(yuvSizes)
                .filter(size -> area(size) <= 2_000_000 && size.getWidth() % 2 == 0 && size.getHeight() % 2 == 0)
                .min(Comparator.comparing((Size size) -> map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size) > 34_000_000)
                    .thenComparingLong(size -> Math.abs(area(size) - 307200L))).orElse(null);
            if (liveSize == null) {
                report("该镜头没有可用的预览格式，请选择其他镜头。");
                return;
            }
            List<Size> choices = photoSizes(map);
            opening = true;
            manager.openCamera(lens.cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    opening = false;
                    device = opened;
                    if (closed.get()) { opened.close(); return; }
                    configure(liveSize, choices, 0);
                }

                @Override public void onDisconnected(CameraDevice camera) {
                    opening = false;
                    camera.close();
                    report("相机已断开。");
                }

                @Override public void onError(CameraDevice camera, int error) {
                    opening = false;
                    camera.close();
                    report("无法打开所选镜头。请关闭占用相机的应用后重试。");
                }

                @Override public void onClosed(CameraDevice camera) {
                    if (device == camera) device = null;
                    if (closed.get() && afterClose != null) finishClose();
                }
            }, handler);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException error) {
            opening = false;
            report("无法打开相机。请检查相机权限和系统相机开关。");
        }
    }

    private static long area(Size size) { return (long) size.getWidth() * size.getHeight(); }

    private static Range<Integer> preferredFps(Range<Integer>[] choices) {
        if (choices == null) return null;
        return Arrays.stream(choices).filter(range -> range.getLower() <= 30)
            .min(Comparator.comparingInt((Range<Integer> range) -> Math.abs(range.getUpper() - 30))
                .thenComparing(Comparator.comparingInt((Range<Integer> range) -> range.getLower()).reversed()))
            .orElse(null);
    }

    private static List<Size> photoSizes(StreamConfigurationMap map) {
        Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
        List<Size> choices = new ArrayList<>();
        if (jpegSizes == null) return choices;
        Size[] photos = Arrays.stream(jpegSizes).filter(size -> area(size) <= 24_000_000L)
            .sorted(Comparator.comparingLong(CaptureCamera::area).reversed()).toArray(Size[]::new);
        Arrays.stream(photos).filter(size -> map.getOutputMinFrameDuration(ImageFormat.JPEG, size) <= 34_000_000)
            .findFirst().ifPresent(choices::add);
        for (long limit : new long[]{24_000_000, 8_000_000, 2_100_000}) {
            Arrays.stream(photos).filter(size -> area(size) <= limit).findFirst().ifPresent(size -> {
                if (!choices.contains(size)) choices.add(size);
            });
        }
        return choices;
    }

    private void configure(Size liveSize, List<Size> choices, int index) {
        if (closed.get()) return;
        if (index > choices.size()) {
            report("系统无法启动所选镜头。请从列表选择其他镜头。");
            return;
        }
        if (preview != null) preview.close();
        if (still != null) still.close();
        still = null;
        try {
            preview = ImageReader.newInstance(liveSize.getWidth(), liveSize.getHeight(), ImageFormat.YUV_420_888, 3);
            preview.setOnImageAvailableListener(this::sendPreview, handler);
            List<android.view.Surface> surfaces = new ArrayList<>();
            surfaces.add(preview.getSurface());
            if (index < choices.size()) {
                Size photo = choices.get(index);
                still = ImageReader.newInstance(photo.getWidth(), photo.getHeight(), ImageFormat.JPEG, 2);
                still.setOnImageAvailableListener(this::sendPhoto, handler);
                surfaces.add(still.getSurface());
            }
            CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession configured) {
                        if (closed.get()) { configured.close(); return; }
                        session = configured;
                        try {
                            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            request.addTarget(preview.getSurface());
                            cameraSettings(request);
                            if (fpsRange != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                            try {
                                configured.setRepeatingRequest(request.build(), null, handler);
                            } catch (IllegalArgumentException unsupportedFps) {
                                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, null);
                                configured.setRepeatingRequest(request.build(), null, handler);
                            }
                            listener.ready(CaptureCamera.this, still != null);
                        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
                            configured.close();
                            session = null;
                            configure(liveSize, choices, index + 1);
                        }
                    }

                    @Override public void onConfigureFailed(CameraCaptureSession failed) {
                        failed.close();
                        configure(liveSize, choices, index + 1);
                    }
                };
            if (Build.VERSION.SDK_INT >= 28 && lens.physicalId != null) {
                List<OutputConfiguration> outputs = new ArrayList<>();
                for (android.view.Surface surface : surfaces) {
                    OutputConfiguration output = new OutputConfiguration(surface);
                    output.setPhysicalCameraId(lens.physicalId);
                    outputs.add(output);
                }
                device.createCaptureSession(new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, handler::post, callback));
            } else {
                device.createCaptureSession(surfaces, callback, handler);
            }
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            configure(liveSize, choices, index + 1);
        }
    }

    void capture(int id) {
        if (closed.get() || !handler.post(() -> takePhoto(id))) link.photoError(id);
    }

    private void cameraSettings(CaptureRequest.Builder request) {
        if (continuousFocus) request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        if (Build.VERSION.SDK_INT >= 30 && lens.zoom != 1f)
            request.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens.zoom);
    }

    private void takePhoto(int id) {
        if (closed.get() || session == null || pending != 0) { link.photoError(id); return; }
        pending = id;
        photoAngle = turns();
        exposureTime = 0;
        handler.postDelayed(() -> failPhoto(id), 6200);
        if (still == null) return;
        try {
            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            request.addTarget(still.getSurface());
            request.set(CaptureRequest.JPEG_ORIENTATION, 0);
            request.set(CaptureRequest.JPEG_QUALITY, (byte) 96);
            cameraSettings(request);
            session.capture(request.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession source, CaptureRequest req, long timestamp, long frame) {
                    if (pending == id) exposureTime = timestamp;
                }

                @Override public void onCaptureFailed(CameraCaptureSession source, CaptureRequest req, CaptureFailure failure) {
                    failPhoto(id);
                }
            }, handler);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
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
            int snapshot = still == null ? pending : 0;
            if (!reserved && snapshot == 0) return;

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
            int uStride = planes[1].getRowStride(), vStride = planes[2].getRowStride();
            int uStep = planes[1].getPixelStride(), vStep = planes[2].getPixelStride();
            int uv = width * height;
            for (int row = 0; row < height / 2; row++) {
                int uRow = uStart + row * uStride;
                int vRow = vStart + row * vStride;
                for (int col = 0; col < width / 2; col++) {
                    yuv[uv++] = v.get(vRow + col * vStep);
                    yuv[uv++] = u.get(uRow + col * uStep);
                }
            }

            YuvImage frame = new YuvImage(yuv, ImageFormat.NV21, width, height, null);
            if (snapshot != 0) {
                byte[] taken = encode(frame, 96);
                if (taken == null) failPhoto(snapshot);
                else { pending = 0; link.photo(snapshot, photoAngle, taken); }
            }
            if (!reserved) return;
            byte[] data = encode(frame, 76);
            if (data == null || data.length > 512 * 1024) return;
            int rotation = turns();
            link.preview(rotation, data);
            reserved = false;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastLocalPreview >= 64) {
                lastLocalPreview = now;
                listener.preview(this, data, rotation);
            }
        } catch (IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException ignored) {
        } finally {
            if (reserved) link.cancelPreview();
        }
    }

    private byte[] encode(YuvImage frame, int quality) {
        jpegBuffer.reset();
        if (!frame.compressToJpeg(new Rect(0, 0, frame.getWidth(), frame.getHeight()), quality, jpegBuffer))
            return null;
        return jpegBuffer.toByteArray();
    }

    private void report(String message) {
        if (!closed.get()) listener.problem(this, message);
    }

    @Override public void close() { close(() -> {}); }

    void close(Runnable released) {
        if (!closed.compareAndSet(false, true)) return;
        handler.post(() -> {
            afterClose = released;
            if (pending != 0) failPhoto(pending);
            if (session != null) session.close();
            if (preview != null) preview.close();
            if (still != null) still.close();
            if (device != null) device.close();
            else if (!opening) finishClose();
        });
    }

    private void finishClose() {
        Runnable released = afterClose;
        afterClose = null;
        thread.quitSafely();
        if (released != null) released.run();
    }
}
