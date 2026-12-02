package io.github.watchsync;

final class CameraProbe {
    static final String PATH = "/camera_controller";
    static final String WATCH_CAPABILITY = "camera_controller_for_watch";
    static final String SHUTTER = "request-take-picture";
    private static final long COMMAND_MAX_AGE_NS = 1_500_000_000L;

    static boolean freshShutter(long issued, long focusedSince, long now) {
        return issued > 0 && issued >= focusedSince && issued <= now && now - issued <= COMMAND_MAX_AGE_NS;
    }

    static String stage(String path, String command, String mirroringType) {
        if (!PATH.equals(path) || command == null) return null;
        return switch (command) {
            case "notify-app-version" -> "handshake";
            case "notify-camera-controller-app-launched", "request-camera-start" -> "open";
            case "request-wfd-on" -> "wifi";
            case "notify-camera-controller-mirroring-type" -> mirroringStage(mirroringType);
            case "notify-success-mirroring" -> "preview";
            case SHUTTER -> "shutter";
            default -> null;
        };
    }

    private static String mirroringStage(String type) {
        if ("bt".equals(type)) return "bluetooth";
        if ("wifi".equals(type)) return "wifi";
        return null;
    }
}
