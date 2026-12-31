package io.github.ransakura.rag.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.ransakura.rag.document.entity.Document;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface DocumentMapper extends BaseMapper<Document> {

    @Select("""
            SELECT id FROM kb_document
            WHERE kb_id = #{kbId} AND status = 'READY'
            ORDER BY id
            """)
    List<Long> selectReadyDocumentIds(@Param("kbId") Long kbId);

    @Update("""
            UPDATE kb_document
            SET status = #{status}, error_message = NULL, updated_at = #{now}
            WHERE id = #{documentId} AND status NOT IN ('DELETING', 'DELETED')
            """)
    int updateStage(@Param("documentId") Long documentId,
                    @Param("status") String status,
                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'READY', chunk_count = #{chunkCount}, retry_count = #{retryCount},
                indexed_at = #{now}, error_message = NULL, updated_at = #{now}
            WHERE id = #{documentId} AND status NOT IN ('DELETING', 'DELETED')
            """)
    int markReady(@Param("documentId") Long documentId,
                  @Param("chunkCount") int chunkCount,
                  @Param("retryCount") int retryCount,
                  @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'READY', active_version_id = #{versionId}, summary = #{summary},
                chunk_count = #{chunkCount}, retry_count = #{retryCount},
                indexed_at = #{now}, error_message = NULL, updated_at = #{now}
            WHERE id = #{documentId} AND status NOT IN ('DELETING', 'DELETED')
            """)
    int markReadyWithVersion(@Param("documentId") Long documentId,
                             @Param("versionId") Long versionId,
                             @Param("summary") String summary,
                             @Param("chunkCount") int chunkCount,
                             @Param("retryCount") int retryCount,
                             @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET file_name = #{fileName}, file_ext = #{fileExt}, mime_type = #{mimeType},
                file_size = #{fileSize}, file_sha256 = #{fileSha256}, storage_key = #{storageKey},
                updated_at = #{now}
            WHERE id = #{documentId} AND status NOT IN ('DELETING', 'DELETED')
            """)
    int updateFileMetadata(@Param("documentId") Long documentId,
                           @Param("fileName") String fileName,
                           @Param("fileExt") String fileExt,
                           @Param("mimeType") String mimeType,
                           @Param("fileSize") long fileSize,
                           @Param("fileSha256") String fileSha256,
                           @Param("storageKey") String storageKey,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'FAILED', retry_count = #{retryCount}, error_message = #{errorMessage},
                updated_at = #{now}
            WHERE id = #{documentId} AND status NOT IN ('DELETING', 'DELETED')
            """)
    int markFailed(@Param("documentId") Long documentId,
                   @Param("retryCount") int retryCount,
                   @Param("errorMessage") String errorMessage,
                   @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'PENDING', error_message = NULL, chunk_count = 0, retry_count = 0,
                indexed_at = NULL, updated_at = #{now}
            WHERE id = #{documentId} AND status IN ('READY', 'FAILED')
            """)
    int prepareReindex(@Param("documentId") Long documentId, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'DELETING', updated_at = #{now}
            WHERE id = #{documentId} AND status IN ('PENDING', 'READY', 'FAILED')
            """)
    int markDeleting(@Param("documentId") Long documentId, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE kb_document
            SET status = 'DELETED', updated_at = #{now}
            WHERE id = #{documentId} AND status = 'DELETING'
            """)
    int markDeleted(@Param("documentId") Long documentId, @Param("now") LocalDateTime now);
}
