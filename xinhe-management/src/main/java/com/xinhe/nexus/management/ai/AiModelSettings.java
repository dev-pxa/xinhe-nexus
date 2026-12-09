package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/platform/ai/config")
class AiModelSettings {
    static final List<String> MODELS = List.of("qwen3.7-flash", "qwen3.8-flash");
    private final JdbcTemplate db;
    private final QwenAgent agent;

    AiModelSettings(JdbcTemplate db, QwenAgent agent) {
        this.db = db;
        this.agent = agent;
    }

    private void check(ManagementUser user) {
        if (user.mustChangePassword() || !user.roles().contains("PLATFORM_ADMIN"))
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅平台管理员可以管理模型");
    }

    private Map<String, Object> config() {
        var result =
                new LinkedHashMap<>(
                        db.queryForMap(
                                "SELECT model_id AS activeModel,version,updated_at AS"
                                        + " updatedAt,updated_by AS updatedBy FROM ai_model_setting"
                                        + " WHERE id=1"));
        result.put("models", MODELS);
        return result;
    }

    record Change(String modelId, int expectedVersion) {}

    @GetMapping
    ApiResponse<?> read(@RequestAttribute("currentUser") ManagementUser u) {
        check(u);
        return ApiResponse.success(config());
    }

    @org.springframework.transaction.annotation.Transactional
    @PutMapping
    ApiResponse<?> save(@RequestAttribute("currentUser") ManagementUser u, @RequestBody Change c) {
        check(u);
        validate(c.modelId());
        if (db.update(
                        "UPDATE ai_model_setting SET"
                            + " model_id=?,version=version+1,updated_by=?,updated_at=NOW(3) WHERE"
                            + " id=1 AND version=?",
                        c.modelId(),
                        u.id(),
                        c.expectedVersion())
                != 1) throw new ManagementException(HttpStatus.CONFLICT, "配置已变化，请刷新后重试");
        db.update(
                "INSERT INTO"
                    + " sys_operation_log(company_id,user_id,username,module_code,operation_type,target_type,target_id)"
                    + " VALUES(NULL,?,?,'SYSTEM','UPDATE','AI_MODEL',?)",
                u.id(),
                u.username(),
                c.modelId());
        return ApiResponse.success(config());
    }

    record Probe(String modelId) {}

    @PostMapping("/test")
    ApiResponse<?> test(@RequestAttribute("currentUser") ManagementUser u, @RequestBody Probe c) {
        check(u);
        validate(c.modelId());
        agent.test(c.modelId());
        return ApiResponse.success(true);
    }

    static void validate(String model) {
        if (model == null || !MODELS.contains(model))
            throw new IllegalArgumentException("请选择可用的千问模型");
    }
}
