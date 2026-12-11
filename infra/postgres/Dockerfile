ARG IS3_POSTGRES_VECTOR_BASE=spatial-postgres
FROM curlimages/curl:8.14.1 AS trusted-certs

FROM postgres:16-bookworm AS pg16
COPY --from=trusted-certs /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
RUN for source in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do \
      if [ -f "$source" ]; then \
        sed -i -e 's|http://deb.debian.org/|https://deb.debian.org/|g' \
               -e 's|http://apt.postgresql.org/|https://apt.postgresql.org/|g' "$source"; \
      fi; \
    done \
    && printf 'Acquire::Retries "2";\nAcquire::https::Timeout "25";\n' > /etc/apt/apt.conf.d/99-is3-fetch

FROM pg16 AS extensions
ARG TIMESCALE_VERSION=2.32.1
ARG AGE_VERSION=1.6.0
RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential bison flex cmake curl ca-certificates postgresql-server-dev-16
WORKDIR /build
RUN curl -fsSL "https://codeload.github.com/timescale/timescaledb/tar.gz/refs/tags/${TIMESCALE_VERSION}" -o timescaledb.tar.gz \
    && mkdir timescaledb && tar -xzf timescaledb.tar.gz -C timescaledb --strip-components=1 \
    && cd timescaledb && ./bootstrap -DAPACHE_ONLY=ON -DREGRESS_CHECKS=OFF -DPG_CONFIG=/usr/lib/postgresql/16/bin/pg_config \
    && cmake --build build --parallel 2 \
    && DESTDIR=/extensions cmake --install build
RUN archive="apache-age-${AGE_VERSION}-src.tar.gz" \
    && url="https://archive.apache.org/dist/age/PG16/${AGE_VERSION}/${archive}" \
    && curl -fsSLO "$url" && curl -fsSLO "$url.sha512" \
    && sha512sum -c "$archive.sha512" \
    && mkdir age && tar -xzf "$archive" -C age --strip-components=1 \
    && make -C age -j2 PG_CONFIG=/usr/lib/postgresql/16/bin/pg_config \
    && make -C age install PG_CONFIG=/usr/lib/postgresql/16/bin/pg_config DESTDIR=/extensions

FROM pg16 AS spatial-postgres
RUN apt-get update && apt-get install -y --no-install-recommends postgresql-16-postgis-3 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=extensions /extensions/ /
CMD ["postgres", "-c", "shared_preload_libraries=timescaledb", "-c", "timescaledb.telemetry_level=off"]

FROM ${IS3_POSTGRES_VECTOR_BASE}
ARG PGVECTOR_PACKAGE_VERSION=1.0.0-1.pgdg12+1
RUN apt-get update \
    && apt-get install -y --no-install-recommends "postgresql-16-pgvector=${PGVECTOR_PACKAGE_VERSION}" \
    && rm -rf /var/lib/apt/lists/*
