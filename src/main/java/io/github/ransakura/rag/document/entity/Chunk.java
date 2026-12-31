package io.github.ransakura.rag.document.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("kb_chunk")
public class Chunk {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long kbId;
    private Long documentId;
    private Integer chunkIndex;
    private Integer paragraphNo;
    private String content;
    private String parentContent;
    private String contentHash;
    private Integer tokenCount;
    private String sectionPath;
    private Integer pageNo;
    private LocalDateTime createdAt;
}
