package io.github.ransakura.rag.kb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.kb.entity.KnowledgeBase;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBase> {
}
