package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.xinhe.nexus.management.XinheManagementApplication;
import com.xinhe.nexus.management.auth.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import tools.jackson.databind.*;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Requires an isolated MySQL schema and Redis. Only the external model response is simulated. */
@EnabledIfEnvironmentVariable(named = "XINHE_AI_TEST_JDBC_URL", matches = ".+")
class AssistantFlowTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient client = HttpClient.newHttpClient();
    final List<String> models = new CopyOnWriteArrayList<>();
    String base, session;
    final Map<String, String> accounts = new HashMap<>();

    @Test
    void modelToMcpToConfirmedWrite() throws Exception {
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext(
                "/",
                exchange -> {
                    var req = json.readTree(exchange.getRequestBody().readAllBytes());
                    models.add(req.path("model").asString());
                    var msgs = req.path("input").path("messages");
                    var last = msgs.get(msgs.size() - 1);
                    var assistant = new LinkedHashMap<String, Object>();
                    assistant.put("role", "assistant");
                    assistant.put("content", "");
                    if (last.path("role").asString().equals("tool")
                            || last.path("content").toString().contains("怎么")
                            || !req.path("parameters").has("tools"))
                        assistant.put("content", "连接成功");
                    else {
                        String name =
                                last.path("content").toString().contains("connection_ping")
                                        ? "connection_ping"
                                        : last.path("content").toString().contains("删除")
                                                ? "plan_delete"
                                                : last.path("content").toString().contains("待办")
                                                        ? "plan_list"
                                                        : "plan_create";
                        assistant.put(
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call_1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        name,
                                                        "arguments",
                                                        name.equals("plan_delete")
                                                                ? "{\"id\":\"999999999\"}"
                                                                : "{}"))));
                    }
                    var choice =
                            Map.of(
                                    "finish_reason",
                                    assistant.containsKey("tool_calls") ? "tool_calls" : "stop",
                                    "message",
                                    assistant);
                    var reply =
                            json.writeValueAsBytes(
                                    Map.of(
                                            "request_id",
                                            UUID.randomUUID().toString(),
                                            "output",
                                            Map.of("choices", List.of(choice)),
                                            "usage",
                                            Map.of(
                                                    "input_tokens",
                                                    5,
                                                    "output_tokens",
                                                    2,
                                                    "total_tokens",
                                                    7)));
                    boolean streaming =
                            "enable"
                                            .equalsIgnoreCase(
                                                    exchange.getRequestHeaders()
                                                            .getFirst("X-DashScope-SSE"))
                                    || Objects.toString(
                                                    exchange.getRequestHeaders().getFirst("Accept"),
                                                    "")
                                            .contains("event-stream");
                    if (streaming)
                        reply =
                                ("data: " + new String(reply, StandardCharsets.UTF_8) + "\n\n")
                                        .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders()
                            .set(
                                    "Content-Type",
                                    streaming ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                    exchange.close();
                });
        provider.start();
        try (var app =
                new SpringApplicationBuilder(XinheManagementApplication.class)
                        .run(
                                "--server.port=0",
                                "--DASHSCOPE_API_KEY=local-test-only",
                                "--xinhe.ai.dashscope-url=http://127.0.0.1:"
                                        + provider.getAddress().getPort(),
                                "--spring.datasource.url="
                                        + System.getenv("XINHE_AI_TEST_JDBC_URL"),
                                "--spring.datasource.username="
                                        + System.getenv("XINHE_AI_TEST_DB_USER"),
                                "--spring.datasource.password="
                                        + System.getenv("XINHE_AI_TEST_DB_PASSWORD"),
                                "--spring.data.redis.port="
                                        + System.getenv("XINHE_AI_TEST_REDIS_PORT"),
                                "--spring.data.redis.password=")) {
            base =
                    "http://127.0.0.1:"
                            + ((ServletWebServerApplicationContext) app).getWebServer().getPort();
            var db = app.getBean(JdbcTemplate.class);
            db.update(
                    "UPDATE sys_user SET must_change_password=0 WHERE username IN"
                            + " ('admin','root')");
            var redis = app.getBean(StringRedisTemplate.class);
            var users = app.getBean(UserAccountRepository.class);
            ManagementUser employee =
                    users.toManagementUser(
                            users.findById(
                                    db.queryForObject(
                                            "SELECT id FROM sys_user WHERE username='admin'",
                                            Long.class)));
            ManagementUser platform =
                    users.toManagementUser(
                            users.findById(
                                    db.queryForObject(
                                            "SELECT id FROM sys_user WHERE username='root'",
                                            Long.class)));
            String adminSession = login(redis, employee), platformSession = login(redis, platform);
            session = adminSession;
            String id =
                    api("POST", "/api/ai/conversations", Map.of(), 200)
                            .path("data")
                            .path("id")
                            .asString();
            var path = "/api/ai/conversations/" + id + "/messages";
            var send = Map.of("clientMessageId", AiView.id(), "text", "建每日计划");
            var run = api("POST", path, send, 200).path("data").path("runId");
            assertEquals(run, api("POST", path, send, 200).path("data").path("runId"));
            var form = awaitReply(path);
            var field =
                    form.path("blocks")
                            .valueStream()
                            .filter(b -> b.path("type").asString().equals("form"))
                            .findFirst()
                            .orElseThrow(() -> new AssertionError(form.toString()));
            var title = "助手验证 " + AiView.id();
            var preview =
                    action(
                            form,
                            "fill",
                            Map.of(field.path("id").asString(), Map.of("name", title)));
            // Changing the subject keeps the draft, and the superseded confirmation cannot write.
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "怎么使用工作台"), 200);
            awaitReply(path);
            var staleConfirm = command(preview, "confirm", Map.of());
            api(
                    "POST",
                    "/api/ai/tasks/" + preview.path("taskId").asString() + "/actions",
                    staleConfirm,
                    409);
            preview = action(preview, "resume", Map.of());
            var confirm = command(preview, "confirm", Map.of());
            String target = "/api/ai/tasks/" + preview.path("taskId").asString() + "/actions";
            session = platformSession;
            api("GET", path, null, 404);
            api("POST", target, confirm, 404);
            session = adminSession;
            var receipt = api("POST", target, confirm, 200);
            assertEquals(receipt.path("data"), api("POST", target, confirm, 200).path("data"));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_daily_plan_item WHERE plan_name=?",
                            Integer.class,
                            title));
            api("GET", "/api/platform/ai/config", null, 403);
            session = platformSession;
            for (String model : AiModelSettings.MODELS)
                api("POST", "/api/platform/ai/config/test", Map.of("modelId", model), 200);
            int version =
                    api("GET", "/api/platform/ai/config", null, 200)
                            .path("data")
                            .path("version")
                            .asInt();
            api(
                    "PUT",
                    "/api/platform/ai/config",
                    Map.of("modelId", "qwen3.8-flash", "expectedVersion", version),
                    200);
            api(
                    "PUT",
                    "/api/platform/ai/config",
                    Map.of("modelId", "qwen3.7-flash", "expectedVersion", version),
                    409);
            session = adminSession;
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "查我的待办"), 200);
            var result = awaitReply(path);
            assertTrue(result.path("blocks").toString().contains(title), result.toString());
            assertTrue(models.contains("qwen3.8-flash"));
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "怎么创建每日计划"), 200);
            var help = awaitReply(path);
            assertTrue(help.path("blocks").toString().contains("操作手册"), help.toString());
            // A fabricated provider ID must never select a business record.
            var operations = app.getBean(BusinessTools.class);
            operations.commit(
                    employee,
                    operations.prepare(employee, "plan_create", Map.of("name", "候选二")).draft());
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "把我今天的每日计划删除"), 200);
            var candidates = awaitReply(path);
            assertTrue(
                    candidates.path("blocks").toString().contains("选择计划项"), candidates.toString());
            assertFalse(candidates.path("blocks").toString().contains("目标记录编号"));
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "把我今天的每日计划全部删除"), 200);
            var batch = awaitReply(path);
            assertTrue(batch.path("blocks").toString().contains("已选 2 条"), batch.toString());
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "你自己查编号"), 200);
            batch = awaitReply(path);
            assertTrue(batch.path("blocks").toString().contains("已选 2 条"));
            action(batch, "cancel", Map.of());
            assertEquals(
                    2,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_daily_plan_item WHERE deleted_at IS NULL",
                            Integer.class));
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "把我今天的每日计划删除"), 200);
            candidates = awaitReply(path);
            var picker =
                    candidates
                            .path("blocks")
                            .valueStream()
                            .filter(b -> "form".equals(b.path("type").asString()))
                            .findFirst()
                            .orElseThrow();
            var ids =
                    picker.path("fields")
                            .get(0)
                            .path("options")
                            .valueStream()
                            .map(o -> o.path("value").asString())
                            .toList();
            batch =
                    action(
                            candidates,
                            "chooseTargets",
                            Map.of(picker.path("id").asString(), Map.of("targets", ids)));
            assertTrue(batch.path("blocks").toString().contains("已选 2 条"), batch.toString());
            db.update(
                    "UPDATE crm_daily_plan_item SET version=version+1 WHERE id=?", ids.getFirst());
            var changed = action(batch, "confirm", Map.of());
            assertTrue(changed.path("blocks").toString().contains("清单已变化"), changed.toString());
            assertEquals(
                    2,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_daily_plan_item WHERE deleted_at IS NULL",
                            Integer.class));
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "全选"), 200);
            batch = awaitReply(path);
            var done = action(batch, "confirm", Map.of());
            assertTrue(done.path("blocks").toString().contains("共 2 条"), done.toString());
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_daily_plan_item WHERE deleted_at IS NULL",
                            Integer.class));
            var events =
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    base
                                                            + "/api/ai/runs/"
                                                            + run.asString()
                                                            + "/events"))
                                    .header("Accept", "text/event-stream")
                                    .header("X-Xinhe-Account", accounts.get(session))
                                    .header("Cookie", AuthConstants.COOKIE_NAME + "=" + session)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, events.statusCode());
            assertTrue(events.body().contains("message.snapshot"));
            assertTrue(events.body().contains("run.end"));
            verifyBusinessOperations(
                    app.getBean(BusinessTools.class),
                    db,
                    app.getBean(org.springframework.transaction.support.TransactionTemplate.class),
                    employee);

            session = platformSession;
            var other =
                    api("POST", "/api/ai/conversations", Map.of(), 200)
                            .path("data")
                            .path("id")
                            .asString();
            api("DELETE", "/api/ai/conversations/" + id, null, 404);
            session = adminSession;
            var single =
                    api("POST", "/api/ai/conversations", Map.of(), 200)
                            .path("data")
                            .path("id")
                            .asString();
            api("DELETE", "/api/ai/conversations/" + single, null, 200);
            api("GET", "/api/ai/conversations/" + single + "/messages", null, 404);
            api("DELETE", "/api/ai/conversations", null, 200);
            assertTrue(api("GET", "/api/ai/conversations", null, 200).path("data").isEmpty());
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM ai_run WHERE conversation_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM ai_message WHERE conversation_id=?",
                            Integer.class,
                            id));
            session = platformSession;
            api("GET", "/api/ai/conversations/" + other + "/messages", null, 200);

        } finally {
            provider.stop(0);
        }
    }

    private void verifyBusinessOperations(
            BusinessTools tools,
            JdbcTemplate db,
            org.springframework.transaction.support.TransactionTemplate tx,
            ManagementUser user) {
        tx.executeWithoutResult(
                status -> {
                    status.setRollbackOnly();
                    for (String period : List.of("daily", "weekly")) {
                        var receipt =
                                tools.commit(
                                        user,
                                        tools.prepare(
                                                        user,
                                                        "plan_create",
                                                        Map.of("period", period, "name", "回访测试"))
                                                .draft());
                        String id = recordId(receipt);
                        var target = Map.of("period", period, "id", id);
                        var stale = tools.prepare(user, "plan_delete", target).draft();
                        var args = new HashMap<>(target);
                        args.put("name", "复查进度");
                        tools.commit(user, tools.prepare(user, "plan_edit", args).draft());
                        var refreshed = tools.commit(user, stale);
                        assertNotNull(refreshed.draft());
                        assertNotEquals(stale.version(), refreshed.draft().version());
                        assertTrue(refreshed.blocks().toString().contains("复查进度"));
                        for (String complete : List.of("true", "false")) {
                            args = new HashMap<>(target);
                            args.put("completed", complete);
                            tools.commit(
                                    user, tools.prepare(user, "plan_completion", args).draft());
                        }
                        assertTrue(
                                tools.prepare(user, "plan_detail", target)
                                        .blocks()
                                        .toString()
                                        .contains("复查进度"));
                        tools.commit(user, tools.prepare(user, "plan_delete", target).draft());
                    }
                    db.update(
                            "INSERT INTO"
                                + " crm_customer_category(company_id,category_name,created_by,updated_by)"
                                + " VALUES(?,'验证分类',?,?)",
                            user.companyId(),
                            user.id(),
                            user.id());
                    String customer =
                            recordId(
                                    tools.commit(
                                            user,
                                            tools.prepare(
                                                            user,
                                                            "customer_create",
                                                            Map.of(
                                                                    "name",
                                                                    "业务验证客户",
                                                                    "phone",
                                                                    "13800001234",
                                                                    "source",
                                                                    "其他",
                                                                    "category",
                                                                    "验证分类",
                                                                    "address",
                                                                    "测试地址"))
                                                    .draft()));
                    tools.commit(
                            user,
                            tools.prepare(
                                            user,
                                            "customer_edit",
                                            Map.of("targetName", "业务验证客户", "name", "已更新客户"))
                                    .draft());
                    assertTrue(
                            tools.prepare(user, "customer_detail", Map.of("targetName", "已更新客户"))
                                    .blocks()
                                    .toString()
                                    .contains("已更新客户"));
                    tools.commit(
                            user,
                            tools.prepare(
                                            user,
                                            "follow_add",
                                            Map.of("targetName", "已更新客户", "content", "完成了首次沟通"))
                                    .draft());
                    assertTrue(
                            tools.prepare(user, "follow_list", Map.of("targetName", "已更新客户"))
                                    .blocks()
                                    .toString()
                                    .contains("完成了首次沟通"));
                    db.update(
                            "INSERT INTO"
                                + " sys_position(company_id,org_unit_id,position_code,position_name)"
                                + " SELECT company_id,id,'AI_TEST_POS','验证岗位' FROM sys_org_unit"
                                + " WHERE company_id=? AND parent_id IS NULL LIMIT 1",
                            user.companyId());
                    String employee =
                            recordId(
                                    tools.commit(
                                            user,
                                            tools.prepare(
                                                            user,
                                                            "user_create",
                                                            Map.of(
                                                                    "name",
                                                                    "助手新员工",
                                                                    "phone",
                                                                    "13801239876",
                                                                    "position",
                                                                    "验证岗位"))
                                                    .draft()));
                    tools.commit(
                            user,
                            tools.prepare(
                                            user,
                                            "user_edit",
                                            Map.of("targetName", "助手新员工", "name", "更新员工资料"))
                                    .draft());
                    assertTrue(
                            tools.prepare(user, "user_list", Map.of("keyword", "更新员工资料"))
                                    .blocks()
                                    .toString()
                                    .contains("更新员工资料"));
                    tools.commit(
                            user,
                            tools.prepare(user, "user_delete", Map.of("targetName", "更新员工资料"))
                                    .draft());
                    var restricted =
                            new ManagementUser(
                                    user.id(),
                                    user.companyId(),
                                    user.companyName(),
                                    user.username(),
                                    user.name(),
                                    List.of("COMPANY_USER"),
                                    List.of("crm:plan:view"),
                                    false,
                                    user.authVersion());
                    assertThrows(
                            com.xinhe.nexus.management.service.ManagementException.class,
                            () -> tools.prepare(restricted, "user_create", Map.of()));
                });
    }

    private String recordId(AiView.Reply result) {
        return json.valueToTree(result.blocks())
                .get(1)
                .path("items")
                .get(0)
                .path("value")
                .asString();
    }

    private String login(StringRedisTemplate redis, ManagementUser user) {
        var key = AiView.id();
        redis.opsForValue()
                .set(
                        AuthConstants.SESSION_KEY_PREFIX + key,
                        user.id()
                                + ":"
                                + user.authVersion()
                                + ":"
                                + Objects.requireNonNullElse(user.companyId(), 0L),
                        Duration.ofMinutes(3));
        accounts.put(key, ManagementAuthService.accountContext(user));
        return key;
    }

    private JsonNode awaitReply(String path) throws Exception {
        for (int i = 0; i < 180; i++) {
            var snapshot = api("GET", path, null, 200).path("data");
            if (snapshot.path("activeRunId").isNull()) {
                var msgs = snapshot.path("messages");
                return msgs.get(msgs.size() - 1);
            }
            Thread.sleep(200);
        }
        throw new AssertionError("run timed out");
    }

    private Map<String, Object> command(JsonNode message, String id, Map<String, ?> inputs) {
        var action =
                message.path("actions")
                        .valueStream()
                        .filter(a -> id.equals(a.path("id").asString()))
                        .findFirst()
                        .orElseThrow();
        return Map.of(
                "clientActionId",
                AiView.id(),
                "messageId",
                message.path("id").asString(),
                "revision",
                1,
                "actionId",
                id,
                "handle",
                action.path("handle").asString(),
                "inputs",
                inputs);
    }

    private JsonNode action(JsonNode m, String id, Map<String, ?> inputs) throws Exception {
        return api(
                        "POST",
                        "/api/ai/tasks/" + m.path("taskId").asString() + "/actions",
                        command(m, id, inputs),
                        200)
                .path("data");
    }

    private JsonNode api(String method, String url, Object body, int expected) throws Exception {
        var req =
                HttpRequest.newBuilder(URI.create(base + url))
                        .timeout(Duration.ofSeconds(35))
                        .header("X-Xinhe-Account", accounts.get(session))
                        .header("Cookie", AuthConstants.COOKIE_NAME + "=" + session)
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(
                                                json.writeValueAsString(body),
                                                StandardCharsets.UTF_8));
        var response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), url + " " + response.body());
        return json.readTree(response.body());
    }
}
