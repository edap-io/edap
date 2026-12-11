package io.edap.util.timing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Timers} 平台共享定时服务入口的测试。
 */
public class TimersTest {

    @AfterEach
    public void tearDown() {
        Timers.close();
    }

    @Test
    public void getReturnsSameInstance() {
        TimerService a = Timers.get();
        TimerService b = Timers.get();
        assertSame(a, b, "平台定时服务必须是同一个实例");
    }

    @Test
    public void isCreatedReflectsLifecycle() {
        assertFalse(Timers.isCreated(), "没 get 过就不该有实例");
        Timers.get();
        assertTrue(Timers.isCreated());
        Timers.close();
        assertFalse(Timers.isCreated(), "close 之后引用要清掉");
    }

    @Test
    public void closeIsIdempotentAndAllowsRecreate() {
        Timers.close();
        Timers.close();
        TimerService first = Timers.get();
        Timers.close();
        TimerService second = Timers.get();
        assertNotSame(first, second, "close 之后应该能重建一个");
    }

    @Test
    public void platformServiceActuallyRunsTasks() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Timers.get().schedule(latch::countDown, 10, TimeUnit.MILLISECONDS);
        assertTrue(latch.await(2, TimeUnit.SECONDS), "平台定时服务必须能真的把任务跑起来");
    }

    @Test
    public void closeCancelsPendingTasks() throws Exception {
        TimerService svc = Timers.get();
        AtomicInteger fired = new AtomicInteger();
        svc.schedule(() -> fired.incrementAndGet(), 5, TimeUnit.SECONDS);
        Timers.close();
        Thread.sleep(200L);
        assertEquals(0, fired.get(), "关掉平台实例后待处理任务不应再执行");
    }
}
