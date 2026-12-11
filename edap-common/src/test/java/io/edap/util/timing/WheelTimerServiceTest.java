/*
 * Copyright (c) 2019 louis.lu
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.edap.util.timing;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WheelTimerService} 的黑盒测试（真实时钟）。
 */
class WheelTimerServiceTest {

    @Test
    void scheduleFiresAfterDelay() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            long start = System.nanoTime();
            service.schedule(latch::countDown, 50, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(3, TimeUnit.SECONDS), "任务必须在延迟后触发");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs >= 45L, "不能早于延迟触发，实际 " + elapsedMs + "ms");
        } finally {
            service.close();
        }
    }

    @Test
    void cancelledTaskNeverRuns() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            AtomicInteger counter = new AtomicInteger();
            TimerHandle handle = service.schedule(counter::incrementAndGet, 100, TimeUnit.MILLISECONDS);
            assertTrue(handle.cancel());
            assertFalse(handle.cancel(), "重复取消应返回 false");
            assertTrue(handle.isCancelled());
            Thread.sleep(300);
            assertEquals(0, counter.get(), "已取消的任务不能执行");
            assertEquals(0, service.pendingCount());
        } finally {
            service.close();
        }
    }

    @Test
    void exceptionDoesNotAffectOtherTasks() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            service.schedule(() -> {
                throw new IllegalStateException("boom");
            }, 20, TimeUnit.MILLISECONDS);
            service.schedule(latch::countDown, 40, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(3, TimeUnit.SECONDS), "抛异常的任务不能影响其它任务");
        } finally {
            service.close();
        }
    }

    @Test
    void fixedRateDoesNotDrift() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            long periodMs = 20L;
            List<Long> fireTimes = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch latch = new CountDownLatch(12);
            service.scheduleAtFixedRate(() -> {
                fireTimes.add(System.nanoTime());
                latch.countDown();
                try {
                    // 执行耗时超过一半周期：按"上次完成时刻"续期的实现会累积漂移
                    Thread.sleep(12L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);

            assertTrue(latch.await(5, TimeUnit.SECONDS), "固定频率任务应按期执行");
            Thread.sleep(50L);

            List<Long> snapshot = new ArrayList<>(fireTimes);
            long span = snapshot.get(snapshot.size() - 1) - snapshot.get(0);
            long expected = (snapshot.size() - 1) * periodMs * 1_000_000L;
            // 允许一个周期的抖动，但不允许随周期数线性累积
            assertTrue(Math.abs(span - expected) <= periodMs * 1_000_000L * 1.5,
                    "固定频率不应漂移: 实际跨度 " + span / 1_000_000 + "ms, 期望 " + expected / 1_000_000 + "ms");
        } finally {
            service.close();
        }
    }

    @Test
    void closedServiceDeliversNothing() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        AtomicInteger counter = new AtomicInteger();
        service.schedule(counter::incrementAndGet, 200, TimeUnit.MILLISECONDS);
        service.close();
        Thread.sleep(400);
        assertEquals(0, counter.get(), "关闭后不得再投递任务");
        assertEquals(0, service.pendingCount());
    }

    @Test
    void pendingCountTracksRegistrations() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            assertEquals(0, service.pendingCount());
            CountDownLatch latch = new CountDownLatch(2);
            service.schedule(latch::countDown, 30, TimeUnit.MILLISECONDS);
            service.schedule(latch::countDown, 30, TimeUnit.MILLISECONDS);
            assertEquals(2, service.pendingCount());
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 3000L;
            while (service.pendingCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(0, service.pendingCount());
        } finally {
            service.close();
        }
    }

    /**
     * 执行器抛异常时，同桶的其它任务不能被一起吞掉，pendingCount 也必须归零。
     *
     * <p>三个任务用同一个延迟注册 ⇒ 同一个 tick 到期 ⇒ 落在同一个桶里，
     * 会被同一次 drain 取出。第一个任务的执行器直接抛异常，
     * 用来复现"异常穿出桶遍历 ⇒ 整桶任务丢失 + pending 永久泄漏"。</p>
     */
    @Test
    void explodingExecutorDoesNotLoseSiblingTasks() throws Exception {
        Executor exploding = command -> {
            throw new IllegalStateException("executor exploded");
        };
        // wheelSize=4 / levels=3：覆盖 16 tick，100ms 的任务会下沉到更细的层再回来，
        // 但三个任务始终同 tick、同槽 ⇒ 同一次 drain
        WheelTimerService service = new WheelTimerService(new NanoTickSource(), Runnable::run,
                1_000_000L, 3, 4);
        try {
            CountDownLatch latch = new CountDownLatch(2);
            service.schedule(latch::countDown, 20, TimeUnit.MILLISECONDS, exploding);
            service.schedule(latch::countDown, 20, TimeUnit.MILLISECONDS);
            service.schedule(latch::countDown, 20, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(3, TimeUnit.SECONDS), "执行器抛异常不能拖垮同桶的其它任务");
            long deadline = System.currentTimeMillis() + 3000L;
            while (service.pendingCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(0, service.pendingCount(), "pendingCount 必须归零，不能泄漏");
        } finally {
            service.close();
        }
    }

    @Test
    void cancelAfterFireDoesNotReportCancelled() throws Exception {
        WheelTimerService service = WheelTimerService.create();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            TimerHandle handle = service.schedule(latch::countDown, 20, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertFalse(handle.cancel(), "已投递的任务取消应返回 false");
            assertFalse(handle.isCancelled(), "已执行的任务不能被报告成已取消");
        } finally {
            service.close();
        }
    }
}
