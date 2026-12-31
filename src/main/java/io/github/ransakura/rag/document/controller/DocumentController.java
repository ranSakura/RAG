package io.github.ransakura.rag.document.controller;

import io.github.ransakura.rag.auth.security.AuthUser;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.common.web.Result;
import io.github.ransakura.rag.document.dto.ChunkVO;
import io.github.ransakura.rag.document.dto.DocumentFileContent;
import io.github.ransakura.rag.document.dto.DocumentUploadResponse;
import io.github.ransakura.rag.document.dto.DocumentVO;
import io.github.ransakura.rag.document.dto.DocumentVersionVO;
import io.github.ransakura.rag.document.service.DocumentService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
@Validated
@RequiredArgsConstructor
public class DocumentController {

    private final DocumentService documentService;

    @PostMapping(value = "/knowledge-bases/{kbId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<DocumentUploadResponse> upload(@AuthenticationPrincipal AuthUser authUser,
                                                 @PathVariable Long kbId,
                                                 @RequestPart("file") MultipartFile file) {
        return Result.success(documentService.upload(kbId, requireUser(authUser).id(), file));
    }

    @GetMapping("/knowledge-bases/{kbId}/documents")
    public Result<PageResult<DocumentVO>> list(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable Long kbId,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "page 必须大于等于 1") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size 必须大于等于 1")
            @Max(value = 100, message = "size 不能超过 100") int size) {
        return Result.success(documentService.list(kbId, requireUser(authUser).id(), page, size));
    }

    @GetMapping("/documents/{documentId}")
    public Result<DocumentVO> get(@AuthenticationPrincipal AuthUser authUser, @PathVariable Long documentId) {
        return Result.success(documentService.get(documentId, requireUser(authUser).id()));
    }

    @GetMapping("/documents/{documentId}/chunks")
    public Result<PageResult<ChunkVO>> chunks(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable Long documentId,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "page 必须大于等于 1") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size 必须大于等于 1")
            @Max(value = 100, message = "size 不能超过 100") int size) {
        return Result.success(documentService.listChunks(documentId, requireUser(authUser).id(), page, size));
    }

    @PostMapping(value = "/documents/{documentId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<DocumentUploadResponse> uploadVersion(@AuthenticationPrincipal AuthUser authUser,
                                                        @PathVariable Long documentId,
                                                        @RequestPart("file") MultipartFile file) {
        return Result.success(documentService.uploadVersion(documentId, requireUser(authUser).id(), file));
    }

    @GetMapping("/documents/{documentId}/versions")
    public Result<java.util.List<DocumentVersionVO>> versions(@AuthenticationPrincipal AuthUser authUser,
                                                               @PathVariable Long documentId) {
        return Result.success(documentService.listVersions(documentId, requireUser(authUser).id()));
    }

    @PostMapping("/documents/{documentId}/versions/{versionId}/rollback")
    public Result<DocumentUploadResponse> rollback(@AuthenticationPrincipal AuthUser authUser,
                                                   @PathVariable Long documentId,
                                                   @PathVariable Long versionId) {
        return Result.success(documentService.rollback(documentId, versionId, requireUser(authUser).id()));
    }

    @GetMapping("/documents/{documentId}/file")
    public ResponseEntity<byte[]> file(@AuthenticationPrincipal AuthUser authUser,
                                       @PathVariable Long documentId) {
        DocumentFileContent content = documentService.readContent(documentId, requireUser(authUser).id());
        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        if (content.mimeType() != null && !content.mimeType().isBlank()) {
            mediaType = MediaType.parseMediaType(content.mimeType());
        } else if ("pdf".equals(content.fileExt())) {
            mediaType = MediaType.APPLICATION_PDF;
        } else if ("txt".equals(content.fileExt()) || "md".equals(content.fileExt())) {
            mediaType = new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(mediaType);
        headers.setContentDisposition(ContentDisposition.inline()
                .filename(content.fileName(), java.nio.charset.StandardCharsets.UTF_8).build());
        return ResponseEntity.ok().headers(headers).body(content.content());
    }

    @PostMapping("/documents/{documentId}/reindex")
    public Result<DocumentUploadResponse> reindex(@AuthenticationPrincipal AuthUser authUser,
                                                  @PathVariable Long documentId,
                                                  @RequestParam(required = false) Integer chunkSize,
                                                  @RequestParam(required = false) Integer chunkOverlap,
                                                  @RequestParam(required = false) Integer parentSize) {
        return Result.success(documentService.reindex(documentId, requireUser(authUser).id(),
                chunkSize, chunkOverlap, parentSize));
    }

    @DeleteMapping("/documents/{documentId}")
    public Result<Void> delete(@AuthenticationPrincipal AuthUser authUser, @PathVariable Long documentId) {
        documentService.delete(documentId, requireUser(authUser).id());
        return Result.success();
    }

    private AuthUser requireUser(AuthUser authUser) {
        if (authUser == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或 token 已失效");
        }
        return authUser;
    }
}
