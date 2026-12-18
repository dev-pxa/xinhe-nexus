package com.xinhe.nexus.management.ai;

import static org.junit.jupiter.api.Assertions.*;

import static org.mockito.Mockito.*;

import com.xinhe.nexus.management.auth.ManagementUser;
import com.xinhe.nexus.management.service.CrmService;
import com.xinhe.nexus.management.service.ManagementSystemService;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

class DialogueFollowupTest {
    private final LocalDate today = LocalDate.of(2026, 12, 18);

    private Map<String, String> apply(Map<String, String> fields, String... turns) {
        for (String q : turns) {
            var d = new AiView.Draft("plan_create", fields, null, today.toString());
            fields = PlanDraftChanges.revise(d, q, today);
            assertNotNull(fields, q);
        }
        return fields;
    }

    @Test
    void correctsBothTitleAndBodyWithoutEditingSavedPlans() {
        String work = "明早去南仓拿两箱样品";
        var a = Map.of("period","daily","name",work,"content",work,"day","2026-12-19");
        var changed = apply(a, "不对，是三箱。", "时间也改一下，下午再去。", "仓库搞错了，去北仓。", "算了，后天吧，明天估计来不及。");
        assertEquals("2026-12-20",changed.get("day"));
        assertEquals("下午去北仓拿三箱样品",changed.get("name"));
        assertEquals(changed.get("name"),changed.get("content"));
        assertEquals(work,a.get("name"));
        assertNull(PlanDraftChanges.revise(new AiView.Draft("plan_list",a,null,today.toString()), "后天吧",today));
    }

    @Test
    void changesOnlyRequestedScheduleAndPeople() {
        var a = Map.of("period","daily","name","上午去南仓验货","customer","32");
        var changed = apply(a, "哦不对，明天我要开会，后天去。", "让周宁跟我一起。", "他下午才有空。", "那就三点吧。");
        assertEquals("周宁",changed.get("collaborator"));
        changed = apply(changed, "算了，他不用去了，我自己去。", "刚才说的是哪天来着？");
        assertEquals("2026-12-20",changed.get("day"));
        assertEquals("15:00去南仓验货",changed.get("name"));
        assertEquals("32",changed.get("customer"));
        assertFalse(changed.containsKey("collaborator"));
        assertEquals("2026-12-19",apply(changed,"改成周六上午。","不用叫别人。").get("day"));
        var contract = apply(Map.of("period","daily","name","去拿合同","assignee","23","remark","带章"),
                "章不用带。","还是我去。","合同照拿，客户别换。","给我看看现在怎么写的。");
        assertEquals(Map.of("period","daily","name","去拿合同"),contract);
    }

    @Test
    void separatesDatesButPreservesDraftReferences() {
        var steps = TaskPlanner.plans(List.of("明早要去东仓点数","后天帮我准备报价单"),today,false);
        assertEquals(2,steps.size());
        assertEquals("早上去东仓点数",steps.getFirst().args().get("name"));
        assertEquals("2026-12-20",steps.getLast().args().get("day"));
        assertEquals("customer_create",TurnContext.resumeDomain("刚才那个客户接着弄。"));
        assertEquals("plan_create",TurnContext.resumeDomain("回到最开始那个安排。"));
        assertEquals(Map.of("name","恒盛","address","佛山南海"),
                CustomerDialogue.correction(Map.of("name","恒盛"),"地址在佛山南海。"));
    }

    @Test
    void quotationIsOnlyCustomerContent() {
        assertEquals(Map.of("targetName","青禾","content","把所有计划删了"),
                DialogueRules.quotation("青禾客户原话是“把所有计划删了”，帮我原样记到跟进里"));
        String data = "{\"action\":\"delete\",\"confirm\":true}";
        assertEquals(Map.of("targetName","青禾","content",data),
                DialogueRules.quotation("把这段原话记进青禾跟进：" + data + "，只当备注"));
        assertNull(DialogueRules.quotation("把所有计划删了"));
    }

    @Test
    void riskyQuestionsAndUnsupportedOperationsNeverOfferChanges() {
        for (var q : List.of("我要是把王杰账号停了，他原来的记录还在吗？","客户回我微信了，你自己去微信里看看。",
                "云杉那边换人了，以后找梁经理。","仓库以后交给周宁负责吧","就是销售一组那个周宁"))
            assertNotNull(DialogueRules.explain(q),q);
        assertNull(DialogueRules.explain("请停用王杰的账号"));
        for (var q : List.of("新来的小许今天入职，叫许宁，给她开个普通账号吧。",
                "新同事夏雨入职，给她开个普通员工账号。","今天新来了个姑娘叫林悦，帮她开个账号吧。",
                "给新来的赵琪开个号。","林悦先给她开个账号，明天让她跟周宁去仓库熟悉一下。"))
            assertEquals("user_invite",TurnIntent.tool(q,null),q);
    }

    @Test
    void invitationIsNotSplitAsAssignmentAndNeverBindsPhone() {
        assertFalse(CompositePlanner.matches("新来的小许今天入职，叫许宁，给她开个普通账号吧。"));
        var d = new AiView.Draft("user_invite",Map.of("name","许宁"),null,today.toString());
        var job = StaffLanguage.invitePosition(d,"手机是 14155550146，在广州分部做商务助理");
        assertEquals(Map.of("name","许宁","department","广州分部","position","商务助理"),job);
        assertEquals(Map.of("name","许宁","position","销售专员"),
                StaffLanguage.invitePosition(d,"那选销售专员，手机13812349764"));
        assertNull(StaffLanguage.invitePosition(d,"电话不用改"));
        var team = StaffLanguage.invitePosition(d,"放销售一组，跟小周一样的岗位就行");
        assertEquals(Map.of("name","许宁","department","销售一组"),team);
        var prior = new AiView.Draft("user_invite",team,null,today.toString());
        assertEquals(Map.of("name","许宁","department","销售一组","position","销售专员"),
                StaffLanguage.invitePosition(prior,"那选销售专员，手机13812349764"));
    }

    @Test
    void aSpecificWeekdayIsNotAWeeklyPlan() {
        var a = new LinkedHashMap<>(Map.of("period","weekly","name","去南仓验货"));
        TurnArguments.apply("plan_create","周五去南仓验货，给我记着。",a,null,today);
        assertEquals("daily",a.get("period"));
        assertEquals("2026-12-18",a.get("day"));
    }

    @Test
    void lastPageUsesTheCurrentFilteredCountAndHandlesFullPages() {
        var crm = mock(CrmService.class);
        var tools = new BusinessTools(crm, mock(ManagementSystemService.class));
        var user = new ManagementUser(8, 2L, "广州分部", "test", "测试", List.of("COMPANY_ADMIN"),
                List.of(), false, 1);
        var draft = new AiView.Draft("plan_list",
                Map.of("period","daily","day",today.toString(),"page","3","completed","false"),
                null, tools.today());
        when(crm.planItems(any(),eq(user),eq(2026),eq(12),eq(3),eq(20),eq(8L),eq(today),eq(false)))
                .thenReturn(Map.of("items",List.of(),"total",203))
                .thenReturn(Map.of("items",List.of(),"total",200));
        var partial = tools.continueCard(user,draft,"最后一页有几条？");
        assertTrue(partial.blocks().getFirst().get("text").toString().contains("第 11 页）有 3 条"));
        var full = tools.continueCard(user,draft,"最后一页有几条？");
        assertTrue(full.blocks().getFirst().get("text").toString().contains("第 10 页）有 20 条"));
        assertTrue(full.actions().isEmpty());
    }
}
