package io.github.ransakura.rag.ingest.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface IngestTaskMapper extends BaseMapper<IngestTask> {

    @Update("""
            UPDATE kb_ingest_task
            SET status = 'PROCESSING', attempt = attempt + 1, started_at = #{now},
                finished_at = NULL, error_message = NULL, updated_at = #{now}
            WHERE id = #{taskId} AND status = 'PENDING' AND attempt < max_attempts
            """)
    int claim(@Param("taskId") Long taskId, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_ingest_task
            SET status = 'SUCCESS', finished_at = #{now}, error_message = NULL, updated_at = #{now}
            WHERE id = #{taskId} AND status = 'PROCESSING'
            """)
    int markSuccess(@Param("taskId") Long taskId, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_ingest_task
            SET status = 'FAILED', finished_at = #{now}, error_message = #{errorMessage}, updated_at = #{now}
            WHERE id = #{taskId} AND status IN ('PENDING', 'PROCESSING')
            """)
    int markFailed(@Param("taskId") Long taskId,
                   @Param("errorMessage") String errorMessage,
                   @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_ingest_task
            SET status = 'PENDING', started_at = NULL, finished_at = NULL,
                error_message = #{reason}, updated_at = #{now}
            WHERE id = #{taskId} AND status = 'PROCESSING' AND attempt < max_attempts
            """)
    int resetStaleProcessing(@Param("taskId") Long taskId,
                             @Param("reason") String reason,
                             @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_ingest_task
            SET status = 'FAILED', finished_at = #{now}, error_message = #{reason}, updated_at = #{now}
            WHERE id = #{taskId} AND status = 'PENDING'
            """)
    int failPending(@Param("taskId") Long taskId,
                    @Param("reason") String reason,
                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_ingest_task
            SET publish_attempts = publish_attempts + 1, updated_at = #{now}
            WHERE id = #{taskId} AND status = 'PENDING'
            """)
    int incrementPublishAttempts(@Param("taskId") Long taskId, @Param("now") LocalDateTime now);

    @Update("UPDATE kb_ingest_task SET updated_at = #{now} WHERE id = #{taskId}")
    int touch(@Param("taskId") Long taskId, @Param("now") LocalDateTime now);

    @Delete("DELETE FROM kb_ingest_task WHERE document_id = #{documentId}")
    int deleteByDocument(@Param("documentId") Long documentId);
}
