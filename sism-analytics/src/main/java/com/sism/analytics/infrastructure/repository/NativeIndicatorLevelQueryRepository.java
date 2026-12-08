package com.sism.analytics.infrastructure.repository;

import com.sism.analytics.domain.repository.IndicatorLevelQueryRepository;
import com.sism.analytics.domain.repository.IndicatorLevelQueryRepository.IndicatorAttachmentItem;
import com.sism.analytics.domain.repository.IndicatorLevelQueryRepository.IndicatorLevelRow;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
public class NativeIndicatorLevelQueryRepository implements IndicatorLevelQueryRepository {

    private static final int INDICATOR_LEVEL_COLUMN_COUNT = 8;

    private static final String STATUS_APPROVED = "APPROVED";
    private static final String INDICATOR_STATUS_DISTRIBUTED = "DISTRIBUTED";

    /**
     * 与 NativeAppraisalSummaryQueryRepository 的明细查询同构（pri.report_id = pr.id +
     * pr.is_deleted 过滤），只认 APPROVED 月报；行主体 = 指标 target 组织
     * （责任单位口径），orgId 条件按是否传入动态拼接（避免 typed-null 参数在
     * PostgreSQL 原生 SQL 里报参数类型不确定）。
     */
    private static final String SQL_INDICATOR_LEVELS_BASE = """
            SELECT
                pri.id,
                pri.indicator_id,
                i.indicator_desc,
                pr.report_month,
                pri.self_rating,
                pri.appraisal_level,
                pri.description,
                COALESCE(NULLIF(report_org.name, ''), NULLIF(plan_org.name, '')) AS functional_org_name
            FROM public.plan_report pr
            INNER JOIN public.plan_report_indicator pri
                    ON pri.report_id = pr.id
            INNER JOIN public.indicator i
                    ON i.id = pri.indicator_id
                   AND COALESCE(i.is_deleted, false) = false
                   AND i.status = :distributedStatus
            LEFT JOIN public.sys_org report_org
                   ON report_org.id = pr.functional_org_id
            LEFT JOIN public.sys_task t
                   ON t.task_id = i.task_id
            LEFT JOIN public.plan p
                   ON p.id = t.plan_id
            LEFT JOIN public.sys_org plan_org
                   ON plan_org.id = p.functional_org_id
            WHERE pr.report_month BETWEEN :startMonth AND :endMonth
              AND pr.status = :approvedStatus
              AND pr.is_deleted = false
            """;

    /** 附件查询：只用未软删附件，URL 口径与填报侧 JdbcPlanReportIndicatorRepository 一致。 */
    private static final String SQL_INDICATOR_LEVEL_ATTACHMENTS = """
            SELECT pria.plan_report_indicator_id,
                   a.original_name,
                   COALESCE(NULLIF(a.public_url, ''), CONCAT('/api/v1/attachments/', a.id, '/download')) AS url
            FROM public.plan_report_indicator_attachment pria
            INNER JOIN public.attachment a
                    ON a.id = pria.attachment_id
                   AND COALESCE(a.is_deleted, false) = false
            WHERE pria.plan_report_indicator_id IN (:ids)
            ORDER BY pria.plan_report_indicator_id ASC, pria.sort_order ASC, pria.id ASC
            """;

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    @SuppressWarnings("unchecked")
    public List<IndicatorLevelRow> fetchIndicatorLevels(
            String startMonth, String endMonth, Long targetOrgId) {
        String sql = SQL_INDICATOR_LEVELS_BASE
                + (targetOrgId == null ? "" : " AND i.target_org_id = :targetOrgId")
                + " ORDER BY pr.report_month ASC, pri.indicator_id ASC";
        var query = entityManager.createNativeQuery(sql)
                .setParameter("startMonth", startMonth)
                .setParameter("endMonth", endMonth)
                .setParameter("approvedStatus", STATUS_APPROVED)
                .setParameter("distributedStatus", INDICATOR_STATUS_DISTRIBUTED);
        if (targetOrgId != null) {
            query.setParameter("targetOrgId", targetOrgId);
        }

        List<Object[]> rows = query.getResultList();
        List<IndicatorLevelRow> result = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            if (row == null || row.length != INDICATOR_LEVEL_COLUMN_COUNT) {
                throw new IllegalStateException("Unexpected column count for indicator levels: expected "
                        + INDICATOR_LEVEL_COLUMN_COUNT + " but was " + (row == null ? 0 : row.length));
            }
            result.add(new IndicatorLevelRow(
                    toLong(row[0]),
                    toLong(row[1]),
                    row[2] == null ? null : row[2].toString(),
                    row[3] == null ? null : row[3].toString(),
                    toNullableString(row[4]),
                    toNullableString(row[5]),
                    toNullableString(row[6]),
                    toNullableString(row[7])
            ));
        }
        return result;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<Long, List<IndicatorAttachmentItem>> fetchAttachments(List<Long> planReportIndicatorIds) {
        if (planReportIndicatorIds == null || planReportIndicatorIds.isEmpty()) {
            return Map.of();
        }
        List<Object[]> rows = entityManager.createNativeQuery(SQL_INDICATOR_LEVEL_ATTACHMENTS)
                .setParameter("ids", planReportIndicatorIds)
                .getResultList();
        Map<Long, List<IndicatorAttachmentItem>> result = new LinkedHashMap<>();
        for (Object[] row : rows) {
            long indicatorRowId = toLong(row[0]);
            result.computeIfAbsent(indicatorRowId, ignored -> new ArrayList<>())
                    .add(new IndicatorAttachmentItem(
                            row[1] == null ? null : row[1].toString(),
                            row[2] == null ? null : row[2].toString()));
        }
        return result;
    }

    /** 归口存在性判定（2026-11-29）：指标 → 任务 → 计划.functional_org_id 链路，详见接口注释。
     *  注意：不能在 SQL 里写 LIMIT——setMaxResults(1) 会让 Hibernate 再追加 fetch first 句，两者相连语法报错。 */
    private static final String SQL_EXISTS_GUIKOU = """
            SELECT 1
            FROM public.indicator i
            INNER JOIN public.sys_task t
                    ON t.task_id = i.task_id
            INNER JOIN public.plan p
                    ON p.id = t.plan_id
            WHERE COALESCE(i.is_deleted, false) = false
              AND i.status = :distributedStatus
              AND i.target_org_id = :targetOrgId
              AND p.functional_org_id = :functionalOrgId
            """;

    @Override
    public boolean existsGuikouIndicator(Long targetOrgId, Long functionalOrgId) {
        if (targetOrgId == null || functionalOrgId == null) {
            return false;
        }
        var query = entityManager.createNativeQuery(SQL_EXISTS_GUIKOU)
                .setParameter("distributedStatus", INDICATOR_STATUS_DISTRIBUTED)
                .setParameter("targetOrgId", targetOrgId)
                .setParameter("functionalOrgId", functionalOrgId);
        query.setMaxResults(1);
        return !query.getResultList().isEmpty();
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString());
    }

    /** 空串归一为 null（COALESCE(NULLIF(...)) 口径在 SQL 侧已有，这里兜住脏数据） */
    private static String toNullableString(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }
}
