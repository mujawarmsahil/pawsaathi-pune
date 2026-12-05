package in.pawsaathi.pune.config;

import in.pawsaathi.pune.entity.AppUser;
import in.pawsaathi.pune.entity.AuditLog;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.RoleRepository;
import in.pawsaathi.pune.repository.UserRepository;
import in.pawsaathi.pune.validation.PasswordPolicy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * There is no public or admin-invite path to create the first administrator account: public
 * registration only accepts CUSTOMER/CARETAKER by design. On every boot, this creates exactly one
 * admin from ADMIN_BOOTSTRAP_EMAIL/ADMIN_BOOTSTRAP_PASSWORD if no admin exists yet, and is a no-op
 * otherwise so it is safe to leave configured permanently.
 */
@Component
public class AdminBootstrapRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapRunner.class);
    private static final String ADMIN_ROLE = "ADMIN";

    private final Environment environment;
    private final UserRepository users;
    private final RoleRepository roles;
    private final AuditLogRepository auditLogs;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicy passwordPolicy;

    public AdminBootstrapRunner(
            Environment environment,
            UserRepository users,
            RoleRepository roles,
            AuditLogRepository auditLogs,
            PasswordEncoder passwordEncoder,
            PasswordPolicy passwordPolicy) {
        this.environment = environment;
        this.users = users;
        this.roles = roles;
        this.auditLogs = auditLogs;
        this.passwordEncoder = passwordEncoder;
        this.passwordPolicy = passwordPolicy;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String email = environment.getProperty("ADMIN_BOOTSTRAP_EMAIL", "").trim();
        String password = environment.getProperty("ADMIN_BOOTSTRAP_PASSWORD", "");
        if (email.isEmpty() && password.isEmpty()) {
            return;
        }
        if (users.countByRoleName(ADMIN_ROLE) > 0) {
            log.info("Admin bootstrap skipped: an administrator account already exists.");
            return;
        }
        if (email.isEmpty() || password.isEmpty()) {
            throw new IllegalStateException(
                    "Admin bootstrap requires both ADMIN_BOOTSTRAP_EMAIL and"
                            + " ADMIN_BOOTSTRAP_PASSWORD to be set.");
        }
        String normalizedEmail = email.toLowerCase(Locale.ROOT);
        if (users.existsByEmail(normalizedEmail)) {
            throw new IllegalStateException(
                    "Admin bootstrap failed: an account with ADMIN_BOOTSTRAP_EMAIL already exists"
                            + " with a non-admin role. Remove that account or choose a different"
                            + " bootstrap email.");
        }
        if (!passwordPolicy.isStrong(password)) {
            throw new IllegalStateException(
                    "Admin bootstrap failed: ADMIN_BOOTSTRAP_PASSWORD must be 12-72 characters and"
                            + " include uppercase, lowercase, a number, and a symbol.");
        }
        String name = environment.getProperty("ADMIN_BOOTSTRAP_NAME", "Platform Admin").trim();

        AppUser admin = new AppUser();
        admin.setName(name.isEmpty() ? "Platform Admin" : name);
        admin.setEmail(normalizedEmail);
        admin.setPasswordHash(passwordEncoder.encode(password));
        admin.setRole(
                roles.findByName(ADMIN_ROLE)
                        .orElseThrow(() -> new IllegalStateException("ADMIN role is not seeded.")));
        admin.setVerified(true);
        AppUser saved = users.save(admin);
        auditLogs.save(new AuditLog(null, "ADMIN_BOOTSTRAPPED", "USER", saved.getId()));
        log.info("Admin bootstrap created the first administrator account ({}).", normalizedEmail);
    }
}
