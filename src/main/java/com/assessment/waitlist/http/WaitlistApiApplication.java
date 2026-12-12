package com.assessment.waitlist.http;

import com.assessment.waitlist.api.CourseOfferingService;
import com.assessment.waitlist.api.LearnerRegistry;
import com.assessment.waitlist.model.OfferingConfig;
import com.assessment.waitlist.persistence.Database;
import com.assessment.waitlist.persistence.PostgresCourseOfferingService;
import com.assessment.waitlist.persistence.PostgresLearnerDirectory;
import com.assessment.waitlist.service.InMemoryCourseOfferingService;
import com.assessment.waitlist.service.InMemoryLearnerDirectory;
import com.zaxxer.hikari.HikariDataSource;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * Entry point. Configuration via environment variables (all optional unless noted):
 * <ul>
 *   <li>PORT (8080), BIND_ADDRESS (loopback; the container image sets 0.0.0.0)</li>
 *   <li>OFFERING_ID (CS201), CAPACITY (30), PREREQUISITES (comma-separated, default none)</li>
 *   <li>DATABASE_URL (jdbc:postgresql://host:5432/db), DB_USER, DB_PASSWORD, DB_POOL_SIZE (10):
 *       when DATABASE_URL is set the PostgreSQL store is used, otherwise state is in memory</li>
 * </ul>
 */
public final class WaitlistApiApplication {
    private WaitlistApiApplication() {}

    public static void main(String[] args) throws Exception {
        AppConfig cfg = AppConfig.fromEnv(System.getenv());
        InetAddress address = cfg.bindAddress();
        OfferingConfig config = cfg.offering();

        LearnerRegistry registry;
        CourseOfferingService service;
        HikariDataSource pool = null;
        if (cfg.databaseUrl().isPresent()) {
            pool = Database.createPool(cfg.databaseUrl().get(), cfg.dbUser(), cfg.dbPassword(), cfg.dbPoolSize());
            Database.migrate(pool);
            var pgRegistry = new PostgresLearnerDirectory(pool);
            registry = pgRegistry;
            service = new PostgresCourseOfferingService(pool, config, pgRegistry);
            System.out.println("Store: PostgreSQL");
        } else {
            var memRegistry = new InMemoryLearnerDirectory();
            registry = memRegistry;
            service = new InMemoryCourseOfferingService(config, memRegistry);
            System.out.println("Store: in-memory (set DATABASE_URL to use PostgreSQL)");
        }

        var server = new WaitlistHttpServer(service, registry, new InetSocketAddress(address, cfg.port()));
        final HikariDataSource poolToClose = pool;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            if (poolToClose != null) {
                poolToClose.close();
            }
        }));
        server.start();
        System.out.println("Waitlist API listening on http://" + address.getHostAddress() + ":" + server.port()
                + "  (contract: /v1/openapi.yaml)");
    }
}
