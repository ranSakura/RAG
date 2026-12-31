package io.github.ransakura.rag.ingest.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_ingest_task")
public class IngestTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long documentId;

    private Long versionId;

    private Long kbId;

    private Integer chunkSize;

    private Integer chunkOverlap;

    private Integer parentSize;

    private String status;

    private Integer attempt;

    private Integer maxAttempts;

    private Integer publishAttempts;

    private String errorMessage;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
