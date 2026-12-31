package io.github.ransakura.rag.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.ransakura.rag.document.chunk.TextChunk;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

@Service
@RequiredArgsConstructor
public class ChunkStoreService {

    private final ChunkMapper chunkMapper;

    @Transactional(rollbackFor = Exception.class)
    public List<Chunk> replaceChunks(Long kbId, Long documentId, List<TextChunk> chunks) {
        chunkMapper.delete(Wrappers.<Chunk>lambdaQuery().eq(Chunk::getDocumentId, documentId));
        List<Chunk> saved = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            Chunk entity = new Chunk();
            entity.setKbId(kbId);
            entity.setDocumentId(documentId);
            entity.setChunkIndex(i);
            entity.setParagraphNo(chunk.paragraphNo());
            entity.setContent(chunk.content());
            entity.setParentContent(chunk.parentContent());
            entity.setContentHash(sha256(chunk.content()));
            entity.setTokenCount(chunk.tokenCount());
            entity.setSectionPath(chunk.sectionPath());
            entity.setPageNo(chunk.pageNo());
            chunkMapper.insert(entity);
            saved.add(entity);
        }
        return saved;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteByDocument(Long documentId) {
        chunkMapper.delete(Wrappers.<Chunk>lambdaQuery().eq(Chunk::getDocumentId, documentId));
    }

    private String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 不支持 SHA-256", ex);
        }
    }
}
