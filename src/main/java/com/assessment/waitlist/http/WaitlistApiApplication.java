package com.assessment.waitlist.http;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.api.StoreReadiness;
import com.assessment.waitlist.logging.JsonLogging;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.persistence.Database;
import com.assessment.waitlist.persistence.PostgresCourseOfferingService;
import com.assessment.waitlist.persistence.PostgresLearnerDirectory;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import com.assessment.waitlist.security.JwtTokenVerifier;
import com.assessment.waitlist.security.SecuredWaitlistService;
import com.assessment.waitlist.security.TokenVerifier;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.util.Map;

/**
 * Entry point. Configuration via environment variables (all optional unless noted):
 * <ul>
 *   <li>PORT (8080), BIND_ADDRESS (loopback; the container image sets 0.0.0.0)</li>
 *   <li>OFFERING_ID (CS201), CAPACITY (30), PREREQUISITES (comma-separated, default none)</li>
 *   <li>DATABASE_URL (jdbc:postgresql://host:5432/db), DB_USER, DB_PASSWORD, DB_POOL_SIZE (10):
 *       when DATABASE_URL is set the PostgreSQL store is used, otherwise state is in memory</li>
 *   <li>DB_MIGRATOR_USER, DB_MIGRATOR_PASSWORD (both or neither): the account for the start-up schema migration,
 *       so that DB_USER needs DML rights only; without them the migration runs as DB_USER</li>
 *   <li>IDEMPOTENCY_MAX_ENTRIES (10000): stored Idempotency-Key responses the in-memory store keeps, oldest
 *       evicted first; not used with PostgreSQL</li>
 *   <li>AUTH_ISSUER, AUTH_AUDIENCE (required), exactly one of AUTH_JWKS_URL or AUTH_HMAC_SECRET (required),
 *       AUTH_ROLES_CLAIM (roles): see security-design 4.5; startup fails, before any database work, with
 *       a message naming the variable (never its value). HMAC mode is for development: mint tokens with
 *       {@code com.assessment.waitlist.security.DevTokenCli} (security-design 4.6)</li>
 * </ul>
 * Logs are one JSON object per line on standard output ({@link JsonLogging}).
 */
public final class WaitlistApiApplication {
    private static final System.Logger LOG = System.getLogger(WaitlistApiApplication.class.getName());

    private WaitlistApiApplication() {}

    public static void main(String[] args) throws Exception {
        start(System.getenv());
    }

    /**
     * Starts the service with {@code env} in place of the process environment (the launcher's dev mode adds
     * development defaults). On a startup failure the process exits with status 1.
     */
    public static void start(Map<String, String> env) {
        JsonLogging.install(); // first: every later line, including a configuration error, is one JSON object
        try {
            run(env);
        } catch (IllegalArgumentException e) {
            // Configuration errors name variables, never values: message only, no stack trace.
            LOG.log(System.Logger.Level.ERROR, "Startup failed: {0}", e.getMessage());
            System.exit(1);
        } catch (Throwable t) {
            // Class name only: a stack trace on stderr would carry host, user and file names, outside the JSON logger.
            LOG.log(System.Logger.Level.ERROR, "Startup failed: {0}", t.getClass().getName());
            System.exit(1);
        }
    }

    private static void run(Map<String, String> env) throws Exception {
        AppConfig cfg = AppConfig.fromEnv(env);
        TokenVerifier verifier = JwtTokenVerifier.fromConfig(env); // fail fast, before the DB
        LOG.log(System.Logger.Level.INFO, "Auth: {0}", verifier); // mode and issuer only, never a secret
        InetAddress address = cfg.bindAddress();
        OfferingConfig config = cfg.offering();

        LearnerRegistry registry;
        CourseOfferingService service;
        StoreReadiness readiness;
        HikariDataSource pool = null;
        if (cfg.databaseUrl().isPresent()) {
            pool = Database.createPool(cfg.databaseUrl().get(), cfg.dbUser(), cfg.dbPassword(), cfg.dbPoolSize());
            if (cfg.migrator().isPresent()) {
                var migrator = cfg.migrator().get();
                Database.migrate(pool, migrator.user(), migrator.password());
            } else {
                LOG.log(System.Logger.Level.WARNING,
                        "DB_MIGRATOR_USER is not set: migrations run as DB_USER, which then needs DDL rights. "
                                + "Do not mix this with migrator mode on one database: the app role gets no grants "
                                + "on objects created here");
                Database.migrate(pool);
            }
            var pgRegistry = new PostgresLearnerDirectory(pool);
            registry = pgRegistry;
            var pgService = new PostgresCourseOfferingService(pool, config, pgRegistry);
            service = pgService;
            readiness = pgService;
            LOG.log(System.Logger.Level.INFO, "Store: PostgreSQL");
        } else {
            var memRegistry = new InMemoryLearnerDirectory();
            registry = memRegistry;
            var memService = new InMemoryCourseOfferingService(config, memRegistry, Clock.systemUTC(),
                    cfg.idempotencyMaxEntries());
            service = memService;
            readiness = memService;
            LOG.log(System.Logger.Level.INFO, "Store: in-memory (set DATABASE_URL to use PostgreSQL)");
        }

        var secured = new SecuredWaitlistService(service, registry);
        var server = new WaitlistHttpServer(verifier, secured, readiness, new InetSocketAddress(address, cfg.port()));
        final HikariDataSource poolToClose = pool;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            if (poolToClose != null) {
                poolToClose.close();
            }
        }));
        server.start();
        LOG.log(System.Logger.Level.INFO, "Waitlist API listening on http://{0}:{1}  (contract: /v1/openapi.yaml)",
                address.getHostAddress(), String.valueOf(server.port())); // a String: a number would print as 8,080
    }
}
