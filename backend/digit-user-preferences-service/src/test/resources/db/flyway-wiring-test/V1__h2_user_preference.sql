-- Used only by FlywayWiringTest. The real migration
-- (db/migration/main/V20260205120000__create_user_preference.sql) is
-- PostgreSQL-only (jsonb, GIN, expression index, DELETE ... USING), so the
-- wiring test points Flyway at this H2 equivalent of schema-test.sql instead.
-- What that test checks is that Spring Boot runs Flyway at all and applies the
-- service's spring.flyway.* settings; the real migration is applied to a real
-- PostgreSQL by blackbox/run.sh.
CREATE TABLE user_preference (
    id                  UUID NOT NULL,
    user_id             VARCHAR(64) NOT NULL,
    tenant_id           VARCHAR(64),
    preference_code     VARCHAR(128) NOT NULL,
    payload             TEXT NOT NULL,
    created_by          VARCHAR(64) NOT NULL,
    created_time        BIGINT NOT NULL,
    last_modified_by    VARCHAR(64) NOT NULL,
    last_modified_time  BIGINT NOT NULL,
    CONSTRAINT pk_user_preference PRIMARY KEY (id),
    CONSTRAINT uk_user_preference UNIQUE (user_id, tenant_id, preference_code)
);
