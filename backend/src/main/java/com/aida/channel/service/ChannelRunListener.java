package com.aida.channel.service;

import com.aida.channel.store.ChannelMessageEntity;
import com.aida.channel.store.ChannelMessageMapper;
import com.aida.common.event.RunFinishedEvent;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * run 进入终态 → 回写 IM 消息状态。
 *
 * <p>M4 实测发现的问题：普通指令起完 run 后，{@code channel_message.status} 一直停在
 * {@code PROCESSING}——只有"口令验证通过"那条路径会调 {@code markDone}。渠道页的"最近消息"
 * 因此永远显示"处理中"，排查时也分不清是卡住还是跑完了。</p>
 *
 * <p>这里订阅 run 的终态事件补上回写。用条件更新（只改 PROCESSING 的行）避免覆盖：
 * 口令路径已经写过 DONE 的消息不会被二次改写。</p>
 */
@Component
public class ChannelRunListener {

    private static final Logger log = LoggerFactory.getLogger(ChannelRunListener.class);

    private final ChannelMessageMapper mapper;

    public ChannelRunListener(ChannelMessageMapper mapper) {
        this.mapper = mapper;
    }

    @EventListener
    public void onRunFinished(RunFinishedEvent event) {
        if (event.runId() == null || event.runId().isBlank()) {
            return;
        }
        boolean ok = "COMPLETED".equalsIgnoreCase(event.status());
        ChannelMessageEntity patch = new ChannelMessageEntity();
        patch.setStatus(ok ? "DONE" : "FAILED");
        patch.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        int rows = mapper.update(patch, Wrappers.<ChannelMessageEntity>lambdaUpdate()
                .eq(ChannelMessageEntity::getRunId, event.runId())
                .eq(ChannelMessageEntity::getStatus, "PROCESSING"));
        if (rows > 0) {
            log.debug("IM 消息状态回写：run={} status={} rows={}", event.runId(), event.status(), rows);
        }
    }
}
