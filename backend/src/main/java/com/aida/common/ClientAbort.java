package com.aida.common;

import java.io.EOFException;

/**
 * 判断异常是不是"对端已断开"。
 *
 * <p>SSE 长连接上，浏览器刷新/关标签/切网都会让服务端下一次 flush 抛异常。异常类型
 * 在三层包装之间漂移（Tomcat {@code ClientAbortException}、Spring
 * {@code AsyncRequestNotUsableException}、裸 {@code IOException("Broken pipe")}），
 * 只有沿 cause 链找类名 + 消息才稳。</p>
 *
 * <p>用途单一：决定"安静收尾"还是"当作真错误记 warn"，不参与业务判断。</p>
 */
public final class ClientAbort {

    private ClientAbort() {
    }

    public static boolean isClientAbort(Throwable error) {
        Throwable current = error;
        int guard = 0;
        while (current != null && guard++ < 16) {
            if (current instanceof EOFException) {
                return true;
            }
            String name = current.getClass().getName();
            if (name.endsWith("AsyncRequestNotUsableException")
                    || name.endsWith("ClientAbortException")
                    || name.endsWith("SocketException")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("Broken pipe")
                    || message.contains("Connection reset")
                    || message.contains("Connection aborted")
                    || message.contains("An established connection was aborted"))) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }
}
