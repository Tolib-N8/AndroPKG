#!/usr/bin/env python3
"""Generates runtime/android_runtime/camera_tags.inc: the camera metadata tags.

usage: gen_camera_tags.py <NdkCameraMetadataTags.h> <out.inc>

CameraMetadataNative names a value by its key ("android.lens.facing"), stores it under a tag
number and needs the tag's native type. The NDK's header lists every public tag with its number
(the one apps built against the NDK use) and, in a comment, its type; the keys the framework
uses but the NDK does not declare are in HIDDEN below. The runtime matches a key to a tag by
the tag's spelling: "android.control.aeMode" -> CONTROL_AE_MODE.
"""
import re
import sys

TYPES = {"byte": 0, "int32": 1, "float": 2, "int64": 3, "double": 4, "rational": 5}

# (tag spelling, section, type): framework-internal keys. Numbered from 0x4000 in their section,
# clear of the NDK's.
HIDDEN = [
    ("CONTROL_AVAILABLE_HIGH_SPEED_VIDEO_CONFIGURATIONS", "CONTROL", "int32"),
    ("CONTROL_AVAILABLE_HIGH_SPEED_VIDEO_CONFIGURATIONS_MAXIMUM_RESOLUTION", "CONTROL", "int32"),
    ("CONTROL_AE_PRECAPTURE_ID", "CONTROL", "int32"),
    ("CONTROL_AF_TRIGGER_ID", "CONTROL", "int32"),
    ("CONTROL_POST_RAW_SENSITIVITY_BOOST", "CONTROL", "int32"),
    ("CONTROL_AE_REGIONS_SET", "CONTROL", "byte"),
    ("CONTROL_AF_REGIONS_SET", "CONTROL", "byte"),
    ("CONTROL_AWB_REGIONS_SET", "CONTROL", "byte"),
    ("SCALER_CROP_REGION_SET", "SCALER", "byte"),
    ("CONTROL_EXTENDED_SCENE_MODE_MAX_SIZES", "CONTROL", "int32"),
    ("CONTROL_EXTENDED_SCENE_MODE_ZOOM_RATIO_RANGES", "CONTROL", "float"),
    ("CONTROL_AUTOFRAMING_AVAILABLE", "CONTROL", "byte"),
    ("FLASH_FIRING_POWER", "FLASH", "byte"),
    ("FLASH_FIRING_TIME", "FLASH", "int64"),
    ("FLASH_COLOR_TEMPERATURE", "FLASH", "byte"),
    ("FLASH_MAX_ENERGY", "FLASH", "byte"),
    ("HOT_PIXEL_MAP", "HOT_PIXEL", "int32"),
    ("JPEG_MAX_SIZE", "JPEG", "int32"),
    ("JPEG_SIZE", "JPEG", "int32"),
    ("JPEG_GPS_COORDINATES", "JPEG", "double"),
    ("JPEG_GPS_PROCESSING_METHOD", "JPEG", "byte"),
    ("JPEG_GPS_TIMESTAMP", "JPEG", "int64"),
    ("QUIRKS_METERING_CROP_REGION", "QUIRKS", "byte"),
    ("QUIRKS_TRIGGER_AF_WITH_AUTO", "QUIRKS", "byte"),
    ("QUIRKS_USE_ZSL_FORMAT", "QUIRKS", "byte"),
    ("QUIRKS_USE_PARTIAL_RESULT", "QUIRKS", "byte"),
    ("QUIRKS_PARTIAL_RESULT", "QUIRKS", "byte"),
    ("REQUEST_FRAME_COUNT", "REQUEST", "int32"),
    ("REQUEST_ID", "REQUEST", "int32"),
    ("REQUEST_MAX_NUM_INPUT_STREAMS", "REQUEST", "int32"),
    ("SCALER_AVAILABLE_FORMATS", "SCALER", "int32"),
    ("SCALER_AVAILABLE_JPEG_MIN_DURATIONS", "SCALER", "int64"),
    ("SCALER_AVAILABLE_JPEG_SIZES", "SCALER", "int32"),
    ("SCALER_AVAILABLE_PROCESSED_MIN_DURATIONS", "SCALER", "int64"),
    ("SCALER_AVAILABLE_PROCESSED_SIZES", "SCALER", "int32"),
    ("SCALER_AVAILABLE_INPUT_OUTPUT_FORMATS_MAP", "SCALER", "int32"),
    ("SENSOR_BASE_GAIN_FACTOR", "SENSOR", "rational"),
    ("SENSOR_PROFILE_HUE_SAT_MAP_DIMENSIONS", "SENSOR", "int32"),
    ("SENSOR_PROFILE_HUE_SAT_MAP", "SENSOR", "float"),
    ("SENSOR_PROFILE_TONE_CURVE", "SENSOR", "float"),
    ("SENSOR_TEMPERATURE", "SENSOR", "float"),
    ("STATISTICS_HISTOGRAM_MODE", "STATISTICS", "byte"),
    ("STATISTICS_SHARPNESS_MAP_MODE", "STATISTICS", "byte"),
    ("STATISTICS_HISTOGRAM", "STATISTICS", "int32"),
    ("STATISTICS_SHARPNESS_MAP", "STATISTICS", "int32"),
    ("STATISTICS_LENS_SHADING_CORRECTION_MAP", "STATISTICS", "byte"),
    ("STATISTICS_PREDICTED_COLOR_GAINS", "STATISTICS", "float"),
    ("STATISTICS_PREDICTED_COLOR_TRANSFORM", "STATISTICS", "rational"),
    ("STATISTICS_FACE_IDS", "STATISTICS", "int32"),
    ("STATISTICS_FACE_LANDMARKS", "STATISTICS", "int32"),
    ("STATISTICS_FACE_RECTANGLES", "STATISTICS", "int32"),
    ("STATISTICS_FACE_SCORES", "STATISTICS", "byte"),
    ("STATISTICS_OIS_TIMESTAMPS", "STATISTICS", "int64"),
    ("STATISTICS_OIS_X_SHIFTS", "STATISTICS", "float"),
    ("STATISTICS_OIS_Y_SHIFTS", "STATISTICS", "float"),
    ("STATISTICS_INFO_HISTOGRAM_BUCKET_COUNT", "STATISTICS_INFO", "int32"),
    ("STATISTICS_INFO_MAX_HISTOGRAM_COUNT", "STATISTICS_INFO", "int32"),
    ("STATISTICS_INFO_MAX_SHARPNESS_MAP_VALUE", "STATISTICS_INFO", "int32"),
    ("STATISTICS_INFO_SHARPNESS_MAP_SIZE", "STATISTICS_INFO", "int32"),
    ("LENS_RADIAL_DISTORTION", "LENS", "float"),
    ("REQUEST_CHARACTERISTIC_KEYS_NEEDING_PERMISSION", "REQUEST", "int32"),
    ("REQUEST_RECOMMENDED_TEN_BIT_DYNAMIC_RANGE_PROFILE", "REQUEST", "int64"),
    ("SCALER_AVAILABLE_INPUT_OUTPUT_FORMATS_MAP_MAXIMUM_RESOLUTION", "SCALER", "int32"),
    ("SENSOR_READOUT_TIMESTAMP", "SENSOR", "byte"),
    ("LED_TRANSMIT", "LED", "byte"),
    ("LED_AVAILABLE_LEDS", "LED", "byte"),
    ("INFO_DEVICE_STATE_ORIENTATIONS", "INFO", "int64"),
    ("INFO_DEVICE_STATE_SENSOR_ORIENTATION_MAP", "INFO", "int64"),
    ("REPROCESS_EFFECTIVE_EXPOSURE_FACTOR", "REPROCESS", "float"),
    ("REPROCESS_MAX_CAPTURE_STALL", "REPROCESS", "int32"),
    ("EXTENSION_STRENGTH", "EXTENSION", "int32"),
    ("EXTENSION_CURRENT_TYPE", "EXTENSION", "int32"),
]


def main():
    text = open(sys.argv[1]).read()
    sections = re.search(r"typedef enum acamera_metadata_section \{(.*?)ACAMERA_SECTION_COUNT", text, re.S).group(1)
    order = {n: i for i, n in enumerate(re.findall(r"ACAMERA_([A-Z0-9_]+),", sections))}
    tags = {}
    for m in re.finditer(r"^    ACAMERA_([A-Z0-9_]+)\s*=\s*// ([a-z0-9]+)[^\n]*\n\s*ACAMERA_([A-Z0-9_]+)_START"
                         r"(?: \+ (\d+))?,", text, re.M):
        name, typ, sec, off = m.groups()
        tags[name] = ((order[sec] << 16) + int(off or 0), TYPES[typ])
    for i, (name, sec, typ) in enumerate(HIDDEN):
        tags.setdefault(name, ((order[sec] << 16) + 0x4000 + i, TYPES[typ]))
    with open(sys.argv[2], "w") as f:
        f.write("// Generated by tools/gen_camera_tags.py from the NDK's NdkCameraMetadataTags.h.\n"
                "// {spelling, tag, type (0 byte, 1 int32, 2 float, 3 int64, 4 double, 5 rational)}\n")
        for name, (tag, typ) in sorted(tags.items(), key=lambda t: t[1]):
            f.write('{"%s", 0x%x, %d},\n' % (name, tag, typ))
    print(len(tags), "tags")


main()
