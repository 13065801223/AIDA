package com.aida.channel.domain;

import java.util.Locale;

/** 远程入口类型（与 chat_session.entry / agent_run.entry 同值）。 */
public enum ChannelType {

    WECHAT,
    QQ;

    public static ChannelType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("channel 不能为空");
        }
        try {
            return ChannelType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("不支持的 channel：" + raw);
        }
    }

    /** 落到 chat_session.entry / agent_run.entry 的值。 */
    public String entry() {
        return name();
    }
}
