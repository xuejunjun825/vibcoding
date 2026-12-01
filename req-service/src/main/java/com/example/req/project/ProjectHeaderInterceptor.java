package com.example.req.project;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.example.platform.common.tenant.TenantContext;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 解析 {@code X-Project-Id} 并把项目可见集放进本请求（r49 契约 §4）。
 *
 * <p>为什么是 MVC 拦截器而不是 Servlet 过滤器：拒绝要落成平台统一的错误信封
 * {@code {status, code, message, detail}}，而过滤器抛出的异常不经过 {@code @RestControllerAdvice}
 * （{@code AuthFilter} 因此在过滤器里自己写 JSON）。项目头只有「格式非法 400」「不是成员 403」
 * 两种拒绝，交给异常处理链更省事，也能和 RBAC 的 403 共用同一个信封。</p>
 *
 * <p>顺序在 {@code PermissionInterceptor} 之前：权限判定本身不看项目，但 403 的 detail 里带
 * 项目上下文更便于排障，而且「未登录」的请求在这里直接跳过（{@code TenantContext} 未设置）。</p>
 */
@Component
public class ProjectHeaderInterceptor implements HandlerInterceptor {

    private final ProjectScope scope;

    public ProjectHeaderInterceptor(ProjectScope scope) {
        this.scope = scope;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) {
        if (!TenantContext.isSet()) {
            // /auth/login、/health、/internal/** 这些公开路径没有租户上下文，也就没有项目语义。
            return true;
        }
        scope.begin(request.getHeader(ProjectScope.HEADER));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        scope.end();
    }

    /** 在 {@code PermissionWebConfig} 之前执行（数值越小越靠前）。 */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;
}
