package io.github.ransakura.rag.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.document.entity.DocumentVersion;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DocumentVersionMapper extends BaseMapper<DocumentVersion> {
}
