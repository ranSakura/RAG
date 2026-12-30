package io.github.ransakura.rag.retrieval.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.retrieval.entity.RetrievalLog;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface RetrievalLogMapper extends BaseMapper<RetrievalLog> {
}
