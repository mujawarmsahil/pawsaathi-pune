package in.pawsaathi.pune.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import in.pawsaathi.pune.entity.AppUser;
import in.pawsaathi.pune.entity.AuditLog;
import in.pawsaathi.pune.entity.RoleEntity;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.RoleRepository;
import in.pawsaathi.pune.repository.UserRepository;
import in.pawsaathi.pune.validation.PasswordPolicy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

@ExtendWith(MockitoExtension.class)
class AdminBootstrapRunnerTest {
    @Mock UserRepository users;
    @Mock RoleRepository roles;
    @Mock AuditLogRepository auditLogs;
    @Mock PasswordEncoder passwordEncoder;
    private final PasswordPolicy passwordPolicy = new PasswordPolicy();

    @Test
    void doesNothingWhenNoBootstrapCredentialsAreConfigured() {
        AdminBootstrapRunner runner = runner(new MockEnvironment());

        runner.run(null);

        verify(users, never()).save(any());
    }

    @Test
    void doesNothingWhenAnAdminAlreadyExists() {
        when(users.countByRoleName("ADMIN")).thenReturn(1L);
        AdminBootstrapRunner runner =
                runner(
                        environment()
                                .withProperty("ADMIN_BOOTSTRAP_EMAIL", "admin@example.test")
                                .withProperty("ADMIN_BOOTSTRAP_PASSWORD", "Str0ng!Passw0rd"));

        runner.run(null);

        verify(users, never()).save(any());
    }

    @Test
    void failsFastWhenOnlyOneOfEmailOrPasswordIsSet() {
        when(users.countByRoleName("ADMIN")).thenReturn(0L);
        AdminBootstrapRunner runner =
                runner(environment().withProperty("ADMIN_BOOTSTRAP_EMAIL", "admin@example.test"));

        assertThrows(IllegalStateException.class, () -> runner.run(null));
    }

    @Test
    void failsFastWhenThePasswordIsWeak() {
        when(users.countByRoleName("ADMIN")).thenReturn(0L);
        AdminBootstrapRunner runner =
                runner(
                        environment()
                                .withProperty("ADMIN_BOOTSTRAP_EMAIL", "admin@example.test")
                                .withProperty("ADMIN_BOOTSTRAP_PASSWORD", "weak"));

        assertThrows(IllegalStateException.class, () -> runner.run(null));
    }

    @Test
    void failsFastWhenTheBootstrapEmailIsAlreadyTakenByANonAdminAccount() {
        when(users.countByRoleName("ADMIN")).thenReturn(0L);
        when(users.existsByEmail("admin@example.test")).thenReturn(true);
        AdminBootstrapRunner runner =
                runner(
                        environment()
                                .withProperty("ADMIN_BOOTSTRAP_EMAIL", "Admin@Example.Test")
                                .withProperty("ADMIN_BOOTSTRAP_PASSWORD", "Str0ng!Passw0rd"));

        assertThrows(IllegalStateException.class, () -> runner.run(null));

        verify(users, never()).save(any());
    }

    @Test
    void createsExactlyOneAdminFromEnvironmentCredentials() {
        when(users.countByRoleName("ADMIN")).thenReturn(0L);
        when(users.existsByEmail("admin@example.test")).thenReturn(false);
        when(passwordEncoder.encode("Str0ng!Passw0rd")).thenReturn("hashed");
        RoleEntity adminRole = new RoleEntity();
        adminRole.setName("ADMIN");
        when(roles.findByName("ADMIN")).thenReturn(Optional.of(adminRole));
        AppUser saved = new AppUser();
        saved.setId(1L);
        when(users.save(any(AppUser.class))).thenReturn(saved);
        AdminBootstrapRunner runner =
                runner(
                        environment()
                                .withProperty("ADMIN_BOOTSTRAP_EMAIL", " Admin@Example.Test ")
                                .withProperty("ADMIN_BOOTSTRAP_PASSWORD", "Str0ng!Passw0rd")
                                .withProperty("ADMIN_BOOTSTRAP_NAME", "Priya Admin"));

        runner.run(null);

        org.mockito.ArgumentCaptor<AppUser> captor =
                org.mockito.ArgumentCaptor.forClass(AppUser.class);
        verify(users).save(captor.capture());
        AppUser created = captor.getValue();
        assertEquals("admin@example.test", created.getEmail());
        assertEquals("Priya Admin", created.getName());
        assertEquals("hashed", created.getPasswordHash());
        assertEquals(adminRole, created.getRole());
        verify(auditLogs).save(any(AuditLog.class));
    }

    private static MockEnvironment environment() {
        return new MockEnvironment();
    }

    private AdminBootstrapRunner runner(MockEnvironment environment) {
        return new AdminBootstrapRunner(
                environment, users, roles, auditLogs, passwordEncoder, passwordPolicy);
    }
}
