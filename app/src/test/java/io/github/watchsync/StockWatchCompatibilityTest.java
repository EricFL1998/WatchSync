package io.github.watchsync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StockWatchCompatibilityTest {
    @Test public void acceptsOnlyFreshWatchOwnedModeStates() {
        String theater = "/w_module_sec_watch_setting/advanced/theater_mode/enabled";
        long now = 1700000000000L;
        assertEquals("cinema", WearBridge.watchModeId(theater, "watch", now, now));
        assertNull(WearBridge.watchModeId(theater, "phone", now, now));
        assertNull(WearBridge.watchModeId(theater, "watch", 0, now));
        assertNull(WearBridge.watchModeId(theater, "watch", now - 31_000, now));
        assertNull(WearBridge.watchModeId(theater + "/other", "watch", now, now));
        assertEquals("bedtime", WearBridge.watchModeId(
            "/w_module_sec_watch_setting/bedtime/turn_on_now", "watch", now, now));
    }

    @Test public void acceptsLiveWatchModeUpdatesWithoutTimestampWhileRejectingReplays() {
        String theater = "/w_module_sec_watch_setting/advanced/theater_mode/enabled";
        long now = 1700000000000L;
        long liveTime = WearBridge.resolveWatchCommandTime("watch", 0L, now, true);
        assertEquals(now, liveTime);
        assertEquals("cinema", WearBridge.watchModeId(theater, "watch", liveTime, now));

        assertEquals(0L, WearBridge.resolveWatchCommandTime("watch", 0L, now, false));
        assertEquals(0L, WearBridge.resolveWatchCommandTime("phone", 0L, now, true));
        assertEquals(now - 31_000L, WearBridge.resolveWatchCommandTime("watch", now - 31_000L, now, true));
    }

    @Test public void groupsOnlyPhotosWithAUsableBucketAndKeepsNewestCover() {
        var index = new GalleryAlbums.Index();
        index.add("42", "Camera", "/DCIM/Camera/a.jpg", 13, 4);
        index.add("42", "Camera", "/DCIM/Camera/b.jpg", 10, 5);
        index.add("42", "Camera", "/DCIM/Camera/c.jpg", 11, 5);
        index.add("-8", null, "/Pictures/Screenshots/a.png", 20, 3);
        index.add(null, "Unknown", null, 24, 8);
        var albums = index.albums();
        assertEquals(2, albums.size());
        assertEquals("SAGalleryLocalAlbum:42", albums.get(0).id());
        assertEquals("/DCIM/Camera/c.jpg", albums.get(0).cover());
        assertEquals(11L, albums.get(0).imageId());
        assertEquals(3, albums.get(0).count());
        assertEquals("Screenshots", albums.get(1).title());
    }

    @Test public void requestsPhotoAccessOnlyWhenNoAuthorizedPhotosAreAvailable() {
        String images = "android.permission.READ_MEDIA_IMAGES";
        String selected = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
        assertArrayEquals(new String[]{images}, GalleryAlbums.photoPermissionRequest(33, permission -> false));
        assertArrayEquals(new String[]{images, selected}, GalleryAlbums.photoPermissionRequest(34, permission -> false));
        assertArrayEquals(new String[0], GalleryAlbums.photoPermissionRequest(34, images::equals));
        assertArrayEquals(new String[0], GalleryAlbums.photoPermissionRequest(34, selected::equals));
    }

    @Test public void publishesWeatherOnlyToOneWatchAndKeepsTheExistingOwner() {
        assertEquals("watch-a", WeatherBridge.weatherTarget(java.util.Set.of("watch-a"), null, null));
        assertNull(WeatherBridge.weatherTarget(java.util.Set.of(), null, null));
        assertNull(WeatherBridge.weatherTarget(java.util.Set.of("watch-a", "watch-b"), null, "watch-a"));
        assertNull(WeatherBridge.weatherTarget(java.util.Set.of("watch-b"), "watch-a", null));
        assertNull(WeatherBridge.weatherTarget(java.util.Set.of("watch-a"), "watch-a", "watch-b"));
    }

    @Test public void unchangedForecastRenewsQueuedStatusWithoutResending() {
        var reports = new java.util.ArrayList<String>();
        assertTrue(WeatherBridge.reportUnchangedForecast("same", "same", false, reports::add));
        assertEquals(java.util.List.of("weather_queued"), reports);
        assertFalse(WeatherBridge.reportUnchangedForecast("same", "old", false, reports::add));
        assertFalse(WeatherBridge.reportUnchangedForecast("same", null, false, reports::add));
        assertFalse(WeatherBridge.reportUnchangedForecast("same", "same", true, reports::add));
        assertEquals(1, reports.size());
    }

    @Test public void returnsWeatherFallbackOnlyForCurrentLocationWithoutPhoneWeather() {
        String location = "weather_message_add_current_location";
        assertTrue(WeatherBridge.needsLocationFallback(false, false, location, ""));
        assertFalse(WeatherBridge.needsLocationFallback(false, true, location, ""));
        assertFalse(WeatherBridge.needsLocationFallback(true, false, location, ""));
        assertFalse(WeatherBridge.needsLocationFallback(false, false, location, "city"));
        assertFalse(WeatherBridge.needsLocationFallback(false, false, "weather_message_refresh", ""));
    }

    @Test public void matchesHyperOsWeatherProviderByNameOrAuthority() {
        assertTrue(XiaomiWeather.matchesWeatherProvider("com.miui.weather2.providers.WeatherProvider", null));
        assertTrue(XiaomiWeather.matchesWeatherProvider("miui.hyperos.NativeContentProvider", "weather;weatherinfo"));
        assertTrue(XiaomiWeather.matchesWeatherProvider("miui.hyperos.NativeContentProvider", "weather"));
        assertFalse(XiaomiWeather.matchesWeatherProvider("com.miui.weather2.providers.LocationProvider", "weather.location"));
        assertFalse(XiaomiWeather.matchesWeatherProvider(null, null));
    }

    @Test public void enablesWatchCameraControllerWhenCameraCategoryIsActiveWithoutBluetoothPreview() throws Exception {
        assertTrue(StockWatchCamera.shouldEnableWatchController(true));
        assertFalse(StockWatchCamera.shouldEnableWatchController(false));
        assertEquals("watch-1", StockWatchCamera.selectAdvertiseTarget(
            java.util.Set.of("watch-1"), java.util.Set.of(), java.util.Set.of()));
        assertEquals("watch-1", StockWatchCamera.selectAdvertiseTarget(
            java.util.Set.of("watch-1"), java.util.Set.of("watch-1"), java.util.Set.of()));
        assertEquals("watch-2", StockWatchCamera.selectAdvertiseTarget(
            java.util.Set.of("watch-1", "watch-2"), java.util.Set.of(), java.util.Set.of("watch-2")));
        assertNull(StockWatchCamera.selectAdvertiseTarget(
            java.util.Set.of("watch-1", "watch-2"), java.util.Set.of(), java.util.Set.of()));

        assertTrue(StockWatchCamera.shouldBlockStockDisable(false));
        assertFalse(StockWatchCamera.shouldBlockStockDisable(true));

        org.json.JSONObject enablePayload = new org.json.JSONObject(
            StockWatchCamera.buildWatchAppEnablePayload(StockWatchCamera.WATCH_CAMERA_PACKAGE));
        assertEquals("app_enable", enablePayload.getString("msgId"));
        assertEquals(1, enablePayload.getInt("msgType"));
        org.json.JSONObject data = enablePayload.getJSONObject("data");
        assertTrue(data.getBoolean("requestEnableStatus"));
        assertEquals(StockWatchCamera.WATCH_CAMERA_PACKAGE, data.getString("packageName"));
        assertEquals("", data.getString("className"));
    }
}
