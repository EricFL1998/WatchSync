package io.github.watchsync;

/** One short-lived request in the bridge provider's serialized camera calls. */
final class CameraShutterSlot {
    record Request(long issued, long session) { }
    private Request pending;

    boolean offer(long issued, long session, long now) {
        expire(now);
        if (pending != null || !CameraProbe.freshShutter(issued, 0, now)) return false;
        pending = new Request(issued, session);
        return true;
    }

    Request take(long now) {
        expire(now);
        Request request = pending;
        pending = null;
        return request;
    }

    void cancel(long session) {
        if (pending != null && pending.session() == session) pending = null;
    }

    private void expire(long now) {
        if (pending != null && !CameraProbe.freshShutter(pending.issued(), 0, now)) pending = null;
    }
}
