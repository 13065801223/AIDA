package com.aida.taskbus;

/** 主题常量：字符串只在这里出现一次，避免各调用方写错。 */
public final class TaskTopics {

    /** 启动一次 run（定时任务到点、手动"立即执行"）。 */
    public static final String RUN_START = "run.start";

    /** 文档解析 + 切片 + 向量化（M3）。负载 {documentId}。 */
    public static final String KB_INGEST = "kb.ingest";

    /** IM 入站指令（M4）。负载 {messageId}；消费侧起一次 run。 */
    public static final String IM_INBOUND = "im.inbound";

    private TaskTopics() {
    }
}
