package com.yr.wds.xinyidai.common.cev.flood.agentdata;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

/** 只共享执行中的只读请求。成功或失败后都立即释放该参数组合。 */
final class InFlightQuery<T> {
    private final ConcurrentHashMap<List<Object>, FutureTask<T>> running = new ConcurrentHashMap<>();

    T run(Supplier<T> query, Object... parameters) {
        List<Object> key = Arrays.asList(parameters);
        FutureTask<T> task = new FutureTask<>(query::get);
        FutureTask<T> existing = running.putIfAbsent(key, task);
        if (existing == null) {
            try {
                task.run();
            } finally {
                running.remove(key, task);
            }
        } else {
            task = existing;
        }
        try {
            return task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待查询时被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException(cause);
        }
    }
}
