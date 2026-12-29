package io.github.ransakura.rag.kb.service;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseCreateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseUpdateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseVO;
import io.github.ransakura.rag.kb.entity.KnowledgeBase;
import io.github.ransakura.rag.kb.enums.Visibility;
import io.github.ransakura.rag.kb.mapper.KnowledgeBaseMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KnowledgeBaseServiceTest {

    @Mock
    private KnowledgeBaseMapper knowledgeBaseMapper;

    @Mock
    private DocumentMapper documentMapper;

    @InjectMocks
    private KnowledgeBaseService knowledgeBaseService;

    @Test
    void shouldCreatePrivateKnowledgeBaseAndTrimName() {
        when(knowledgeBaseMapper.insert(any(KnowledgeBase.class))).thenAnswer(invocation -> {
            KnowledgeBase kb = invocation.getArgument(0);
            kb.setId(5L);
            return 1;
        });

        KnowledgeBaseVO view = knowledgeBaseService.create(2L,
                new KnowledgeBaseCreateRequest("  My KB  ", "description", null));

        assertEquals(5L, view.id());
        assertEquals("My KB", view.name());
        assertEquals(2L, view.ownerId());
        assertEquals(Visibility.PRIVATE.name(), view.visibility());
        assertEquals(0L, view.documentCount());
    }

    @Test
    void shouldHidePrivateKnowledgeBaseFromOtherUsers() {
        KnowledgeBase kb = kb(1L, 10L, Visibility.PRIVATE);
        when(knowledgeBaseMapper.selectById(1L)).thenReturn(kb);

        BizException ex = assertThrows(BizException.class, () -> knowledgeBaseService.requireReadable(1L, 20L));

        assertEquals(ErrorCode.NOT_FOUND.getCode(), ex.getErrorCode().getCode());
    }

    @Test
    void shouldAllowReadingPublicKnowledgeBase() {
        KnowledgeBase kb = kb(1L, 10L, Visibility.PUBLIC);
        when(knowledgeBaseMapper.selectById(1L)).thenReturn(kb);

        assertSame(kb, knowledgeBaseService.requireReadable(1L, 20L));
    }

    @Test
    void shouldForbidWritesToPublicKnowledgeBaseOwnedByAnotherUser() {
        KnowledgeBase kb = kb(1L, 10L, Visibility.PUBLIC);
        when(knowledgeBaseMapper.selectById(1L)).thenReturn(kb);

        BizException ex = assertThrows(BizException.class, () -> knowledgeBaseService.requireOwned(1L, 20L));

        assertEquals(ErrorCode.FORBIDDEN.getCode(), ex.getErrorCode().getCode());
    }

    @Test
    void shouldRejectDeletingKnowledgeBaseWithDocuments() {
        KnowledgeBase kb = kb(1L, 10L, Visibility.PRIVATE);
        when(knowledgeBaseMapper.selectById(1L)).thenReturn(kb);
        when(documentMapper.selectCount(any())).thenReturn(1L);

        BizException ex = assertThrows(BizException.class, () -> knowledgeBaseService.delete(1L, 10L));

        assertEquals(ErrorCode.CONFLICT.getCode(), ex.getErrorCode().getCode());
        verify(knowledgeBaseMapper, never()).deleteById(any(Long.class));
    }

    @Test
    void shouldRejectEmptyUpdatePatch() {
        KnowledgeBase kb = kb(1L, 10L, Visibility.PRIVATE);
        when(knowledgeBaseMapper.selectById(1L)).thenReturn(kb);

        BizException ex = assertThrows(BizException.class,
                () -> knowledgeBaseService.update(1L, 10L, new KnowledgeBaseUpdateRequest(null, null, null)));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getErrorCode().getCode());
    }

    private KnowledgeBase kb(Long id, Long ownerId, Visibility visibility) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(id);
        kb.setOwnerId(ownerId);
        kb.setName("kb");
        kb.setVisibility(visibility.name());
        return kb;
    }
}
