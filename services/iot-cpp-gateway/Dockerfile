FROM curlimages/curl:8.14.1 AS trusted-certs

FROM debian:bookworm-slim AS base
COPY --from=trusted-certs /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
RUN sed -i 's|http://deb.debian.org/|https://deb.debian.org/|g' /etc/apt/sources.list.d/debian.sources

FROM base AS build
RUN apt-get update && apt-get install -y --no-install-recommends \
    cmake g++ make libcurl4-openssl-dev libmosquitto-dev nlohmann-json3-dev \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /build
COPY CMakeLists.txt .
COPY src/ src/
COPY tests/ tests/
RUN cmake -S . -B out -DCMAKE_BUILD_TYPE=Release && cmake --build out && ctest --test-dir out --output-on-failure

FROM base
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates libcurl4 libmosquitto1 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /build/out/is3-gateway /usr/local/bin/is3-gateway
RUN install -d -o 65532 -g 65532 -m 0700 /var/lib/is3-gateway /var/lib/is3-mqtt-control
ENV IS3_GATEWAY_SPOOL=/var/lib/is3-gateway
USER 65532
ENTRYPOINT ["/usr/local/bin/is3-gateway"]
