package com.aida.permission.store;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface ApprovalRequestMapper extends BaseMapper<ApprovalRequestEntity> {

    /**
     * 一次性消费：只有仍处于 PENDING 且未过期的行才会被更新。
     *
     * <p>返回 1 表示"这次决策抢到了"，0 表示已被别人处理或已过期——
     * 这是审批单不可复用的硬保证（不是先查后改的软检查）。</p>
     */
    @Update("""
            UPDATE approval_request
               SET status = #{status},
                   decided_by = #{decidedBy},
                   decided_at = #{decidedAt},
                   comment = #{comment}
             WHERE id = #{id}
               AND status = 'PENDING'
               AND expires_at > #{now}
            """)
    int consume(@Param("id") String id,
                @Param("status") String status,
                @Param("decidedBy") String decidedBy,
                @Param("decidedAt") LocalDateTime decidedAt,
                @Param("comment") String comment,
                @Param("now") LocalDateTime now);

    /** run 被判定中断时，把它挂着的审批单一起作废（否则用户点批准会打到死 run 上）。 */
    @Update("""
            UPDATE approval_request
               SET status = 'EXPIRED',
                   decided_at = #{now},
                   comment = #{comment}
             WHERE run_id = #{runId}
               AND status = 'PENDING'
            """)
    int expireByRun(@Param("runId") String runId,
                    @Param("now") LocalDateTime now,
                    @Param("comment") String comment);

    /** 超时清理：把过期的 PENDING 置为 EXPIRED（幂等，可重复执行）。 */
    @Update("""
            UPDATE approval_request
               SET status = 'EXPIRED',
                   decided_at = #{now},
                   comment = COALESCE(comment, '审批超时自动拒绝')
             WHERE status = 'PENDING'
               AND expires_at <= #{now}
            """)
    int expireOverdue(@Param("now") LocalDateTime now);
}
