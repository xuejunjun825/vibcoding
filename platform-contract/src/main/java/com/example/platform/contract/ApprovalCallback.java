package com.example.platform.contract;

/**
 * Callback a document type implements to be driven by the approval engine.
 *
 * <p>The engine knows definitions and callbacks only — it never imports requirement, release
 * or deployment classes. Documents register themselves, so adding a fourth document type is
 * zero change in {@code ApprovalEngine}, and the two backend development streams (approval
 * engine / requirement + release) can proceed in parallel without a dependency cycle.</p>
 */
public interface ApprovalCallback {

    /** Document type key used by {@code wf_instance.biz_type} (e.g. {@code REQ_SUBMIT}). */
    String bizType();

    void onApproved(long bizId, long instanceId);

    void onRejected(long bizId, long instanceId, String reason);

    void onWithdrawn(long bizId, long instanceId);

    /**
     * 该回调是否处理某个 {@code wf_instance.biz_type}（r52 新增，默认按 {@link #bizType()} 单值匹配）。
     *
     * <p>为什么需要它：r52 把发布单拆成 USER_TEST / PROD_RELEASE 两类，各自有独立的审批链
     * （{@code REQ_USER_TEST} / {@code REQ_PROD_RELEASE}），但状态机与回调实现是同一份。
     * 引擎按 bizType 找回调，单值 {@code bizType()} 无法表达"我认三种"，于是把匹配下放给实现。</p>
     */
    default boolean handles(String bizType) {
        return bizType() != null && bizType().equals(bizType);
    }

    /**
     * Task aware variant of {@link #onApproved(long, long)}.
     *
     * <p>{@code taskId} names the approval task the decision was taken on, so a document can put
     * {@code approvalTaskId} into its audit detail (r39 §3.3). {@code 0} means the decision has no
     * single owning task (a withdraw, or a flow closed outside a task). The default forwards to the
     * task-less method: existing documents keep working unchanged, and a document that needs the
     * task id overrides this overload and reuses the same handler.</p>
     */
    default void onApproved(long bizId, long instanceId, long taskId) {
        onApproved(bizId, instanceId);
    }

    /** Task aware variant of {@link #onRejected(long, long, String)}; see {@link #onApproved}. */
    default void onRejected(long bizId, long instanceId, long taskId, String reason) {
        onRejected(bizId, instanceId, reason);
    }

    /** Task aware variant of {@link #onWithdrawn(long, long)}; see {@link #onApproved}. */
    default void onWithdrawn(long bizId, long instanceId, long taskId) {
        onWithdrawn(bizId, instanceId);
    }
}
