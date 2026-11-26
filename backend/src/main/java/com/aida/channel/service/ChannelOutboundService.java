package com.aida.channel.service;

import com.aida.config.AidaProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 回传文本的切段。
 *
 * <p>微信/QQ 单条消息都有长度上限（微信约 2048 字），超长必须切；但切成碎片后
 * 用户看到的第一屏应该是"这段内容讲了什么"，所以首段带摘要、并标注总段数。</p>
 *
 * <p>摘要用前 N 字截断而不是调模型：远程回传本来就慢，为了一个摘要再花一次模型调用
 * 不划算，也不稳定。</p>
 */
@Service
public class ChannelOutboundService {

    private static final int SUMMARY_CHARS = 60;

    private final AidaProperties props;

    public ChannelOutboundService(AidaProperties props) {
        this.props = props;
    }

    public List<String> split(String text) {
        String content = text == null ? "" : text.strip();
        if (content.isEmpty()) {
            return List.of("(空回复)");
        }
        int size = Math.max(200, props.getChannel().getOutboundChunkSize());
        if (content.length() <= size) {
            return List.of(content);
        }
        List<String> raw = hardSplit(content, size);
        int total = raw.size();
        List<String> result = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            String segment = raw.get(i);
            if (i == 0) {
                String summary = content.substring(0, Math.min(SUMMARY_CHARS, content.length())).replace("\n", " ");
                result.add("【摘要】" + summary + (content.length() > SUMMARY_CHARS ? "…" : "")
                        + "\n（全文 " + total + " 段，这是第 1 段）\n\n" + segment);
            } else {
                result.add("（第 " + (i + 1) + "/" + total + " 段）\n" + segment);
            }
        }
        return result;
    }

    /** 优先在换行处断开；找不到换行就硬切。 */
    List<String> hardSplit(String content, int size) {
        List<String> segments = new ArrayList<>();
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(start + size, content.length());
            if (end < content.length()) {
                int newline = content.lastIndexOf('\n', end);
                if (newline > start + size / 2) {
                    end = newline + 1;
                }
            }
            segments.add(content.substring(start, end));
            start = end;
        }
        return segments;
    }
}
