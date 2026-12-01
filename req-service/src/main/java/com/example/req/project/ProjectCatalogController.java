package com.example.req.project;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目主数据接口（r49 契约 §4）：项目组 / 产品 / 模块 / 项目×产品 / 我参与的项目。
 *
 * <p>路径与 {@link ProjectController} 分开注册（没有类级 {@code @RequestMapping}）：{@code /projects}
 * 的既有四个端点在 r41 已上线，本类只<b>追加</b> {@code /projects/{id}/products} 与
 * {@code /projects/mine}，既有路径的语义一个字不改。</p>
 *
 * <p>权限不在方法上逐个标注，统一由 {@code PermissionRouteTable} 决定（与既有项目端点一致）：
 * 读路径要「能看到项目主数据」，写路径要动作 {@code project.action.manage}。这样
 * 「谁能改主数据」只有一份声明，不会出现注解与路由表各说一套。</p>
 */
@RestController
public class ProjectCatalogController {

    private final ProjectCatalogService catalog;
    private final ProjectScope scope;

    public ProjectCatalogController(ProjectCatalogService catalog, ProjectScope scope) {
        this.catalog = catalog;
        this.scope = scope;
    }

    // ------------------------------------------------------------------ 项目组

    @GetMapping("/project-groups")
    public ProjectViews.Page<ProjectViews.GroupView> groups(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return catalog.listGroups(status, page, size);
    }

    @PostMapping("/project-groups")
    @ResponseStatus(HttpStatus.CREATED)
    public ProjectViews.GroupView createGroup(@RequestBody ProjectViews.CreateGroup request) {
        return catalog.createGroup(request);
    }

    @PutMapping("/project-groups/{id}")
    public ProjectViews.GroupView updateGroup(@PathVariable long id,
                                              @RequestBody ProjectViews.UpdateGroup request) {
        return catalog.updateGroup(id, request);
    }

    // ------------------------------------------------------------------ 产品

    @GetMapping("/products")
    public List<ProjectViews.ProductView> products(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String status) {
        return catalog.listProducts(projectId, status);
    }

    @PostMapping("/products")
    @ResponseStatus(HttpStatus.CREATED)
    public ProjectViews.ProductView createProduct(@RequestBody ProjectViews.CreateProduct request) {
        return catalog.createProduct(request);
    }

    @PutMapping("/products/{id}")
    public ProjectViews.ProductView updateProduct(@PathVariable long id,
                                                  @RequestBody ProjectViews.UpdateProduct request) {
        return catalog.updateProduct(id, request);
    }

    @GetMapping("/products/{id}/modules")
    public List<ProjectViews.ModuleView> modules(@PathVariable long id) {
        return catalog.listModules(id);
    }

    // ------------------------------------------------------------------ 模块

    @PostMapping("/modules")
    @ResponseStatus(HttpStatus.CREATED)
    public ProjectViews.ModuleView createModule(@RequestBody ProjectViews.CreateModule request) {
        return catalog.createModule(request);
    }

    @PutMapping("/modules/{id}")
    public ProjectViews.ModuleView updateModule(@PathVariable long id,
                                                @RequestBody ProjectViews.UpdateModule request) {
        return catalog.updateModule(id, request);
    }

    // ------------------------------------------------------------------ 项目 × 产品

    /**
     * 项目启用的产品集：GET 回 id 数组，PUT 全量替换（幂等）。
     *
     * <p>返回替换后的 id 数组而不是 204：调用方（主数据页/验收脚本）下一步就要渲染多选，
     * 少一次往返；也顺带证明「写进去的就是读出来的」。</p>
     */
    @GetMapping("/projects/{id}/products")
    public List<Long> projectProducts(@PathVariable long id) {
        return catalog.projectProducts(id);
    }

    @PutMapping("/projects/{id}/products")
    public List<Long> replaceProjectProducts(@PathVariable long id,
                                             @RequestBody ProjectViews.ProjectProductsRequest request) {
        return catalog.replaceProjectProducts(id, request);
    }

    /** 我参与的项目（项目切换器）：管理者回全部活跃项目。 */
    @GetMapping("/projects/mine")
    public List<ProjectViews.MyProjectView> mine() {
        return catalog.mine(scope);
    }
}
