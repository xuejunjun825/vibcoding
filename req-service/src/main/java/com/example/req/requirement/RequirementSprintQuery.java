package com.example.req.requirement;

import com.example.platform.common.scope.ScopedJdbc;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 迭代的只读查询（r53）：需求侧唯一一处读 {@code sprint} 表的地方。
 *
 * <p>为什么不让 {@link RequirementEntity} 直接存迭代名：名字是 deliver 侧的事实，改名后两侧必然
 * 分叉。列表走 {@link RequirementPoolQuery} 的批量 LEFT JOIN，详情/创建/更新响应走这里的单条读，
 * 两者都只取 {@code id/name/status}，不搬 sprint 的其它字段。</p>
 *
 * <p>SQL 带 {@code /*scope:s*}{@code /} 标记：{@code sprint} 在 {@code ScopeSql} 里是租户表
 * （+ r53 新增的厂商派生谓词），因此跨租户 id 读不到、厂商只能读到「含自己需求」的迭代——
 * 与 deliver 侧 {@code GET /sprints} 的可见性同一口径。</p>
 */
@Component
public class RequirementSprintQuery {

    private final ScopedJdbc jdbc;

    public RequirementSprintQuery(ScopedJdbc jdbc) {
        this.jdbc = jdbc;
    }

    /** 目标迭代；不存在或不可见时返回 {@link Optional#empty()}（调用方统一转 409）。 */
    public Optional<SprintRef> find(Long sprintId) {
        if (sprintId == null) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT s.id AS id, s.name AS name, s.status AS status
                FROM sprint s
                WHERE s.id = :sprintId AND /*scope:s*/
                """, Map.of("sprintId", sprintId));
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        Long id = Rows.toLong(Rows.object(row, "id"));
        if (id == null) {
            return Optional.empty();
        }
        return Optional.of(new SprintRef(id, Rows.str(row, "name"), Rows.str(row, "status")));
    }

    /** 迭代的最小投影：挂载校验只需要状态，展示只需要名字。 */
    public record SprintRef(long id, String name, String status) {
    }
}
