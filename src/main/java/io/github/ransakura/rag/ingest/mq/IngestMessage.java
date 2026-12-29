package io.github.ransakura.rag.ingest.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class IngestMessage {

    private Long taskId;
    private Long documentId;
    private Long kbId;
    private Integer attempt;
    private String traceId;
}
