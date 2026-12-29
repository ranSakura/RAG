package io.github.ransakura.rag.ingest.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface IngestTaskMapper extends BaseMapper<IngestTask> {
}
