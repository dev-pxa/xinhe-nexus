package com.xinhe.nexus.management.ai;

import com.xinhe.nexus.common.api.ApiResponse;
import com.xinhe.nexus.management.auth.ManagementUser;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

@RestController
@RequestMapping("/api/ai")
class ChatController {
    private final Conversations chat;
    private final QwenAgent agent;

    ChatController(Conversations chat, QwenAgent agent) {
        this.chat = chat;
        this.agent = agent;
    }

    @GetMapping("/conversations")
    ApiResponse<?> list(@RequestAttribute("currentUser") ManagementUser u) {
        return ApiResponse.success(chat.list(u));
    }

    @DeleteMapping({"/conversations", "/conversations/{id}"})
    ApiResponse<?> delete(
            @RequestAttribute("currentUser") ManagementUser u,
            @PathVariable(required = false) String id) {
        return ApiResponse.success(chat.delete(u, id));
    }

    @PostMapping("/conversations")
    ApiResponse<?> create(@RequestAttribute("currentUser") ManagementUser u) {
        return ApiResponse.success(chat.create(u));
    }

    @GetMapping("/conversations/{id}/messages")
    ApiResponse<?> messages(
            @RequestAttribute("currentUser") ManagementUser u, @PathVariable String id) {
        return ApiResponse.success(chat.snapshot(u, id));
    }

    @PostMapping("/conversations/{id}/messages")
    ApiResponse<?> send(
            @RequestAttribute("currentUser") ManagementUser u,
            @PathVariable String id,
            @RequestBody Conversations.Send input,
            HttpServletRequest request) {
        return ApiResponse.success(chat.send(u, id, input, new QwenAgent.Session(request, u)));
    }

    @PutMapping("/conversations/{id}/draft")
    ApiResponse<?> autosave(
            @RequestAttribute("currentUser") ManagementUser user,
            @PathVariable String id,
            @RequestBody DraftStore.Patch patch) {
        return ApiResponse.success(chat.autosave(user, id, patch));
    }

    @GetMapping("/conversations/{id}/actions/{key}")
    ApiResponse<?> actionResult(
            @RequestAttribute("currentUser") ManagementUser user,
            @PathVariable String id,
            @PathVariable String key) {
        return ApiResponse.success(chat.actionResult(user, id, key));
    }

    @PostMapping("/conversations/{id}/actions/{key}/recheck")
    ApiResponse<?> recheck(
            @RequestAttribute("currentUser") ManagementUser user,
            @PathVariable String id,
            @PathVariable String key,
            @RequestBody Map<String, String> request) {
        chat.recheck(user, id, key, request.get("messageId"));
        return ApiResponse.success(Map.of("checked", true));
    }

    @PostMapping("/tasks/{id}/actions")
    ApiResponse<?> act(
            @RequestAttribute("currentUser") ManagementUser u,
            @PathVariable String id,
            @RequestBody Conversations.Submit input,
            HttpServletRequest req) {
        return ApiResponse.success(agent.submit(new QwenAgent.Session(req, u), id, input));
    }

    @PostMapping("/runs/{id}/stop")
    ApiResponse<?> stop(
            @RequestAttribute("currentUser") ManagementUser u, @PathVariable String id) {
        return ApiResponse.success(chat.run(u, id, true));
    }

    @GetMapping(value = "/runs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(
            @RequestAttribute("currentUser") ManagementUser u,
            @PathVariable String id,
            @RequestHeader(value = "Last-Event-ID", defaultValue = "0") long last,
            jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-store");
        chat.run(u, id, false);
        var stream = new SseEmitter(25000L);
        Thread.startVirtualThread(
                () -> {
                    try {
                        stream.send(SseEmitter.event().comment("connected").reconnectTime(1000));
                        int shown = (int) Math.min(Integer.MAX_VALUE, Math.max(0, last - 1));
                        AiView.Progress stage = null;
                        for (int i = 0; i < 68; i++) {
                            var r = chat.run(u, id, false);
                            if (!"running".equals(r.get("outcome"))) {
                                if (last < 2147483646)
                                    stream.send(
                                            SseEmitter.event()
                                                    .id("2147483646")
                                                    .data(
                                                            Map.of(
                                                                    "schemaVersion",
                                                                    1,
                                                                    "runId",
                                                                    id,
                                                                    "seq",
                                                                    2147483646,
                                                                    "type",
                                                                    "message.snapshot",
                                                                    "message",
                                                                    r.get("message"))));
                                stream.send(
                                        SseEmitter.event()
                                                .id("2147483647")
                                                .data(
                                                        Map.of(
                                                                "schemaVersion",
                                                                1,
                                                                "runId",
                                                                id,
                                                                "seq",
                                                                2147483647,
                                                                "type",
                                                                "run.end",
                                                                "outcome",
                                                                r.get("outcome"),
                                                                "taskId",
                                                                r.get("taskId"))));
                                break;
                            }
                            AiView.Progress current = chat.stage(id);
                            if (current != null && !current.equals(stage)) {
                                stage = current;
                                stream.send(
                                        SseEmitter.event()
                                                .data(
                                                        Map.of(
                                                                "schemaVersion",
                                                                1,
                                                                "runId",
                                                                id,
                                                                "type",
                                                                "run.progress",
                                                                "label",
                                                                stage.label(),
                                                                "phase",
                                                                stage.phase())));
                            }
                            String partial = chat.partial(id);
                            if (partial.length() > shown) {
                                var msg = Conversations.outputId(id);
                                if (shown == 0) {
                                    var block =
                                            Map.of(
                                                    "type",
                                                    "text",
                                                    "id",
                                                    id,
                                                    "text",
                                                    "",
                                                    "fallback",
                                                    "");
                                    var skeleton =
                                            Map.of(
                                                    "schemaVersion",
                                                    1,
                                                    "id",
                                                    msg,
                                                    "conversationId",
                                                    r.get("conversationId"),
                                                    "taskId",
                                                    r.get("taskId"),
                                                    "runId",
                                                    id,
                                                    "revision",
                                                    1,
                                                    "role",
                                                    "assistant",
                                                    "blocks",
                                                    java.util.List.of(block),
                                                    "actions",
                                                    java.util.List.of(),
                                                    "createdAt",
                                                    java.time.Instant.now().toString());
                                    stream.send(
                                            SseEmitter.event()
                                                    .id("1")
                                                    .data(
                                                            Map.of(
                                                                    "schemaVersion",
                                                                    1,
                                                                    "runId",
                                                                    id,
                                                                    "seq",
                                                                    1,
                                                                    "type",
                                                                    "message.snapshot",
                                                                    "message",
                                                                    skeleton)));
                                }
                                int seq = partial.length() + 1;
                                stream.send(
                                        SseEmitter.event()
                                                .id(Integer.toString(seq))
                                                .data(
                                                        Map.of(
                                                                "schemaVersion",
                                                                1,
                                                                "runId",
                                                                id,
                                                                "seq",
                                                                seq,
                                                                "type",
                                                                "text.delta",
                                                                "messageId",
                                                                msg,
                                                                "blockId",
                                                                id,
                                                                "revision",
                                                                1,
                                                                "append",
                                                                partial.substring(shown))));
                                shown = partial.length();
                            }
                            if (i % 16 == 15) stream.send(SseEmitter.event().comment("processing"));
                            Thread.sleep(300);
                        }
                        stream.complete();
                    } catch (Exception e) {
                        stream.completeWithError(e);
                    }
                });
        return stream;
    }
}
