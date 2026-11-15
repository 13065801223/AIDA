package com.aida.run.mapper;

import com.aida.run.entity.RunEventEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RunEventMapper extends BaseMapper<RunEventEntity> {

    /**
     * 当前最大 seq（没有事件时返回 0）。
     *
     * <p>前端刷新页面后要用它作为 {@code lastEventId} 的起点：小于它的都当历史，
     * 避免把已经渲染过的文本再补一遍。</p>
     */
    @Select("SELECT COALESCE(MAX(seq), 0) FROM run_event WHERE run_id = #{runId}")
    long maxSeq(@Param("runId") String runId);
}
