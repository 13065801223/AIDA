package com.aida.taskbus.store;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TaskMessageMapper extends BaseMapper<TaskMessageEntity> {
}
