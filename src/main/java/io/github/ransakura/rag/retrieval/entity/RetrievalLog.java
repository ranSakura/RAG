package io.github.ransakura.rag.retrieval.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 检索审计行。只记录已完成的检索（含零命中/拒答路径），异常请求由指标和日志覆盖。
 */
@Data
@TableName("kb_retrieval_log")
public class RetrievalLog {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String traceId;
    private Long kbId;
    private Long userId;
    private Long sessionId;
    private String queryText;
    private String mode;
    private Boolean rerank;
    private Integer topK;
    private Integer latencyMs;
    private Integer hitCount;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
