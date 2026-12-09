package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class InFlightQueryTest {
    @Test
    void fortyOverlappingQueriesShareWorkAndOtherStationsProceed() throws Exception {
        InFlightQuery<Integer> queries = new InFlightQuery<>();
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch joined = new CountDownLatch(39);
        // 每个请求使用相等但独立的键，确认所有等待者已匹配到正在执行的请求再释放它。
        class StationKey {
            public int hashCode() { return 42; }
            public boolean equals(Object other) {
                if (!(other instanceof StationKey)) return false;
                joined.countDown();
                return true;
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(40);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            results.add(pool.submit(() -> queries.run(() -> {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("timeout");
                } catch (InterruptedException e) { throw new AssertionError(e); }
                return loads.incrementAndGet();
            }, new StationKey())));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 1; i < 40; i++) {
                results.add(pool.submit(() -> queries.run(loads::incrementAndGet, new StationKey())));
            }
            assertTrue(joined.await(5, TimeUnit.SECONDS));
            assertEquals(5, queries.run(() -> 5, "另一站").intValue());
            release.countDown();
            for (Future<Integer> result : results) assertEquals(1, result.get(5, TimeUnit.SECONDS).intValue());
            assertEquals(2, queries.run(loads::incrementAndGet, new StationKey()).intValue());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void failedQueryCanBeRetried() {
        InFlightQuery<Integer> queries = new InFlightQuery<>();
        assertThrows(IllegalArgumentException.class, () -> queries.run(() -> {
            throw new IllegalArgumentException("供应商失败");
        }, "两河口"));
        assertEquals(1, queries.run(() -> 1, "两河口").intValue());
    }
}
