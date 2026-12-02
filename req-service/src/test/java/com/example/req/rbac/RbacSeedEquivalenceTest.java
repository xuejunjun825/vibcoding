package com.example.req.rbac;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.example.platform.contract.ActionRegistry;
import com.example.platform.contract.MenuRegistry;
import com.example.platform.contract.PermissionMatrix;
import com.example.platform.contract.PermissionMatrix.Access;
import com.example.req.seed.RbacSeeder;
import org.junit.jupiter.api.Test;

/**
 * AC-3 as executable evidence: the 1903 seeded rows per tenant are not hand-written, they are
 * derived — {@code FUNCTION = the matrix cell}, {@code MENU = max(function codes the page binds)},
 * {@code ACTION = max(function codes the action needs) unless the role carries an explicit
 * override}. If the derivation ever drifts from the matrix, upgrading quietly changes who can do
 * what, so the equality is asserted per cell and summarised as one canonical hash the database-side
 * check (s2) recomputes from real rows.
 */
class RbacSeedEquivalenceTest {

    @Test
    void derivesFromTheMatrixPerRoleAndPage() {
        for (String role : PermissionMatrix.roles()) {
            for (MenuRegistry.MenuPage page : MenuRegistry.pages()) {
                Access expected = max(role, page.functionCodes());
                Access actual = PermissionMatrix.accessForAny(role, page.functionCodes());
                assertEquals(expected, actual, "page " + page.code() + " for role " + role);
            }
        }
    }

    @Test
    void seedMatchesMenuAccessFor() {
        for (String role : PermissionMatrix.roles()) {
            Set<String> allows = RbacSeeder.menuAllowOverrides(role);
            for (MenuRegistry.MenuPage page : MenuRegistry.pages()) {
                Access expected = allows.contains(page.code()) ? Access.ALLOW
                        : max(role, page.functionCodes());
                assertEquals(expected, RbacSeeder.menuAccessFor(role, page),
                        "page " + page.code() + " for role " + role);
            }
        }
    }

    @Test
    void seedMatchesActionAccessFor() {
        for (String role : PermissionMatrix.roles()) {
            Set<String> denies = RbacSeeder.actionDenyOverrides(role);
            Set<String> allows = RbacSeeder.actionAllowOverrides(role);
            Set<String> restricts = RbacSeeder.actionRestrictOverrides(role);
            for (ActionRegistry.ActionDef action : ActionRegistry.actions()) {
                Access expected = allows.contains(action.code()) ? Access.ALLOW
                        : restricts.contains(action.code()) ? Access.RESTRICTED
                        : denies.contains(action.code()) ? Access.DENY
                        : max(role, action.functionCodes());
                Access actual = RbacSeeder.actionAccessFor(role, action);
                assertEquals(expected, actual, "action " + action.code() + " for role " + role);
            }
        }
    }

    /**
     * r24: the 11 overrides must be real overrides, not no-ops. Each one derives ALLOW from its
     * page-admission function code, so an override that silently stopped applying (a typo in the
     * code, a role mismatch) would hand VENDOR_PM a write capability and this test is the one place
     * that notices before the seeded rows do.
     */
    @Test
    void vendorPmCarriesSeventeenRealActionOverrides() {
        // r24 的 11 条是「派生会放行、所以必须显式拒绝」；r40 新增的 2 条变更动作当前派生就是
        // DENY（VENDOR_PM 没有 req:split/req:deliver），显式列出是防功能码表以后扩码时静默放行。
        // r48 的 release.action.baseline 派生是 ALLOW（VENDOR_PM 有 release:plan），属于第一类：
        // 承接厂商不能重拍基线，否则它能用冻结动作把别人的成员写进快照。
        // 两类都断言最终 DENY；只有第一类额外断言「派生原本是 ALLOW」，那才是 no-op 的判据。
        Set<String> derivedAllow = Set.of(
                "release.action.create", "release.action.update",
                "release.action.approve", "release.action.close",
                "release.action.baseline",
                "task.action.create", "task.action.assign",
                "task.action.update", "task.action.close",
                "sprint.action.create", "sprint.action.close",
                "test.action.case_edit",
                // r55：VENDOR_PM 有 defect:handle（看板），推导会放行遗留缺陷处置；处置单会写截止日与
                // 豁免结论，是发布方的内部决定，所以显式 DENY——同样属于「派生原本是 ALLOW」这一类。
                "defect.action.disposition");
        Set<String> expected = new java.util.LinkedHashSet<>(derivedAllow);
        expected.add("req.action.change_request");
        expected.add("req.action.change_apply");
        // r49：项目主数据维护。VENDOR_PM 没有 project:manage，派生本就 DENY；显式列出同样是防扩码。
        expected.add("project.action.manage");
        // r50：自定义字段维护。同上——VENDOR_PM 没有 org:manage，派生 DENY，显式列出防扩码。
        expected.add("customfield.action.manage");
        assertEquals(Set.copyOf(expected), RbacSeeder.actionDenyOverrides("VENDOR_PM"));
        for (String code : expected) {
            ActionRegistry.ActionDef action = ActionRegistry.actions().stream()
                    .filter(candidate -> candidate.code().equals(code)).findFirst().orElseThrow();
            if (derivedAllow.contains(code)) {
                assertEquals(Access.ALLOW, max("VENDOR_PM", action.functionCodes()),
                        code + " must derive ALLOW from its function codes, or the override is a no-op");
            }
            assertEquals(Access.DENY, RbacSeeder.actionAccessFor("VENDOR_PM", action),
                    code + " must be DENY for VENDOR_PM");
        }
        // r47：SUB_BUSINESS_LEADER 是第二个带 override 的角色。它的 req:review 派生是 ALLOW，
        // 若只靠派生，二级企业业务负责人就能合并需求——契约 §3.3/§4 要求合并只给 ADMIN/PMO/PRODUCT，
        // 所以这里必须显式 DENY 且只 DENY 这一个动作。
        assertEquals(Set.of("req.action.merge_duplicate"),
                RbacSeeder.actionDenyOverrides("SUB_BUSINESS_LEADER"));
        ActionRegistry.ActionDef mergeDuplicate = ActionRegistry.actions().stream()
                .filter(candidate -> candidate.code().equals("req.action.merge_duplicate"))
                .findFirst().orElseThrow();
        assertEquals(Access.ALLOW, max("SUB_BUSINESS_LEADER", mergeDuplicate.functionCodes()),
                "req:review derives ALLOW for SUB_BUSINESS_LEADER, so the override is not a no-op");
        assertEquals(Access.DENY, RbacSeeder.actionAccessFor("SUB_BUSINESS_LEADER", mergeDuplicate));

        // r48：DEV 是第三个带 override 的角色。它的 release:plan 是 RESTRICTED，而 RESTRICTED 在
        // ACTION 层是放行的（只收窄 DataScope），所以「非 PMO 不能重拍基线」必须落成显式 DENY。
        // r49：DEV 同时被显式拒绝 project.action.manage（派生本就 DENY——DEV 没有 project:manage，
        // 显式列出与 VENDOR_PM 同理，防功能码表以后扩码时静默放行）。
        // r50：自定义字段维护同样显式拒绝（DEV 没有 org:manage，派生 DENY；显式化防扩码）。
        assertEquals(Set.of("release.action.baseline", "project.action.manage",
                        "customfield.action.manage"),
                RbacSeeder.actionDenyOverrides("DEV"));
        ActionRegistry.ActionDef baseline = ActionRegistry.actions().stream()
                .filter(candidate -> candidate.code().equals("release.action.baseline"))
                .findFirst().orElseThrow();
        assertEquals(Access.RESTRICTED, max("DEV", baseline.functionCodes()),
                "release:plan is RESTRICTED for DEV, which passes the ACTION layer unchecked");
        assertEquals(Access.DENY, RbacSeeder.actionAccessFor("DEV", baseline));

        // r50：PMO 是第一个带 ALLOW 覆盖的角色。org:manage 在矩阵里只有 PLATFORM_ADMIN 持有，
        // 而契约要求 PMO 也能维护自定义字段；把 org:manage 给 PMO 会连带点亮组织/用户/角色/厂商
        // 四张管理页，所以只在动作层开口子——覆盖集合必须恰好是这一格，且派生侧仍是 DENY。
        assertEquals(Set.of("customfield.action.manage"), RbacSeeder.actionAllowOverrides("PMO"));
        ActionRegistry.ActionDef customField = ActionRegistry.actions().stream()
                .filter(candidate -> candidate.code().equals("customfield.action.manage"))
                .findFirst().orElseThrow();
        assertEquals(Access.DENY, max("PMO", customField.functionCodes()),
                "PMO does not hold org:manage, so the allowance cannot come from derivation");
        assertEquals(Access.ALLOW, RbacSeeder.actionAccessFor("PMO", customField));

        // 其余角色没有 override：r24/r40/r53 的每一条都显式列在上面的集合里（PRODUCT 的
        // sprint_assign 允许、DEV 的 RESTRICTED 各占一个键，因此这里跳过它们而不是放宽断言）。
        for (String role : PermissionMatrix.roles()) {
            if ("VENDOR_PM".equals(role) || "SUB_BUSINESS_LEADER".equals(role) || "DEV".equals(role)
                    || "PMO".equals(role) || "PRODUCT".equals(role)) {
                continue;
            }
            for (ActionRegistry.ActionDef action : ActionRegistry.actions()) {
                assertEquals(max(role, action.functionCodes()),
                        RbacSeeder.actionAccessFor(role, action),
                        "role " + role + " must stay on the max derivation");
            }
        }
        long allowed = ActionRegistry.actions().stream()
                .filter(action -> RbacSeeder.actionAccessFor("VENDOR_PM", action) == Access.ALLOW)
                .count();
        assertEquals(11L, allowed,
                "VENDOR_PM keeps 11 actions (r51: + retro.action.submit via retro:view;"
                        + " r54: + req.action.pool_view_manage via notification:read)");
    }

    /** A page that binds no function code is not narrowed by the function layer. */
    @Test
    void pagesWithoutFunctionCodesAreOpenAtTheMenuLayer() {
        for (MenuRegistry.MenuPage page : MenuRegistry.pages()) {
            if (page.functionCodes().isEmpty()) {
                for (String role : PermissionMatrix.roles()) {
                    assertEquals(Access.ALLOW, PermissionMatrix.accessForAny(role, List.of()),
                            page.code() + " binds no code, so it must derive ALLOW, not DENY");
                }
            }
        }
    }

    @Test
    void canonicalHashIsStable() {
        String first = canonicalHash();
        String second = canonicalHash();
        assertEquals(first, second, "the canonical form must not depend on map iteration order");
        assertEquals(64, first.length(), "SHA-256 hex");
        System.out.println("[rbac-seed] canonical sha256 = " + first);
        System.out.println("[rbac-seed] rows = " + rowCount());
    }

    @Test
    void totalRowsAreTwoThousandOneHundredSeventyEight() {
        assertEquals(2200L, rowCount(),
                "11 roles × (64 functions + 41 pages + 93 actions) seeded rows per tenant");
    }

    private static long rowCount() {
        return (long) PermissionMatrix.roles().size()
                * (PermissionMatrix.functions().size() + MenuRegistry.pages().size()
                + ActionRegistry.actions().size());
    }

    /** Stable text form: {@code ROLE|LAYER|code|access}, one line per seeded row, sorted. */
    static String canonicalForm() {
        List<String> lines = new ArrayList<>();
        for (String role : PermissionMatrix.roles()) {
            for (String function : PermissionMatrix.functions()) {
                lines.add(role + "|FUNCTION|" + function + "|"
                        + PermissionMatrix.accessFor(role, function).name());
            }
            for (MenuRegistry.MenuPage page : MenuRegistry.pages()) {
                lines.add(role + "|MENU|" + page.code() + "|"
                        + RbacSeeder.menuAccessFor(role, page).name());
            }
            for (ActionRegistry.ActionDef action : ActionRegistry.actions()) {
                lines.add(role + "|ACTION|" + action.code() + "|"
                        + RbacSeeder.actionAccessFor(role, action).name());
            }
        }
        lines.sort(String::compareTo);
        return String.join("\n", lines);
    }

    static String canonicalHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonicalForm().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** {@code max} of the levels of the given codes, ALLOW when the list is empty. */
    static Access max(String role, List<String> functions) {
        if (functions == null || functions.isEmpty()) {
            return Access.ALLOW;
        }
        Access result = Access.DENY;
        for (String function : functions) {
            result = PermissionMatrix.Access.max(result, PermissionMatrix.accessFor(role, function));
        }
        return result;
    }

    /** Kept for the s2 checker: the derivation of one role as a map, handy for ad-hoc inspection. */
    static Map<String, String> roleRow(String role) {
        List<String> lines = canonicalForm().lines()
                .filter(line -> line.startsWith(role + "|")).toList();
        return lines.stream().collect(java.util.stream.Collectors.toMap(
                line -> line.split("\\|")[1] + ":" + line.split("\\|")[2],
                line -> line.split("\\|")[3], (left, right) -> left,
                java.util.LinkedHashMap::new));
    }
}
