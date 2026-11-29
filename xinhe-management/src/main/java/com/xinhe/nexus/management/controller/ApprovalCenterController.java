package com.xinhe.nexus.management.controller;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.ApprovalCenterService;
import com.xinhe.nexus.management.service.ApprovalCenterService.Kind;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/approval-center")
public class ApprovalCenterController {
    private final ApprovalCenterService service;
    private static final String TASK = "/tasks/{company}/{account}/{type}/{id}";
    public ApprovalCenterController(ApprovalCenterService service) {
        this.service = service;
    }

    @GetMapping("/tasks")
    public ApiResponse<Map<String, Object>> list(@RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE)
                                                 ManagementUser user, @RequestParam(required = false) Long company,
        @RequestParam(required = false) Kind type, @RequestParam(required = false) String keyword,
        @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
        @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.tasks(user, company, type, keyword, from, to, page, size));
    }

    @GetMapping(TASK)
    public ApiResponse<Map<String, Object>> detail(
        @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user, @PathVariable long company,
        @PathVariable long account, @PathVariable Kind type, @PathVariable long id) {
        return ApiResponse.success(service.detail(user, company, account, type, id));
    }

    @PostMapping(TASK + "/decision")
    public ApiResponse<Void> decide(@RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
        @PathVariable long company, @PathVariable long account, @PathVariable Kind type, @PathVariable long id,
        @RequestBody ApprovalCenterService.Decision body) {
        service.decide(user, company, account, type, id, body);
        return ApiResponse.success(null);
    }

    @GetMapping("/tasks/{company}/{account}/LEAVE/{id}/attachment")
    public ResponseEntity<byte[]> leaveAttachment(
        @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user, @PathVariable long company,
        @PathVariable long account, @PathVariable long id) {
        var file = service.leaveAttachment(user, company, account, id);
        return ResponseEntity.ok()
            .header("Cache-Control", "private, no-store")
            .header("X-Content-Type-Options", "nosniff")
            .contentType(MediaType.parseMediaType(file.contentType()))
            .body(file.bytes());
    }

    @GetMapping("/tasks/{company}/{account}/EXPENSE/{id}/attachments/{attachment}")
    public ResponseEntity<Resource> receipt(
        @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user, @PathVariable long company,
        @PathVariable long account, @PathVariable long id, @PathVariable long attachment) {
        return service.receipt(user, company, account, id, attachment);
    }
}
