package com.sism.organization.application;

import com.sism.organization.domain.OrgType;
import com.sism.organization.domain.OrganizationRepository;
import com.sism.organization.domain.SysOrg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("OrgReadScopeResolver Tests")
class OrgReadScopeResolverTest {

    @Mock
    private OrganizationRepository organizationRepository;

    @Test
    @DisplayName("admin（校级）组织（如超管组织 1000）→ 全量读")
    void shouldReturnTrueForAdminOrg() {
        OrgReadScopeResolver resolver = new OrgReadScopeResolver(organizationRepository);
        SysOrg adminOrg = new SysOrg();
        adminOrg.setId(1000L);
        adminOrg.setType(OrgType.admin);
        when(organizationRepository.findById(1000L)).thenReturn(Optional.of(adminOrg));

        assertTrue(resolver.isFullReadOrg(1000L));
    }

    @Test
    @DisplayName("functional 组织 → 维持按归属组织过滤")
    void shouldReturnFalseForFunctionalOrg() {
        OrgReadScopeResolver resolver = new OrgReadScopeResolver(organizationRepository);
        SysOrg functionalOrg = new SysOrg();
        functionalOrg.setId(59L);
        functionalOrg.setType(OrgType.functional);
        when(organizationRepository.findById(59L)).thenReturn(Optional.of(functionalOrg));

        assertFalse(resolver.isFullReadOrg(59L));
    }

    @Test
    @DisplayName("academic 组织 → 维持按归属组织过滤")
    void shouldReturnFalseForAcademicOrg() {
        OrgReadScopeResolver resolver = new OrgReadScopeResolver(organizationRepository);
        SysOrg academicOrg = new SysOrg();
        academicOrg.setId(60L);
        academicOrg.setType(OrgType.academic);
        when(organizationRepository.findById(60L)).thenReturn(Optional.of(academicOrg));

        assertFalse(resolver.isFullReadOrg(60L));
    }

    @Test
    @DisplayName("orgId 为空 → false（不外扩可见范围）")
    void shouldReturnFalseForNullOrgId() {
        OrgReadScopeResolver resolver = new OrgReadScopeResolver(organizationRepository);

        assertFalse(resolver.isFullReadOrg(null));
    }

    @Test
    @DisplayName("组织查不到 → false（维持既有过滤行为）")
    void shouldReturnFalseWhenOrgNotFound() {
        OrgReadScopeResolver resolver = new OrgReadScopeResolver(organizationRepository);
        when(organizationRepository.findById(9999L)).thenReturn(Optional.empty());

        assertFalse(resolver.isFullReadOrg(9999L));
    }
}
