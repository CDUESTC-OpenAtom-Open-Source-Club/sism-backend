package com.sism.iam.application.service;

import java.util.ArrayList;
import java.util.List;

/**
 * Unified password policy for the IAM module.
 *
 * <p>等保三级身份鉴别（2026-12-07 批次3a）：长度 8-20，且大写字母/小写字母/数字/特殊字符
 * 四类字符中至少包含三类。只约束设置/修改密码路径（注册、改密、重置、管理员创建），
 * 登录不做复杂度校验，存量账号不受影响。
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 8;
    public static final int MAX_LENGTH = 20;
    /** 大写字母/小写字母/数字/特殊字符四类中至少包含的类数。 */
    public static final int MIN_CATEGORIES = 3;

    private PasswordPolicy() {
    }

    /**
     * 设置/修改密码的统一校验入口：长度 + 字符类别。
     * 不合规时抛 {@link IllegalArgumentException}，文案具体指出缺哪类字符。
     */
    public static void validateLength(String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("密码不能为空");
        }

        List<String> problems = new ArrayList<>();
        int length = password.length();
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            problems.add("密码长度必须为" + MIN_LENGTH + "-" + MAX_LENGTH + "个字符");
        }

        List<String> missing = missingCategories(password);
        if (4 - missing.size() < MIN_CATEGORIES) {
            problems.add("密码强度不足：缺少" + String.join("和", missing)
                    + "（需包含大写字母、小写字母、数字、特殊字符中的至少三类）");
        }

        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("；", problems));
        }
    }

    /** 缺失的字符类别列表（供文案与测试使用）。 */
    public static List<String> missingCategories(String password) {
        List<String> missing = new ArrayList<>();
        if (password == null || password.isEmpty()) {
            missing.add("大写字母");
            missing.add("小写字母");
            missing.add("数字");
            missing.add("特殊字符");
            return missing;
        }
        boolean hasUpper = password.chars().anyMatch(c -> c >= 'A' && c <= 'Z');
        boolean hasLower = password.chars().anyMatch(c -> c >= 'a' && c <= 'z');
        boolean hasDigit = password.chars().anyMatch(Character::isDigit);
        boolean hasSpecial = password.chars().anyMatch(c -> !Character.isLetterOrDigit(c));
        if (!hasUpper) {
            missing.add("大写字母");
        }
        if (!hasLower) {
            missing.add("小写字母");
        }
        if (!hasDigit) {
            missing.add("数字");
        }
        if (!hasSpecial) {
            missing.add("特殊字符");
        }
        return missing;
    }

    public static String policyMessage() {
        return "Password must be 8-20 characters and contain at least "
                + MIN_CATEGORIES + " of: uppercase letter, lowercase letter, digit, special character";
    }
}
