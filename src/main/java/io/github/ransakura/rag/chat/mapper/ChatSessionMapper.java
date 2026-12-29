package io.github.ransakura.rag.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.chat.entity.ChatSession;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSession> {

    @Select("""
            SELECT * FROM kb_chat_session
            WHERE kb_id = #{kbId} AND user_id = #{userId}
            ORDER BY updated_at DESC, id DESC
            LIMIT #{offset}, #{size}
            """)
    List<ChatSession> selectPageByKbAndUser(@Param("kbId") Long kbId,
                                           @Param("userId") Long userId,
                                           @Param("offset") long offset,
                                           @Param("size") int size);

    @Select("SELECT COUNT(*) FROM kb_chat_session WHERE kb_id = #{kbId} AND user_id = #{userId}")
    long countByKbAndUser(@Param("kbId") Long kbId, @Param("userId") Long userId);

    @Update("UPDATE kb_chat_session SET updated_at = #{now} WHERE id = #{sessionId}")
    int touch(@Param("sessionId") Long sessionId, @Param("now") LocalDateTime now);
}
