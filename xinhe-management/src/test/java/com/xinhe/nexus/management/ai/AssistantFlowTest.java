package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.xinhe.nexus.management.XinheManagementApplication;
import com.xinhe.nexus.management.auth.*;
import com.xinhe.nexus.management.service.EmployeeOnboardingService;
import com.xinhe.nexus.management.service.ManagementDtos.OnboardingSubmit;
import com.xinhe.nexus.management.service.ManagementException;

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
    private EmployeeOnboardingService onboarding;

    private long finishOnboarding(
            JdbcTemplate db, ManagementUser actor, String name, String phone) {
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM sys_user WHERE phone=?", Integer.class, phone));
        long id =
                db.queryForObject(
                        "SELECT id FROM hr_onboarding_invitation WHERE company_id=? AND"
                            + " candidate_name=? AND status='PENDING' ORDER BY id DESC LIMIT 1",
                        Long.class,
                        actor.companyId(),
                        name);
        String token = onboarding.currentLink(actor, id).get("token").toString();
        assertFalse(String.valueOf(previous).contains(token));
        var result =
                onboarding.submit(
                        token,
                        new OnboardingSubmit(
                                "MALE",
                                "1995-01-01",
                                "PASSPORT",
                                "QA" + phone,
                                phone,
                                phone + "@example.com",
                                "测试地址",
                                "联系人",
                                "家人",
                                "13912345678",
                                null,
                                "Test@9876Ax",
                                "Test@9876Ax",
                                List.of()));
        return ((Number) result.get("userId")).longValue();
    }

    final ObjectMapper json = new ObjectMapper();
    final HttpClient client = HttpClient.newHttpClient();
    final List<String> models = new CopyOnWriteArrayList<>();
    String base, session;
    final Map<String, String> accounts = new HashMap<>();

    private record Answer(String name, Map<String, String> args) {}

    private volatile Answer scripted;
    private volatile boolean failedModel;
    private final Map<String, JsonNode> regression = new LinkedHashMap<>();

    @Test
    void modelToMcpToConfirmedWrite() throws Exception {
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext(
                "/",
                exchange -> {
                    var req = json.readTree(exchange.getRequestBody().readAllBytes());
                    models.add(req.path("model").asString());
                    if (failedModel) {
                        var problem =
                                json.writeValueAsBytes(
                                        Map.of(
                                                "code",
                                                "AllocationQuota.FreeTierOnly",
                                                "message",
                                                "quota"));
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(402, problem.length);
                        exchange.getResponseBody().write(problem);
                        exchange.close();
                        return;
                    }
                    var msgs = req.path("input").path("messages");
                    var last = msgs.get(msgs.size() - 1);
                    var assistant = new LinkedHashMap<String, Object>();
                    assistant.put("role", "assistant");
                    assistant.put("content", "");
                    if (last.path("role").asString().equals("tool")
                            || (scripted == null && last.path("content").toString().contains("怎么"))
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
                        if (last.path("content").toString().contains("批量")) name = "plan_batch";
                        if (scripted != null) name = scripted.name();
                        var args = new LinkedHashMap<String, String>();
                        if (scripted != null) args.putAll(scripted.args());
                        else if (name.equals("plan_batch")) args.put("items", "回访客户；下午取样");
                        else if (name.equals("plan_delete")) args.put("id", "999999999");
                        if (req.path("parameters")
                                .path("tools")
                                .toString()
                                .contains(OperationRouter.ROUTE)) {
                            args.put("operation", name);
                            args.putIfAbsent("relation", "continue");
                            name = OperationRouter.ROUTE;
                        }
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
                                                        json.writeValueAsString(args)))));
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
                                                    "cached_tokens",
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
            for (String secret : List.of("密码是mock-secret", "api_key: mock-key", "token=mock-value")) {
                api("POST", path, Map.of("clientMessageId", AiView.id(), "text", secret), 400);
            }
            assertTrue(models.isEmpty());
            assertTrue(api("GET", path, null, 200).path("data").path("messages").isEmpty());
            assertEquals("新对话", db.queryForObject(
                    "SELECT title FROM ai_conversation WHERE id=?", String.class, id));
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
            onboarding = app.getBean(EmployeeOnboardingService.class);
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
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "你先告诉我最后要删哪几条。"), 200);
            var deletePreview = awaitReply(path);
            assertTrue(
                    deletePreview.path("blocks").toString().contains("目前没有删除任何内容"),
                    deletePreview.toString());
            assertFalse(deletePreview.path("actions").toString().contains("confirm"));
            api("POST", path, Map.of("clientMessageId", AiView.id(), "text", "继续办理"), 200);
            batch = awaitReply(path);
            assertTrue(batch.path("actions").toString().contains("confirm"), batch.toString());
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

            api(
                    "POST",
                    path,
                    Map.of("clientMessageId", AiView.id(), "text", "批量创建两条计划，回访客户和下午取样"),
                    200);
            var cards = awaitReply(path);
            var editor = action(cards, "edit:0", Map.of());
            assertEquals(2, editor.path("revision").asInt());
            assertEquals(cards.path("id"), editor.path("replaces"));
            var changedCard =
                    action(
                            editor,
                            "save:0",
                            Map.of(
                                    "item",
                                    Map.of(
                                            "name",
                                            "复核客户",
                                            "day",
                                            java.time.LocalDate.now(
                                                            java.time.ZoneId.of("Asia/Shanghai"))
                                                    .toString())));
            assertEquals(3, changedCard.path("revision").asInt());
            var loaded = api("GET", path, null, 200).path("data").path("messages");
            assertTrue(
                    loaded.valueStream()
                            .noneMatch(
                                    m ->
                                            m.path("id").equals(editor.path("id"))
                                                    || m.path("id").equals(cards.path("id"))));
            var check = action(changedCard, "preview", Map.of());
            var payload = command(check, "confirm", Map.of());
            var url = "/api/ai/tasks/" + check.path("taskId").asString() + "/actions";
            var saved = api("POST", url, payload, 200).path("data");
            assertEquals(saved, api("POST", url, payload, 200).path("data"));
            assertEquals(
                    2,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_daily_plan_item WHERE deleted_at IS NULL",
                            Integer.class));
            replayOriginalCases(db, employee, app.getBean(BusinessTools.class));
            conversationContinuity();
            visitAndCancel(db);
            expansion(db, employee, app.getBean(BusinessTools.class));
            taskSequence(db, app.getBean(BusinessTools.class), employee);
            oa(db, employee, users, redis);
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
            for (String account : List.of("", accounts.get(platformSession))) {
                var req = HttpRequest.newBuilder(URI.create(base + "/api/ai/conversations"))
                        .header("Cookie", AuthConstants.COOKIE_NAME + "=" + session);
                if (!account.isEmpty()) req.header("X-Xinhe-Account", account);
                assertEquals(409, client.send(req.DELETE().build(), HttpResponse.BodyHandlers.discarding()).statusCode());
                api("GET", "/api/ai/conversations/" + single + "/messages", null, 200);
            }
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
            verifyMonitoring(db, platformSession, adminSession, employee);
            verifyUsageIssues(db, adminSession, employee);
            quotaRecovery(db);
            verifyInterruptedDraft(db, previous);
            verifyEditedDefaults(db);
            session = adminSession;
            staffScenarios(db, employee, app.getBean(BusinessTools.class));
            meteringRegression(db, employee);
            session = platformSession;
            verifyModelIdentity(db, employee);

        } finally {
            provider.stop(0);
        }
    }

    // Exercise the production usage writer against the isolated database, after the
    // main HTTP test has checked its provider request count and permission boundaries.
    private void meteringRegression(JdbcTemplate db, ManagementUser user) throws Exception {
        var meter = new UsageMeter(db, json);
        String task = AiView.id();
        var profile =
                new ModelProfiles.Profile(
                        "qa",
                        "测试",
                        "",
                        "fixture",
                        1,
                        new java.math.BigDecimal("0.8"),
                        new java.math.BigDecimal("2.7"),
                        new java.math.BigDecimal("0.1"),
                        true);
        var secondPrice =
                new ModelProfiles.Profile(
                        "qa",
                        "测试",
                        "",
                        "fixture",
                        2,
                        new java.math.BigDecimal("1.8"),
                        new java.math.BigDecimal("2.7"),
                        new java.math.BigDecimal("0.1"),
                        true);
        var first = meter.new Turn(profile, user, AiView.id(), task, "PC", "待识别");
        byte[] body =
                json.writeValueAsBytes(
                        Map.of(
                                "usage",
                                Map.of(
                                        "prompt_tokens",
                                        10000,
                                        "completion_tokens",
                                        1000,
                                        "prompt_tokens_details",
                                        Map.of("cached_tokens", 6000))));
        var sample = first.new Sample();
        sample.accept(body, 0, body.length);
        sample.finish(null);
        sample.finish(null);
        first.classify("新建客户");
        var follow = meter.new Turn(secondPrice, user, AiView.id(), task, "移动端", "回访安排");
        follow.new Sample().finish(new java.net.SocketTimeoutException("timeout"));
        var retry = follow.new Sample();
        retry.accept(body, 0, body.length);
        retry.finish(null);
        var missing = follow.new Sample();
        missing.finish(null);
        var interrupted = meter.new Turn(secondPrice, user, AiView.id(), task, "PC", "计划查询");
        interrupted.new Sample().finish(new java.io.IOException("Canceled"));
        var stopped = interrupted.new Sample();
        stopped.accept(body, 0, body.length);
        stopped.finish(new java.io.IOException("Canceled"));
        String scope = " FROM ai_usage WHERE task_id=? ";
        var checks = new LinkedHashMap<String, String>();
        checks.put("MON-01", "input_tokens=10000");
        checks.put("MON-02", "output_tokens=1000");
        checks.put("MON-03", "cache_tokens=6000 AND input_tokens+output_tokens=11000");
        checks.put(
                "MON-04",
                "fee*1000000=(input_tokens-cache_tokens)*input_price+cache_tokens*cache_price+output_tokens*output_price");
        for (var e : checks.entrySet())
            assertEquals(
                    3,
                    db.queryForObject(
                            "SELECT COUNT(*)" + scope + "AND " + e.getValue(), Integer.class, task),
                    e.getKey());
        assertEquals(
                3,
                db.queryForObject("SELECT COUNT(DISTINCT run_id)" + scope, Integer.class, task),
                "MON-05");
        assertEquals(
                0,
                db.queryForObject("SELECT SUM(fee)" + scope, java.math.BigDecimal.class, task)
                        .compareTo(new java.math.BigDecimal("0.0275")),
                "MON-05");
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*)" + scope + "AND action_name='新建客户'", Integer.class, task),
                "MON-06");
        assertEquals(
                3,
                db.queryForObject(
                        "SELECT COUNT(*)" + scope + "AND action_name='回访安排'", Integer.class, task),
                "MON-06");
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*)" + scope + "AND result='超时' AND fee IS NULL",
                        Integer.class,
                        task),
                "MON-07");
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*)"
                                + scope
                                + "AND result='成功' AND input_tokens IS NULL AND fee IS NULL",
                        Integer.class,
                        task),
                "MON-07");
        for (String filter : List.of("fee IS NULL", "fee=0.0105"))
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*)" + scope + "AND result='连接中断' AND " + filter,
                            Integer.class,
                            task),
                    "MON-08");
        assertEquals(
                6, db.queryForObject("SELECT COUNT(*)" + scope, Integer.class, task), "MON-09");
        assertEquals(
                2,
                db.queryForObject("SELECT COUNT(*)" + scope + "AND retry=1", Integer.class, task),
                "MON-09");
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*)"
                                + scope
                                + "AND revision=1 AND input_price=0.8 AND fee=0.0065",
                        Integer.class,
                        task),
                "MON-12");
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*)" + scope + "AND revision=2 AND fee=0.0105",
                        Integer.class,
                        task),
                "MON-12");
        var now = java.time.LocalDate.now(UsageMeter.ZONE);
        var filter =
                new HashMap<String, Object>(
                        Map.of(
                                "company",
                                user.companyId(),
                                "from",
                                now.minusDays(1).toString(),
                                "to",
                                now.toString(),
                                "requests",
                                true,
                                "hourly",
                                false,
                                "page",
                                0));
        var org = api("POST", "/api/ai/usage", filter, 200).path("data");
        assertTrue(org.path("groups").size() > 0);
        for (var dept : org.path("groups")) {
            filter.put("dept", dept.path("id").asLong());
            var members = api("POST", "/api/ai/usage", filter, 200).path("data");
            for (String metric : List.of("requests", "tokens", "cached")) {
                long sum =
                        members.path("groups")
                                .valueStream()
                                .mapToLong(row -> row.path(metric).asLong())
                                .sum();
                assertEquals(dept.path(metric).asLong(), sum, "MON-11 " + metric);
            }
        }
        if (System.getProperty("ai.meter") != null)
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(System.getProperty("ai.meter")),
                    json.writeValueAsString(
                            db.queryForList(
                                    "SELECT"
                                        + " action_name,revision,input_tokens,output_tokens,cache_tokens,fee,result,retry"
                                            + scope,
                                    task)));
    }

    private void verifyUsageIssues(JdbcTemplate db, String company, ManagementUser user)
            throws Exception {
        session = company;
        var profile =
                new ModelProfiles.Profile(
                        "quality",
                        "测试",
                        "",
                        "test",
                        1,
                        java.math.BigDecimal.ONE,
                        java.math.BigDecimal.ONE,
                        java.math.BigDecimal.ZERO,
                        true);
        var turn =
                new UsageMeter(db, json)
                .new Turn(profile, user, AiView.id(), AiView.id(), "PC", "质量检查");
        turn.new Sample().finish(new java.io.InterruptedIOException("timeout"));
        turn.new Sample().finish(new java.io.IOException("connection reset"));
        turn.new Sample().finish(null);
        for (var payload :
                List.of(
                        Map.of("input_tokens", 10),
                        Map.of("input_tokens", 10, "output_tokens", 2),
                        Map.of(
                                "input_tokens",
                                10,
                                "output_tokens",
                                2,
                                "cached_tokens",
                                2,
                                "cache_creation_input_tokens",
                                1),
                        Map.of("input_tokens", 10, "output_tokens", 2, "cached_tokens", 0))) {
            var sample = turn.new Sample();
            byte[] body = json.writeValueAsBytes(Map.of("usage", payload));
            sample.accept(body, 0, body.length);
            sample.finish(null);
        }
        var day = java.time.LocalDate.now(UsageMeter.ZONE).toString();
        var query =
                new HashMap<String, Object>(
                        Map.of(
                                "from",
                                day,
                                "to",
                                day,
                                "requests",
                                true,
                                "page",
                                0,
                                "hourly",
                                false,
                                "actions",
                                List.of("质量检查")));
        String uri = "/api/ai/usage";
        var data = api("POST", uri, query, 200).path("data");
        assertEquals(7, data.path("total").path("requests").asInt());
        assertEquals(5, data.path("total").path("successes").asInt());
        assertEquals(6, data.path("total").path("unpriced").asInt());
        assertEquals(4, data.path("total").path("missing").asInt());
        assertEquals(6, data.path("issues").size());
        for (String reason :
                List.of("请求超时", "连接中断", "模型未返回 Token", "Token 用量不完整", "缓存用量缺失或异常", "费用无法核算")) {
            assertTrue(
                    data.path("issues")
                            .valueStream()
                            .anyMatch(
                                    v ->
                                            reason.equals(v.path("label").asString())
                                                    && v.path("requests").asInt() == 1));
            query.put("issue", reason);
            var filtered = api("POST", uri, query, 200).path("data");
            assertEquals(1, filtered.path("total").path("requests").asInt());
            assertEquals(reason, filtered.path("records").get(0).path("issue").asString());
            assertEquals(1, filtered.path("trend").get(0).path("requests").asInt());
        }
    }

    private void verifyMonitoring(
            JdbcTemplate db, String platform, String company, ManagementUser user)
            throws Exception {
        String usage = "/api/ai/usage", config = "/api/platform/ai/config";
        var today = java.time.LocalDate.now(UsageMeter.ZONE);
        var query =
                new HashMap<String, Object>(
                        Map.of(
                                "from",
                                today.minusDays(1).toString(),
                                "to",
                                today.toString(),
                                "requests",
                                false,
                                "hourly",
                                false,
                                "page",
                                0));
        session = platform;
        var all = api("POST", usage, query, 200).path("data");
        int total = db.queryForObject("SELECT COUNT(*) FROM ai_usage", Integer.class);
        assertEquals(models.size(), total);
        assertEquals(total, all.path("total").path("requests").asInt());
        assertEquals(7L * total, all.path("total").path("tokens").asLong());
        assertEquals(total * 2L, all.path("total").path("cached").asLong());
        assertEquals(total, all.path("total").path("hits").asInt());
        var sums = all.path("total");
        assertEquals(total * 5L, sums.path("inputTokens").asLong());
        assertEquals(total * 2L, sums.path("outputTokens").asLong());
        assertEquals(total * 5L, sums.path("cacheBase").asLong());
        assertEquals(total, sums.path("successes").asInt());
        assertEquals(total, sums.path("cacheKnown").asInt());
        assertEquals(0, sums.path("unpriced").asInt());
        assertEquals(0, all.path("previous").path("requests").asInt());
        long oldCount = models.stream().filter("qwen3.7-flash"::equals).count();
        assertEquals(
                oldCount * 0.00000228 + (total - oldCount) * 0.000008,
                sums.path("fee").asDouble(),
                1e-12);
        assertEquals(
                oldCount * 0.00000032 + (total - oldCount) * 0.0000014,
                sums.path("savings").asDouble(),
                1e-12);
        for (String dim : List.of("features", "groups", "modelStats", "trend", "results")) {
            assertEquals(
                    7L * total,
                    all.path(dim).valueStream().mapToLong(x -> x.path("tokens").asLong()).sum(),
                    dim);
            assertEquals(
                    sums.path("fee").asDouble(),
                    all.path(dim).valueStream().mapToDouble(x -> x.path("fee").asDouble()).sum(),
                    1e-12);
        }
        for (String metric : List.of("p50", "p95")) {
            int offset = (int) Math.ceil(total * (metric.equals("p50") ? 0.5 : 0.95)) - 1;
            long expected =
                    db.queryForObject(
                            "SELECT duration_ms FROM ai_usage ORDER BY duration_ms LIMIT 1 OFFSET "
                                    + offset,
                            Long.class);
            assertEquals(expected, all.path("latency").path(metric).asLong());
            assertEquals(expected, all.path("trend").get(0).path(metric).asLong());
        }
        assertTrue(
                all.path("latency").path("p95").asLong()
                        >= all.path("latency").path("p50").asLong());
        String probe =
                db.queryForObject(
                        "SELECT task_id FROM ai_usage WHERE company_id=0 LIMIT 1", String.class);
        assertEquals(2, api("GET", usage + "/tasks/" + probe, null, 200).path("data").size());
        var budget = Map.of("company", user.companyId(), "amount", 100, "warning", 80);
        api("PUT", usage + "/budget", budget, 200);
        session = company;
        api("PUT", usage + "/budget", budget, 403);
        api("GET", usage + "/tasks/" + probe, null, 404);
        var restricted = api("POST", usage, query, 200).path("data");
        assertEquals(total - 4, restricted.path("total").path("requests").asInt());
        assertEquals(100, restricted.path("budget").path("amount").asInt());
        assertFalse(restricted.path("budget").has("allocations"));
        assertFalse(restricted.toString().contains("连接测试"));
        var item = restricted.path("records").get(0);
        assertEquals(user.name(), item.path("employee").asString());
        assertTrue(
                api("GET", usage + "/tasks/" + item.path("task").asString(), null, 200)
                                .path("data")
                                .size()
                        > 0);
        query.put("company", 0);
        api("POST", usage, query, 403);
        query.put("company", user.companyId());
        query.put("employee", user.id());
        query.put("requests", true);
        query.put("hourly", true);
        query.put("from", today.toString());
        query.put("actions", List.of(item.path("actionName").asString()));
        var single = api("POST", usage, query, 200).path("data");
        assertEquals(1, single.path("features").size());
        assertEquals(5, single.path("records").get(0).path("inputTokens").asInt());
        session = platform;
        var scoped = api("POST", usage, query, 200).path("data");
        assertEquals(single.path("total"), scoped.path("total"));
        assertEquals(user.name(), scoped.path("records").get(0).path("employee").asString());
        var settings = api("GET", config, null, 200).path("data");
        if (System.getProperty("ai.usage") != null)
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(System.getProperty("ai.usage")),
                    json.writeValueAsString(
                            Map.of("platform", all, "company", restricted, "settings", settings)));
        int version = settings.path("version").asInt();
        var edit =
                new HashMap<String, Object>(
                        Map.of(
                                "provider",
                                "测试供应商",
                                "modelName",
                                "qwen3.8-flash",
                                "baseUrl",
                                "https://example.com/v1",
                                "apiKey",
                                "test-secret-unique",
                                "inputPrice",
                                1,
                                "outputPrice",
                                2,
                                "cachePrice",
                                0.5,
                                "expectedVersion",
                                version));
        session = company;
        api("POST", config + "/profiles", edit, 403);
        session = platform;
        var added = api("POST", config + "/profiles", edit, 200).path("data");
        api("POST", config + "/profiles", edit, 409);
        assertFalse(added.toString().contains("test-secret-unique"));
        assertEquals(3, added.path("profiles").size());
        String id =
                db.queryForObject(
                        "SELECT id FROM ai_model_profile WHERE provider='测试供应商'", String.class);
        var cipher =
                db.queryForObject(
                        "SELECT key_cipher FROM ai_model_profile WHERE id=?", String.class, id);
        assertNotEquals("test-secret-unique", cipher);
        assertEquals(
                id,
                api("PUT", config, Map.of("id", id, "expectedVersion", ++version), 200)
                        .path("data")
                        .path("activeId")
                        .asString());
        edit.put("id", id);
        edit.remove("apiKey");
        edit.put("expectedVersion", ++version);
        edit.put("baseUrl", "https://other.example.com/v1");
        api("POST", config + "/profiles", edit, 400);
        edit.put("baseUrl", "https://example.com/v1");
        edit.put("inputPrice", 3);
        api("POST", config + "/profiles", edit, 200);
        assertEquals(
                cipher,
                db.queryForObject(
                        "SELECT key_cipher FROM ai_model_profile WHERE id=?", String.class, id));
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM ai_model_price WHERE profile_id=?",
                        Integer.class,
                        id));
        api("POST", config + "/remove", Map.of("id", id, "expectedVersion", ++version), 400);
        api("PUT", config, Map.of("id", "default38", "expectedVersion", version), 200);
        api("POST", config + "/remove", Map.of("id", id, "expectedVersion", ++version), 200);
        assertEquals(
                all.path("total"),
                api(
                                "POST",
                                usage,
                                Map.of(
                                        "from",
                                        today.minusDays(1).toString(),
                                        "to",
                                        today.toString(),
                                        "requests",
                                        false,
                                        "hourly",
                                        false,
                                        "page",
                                        0),
                                200)
                        .path("data")
                        .path("total"));
    }

    // Only the model output is scripted. Both identities use normal workbench HTTP and MCP.
    private void oa(
            JdbcTemplate db,
            ManagementUser manager,
            UserAccountRepository users,
            StringRedisTemplate redis)
            throws Exception {
        long staff =
                db.queryForObject("SELECT id FROM sys_user WHERE phone='13812349901'", Long.class);
        db.update("UPDATE sys_user SET must_change_password=0 WHERE id=?", staff);
        var applicant = users.toManagementUser(users.findById(staff), manager.companyId());
        var managerSession = session;
        var day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1);
        db.update(
                "INSERT INTO"
                    + " oa_attendance_rule_year(id,company_id,rule_year,status,company_configured,published_revision,created_by,updated_by)"
                    + " VALUES (98001,?,?,'PUBLISHED',1,1,?,?)",
                manager.companyId(),
                day.getYear(),
                manager.id(),
                manager.id());
        db.update(
                "INSERT INTO"
                    + " oa_attendance_user_rule_config(rule_year_id,company_id,revision,user_id,baseline_date,implicit_holiday_credit,configured_by)"
                    + " VALUES (98001,?,1,?,?,0,?)",
                manager.companyId(),
                staff,
                day,
                manager.id());
        session = login(redis, applicant);
        var date = java.time.LocalDate.now(UsageMeter.ZONE).toString();
        api(
                "POST",
                "/api/ai/usage",
                Map.of("from", date, "to", date, "page", 0, "hourly", false, "requests", false),
                403);
        api("GET", "/api/platform/ai/config", null, 403);
        fresh();
        ask("OA10", "今晚加班两小时，帮我提一下", "oa_leave", Map.of(), "暂不支持加班申请");
        fresh();
        ask(
                "OA08",
                "明天家里有事，请一天事假",
                "oa_leave",
                Map.of("reason", "家里有事", "fromDate", day.toString()),
                "核对请假申请");
        previous = action(previous, "confirm", Map.of());
        assertTrue(previous.toString().contains("等待审批"), previous.toString());
        fresh();
        ask("OA07", "昨天下班忘打卡了，补一下", "oa_correction", Map.of("punchType", "OUT"), "补卡时间");
        previous =
                action(
                        previous,
                        "settings",
                        Map.of(
                                "settings",
                                Map.of(
                                        "punchAt",
                                        day.minusDays(2) + "T18:10",
                                        "punchType",
                                        "OUT",
                                        "reason",
                                        "客户现场忘打卡")));
        previous = action(previous, "confirm", Map.of());
        assertTrue(previous.toString().contains("等待审批"), previous.toString());
        session = managerSession;
        fresh();
        ask(
                "OA01",
                "看看" + applicant.name() + "的请假审批",
                "oa_review",
                Map.of("applicant", applicant.name()),
                "请假申请");
        ask("OA02", "先看看第一条", "oa_review", Map.of(), "家里有事");
        ask("OA03", "同意，按交接安排执行", "oa_review", Map.of(), "核对审批决定");
        ask("OA03-text", "确认提交", "oa_review", Map.of(), "核对审批决定");
        assertEquals(
                "PENDING_MANAGER",
                db.queryForObject(
                        "SELECT status FROM oa_attendance_leave_request WHERE applicant_id=?",
                        String.class,
                        staff));
        var payload = command(previous, "confirm", Map.of());
        var url = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        var saved = api("POST", url, payload, 200).path("data");
        assertEquals(saved, api("POST", url, payload, 200).path("data"));
        assertEquals(
                "APPROVED",
                db.queryForObject(
                        "SELECT status FROM oa_attendance_leave_request WHERE applicant_id=?",
                        String.class,
                        staff));
        fresh();
        ask(
                "OA04",
                applicant.name() + "有补卡要我批吗",
                "oa_review",
                Map.of("applicant", applicant.name(), "application", "CORRECTION"),
                "待我审批");
        previous = action(previous, "inspect:0", Map.of());
        previous = action(previous, "review", Map.of("review", Map.of("decision", "no")));
        assertTrue(previous.toString().contains("驳回时请填写原因"));
        previous =
                action(
                        previous,
                        "review",
                        Map.of("review", Map.of("decision", "no", "opinion", "请核对打卡时间")));
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                "请核对打卡时间",
                db.queryForObject(
                        "SELECT review_comment FROM oa_attendance_correction_request WHERE"
                                + " user_id=? AND status='REJECTED'",
                        String.class,
                        staff));
    }

    private void expansion(JdbcTemplate db, ManagementUser u, BusinessTools tools)
            throws Exception {
        var day = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var tomorrow = day.plusDays(1).toString();
        var out = new LinkedHashMap<String, JsonNode>();
        for (String label : List.of("回访青禾门窗", "核对报价单", "整理合同资料", "去南仓取样")) {
            tools.commit(
                    u,
                    tools.prepare(u, "plan_create", Map.of("name", label, "content", "事项：" + label))
                            .draft());
        }
        fresh();
        ask(
                "P1",
                "今天没弄完的都挪明天去，去南仓那条先别动。",
                "plan_adjust",
                Map.of("mode", "move", "range", "all", "exclude", "南仓", "day", tomorrow),
                "选择计划");
        out.put("01", previous);
        var ids =
                db.queryForList(
                        "SELECT CAST(id AS CHAR) FROM crm_daily_plan_item WHERE plan_name IN"
                                + " ('回访青禾门窗','核对报价单','整理合同资料') AND deleted_at IS NULL ORDER BY id",
                        String.class);
        assertEquals(3, ids.size());
        previous = action(previous, "pick", Map.of("selection", Map.of("ids", ids)));
        out.put("02", previous);
        var dates = new LinkedHashMap<String, String>();
        ids.forEach(id -> dates.put("d" + id, tomorrow));
        previous = action(previous, "settings", Map.of("settings", dates));
        ask("P2", "第二个还是放后天吧。", "plan_adjust", Map.of(), "核对改期");
        out.put("03", previous);
        var command = command(previous, "confirm", Map.of());
        String url = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        previous = api("POST", url, command, 200).path("data");
        assertEquals(previous, api("POST", url, command, 200).path("data"));
        out.put("04", previous);
        assertEquals(
                3,
                db.queryForObject(
                        "SELECT count(*) FROM crm_daily_plan_item i JOIN crm_daily_plan p ON"
                                + " p.id=i.daily_plan_id WHERE i.id IN (?,?,?) AND"
                                + " p.plan_date=IF(i.id=?, ?, ?) AND content_text LIKE"
                                + " CONCAT('%',plan_name,'%')",
                        Integer.class,
                        ids.get(0),
                        ids.get(1),
                        ids.get(2),
                        ids.get(1),
                        day.plusDays(2),
                        day.plusDays(1)));
        fresh();
        ask(
                "P3",
                "明天也帮我安排一下去南仓取样",
                "plan_adjust",
                Map.of("keyword", "去南仓取样", "day", tomorrow),
                "保留原计划");
        out.put("05", previous);
        previous = action(previous, "mode", Map.of("mode", Map.of("mode", "copy")));
        String source =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM crm_daily_plan_item WHERE plan_name='去南仓取样'"
                                + " AND deleted_at IS NULL",
                        String.class);
        previous = action(previous, "settings", Map.of("settings", Map.of("d" + source, tomorrow)));
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT count(*) FROM crm_daily_plan_item WHERE plan_name='去南仓取样' AND"
                                + " is_completed=0",
                        Integer.class));
        var customerIds = new ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            customerIds.add(
                    recordId(
                            tools.commit(
                                    u,
                                    tools.prepare(
                                                    u,
                                                    "customer_create",
                                                    Map.of(
                                                            "name",
                                                            i == 0 ? "青禾门窗" : "南森木业",
                                                            "category",
                                                            "工程客户",
                                                            "phone",
                                                            "202555012" + i,
                                                            "address",
                                                            "南仓路",
                                                            "source",
                                                            "其他"))
                                            .draft())));
        }
        String staff =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM sys_user WHERE phone='13812349901'",
                        String.class);
        String other =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM sys_user WHERE phone='13812349902'",
                        String.class);
        db.update(
                "INSERT INTO crm_customer_category(company_id,category_name,created_by,updated_by)"
                        + " VALUES(?,?,?,?)",
                u.companyId(),
                "验证分类",
                u.id(),
                u.id());
        String category =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM crm_customer_category WHERE"
                                + " category_name='验证分类' LIMIT 1",
                        String.class);
        var selection = Map.of("selection", Map.of("ids", customerIds));
        for (String mode : List.of("add", "remove", "add", "category")) {
            fresh();
            ask(
                    "C-" + mode,
                    mode.equals("category") ? "青禾和南森都改成验证客户" : "调整青禾和南森的协作人",
                    "customer_change",
                    Map.of("customer", "青禾门窗、南森木业", "mode", mode, "person", "周宁"),
                    "选择客户");
            previous = action(previous, "pick", selection);
            if (mode.equals("add")) out.put("06", previous);
            previous =
                    action(
                            previous,
                            "settings",
                            Map.of(
                                    "settings",
                                    Map.of(
                                            "value",
                                            mode.equals("category") ? category : List.of(staff))));
            if (mode.equals("category")) out.put("07", previous);
            previous = action(previous, "confirm", Map.of());
            int present =
                    db.queryForObject(
                            "SELECT COUNT(*) FROM crm_customer_collaborator WHERE customer_id in"
                                    + " (?,?) AND user_id=? AND deleted_at IS NULL",
                            Integer.class,
                            customerIds.get(0),
                            customerIds.get(1),
                            staff);
            assertEquals(mode.equals("remove") ? 0 : 2, present);
        }
        db.update(
                "UPDATE crm_customer SET created_at=NOW()-INTERVAL 50 DAY WHERE id IN (?,?)",
                customerIds.get(0),
                customerIds.get(1));
        db.update(
                "INSERT INTO"
                    + " crm_follow_up(company_id,customer_id,occurred_at,method,content,quote_amount,created_by)"
                    + " VALUES(?,?,NOW()-INTERVAL 36 DAY,'VISIT','核对预算',18000,?)",
                u.companyId(),
                customerIds.getFirst(),
                u.id());
        fresh();
        ask(
                "F1",
                "青禾那条预算写错了，改成八千。",
                "follow_correct",
                Map.of("customer", "青禾门窗", "field", "amount", "replacement", "8000"),
                "核对跟进更正");
        out.put("10", previous);
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_follow_up WHERE customer_id=?",
                        Integer.class,
                        customerIds.getFirst()));
        fresh();
        ask("F2", "哪些客户有一个月没联系了？", "customer_inactive", Map.of("days", "30"), "青禾门窗");
        out.put("11", previous);
        assertTrue(previous.toString().contains("从未跟进"));
        previous = action(previous, "visits", Map.of());
        previous =
                action(
                        previous,
                        "pick",
                        Map.of("selection", Map.of("ids", List.of(customerIds.getFirst()))));
        previous =
                action(
                        previous,
                        "settings",
                        Map.of("settings", Map.of("when", tomorrow + "T15:00")));
        out.put("12", previous);
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT count(*) FROM crm_follow_up WHERE customer_id=?",
                        Integer.class,
                        customerIds.getFirst()));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT count(*) FROM crm_follow_up_plan WHERE customer_id=?",
                        Integer.class,
                        customerIds.getFirst()));
        fresh();
        ask(
                "F3",
                "给青禾再安排回访",
                "follow_schedule",
                Map.of("customer", "青禾门窗", "nextActionAt", tomorrow + "T16:00"),
                "已有回访");
        previous = action(previous, "cancel", Map.of());
        fresh();
        ask(
                "F4",
                "更正青禾跟进的下次回访时间",
                "follow_correct",
                Map.of("customer", "青禾门窗", "field", "when", "replacement", tomorrow + "T16:00"),
                "核对跟进更正");
        previous = action(previous, "confirm", Map.of());
        assertTrue(previous.toString().contains("关联计划尚未调整"));
        previous = action(previous, "sync", Map.of());
        String visitId =
                db.queryForObject(
                        "SELECT CAST(plan_item_id AS CHAR) FROM crm_follow_up_plan WHERE"
                                + " customer_id=?",
                        String.class,
                        customerIds.getFirst());
        previous =
                action(
                        previous,
                        "resolveVisit",
                        Map.of("duplicates", Map.of("visit" + customerIds.getFirst(), visitId)));
        assertTrue(previous.toString().contains("调整原计划"));
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                16,
                db.queryForObject(
                        "SELECT HOUR(scheduled_at) FROM crm_follow_up_plan WHERE customer_id=?",
                        Integer.class,
                        customerIds.getFirst()));
        fresh();
        ask(
                "P5",
                "调整明天回访青禾门窗那件事的级别",
                "plan_adjust",
                Map.of("mode", "priority", "sourceDay", tomorrow, "keyword", "回访青禾门窗"),
                "选择计划");
        int visitVersion =
                db.queryForObject(
                        "SELECT version FROM crm_daily_plan_item WHERE id=?",
                        Integer.class,
                        visitId);
        previous =
                action(
                        previous,
                        "pick",
                        Map.of("selection", Map.of("ids", List.of(ids.getFirst()))));
        previous = action(previous, "settings", Map.of("settings", Map.of("priority", "CRITICAL")));
        assertTrue(previous.toString().contains("重要又紧急"));
        previous = action(previous, "confirm", Map.of());
        assertTrue(previous.toString().contains("已处理"));
        assertEquals(
                visitVersion,
                db.queryForObject(
                        "SELECT version FROM crm_daily_plan_item WHERE id=?",
                        Integer.class,
                        visitId));
        assertEquals(
                "CRITICAL",
                db.queryForObject(
                        "SELECT priority FROM crm_daily_plan_item WHERE id=?",
                        String.class,
                        ids.getFirst()));
        fresh();
        ask(
                "P4",
                "批量完成今天去南仓取样的计划",
                "plan_adjust",
                Map.of("mode", "finish", "keyword", "去南仓取样"),
                "确认提交");
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT count(*) FROM crm_daily_plan_item WHERE plan_name='去南仓取样' AND"
                                + " is_completed=1",
                        Integer.class));
        fresh();
        ask("W1", "今天的工作简报", "work_report", Map.of("scope", "today"), "今日工作简报");
        out.put("13", previous);
        previous = action(previous, "report", Map.of());
        out.put("15", previous);
        assertTrue(previous.toString().contains("复制总结"));
        previous = action(previous, "short", Map.of());
        previous = action(previous, "details", Map.of());
        assertTrue(previous.toString().contains("完成的每日计划"));
        fresh();
        ask("W2", "看看明天的安排", "work_report", Map.of("scope", "tomorrow"), "明日安排");
        out.put("14", previous);
        fresh();
        ask("W3", "本周工作总结", "work_report", Map.of("scope", "week"), "本周工作总结");
        out.put("16", previous);
        fresh();
        ask(
                "C4",
                "青禾和南森都转给陈晨",
                "customer_change",
                Map.of("customer", "青禾门窗、南森木业", "mode", "transfer"),
                "选择客户");
        previous = action(previous, "pick", selection);
        previous = action(previous, "settings", Map.of("settings", Map.of("value", other)));
        out.put("08", previous);
        out.put("09", previous);
        ask("C5", "确认提交", "customer_change", Map.of(), "确认转交");
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_customer WHERE id IN (?,?) AND owner_user_id=?",
                        Integer.class,
                        customerIds.get(0),
                        customerIds.get(1),
                        other));
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_customer WHERE id IN (?,?) AND owner_user_id=?",
                        Integer.class,
                        customerIds.get(0),
                        customerIds.get(1),
                        other));
        if (System.getProperty("ai.expansion") != null)
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(System.getProperty("ai.expansion")),
                    json.writeValueAsString(out));
        scripted = null;
    }

    private String historyPath;
    private JsonNode previous;

    private void fresh() throws Exception {
        historyPath =
                "/api/ai/conversations/"
                        + api("POST", "/api/ai/conversations", Map.of(), 200)
                                .path("data")
                                .path("id")
                                .asString()
                        + "/messages";
        previous = null;
    }

    private void ask(
            String code, String text, String name, Map<String, String> args, String expected)
            throws Exception {
        scripted = new Answer(name, args);
        var request = new LinkedHashMap<String, Object>();
        request.put("clientMessageId", AiView.id());
        request.put("text", text);
        if (previous != null)
            request.put(
                    "replyTo",
                    Map.of(
                            "messageId",
                            previous.path("id").asString(),
                            "revision",
                            previous.path("revision").asInt()));
        api("POST", historyPath, request, 200);
        previous = awaitReply(historyPath);
        assertTrue(previous.toString().contains(expected), code + " " + previous.path("blocks"));
        regression.put(code, previous);
    }

    private void confirmed(String code) throws Exception {
        previous = action(previous, "confirm", Map.of());
        assertTrue(
                previous.path("blocks").toString().contains("已完成"),
                code + " " + previous.path("blocks"));
        regression.put(code, previous);
    }

    private void taskSequence(JdbcTemplate db, BusinessTools tools, ManagementUser employee)
            throws Exception {
        fresh();
        String taskText =
                "今天来了个新客户叫宏达装饰，电话2025550187，科创路12号，老客户介绍的，工程客户，帮我登记一下，明天下午三点提醒我给他打电话，再让周宁一起跟进。";
        ask(
                "tasks-01",
                taskText.replace("科创路12号", "地址科创路12号"),
                "customer_create",
                Map.of(),
                "办理进度");
        assertTrue(previous.toString().contains("添加协作人"), previous.toString());
        assertTrue(previous.toString().contains("开始办理"));
        previous = action(previous, "resume", Map.of());
        String task = previous.path("taskId").asString();
        var post = command(previous, "confirm", Map.of());
        var url = "/api/ai/tasks/" + task + "/actions";
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<JsonNode> submit =
                    () -> {
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                        return api("POST", url, post, 200).path("data");
                    };
            var first = pool.submit(submit);
            var repeated = pool.submit(submit);
            previous = first.get();
            assertEquals(previous, repeated.get());
        }
        assertEquals(previous.path("id"), api("POST", url, post, 200).path("data").path("id"));
        String cid =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM crm_customer WHERE phone='2025550187'",
                        String.class);
        String plans = "SELECT COUNT(*) FROM crm_daily_plan_item WHERE customer_id=" + cid;
        assertEquals(0, db.queryForObject(plans, Integer.class));
        assertFalse(previous.path("actions").toString().contains("\"id\":\"confirm\""));
        ask("tasks-02", "先等等，帮我看看明天有没有其他安排。", "plan_list", Map.of(), "计划");
        assertNotEquals(task, previous.path("taskId").asString());
        ask("tasks-03", "继续办理", "customer_change", Map.of(), "新增协作人");
        assertEquals(task, previous.path("taskId").asString());
        var person =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM sys_user WHERE phone='13812349901'",
                        String.class);
        previous =
                action(previous, "settings", Map.of("settings", Map.of("value", List.of(person))));
        assertTrue(previous.toString().contains("周宁"), previous.toString());
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_customer_collaborator WHERE customer_id=? AND"
                                + " user_id=?",
                        Integer.class,
                        cid,
                        person));
        assertEquals(0, db.queryForObject(plans, Integer.class));
        previous = action(previous, "resume", Map.of());
        assertTrue(previous.toString().contains("宏达装饰"), previous.toString());
        assertTrue(previous.toString().contains("下午三点"), previous.toString());
        previous = action(previous, "confirm", Map.of());
        assertTrue(previous.toString().contains("\"completed\":3"), previous.toString());
        assertEquals(1, db.queryForObject(plans, Integer.class));
        fresh();
        ask(
                "tasks-04",
                "明天上午去南仓拿样品，下午两点去青禾门窗量尺寸，顺便让陈晨把昨天没做完的报价整理一下。",
                "plan_create",
                Map.of(),
                "办理进度");
        assertTrue(previous.toString().contains("陈晨"));
        previous = action(previous, "resume", Map.of());
        previous = action(previous, "confirm", Map.of());
        previous = action(previous, "resume", Map.of());
        assertTrue(previous.toString().contains("下午两点"));
        previous = action(previous, "cancel", Map.of());
        assertTrue(previous.toString().contains("已完成的 1 项保持不变"));
        ask("tasks-cancel", "继续刚才的草稿", "plan_create", Map.of(), "没有可继续");
        fresh();
        tools.commit(
                employee,
                tools.prepare(employee, "plan_create", Map.of("name", "回访客户核对样品")).draft());
        var moveId =
                db.queryForObject(
                        "SELECT CAST(id AS CHAR) FROM crm_daily_plan_item WHERE"
                                + " plan_name='回访客户核对样品'",
                        String.class);
        ask(
                "tasks-move",
                "看看我今天还有哪些事情没做完，把跟客户有关的挪到明天，其他的先留着。",
                "plan_adjust",
                Map.of(),
                "其他计划保持不变");
        var tomorrow = java.time.LocalDate.parse(tools.today()).plusDays(1).toString();
        previous = action(previous, "pick", Map.of("selection", Map.of("ids", List.of(moveId))));
        previous = action(previous, "settings", Map.of("settings", Map.of("d" + moveId, tomorrow)));
        assertTrue(previous.toString().contains("核对改期"), previous.toString());
        previous = action(previous, "confirm", Map.of());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_daily_plan_item i JOIN crm_daily_plan p ON"
                                + " p.id=i.daily_plan_id WHERE i.plan_name='回访客户核对样品' AND"
                                + " p.plan_date=?",
                        Integer.class,
                        tomorrow));
        // The operation never arrived. Refreshing a preview invalidates a delayed POST with its old
        // handle.
        fresh();
        ask("race-preview", "帮我建一条每日计划，整理库存单。", "plan_create", Map.of("name", "整理库存单"), "确认提交");
        var lost = command(previous, "confirm", Map.of());
        var lostPath = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        var recovery = historyPath.replace("/messages", "/actions/") + lost.get("clientActionId");
        var original = Map.of("messageId", previous.path("id").asString());
        api("POST", recovery + "/recheck", original, 200);
        api("POST", recovery + "/recheck", original, 200);
        api("POST", lostPath, lost, 409);
        previous = awaitReply(historyPath);
        assertTrue(previous.toString().contains("原提交未生效"), previous.toString());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_daily_plan_item WHERE plan_name='整理库存单'",
                        Integer.class));
        var saved = command(previous, "confirm", Map.of());
        api("POST", lostPath, saved, 200);
        var recorded = historyPath.replace("/messages", "/actions/") + saved.get("clientActionId");
        api(
                "POST",
                recorded + "/recheck",
                Map.of("messageId", previous.path("id").asString()),
                200);
        assertTrue(api("GET", recorded, null, 200).path("data").path("recorded").asBoolean());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_daily_plan_item WHERE plan_name='整理库存单'",
                        Integer.class));

        // Exceed a batch, verify that later records and records created afterwards are never
        // silently submitted.
        for (int i = 0; i < 22; i++)
            tools.commit(
                    employee,
                    tools.prepare(employee, "plan_create", Map.of("name", "跨批核对" + i)).draft());
        var batch =
                tools.prepare(
                        employee,
                        "plan_completion",
                        Map.of(
                                "period",
                                "daily",
                                "targetMode",
                                "all",
                                "targetName",
                                "跨批核对",
                                "completed",
                                "true"));
        assertTrue(batch.blocks().toString().contains("剩余 2 条"), batch.toString());
        var rest = tools.commit(employee, batch.draft());
        var count =
                "SELECT COUNT(*) FROM crm_daily_plan_item WHERE plan_name LIKE '跨批核对%' AND"
                        + " is_completed=1";
        assertEquals(20, db.queryForObject(count, Integer.class));
        assertThrows(IllegalArgumentException.class, () -> tools.commit(employee, rest.draft()));
        tools.commit(
                employee, tools.prepare(employee, "plan_create", Map.of("name", "跨批核对新增")).draft());
        var last = tools.resume(employee, rest.draft());
        assertEquals(2, last.draft().selection().selected().size());
        assertFalse(last.blocks().toString().contains("跨批核对新增"));
        var changed = last.draft().selection().selected().getFirst();
        db.update("UPDATE crm_daily_plan_item SET version=version+1 WHERE id=?", changed);
        var refresh = tools.commit(employee, last.draft());
        assertTrue(refresh.blocks().toString().contains("清单已变化"));
        assertFalse(refresh.blocks().toString().contains("跨批核对新增"));
        assertEquals(20, db.queryForObject(count, Integer.class));

        scripted = null;
    }

    private void staffScenarios(JdbcTemplate db, ManagementUser admin, BusinessTools tools)
            throws Exception {
        var company = admin.companyId();
        long person =
                db.queryForObject("SELECT id FROM sys_user WHERE phone='13812349901'", Long.class);
        long other =
                db.queryForObject("SELECT id FROM sys_user WHERE phone='13812349902'", Long.class);
        long job =
                db.queryForObject(
                        "SELECT id FROM sys_position WHERE position_code='RP2'", Long.class);
        var readonly =
                new ManagementUser(
                        admin.id(),
                        company,
                        admin.companyName(),
                        "reader",
                        "查询人员",
                        List.of("COMPANY_USER"),
                        List.of("system:user:view"),
                        false,
                        1);
        assertThrows(
                com.xinhe.nexus.management.service.ManagementException.class,
                () -> tools.prepare(readonly, "staff_position", Map.of()));
        assertThrows(
                com.xinhe.nexus.management.service.ManagementException.class,
                () -> tools.prepare(readonly, "staff_status", Map.of()));
        assertThrows(
                com.xinhe.nexus.management.service.ManagementException.class,
                () -> tools.prepare(readonly, "staff_access", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        tools.prepare(
                                admin, "staff_status", Map.of("_person", "1", "state", "disable")));
        assertTrue(
                tools.prepare(
                                admin,
                                "staff_status",
                                Map.of("member", admin.name(), "state", "disable"))
                        .blocks()
                        .toString()
                        .contains("不能通过助手"));
        assertTrue(
                tools.prepare(admin, "staff_directory", Map.of("department", "不存在的外部公司部门"))
                        .blocks()
                        .toString()
                        .contains("没有找到"));
        fresh();
        db.update("UPDATE sys_user SET display_name=? WHERE id IN (?,?)", "陈晨", person, other);
        var editPick =
                tools.lookup(
                        admin,
                        "user_edit",
                        Map.of("targetName", "陈晨", "targetMode", "all", "phone", "13812349763"));
        assertTrue(editPick.blocks().toString().contains("multiple=false"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        tools.select(
                                admin,
                                editPick.draft(),
                                List.of(Long.toString(person), Long.toString(other)),
                                Map.of()));
        ask("ORG01", "仓储组现在有多少人，分别是谁？", "staff_directory", Map.of("department", "仓储组"), "陈晨");
        assertFalse(previous.toString().contains("13812349901"));
        fresh();
        ask(
                "ORG02",
                "把陈晨调到采购组，岗位选验收岗位2。",
                "staff_position",
                Map.of("member", "陈晨", "department", "采购组", "position", "验收岗位2"),
                "选择员工");
        assertTrue(previous.toString().contains("仓储组") && previous.toString().contains("采购组"));
        previous =
                action(
                        previous,
                        "choose",
                        Map.of("choice", Map.of("value", Long.toString(person))));
        assertTrue(previous.path("actions").toString().contains("确认调岗"), previous.toString());
        assertEquals(600, previous.path("lifecycle").path("validSeconds").asInt());
        regression.put("ORG03", previous);
        String link =
                "SELECT position_id FROM sys_user_position WHERE user_id=? AND deleted_at IS NULL";
        assertNotEquals(job, db.queryForObject(link, Long.class, person));
        int beforeConfirm = db.queryForObject("SELECT COUNT(*) FROM ai_usage", Integer.class);
        var request = command(previous, "confirm", Map.of());
        var url = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        var response = api("POST", url, request, 200).path("data");
        assertEquals(response.path("id"), api("POST", url, request, 200).path("data").path("id"));
        assertEquals(
                beforeConfirm,
                db.queryForObject("SELECT COUNT(*) FROM ai_usage", Integer.class),
                "MON-10");
        assertTrue(response.toString().contains("已完成"), response.toString());
        assertFalse(response.path("blocks").toString().contains("验收岗位1"));
        regression.put("ORG04", response);
        assertEquals(job, db.queryForObject(link, Long.class, person));
        assertEquals(job, db.queryForObject(link, Long.class, other));
        fresh();
        int beforeInvite = db.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class);
        ask(
                "ORG05",
                "新同事夏雨入职，给她开个普通员工账号，放在仓储组，岗位是验收岗位1，手机13812349761。",
                "user_invite",
                Map.of("department", "仓储组", "position", "验收岗位1", "name", "夏雨"),
                "生成入职链接");
        confirmed("ORG06");
        assertTrue(previous.toString().contains("复制入职链接"));
        assertEquals(
                beforeInvite, db.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class));
        long summer = finishOnboarding(db, admin, "夏雨", "13812349761");
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT is_company_admin FROM sys_user_company WHERE user_id=?",
                        Integer.class,
                        summer));
        assertTrue(
                tools.prepare(admin, "staff_position", Map.of("member", "夏雨", "position", "验收岗位2"))
                        .blocks()
                        .toString()
                        .contains("选择目标岗位"));
        var deptOnly =
                tools.prepare(admin, "staff_position", Map.of("member", "夏雨", "department", "采购组"));
        assertTrue(deptOnly.blocks().toString().contains("选择目标岗位"));
        assertTrue(deptOnly.actions().stream().noneMatch(a -> "confirm".equals(a.get("id"))));
        assertThrows(
                com.xinhe.nexus.management.service.ManagementException.class,
                () ->
                        tools.cardAction(
                                admin,
                                deptOnly.draft(),
                                "choose",
                                new AiInputs.Forms(Map.of("choice", Map.of("value", "9999999")))));
        assertTrue(
                tools.prepare(admin, "staff_status", Map.of("member", "小夏", "state", "disable"))
                        .blocks()
                        .toString()
                        .contains("选择员工"));
        fresh();
        ask("ORG07", "夏雨离职了，把她的账号停了。", "staff_status", Map.of("member", "夏雨"), "确认停用");
        var stale = previous;
        db.update("UPDATE sys_user SET auth_version=auth_version+1 WHERE id=?", summer);
        api(
                "POST",
                "/api/ai/tasks/" + stale.path("taskId").asString() + "/actions",
                command(stale, "confirm", Map.of()),
                409);
        String status = "SELECT status FROM sys_user WHERE id=?";
        assertEquals("ENABLED", db.queryForObject(status, String.class, summer));
        fresh();
        ask("ORG08", "帮我停用夏雨的账号。", "staff_status", Map.of("member", "夏雨"), "确认停用");
        confirmed("ORG09");
        assertEquals("DISABLED", db.queryForObject(status, String.class, summer));
        fresh();
        ask("ORG10", "夏雨回来了，帮她恢复账号。", "staff_status", Map.of("member", "夏雨"), "确认启用");
        confirmed("ORG11");
        assertEquals("ENABLED", db.queryForObject(status, String.class, summer));
        fresh();
        ask(
                "ORG12",
                "以后仓储组让夏雨负责。",
                "staff_manager",
                Map.of("member", "夏雨", "department", "仓储组"),
                "确认设置");
        confirmed("ORG13");
        assertEquals(
                summer,
                db.queryForObject(
                        "SELECT manager_user_id FROM sys_org_unit WHERE org_code='RG1'",
                        Long.class));
        db.update(
                "INSERT INTO sys_position_permission(company_id,position_id,permission_id) SELECT"
                        + " ?,?,id FROM sys_permission WHERE permission_code='crm:plan:create'",
                company,
                job);
        fresh();
        ask(
                "ORG14",
                "给夏雨加一下验收岗位2的权限。",
                "staff_access",
                Map.of("member", "夏雨", "position", "验收岗位2"),
                "确认授权");
        confirmed("ORG15");
        assertNotEquals(job, db.queryForObject(link, Long.class, summer));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM sys_user_permission WHERE user_id=?",
                        Integer.class,
                        summer));
        assertNull(
                tools.prepare(admin, "staff_access", Map.of("member", "夏雨", "position", "验收岗位2"))
                        .draft());
        assertNull(
                tools.prepare(
                                admin,
                                "staff_position",
                                Map.of("member", "夏雨", "department", "采购组", "position", "验收岗位2"))
                        .draft());
        fresh();
        ask(
                "ORG16",
                "员工夏雨的手机号改成13812349762。",
                "user_edit",
                Map.of("targetName", "夏雨", "phone", "13812349762"),
                "确认修改");
        assertTrue(previous.toString().contains("previous"));
        confirmed("ORG17");
        assertEquals(
                "13812349762",
                db.queryForObject("SELECT phone FROM sys_user WHERE id=?", String.class, summer));
        assertTrue(
                db.queryForObject(
                                "SELECT COUNT(*) FROM sys_operation_log WHERE company_id=? AND"
                                        + " user_id=? AND target_id=? AND"
                                        + " operation_type='SET_USER_PERMISSION'",
                                Integer.class,
                                company,
                                admin.id(),
                                String.valueOf(summer))
                        == 1);
        scripted = null;
        if (System.getProperty("ai.staff") != null) {
            var proof = new LinkedHashMap<String, JsonNode>();
            regression.forEach(
                    (k, v) -> {
                        if (k.startsWith("ORG")) proof.put(k, v);
                    });
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(System.getProperty("ai.staff")),
                    json.writeValueAsString(proof));
        }
    }

    private void verifyEditedDefaults(JdbcTemplate db) throws Exception {
        fresh();
        ask("edited-defaults", "批量创建两条计划，回访客户和下午取样", "plan_batch",
                Map.of("items", "回访客户；下午取样"), "待创建的每日计划");
        previous = action(previous, "edit:1", Map.of());
        scripted = null;
        var values = Map.of("item", Map.of(
                "name", "核对报价", "day", java.time.LocalDate.now(UsageMeter.ZONE).plusDays(1).toString()));
        var id = previous.path("id").asString();
        api("PUT", "/api/ai/conversations/" + previous.path("conversationId").asString() + "/draft",
                Map.of("messageId", id, "revision", 1, "values", values), 200);
        db.update("UPDATE ai_message SET created_at=NOW(3)-INTERVAL 31 MINUTE WHERE id=?", id);
        var refresh = new LinkedHashMap<>(command(previous, "back", Map.of()));
        refresh.put("actionId", "refreshDraft");
        refresh.put("handle", previous.path("lifecycle").path("recoveryHandle").asString());
        String url = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        var restored = api("POST", url, refresh, 200).path("data");
        assertEquals(json.valueToTree(values), restored.path("lifecycle").path("values"));
        assertEquals(json.valueToTree(values),
                api("POST", url, refresh, 200).path("data").path("lifecycle").path("values"));
    }

    private void verifyInterruptedDraft(JdbcTemplate db, JsonNode card) throws Exception {
        String conversation = card.path("conversationId").asString();
        String path = "/api/ai/conversations/" + conversation + "/messages";
        String oldTask = card.path("taskId").asString();
        for (boolean timedOut : List.of(false, true)) {
            String run = AiView.id();
            db.update(
                    "INSERT INTO ai_run(id,conversation_id,task_id,model_id,outcome) VALUES(?,?,?,'mock','running')",
                    run, conversation, oldTask);
            db.update(
                    "UPDATE ai_conversation SET active_run=?,active_since=IF(?,NOW(3)-INTERVAL 5 MINUTE,NOW(3)) WHERE id=?",
                    run, timedOut, conversation);
            if (!timedOut) api("POST", "/api/ai/runs/" + run + "/stop", null, 200);
            var messages = api("GET", path, null, 200).path("data").path("messages");
            var old = messages.valueStream()
                    .filter(m -> m.path("id").equals(card.path("id")))
                    .findFirst().orElseThrow();
            assertTrue(old.path("lifecycle").path("recoverable").asBoolean(), old.toString());
            assertNotEquals(oldTask, db.queryForObject(
                    "SELECT task_id FROM ai_run WHERE id=?", String.class, run));
            assertEquals(timedOut ? "failed" : "stopped", db.queryForObject(
                    "SELECT outcome FROM ai_run WHERE id=?", String.class, run));
        }
        var restored = action(card, "resume", Map.of());
        assertTrue(restored.toString().contains("安澜门业"));
    }

    private void verifyModelIdentity(JdbcTemplate db, ManagementUser employee) throws Exception {
        String profile = AiView.id();
        var date = java.time.LocalDate.now(UsageMeter.ZONE);
        for (int i = 1; i <= 3; i++) {
            db.update(
                    """
                    INSERT INTO ai_usage(id,run_id,task_id,occurred,company_id,company_name,dept_id,
                        dept_name,user_id,user_name,action_name,device,profile_id,provider,model_name,
                        revision,input_price,output_price,cache_price,input_tokens,output_tokens,
                        cache_tokens,fee,savings,duration_ms,result)
                    VALUES(UUID(),UUID(),UUID(),?,?,'测试',0,'测试',?,'测试','切换模型样例','PC',
                        ?,'供应商',?,?,1,1,0,10,5,0,?,0,1,'成功')
                    """,
                    date.atTime(12, 0), employee.companyId(), employee.id(), profile,
                    i == 1 ? "model-a" : "model-b", i, i);
        }
        var filter = new HashMap<String, Object>();
        filter.put("from", date.toString());
        filter.put("to", date.toString());
        filter.put("page", 0);
        filter.put("hourly", false);
        filter.put("actions", List.of("切换模型样例"));
        filter.put("requests", true);
        var report = api("POST", "/api/ai/usage", filter, 200).path("data");
        assertEquals(2, report.path("modelStats").size());
        var model = report.path("models").valueStream()
                .filter(row -> row.path("label").asString().endsWith("model-b"))
                .findFirst().orElseThrow();
        filter.put("model", model.path("id").asString());
        var selected = api("POST", "/api/ai/usage", filter, 200).path("data");
        assertEquals(2, selected.path("total").path("requests").asInt());
        assertEquals(5, selected.path("total").path("fee").asInt());
        assertTrue(selected.path("records").valueStream()
                .allMatch(row -> "model-b".equals(row.path("model").asString())));
    }

    private void quotaRecovery(JdbcTemplate db) throws Exception {
        // Model quota exhaustion while completing a customer must not discard the original form.
        fresh();
        ask("quota-draft", "帮我新建客户安澜门业。", "customer_create", Map.of("name", "安澜门业"), "安澜门业");
        failedModel = true;
        try {
            ask(
                    "quota-interruption",
                    "他们在滨海路。",
                    "customer_create",
                    Map.of("address", "滨海路"),
                    "草稿仍在");
            assertTrue(previous.toString().contains("额度不足"), previous.toString());
        } finally {
            failedModel = false;
        }
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM ai_usage WHERE result='额度不足' AND fee IS NULL AND"
                                + " input_tokens IS NULL",
                        Integer.class));
        previous = action(previous, "resume", Map.of());
        assertTrue(previous.toString().contains("安澜门业"));
        assertFalse(previous.toString().contains("滨海路"));
        scripted = null;
    }

    private void visitAndCancel(JdbcTemplate db) throws Exception {
        fresh();
        ask("cancel1", "明天帮我去银行拿回单", "plan_create", Map.of("name", "银行拿回单"), "银行拿回单");
        ask("cancel2", "不用了，财务说她自己去。", "plan_create", Map.of(), "已取消");
        ask("cancel3", "刚才那个还在吗？", "plan_create", Map.of(), "没有可继续");
        ask("cancel4", "那继续刚才的草稿。", "plan_create", Map.of(), "没有可继续");
        fresh();
        db.update("UPDATE sys_user SET display_name='周宁' WHERE phone='13812349901'");
        ask(
                "visit1",
                "上午来了个客户叫禾木空间，帮我把资料建一下，再给我安排明天下午去他家量尺寸，顺便让周宁一起去。",
                "customer_create",
                Map.of(),
                "协助人");
        previous = action(previous, "resume", Map.of());
        ask(
                "visit2",
                "电话2025550173，科创路12号，老客户介绍的，工程客户。",
                "customer_create",
                Map.of("phone", "2025550173", "address", "科创路12号", "category", "工程客户"),
                "周宁");
        confirmed("visit3");
        String relation =
                "SELECT COUNT(*) FROM crm_daily_plan_item p JOIN crm_customer c ON"
                        + " c.id=p.customer_id JOIN sys_user u ON u.id=p.collaborator_user_id WHERE"
                        + " c.phone='2025550173' AND u.phone='13812349901' AND p.plan_name LIKE"
                        + " '%量尺寸%'";
        assertEquals(0, db.queryForObject(relation, Integer.class));
        previous = action(previous, "resume", Map.of());
        assertTrue(previous.toString().contains("周宁"));
        assertTrue(previous.toString().contains("禾木空间"));
        assertEquals(0, db.queryForObject(relation, Integer.class));
        assertEquals("operation", previous.path("card").path("intent").asString());
        confirmed("visit4");
        assertTrue(previous.path("actions").toString().contains("查今日待办"));
        assertEquals(1, db.queryForObject(relation, Integer.class));
        fresh();
        ask("expireDraft", "帮我建一条每日计划，准备样板", "plan_create", Map.of("name", "准备样板"), "确认提交");
        db.update(
                "UPDATE ai_message SET created_at=NOW(3)-INTERVAL 31 MINUTE WHERE id=?",
                previous.path("id").asString());
        for (String actionId : List.of("resume", "confirm")) {
            api(
                    "POST",
                    "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions",
                    command(previous, actionId, Map.of()),
                    409);
        }
        var refresh = new LinkedHashMap<>(command(previous, "confirm", Map.of()));
        refresh.put("actionId", "refreshDraft");
        refresh.put("handle", previous.path("lifecycle").path("recoveryHandle").asString());
        String url = "/api/ai/tasks/" + previous.path("taskId").asString() + "/actions";
        var renewed = api("POST", url, refresh, 200).path("data");
        assertNotEquals(previous.path("id"), renewed.path("id"));
        assertEquals(previous.path("id"), renewed.path("replaces"));
        assertTrue(renewed.path("actions").toString().contains("确认提交"));
        assertEquals(renewed.path("id"), api("POST", url, refresh, 200).path("data").path("id"));
        api("POST", url, command(previous, "confirm", Map.of()), 409);
        scripted = null;
    }

    private void conversationContinuity() throws Exception {
        fresh();
        ask(
                "G1",
                "帮我登记一家叫纸鹤的客户",
                "customer_create",
                Map.of("name", "纸鹤", "address", "云山路七号"),
                "纸鹤");
        var initial = previous.path("taskId").asString();
        ask(
                "G2",
                "先瞧瞧我明天手上还有什么活儿",
                "plan_list",
                Map.of(
                        "day",
                        java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                                .plusDays(1)
                                .toString()),
                "计划");
        assertNotEquals(initial, previous.path("taskId").asString());
        ask("G3", "继续刚才的客户草稿", "customer_create", Map.of(), "云山路七号");
        assertEquals(initial, previous.path("taskId").asString());
        ask("G4", "另建个客户叫鲸舟", "customer_create", Map.of("name", "鲸舟"), "鲸舟");
        assertFalse(previous.toString().contains("云山路七号"));
        assertNotEquals(initial, previous.path("taskId").asString());
        var other = previous.path("taskId").asString();
        ask("ambiguous-resume", "继续刚才的草稿", "customer_create", Map.of(), "有多份未提交的草稿");
        assertTrue(previous.path("actions").toString().contains("纸鹤"));
        assertTrue(previous.path("actions").toString().contains("鲸舟"));
        ask("resume-named", "切回鲸舟的草稿", "customer_create", Map.of(), "鲸舟");
        assertEquals(other, previous.path("taskId").asString());
        ask("indexed", "第二个是海珠区的，电话 2025550193。", "customer_create", Map.of(), "海珠区");
        assertEquals(other, previous.path("taskId").asString());
        assertTrue(previous.toString().contains("202***0193"));
        ask("first", "回到刚才纸鹤那个。", "customer_create", Map.of(), "云山路七号");
        assertEquals(initial, previous.path("taskId").asString());
        assertFalse(previous.toString().contains("0193"));
        ask("other", "再切回鲸舟那个。", "customer_create", Map.of(), "海珠区");
        assertEquals(other, previous.path("taskId").asString());
        ask("G5", "先别办了", "customer_create", Map.of(), "已取消");
        ask("G6", "继续刚才的草稿", "customer_create", Map.of(), "纸鹤");
        ask("G7", "先暂停", "customer_create", Map.of(), "已暂停");
        ask("G8", "恢复草稿", "customer_create", Map.of(), "纸鹤");
        ask("G9", "取消", "customer_create", Map.of(), "已取消");
        ask("G10", "恢复草稿", "customer_create", Map.of(), "没有可继续");
        fresh();
        ask("G11", "继续刚才的客户草稿", "customer_create", Map.of(), "没有可继续");
        scripted = null;
    }

    // Original December regression prompts through HTTP/MCP. Script only the remote model response.
    private void replayOriginalCases(JdbcTemplate db, ManagementUser u, BusinessTools tools)
            throws Exception {
        fresh();
        ask(
                "A1-V1",
                "今天得给青禾门窗回个电话，问问报价看过没。帮我记到今天的计划里。",
                "plan_create",
                Map.of("name", "青禾门窗回访", "content", "给青禾门窗回电话，询问报价"),
                "未填写");
        confirmed("A1-V2");
        ask(
                "A2-V1",
                "刚想起来，他们下午才有人接。刚才那条改成下午三点打吧。",
                "plan_edit",
                Map.of("content", "下午三点打电话，询问报价"),
                "下午三点");
        confirmed("A2-V2");
        ask("A3-V1", "我今天还有哪几件事没做？", "plan_list", Map.of(), "青禾门窗回访");
        ask("A4-V1", "青禾那个电话打完了，帮我勾掉吧。", "plan_completion", Map.of("targetName", "青禾"), "已完成");
        confirmed("A4-V2");
        ask("A4-V3", "哎，点早了，他们没接，还是放回待办吧。", "plan_completion", Map.of(), "未完成");
        confirmed("A4-V4");
        ask("A5-V1", "青禾这条回访先删了吧。", "plan_delete", Map.of("targetName", "青禾"), "确认提交");
        ask("A5-V2", "算了，留着吧。", "plan_delete", Map.of(), "已取消");
        ask("A5-V3", "再帮我看看，青禾的电话还在今天的待办里吧？", "plan_list", Map.of(), "青禾门窗回访");

        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_daily_plan_item WHERE plan_name='青禾门窗回访' AND"
                                + " version=3 AND is_completed=0 AND content_text LIKE '%下午三点%' AND"
                                + " deleted_at IS NULL",
                        Integer.class));
        fresh();
        ask("B1-V1", "帮我加个今天的计划。", "plan_create", Map.of(), "名称");
        ask("B1-V2", "去南仓点一下刚到的那批货。", "plan_create", Map.of("name", "南仓点货"), "刚到的那批货");
        confirmed("B1-V3");

        String tomorrow =
                java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                        .plusDays(1)
                        .toString();
        ask(
                "B2-V1",
                "明天上午要去南仓收货，帮我记到明天的计划里。",
                "plan_create",
                Map.of("name", "南仓收货", "day", tomorrow),
                "上午");
        confirmed("B2-V2");
        ask("B2-V3", "我明天都安排了哪些计划？", "plan_list", Map.of("day", tomorrow), "南仓收货");

        fresh();
        for (int i = 1; i <= 2; i++) {
            String dept = i == 1 ? "仓储组" : "采购组";
            db.update(
                    "INSERT INTO"
                        + " sys_org_unit(company_id,parent_id,org_code,org_name,org_path,org_level,manager_user_id)"
                        + " SELECT company_id,id,?,?,CONCAT(org_path,?,'/'),2,? FROM sys_org_unit"
                        + " WHERE company_id=? AND parent_id IS NULL LIMIT 1",
                    "RG" + i,
                    dept,
                    900 + i,
                    u.id(),
                    u.companyId());
            db.update(
                    "INSERT INTO sys_position(company_id,org_unit_id,position_code,position_name)"
                            + " SELECT company_id,id,?,? FROM sys_org_unit WHERE org_code=?",
                    "RP" + i,
                    "验收岗位" + i,
                    "RG" + i);
            db.update(
                    "INSERT INTO sys_position_permission(company_id,position_id,permission_id)"
                        + " SELECT pos.company_id,pos.id,perm.id FROM sys_position pos CROSS JOIN"
                        + " sys_permission perm WHERE pos.position_code=? AND perm.permission_code"
                        + " IN ('crm:plan:view','crm:customer:view')",
                    "RP" + i);
            tools.commit(
                    u,
                    tools.prepare(u, "user_invite", Map.of("name", "陈晨", "position", "验收岗位" + i))
                            .draft());
            finishOnboarding(db, u, "陈晨", "1381234990" + i);
        }
        ask(
                "C1-V1",
                "今天这批样品得有人盯一下，给陈晨安排个计划，让他下班前把数量核一遍。",
                "plan_create",
                Map.of("name", "样品核量", "content", "下班前核对样品数量"),
                "采购组");
        ask("C2-V1", "仓储组那个陈晨。", "plan_create", Map.of(), "仓储组");
        confirmed("C2-V2");

        assertEquals(
                "13812349901",
                db.queryForObject(
                        "SELECT u.phone FROM crm_daily_plan_item i JOIN sys_user u ON"
                            + " i.assignee_user_id=u.id WHERE i.plan_name='样品核量' AND i.content_text"
                            + " LIKE '%下班前%'",
                        String.class));
        fresh();
        ask(
                "D1-V1",
                "这周得把三家供应商的报价比一下，帮我加到这周的计划里。",
                "plan_create",
                Map.of("period", "weekly", "name", "比较三家供应商报价"),
                "每周");
        confirmed("D1-V2");
        ask("D1-V3", "我这周都安排了啥？", "plan_list", Map.of("period", "weekly"), "比较三家供应商报价");

        fresh();
        db.update(
                "INSERT INTO crm_customer_category(company_id,category_name,created_by,updated_by)"
                        + " VALUES(?,'工程客户',?,?)",
                u.companyId(),
                u.id(),
                u.id());
        tools.commit(
                u,
                tools.prepare(
                                u,
                                "customer_create",
                                Map.of(
                                        "name",
                                        "禾川装饰",
                                        "phone",
                                        "13800009876",
                                        "address",
                                        "旧地址",
                                        "category",
                                        "工程客户",
                                        "source",
                                        "其他"))
                        .draft());
        ask(
                "E1-V1",
                "上午来了个新客户，叫禾川装饰，先帮我把客户档案建起来。",
                "customer_create",
                Map.of("name", "禾川装饰"),
                "联系电话");
        ask(
                "E1-V2",
                "电话是2025550145，地址在科创路18号一楼。",
                "customer_create",
                Map.of("phone", "2025550145", "address", "科创路18号一楼"),
                "来源");
        ask("E1-V3", "是老客户介绍过来的。", "customer_create", Map.of(), "分类");
        ask("E1-V4", "分类就选工程客户。", "customer_create", Map.of("category", "工程客户"), "同名");

        var field =
                previous.path("blocks")
                        .valueStream()
                        .filter(b -> b.path("type").asString().equals("form"))
                        .findFirst()
                        .orElseThrow();
        previous =
                action(
                        previous,
                        "resolve",
                        Map.of(field.path("id").asString(), Map.of("customerChoice", "new")));
        regression.put("E1-V5", previous);
        confirmed("E1-V6");
        ask(
                "E2-V1",
                "刚才禾川的地址我说错了，是科创路18号二楼，帮我改一下。",
                "customer_edit",
                Map.of("targetName", "禾川", "address", "科创路18号二楼"),
                "二楼");
        confirmed("E2-V2");
        ask(
                "E3-V1",
                "禾川那边刚回我了，样板收到了，想等周五和设计师碰完再定。帮我记一下这次跟进。",
                "follow_add",
                Map.of("targetName", "禾川", "content", "样板收到，周五和设计师碰完再定"),
                "周五");
        ask("E3-V2", "对，记上吧。", "follow_add", Map.of(), "已完成");
        assertTrue(previous.toString().contains("安排回访"));
        {
            previous = action(previous, "schedule", Map.of());
            previous = action(previous, "cancel", Map.of());
            assertTrue(previous.toString().contains("已保存的跟进记录保持不变"));
        }
        ask("E3-V3", "禾川上次怎么说的来着？", "follow_list", Map.of("targetName", "禾川"), "周五");

        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM crm_customer c JOIN crm_follow_up f ON"
                            + " c.id=f.customer_id WHERE c.phone='2025550145' AND"
                            + " c.address='科创路18号二楼' AND c.source='老客户推荐' AND f.next_action_at IS"
                            + " NULL",
                        Integer.class));
        fresh();
        db.update(
                "INSERT INTO sys_position(company_id,org_unit_id,position_code,position_name)"
                        + " SELECT company_id,id,'TEST_SALES','商务助理（演示）' FROM sys_org_unit WHERE"
                        + " company_id=? AND parent_id IS NULL LIMIT 1",
                u.companyId());
        ask("F1-V1", "新同事林晓今天来报到了，帮她开个普通员工账号。", "user_invite", Map.of("name", "林晓"), "岗位");
        ask(
                "F1-V2",
                "她电话是14155550129，岗位就选广州分部的商务助理（演示）。",
                "user_invite",
                Map.of("position", "商务助理（演示）", "phone", "14155550129"),
                "商务助理");
        confirmed("F1-V3");

        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM sys_user WHERE phone='14155550129'", Integer.class));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM hr_onboarding_invitation WHERE company_id=? AND"
                            + " candidate_name='林晓' AND status='PENDING'",
                        Integer.class,
                        u.companyId()));
        scripted = null;
        if (System.getProperty("ai.legacy") != null)
            java.nio.file.Files.writeString(
                    java.nio.file.Path.of(System.getProperty("ai.legacy")),
                    json.writeValueAsString(regression));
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
                    for (String tool :
                            List.of(
                                    "team_progress",
                                    "team_plans",
                                    "plan_assigned",
                                    "work_summary",
                                    "customer_filter",
                                    "follow_due"))
                        assertFalse(tools.prepare(user, tool, Map.of()).blocks().isEmpty(), tool);
                    var targetCustomer = Map.of("customer", "业务验证客户");
                    var fav = tools.prepare(user, "customer_favorite", targetCustomer);
                    tools.commit(user, fav.draft());
                    assertEquals(
                            1,
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM crm_customer_favorite WHERE user_id=? AND"
                                            + " customer_id=? AND deleted_at IS NULL",
                                    Integer.class,
                                    user.id(),
                                    customer));
                    tools.commit(
                            user,
                            tools.prepare(user, "customer_unfavorite", targetCustomer).draft());
                    var note = tools.prepare(user, "follow_plan", targetCustomer);
                    var date = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
                    var together =
                            tools.cardAction(
                                    user,
                                    note.draft(),
                                    "preview",
                                    new AiInputs.Forms(
                                            Map.of(
                                                    "follow",
                                                    Map.of(
                                                            "content",
                                                            "联动跟进",
                                                            "method",
                                                            "ONLINE",
                                                            "occurred",
                                                            date.toString(),
                                                            "createPlan",
                                                            "true"),
                                                    "plan",
                                                    Map.of(
                                                            "name",
                                                            "联合回访",
                                                            "when",
                                                            date.plusDays(1) + "T15:00"))));
                    tools.commit(user, together.draft());
                    assertEquals(
                            1,
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM crm_daily_plan_item WHERE customer_id=?"
                                            + " AND plan_name='联合回访'",
                                    Integer.class,
                                    customer));
                    assertEquals(
                            1,
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM crm_follow_up WHERE customer_id=? AND"
                                            + " content='联动跟进'",
                                    Integer.class,
                                    customer));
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
                    var savedFollow =
                            tools.commit(
                                    user,
                                    tools.prepare(
                                                    user,
                                                    "follow_add",
                                                    Map.of(
                                                            "targetName",
                                                            "已更新客户",
                                                            "content",
                                                            "完成了首次沟通"))
                                            .draft());

                    assertNotNull(savedFollow.draft());
                    var schedule =
                            tools.cardAction(
                                    user, savedFollow.draft(), "schedule", BatchCards.EMPTY);
                    assertTrue(schedule.blocks().toString().contains("回访时间"));
                    var cancel =
                            tools.cardAction(user, schedule.draft(), "cancel", BatchCards.EMPTY);
                    assertTrue(cancel.blocks().toString().contains("已保存的跟进记录保持不变"));
                    assertEquals(
                            1,
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM crm_follow_up WHERE customer_id=? AND"
                                            + " content='完成了首次沟通'",
                                    Integer.class,
                                    customer));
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
                    assertThrows(
                            ManagementException.class,
                            () -> tools.prepare(user, "user_create", Map.of()));
                    assertThrows(
                            ManagementException.class,
                            () ->
                                    tools.commit(
                                            user,
                                            new AiView.Draft(
                                                    "user_create", Map.of(), null, "2026-12-18")));
                    var candidate =
                            Map.of("name", "助手新员工", "position", "验证岗位", "expiresInDays", "3");
                    assertThrows(
                            IllegalArgumentException.class,
                            () ->
                                    tools.prepare(
                                            user, "user_invite", Map.of("expiresInDays", "31")));
                    var preview = tools.prepare(user, "user_invite", candidate);
                    assertTrue(preview.blocks().toString().contains("3 天"));
                    db.update(
                            "UPDATE sys_position SET version=version+1 WHERE company_id=? AND"
                                + " position_code='AI_TEST_POS'",
                            user.companyId());
                    assertThrows(
                            ManagementException.class, () -> tools.commit(user, preview.draft()));
                    tools.commit(user, tools.prepare(user, "user_invite", candidate).draft());
                    finishOnboarding(db, user, "助手新员工", "13801239876");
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
                            () -> tools.prepare(restricted, "user_invite", Map.of()));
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
                message.path("revision").asInt(),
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
