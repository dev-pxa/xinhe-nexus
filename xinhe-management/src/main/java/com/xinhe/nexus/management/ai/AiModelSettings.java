package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.ManagementException;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/platform/ai/config")
class AiModelSettings {
    static final List<String> MODELS = List.of("qwen3.7-flash", "qwen3.8-flash");
    private final JdbcTemplate db;
    private final ModelProfiles profiles;
    private final QwenAgent agent;

    AiModelSettings(JdbcTemplate db, QwenAgent agent, ModelProfiles profiles) {
        this.db = db;
        this.agent = agent;
        this.profiles = profiles;
    }

    static void check(ManagementUser user) {
        if (!user.roles().contains("PLATFORM_ADMIN"))
            throw new ManagementException(HttpStatus.FORBIDDEN, "仅平台管理员可以管理模型");
        if (user.mustChangePassword())
            throw new ManagementException(HttpStatus.FORBIDDEN, "请先更改初始密码，重新登录后再管理模型");
    }

    private ApiResponse<?> config() {
        var result =
                new LinkedHashMap<>(
                        db.queryForMap(
                                "SELECT model_id activeModel,profile_id activeId,version FROM"
                                    + " ai_model_setting WHERE id=1"));
        var items = profiles.list();
        result.put("profiles", items);
        result.put("models", items.stream().map(ModelProfiles.Profile::modelName).toList());
        return ApiResponse.success(result);
    }

    private String identify(String id, String name) {
        var items =
                profiles.list().stream()
                        .filter(x -> id != null ? id.equals(x.id()) : x.modelName().equals(name))
                        .toList();
        if (items.size() != 1) throw new IllegalArgumentException("请选择一条有效的模型配置");
        return items.getFirst().id();
    }

    private String lock(ManagementUser u, int version) {
        check(u);
        if (db.update(
                        "UPDATE ai_model_setting SET"
                            + " version=version+1,updated_by=?,updated_at=NOW(3) WHERE id=1 AND"
                            + " version=?",
                        u.id(),
                        version)
                != 1) throw new ManagementException(HttpStatus.CONFLICT, "配置已变化，请刷新后重试");
        return db.queryForObject(
                "SELECT profile_id FROM ai_model_setting WHERE id=1", String.class);
    }

    private ApiResponse<?> finish(ManagementUser u, String id, String active, String action) {
        db.update(
                "UPDATE ai_model_setting SET profile_id=?, model_id=(SELECT model_name FROM"
                    + " ai_model_profile WHERE id=?) WHERE id=1",
                active,
                active);
        db.update(
                "INSERT INTO"
                    + " sys_operation_log(company_id,user_id,username,module_code,operation_type,target_type,target_id)"
                    + " VALUES(NULL,?,?,'SYSTEM',?,'AI_MODEL',?)",
                u.id(),
                u.username(),
                action,
                id);
        return config();
    }

    @GetMapping
    @Transactional(readOnly = true)
    ApiResponse<?> read(@RequestAttribute("currentUser") ManagementUser u) {
        check(u);
        return config();
    }

    record Change(String id, String modelId, int expectedVersion) {}

    @PutMapping
    @Transactional
    ApiResponse<?> activate(
            @RequestAttribute("currentUser") ManagementUser u, @RequestBody Change c) {
        lock(u, c.expectedVersion());
        String id = identify(c.id(), c.modelId());
        if (profiles.resolve(id).key().isBlank())
            throw new IllegalArgumentException("请先配置 API Key");
        return finish(u, id, id, "UPDATE");
    }

    @PostMapping("/profiles")
    @Transactional
    ApiResponse<?> edit(
            @RequestAttribute("currentUser") ManagementUser u, @RequestBody ModelProfiles.Edit c) {
        String active = lock(u, c.expectedVersion());
        String id = profiles.edit(c, u.id());
        return finish(u, id, active, c.id() == null ? "CREATE" : "UPDATE");
    }

    @PostMapping("/remove")
    @Transactional
    ApiResponse<?> remove(
            @RequestAttribute("currentUser") ManagementUser u, @RequestBody Change c) {
        String active = lock(u, c.expectedVersion());
        String id = identify(c.id(), c.modelId());
        if (active.equals(id)) throw new IllegalArgumentException("当前模型正在生效，请先切换模型");
        db.update("UPDATE ai_model_profile SET retired=TRUE,key_cipher=NULL WHERE id=?", id);
        return finish(u, id, active, "DELETE");
    }

    record Probe(String id, String modelId) {}

    @PostMapping("/test")
    ApiResponse<?> test(@RequestAttribute("currentUser") ManagementUser u, @RequestBody Probe c) {
        check(u);
        agent.test(profiles.resolve(identify(c.id(), c.modelId())), u);
        return ApiResponse.success(true);
    }
}
