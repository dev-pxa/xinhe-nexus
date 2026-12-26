package com.xinhe.nexus.management.controller;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.ApprovalCopyService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/approval-center")
public class ApprovalCopyController {
    private final ApprovalCopyService service;

    public ApprovalCopyController(ApprovalCopyService service) { this.service=service; }

    @GetMapping("/cc-options")
    public ApiResponse<List<Map<String,Object>>> options(
            @RequestAttribute(AuthConstants.CURRENT_USER_ATTRIBUTE) ManagementUser user,
            @RequestParam(defaultValue="") String q, @RequestParam(required=false) List<Long> ids,
            @RequestParam(defaultValue="1") int page) {
        return ApiResponse.success(service.options(user,q,ids,page));
    }
}
