package com.example.req.customfield;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自定义字段的 7 个接口（契约 §4）。
 *
 * <p>路径分两组：{@code /admin/custom-fields} 是管理侧（定义 CRUD，受功能码
 * {@code custom_field.manage} 保护），{@code /custom-fields} 是业务侧（生效集与某个对象的取值/写值）。
 * 两组的权限判定都不写在这个类里：{@code PermissionRouteTable} 按「方法 + 路径正则」首匹配，
 * 规则插在 {@code ^/requirements.*$} 兜底之前（与 r49 的 {@code /projects} 同一手法）。
 * 控制器只做参数搬运，所有校验在 {@link CustomFieldService}。</p>
 */
@RestController
public class CustomFieldController {

    private final CustomFieldService service;

    public CustomFieldController(CustomFieldService service) {
        this.service = service;
    }

    /**
     * 定义列表（含停用；{@code projectId} 为空只看租户级）。
     *
     * <p>{@code projectId} 收项目 id 或项目编码（{@code PRJ-VEN-A}），由服务层解析；
     * {@code page}/{@code size} 是门禁惯用的分页参数，本接口一次返回全量定义（单租户单 bizType
     * 的字段数是个位数），因此只接受、不解释——传了也不会因为「未知参数」被拒。</p>
     */
    @GetMapping("/admin/custom-fields")
    public List<CustomFieldViews.DefView> list(
            @RequestParam(required = false) String bizType,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false) Boolean enabled) {
        return service.list(bizType, projectId, enabled);
    }

    /** 新建定义（R1 校验；重复 code 409）。 */
    @PostMapping("/admin/custom-fields")
    @ResponseStatus(HttpStatus.CREATED)
    public CustomFieldViews.DefView create(@RequestBody CustomFieldViews.DefCommand command) {
        return service.create(command);
    }

    /** 修改定义（R2：code/valueType/bizType/scopeProjectId 不可变）。 */
    @PutMapping("/admin/custom-fields/{id}")
    public CustomFieldViews.DefView update(@PathVariable long id,
                                           @RequestBody CustomFieldViews.DefUpdate command) {
        return service.update(id, command);
    }

    /** 删除定义并级联删值，返回 {@code {deletedValues: n}}。 */
    @DeleteMapping("/admin/custom-fields/{id}")
    public CustomFieldViews.DeleteResult delete(@PathVariable long id) {
        return service.delete(id);
    }

    /** 生效集（R6：项目级覆盖租户级，按 sortNo 升序）。 */
    @GetMapping("/custom-fields/effective")
    public List<CustomFieldViews.DefView> effective(
            @RequestParam String bizType,
            @RequestParam(required = false) String projectId) {
        return service.effective(bizType, projectId);
    }

    /** 一个业务对象的字段值（{@code {code: value}}，按 sortNo 排序）。 */
    @GetMapping("/custom-fields/values")
    public Map<String, Object> values(@RequestParam String bizType,
                                      @RequestParam long bizId) {
        return service.values(bizType, bizId);
    }

    /** 全量替换写值：请求体里没出现的字段视为清空（契约 §4）。 */
    @PutMapping("/custom-fields/values")
    public Map<String, Object> replace(@RequestParam String bizType,
                                       @RequestParam long bizId,
                                       @RequestBody CustomFieldViews.ValuesCommand command) {
        return service.replaceValues(bizType, bizId, command == null ? null : command.values());
    }
}
