package com.leave.system.it;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.leave.system.entity.SysUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 员工管理 / 休假管理的分页列表按工号排序 (真实 SQL)。
 * 工号形如 CBJ-101: 先按前缀, 再按「-」后面的数字大小, 没有工号的排最后。
 * 测试用户用 ZIT- 前缀, 不会和复制过来的真实工号混在一起; 只检查本测试造的用户之间的相对顺序。
 */
class UserOrderIT extends IntegrationTestBase {

    private SysUser userWithNumber(String tag, String employeeNumber) {
        SysUser u = createTestUser(tag, 2L, LocalDate.of(2015, 1, 1), LocalDate.of(2018, 3, 1));
        if (employeeNumber != null) {
            jdbc.update("UPDATE sys_user SET employee_number = ? WHERE id = ?", employeeNumber, u.getId());
        }
        return u;
    }

    private List<String> itUsernamesIn(List<SysUser> page) {
        return page.stream().map(SysUser::getUsername).filter(n -> n.startsWith(IT_PREFIX))
                .map(n -> n.substring(IT_PREFIX.length(), n.indexOf('_', IT_PREFIX.length())))
                .collect(Collectors.toList());
    }

    @Test
    @DisplayName("工号按数字大小排 (ZIT-99 < ZIT-101 < ZIT-1000), 没工号的排最后, 与插入顺序无关")
    void orderedByEmployeeNumber() {
        // 故意按乱序插入, 让 id 顺序和工号顺序不一致
        userWithNumber("n1000", "ZIT-1000");
        userWithNumber("none", null);
        userWithNumber("n99", "ZIT-99");
        userWithNumber("n101", "ZIT-101");

        List<String> expected = List.of("n99", "n101", "n1000", "none");

        // 员工管理: 全部用户
        assertEquals(expected, itUsernamesIn(userMapper.selectAllUsersPage(new Page<>(1, 5000)).getRecords()));
        // 休假管理: 在职用户
        assertEquals(expected, itUsernamesIn(userMapper.selectActiveUsersPage(new Page<>(1, 5000)).getRecords()));
    }
}
