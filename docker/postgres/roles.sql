-- Database least privilege (H2-08): a migrator role that owns the schema and runs the DDL, and an app role with
-- DML only. Run by the bootstrap superuser with the settings roles.app_user, roles.app_password,
-- roles.migrator_user and roles.migrator_password set in the session (init-roles.sh does that). Plain SQL, so the
-- PostgreSQL tests execute this same file over JDBC. Safe to run again: it rotates the passwords to the given values
-- and hands objects created by the running superuser (a volume from before H2-08) to the migrator. It also removes
-- the app role's membership in the migrator, the running superuser and the predefined data and server-access roles;
-- any other membership granted by hand is not cleared.
DO $$
DECLARE
    app text := current_setting('roles.app_user');
    app_password text := current_setting('roles.app_password');
    migrator text := current_setting('roles.migrator_user');
    migrator_password text := current_setting('roles.migrator_password');
    db text := current_database();
    role_name text;
    role_password text;
    obj record;
BEGIN
    IF app = migrator OR current_user IN (app, migrator) THEN
        RAISE EXCEPTION 'the app, migrator and bootstrap roles must be three different roles';
    END IF;
    IF app_password = '' OR migrator_password = '' THEN
        RAISE EXCEPTION 'the app and migrator passwords must not be empty';
    END IF;
    IF app_password = migrator_password THEN
        RAISE EXCEPTION 'the app and migrator passwords must differ';
    END IF;

    FOR role_name, role_password IN VALUES (app, app_password), (migrator, migrator_password) LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = role_name) THEN
            EXECUTE format('CREATE ROLE %I', role_name);
        END IF;
        -- A failure would otherwise report the statement, password included, to psql and the server log.
        BEGIN
            EXECUTE format('ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS '
                    || 'PASSWORD %L', role_name, role_password);
        EXCEPTION WHEN OTHERS THEN
            RAISE EXCEPTION 'setting the password of % failed', role_name;
        END;
        EXECUTE format('ALTER ROLE %I RESET ALL', role_name);
    END LOOP;

    FOR obj IN
        SELECT r.rolname AS name, g.rolname AS grantor
        FROM pg_auth_members m
        JOIN pg_roles r ON r.oid = m.roleid
        JOIN pg_roles g ON g.oid = m.grantor
        WHERE m.member = (SELECT oid FROM pg_roles WHERE rolname = app)
          AND r.rolname IN (migrator, current_user, 'pg_read_all_data', 'pg_write_all_data',
                  'pg_read_server_files', 'pg_write_server_files', 'pg_execute_server_program', 'pg_signal_backend')
    LOOP
        EXECUTE format('REVOKE %I FROM %I GRANTED BY %I CASCADE', obj.name, app, obj.grantor);
    END LOOP;

    -- No CONNECT or TEMPORARY through PUBLIC: a temporary table is DDL as well.
    EXECUTE format('REVOKE ALL ON DATABASE %I FROM PUBLIC', db);
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', db, app);
    EXECUTE format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', db, migrator);
    REVOKE CREATE ON SCHEMA public FROM PUBLIC;
    EXECUTE format('GRANT USAGE, CREATE ON SCHEMA public TO %I', migrator);
    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', app);

    -- Whatever a later migration creates is usable by the app without another grant.
    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public '
            || 'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO %I', migrator, app);
    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public '
            || 'GRANT USAGE, SELECT ON SEQUENCES TO %I', migrator, app);

    -- Upgrade: hand over what the bootstrap user created. Sequences owned by a column follow their table.
    FOR obj IN
        SELECT c.oid::regclass::text AS name,
               CASE c.relkind WHEN 'S' THEN 'SEQUENCE' WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW'
                              ELSE 'TABLE' END AS kind
        FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace
          AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
          AND c.relowner = (SELECT oid FROM pg_roles WHERE rolname = current_user)
          AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid
                  AND (d.deptype = 'e' OR (c.relkind = 'S' AND d.deptype IN ('a', 'i'))))
    LOOP
        EXECUTE format('ALTER %s %s OWNER TO %I', obj.kind, obj.name, migrator);
    END LOOP;

    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO %I', app);
    EXECUTE format('GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO %I', app);
    -- The migration history is the migrator's alone to write (Database.migrate repeats this on a fresh database).
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        EXECUTE format('REVOKE INSERT, UPDATE, DELETE ON public.flyway_schema_history FROM %I', app);
    END IF;
END
$$;
