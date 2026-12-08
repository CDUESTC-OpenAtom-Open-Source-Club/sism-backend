package com.sism.analytics.domain.repository;

import java.util.List;
import java.util.Map;

/**
 * IndicatorLevelQueryRepository - 行级「鉴定明细」查询（2026-11-27 新增）。
 *
 * <p>供看板下钻明细面板使用：按（责任单位，月份）返回指标级的鉴定行
 * （指标 id、名称、self_rating、appraisal_level）。口径与聚合一致——</p>
 * <ul>
 *   <li>只有 APPROVED 月报计入（SUBMITTED/IN_REVIEW 是审批中，无鉴定值）</li>
 *   <li>鉴定优先自评：effective level = COALESCE(appraisal_level, self_rating)</li>
 *   <li>只算 org.status='DISTRIBUTED' 且未删除的指标</li>
 *   <li>行主体 = 指标 target 组织（责任单位口径）：职能部门线（target=职能部门）
 *       与学院线（target=学院）都返回；「归口到某职能部门的学院线」target=学院，
 *       不会混入该职能部门的查询结果（与下钻明细面板「部门自身」口径一致）</li>
 * </ul>
 */
public interface IndicatorLevelQueryRepository {

    /**
     * 查询月份区间（reportMonth 格式 yyyyMM，含首尾）内的鉴定明细行。
     *
     * @param targetOrgId 责任单位组织 ID；null = 不限组织（全量视角）
     */
    List<IndicatorLevelRow> fetchIndicatorLevels(String startMonth, String endMonth, Long targetOrgId);

    /**
     * 批量查询上报附件的 name/url，按 plan_report_indicator_id 分组（2026-12-08 新增）。
     *
     * <p>只查未软删附件；URL 口径与填报侧一致：
     * COALESCE(NULLIF(public_url, ''), '/api/v1/attachments/{id}/download')。
     * 入参为空时直接返回空 Map，不发 SQL。</p>
     *
     * @param planReportIndicatorIds 主查询命中的 plan_report_indicator.id 集合
     * @return key = plan_report_indicator.id，value = 按 sort_order/id 升序的附件列表
     */
    Map<Long, List<IndicatorAttachmentItem>> fetchAttachments(List<Long> planReportIndicatorIds);

    /**
     * 归口判定（2026-11-29）：是否存在「指标 target = 该学院，且指标所在计划的
     * functional_org_id = 该职能部门」的在用指标。
     *
     * <p>背景：生产/本地数据的 indicator.owner_org_id 全是战略发展部（代发通道），
     * 真实归口只存在于 plan.functional_org_id（2026-11-29 实测：商学院 54 个指标
     * owner 全为战略部，按 plan.functional_org_id 分布为教务处 11/科技处 9/就业 8/
     * 学工 8/招生 7/人力 6/产教 5）。职能部门下钻归口学院的明细权限以此判定。</p>
     *
     * @param targetOrgId     学院组织 ID（被查方）
     * @param functionalOrgId 职能部门组织 ID（当前用户组织）
     * @return true = 该学院在当前职能部门的归口范围内，允许查询其鉴定明细
     */
    boolean existsGuikouIndicator(Long targetOrgId, Long functionalOrgId);

    /**
     * 行级鉴定明细。
     *
     * @param planReportIndicatorId 上报记录 ID（仅用于关联附件，不对外暴露）
     * @param selfRating            自评等级（AHEAD/NORMAL/DELAYED；可能为 null）
     * @param appraisalLevel        上级鉴定等级（AHEAD/NORMAL/DELAYED；可能为 null）
     * @param description           本月完成情况描述（plan_report_indicator.description）
     * @param functionalOrgName     归口职能部门名称（上报月优先 plan_report.functional_org_id，
     *                              未上报月回退 指标→sys_task→plan.functional_org_id）
     */
    record IndicatorLevelRow(
            long planReportIndicatorId,
            long indicatorId,
            String indicatorName,
            String reportMonth,
            String selfRating,
            String appraisalLevel,
            String description,
            String functionalOrgName
    ) {
        /** 兼容旧调用的 5 参构造器（无附件与描述扩展字段）。 */
        public IndicatorLevelRow(long indicatorId, String indicatorName, String reportMonth,
                                 String selfRating, String appraisalLevel) {
            this(0L, indicatorId, indicatorName, reportMonth, selfRating, appraisalLevel, null, null);
        }
    }

    /** 上报附件（对外只暴露 name/url）。 */
    record IndicatorAttachmentItem(String name, String url) {
    }
}
