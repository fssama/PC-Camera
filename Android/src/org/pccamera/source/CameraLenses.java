package org.pccamera.source;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Range;
import android.util.SizeF;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class CameraLenses {
    final String cameraId;
    final String physicalId;
    final float zoom;
    private final String label;

    private CameraLenses(String cameraId, String physicalId, float zoom, String label) {
        this.cameraId = cameraId;
        this.physicalId = physicalId;
        this.zoom = zoom;
        this.label = label;
    }

    @Override public String toString() { return label; }

    static List<CameraLenses> list(CameraManager manager) throws CameraAccessException {
        List<CameraLenses> items = new ArrayList<>();
        Set<String> included = new HashSet<>();
        String[] cameraIds = manager.getCameraIdList();
        Set<String> openable = new HashSet<>(Arrays.asList(cameraIds));
        for (String id : cameraIds) {
            CameraCharacteristics camera = manager.getCameraCharacteristics(id);
            if (!supportsPreview(camera)) continue;
            items.add(new CameraLenses(id, null, 1f, describe(camera, id)));
            addZoomChoices(items, id, camera);
            if (Build.VERSION.SDK_INT >= 29) {
                List<String> physicalIds = new ArrayList<>(camera.getPhysicalCameraIds());
                physicalIds.sort(String::compareTo);
                for (String physicalId : physicalIds) {
                    if (openable.contains(physicalId) || !included.add(physicalId)) continue;
                    try {
                        CameraCharacteristics sensor = manager.getCameraCharacteristics(physicalId);
                        if (supportsPreview(sensor))
                            items.add(new CameraLenses(id, physicalId, 1f, describe(sensor, physicalId)));
                    } catch (CameraAccessException | IllegalArgumentException ignored) {
                        // Some vendors list physical IDs without exposing their characteristics.
                    }
                }
            }
        }
        return items.size() > 64 ? new ArrayList<>(items.subList(0, 64)) : items;
    }

    private static void addZoomChoices(List<CameraLenses> items, String id, CameraCharacteristics camera) {
        if (Build.VERSION.SDK_INT < 30) return;
        Integer facing = camera.get(CameraCharacteristics.LENS_FACING);
        if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(facing)) return;
        Range<Float> range = camera.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return;
        if (range.getLower() < 0.95f)
            items.add(new CameraLenses(id, null, range.getLower(),
                String.format(Locale.ROOT, "后置超广角 %.2f×（自动选镜头）", range.getLower())));
        if (range.getUpper() >= 2.0f)
            items.add(new CameraLenses(id, null, 2.0f, "后置 2×（自动选镜头）"));
    }

    private static boolean supportsPreview(CameraCharacteristics camera) {
        StreamConfigurationMap map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return false;
        return map.getOutputSizes(ImageFormat.YUV_420_888) != null;
    }

    private static String describe(CameraCharacteristics camera, String id) {
        Integer facing = camera.get(CameraCharacteristics.LENS_FACING);
        String direction = Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(facing) ? "前置"
            : Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(facing) ? "后置" : "外接";
        float[] focal = camera.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensor = camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal == null || focal.length == 0 || sensor == null || sensor.getWidth() <= 0 || sensor.getHeight() <= 0)
            return direction + "镜头（" + id + "）";
        double equivalent = focal[0] * 43.27 / Math.hypot(sensor.getWidth(), sensor.getHeight());
        String type = equivalent < 21 ? "超广角" : equivalent >= 42 ? "长焦" : "广角";
        return String.format(Locale.ROOT, "%s%s · 等效 %.0f mm（%s）", direction, type, equivalent, id);
    }
}
