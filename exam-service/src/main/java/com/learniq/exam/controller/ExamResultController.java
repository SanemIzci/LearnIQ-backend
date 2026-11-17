package com.learniq.exam.controller;

import com.learniq.exam.domain.StudentExamResult;
import com.learniq.exam.dto.ExamResultSubmitRequest;
import com.learniq.exam.dto.RejectionRequest;
import com.learniq.exam.repository.StudentExamResultRepository;
import com.learniq.exam.service.ExamResultService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/exams/{examId}/results")
@RequiredArgsConstructor
public class ExamResultController {

    private final ExamResultService examResultService;
    private final StudentExamResultRepository studentExamResultRepository;
    private final com.learniq.exam.security.AccessControlService accessControlService;

    @PostMapping("/me")
    public ResponseEntity<Void> submitMyResult(@PathVariable UUID examId,
                                               @RequestHeader("X-User-Id") String userId,
                                               @RequestHeader("X-User-Role") String role,
                                               @Valid @RequestBody ExamResultSubmitRequest request) {
        if (!"STUDENT".equals(role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        examResultService.submitResult(examId, UUID.fromString(userId), request);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    @GetMapping
    public ResponseEntity<?> getResultsByStatus(
            @PathVariable UUID examId,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-User-Id") String userId,
            @RequestHeader("X-User-Role") String role,
            @RequestParam(defaultValue = "SUBMITTED") StudentExamResult.ResultStatus status,
            @RequestParam(name = "page", required = false) Integer page,
            @RequestParam(name = "size", required = false) Integer size) {

        if (!"ADMIN".equals(role) && !"TEACHER".equals(role)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        accessControlService.validateExamAccess(tenantId, UUID.fromString(userId), role, examId);
        if (page != null || size != null) {
            int safePage = Math.max(page != null ? page : 0, 0);
            int safeSize = Math.min(Math.max(size != null ? size : 20, 1), 100);
            org.springframework.data.domain.Pageable pageable = org.springframework.data.domain.PageRequest.of(
                    safePage, safeSize, org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "createdAt"));
            org.springframework.data.domain.Page<StudentExamResult> resultPage =
                    studentExamResultRepository.findByExamIdAndStatus(examId, status, pageable);
            examResultService.enrichWithStudentDetails(tenantId, resultPage.getContent());
            return ResponseEntity.ok(com.learniq.common.api.PageResponse.from(resultPage));
        }
        java.util.List<StudentExamResult> list = studentExamResultRepository.findByExamIdAndStatus(examId, status);
        examResultService.enrichWithStudentDetails(tenantId, list);
        return ResponseEntity.ok(list);
    }

    @PostMapping("/{resultId}/approve")
    public ResponseEntity<Void> approveResult(@PathVariable UUID examId,
                                              @PathVariable UUID resultId,
                                              @RequestHeader("X-Tenant-Id") String tenantId,
                                              @RequestHeader("X-User-Id") String userId,
                                              @RequestHeader("X-User-Role") String role) {
        requireStaffRole(role);
        accessControlService.validateExamAccess(tenantId, UUID.fromString(userId), role, examId);
        examResultService.approveResult(examId, resultId, UUID.fromString(userId));
        return ResponseEntity.ok().build();
    }

    @PostMapping("/{resultId}/reject")
    public ResponseEntity<Void> rejectResult(@PathVariable UUID examId,
                                             @PathVariable UUID resultId,
                                             @RequestHeader("X-Tenant-Id") String tenantId,
                                             @RequestHeader("X-User-Id") String userId,
                                             @RequestHeader("X-User-Role") String role,
                                             @Valid @RequestBody RejectionRequest request) {
        requireStaffRole(role);
        accessControlService.validateExamAccess(tenantId, UUID.fromString(userId), role, examId);
        examResultService.rejectResult(examId, resultId, UUID.fromString(userId), request.getReason());
        return ResponseEntity.ok().build();
    }

    private void requireStaffRole(String role) {
        if (!"ADMIN".equals(role) && !"SUPER_ADMIN".equals(role) && !"TEACHER".equals(role)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Access denied");
        }
    }
}
