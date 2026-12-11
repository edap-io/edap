package io.edap.common.test.util;

import io.edap.util.EdapTime;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Date;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EdapTime} 时间门面的测试。
 *
 * <p>不直接用 {@link EdapTime#instance()}：单例是全 JVM 共享的，
 * 而 {@code IdGeneratorTest} 会把它的刷新停掉（冻结时钟），
 * 两者跑在同一个 surefire JVM 里会互相干扰。
 * 这里用反射造独立实例，每个用例自己起、自己收。</p>
 */
public class EdapTimeTest {

    /**
     * 造一个独立的 EdapTime 实例（绕开单例）。
     */
    private static EdapTime newInstance() throws Exception {
        Constructor<EdapTime> constructor = EdapTime.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    /**
     * 造一个指定模式的独立实例。
     */
    private static EdapTime newInstance(EdapTime.Mode mode) throws Exception {
        Constructor<EdapTime> constructor = EdapTime.class.getDeclaredConstructor(EdapTime.Mode.class);
        constructor.setAccessible(true);
        return constructor.newInstance(mode);
    }

    private static Thread refreshThreadOf(EdapTime time) throws Exception {
        Field field = EdapTime.class.getDeclaredField("refreshThread");
        field.setAccessible(true);
        return (Thread) field.get(time);
    }

    @Test
    public void refreshThreadIsDaemon() throws Exception {
        EdapTime time = newInstance();
        try {
            Thread thread = refreshThreadOf(time);
            assertTrue(thread.isDaemon(), "刷新线程必须是 daemon，否则 JVM 退不出去");
            assertTrue(thread.isAlive());
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void refreshModeClockAdvances() throws Exception {
        EdapTime time = newInstance();
        try {
            long start = time.currentTimeMillis();
            Thread.sleep(200L);
            long end = time.currentTimeMillis();
            long delta = end - start;
            assertTrue(delta >= 150L && delta <= 1000L, "主动刷新的时钟应随真实时间前进，实际 " + delta + "ms");
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void facadeViewsAreConsistent() throws Exception {
        EdapTime time = newInstance();
        try {
            Thread.sleep(50L);
            Instant instant = time.instant();
            LocalDateTime localDateTime = time.localDateTime();
            LocalDate localDate = time.localDate();
            OffsetDateTime offsetDateTime = time.offsetDateTime();
            Date date = time.date();
            Calendar calendar = time.calendar();

            ZoneId zone = time.zoneId();
            assertEquals(localDateTime, OffsetDateTime.ofInstant(instant, zone).toLocalDateTime(),
                    "localDateTime 必须与 instant 在同一时区下自洽");
            assertEquals(localDate, localDateTime.toLocalDate(), "localDate 必须与 localDateTime 自洽");

            // 读数窗口：缓存时钟在两次读之间可能跳一次（刷新线程被调度延迟时跳得更多），
            // 所以只断言"同一量级"，真正的语义是"都是当前时刻"（差一天/一小时这种错会被抓到）
            long before = time.currentTimeMillis();
            long after = time.currentTimeMillis();
            assertTrue(Math.abs(date.getTime() - after) <= 100L, "date() 必须与 currentTimeMillis() 一致");
            assertTrue(Math.abs(calendar.getTimeInMillis() - after) <= 100L, "calendar() 必须与 currentTimeMillis() 一致");
            assertTrue(Math.abs(instant.toEpochMilli() - after) <= 100L, "instant() 必须与 currentTimeMillis() 一致");
            assertTrue(before <= after + 100L, "currentTimeMillis() 不应倒退");
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void nanoTimeIsFreshNotCached() throws Exception {
        EdapTime time = newInstance();
        try {
            long a = time.nanoTime();
            Thread.sleep(20L);
            long b = time.nanoTime();
            assertTrue(b > a, "nanoTime() 必须单调前进");
            assertNotEquals(a, b);
            // 单调源直读，不是缓存 —— 与 System.nanoTime() 应当同量级
            assertTrue(Math.abs(b - System.nanoTime()) < 5_000_000L, "nanoTime() 应贴近 System.nanoTime()");
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void millisCallbackIsPushedEveryMillisecond() throws Exception {
        EdapTime time = newInstance();
        try {
            AtomicInteger count = new AtomicInteger();
            AtomicLong last = new AtomicLong();
            time.addCallback(millis -> {
                count.incrementAndGet();
                last.set(millis);
            }, 0, 1, TimeUnit.MILLISECONDS);

            Thread.sleep(300L);
            assertTrue(count.get() >= 200, "毫秒档回调应每毫秒推一次，实际 " + count.get() + " 次/300ms");
            assertTrue(Math.abs(last.get() - System.currentTimeMillis()) <= 50L,
                    "回调收到的应是当前毫秒时间戳");
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void secondCallbackReceivesSecondBoundary() throws Exception {
        EdapTime time = newInstance();
        try {
            AtomicInteger count = new AtomicInteger();
            AtomicLong received = new AtomicLong();
            time.addCallback(millis -> {
                count.incrementAndGet();
                received.set(millis);
            }, 0, 1, TimeUnit.SECONDS);

            Thread.sleep(1300L);
            assertTrue(count.get() >= 1, "秒档回调至少要推一次");
            assertEquals(0L, received.get() % 1000L, "秒档回调必须收到秒边界时间戳，实际 " + received.get());
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void throwingCallbackDoesNotStopRefresh() throws Exception {
        EdapTime time = newInstance();
        try {
            AtomicInteger healthy = new AtomicInteger();
            time.addCallback(millis -> {
                throw new IllegalStateException("callback boom");
            }, 0, 1, TimeUnit.MILLISECONDS);
            time.addCallback(millis -> healthy.incrementAndGet(), 0, 1, TimeUnit.MILLISECONDS);

            Thread.sleep(300L);
            assertTrue(healthy.get() >= 200, "一个回调抛异常不能影响其它回调，实际 " + healthy.get() + " 次");

            long start = time.currentTimeMillis();
            Thread.sleep(100L);
            assertTrue(time.currentTimeMillis() > start, "回调抛异常不能让刷新线程死掉（否则时间冻住）");
        } finally {
            time.shutdown();
        }
    }

    @Test
    public void shutdownFreezesClock() throws Exception {
        EdapTime time = newInstance();
        long frozen = time.currentTimeMillis();
        time.shutdown();
        Thread.sleep(200L);
        assertEquals(frozen, time.currentTimeMillis(), "停掉刷新后缓存值应冻结");
    }

    @Test
    public void zoneIdCanBeChanged() throws Exception {
        EdapTime time = newInstance();
        try {
            ZoneId utc = ZoneId.of("UTC");
            time.setZoneId(utc);
            assertEquals(utc, time.zoneId());
            assertEquals(ZoneOffset.UTC, time.offsetDateTime().getOffset());
            assertEquals(time.localDateTime(), time.offsetDateTime().toLocalDateTime(),
                    "localDateTime 必须与 offsetDateTime 的本地部分一致");
        } finally {
            time.shutdown();
        }
    }

    // ---------------- 不主动刷新模式 ----------------

    @Test
    public void onDemandModeHasNoRefreshThread() throws Exception {
        EdapTime time = newInstance(EdapTime.Mode.ON_DEMAND);
        assertEquals(EdapTime.Mode.ON_DEMAND, time.mode());
        Field field = EdapTime.class.getDeclaredField("refreshThread");
        field.setAccessible(true);
        assertNull(field.get(time), "不主动刷新的模式不该有刷新线程（那 0.75% 单核就是为了它付的）");
    }

    @Test
    public void onDemandModeReadsRealClock() throws Exception {
        EdapTime time = newInstance(EdapTime.Mode.ON_DEMAND);
        long start = time.currentTimeMillis();
        Thread.sleep(50L);
        long end = time.currentTimeMillis();
        assertTrue(end > start, "不主动刷新的模式必须实时前进");
        assertTrue(Math.abs(end - System.currentTimeMillis()) <= 50L,
                "不主动刷新的模式读到的必须是真实墙钟");
    }

    @Test
    public void onDemandModeViewsAreConsistent() throws Exception {
        EdapTime time = newInstance(EdapTime.Mode.ON_DEMAND);
        Instant instant = time.instant();
        LocalDateTime localDateTime = time.localDateTime();
        LocalDate localDate = time.localDate();
        OffsetDateTime offsetDateTime = time.offsetDateTime();
        ZoneId zone = time.zoneId();
        assertEquals(localDateTime, OffsetDateTime.ofInstant(instant, zone).toLocalDateTime(),
                "localDateTime 必须与 instant 在同一时区下自洽");
        assertEquals(localDate, localDateTime.toLocalDate(), "localDate 必须与 localDateTime 自洽");
        assertEquals(offsetDateTime.toLocalDateTime(), localDateTime,
                "offsetDateTime 的本地部分必须与 localDateTime 一致");
        long before = time.currentTimeMillis();
        long after = time.currentTimeMillis();
        assertTrue(after >= before, "不主动刷新的模式读数不应倒退");
    }

    @Test
    public void onDemandModeRejectsPushCallback() throws Exception {
        EdapTime time = newInstance(EdapTime.Mode.ON_DEMAND);
        UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> time.addCallback(millis -> {
                }, 0, 1, TimeUnit.MILLISECONDS));
        assertTrue(thrown.getMessage().contains("ON_DEMAND"), "异常信息要说明是不主动刷新的模式不支持");
    }

    @Test
    public void onDemandModeShutdownDoesNotFreezeClock() throws Exception {
        EdapTime time = newInstance(EdapTime.Mode.ON_DEMAND);
        long start = time.currentTimeMillis();
        time.shutdown();
        Thread.sleep(50L);
        assertTrue(time.currentTimeMillis() > start, "不主动刷新的模式没有可停的线程，时钟照常走");
    }

    @Test
    public void parseModeRecognisesBothModes() throws Exception {
        Method parse = EdapTime.class.getDeclaredMethod("parseMode", String.class);
        parse.setAccessible(true);
        assertEquals(EdapTime.Mode.ON_DEMAND, parse.invoke(null, "on-demand"));
        assertEquals(EdapTime.Mode.ON_DEMAND, parse.invoke(null, "ON-DEMAND"));
        assertEquals(EdapTime.Mode.ON_DEMAND, parse.invoke(null, " on-demand "));
        assertEquals(EdapTime.Mode.REFRESH, parse.invoke(null, "refresh"));
        assertEquals(EdapTime.Mode.REFRESH, parse.invoke(null, (Object) null));
        assertEquals(EdapTime.Mode.REFRESH, parse.invoke(null, ""));
        assertEquals(EdapTime.Mode.REFRESH, parse.invoke(null, "乱写"), "无法识别的值必须落回 refresh");
    }

    @Test
    public void modeIsLockedAfterSingletonCreated() {
        // 单例一旦创建，模式就定型了 —— 防止"半路切换"导致前后不一致
        EdapTime.instance();
        assertThrows(IllegalStateException.class, () -> EdapTime.setMode(EdapTime.Mode.ON_DEMAND));
        assertThrows(IllegalStateException.class, () -> EdapTime.setMode(EdapTime.Mode.REFRESH));
    }
}
