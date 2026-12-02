package com.example.req.deploy;

import com.example.platform.contract.ApprovalCallback;
import org.springframework.stereotype.Component;

/**
 * 需求发布审批（{@code REQ_DEPLOY}）的回调。
 *
 * <p>通过 → 单据转 APPROVED（此后才能登记执行结果）；驳回/撤回 → REJECTED，可改窗口与制品后重新提交。
 * 两种情况都不动需求本身的状态：需求是发布单的输入，不是它的下半场。</p>
 */
@Component
public class DeployApprovalCallback implements ApprovalCallback {

    public static final String BIZ_TYPE = DeployOrderService.APPROVAL_BIZ_TYPE;

    private final DeployOrderService deployOrderService;

    public DeployApprovalCallback(DeployOrderService deployOrderService) {
        this.deployOrderService = deployOrderService;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    /**
     * r52：同一份状态机服务三条审批链（REQ_DEPLOY 老单 + REQ_USER_TEST + REQ_PROD_RELEASE）。
     * 引擎按 bizType 找回调，所以匹配要覆盖三种；{@code bizType()} 仍返回老值，
     * 让"我注册在哪个定义上"这类既有读取不受影响。
     */
    @Override
    public boolean handles(String bizType) {
        return DeployOrderService.APPROVAL_BIZ_TYPE.equals(bizType)
                || DeployOrderService.APPROVAL_BIZ_TYPE_USER_TEST.equals(bizType)
                || DeployOrderService.APPROVAL_BIZ_TYPE_PROD_RELEASE.equals(bizType);
    }

    @Override
    public void onApproved(long bizId, long instanceId) {
        deployOrderService.onApprovalApproved(bizId);
    }

    @Override
    public void onRejected(long bizId, long instanceId, String reason) {
        deployOrderService.onApprovalRejected(bizId, reason);
    }

    @Override
    public void onWithdrawn(long bizId, long instanceId) {
        deployOrderService.onApprovalRejected(bizId, "发起人撤回");
    }
}
