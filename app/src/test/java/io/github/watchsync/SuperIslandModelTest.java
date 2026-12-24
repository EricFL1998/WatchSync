package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.Test;

public class SuperIslandModelTest {
    private static final long NOW = 1_800_000_000_000L;

    @Test public void detectsFocusExtrasAndExcludesCallsAndGroupSummaries() {
        assertTrue(SuperIslandModel.shouldBridge(true, true, false, null, "status", false, "com.example.app"));
        assertTrue(SuperIslandModel.shouldBridge(true, false, true, null, "status", false, "com.example.app"));
        assertTrue(SuperIslandModel.shouldBridge(true, false, false, "{\"param_v2\":{}}", "status", false, "io.github.hyperisland"));
        assertFalse(SuperIslandModel.shouldBridge(false, true, true, "{}", "status", false, "com.example.app"));
        assertFalse(SuperIslandModel.shouldBridge(true, false, false, null, "status", false, "com.example.app"));
        assertFalse(SuperIslandModel.shouldBridge(true, true, true, "{}", "call", false, "com.example.app"));
        assertFalse(SuperIslandModel.shouldBridge(true, true, true, "{}", "status", true, "com.example.app"));
        assertFalse(SuperIslandModel.shouldBridge(true, true, true, "{}", "status", false, "com.android.incallui"));
    }

    @Test public void parsesBaseInfoAndProgressIntoWatchLiveUpdateMap() {
        String json = "{\"param_v2\":{\"ticker\":\"配送中\",\"baseInfo\":{\"title\":\"骑手正在配送\",\"subTitle\":\"预计 12:30 送达\"},"
            + "\"progressInfo\":{\"progress\":45,\"progressMax\":100}}}";
        SuperIslandModel.Content content = SuperIslandModel.parse(json, null, "fallback", "text", null,
            NOW, true, false, false, NOW);
        assertEquals("骑手正在配送", content.title);
        assertEquals("预计 12:30 送达", content.body);
        assertEquals(Integer.valueOf(45), content.progress);
        assertEquals(100, content.progressMax);

        Map<String, Object> map = SuperIslandModel.dataMap(content, "美团", "status",
            0x4000A, 1007L, NOW + 1000L, NOW);
        assertEquals(0x4000A, map.get("notification_flags"));
        assertEquals(10, map.get("notification_style"));
        assertEquals(45, map.get("progress_int"));
        assertEquals(100, map.get("progress_max"));
        assertEquals(false, map.get("is_progress_indeterminate"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> segments = (List<Map<String, Object>>) map.get("progress_segments");
        assertNotNull(segments);
        assertEquals(1, segments.size());
        assertEquals(100, segments.get(0).get("length"));
        assertEquals("骑手正在配送", map.get("title_raw"));
        assertEquals("预计 12:30 送达", map.get("text_raw"));
        assertEquals(1007L, map.get("revision"));
    }

    @Test public void parsesRecorderParamTimerAndCapsule() {
        String json = "{\"param_v2\":{\"protocol\":1,\"content\":\"正在屏幕录制\",\"ticker\":\"录制中\","
            + "\"param_island\":{\"bigIslandArea\":{\"sameWidthDigitInfo\":{\"timerInfo\":{"
            + "\"timerWhen\":" + (NOW - 65_000L) + ",\"timerType\":1}}}},"
            + "\"animTextInfo\":{\"timerInfo\":{\"timerWhen\":" + (NOW - 65_000L) + ",\"timerType\":1}}}}}";
        SuperIslandModel.Content content = SuperIslandModel.parse(json, null, "屏幕录制", null, null,
            NOW, true, true, false, NOW);
        assertEquals("正在屏幕录制", content.title);
        assertEquals("录制中", content.capsule);
        assertEquals(Long.valueOf(NOW - 65_000L), content.timerWhen);
        assertTrue(content.chronometer);

        Map<String, Object> map = SuperIslandModel.dataMap(content, "屏幕录制", "status", 0x4000A,
            100L, NOW, NOW);
        assertEquals("录制中", map.get("short_critical_text"));
        assertFalse(map.containsKey("show_chronometer") && Boolean.TRUE.equals(map.get("show_chronometer")));
        assertEquals("正在屏幕录制", map.get("title_raw"));
    }

    @Test public void countdownWithEnoughTimeLeavesCapsuleForWatchChronometer() {
        long target = NOW + 200_000L;
        String json = "{\"param_v2\":{\"content\":\"倒计时 3 分钟\",\"timerInfo\":{\"timerWhen\":"
            + target + ",\"timerType\":-1}}}";
        SuperIslandModel.Content content = SuperIslandModel.parse(json, null, "倒计时", null, null,
            target, true, true, true, NOW);
        assertTrue(content.countDown);

        Map<String, Object> map = SuperIslandModel.dataMap(content, "时钟", "stopwatch", 0x4000A,
            1L, NOW, NOW);
        assertFalse(map.containsKey("short_critical_text"));
        assertEquals(true, map.get("show_chronometer"));
        assertEquals(true, map.get("is_chronometer_count_down"));
        assertEquals(true, map.get("show_when"));
        assertEquals(target, map.get("when"));
        assertEquals("倒计时 3 分钟", map.get("title_raw"));
    }

    @Test public void fallsBackToNotificationExtrasWithoutDuplicatingCapsuleAndTitle() {
        SuperIslandModel.Content content = SuperIslandModel.parse(null, "导航中", "导航中",
            "剩余 2 公里", null, 0L, false, false, false, NOW);
        assertEquals("导航中", content.title);
        assertEquals("剩余 2 公里", content.body);
        assertEquals("导航中", content.capsule);
        Map<String, Object> map = SuperIslandModel.dataMap(content, "地图", null, 0x40002,
            5L, NOW, NOW);
        assertFalse(map.containsKey("title_raw"));
        assertEquals("剩余 2 公里", map.get("text_raw"));
        assertNull(map.get("progress_int"));
    }

    @Test public void foodDeliveryOfficialBaseInfoAndProgressUsesContentAndSubTitle() {
        String json = "{\"param_v2\":{\"protocol\":1,\"business\":\"foodDelivery\",\"ticker\":\"骑手正在配送\","
            + "\"baseInfo\":{\"type\":1,\"title\":\"骑手配送中\",\"subTitle\":\"预计 12:30 送达\",\"content\":\"距您 1.2 公里\"},"
            + "\"progressInfo\":{\"progress\":62}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "fallback", null, null,
            NOW, false, false, false, NOW);
        assertEquals("骑手配送中", c.title);
        assertEquals("预计 12:30 送达 · 距您 1.2 公里", c.body);
        assertEquals("骑手正在配送", c.capsule);
        assertEquals(Integer.valueOf(62), c.progress);
        assertEquals(100, c.progressMax);

        String pickup = "{\"param_v2\":{\"business\":\"taxi\",\"baseInfo\":{\"title\":\"待取件\","
            + "\"content\":\"安宁华庭2区8号底商店菜鸟驿站\"}}}";
        SuperIslandModel.Content p = SuperIslandModel.parse(pickup, null, null, null, null,
            NOW, false, false, false, NOW);
        assertEquals("待取件", p.title);
        assertEquals("安宁华庭2区8号底商店菜鸟驿站", p.body);
    }

    @Test public void jdPickupCodeFromHintInfoShownInSubTextWithoutActionButtonText() {
        String json = "{\"param_v2\":{\"baseInfo\":{\"title\":\"取件提醒\","
            + "\"content\":\"包裹已送达，点击查看取件地址\",\"type\":2},"
            + "\"ticker\":\"待取件\",\"aodTitle\":\"待取件\","
            + "\"hintInfo\":{\"type\":1,\"title\":\"13-1-8688\",\"actionInfo\":{\"actionTitle\":\"立即查看\"}}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "取件提醒",
            "包裹已送达，点击查看取件地址", null, NOW, true, false, false, NOW);
        assertEquals("取件提醒", c.title);
        assertEquals("包裹已送达，点击查看取件地址", c.body);
        assertEquals("13-1-8688", c.subText);
        assertEquals("待取件", c.capsule);

        Map<String, Object> map = SuperIslandModel.dataMap(c, "京东", "status", 0x4000A, 1L, NOW, NOW);
        assertEquals("13-1-8688", map.get("sub_text_raw"));
        assertEquals("包裹已送达，点击查看取件地址", map.get("text_raw"));
        assertFalse(map.values().contains("立即查看"));
    }

    @Test public void taxiSceneReadsTickerAndBaseInfoAndCancelFlag() {
        String json = "{\"param_v2\":{\"business\":\"taxi\",\"ticker\":\"3分钟后到达\",\"updatable\":true,"
            + "\"baseInfo\":{\"title\":\"司机正在赶来\",\"subTitle\":\"距上车点 200 米\",\"content\":\"京A12345\"}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, null, null, null,
            NOW, false, false, false, NOW);
        assertEquals("司机正在赶来", c.title);
        assertEquals("距上车点 200 米 · 京A12345", c.body);
        assertEquals("3分钟后到达", c.capsule);

        assertTrue(SuperIslandModel.isCancelled("{\"param_v2\":{\"business\":\"taxi\",\"cancel\":true}}"));
        assertTrue(SuperIslandModel.isCancelled("{\"cancel\":true}"));
        assertFalse(SuperIslandModel.isCancelled(json));
    }

    @Test public void islandDismissFlagAndTimeoutLifecycle() {
        String timeoutJson = "{\"param_v2\":{\"business\":\"hyper_island_dispatch\",\"isShowNotification\":false,"
            + "\"param_island\":{\"islandProperty\":1,\"islandTimeout\":5}},\"isShowNotification\":true}";
        assertFalse(SuperIslandModel.isIslandDismissed(timeoutJson));
        assertEquals(5000L, SuperIslandModel.islandTimeoutMs(timeoutJson));
        assertFalse(SuperIslandModel.isIslandTimedOut(timeoutJson, NOW - 4_999L, NOW));
        assertTrue(SuperIslandModel.isIslandTimedOut(timeoutJson, NOW - 5_000L, NOW));
        assertTrue(SuperIslandModel.isIslandTimedOut(timeoutJson, NOW - 60_000L, NOW));

        String dismissJson = "{\"param_v2\":{\"param_island\":{\"dismissIsland\":true}}}";
        assertTrue(SuperIslandModel.isIslandDismissed(dismissJson));

        String noTimeout = "{\"param_v2\":{\"baseInfo\":{\"title\":\"外卖\"}}}";
        assertEquals(0L, SuperIslandModel.islandTimeoutMs(noTimeout));
        assertFalse(SuperIslandModel.isIslandTimedOut(noTimeout, NOW - 7200_000L, NOW));
    }

    @Test public void navigationBigIslandProgressTextInfoAndLeftTextAreParsedWithoutBaseInfo() {
        String json = "{\"param_v2\":{\"protocol\":3,\"business\":\"subway_navi\",\"updatable\":true,"
            + "\"param_island\":{\"bigIslandArea\":{"
            + "\"imageTextInfoLeft\":{\"type\":1,\"textInfo\":{\"title\":\"1号线\",\"content\":\"人民广场\"}},"
            + "\"progressTextInfo\":{\"progressInfo\":{\"progress\":62},\"textInfo\":{\"frontTitle\":\"约12分\",\"title\":\"62%\",\"content\":\"3/8 站\"}}}}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "导航中", "剩余 3 站", null,
            NOW, false, false, false, NOW);
        assertEquals("1号线", c.title);
        assertEquals("人民广场", c.body);
        assertEquals(Integer.valueOf(62), c.progress);
        assertEquals("62%", c.capsule);
    }

    @Test public void navigationFallsBackToShortCriticalExtraForCapsule() {
        String json = "{\"param_v2\":{\"baseInfo\":{\"title\":\"高德地图\",\"content\":\"前方 800 米右转\"}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "导航", null, null,
            NOW, false, false, false, NOW, "800米后右转");
        assertEquals("800米后右转", c.capsule);
        assertEquals("前方 800 米右转", c.body);
    }

    @Test public void timerCountdownTypeMinusOneUsesWatchChronometerWhenEnoughTime() {
        long target = NOW + 240_000L;
        String json = "{\"param_v2\":{\"baseInfo\":{\"title\":\"煮面计时\"},\"highlightInfo\":{\"title\":\"煮面计时\","
            + "\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + target + ",\"timerTotal\":300000,\"timerSystemCurrent\":" + NOW + "}}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "计时器", null, null,
            NOW, true, false, false, NOW);
        assertEquals("煮面计时", c.title);
        assertTrue(c.countDown);
        assertTrue(c.chronometer);
        assertEquals(Long.valueOf(target), c.timerWhen);

        Map<String, Object> map = SuperIslandModel.dataMap(c, "时钟", "stopwatch", 0x4000A, 1L, NOW, NOW);
        assertEquals(true, map.get("show_chronometer"));
        assertEquals(true, map.get("is_chronometer_count_down"));
        assertEquals(target, map.get("when"));
        assertFalse(map.containsKey("short_critical_text"));
    }

    @Test public void realXiaomiClockTimerKeepsRichFieldsAndLocalChronometer() {
        long target = NOW + 45_000L;
        String json = "{\"protocol\":1,\"scene\":\"timer\",\"ticker\":\"倒计时\",\"content\":\"倒计时进行中\","
            + "\"param_v2\":{\"protocol\":1,\"updatable\":true,\"aodTitle\":\"倒计时中\","
            + "\"highlightInfo\":{\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + target
            + ",\"timerSystemCurrent\":" + NOW + ",\"timerTotal\":600000},\"subContent\":\"倒计时\"},"
            + "\"actions\":[{\"type\":1,\"progressInfo\":{\"progress\":100,\"isAutoProgress\":true},\"action\":\"a1\"},"
            + "{\"action\":\"a2\"}]}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, "倒计时",
            "12:05 倒计时将会结束", "倒计时进行中", null, NOW, false, true, true, NOW);
        assertEquals("12:05 倒计时将会结束", c.title);
        assertEquals("倒计时", c.capsule);
        assertEquals(Integer.valueOf(100), c.progress);

        Map<String, Object> map = SuperIslandModel.dataMap(c, "时钟", "status", 0x4000A, 1L, NOW, NOW);
        assertEquals(10, map.get("notification_style"));
        assertEquals("倒计时", map.get("short_critical_text"));
        assertEquals("12:05 倒计时将会结束", map.get("title_raw"));

        long longTarget = NOW + 595_000L;
        String json10m = json.replace(String.valueOf(target), String.valueOf(longTarget));
        SuperIslandModel.Content c10 = SuperIslandModel.parse(json10m, "倒计时",
            "12:05 倒计时将会结束", "倒计时进行中", null, NOW, false, true, true, NOW);
        Map<String, Object> m10 = SuperIslandModel.dataMap(c10, "时钟", "status", 0x4000A, 1L, NOW, NOW);
        assertEquals(true, m10.get("show_chronometer"));
        assertFalse(m10.containsKey("short_critical_text"));
        assertEquals("12:05 倒计时将会结束", m10.get("title_raw"));
        assertEquals(10, m10.get("notification_style"));
    }

    @Test public void timerCountdownFromIslandSameWidthDigitWorks() {
        long target = NOW + 180_000L;
        String json = "{\"param_v2\":{\"ticker\":\"计时中\",\"param_island\":{\"bigIslandArea\":{\"sameWidthDigitInfo\":{"
            + "\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + target + ",\"timerSystemCurrent\":" + NOW + "}}}}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "时钟", null, null,
            NOW, false, false, false, NOW);
        assertTrue(c.countDown);
        assertEquals(Long.valueOf(target), c.timerWhen);
        Map<String, Object> map = SuperIslandModel.dataMap(c, "时钟", "stopwatch", 0x4000A, 1L, NOW, NOW);
        assertEquals(true, map.get("show_chronometer"));
        assertEquals(target, map.get("when"));
    }

    @Test public void pausedCountdownDoesNotRunWatchChronometerAndShowsFrozenRemaining() {
        // Paused 2 minutes ago with 45s remaining: timerWhen is now in the past, timerSystemCurrent is frozen.
        long timerSystemCurrent = NOW - 120_000L;
        long timerWhen = timerSystemCurrent + 45_000L;
        String json = "{\"param_v2\":{\"baseInfo\":{\"title\":\"计时器\"},\"timerInfo\":{\"timerType\":-2,"
            + "\"timerWhen\":" + timerWhen + ",\"timerSystemCurrent\":" + timerSystemCurrent + "}}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(json, null, "计时器", null, null,
            NOW, true, true, true, NOW);
        assertFalse(c.chronometer);
        assertFalse(c.countDown);
        assertNull(c.timerWhen);

        Map<String, Object> map = SuperIslandModel.dataMap(c, "时钟", "stopwatch", 0x4000A, 1L, NOW, NOW);
        assertFalse(Boolean.TRUE.equals(map.get("show_chronometer")));
        assertEquals("00:45", map.get("short_critical_text"));
    }

    @Test public void countUpTypeOneNeverBecomesCountdown() {
        String futureMisused = "{\"param_v2\":{\"timerInfo\":{\"timerWhen\":" + (NOW + 200_000L)
            + ",\"timerType\":1},\"title\":\"计时\"}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(futureMisused, null, "计时", null, null,
            NOW, true, true, true, NOW);
        assertFalse(c.countDown);
        Map<String, Object> map = SuperIslandModel.dataMap(c, "时钟", "stopwatch", 0x4000A, 1L, NOW, NOW);
        assertFalse(Boolean.TRUE.equals(map.get("show_chronometer")));
    }

    @Test public void timerAndProgressSelectionIsDeterministicAcrossKeyOrder() {
        long mainTarget = NOW + 600_000L;
        long hintTarget = NOW + 10_000L;
        String a = "{\"param_v2\":{\"hintInfo\":{\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + hintTarget + "}},"
            + "\"highlightInfo\":{\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + mainTarget + "}},"
            + "\"progressInfo\":{\"progress\":40},\"param_island\":{\"bigIslandArea\":{\"imageTextInfoLeft\":{"
            + "\"progressInfo\":{\"progress\":90}}}}}}";
        String b = "{\"param_v2\":{\"param_island\":{\"bigIslandArea\":{\"imageTextInfoLeft\":{"
            + "\"progressInfo\":{\"progress\":90}}}},\"progressInfo\":{\"progress\":40},"
            + "\"highlightInfo\":{\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + mainTarget + "}},"
            + "\"hintInfo\":{\"timerInfo\":{\"timerType\":-1,\"timerWhen\":" + hintTarget + "}}}}";
        SuperIslandModel.Content ca = SuperIslandModel.parse(a, null, null, null, null, NOW, false, false, false, NOW);
        SuperIslandModel.Content cb = SuperIslandModel.parse(b, null, null, null, null, NOW, false, false, false, NOW);
        assertEquals(Long.valueOf(mainTarget), ca.timerWhen);
        assertEquals(Long.valueOf(mainTarget), cb.timerWhen);
        assertEquals(Integer.valueOf(40), ca.progress);
        assertEquals(Integer.valueOf(40), cb.progress);
    }

    @Test public void rootParamIslandCustomPayloadAndTransportExclusion() {
        String custom = "{\"param_island\":{\"bigIslandArea\":{\"textInfo\":{\"title\":\"2.4 公里\",\"content\":\"骑行中\"}}},"
            + "\"baseInfo\":{\"content\":\"骑行 12 分钟\"}}";
        SuperIslandModel.Content c = SuperIslandModel.parse(custom, null, null, null, null, NOW, false, false, false, NOW);
        assertEquals("2.4 公里", c.title);
        assertFalse(SuperIslandModel.shouldBridge(true, true, true, "{}", "transport", false, "com.spotify.music"));
        assertFalse(SuperIslandModel.shouldBridge(true, true, true, "{}", "call", false, "com.android.incallui"));
    }

    @Test public void buildsWireCompatibleLiveUpdatePathAndRejectsColons() {
        String path = SuperIslandModel.path("node123", "com.example.app", -42, "ws_ab12");
        assertEquals("/live_update/stream_item:node123:com.example.app:-42:ws:ws_ab12", path);
        assertEquals(6, path.split(":", 6).length);
        assertEquals("/live_update/stream_item:node123:com.samsung.android.app.sreminder:7:ws:t1",
            SuperIslandModel.path("node123", SuperIslandModel.HOST_PACKAGE, 7, "t1"));
        try {
            SuperIslandModel.path("node:bad", "com.example.app", 1, "ws_1");
            throw new AssertionError("Expected IllegalArgumentException for colon in node id");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
