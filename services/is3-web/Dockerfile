FROM --platform=$BUILDPLATFORM node:22-alpine AS build
RUN npm install --global pnpm@10.11.0
WORKDIR /workspace
COPY pnpm-workspace.yaml pnpm-lock.yaml ./
COPY patches/ ./patches/
COPY services/is3-web/package.json ./services/is3-web/package.json
RUN pnpm install --frozen-lockfile
COPY platform.openapi.json ./
COPY services/is3-base-java/src/main/resources/terminology/legacy-hazards.json ./services/is3-base-java/src/main/resources/terminology/legacy-hazards.json
COPY services/is3-web ./services/is3-web
RUN pnpm --filter is3-web build

FROM nginx:1.28-alpine
COPY services/is3-web/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /workspace/services/is3-web/dist /usr/share/nginx/html
RUN chmod -R a+rX /usr/share/nginx/html
EXPOSE 80
