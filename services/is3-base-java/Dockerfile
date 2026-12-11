# syntax=docker/dockerfile:1
FROM gcc:14-bookworm AS converter
WORKDIR /src
ADD --checksum=sha256:4a956c26a708e40d82ecb0aeaee54da709d5ba7c144c9642174970059bda7e1d https://raw.githubusercontent.com/ufbx/ufbx/26a482ae66871d7de36eb722aa060bce95bce274/ufbx.c ufbx.c
ADD --checksum=sha256:f787be529af577efc04f3e3e735844a08556718dbb613d1211c2b313d72895dc https://raw.githubusercontent.com/ufbx/ufbx/26a482ae66871d7de36eb722aa060bce95bce274/ufbx.h ufbx.h
ADD --checksum=sha256:0dd48ebadf52273c736256325c8f078c03c8bb4facee22a4122de0ad3f615391 https://raw.githubusercontent.com/ufbx/ufbx/26a482ae66871d7de36eb722aa060bce95bce274/LICENSE ufbx.LICENSE
ADD --checksum=sha256:9bea4c8066ef4a1c206b2be5a36302f8926f7fdc6087af5d20b417d0cf103ea6 https://raw.githubusercontent.com/nlohmann/json/v3.11.3/single_include/nlohmann/json.hpp json.hpp
COPY services/is3-base-java/converter/convert.cpp .
ADD --checksum=sha256:86b998c792894ccb911a1cb7994f7a9652894e7a094c0b5e45be2f553f45cf14 https://raw.githubusercontent.com/nlohmann/json/v3.11.3/LICENSE.MIT json.LICENSE
RUN gcc -O2 -c ufbx.c && g++ -std=c++17 -O2 -static -s -I. convert.cpp ufbx.o -o is3-fbx

FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY platform.openapi.json .
COPY services/is3-base-java ./services/is3-base-java
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    --mount=type=bind,source=samples,target=/workspace/samples \
    mvn -B -f services/is3-base-java/pom.xml package

FROM eclipse-temurin:21-jre
RUN groupadd --system is3 && useradd --system --gid is3 is3
RUN install -d -o is3 -g is3 -m 0700 /tmp/is3-uploaded-assets
COPY --from=converter /src/is3-fbx /usr/local/bin/is3-fbx
COPY --from=converter /src/ufbx.LICENSE /src/json.LICENSE /usr/share/doc/is3-fbx/
WORKDIR /app
COPY --from=build /workspace/services/is3-base-java/target/is3-base-api.jar /app/is3-base-api.jar
USER is3
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/is3-base-api.jar"]
