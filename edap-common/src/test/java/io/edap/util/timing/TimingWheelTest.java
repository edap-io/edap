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
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分层时间轮的白盒测试。
 *
 * <p>放在与被测类同一个包里，是为了直接驱动 {@link TimingWheel#advanceTo(long)} 做确定性验证 ——
 * 时间轮的精度语义（"到点即触发，不早不晚"）只有在能手动推进时钟的前提下才能测。</p>
 */
class TimingWheelTest {

    private static final AtomicInteger PENDING = new AtomicInteger();

    private static TimerTask newTask(Runnable runnable, long dueTick) {
        return new TimerTask(runnable, Runnable::run, 0L, 0L, PENDING, dueTick);
    }

    @Test
    void firesExactlyAtDueTick() {
        long[] dues = {1, 2, 3, 4, 5, 15, 16, 17, 63, 64, 65, 127, 128, 129, 1000, 16385};
        for (long due : dues) {
            // wheelSize=4, levels=3 -> span = 1 / 4 / 16 / 64，覆盖 0/1/2/溢出 四种归属
            TimingWheel wheel = new TimingWheel(1_000_000L, 3, 4);
            List<Long> fired = new ArrayList<>();
            wheel.submit(newTask(() -> fired.add(wheel.cursorTick()), due));
            wheel.drainInbox();

            for (long tick = 1; tick <= due; tick++) {
                wheel.advanceTo(tick);
            }
            assertEquals(List.of(due), fired, "due=" + due + " 必须在到期的那一个 tick 触发");
        }
    }

    @Test
    void manyTasksFireAtTheirOwnDueTickInOrder() {
        int count = 500;
        TimingWheel wheel = new TimingWheel(1_000_000L, 5, 128);
        List<Long> fired = new ArrayList<>();
        List<Long> dues = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            long due = i * 37L;
            dues.add(due);
            wheel.submit(newTask(() -> fired.add(wheel.cursorTick()), due));
        }
        wheel.drainInbox();

        long maxDue = dues.get(dues.size() - 1);
        for (long tick = 1; tick <= maxDue; tick++) {
            wheel.advanceTo(tick);
        }

        assertEquals(count, fired.size());
        List<Long> sorted = new ArrayList<>(fired);
        sorted.sort(Comparator.naturalOrder());
        assertEquals(dues, sorted, "每个任务都必须在自己的到期 tick 触发");
        assertTrue(isNonDecreasing(fired), "触发顺序必须与到期顺序一致");
    }

    @Test
    void overflowHeapTaskStillFires() {
        // levels=2, wheelSize=4 -> spanTicks = 1 / 4 / 16，delta >= 16 进溢出堆
        TimingWheel wheel = new TimingWheel(1_000_000L, 2, 4);
        List<Long> fired = new ArrayList<>();
        wheel.submit(newTask(() -> fired.add(wheel.cursorTick()), 100L));
        wheel.drainInbox();

        for (long tick = 1; tick <= 100L; tick++) {
            wheel.advanceTo(tick);
        }
        assertEquals(List.of(100L), fired);
    }

    @Test
    void cancelledTaskNeverFires() {
        TimingWheel wheel = new TimingWheel(1_000_000L, 3, 4);
        List<Long> fired = new ArrayList<>();
        TimerTask task = newTask(() -> fired.add(wheel.cursorTick()), 10L);
        wheel.submit(task);
        wheel.drainInbox();

        assertTrue(task.cancel(), "首次取消应返回 true");
        assertFalse(task.cancel(), "重复取消应返回 false");
        assertTrue(task.isCancelled());

        for (long tick = 1; tick <= 20L; tick++) {
            wheel.advanceTo(tick);
        }
        assertTrue(fired.isEmpty(), "已取消的任务不能触发");
    }

    @Test
    void cancelledAfterFireReturnsFalse() {
        TimingWheel wheel = new TimingWheel(1_000_000L, 3, 4);
        List<Long> fired = new ArrayList<>();
        TimerTask task = newTask(() -> fired.add(wheel.cursorTick()), 5L);
        wheel.submit(task);
        wheel.drainInbox();

        for (long tick = 1; tick <= 5L; tick++) {
            wheel.advanceTo(tick);
        }
        assertEquals(List.of(5L), fired);
        assertFalse(task.cancel(), "已投递的任务取消应返回 false");
    }

    @Test
    void clockJumpDoesNotLoseTasks() {
        TimingWheel wheel = new TimingWheel(1_000_000L, 5, 128);
        int count = 200;
        List<Long> fired = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            wheel.submit(newTask(() -> fired.add(wheel.cursorTick()), i * 500L));
        }
        wheel.drainInbox();

        // 一次性跳过 10 万个 tick（相当于线程被挂起 / 长 GC）
        wheel.advanceTo(100_000L);

        assertEquals(count, fired.size(), "时钟跳变不能丢任务");
        for (long tick : fired) {
            assertTrue(tick >= 100_000L, "跳变后触发时刻必须已经到达");
        }
    }

    @Test
    void differentialAgainstNaiveOracle() {
        int count = 3000;
        long seed = 20261106L;
        Random random = new Random(seed);

        TimingWheel wheel = new TimingWheel(1_000_000L, 5, 128);
        // oracle：朴素 PriorityQueue，按到期 tick 排序，每次推进到 to 就把 due <= to 的全部弹出
        PriorityQueue<long[]> oracle = new PriorityQueue<>(Comparator.comparingLong(a -> a[0]));
        long[] dues = new long[count];
        int[] wheelFireTick = new int[count];
        boolean[] wheelFired = new boolean[count];
        int[] oracleFireTick = new int[count];

        for (int i = 0; i < count; i++) {
            long due = 1 + random.nextInt(2_000_000);
            dues[i] = due;
            oracle.add(new long[]{due, i});
            final int idx = i;
            wheel.submit(newTask(() -> {
                wheelFired[idx] = true;
                wheelFireTick[idx] = (int) wheel.cursorTick();
            }, due));
        }
        wheel.drainInbox();

        long maxDue = 2_000_000L;
        long maxStep = 1000L;
        long tick = 0;
        while (tick < maxDue + maxStep) {
            long step = 1 + random.nextInt((int) maxStep);
            long to = Math.min(maxDue + maxStep, tick + step);
            if (to <= tick) {
                to = tick + 1;
            }
            wheel.advanceTo(to);
            long[] head;
            while ((head = oracle.peek()) != null && head[0] <= to) {
                oracleFireTick[(int) oracle.poll()[1]] = (int) to;
            }
            tick = to;
        }

        for (int i = 0; i < count; i++) {
            assertTrue(wheelFired[i], "任务 " + i + " 必须被触发");
            assertTrue(wheelFireTick[i] >= dues[i],
                    "任务不能早于自己的到期时刻触发: fired=" + wheelFireTick[i] + " due=" + dues[i]);
            assertTrue(wheelFireTick[i] <= oracleFireTick[i],
                    "时间轮不能比朴素实现更晚触发: wheel=" + wheelFireTick[i] + " oracle=" + oracleFireTick[i]);
        }
        assertTrue(oracle.isEmpty(), "oracle 应被清空");
    }

    private static boolean isNonDecreasing(List<Long> list) {
        for (int i = 1; i < list.size(); i++) {
            if (list.get(i) < list.get(i - 1)) {
                return false;
            }
        }
        return true;
    }
}
