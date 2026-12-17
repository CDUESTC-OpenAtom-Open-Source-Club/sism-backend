package com.sism.iam.integration.casdoor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 教师准入纯函数（清单 D02）：groups 完整元素精确匹配教师组才放行。
 * 不剥空白、不忽略大小写；双组并存按教师，其余一律拒绝。
 */
@DisplayName("Casdoor 教师准入判定")
class CasdoorTeacherGateTest {

    private static final String TEACHER = "cduestc/cduestc_teacher";
    private static final String STUDENT = "cduestc/cduestc_student";

    @Test
    @DisplayName("教师组精确命中：放行")
    void acceptsExactTeacherGroup() {
        assertTrue(CasdoorTeacherGate.isTeacher(List.of(TEACHER), TEACHER));
    }

    @Test
    @DisplayName("双组并存（教师+学生）：按教师放行")
    void acceptsTeacherWithStudentTogether() {
        assertTrue(CasdoorTeacherGate.isTeacher(List.of(STUDENT, TEACHER), TEACHER));
    }

    @Test
    @DisplayName("教师组之外夹带未知组：只要含教师组仍放行")
    void acceptsTeacherAmongUnknownGroups() {
        assertTrue(CasdoorTeacherGate.isTeacher(List.of("cduestc/other", TEACHER), TEACHER));
    }

    @Test
    @DisplayName("仅学生组：拒绝")
    void rejectsStudentOnly() {
        assertFalse(CasdoorTeacherGate.isTeacher(List.of(STUDENT), TEACHER));
    }

    @Test
    @DisplayName("未知组（无教师组）：拒绝")
    void rejectsUnknownGroupsOnly() {
        assertFalse(CasdoorTeacherGate.isTeacher(List.of("cduestc/alumni", "guest"), TEACHER));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @DisplayName("groups 缺失/空数组：拒绝")
    void rejectsMissingOrEmptyGroups(List<String> groups) {
        assertFalse(CasdoorTeacherGate.isTeacher(groups, TEACHER));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CDUESTC/CDUESTC_TEACHER",          // 大小写不同
            " cduestc/cduestc_teacher",         // 前导空白
            "cduestc/cduestc_teacher ",         // 尾随空白
            "cduestc/cduestc_teacher/",         // 多了斜杠
            "cduestc/cduestc_teachers"          // 复数形
    })
    @DisplayName("近似写法（大小写/空白/变体）一律不算命中")
    void rejectsApproximateMatches(String candidate) {
        assertFalse(CasdoorTeacherGate.isTeacher(List.of(candidate), TEACHER));
    }

    @Test
    @DisplayName("教师组配置缺失/空白：fail closed，任何 groups 都不放行")
    void rejectsWhenTeacherGroupConfigMissing() {
        assertFalse(CasdoorTeacherGate.isTeacher(List.of(TEACHER), null));
        assertFalse(CasdoorTeacherGate.isTeacher(List.of(TEACHER), "  "));
    }

    @Test
    @DisplayName("自定义教师组配置：按配置值判定（配置联动）")
    void supportsCustomTeacherGroup() {
        String custom = "school/staff_group";
        assertTrue(CasdoorTeacherGate.isTeacher(List.of(custom), custom));
        assertFalse(CasdoorTeacherGate.isTeacher(List.of(TEACHER), custom));
    }
}
