FROM egovio/flyway:11.14.1-postgres

# Apply Ubuntu security updates on top of the Flyway base (glibc, openssl, ...).
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y --no-install-recommends \
 && rm -rf /var/lib/apt/lists/*

COPY ./migration/main /flyway/sql

COPY ./migration/seed /flyway/seed

COPY migrate.sh /usr/bin/migrate.sh

RUN chmod +x /usr/bin/migrate.sh

ENTRYPOINT ["/usr/bin/migrate.sh"]
