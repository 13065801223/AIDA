package com.aida.common;

/**
 * traceId 的读写入口，底层是 SLF4J MDC。
 */
public final class TraceIdHolder {

    public static final String MDC_KEY = "traceId";
    public static final String HEADER = "X-Trace-Id";

    private TraceIdHolder() {
    }

    /**
     * 当前线程绑定的 traceId；异步线程必须自己 {@link #bind(String)} 一次。
     */
    public static String current() {
        String value = org.slf4j.MDC.get(MDC_KEY);
        return value == null ? "" : value;
    }

    public static void bind(String traceId) {
        org.slf4j.MDC.put(MDC_KEY, traceId);
    }

    public static void clear() {
        org.slf4j.MDC.remove(MDC_KEY);
    }

    public static String newTraceId() {
        return Ulid.next();
    }
}
