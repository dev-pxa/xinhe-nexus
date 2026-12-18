package com.xinhe.nexus.management.ai;

import static com.xinhe.nexus.management.ai.AiView.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.*;

import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;

class DialogueScopeTest {
    private final ManagementUser user =
            new ManagementUser(
                    5, 2L, "广州分部", "admin", "演示", List.of("COMPANY_ADMIN"), List.of(), false, 1);
    private final CrmService crm = mock(CrmService.class);
    private final BusinessTools tools = new BusinessTools(crm, mock(ManagementSystemService.class));
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
    private final LocalDate tomorrow = today.plusDays(1);

    private Map<String, Object> row(int id, String name, boolean completed, boolean mine) {
        var r = new HashMap<String, Object>();
        r.put("id", id);
        r.put("name", name);
        r.put("displayDate", tomorrow.toString());
        r.put("sourceDate", tomorrow.toString());
        r.put("version", 0);
        r.put("completed", completed);
        r.put("canDelete", mine);
        r.put("canEdit", mine);
        r.put("contentHtml", name);
        r.put("ownerName", "测试");
        r.put("ownerId", 5);
        return r;
    }

    private void setup(List<Map<String, Object>> rows) {
        when(crm.planItems(
                        any(),
                        eq(user),
                        anyInt(),
                        anyInt(),
                        anyInt(),
                        anyInt(),
                        any(),
                        eq(tomorrow),
                        any()))
                .thenAnswer(
                        call -> {
                            Boolean completed = call.getArgument(8);
                            var filtered =
                                    rows.stream()
                                            .filter(
                                                    r ->
                                                            completed == null
                                                                    || completed.equals(
                                                                            r.get("completed")))
                                            .toList();
                            return Map.of("items", filtered, "total", filtered.size());
                        });
        for (var r : rows)
            when(crm.planItem(any(), eq(user), eq(((Number) r.get("id")).longValue())))
                    .thenReturn(r);
    }

    private Draft follow(Draft d, String q) {
        var reply = tools.continueCard(user, d, q);
        assertNotNull(reply, q);
        assertNotNull(reply.draft(), q);
        return reply.draft();
    }

    @Test
    void deletionOnlyNarrowsAndAmbiguousExclusionRemovesConfirmation() {
        var customer = row(3, "发色卡", false, true);
        customer.put("customerId", 18L);
        setup(
                List.of(
                        row(1, "打印", false, true),
                        row(2, "送货", true, true),
                        customer,
                        row(4, "回访老客户", false, true),
                        row(5, "外派", false, false)));
        var d =
                tools.lookup(
                                user,
                                "plan_delete",
                                Map.of("targetDate", tomorrow.toString(), "targetMode", "all"))
                        .draft();
        assertEquals(List.of("1", "2", "3", "4"), d.selection().selected());
        d = follow(d, "等等，做完的别删。");
        assertEquals(List.of("1", "3", "4"), d.selection().selected());
        d = follow(d, "没做完的里面，跟客户有关的也留着。");
        assertEquals(List.of("1"), d.selection().selected());
        d = follow(d, "你先告诉我最后要删哪几条。");
        assertEquals(List.of("1"), d.selection().selected());
        var unclear = follow(d, "和财务相关的也别删。");
        assertFalse(unclear.selection().ready());
        assertTrue(unclear.selection().selected().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> tools.commit(user, unclear));
        assertEquals("取消", TurnIntent.confirmation("算了，一条都别删。"));
        assertEquals("取消", TurnIntent.confirmation("不用了，财务说她自己去。"));
        assertEquals("", TurnContext.resumeDomain("那继续刚才的草稿。"));
        verify(crm, never()).deletePlanItem(any(), any(), anyLong(), anyInt());
    }

    @Test
    void deletionExcludesUnlinkedCustomerCluesFromBothBodyAndRemark() {
        var quote = row(1, "整理资料", false, true);
        quote.put("contentText", "核对报价");
        quote.put("remark", "");
        var follow = row(2, "电话", false, true);
        follow.put("contentText", "资料确认");
        follow.put("remark", "给客户回访");
        var other = row(3, "盘点", false, true);
        other.put("contentText", "查库存");
        other.put("remark", "");
        setup(List.of(quote, follow, other));
        var draft =
                tools.lookup(
                                user,
                                "plan_delete",
                                Map.of("targetDate", tomorrow.toString(), "targetMode", "all"))
                        .draft();
        var narrow = follow(draft, "客户相关的别删");
        assertEquals(List.of("3"), narrow.selection().selected());
        tools.commit(user, narrow);
        verify(crm).deletePlanItem(any(), eq(user), eq(3L), eq(0));
        verify(crm, times(1)).deletePlanItem(any(), any(), anyLong(), anyInt());
    }

    private Reply timeChange() {
        return tools.prepare(
                user,
                "plan_edit",
                Map.of("targetDate", tomorrow.toString(), "targetMode", "all", "content", "下午三点"));
    }

    @Test
    void batchTimeChangeKeepsEachReviewedBodyAcrossSerialization() {
        var first = row(1, "上午九点，核对报价", false, true);
        var second = row(2, "上午十点，盘点库存", false, true);
        var empty = row(3, "取件", false, true);
        empty.put("contentHtml", "");
        setup(List.of(first, second, empty));
        var preview = timeChange();
        assertTrue(preview.blocks().toString().contains("下午三点，盘点库存"));
        var json = new tools.jackson.databind.ObjectMapper();
        var draft = json.readValue(json.writeValueAsString(preview.draft()), Draft.class);
        tools.commit(user, draft);
        verify(crm).updatePlanItem(any(), eq(user), eq(1L), argThat(v -> "下午三点，核对报价".equals(v.contentHtml())));
        verify(crm).updatePlanItem(any(), eq(user), eq(2L), argThat(v -> "下午三点，盘点库存".equals(v.contentHtml())));
        verify(crm).updatePlanItem(any(), eq(user), eq(3L), argThat(v -> "下午三点".equals(v.contentHtml())));
    }

    @Test
    void timeChangeRebuildsTheNextBatchUsingItsOwnOriginal() {
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 21; i++) rows.add(row(i, "上午九点，项目" + i, false, true));
        setup(rows);
        var first = timeChange();
        assertEquals(20, first.draft().selection().planBodies().size());
        var remaining = tools.commit(user, first.draft());
        verify(crm, never()).updatePlanItem(any(), any(), eq(21L), any());
        var second = tools.resume(user, remaining.draft());
        assertEquals("下午三点，项目21", second.draft().selection().planBodies().get("21"));
        tools.commit(user, second.draft());
        verify(crm).updatePlanItem(any(), eq(user), eq(21L), argThat(v -> "下午三点，项目21".equals(v.contentHtml())));
    }

    @Test
    void credentialGuardAllowsHelpAndUsageQuestions() {
        for (String request : List.of("怎么修改初始密码", "系统密码是什么规则？", "Token 是什么？", "查看 Token 用量"))
            assertDoesNotThrow(() -> TurnContext.checkMessage(request));
        for (String request : List.of("密码是示例", "密钥=test-only", "Bearer test-value", "API Key: sample"))
            assertThrows(IllegalArgumentException.class, () -> TurnContext.checkMessage(request));
    }

    @Test
    void richTextOrChangedSecondItemPreventsBatchCommit() {
        var second = row(2, "盘点", false, true);
        setup(List.of(row(1, "报价", false, true), second));
        var firstPreview = timeChange();
        second.put("version", 1);
        tools.commit(user, firstPreview.draft());
        second.put("contentHtml", "<p>盘点库存</p>");
        var refused = timeChange();
        assertNull(refused.draft());
        assertTrue(refused.blocks().toString().contains("格式内容"));
        verify(crm, never()).updatePlanItem(any(), any(), anyLong(), any());
    }

    @Test
    void unchangedFirstAndMiddleBatchesStillOfferTheLastPlan() {
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 41; i++) {
            var r = row(i, "计划" + i, false, true);
            r.put("priority", i <= 40 ? "CRITICAL" : "ROUTINE");
            rows.add(r);
        }
        setup(rows);
        var changes = new PlanChanges(crm, Clock.system(ZoneId.of("Asia/Shanghai")));
        var args = new LinkedHashMap<>(Map.of("mode", "priority", "sourceDay", tomorrow.toString()));
        var json = new tools.jackson.databind.ObjectMapper();
        String ids = json.writeValueAsString(rows.stream().map(r -> r.get("id")).toList());
        var pick = new AiInputs.Forms(Map.of("selection", Map.of("ids", ids)));
        var settings = new AiInputs.Forms(Map.of("settings", Map.of("priority", "CRITICAL")));
        changes.render(user, args, "pick", pick);
        for (int checked : List.of(20, 40)) {
            var result = changes.render(user, args, "settings", settings);
            assertTrue(result.actions().stream().anyMatch(a -> "batchNext".equals(a.get("id"))));
            assertEquals("" + checked, result.draft().args().get("_skipped"));
            changes.render(user, args, "batchNext", BatchCards.EMPTY);
        }
        var review = changes.render(user, args, "settings", settings);
        assertEquals("41", review.draft().args().get("_selected"));
        var done = changes.render(user, args, "confirm", BatchCards.EMPTY);
        assertTrue(done.blocks().toString().contains("已办理 1 项，无需修改 40 项"));
        verify(crm).updatePlanItem(any(), eq(user), eq(41L), any());
        verify(crm, times(1)).updatePlanItem(any(), any(), anyLong(), any());
    }

    @Test
    void unchangedCustomerBatchStillOffersTheRemainingCustomer() {
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 21; i++) {
            Map<String, Object> r = Map.of(
                    "id", i, "version", 1, "customerName", "客户" + i,
                    "categoryId", i <= 20 ? 1 : 2, "collaboratorUserIds", List.of());
            rows.add(r);
            when(crm.customer(user, i)).thenReturn(r);
        }
        when(crm.customers(user, null, null, null, null, null)).thenReturn(rows);
        when(crm.categories(user)).thenReturn(List.of(Map.of("id", 1, "categoryName", "工程")));
        var changes = new CustomerChanges(crm, Clock.system(ZoneId.of("Asia/Shanghai")));
        var args = new LinkedHashMap<>(Map.of("mode", "category"));
        String ids = new tools.jackson.databind.ObjectMapper().writeValueAsString(rows.stream().map(r -> r.get("id")).toList());
        var pick = new AiInputs.Forms(Map.of("selection", Map.of("ids", ids)));
        var settings = new AiInputs.Forms(Map.of("settings", Map.of("value", "1")));
        changes.render(user, args, "pick", pick);
        var result = changes.render(user, args, "settings", settings);
        assertEquals("21", result.draft().args().get("_remaining"));
        assertTrue(result.actions().stream().anyMatch(a -> "batchNext".equals(a.get("id"))));
        changes.render(user, args, "batchNext", BatchCards.EMPTY);
        assertEquals("21", changes.render(user, args, "settings", settings).draft().args().get("_selected"));
    }

    @Test
    void moveUsesOriginalPageAndDoesNotCopyAnotherItemsChanges() {
        setup(
                List.of(
                        row(8, "去南仓拿样品", false, true),
                        row(10, "去南仓盘点库存", false, true),
                        row(11, "去北仓拿样品", false, true)));
        var list = tools.prepare(user, "plan_list", Map.of("day", tomorrow.toString())).draft();
        var detail = follow(list, "第二个具体是干嘛的？");
        var move = follow(detail, "这个帮我挪到后天。");
        assertEquals(List.of("10"), move.selection().selected());
        assertEquals(today.plusDays(2).toString(), move.args().get("day"));
        var back = follow(move, "算了，还是明天吧，下午去。");
        assertEquals(tomorrow.toString(), back.args().get("day"));
        assertEquals("8", follow(back, "那第一个呢？").args().get("id"));
        var choices = follow(list, "拿样品那个改到下午。");
        assertEquals(2, choices.selection().candidates().size());
        assertFalse(choices.selection().ready());
        var south = follow(choices, "南仓的，北仓那个别动。");
        assertEquals(List.of("8"), south.selection().selected());
        var inventory = follow(south, "盘点那条还是上午吧。");
        assertEquals(List.of("10"), inventory.selection().selected());
        assertEquals("上午，去南仓盘点库存", inventory.args().get("content"));
        assertNull(inventory.args().get("name"));
    }

    @Test
    void distinctCustomerTasksAndPhoneCorrections() {
        var d =
                new Draft(
                        "customer_create",
                        Map.of("name", "南森木业", "phone", "2025550136"),
                        null,
                        today.toString());
        assertEquals("悦家装饰", CustomerDialogue.second(d, "这个先放一边，再来一个，叫悦家装饰。"));
        assertEquals("南森", TurnContext.namedDraft("回到刚才南森那个。"));
        assertEquals("悦家", TurnContext.namedDraft("再切回悦家那个。"));
        assertEquals("", TurnContext.resumeDomain("行，接着刚才那个。"));
        var edited = CustomerDialogue.correction(d.args(), "等等，电话最后两位是 63，我刚说反了。");
        assertEquals("2025550163", edited.get("phone"));
        assertEquals("2025550136", d.args().get("phone"));
        assertEquals(
                "2025550148",
                CustomerDialogue.correction(d.args(), "把它的电话补上，2025550148。").get("phone"));
    }

    @Test
    void linkedPlanRequiresItsOwnPreviewAndUsesCommittedCustomer() {
        when(crm.categories(user)).thenReturn(List.of(Map.of("id", 1, "categoryName", "工程客户")));
        var initial =
                CustomerDialogue.visit(
                        tools, user, "上午来了个客户叫禾木空间，帮我把资料建一下，再给我安排明天下午去他家量尺寸，顺便让周宁一起去。", today);
        assertEquals("customer_create", initial.draft().tool());
        assertEquals("周宁", initial.draft().nextPlan().collaborator());
        assertEquals(tomorrow.toString(), initial.draft().nextPlan().day());
        var queued = CustomerDialogue.next(new ArrayList<>(), initial.draft(), 87);
        assertEquals("87", queued.draft().args().get("customer"));
        assertTrue(queued.actions().stream().noneMatch(a -> "confirm".equals(a.get("id"))));
        assertNull(
                CustomerDialogue.visit(
                        tools, user, "别给客户叫禾木空间，帮我把资料建一下，再给我安排明天下午去他家量尺寸，顺便让周宁一起去。", today));
    }
}
