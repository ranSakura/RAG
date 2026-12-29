package io.github.ransakura.rag.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.chat.entity.ChatMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessage> {

    @Select("SELECT COUNT(*) FROM kb_chat_message WHERE session_id = #{sessionId}")
    long countBySessionId(@Param("sessionId") Long sessionId);

    @Select("""
            SELECT * FROM kb_chat_message
            WHERE session_id = #{sessionId}
            ORDER BY id ASC
            LIMIT #{offset}, #{size}
            """)
    List<ChatMessage> selectPageBySessionId(@Param("sessionId") Long sessionId,
                                            @Param("offset") long offset,
                                            @Param("size") int size);

    @Select("""
            SELECT * FROM kb_chat_message
            WHERE session_id = #{sessionId} AND status = 'SUCCESS'
            ORDER BY id DESC
            LIMIT #{limit}
            """)
    List<ChatMessage> selectRecentSuccessful(@Param("sessionId") Long sessionId,
                                             @Param("limit") int limit);
}
