-- Test-only migration: proves Spring Boot's Flyway auto-configuration runs at startup.
CREATE TABLE flyway_probe (id INT PRIMARY KEY);
INSERT INTO flyway_probe (id) VALUES (1);
