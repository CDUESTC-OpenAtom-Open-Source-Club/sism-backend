package com.sism.iam.application.service;

import com.sism.iam.domain.user.User;
import com.sism.iam.domain.user.UserRepository;
import com.sism.shared.audit.SecurityAuditRecorder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserProfileService Tests")
class UserProfileServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private SecurityAuditRecorder securityAuditRecorder;

    @InjectMocks
    private UserProfileService userProfileService;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(userRepository.findByEmail(any())).thenReturn(java.util.Optional.empty());
        org.mockito.Mockito.lenient().when(userRepository.findByPhone(any())).thenReturn(java.util.Optional.empty());
    }

    @Test
    @DisplayName("changePassword should increment token version")
    void changePasswordShouldIncrementTokenVersion() {
        User user = new User();
        user.setPassword("encoded-old");
        user.setTokenVersion(3L);

        when(passwordEncoder.matches("old-pass", "encoded-old")).thenReturn(true);
        when(passwordEncoder.encode("N3w-Pass!")).thenReturn("encoded-new");
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User updated = userProfileService.changePassword(user, "old-pass", "N3w-Pass!", "N3w-Pass!");

        assertEquals("encoded-new", updated.getPassword());
        assertEquals(4L, updated.getTokenVersion());
        verify(userRepository).save(user);
    }

    @Test
    @DisplayName("changePassword should refresh password age and clear force flag (等保批次3a)")
    void changePasswordShouldRefreshPasswordAgeAndClearForceFlag() {
        User user = new User();
        user.setId(7L);
        user.setPassword("encoded-old");
        user.setTokenVersion(3L);
        user.setPasswordChangedAt(LocalDateTime.now().minusDays(200));
        user.setMustChangePassword(true);

        when(passwordEncoder.matches("old-pass", "encoded-old")).thenReturn(true);
        when(passwordEncoder.encode("N3w-Pass!")).thenReturn("encoded-new");
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        LocalDateTime before = LocalDateTime.now();
        User updated = userProfileService.changePassword(user, "old-pass", "N3w-Pass!", "N3w-Pass!");

        assertFalse(updated.getMustChangePassword());
        assertNotNull(updated.getPasswordChangedAt());
        assertFalse(updated.getPasswordChangedAt().isBefore(before));
        verify(securityAuditRecorder).recordPasswordChange(7L, "change");
    }

    @Test
    @DisplayName("changePassword should initialize token version when missing")
    void changePasswordShouldInitializeTokenVersionWhenMissing() {
        User user = new User();
        user.setPassword("encoded-old");
        user.setTokenVersion(null);

        when(passwordEncoder.matches("old-pass", "encoded-old")).thenReturn(true);
        when(passwordEncoder.encode("N3w-Pass!")).thenReturn("encoded-new");
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User updated = userProfileService.changePassword(user, "old-pass", "N3w-Pass!", "N3w-Pass!");

        assertEquals(1L, updated.getTokenVersion());
    }

    @Test
    @DisplayName("changePassword should reject wrong current password")
    void changePasswordShouldRejectWrongCurrentPassword() {
        User user = new User();
        user.setPassword("encoded-old");

        when(passwordEncoder.matches("wrong-pass", "encoded-old")).thenReturn(false);

        assertThrows(
                IllegalArgumentException.class,
                () -> userProfileService.changePassword(user, "wrong-pass", "N3w-Pass!", "N3w-Pass!")
        );
    }

    @Test
    @DisplayName("changePassword should reject digit-only password")
    void changePasswordShouldRejectDigitOnlyPassword() {
        User user = new User();
        user.setPassword("encoded-old");

        when(passwordEncoder.matches("old-pass", "encoded-old")).thenReturn(true);

        assertThrows(
                IllegalArgumentException.class,
                () -> userProfileService.changePassword(user, "old-pass", "12345678", "12345678")
        );
    }

    @Test
    @DisplayName("changePassword should reject password with only two character categories (等保批次3a)")
    void changePasswordShouldRejectTwoCategoryPassword() {
        User user = new User();
        user.setPassword("encoded-old");

        when(passwordEncoder.matches("old-pass", "encoded-old")).thenReturn(true);

        // 小写字母+数字只有两类，不满足四类至少三类
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> userProfileService.changePassword(user, "old-pass", "newpass123", "newpass123")
        );
        assertTrue(exception.getMessage().contains("特殊字符"));
        verify(securityAuditRecorder, never()).recordPasswordChange(any(), eq("change"));
    }

    @Test
    @DisplayName("updateContact should normalize email and phone")
    void updateContactShouldNormalizeEmailAndPhone() {
        User user = new User();
        user.setId(11L);

        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User updated = userProfileService.updateContact(user, "USER@Example.com ", "13800138000");

        assertEquals("user@example.com", updated.getEmail());
        assertEquals("13800138000", updated.getPhone());
    }

    @Test
    @DisplayName("updateContact should clear values when null")
    void updateContactShouldClearValuesWhenNull() {
        User user = new User();
        user.setId(11L);
        user.setEmail("a@example.com");
        user.setPhone("13800138000");

        when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));

        User updated = userProfileService.updateContact(user, null, null);

        assertNull(updated.getEmail());
        assertNull(updated.getPhone());
    }

    @Test
    @DisplayName("findCurrentUserById should return null when user id is missing")
    void findCurrentUserByIdShouldReturnNullWhenUserIdIsMissing() {
        assertNull(userProfileService.findCurrentUserById(null));
        verify(userRepository, never()).findById(any());
    }
}
