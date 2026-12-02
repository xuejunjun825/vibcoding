package com.example.req.requirement;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 需求池保存视图的 HTTP 入口（DESIGN-POOL-QUERY §4 的 6 个端点）。
 *
 * <p><b>为什么单独一个 controller</b>：与 {@code RequirementPoolOpsController}（r47）同一理由——
 * {@code RequirementController} 的构造器已经 8 个依赖，再塞一个视图服务会让「加一条路由」
 * 变成「改一个所有人都在测的类」。路径仍然是 {@code /requirements/views}，对外看起来是一个整体。</p>
 *
 * <p><b>路径不会与 {@code GET /requirements/{id}} 打架</b>：Spring MVC 的匹配把字面量段排在
 * 占位符之前，{@code /requirements/views} 永远先命中这里；{@code /requirements/views/3} 也不会被
 * {@code /requirements/{id}} 抢走（段数不同）。</p>
 */
@RestController
@RequestMapping("/requirements/views")
public class PoolViewController {

    private final PoolViewService service;

    public PoolViewController(PoolViewService service) {
        this.service = service;
    }

    /** 我的 / 本租户共享 / 两者（默认 ALL，§4 端点 1）。 */
    @GetMapping
    public PoolViewViews.ListResponse list(
            @RequestParam(name = "scope", required = false) String scope) {
        return service.list(scope);
    }

    /** 详情：他人 PRIVATE 与跨租户都是 404（§4 端点 4 / §5 R2）。 */
    @GetMapping("/{id}")
    public PoolViewViews.View detail(@PathVariable long id) {
        return service.detail(id);
    }

    @PostMapping
    public ResponseEntity<PoolViewViews.View> create(
            @RequestBody(required = false) PoolViewViews.CreateRequest request) {
        PoolViewViews.View created = service.create(request);
        return ResponseEntity.status(201).body(created);
    }

    @PutMapping("/{id}")
    public PoolViewViews.View update(@PathVariable long id,
                                     @RequestBody(required = false) PoolViewViews.UpdateRequest request) {
        return service.update(id, request);
    }

    /**
     * 设为默认（§8 S7 的「第四类审计」走这条）。
     *
     * <p>契约 §4 端点 3 允许 {@code PUT /{id}} 带 {@code isDefault}；这里再给一条只带排序的
     * 专用路由，是因为前端「设为默认」是一个按钮、不需要把整个定义回传——回传定义会让
     * 「打开视图 → 点设为默认」隐式覆盖掉别处的编辑。</p>
     */
    @PutMapping("/{id}/default")
    public PoolViewViews.View setDefault(@PathVariable long id,
                                         @RequestBody(required = false) SortRequest request) {
        return service.update(id, new PoolViewViews.UpdateRequest(null, null, null,
                request == null ? Boolean.TRUE : request.isDefault()));
    }

    /** 删除：204；非属主（非管理员）403 {@code NOT_VIEW_OWNER}。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }

    /** {@code PUT /{id}/default} 的请求体：{@code {"isDefault":true|false}}，缺省为 true。 */
    public record SortRequest(Boolean isDefault) {
    }
}
