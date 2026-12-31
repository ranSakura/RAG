package io.github.ransakura.rag.document.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_document_version")
public class DocumentVersion {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long kbId;
    private Long documentId;
    private Integer versionNo;
    private String fileName;
    private String fileExt;
    private String mimeType;
    private Long fileSize;
    private String fileSha256;
    private String storageKey;
    private String status;
    private Integer chunkCount;
    private String summary;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;

    private LocalDateTime activatedAt;
}
