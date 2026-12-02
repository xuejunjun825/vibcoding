package com.example.req.deploy;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import com.example.req.approval.ApprovalEngine;
import com.example.req.approval.ApprovalInstanceRepository;
import com.example.req.approval.ApprovalLevelProjector;
import com.example.req.approval.ApproverDirectory;
import com.example.req.approval.WorkflowRegistry;
import com.example.req.requirement.RequirementRepository;
import com.example.req.release.FlowBindingService;
import com.example.req.release.FlowChainService;
import com.example.req.release.FlowSnapshotService;
import com.example.req.release.ReleaseEntity;
import com.example.req.release.ReleaseRepository;
import com.example.req.release.ReleaseService;
import com.example.req.review.ReleaseReviewService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * r52 发布单据化：R1–R4 的机器码与边界、审批链选择、PUT user-test-result 状态机。
 *
 * <p>纯判定（{@link ReleaseOrderRules}）直接调静态方法，不搭 Spring；服务层只测"顺序与落库"——
 * 规则命中必须发生在准入评估之前（否则拒绝会污染准入快照），这是契约 §5 的硬顺序。</p>
 */
class ReleaseOrderRulesTest {

    private static final long TENANT = 1L;
    private static final long USER = 7L;
    private static final long ORDER_ID = 5L;
    private static final long RELEASE_ID = 10L;

    private DeployOrderRepository repository;
    private ReleaseService releaseService;
    private ReleaseRepository releaseRepository;
    private AdmissionEvaluator admissionEvaluator;
    private FlowSnapshotService flowSnapshotService;
    private ApprovalLevelProjector projector;
    private AuditService auditService;
    private ReleaseReviewService releaseReviewService;
    private ReleaseEntity release;
    private DeployOrderService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(DeployOrderRepository.class);
        releaseService = mock(ReleaseService.class);
        releaseRepository = mock(ReleaseRepository.class);
        admissionEvaluator = mock(AdmissionEvaluator.class);
        flowSnapshotService = mock(FlowSnapshotService.class);
        auditService = mock(AuditService.class);
        releaseReviewService = mock(ReleaseReviewService.class);
        projector = mock(ApprovalLevelProjector.class);
        when(projector.mount(anyLong(), anyString(), anyLong()))
                .thenReturn(new ApprovalLevelProjector.Mount(null, List.of()));

        ObjectProvider<ApprovalEngine> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mock(ApprovalEngine.class));

        service = new DeployOrderService(repository, mock(DeployOrderRequirementRepository.class),
                mock(RequirementRepository.class), releaseRepository, releaseService,
                releaseReviewService, admissionEvaluator, mock(DeployPlanGuard.class),
                mock(com.example.platform.common.code.CodeGenerator.class), auditService,
                mock(com.example.platform.common.notify.NotificationWriter.class),
                mock(ApproverDirectory.class), mock(ApprovalInstanceRepository.class),
                new ObjectMapper(), provider, mock(FlowChainService.class), flowSnapshotService,
                mock(FlowBindingService.class), mock(WorkflowRegistry.class), projector);

        release = mock(ReleaseEntity.class);
        when(release.getId()).thenReturn(RELEASE_ID);
        when(release.getName()).thenReturn("2026-12 版本");
        when(release.getDomainId()).thenReturn(3L);
        when(release.getTenantId()).thenReturn(TENANT);
        when(release.getStatus()).thenReturn(ReleaseService.STATUS_LOCKED);
        when(release.getPlannedReleaseDate()).thenReturn(LocalDate.now().plusDays(10));
        when(release.getEndDate()).thenReturn(LocalDate.now().plusDays(20));
        when(release.getInterconnect()).thenReturn(false);
        when(releaseService.requireVisible(RELEASE_ID)).thenReturn(release);
        when(releaseRepository.findByIdAndTenantId(RELEASE_ID, TENANT)).thenReturn(Optional.of(release));
        when(admissionEvaluator.facts(any())).thenReturn(List.of());
        when(admissionEvaluator.snapshot(any())).thenReturn(null);
        when(admissionEvaluator.allPassed(any())).thenReturn(true);
        when(admissionEvaluator.requirementIds(any())).thenReturn(List.of());
        when(flowSnapshotService.history(anyLong())).thenReturn(List.of());
        when(releaseReviewService.latest(anyLong())).thenReturn(null);

        TenantContext.set(DataScope.of(TENANT, ScopeTier.DOMAIN, Set.of(3L), null, USER, Set.of()));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- R1 类型/环境

    @Test
    @DisplayName("R1：用户测试单可以进 TEST / UAT")
    void userTestAllowsTestAndUat() {
        ReleaseOrderRules.requireValidTargetEnv("USER_TEST", "TEST");
        ReleaseOrderRules.requireValidTargetEnv("USER_TEST", "uat");
    }

    @Test
    @DisplayName("R1：用户测试单进 PROD → 400 INVALID_TARGET_ENV（detail 带 allowed）")
    void userTestRejectsProd() {
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireValidTargetEnv("USER_TEST", "PROD"));
        assertEquals(400, ex.status());
        assertEquals(DeployErrors.INVALID_TARGET_ENV, ex.code());
        assertEquals("USER_TEST", ex.detail().get("orderType"));
        assertEquals("PROD", ex.detail().get("env"));
        assertEquals(List.of("TEST", "UAT"), ex.detail().get("allowed"));
    }

    @Test
    @DisplayName("R1：生产发版单只认 PROD；进 TEST → 400")
    void prodReleaseOnlyAllowsProd() {
        ReleaseOrderRules.requireValidTargetEnv("PROD_RELEASE", "PROD");
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireValidTargetEnv("PROD_RELEASE", "TEST"));
        assertEquals(DeployErrors.INVALID_TARGET_ENV, ex.code());
        assertEquals(List.of("PROD"), ex.detail().get("allowed"));
    }

    @Test
    @DisplayName("R1：老单（orderType=null）跳过环境校验")
    void legacySkipsEnvRule() {
        ReleaseOrderRules.requireValidTargetEnv(null, "TEST");
        assertTrue(ReleaseOrderRules.isLegacy(null));
    }

    @Test
    @DisplayName("类型归一：空白是老单，未知值 400 INVALID_ORDER_TYPE")
    void normalizeOrderType() {
        assertNull(ReleaseOrderRules.normalizeOrderType("  "));
        assertEquals("USER_TEST", ReleaseOrderRules.normalizeOrderType("user_test"));
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.normalizeOrderType("HOTFIX"));
        assertEquals(DeployErrors.INVALID_ORDER_TYPE, ex.code());
    }

    // ---------------------------------------------------------------- R3 时间窗

    @Test
    @DisplayName("R3：用户测试单最晚提交日 = 计划日 − 3 天")
    void userTestDeadlineIsThreeDaysBefore() {
        LocalDate planned = LocalDate.of(2026, 12, 20);
        assertEquals(LocalDate.of(2026, 12, 17), ReleaseOrderRules.mustSubmitBefore("USER_TEST", planned));
        assertEquals(LocalDate.of(2026, 12, 19), ReleaseOrderRules.mustSubmitBefore("PROD_RELEASE", planned));
    }

    @Test
    @DisplayName("R3 边界：用户测试单提前 3 天当天仍可通过")
    void userTestExactlyThreeDaysBeforePasses() {
        LocalDate planned = LocalDate.of(2026, 12, 20);
        ReleaseOrderRules.requireSubmitWindow("USER_TEST", planned, LocalDate.of(2026, 12, 17));
        assertFalse(ReleaseOrderRules.isLate("USER_TEST", planned, LocalDate.of(2026, 12, 17)));
    }

    @Test
    @DisplayName("R3 边界：用户测试单提前 2 天 → 409 SUBMIT_WINDOW_EXCEEDED（detail 四个键）")
    void userTestTwoDaysBeforeIsLate() {
        LocalDate planned = LocalDate.of(2026, 12, 20);
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireSubmitWindow("USER_TEST", planned, LocalDate.of(2026, 12, 18)));
        assertEquals(409, ex.status());
        assertEquals(DeployErrors.SUBMIT_WINDOW_EXCEEDED, ex.code());
        assertEquals("USER_TEST", ex.detail().get("orderType"));
        assertEquals("2026-12-20", ex.detail().get("plannedDate"));
        assertEquals("2026-12-17", ex.detail().get("mustSubmitBefore"));
        assertEquals("2026-12-18", ex.detail().get("now"));
    }

    @Test
    @DisplayName("R3 边界：生产发版单提前 1 天当天可通过，当天提交 409")
    void prodReleaseDayBeforeVsSameDay() {
        LocalDate planned = LocalDate.of(2026, 12, 20);
        ReleaseOrderRules.requireSubmitWindow("PROD_RELEASE", planned, LocalDate.of(2026, 12, 19));
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireSubmitWindow("PROD_RELEASE", planned, LocalDate.of(2026, 12, 20)));
        assertEquals(DeployErrors.SUBMIT_WINDOW_EXCEEDED, ex.code());
    }

    @Test
    @DisplayName("R3：planned_release_date 为空才回退 end_date")
    void plannedDateFallsBackToEndDate() {
        ReleaseEntity fallback = mock(ReleaseEntity.class);
        when(fallback.getPlannedReleaseDate()).thenReturn(null);
        when(fallback.getEndDate()).thenReturn(LocalDate.of(2026, 12, 30));
        assertEquals(LocalDate.of(2026, 12, 30), ReleaseOrderRules.plannedDate(fallback));

        ReleaseEntity explicit = mock(ReleaseEntity.class);
        when(explicit.getPlannedReleaseDate()).thenReturn(LocalDate.of(2026, 12, 20));
        when(explicit.getEndDate()).thenReturn(LocalDate.of(2026, 12, 30));
        assertEquals(LocalDate.of(2026, 12, 20), ReleaseOrderRules.plannedDate(explicit));
    }

    // ---------------------------------------------------------------- R4 联调报告

    @Test
    @DisplayName("R4：版本不要求联调时不拦（哪怕单据没有附件）")
    void interopNotRequiredWhenReleaseSaysNo() {
        ReleaseOrderRules.requireInteropReport("PROD_RELEASE", false, null, false);
    }

    @Test
    @DisplayName("R4：要求联调 + 生产单无附件 → 409 INTEROP_REPORT_REQUIRED")
    void interopRequiredWithoutAttachment() {
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireInteropReport("PROD_RELEASE", true, null, false));
        assertEquals(409, ex.status());
        assertEquals(DeployErrors.INTEROP_REPORT_REQUIRED, ex.code());
    }

    @Test
    @DisplayName("R4：附件 id 有值但不在本单附件里 → 仍然 409")
    void interopRequiredWhenAttachmentNotOnOrder() {
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireInteropReport("PROD_RELEASE", true, 88L, false));
        assertEquals(88L, ex.detail().get("attachmentId"));
    }

    @Test
    @DisplayName("R4：要求联调 + 附件存在 → 通过；用户测试单不受联调约束")
    void interopPassesWithAttachment() {
        ReleaseOrderRules.requireInteropReport("PROD_RELEASE", true, 88L, true);
        ReleaseOrderRules.requireInteropReport("USER_TEST", true, null, false);
    }

    // ---------------------------------------------------------------- R2 两段式

    @Test
    @DisplayName("R2：没有用户测试单 → 409 USER_TEST_REQUIRED（detail 只有一个 hint 键）")
    void userTestRequiredWhenNone() {
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.selectUserTest(order("PROD_RELEASE", "DRAFT", null), List.of()));
        assertEquals(409, ex.status());
        assertEquals(DeployErrors.USER_TEST_REQUIRED, ex.code());
        assertTrue(ex.detail().get("hint").toString().contains("用户测试单"));
    }

    @Test
    @DisplayName("R2：用户测试单执行失败 → 409 且 detail 带它的 status/executionResult")
    void userTestRequiredWhenFailed() {
        DeployOrderEntity failed = order("USER_TEST", "EXECUTED", null);
        failed.setId(41L);
        failed.setExecutionResult("FAIL");
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.selectUserTest(order("PROD_RELEASE", "DRAFT", null), List.of(failed)));
        assertEquals(DeployErrors.USER_TEST_REQUIRED, ex.code());
        assertEquals(41L, ex.detail().get("userTestOrderId"));
        assertEquals("EXECUTED", ex.detail().get("status"));
        assertEquals("FAIL", ex.detail().get("executionResult"));
    }

    @Test
    @DisplayName("R2：EXECUTED + PASS 的用户测试单被选中")
    void userTestSelectedWhenPassed() {
        DeployOrderEntity passed = order("USER_TEST", "EXECUTED", null);
        passed.setId(41L);
        passed.setExecutionResult("PASS");
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        assertEquals(41L, ReleaseOrderRules.selectUserTest(prod, List.of(passed)).getId());
    }

    @Test
    @DisplayName("R2：已固化的链接事后变 FAIL → 409（不许换一张继续提交）")
    void fixedLinkMustStillPass() {
        DeployOrderEntity passed = order("USER_TEST", "EXECUTED", null);
        passed.setId(41L);
        passed.setExecutionResult("FAIL");
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", 41L);
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.selectUserTest(prod, List.of(passed)));
        assertEquals(DeployErrors.USER_TEST_REQUIRED, ex.code());
    }

    @Test
    @DisplayName("R2：一张用户测试单只能支撑一张生产单 → 409 USER_TEST_ALREADY_USED")
    void userTestCannotBeReused() {
        DeployOrderEntity userTest = order("USER_TEST", "EXECUTED", null);
        userTest.setId(41L);
        DeployOrderEntity other = order("PROD_RELEASE", "PENDING_APPROVAL", 41L);
        other.setId(77L);
        other.setCode("DEP-0077");
        DeployOrderEntity current = order("PROD_RELEASE", "DRAFT", null);
        current.setId(ORDER_ID);
        ApiException ex = assertThrows(ApiException.class,
                () -> ReleaseOrderRules.requireNotReused(current, userTest, List.of(other, current)));
        assertEquals(DeployErrors.USER_TEST_ALREADY_USED, ex.code());
        assertEquals(41L, ex.detail().get("userTestOrderId"));
        assertEquals(77L, ex.detail().get("usedByOrderId"));
        assertEquals("DEP-0077", ex.detail().get("usedByOrderCode"));
    }

    @Test
    @DisplayName("R5：按类型取自定义字段 bizType，必填为空 → 400 FIELD_REQUIRED（准入前）")
    void submitChecksCustomFieldsBeforeAdmission() {
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));
        com.example.req.customfield.CustomFieldService customFields =
                mock(com.example.req.customfield.CustomFieldService.class);
        org.mockito.Mockito.doThrow(
                com.example.req.customfield.CustomFieldErrors.fieldRequired("rollback_contact", "回滚联系人"))
                .when(customFields).requireRequiredFields(anyString(), anyLong());
        service.setCustomFieldService(customFields);

        ApiException ex = assertThrows(ApiException.class, () -> service.submit(ORDER_ID, null));
        assertEquals(400, ex.status());
        assertEquals("FIELD_REQUIRED", ex.code());
        assertEquals("rollback_contact", ex.detail().get("fieldCode"));
        verify(customFields).requireRequiredFields("DEPLOY_PROD_RELEASE", ORDER_ID);
        verify(admissionEvaluator, org.mockito.Mockito.never()).evaluateAndStore(any());
    }

    // ---------------------------------------------------------------- R6 审批链

    @Test
    @DisplayName("R6：种子默认链含 REQ_USER_TEST(v5, 单级 QA) 与 REQ_PROD_RELEASE(v6, PMO→PLATFORM_ADMIN)")
    void seedDefaultsContainReleaseOrderChains() {
        com.example.req.seed.FlowChainSeedService.ChainDefinition userTest = com.example.req.seed.FlowChainSeedService.DEFAULTS.stream()
                .filter(c -> "REQ_USER_TEST".equals(c.bizType())).findFirst().orElseThrow();
        assertEquals(5, userTest.version());
        assertEquals(1, userTest.nodes().size());
        assertEquals("QA", userTest.nodes().get(0).approvers().get(0).value());

        com.example.req.seed.FlowChainSeedService.ChainDefinition prodRelease = com.example.req.seed.FlowChainSeedService.DEFAULTS.stream()
                .filter(c -> "REQ_PROD_RELEASE".equals(c.bizType())).findFirst().orElseThrow();
        assertEquals(6, prodRelease.version());
        assertEquals(2, prodRelease.nodes().size());
        assertEquals("PMO", prodRelease.nodes().get(0).approvers().get(0).value());
        assertEquals("PLATFORM_ADMIN", prodRelease.nodes().get(1).approvers().get(0).value());

        assertTrue(com.example.req.seed.FlowChainSeedService.supportsBizType("REQ_USER_TEST"));
        assertTrue(com.example.req.seed.FlowChainSeedService.supportsBizType("REQ_PROD_RELEASE"));
        assertEquals(4, com.example.req.seed.FlowChainSeedService.SLOT_BIZ_TYPES.size());
    }

    @Test
    @DisplayName("R6：按类型选链；老单仍是 REQ_DEPLOY")
    void approvalBizTypeByOrderType() {
        assertEquals("REQ_USER_TEST", ReleaseOrderRules.approvalBizType("USER_TEST"));
        assertEquals("REQ_PROD_RELEASE", ReleaseOrderRules.approvalBizType("PROD_RELEASE"));
        assertEquals("REQ_DEPLOY", ReleaseOrderRules.approvalBizType(null));
    }

    // ---------------------------------------------------------------- 服务层顺序

    @Test
    @DisplayName("提交：R2 在准入之前命中 → 不触发准入评估（快照不被污染）")
    void submitChecksTwoStageBeforeAdmission() {
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));
        when(repository.findByTenantIdAndReleaseIdAndOrderTypeOrderByIdDesc(TENANT, RELEASE_ID, "USER_TEST"))
                .thenReturn(List.of());

        ApiException ex = assertThrows(ApiException.class, () -> service.submit(ORDER_ID, null));
        assertEquals(DeployErrors.USER_TEST_REQUIRED, ex.code());
        verify(admissionEvaluator, org.mockito.Mockito.never()).evaluateAndStore(any());
    }

    @Test
    @DisplayName("提交：生产单超过时间窗 → 409（在准入前）")
    void submitChecksWindowBeforeAdmission() {
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));
        when(repository.findByTenantIdAndReleaseIdAndOrderTypeOrderByIdDesc(TENANT, RELEASE_ID, "USER_TEST"))
                .thenReturn(List.of(passedUserTest(41L)));
        when(repository.findByTenantIdAndUserTestOrderIdAndOrderType(TENANT, 41L, "PROD_RELEASE"))
                .thenReturn(List.of());
        when(release.getPlannedReleaseDate()).thenReturn(LocalDate.now());

        ApiException ex = assertThrows(ApiException.class, () -> service.submit(ORDER_ID, null));
        assertEquals(DeployErrors.SUBMIT_WINDOW_EXCEEDED, ex.code());
        verify(admissionEvaluator, org.mockito.Mockito.never()).evaluateAndStore(any());
    }

    @Test
    @DisplayName("提交：版本要求联调但没附件 → 409 INTEROP_REPORT_REQUIRED")
    void submitChecksInteropReport() {
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));
        when(repository.findByTenantIdAndReleaseIdAndOrderTypeOrderByIdDesc(TENANT, RELEASE_ID, "USER_TEST"))
                .thenReturn(List.of(passedUserTest(41L)));
        when(repository.findByTenantIdAndUserTestOrderIdAndOrderType(TENANT, 41L, "PROD_RELEASE"))
                .thenReturn(List.of());
        when(release.getInterconnect()).thenReturn(true);

        ApiException ex = assertThrows(ApiException.class, () -> service.submit(ORDER_ID, null));
        assertEquals(DeployErrors.INTEROP_REPORT_REQUIRED, ex.code());
        verify(admissionEvaluator, org.mockito.Mockito.never()).evaluateAndStore(any());
    }

    @Test
    @DisplayName("提交：两段式命中后把 user_test_order_id 固化到生产单")
    void submitPinsUserTestOrderId() {
        DeployOrderEntity prod = order("PROD_RELEASE", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));
        DeployOrderEntity passed = passedUserTest(41L);
        when(repository.findByTenantIdAndReleaseIdAndOrderTypeOrderByIdDesc(TENANT, RELEASE_ID, "USER_TEST"))
                .thenReturn(List.of(passed));
        when(repository.findByTenantIdAndUserTestOrderIdAndOrderType(TENANT, 41L, "PROD_RELEASE"))
                .thenReturn(List.of());
        // 规则全过之后立刻叫停：本用例只关心"固化发生在准入之前"
        when(admissionEvaluator.evaluateAndStore(any())).thenThrow(new IllegalStateException("stop"));

        assertThrows(RuntimeException.class, () -> service.submit(ORDER_ID, null));
        assertEquals(41L, prod.getUserTestOrderId());
    }

    @Test
    @DisplayName("提交：自定义字段 bizType 按单据类型切换（DEPLOY_USER_TEST / DEPLOY_PROD_RELEASE / RELEASE）")
    void customFieldBizTypeFollowsOrderType() {
        assertEquals("DEPLOY_USER_TEST", DeployOrderService.customFieldBizType("USER_TEST"));
        assertEquals("DEPLOY_PROD_RELEASE", DeployOrderService.customFieldBizType("PROD_RELEASE"));
        assertEquals("RELEASE", DeployOrderService.customFieldBizType(null));
    }

    // ---------------------------------------------------------------- R7 user-test-result

    @Test
    @DisplayName("R7：PASS → execution_result=PASS、status=EXECUTED、ended_at 有值、写审计")
    void userTestPass() {
        DeployOrderEntity userTest = order("USER_TEST", "APPROVED", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        DeployViews.OrderDetail detail = service.recordUserTestResult(ORDER_ID,
                new DeployOrderService.UserTestResultCmd("pass", "联调通过"));

        assertEquals("PASS", userTest.getExecutionResult());
        assertEquals("EXECUTED", userTest.getStatus());
        assertEquals("EXECUTED", detail.status());
        assertTrue(userTest.getEndedAt() != null);
        verify(auditService).record(eq("USER_TEST_RESULT"), eq("deploy_order"), eq(ORDER_ID), any());
    }

    @Test
    @DisplayName("R7：FAIL 只记结果，状态留在 APPROVED 以便补材料后重登")
    void userTestFailKeepsStatus() {
        DeployOrderEntity userTest = order("USER_TEST", "APPROVED", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        service.recordUserTestResult(ORDER_ID, new DeployOrderService.UserTestResultCmd("FAIL", "范围不足"));

        assertEquals("FAIL", userTest.getExecutionResult());
        assertEquals("APPROVED", userTest.getStatus());
        assertNull(userTest.getEndedAt());
    }

    @Test
    @DisplayName("R7：生产发版单不能登记用户测试结果 → 409 NOT_USER_TEST_ORDER")
    void userTestResultRejectsProdOrder() {
        DeployOrderEntity prod = order("PROD_RELEASE", "APPROVED", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(prod));

        ApiException ex = assertThrows(ApiException.class,
                () -> service.recordUserTestResult(ORDER_ID,
                        new DeployOrderService.UserTestResultCmd("PASS", null)));
        assertEquals(DeployErrors.NOT_USER_TEST_ORDER, ex.code());
    }

    @Test
    @DisplayName("R7：结果只能是 PASS / FAIL → 400 INVALID_USER_TEST_RESULT")
    void userTestResultRejectsUnknownValue() {
        DeployOrderEntity userTest = order("USER_TEST", "APPROVED", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        ApiException ex = assertThrows(ApiException.class,
                () -> service.recordUserTestResult(ORDER_ID,
                        new DeployOrderService.UserTestResultCmd("OK", null)));
        assertEquals(400, ex.status());
        assertEquals(DeployErrors.INVALID_USER_TEST_RESULT, ex.code());
    }

    @Test
    @DisplayName("R7 状态机：DRAFT 的用户测试单不能登记结果 → 409 ILLEGAL_TRANSITION")
    void userTestResultRequiresApproved() {
        DeployOrderEntity userTest = order("USER_TEST", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        ApiException ex = assertThrows(ApiException.class,
                () -> service.recordUserTestResult(ORDER_ID,
                        new DeployOrderService.UserTestResultCmd("PASS", null)));
        assertEquals(409, ex.status());
    }

    // ---------------------------------------------------------------- 不可变

    @Test
    @DisplayName("PUT /deploy-orders/{id}：改类型 → 409 IMMUTABLE_ORDER_TYPE")
    void updateRejectsOrderTypeChange() {
        DeployOrderEntity userTest = order("USER_TEST", "DRAFT", null);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        ApiException ex = assertThrows(ApiException.class, () -> service.update(ORDER_ID,
                new DeployOrderService.UpdateCmd("PROD_RELEASE", null, null, null)));
        assertEquals(DeployErrors.IMMUTABLE_ORDER_TYPE, ex.code());
        assertEquals("USER_TEST", ex.detail().get("orderType"));
        assertEquals("PROD_RELEASE", ex.detail().get("requested"));
    }

    @Test
    @DisplayName("PUT /deploy-orders/{id}：换用户测试单 → 409 IMMUTABLE_USER_TEST_LINK")
    void updateRejectsUserTestLinkChange() {
        DeployOrderEntity userTest = order("PROD_RELEASE", "DRAFT", 41L);
        when(repository.findByIdAndTenantId(ORDER_ID, TENANT)).thenReturn(Optional.of(userTest));

        ApiException ex = assertThrows(ApiException.class, () -> service.update(ORDER_ID,
                new DeployOrderService.UpdateCmd(null, null, 42L, null)));
        assertEquals(DeployErrors.IMMUTABLE_USER_TEST_LINK, ex.code());
    }

    // ---------------------------------------------------------------- helpers

    private static DeployOrderEntity order(String orderType, String status, Long userTestOrderId) {
        DeployOrderEntity order = new DeployOrderEntity();
        order.setId(ORDER_ID);
        order.setTenantId(TENANT);
        order.setCode("DEP-0005");
        order.setReleaseId(RELEASE_ID);
        order.setEnv("PROD_RELEASE".equals(orderType) ? "PROD" : "TEST");
        order.setOrderType(orderType);
        order.setStatus(status);
        order.setUserTestOrderId(userTestOrderId);
        order.setForcedRelease(false);
        return order;
    }

    private static DeployOrderEntity passedUserTest(long id) {
        DeployOrderEntity userTest = order("USER_TEST", "EXECUTED", null);
        userTest.setId(id);
        userTest.setCode("DEP-00" + id);
        userTest.setExecutionResult("PASS");
        return userTest;
    }
}
