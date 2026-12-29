package io.github.ransakura.rag.kb.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseCreateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseUpdateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseVO;
import io.github.ransakura.rag.kb.entity.KnowledgeBase;
import io.github.ransakura.rag.kb.enums.Visibility;
import io.github.ransakura.rag.kb.mapper.KnowledgeBaseMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class KnowledgeBaseService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final DocumentMapper documentMapper;

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseVO create(Long ownerId, KnowledgeBaseCreateRequest request) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setOwnerId(ownerId);
        kb.setName(normalizeName(request.name()));
        kb.setDescription(checkDescription(request.description()));
        kb.setVisibility(request.visibility() == null ? Visibility.PRIVATE.name() : request.visibility().name());
        knowledgeBaseMapper.insert(kb);
        return KnowledgeBaseVO.from(kb, 0L);
    }

    public PageResult<KnowledgeBaseVO> list(Long userId, int page, int size) {
        Page<KnowledgeBase> result = knowledgeBaseMapper.selectPage(
                new Page<>(page, size),
                Wrappers.<KnowledgeBase>lambdaQuery()
                        .and(wrapper -> wrapper.eq(KnowledgeBase::getOwnerId, userId)
                                .or()
                                .eq(KnowledgeBase::getVisibility, Visibility.PUBLIC.name()))
                        .orderByDesc(KnowledgeBase::getCreatedAt)
                        .orderByDesc(KnowledgeBase::getId));
        List<KnowledgeBaseVO> records = result.getRecords().stream()
                .map(kb -> KnowledgeBaseVO.from(kb, countLiveDocuments(kb.getId())))
                .toList();
        return PageResult.of(page, size, result.getTotal(), records);
    }

    public KnowledgeBaseVO get(Long kbId, Long userId) {
        KnowledgeBase kb = requireReadable(kbId, userId);
        return KnowledgeBaseVO.from(kb, countLiveDocuments(kbId));
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseVO update(Long kbId, Long userId, KnowledgeBaseUpdateRequest request) {
        requireOwned(kbId, userId);
        LambdaUpdateWrapper<KnowledgeBase> update = Wrappers.<KnowledgeBase>lambdaUpdate().eq(KnowledgeBase::getId, kbId);
        boolean changed = false;
        if (request.name() != null) {
            update.set(KnowledgeBase::getName, normalizeName(request.name()));
            changed = true;
        }
        if (request.description() != null) {
            update.set(KnowledgeBase::getDescription, checkDescription(request.description()));
            changed = true;
        }
        if (request.visibility() != null) {
            update.set(KnowledgeBase::getVisibility, request.visibility().name());
            changed = true;
        }
        if (!changed) {
            throw new BizException(ErrorCode.PARAM_ERROR, "没有可更新的字段");
        }
        update.set(KnowledgeBase::getUpdatedAt, TimeUtils.now());
        knowledgeBaseMapper.update(null, update);
        KnowledgeBase updated = knowledgeBaseMapper.selectById(kbId);
        if (updated == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
        }
        return KnowledgeBaseVO.from(updated, countLiveDocuments(kbId));
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long kbId, Long userId) {
        requireOwned(kbId, userId);
        if (countLiveDocuments(kbId) > 0) {
            throw new BizException(ErrorCode.CONFLICT, "知识库下仍有文档，无法删除");
        }
        knowledgeBaseMapper.deleteById(kbId);
    }

    /**
     * PUBLIC 知识库凡登录用户可读；PRIVATE 仅所有者可读。对其他人的 PRIVATE 资源统一按不存在处理，避免泄露。
     */
    public KnowledgeBase requireReadable(Long kbId, Long userId) {
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
        }
        if (Visibility.PRIVATE.name().equals(kb.getVisibility()) && !Objects.equals(kb.getOwnerId(), userId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
        }
        return kb;
    }

    /**
     * 检索接口使用的可读校验：知识库存在但对当前用户不可读时返回 4030，
     * 以便检索 API 的验收能区分“不存在”和“无权限”；知识库详情等既有接口仍沿用 4040 防枚举。
     */
    public KnowledgeBase requireReadableForRetrieval(Long kbId, Long userId) {
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
        }
        if (Visibility.PRIVATE.name().equals(kb.getVisibility()) && !Objects.equals(kb.getOwnerId(), userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权限访问该知识库");
        }
        return kb;
    }

    /**
     * 写操作仅所有者；PUBLIC 下非所有者返回 4030，PRIVATE 下非所有者仍按不存在处理。
     */
    public KnowledgeBase requireOwned(Long kbId, Long userId) {
        KnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
        }
        if (!Objects.equals(kb.getOwnerId(), userId)) {
            if (Visibility.PRIVATE.name().equals(kb.getVisibility())) {
                throw new BizException(ErrorCode.NOT_FOUND, "知识库不存在");
            }
            throw new BizException(ErrorCode.FORBIDDEN, "只有知识库所有者可以执行该操作");
        }
        return kb;
    }

    private long countLiveDocuments(Long kbId) {
        Long count = documentMapper.selectCount(Wrappers.<Document>lambdaQuery()
                .eq(Document::getKbId, kbId)
                .ne(Document::getStatus, DocumentStatus.DELETED.name()));
        return count == null ? 0L : count;
    }

    private String normalizeName(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "知识库名称不能为空");
        }
        String trimmed = name.trim();
        if (trimmed.length() > 64) {
            throw new BizException(ErrorCode.PARAM_ERROR, "知识库名称不能超过 64 个字符");
        }
        return trimmed;
    }

    private String checkDescription(String description) {
        if (description != null && description.length() > 512) {
            throw new BizException(ErrorCode.PARAM_ERROR, "知识库描述不能超过 512 个字符");
        }
        return description;
    }
}
