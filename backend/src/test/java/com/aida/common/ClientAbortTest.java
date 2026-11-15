package com.aida.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 断连判定单测。
 *
 * <p>这类判断的回归成本很低、噪音成本很高：判错一次就会把"用户刷新页面"记成
 * ERROR 堆栈（或者把真错误吞成 debug）。所以固定四种包装形态各测一次。</p>
 */
class ClientAbortTest {

    @Test
    @DisplayName("Tomcat 的 ClientAbortException 直接命中")
    void detectsClientAbortException() {
        assertThat(ClientAbort.isClientAbort(new IOException("连接被重置"))).isFalse();
        assertThat(ClientAbort.isClientAbort(
                new org.apache.catalina.connector.ClientAbortException("Connection reset by peer"))).isTrue();
    }

    @Test
    @DisplayName("Spring 的 AsyncRequestNotUsableException 命中")
    void detectsAsyncRequestNotUsable() {
        assertThat(ClientAbort.isClientAbort(
                new org.springframework.web.context.request.async.AsyncRequestNotUsableException(
                        "ServletOutputStream failed to flush"))).isTrue();
    }

    @Test
    @DisplayName("裸 IOException(\"Broken pipe\") 以及任意层包装都能识别")
    void detectsBareIoMessageThroughCauses() {
        IOException pipe = new IOException("Broken pipe");
        assertThat(ClientAbort.isClientAbort(pipe)).isTrue();
        // 套两层包装（Spring 实际栈就是 IOException → ClientAbort → Lifecycle…）
        RuntimeException wrapped = new RuntimeException("emit failed", new IllegalStateException(pipe));
        assertThat(ClientAbort.isClientAbort(wrapped)).isTrue();
    }

    @Test
    @DisplayName("业务异常不能被误判成断连")
    void businessErrorIsNotClientAbort() {
        assertThat(ClientAbort.isClientAbort(new IllegalArgumentException("参数不合法"))).isFalse();
        assertThat(ClientAbort.isClientAbort(new BizException(ErrorCode.MODEL_NOT_CONFIGURED))).isFalse();
    }

    @Test
    @DisplayName("null 与自引用 cause 不会死循环")
    void handlesNullAndSelfReference() {
        assertThat(ClientAbort.isClientAbort(null)).isFalse();
        IOException loop = new IOException("x") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };
        assertThat(ClientAbort.isClientAbort(loop)).isFalse();
    }
}
