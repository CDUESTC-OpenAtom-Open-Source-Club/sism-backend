package com.sism.iam.integration.casdoor;

import java.util.List;

/**
 * 学校统一身份认证教师准入判定（清单 D02）。
 *
 * <p>系统只面向教师：userinfo.groups 必须以「完整元素精确相等」包含教师组才放行——
 * 不剥空白、不忽略大小写，避免 <code>" cduestc/cduestc_teacher "</code>、
 * <code>CDUESTC/CDUESTC_TEACHER</code> 之类的近似值被误放。
 *
 * <p>判定规则（全部拒绝：不建号、不写库）：
 * <ul>
 *   <li>groups 含教师组 → 放行（双组并存按教师，学校定义为按元素匹配）</li>
 *   <li>仅学生组 / 空数组 / 字段缺失 / 非数组 / 未知组 → 拒绝（CASDOOR_NOT_TEACHER）</li>
 * </ul>
 *
 * <p>dw/roles/permissions/xh/name 任何时候都不参与本判定，也不影响本地组织、角色、权限。
 */
public final class CasdoorTeacherGate {

    private CasdoorTeacherGate() {
    }

    /**
     * @param groups       userinfo.groups 解析结果（缺失/非数组时解析为空列表，同样拒绝）
     * @param teacherGroup 配置的教师组全名（app.casdoor.teacher-group）
     */
    public static boolean isTeacher(List<String> groups, String teacherGroup) {
        if (groups == null || groups.isEmpty()) {
            return false;
        }
        if (teacherGroup == null || teacherGroup.isBlank()) {
            // 配置缺失属部署错误，fail closed：不放行任何身份
            return false;
        }
        for (String group : groups) {
            if (teacherGroup.equals(group)) {
                return true;
            }
        }
        return false;
    }
}
